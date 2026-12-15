param(
    [string]$Mensaje = ""
)

$ErrorActionPreference = "Stop"
Set-StrictMode -Version Latest

function Invoke-NativeStreaming {
    param(
        [Parameter(Mandatory = $true)]
        [scriptblock]$Command
    )

    # Windows PowerShell 5.1 convierte la salida stderr de procesos nativos
    # en errores terminantes cuando ErrorActionPreference es Stop. Algunos
    # comandos correctos (push, pull y watch) escriben progreso en stderr.
    $previousPreference = $ErrorActionPreference
    try {
        $ErrorActionPreference = "Continue"
        & $Command | Out-Host
        $exitCode = $LASTEXITCODE
    }
    finally {
        $ErrorActionPreference = $previousPreference
    }
    return $exitCode
}

function Invoke-NativeText {
    param(
        [Parameter(Mandatory = $true)]
        [scriptblock]$Command,
        [int]$Attempts = 5
    )

    # GitHub/API puede agotar el tiempo durante el handshake TLS. Se reintenta
    # con espera exponencial y se decide por el codigo de salida real, sin que
    # stderr de PowerShell 5.1 converted un fallo temporal en error fatal.
    for ($attempt = 1; $attempt -le $Attempts; $attempt++) {
        $previousPreference = $ErrorActionPreference
        try {
            $ErrorActionPreference = "Continue"
            $output = @(& $Command 2>$null)
            $exitCode = $LASTEXITCODE
        }
        finally {
            $ErrorActionPreference = $previousPreference
        }
        if ($exitCode -eq 0) {
            return (($output -join "`n").Trim())
        }
        if ($attempt -lt $Attempts) {
            $delay = [Math]::Min(30, [Math]::Pow(2, $attempt))
            Write-Warning "GitHub no respondio (intento $attempt/$Attempts); reintentando en $delay s."
            Start-Sleep -Seconds $delay
        }
    }
    throw "GitHub no respondio despues de $Attempts intentos. No se ha modificado la rama."
}

