<#
.SYNOPSIS
    Build the Lampyris Windows installer (Lampyris-Setup-<version>-x64.exe).

.DESCRIPTION
    Builds the Rust desktop client (pc-client), validates the signed kernel
    driver package, and compiles windows-installer\lampyris.iss with Inno Setup 6.

    Run from PowerShell on Windows:
        powershell -ExecutionPolicy Bypass -File .\windows-installer\build_installer.ps1

.PARAMETER SkipRustBuild
    Reuse an existing pc-client\target\release\lampyris.exe instead of running cargo build.

.PARAMETER RebuildDriver
    Rebuild sysvad.sln (Release x64) and re-sign via windows-driver\sign_driver.ps1
    before packaging. Requires MSBuild + WDK + signing certificate on this machine.

.PARAMETER DriverDir
    Override path to the signed driver package directory. Defaults to:
    windows-driver\lampyris-sysvad\TabletAudioSample\x64\SignedPackage

.PARAMETER Version
    Override installer version string (defaults to version in pc-client\Cargo.toml).

.PARAMETER IsccPath
    Explicit path to Inno Setup's ISCC.exe (auto-detected if omitted).
#>
param(
    [switch]$SkipRustBuild,
    [switch]$RebuildDriver,
    [string]$DriverDir = '',
    [string]$Version = '',
    [string]$IsccPath = ''
)

$ErrorActionPreference = 'Stop'

$InstallerRoot = $PSScriptRoot
$RepoRoot      = Split-Path -Parent $InstallerRoot
$PcClientDir   = Join-Path $RepoRoot 'pc-client'
$CargoToml     = Join-Path $PcClientDir 'Cargo.toml'
$ClientExe     = Join-Path $PcClientDir 'target\release\lampyris.exe'
$IconFile      = Join-Path $PcClientDir 'ui\lampyris.ico'
$IssScript     = Join-Path $InstallerRoot 'lampyris.iss'
$DriverRoot    = Join-Path $RepoRoot 'windows-driver'

if (-not $DriverDir) {
    $DriverDir = Join-Path $DriverRoot 'lampyris-sysvad\TabletAudioSample\x64\SignedPackage'
}

function Step($n, $text) { Write-Host "`n[$n] $text" -ForegroundColor Cyan }
function Ok($text)       { Write-Host "  -> $text" -ForegroundColor Green }
function Note($text)     { Write-Host "  $text" -ForegroundColor DarkGray }

# ---------------------------------------------------------------------------
# 1. Resolve version from pc-client/Cargo.toml
# ---------------------------------------------------------------------------
Step 1 'Resolving version & checking tools...'

if (-not $Version) {
    $verLine = Select-String -Path $CargoToml -Pattern '^\s*version\s*=\s*"([^"]+)"' | Select-Object -First 1
    if (-not $verLine) {
        throw "Could not parse version from $CargoToml"
    }
    $Version = $verLine.Matches[0].Groups[1].Value
}
Note "Lampyris version: $Version"

# Locate Inno Setup 6 compiler (ISCC.exe)
if (-not $IsccPath) {
    $cmd = Get-Command iscc.exe -ErrorAction SilentlyContinue
    if ($cmd) {
        $IsccPath = $cmd.Source
    } else {
        $candidates = @(
            (Join-Path ${env:ProgramFiles(x86)} 'Inno Setup 6\ISCC.exe'),
            (Join-Path $env:ProgramFiles 'Inno Setup 6\ISCC.exe'),
            (Join-Path $env:LOCALAPPDATA 'Programs\Inno Setup 6\ISCC.exe')
        )
        foreach ($c in $candidates) {
            if ($c -and (Test-Path -LiteralPath $c)) {
                $IsccPath = $c
                break
            }
        }
    }
}

if (-not $IsccPath -or -not (Test-Path -LiteralPath $IsccPath)) {
    throw @"
Inno Setup 6 (ISCC.exe) was not found.
Install it via winget:
    winget install JRSoftware.InnoSetup
Or pass -IsccPath "C:\Path\To\ISCC.exe".
"@
}
Ok "ISCC: $IsccPath"

if (-not (Test-Path -LiteralPath $IconFile)) {
    throw "Missing Windows icon at $IconFile"
}

# ---------------------------------------------------------------------------
# 2. Optional driver rebuild & sign, then validate SignedPackage
# ---------------------------------------------------------------------------
Step 2 'Preparing signed driver package...'

