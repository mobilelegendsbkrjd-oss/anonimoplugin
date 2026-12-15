param(
    [string]$Branch = "master",
    [switch]$AllowExternalCheck
)

$ErrorActionPreference = "Stop"
Set-StrictMode -Version Latest

function Invoke-NativeText {
    param(
        [Parameter(Mandatory = $true)]
        [scriptblock]$Command,
        [int]$Attempts = 5
    )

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
    throw "GitHub no respondio despues de $Attempts intentos."
}

if (-not (Get-Command gh -ErrorAction SilentlyContinue)) {
    throw "No se encontro GitHub CLI. Ejecuta: winget install --id GitHub.cli -e"
}

$null = Invoke-NativeText { & gh auth status }

$repo = Invoke-NativeText { & gh repo view --json nameWithOwner --jq ".nameWithOwner" }
if (-not $repo) {
    throw "No se pudo determinar el repositorio actual."
}

# El modo normal exige que el check proceda de GitHub Actions (app_id 15368).
# AllowExternalCheck se usa una sola vez para el bootstrap: el workflow de PR
# todavia no existe en la rama principal y GitHub no puede ejecutar un
# workflow nuevo antes de integrarlo. El script vuelve a aplicar el modo
# estricto inmediatamente despues de fusionar ese primer PR.
$requiredStatusChecks = if ($AllowExternalCheck) {
    @{
        strict = $true
        contexts = @("validate")
    }
}
else {
    @{
        strict = $true
        checks = @(
            @{
                context = "validate"
                app_id = 15368
            }
        )
    }
}

$body = @{
    required_status_checks = $requiredStatusChecks
    enforce_admins = $true
    required_pull_request_reviews = @{
        # Sin `dismissal_restrictions`: un objeto vacio se interpreta como
        # restricciones de usuarios o equipos y GitHub solo lo admite en
        # repositorios de organizacion (este repositorio es personal).
        dismiss_stale_reviews = $false
        require_code_owner_reviews = $false
        required_approving_review_count = 0
    }
    restrictions = $null
    required_linear_history = $false
    required_conversation_resolution = $true
    allow_force_pushes = $false
    allow_deletions = $false
} | ConvertTo-Json -Depth 8

$temp = Join-Path ([IO.Path]::GetTempPath()) "miplugin-branch-protection.json"
try {
    [IO.File]::WriteAllText($temp, $body, (New-Object Text.UTF8Encoding($false)))

    try {
        $null = Invoke-NativeText { & gh api --method PUT "repos/$repo/branches/$Branch/protection" --input $temp }
    }
    catch {
        throw "GitHub no pudo aplicar la proteccion de la rama '$Branch'."
    }
}
finally {
    Remove-Item $temp -Force -ErrorAction SilentlyContinue
}

# No basta con que PUT responda bien: se vuelve a leer la proteccion para
# confirmar que GitHub guardo exactamente el PR y el check requeridos.
$verificationJson = Invoke-NativeText { & gh api "repos/$repo/branches/$Branch/protection" }
$verification = $verificationJson | ConvertFrom-Json

$statusProperty = $verification.PSObject.Properties["required_status_checks"]
$reviewProperty = $verification.PSObject.Properties["required_pull_request_reviews"]
if (-not $statusProperty -or -not $reviewProperty -or $null -eq $reviewProperty.Value) {
    throw "La proteccion de '$Branch' no exige PR y un check de estado."
}

$checkIsConfigured = $false
if ($AllowExternalCheck) {
    $contexts = @($statusProperty.Value.contexts)
    $checkIsConfigured = $contexts -contains "validate"
}
else {
    $checks = @($statusProperty.Value.checks)
    $checkIsConfigured = @($checks | Where-Object {
        $_.context -eq "validate" -and [int]$_.app_id -eq 15368
    }).Count -gt 0
}
if (-not $checkIsConfigured) {
    throw "La proteccion de '$Branch' no exige el check 'validate' esperado."
}

$mode = if ($AllowExternalCheck) { "bootstrap" } else { "GitHub Actions" }
Write-Host "PROTECCION CORRECTA: $Branch exige PR y el check 'validate' ($mode)." -ForegroundColor Green