$root = $PSScriptRoot
Push-Location $root
try {
    foreach ($command in @("git", "gh", "node")) {
        if (-not (Get-Command $command -ErrorAction SilentlyContinue)) {
            throw "No se encontro '$command'. Instala Git, Node.js y GitHub CLI antes de publicar."
        }
    }

    Write-Host "Comprobando GitHub CLI..." -ForegroundColor Cyan
    $authStatus = Invoke-NativeText { & gh auth status }
    Write-Host $authStatus

    $repo = Invoke-NativeText { & gh repo view --json nameWithOwner --jq ".nameWithOwner" }
    $defaultBranch = Invoke-NativeText { & gh repo view --json defaultBranchRef --jq ".defaultBranchRef.name" }
    if (-not $repo -or -not $defaultBranch) {
        throw "No se pudo determinar el repositorio o la rama principal."
    }

    $originalBranch = (& git branch --show-current).Trim()
    if (-not $originalBranch) {
        throw "No se pudo determinar la rama actual."
    }

    Write-Host "Validando TODO antes de crear el commit..." -ForegroundColor Cyan
    Write-Host "Esto incluye suite funcional completa, compilacion y hashes reales." -ForegroundColor Cyan
    & "$root/tools/validar-local.ps1"
    if ($LASTEXITCODE -ne 0) {
        throw "La validacion local fallo. No se ha creado commit ni se ha subido nada."
    }

    # Nunca se hace push directo a la rama principal: el cambio sale primero
    # en una rama de trabajo y entra mediante un PR validado por Actions.
    $autoBranch = $false
    if ($originalBranch -eq $defaultBranch) {
        $branch = "automation/" + (Get-Date -Format "yyyyMMdd-HHmmss")
        $null = Invoke-NativeText { & git switch -c $branch }
        $autoBranch = $true
    } else {
        $branch = $originalBranch
    }

    Write-Host "Preparando archivos publicables..." -ForegroundColor Cyan
    & git -c core.safecrlf=false add -A
    if ($LASTEXITCODE -ne 0) { throw "No se pudieron preparar los cambios." }

    & git -c core.safecrlf=false diff --cached --check
    if ($LASTEXITCODE -ne 0) { throw "Los cambios preparados tienen errores de formato." }

    $stagedFiles = @(& git diff --cached --name-only)
    if ($stagedFiles.Count -eq 0) {
        Write-Host "No hay cambios que publicar." -ForegroundColor Yellow
        exit 0
    }

    if ([string]::IsNullOrWhiteSpace($Mensaje)) {
        $Mensaje = (& node tools/commit-message.mjs).Trim()
    }
    if (-not $Mensaje) {
        $Mensaje = "fix(proveedores): actualizar extensiones"
    }

    Write-Host "Creando commit: $Mensaje" -ForegroundColor Cyan
    & git commit -m $Mensaje
    if ($LASTEXITCODE -ne 0) { throw "No se pudo crear el commit." }

    $commit = (& git rev-parse HEAD).Trim()
    Write-Host "Subiendo la rama '$branch'..." -ForegroundColor Cyan
    $pushExitCode = Invoke-NativeStreaming { & git push --set-upstream origin $branch }
    if ($pushExitCode -ne 0) { throw "No se pudo subir la rama '$branch'." }

    $prJson = Invoke-NativeText { & gh pr list --head $branch --base $defaultBranch --state open --json number,url }
    $parsedPrs = $prJson | ConvertFrom-Json
    $prs = @($parsedPrs)
    if ($prs.Count -gt 0) {
        $prNumber = [int]$prs[0].number
        $prUrl = [string]$prs[0].url
    } else {
        $body = @"
## Validacion previa
- [x] Suite funcional completa ejecutada en el PC
- [x] Todas las extensiones compiladas
- [x] SHA-256 y tamanos calculados desde los bytes finales
- [x] Archivos locales excluidos por .gitignore

El workflow **validate** repetira estas comprobaciones antes de permitir el merge.
"@
        $prUrl = Invoke-NativeText { & gh pr create --base $defaultBranch --head $branch --title $Mensaje --body $body }
        if (-not $prUrl) { throw "No se pudo crear el PR." }
        $prJson = Invoke-NativeText { & gh pr view $prUrl --json number,url }
        $pr = $prJson | ConvertFrom-Json
        $prNumber = [int]$pr.number
    }

    Write-Host "PR #${prNumber}: $prUrl" -ForegroundColor Cyan
    Write-Host "Esperando las comprobaciones obligatorias..." -ForegroundColor Cyan
    $checksReady = $false
    for ($attempt = 1; $attempt -le 180; $attempt++) {
        # gh pr checks devuelve codigo distinto de cero mientras aun no hay
        # checks. Windows PowerShell 5.1 no debe convertir ese estado
        # temporal en un error terminante.
        $previousPreference = $ErrorActionPreference
        try {
            $ErrorActionPreference = "Continue"
            $checksJson = & gh pr checks $prNumber --json name,state,bucket 2>$null
            $checksExitCode = $LASTEXITCODE
        }
        finally {
            $ErrorActionPreference = $previousPreference
        }
        if ($checksJson) {
            $parsedChecks = $checksJson | ConvertFrom-Json
            $checks = @($parsedChecks)
            $failed = @($checks | Where-Object {
                $_.bucket -in @("fail", "cancel") -or
                $_.state -in @("FAILURE", "CANCELLED", "TIMED_OUT", "ACTION_REQUIRED", "STARTUP_FAILURE")
            })
            if ($failed.Count -gt 0) {
                & gh pr checks $prNumber
                throw "Una comprobacion del PR fallo. La rama principal no sera modificada."
            }
            $pending = @($checks | Where-Object {
                $_.bucket -eq "pending" -or $_.state -in @("PENDING", "QUEUED", "IN_PROGRESS")
            })
            $required = @($checks | Where-Object {
                $_.name -eq "validate" -and $_.bucket -eq "pass"
            })
            if ($required.Count -ge 1 -and $pending.Count -eq 0) {
                $checksReady = $true
                break
            }
        }
        Start-Sleep -Seconds 10
    }

    if (-not $checksReady) {
        throw "Se agoto el tiempo esperando las comprobaciones del PR #$prNumber."
    }

    # La proteccion debe existir antes de fusionar y exigir el check real
    # emitido por GitHub Actions.
    Write-Host "Aplicando la proteccion obligatoria de la rama principal..." -ForegroundColor Cyan
    & "$root/tools/proteger-rama.ps1" -Branch $defaultBranch
    if ($LASTEXITCODE -ne 0) {
        throw "No se pudo proteger la rama '$defaultBranch'. El PR no se fusionara."
    }

    Write-Host "Checks correctos. Fusionando el PR..." -ForegroundColor Green
    $mergeExitCode = Invoke-NativeStreaming { & gh pr merge $prNumber --squash --delete-branch }
    if ($mergeExitCode -ne 0) {
        throw "El PR paso las pruebas, pero GitHub no pudo fusionarlo automaticamente."
    }

    $mergeCommit = ""
    for ($attempt = 1; $attempt -le 30; $attempt++) {
        $mergeCommit = Invoke-NativeText { & gh pr view $prNumber --json mergeCommit --jq ".mergeCommit.oid" }
        if ($mergeCommit -and $mergeCommit -ne "null") { break }
        Start-Sleep -Seconds 2
    }
    if (-not $mergeCommit -or $mergeCommit -eq "null") {
        throw "El PR se fusiono, pero no se pudo obtener el commit final."
    }

    # Se vuelve a verificar la proteccion estricta ligada a GitHub Actions
    # antes de seguir esperando la publicacion.
    Write-Host "Asegurando la proteccion estricta de la rama principal..." -ForegroundColor Cyan
    & "$root/tools/proteger-rama.ps1" -Branch $defaultBranch
    if ($LASTEXITCODE -ne 0) {
        throw "El PR se fusiono, pero no se pudo activar la proteccion estricta de '$defaultBranch'."
    }

    Write-Host "Esperando la publicacion de la version validada..." -ForegroundColor Cyan
    $runId = $null
    for ($attempt = 1; $attempt -le 60; $attempt++) {
        $runsJson = Invoke-NativeText { & gh run list --workflow "build.yml" --commit $mergeCommit --limit 1 --json databaseId,status,conclusion,url }
        if ($runsJson) {
            $parsedRuns = $runsJson | ConvertFrom-Json
            $runs = @($parsedRuns)
            if ($runs.Count -gt 0 -and $runs[0].databaseId) {
                $runId = [string]$runs[0].databaseId
                break
            }
        }
        Start-Sleep -Seconds 2
    }
    if (-not $runId) {
        throw "El PR se fusiono, pero no se encontro la publicacion del commit $mergeCommit."
    }

    $watchExitCode = Invoke-NativeStreaming { & gh run watch $runId --exit-status }
    if ($watchExitCode -ne 0) {
        $logs = & gh run view $runId --log-failed
        $errores = $logs | Select-String -Pattern "FAIL|::error::|What went wrong|Exception"
        if ($errores) {
            $errores | ForEach-Object { Write-Host $_.Line -ForegroundColor Yellow }
        }
        throw "La publicacion fallo. Revisa: gh run view $runId"
    }

    Write-Host "Sincronizando la rama principal local..." -ForegroundColor Cyan
    $null = Invoke-NativeText { & git switch $defaultBranch }
    $pullExitCode = Invoke-NativeStreaming { & git pull --ff-only origin $defaultBranch }
    if ($pullExitCode -ne 0) { throw "No se pudo sincronizar la rama '$defaultBranch'." }
    if ($autoBranch) {
        $null = Invoke-NativeText { & git branch -D $branch }
    }

    Write-Host "PUBLICACION CORRECTA" -ForegroundColor Green
    Write-Host "PR #$prNumber y commit $mergeCommit validados y publicados." -ForegroundColor Green
}
finally {
    Pop-Location
}