if ($RebuildDriver) {
    Note 'Rebuilding sysvad.sln (Release x64) and signing...'

    $solution = Join-Path $DriverRoot 'lampyris-sysvad\sysvad.sln'
    $sysOut   = Join-Path $DriverRoot 'lampyris-sysvad\TabletAudioSample\x64\Release\lampyris-mic.sys'
    $signPs1  = Join-Path $DriverRoot 'sign_driver.ps1'

    $msbuild = Get-Command msbuild.exe -ErrorAction SilentlyContinue
    if ($msbuild) {
        $msbuildPath = $msbuild.Source
    } else {
        $vswhere = Join-Path ${env:ProgramFiles(x86)} 'Microsoft Visual Studio\Installer\vswhere.exe'
        if (-not (Test-Path -LiteralPath $vswhere)) {
            throw "MSBuild not on PATH and vswhere.exe not found at $vswhere."
        }
        $msbuildPath = & $vswhere -latest -products * -requires Microsoft.Component.MSBuild `
                                  -find 'MSBuild\**\Bin\MSBuild.exe' | Select-Object -First 1
        if (-not $msbuildPath) { throw 'vswhere could not locate MSBuild.exe.' }
    }

    if (Test-Path -LiteralPath $sysOut) { Remove-Item -LiteralPath $sysOut -Force }

    $buildLog = Join-Path $env:TEMP 'lampyris-driver-build.log'
    & $msbuildPath $solution /t:Rebuild /p:Configuration=Release /p:Platform=x64 /v:m |
        Tee-Object -FilePath $buildLog | Out-Null

    if (-not (Test-Path -LiteralPath $sysOut)) {
        throw "Driver build failed (lampyris-mic.sys not produced). See: $buildLog"
    }

    & powershell.exe -NoProfile -ExecutionPolicy Bypass -File $signPs1
    if ($LASTEXITCODE -ne 0) {
        throw "sign_driver.ps1 failed with exit code $LASTEXITCODE."
    }
    Ok 'Driver rebuilt and signed.'
}

if (-not (Test-Path -LiteralPath $DriverDir)) {
    throw @"
Signed driver package directory not found:
    $DriverDir

Note: windows-driver/**/x64/ is git-ignored. Build and sign the driver on Windows first
(or pass -RebuildDriver / -DriverDir <path>):
    powershell -ExecutionPolicy Bypass -File .\windows-driver\sign_driver.ps1
"@
}

$DriverDir = (Resolve-Path -LiteralPath $DriverDir).Path
foreach ($required in @('lampyris-mic.sys', 'ComponentizedAudioSample.inf', 'sysvad.cat', 'lampyris-mic.cer')) {
    $path = Join-Path $DriverDir $required
    if (-not (Test-Path -LiteralPath $path)) {
        throw "Missing required driver file in SignedPackage: $path"
    }
}
$driverVer = (Select-String -Path (Join-Path $DriverDir 'ComponentizedAudioSample.inf') -Pattern '^DriverVer\s*=' | Select-Object -First 1).Line.Trim()
Ok "SignedPackage OK ($driverVer)"

# ---------------------------------------------------------------------------
# 3. Build Rust desktop client (pc-client)
# ---------------------------------------------------------------------------
if (-not $SkipRustBuild) {
    Step 3 'Building Lampyris PC client (cargo build --release)...'
    Push-Location $PcClientDir
    try {
        & cargo build --release
        if ($LASTEXITCODE -ne 0) {
            throw "cargo build --release failed with exit code $LASTEXITCODE."
        }
    } finally {
        Pop-Location
    }
} else {
    Step 3 'Skipping cargo build (-SkipRustBuild)...'
}

if (-not (Test-Path -LiteralPath $ClientExe)) {
    throw "Expected release binary not found at $ClientExe"
}
$exeSizeMb = [math]::Round((Get-Item -LiteralPath $ClientExe).Length / 1MB, 2)
Ok "lampyris.exe ready ($exeSizeMb MB)"

# ---------------------------------------------------------------------------
# 4. Compile Inno Setup installer
# ---------------------------------------------------------------------------
Step 4 'Compiling Inno Setup installer...'

# Derive a strict 4-part numeric version (a.b.c.0) for Windows VersionInfoVersion
$numericBase = ($Version -split '-')[0]
$numParts = @($numericBase -split '\.' | ForEach-Object { if ($_ -match '^\d+$') { $_ } else { '0' } })
while ($numParts.Count -lt 4) { $numParts += '0' }
$NumericVersion = ($numParts[0..3]) -join '.'

& $IsccPath `
    "/DMyAppVersion=$Version" `
    "/DMyAppNumericVersion=$NumericVersion" `
    "/DClientExePath=$ClientExe" `
    "/DDriverSourceDir=$DriverDir" `
    $IssScript

if ($LASTEXITCODE -ne 0) {
    throw "ISCC.exe failed with exit code $LASTEXITCODE."
}

$outExe = Join-Path $InstallerRoot "dist\Lampyris-Setup-$Version-x64.exe"
if (-not (Test-Path -LiteralPath $outExe)) {
    throw "ISCC succeeded but expected installer was not found at $outExe"
}

$hash = (Get-FileHash -LiteralPath $outExe -Algorithm SHA256).Hash
$outSizeMb = [math]::Round((Get-Item -LiteralPath $outExe).Length / 1MB, 2)

Write-Host ''
Write-Host '============================================' -ForegroundColor Green
Write-Host ' Lampyris Windows Installer Built!' -ForegroundColor Green
Write-Host '============================================' -ForegroundColor Green
Write-Host "  Output : $outExe ($outSizeMb MB)" -ForegroundColor White
Write-Host "  SHA256 : $hash" -ForegroundColor DarkGray
Write-Host ''
