param(
    [switch]$SkipLive
)

$ErrorActionPreference = "Stop"
Set-StrictMode -Version Latest

$root = Split-Path -Parent $PSScriptRoot
Push-Location $root
try {
    Write-Host "1/6 Comprobando scripts..." -ForegroundColor Cyan
    & node --check tools/verify.mjs
    if ($LASTEXITCODE -ne 0) { throw "tools/verify.mjs no es valido." }
    & node --check tools/changed-modules.mjs
    if ($LASTEXITCODE -ne 0) { throw "tools/changed-modules.mjs no es valido." }
    & node --check tools/prepare-build.mjs
    if ($LASTEXITCODE -ne 0) { throw "tools/prepare-build.mjs no es valido." }
    & node --check tools/validate-build.mjs
    if ($LASTEXITCODE -ne 0) { throw "tools/validate-build.mjs no es valido." }
    & node --check tools/pin-build.mjs
    if ($LASTEXITCODE -ne 0) { throw "tools/pin-build.mjs no es valido." }
    & node --check tools/next-version.mjs
    if ($LASTEXITCODE -ne 0) { throw "tools/next-version.mjs no es valido." }

    if (-not $SkipLive) {
        Write-Host "2/6 Verificando todos los proveedores en vivo..." -ForegroundColor Cyan
        & node tools/verify.mjs
        if ($LASTEXITCODE -ne 0) {
            throw "La verificacion funcional fallo. No se publicara esta version."
        }
    } else {
        Write-Host "2/6 Verificacion en vivo omitida por parametro -SkipLive." -ForegroundColor Yellow
    }

    Write-Host "3/6 Compilando todas las extensiones..." -ForegroundColor Cyan
    # PLUGIN_VERSION es la variable que lee Gradle: en local se usa 1 para no
    # tocar el contador real de versiones.
    $previousVersion = $env:PLUGIN_VERSION
    try {
        $env:PLUGIN_VERSION = "1"
        if ($env:OS -eq "Windows_NT") {
            & .\gradlew.bat clean make makePluginsJson --stacktrace
        } else {
            & .\gradlew clean make makePluginsJson --stacktrace
        }
        if ($LASTEXITCODE -ne 0) {
            throw "La compilacion fallo. No se publicara esta version."
        }
    }
    finally {
        if ($null -eq $previousVersion) {
            Remove-Item Env:PLUGIN_VERSION -ErrorAction SilentlyContinue
        } else {
            $env:PLUGIN_VERSION = $previousVersion
        }
    }

    Write-Host "4/6 Preparando archivos y hashes reales..." -ForegroundColor Cyan
    & node tools/prepare-build.mjs build/plugins.json validated-build
    if ($LASTEXITCODE -ne 0) { throw "No se pudieron preparar los artefactos." }

    Write-Host "5/6 Validando manifiesto, hashes y tamanos..." -ForegroundColor Cyan
    & node tools/validate-build.mjs validated-build 1
    if ($LASTEXITCODE -ne 0) { throw "El conjunto publicable no es coherente." }

    Write-Host "6/6 Ejecutando ProviderTest de los 14 modulos..." -ForegroundColor Cyan
    $testTasks = Get-ChildItem -Directory | Where-Object {
        Test-Path (Join-Path $_.FullName "build.gradle.kts")
    } | ForEach-Object { ":$($_.Name):testDebugUnitTest" }
    $liveProperty = @()
    if ($SkipLive) { $liveProperty = @("-PproviderVerifier=") }
    if ($env:OS -eq "Windows_NT") {
        & .\gradlew.bat @testTasks @liveProperty --stacktrace
    } else {
        & .\gradlew @testTasks @liveProperty --stacktrace
    }
    if ($LASTEXITCODE -ne 0) { throw "Alguna prueba Gradle fallo." }

    # core.safecrlf=false evita que Git emita avisos de conversion CRLF por
    # stderr; PowerShell con ErrorActionPreference=Stop los convertiria en
    # un fallo aunque git diff --check siga decided el resultado real.
    & git -c core.safecrlf=false diff --check
    if ($LASTEXITCODE -ne 0) { throw "git diff --check encontro problemas de formato." }

    Write-Host "VALIDACION LOCAL CORRECTA" -ForegroundColor Green
}
finally {
    Pop-Location
}
