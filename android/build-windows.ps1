<#
.SYNOPSIS
    End-to-end unattended Windows build script for BrickEmuPy Android.
    Installs missing prerequisites (Git, JDK 17+, Python 3.12, Android Command-Line Tools & SDK),
    clones or updates the repo, generates a release keystore if absent, builds & signs the APK,
    and writes a complete timestamped build log to trace any errors.
#>
[CmdletBinding()]
param(
    [string]$RepoUrl = "https://github.com/chrispilot2293/BrickEmuPy.git",
    [string]$Branch = "android-port",
    [string]$InstallDir = "$PSScriptRoot\..",
    [string]$KeystorePassword = "brickemupy2026",
    [string]$KeyAlias = "brickemupy"
)

$ErrorActionPreference = "Stop"
$Timestamp = Get-Date -Format "yyyyMMdd_HHmmss"
$LogFile = Join-Path $PSScriptRoot "brickemupy_android_build_$Timestamp.log"

Start-Transcript -Path $LogFile -Force

function Write-Step($msg) {
    Write-Host "`n============================================================" -ForegroundColor Cyan
    Write-Host "[$(Get-Date -Format 'HH:mm:ss')] $msg" -ForegroundColor Cyan
    Write-Host "============================================================" -ForegroundColor Cyan
}

function Refresh-Path {
    $machinePath = [System.Environment]::GetEnvironmentVariable("Path", "Machine")
    $userPath = [System.Environment]::GetEnvironmentVariable("Path", "User")
    $env:Path = "$machinePath;$userPath"
}

function Ensure-WingetPackage($cmdName, $wingetId, $friendlyName) {
    if (Get-Command $cmdName -ErrorAction SilentlyContinue) {
        Write-Host "[OK] $friendlyName already installed." -ForegroundColor Green
        return
    }
    Write-Step "Installing $friendlyName via winget ($wingetId)"
    winget install --id $wingetId --exact --silent --accept-package-agreements --accept-source-agreements
    Refresh-Path
}

try {
    Write-Step "BrickEmuPy Android Automated Windows Build"
    Write-Host "Log file: $LogFile"

    # 1. Ensure Git, JDK 17/21, Python 3.12
    Ensure-WingetPackage "git" "Git.Git" "Git"
    Ensure-WingetPackage "java" "EclipseAdoptium.Temurin.21.JDK" "Eclipse Temurin JDK 21"

    $python312 = $null
    $pyCandidates = @(
        "$env:LOCALAPPDATA\Programs\Python\Python312\python.exe",
        "C:\Python312\python.exe",
        "C:\Program Files\Python312\python.exe"
    )
    foreach ($p in $pyCandidates) {
        if (Test-Path $p) { $python312 = $p; break }
    }
    if (-not $python312) {
        Write-Step "Installing Python 3.12 (required by Chaquopy 17.2.0)"
        winget install --id Python.Python.3.12 --exact --silent --accept-package-agreements --accept-source-agreements
        Refresh-Path
        foreach ($p in $pyCandidates) {
            if (Test-Path $p) { $python312 = $p; break }
        }
    }
    if ($python312) {
        Write-Host "[OK] Python 3.12 found: $python312" -ForegroundColor Green
        $env:BRICKEMU_BUILD_PYTHON = $python312
    } else {
        Write-Host "[WARN] Explicit Python312 path not found; falling back to 'py -3.12'" -ForegroundColor Yellow
        $env:BRICKEMU_BUILD_PYTHON = "py -3.12"
    }

    # Python 3.10 for Wear OS companion (:wear supports armeabi-v7a + arm64-v8a)
    $python310 = $null
    $py310Candidates = @(
        "$env:LOCALAPPDATA\Programs\Python\Python310\python.exe",
        "C:\Python310\python.exe",
        "C:\Program Files\Python310\python.exe"
    )
    foreach ($p in $py310Candidates) {
        if (Test-Path $p) { $python310 = $p; break }
    }
    if (-not $python310) {
        Write-Step "Installing Python 3.10 (required by Wear OS Chaquopy 32-bit + 64-bit build)"
        winget install --id Python.Python.3.10 --exact --silent --accept-package-agreements --accept-source-agreements
        Refresh-Path
        foreach ($p in $py310Candidates) {
            if (Test-Path $p) { $python310 = $p; break }
        }
    }
    if ($python310) {
        Write-Host "[OK] Python 3.10 found: $python310" -ForegroundColor Green
        $env:BRICKEMU_WEAR_BUILD_PYTHON = $python310
    } else {
        Write-Host "[WARN] Explicit Python310 path not found; falling back to 'py -3.10'" -ForegroundColor Yellow
        $env:BRICKEMU_WEAR_BUILD_PYTHON = "py -3.10"
    }

    # 2. Ensure Android SDK + cmdline-tools + platforms/android-36 + build-tools/35.0.0
    $SdkRoot = $env:ANDROID_HOME
    if (-not $SdkRoot) { $SdkRoot = $env:ANDROID_SDK_ROOT }
    if (-not $SdkRoot) { $SdkRoot = "$env:LOCALAPPDATA\Android\Sdk" }
    $env:ANDROID_HOME = $SdkRoot
    $env:ANDROID_SDK_ROOT = $SdkRoot

    $SdkManager = Join-Path $SdkRoot "cmdline-tools\latest\bin\sdkmanager.bat"
    if (-not (Test-Path $SdkManager)) {
        Write-Step "Downloading Android Command-Line Tools to $SdkRoot"
        New-Item -ItemType Directory -Force -Path (Join-Path $SdkRoot "cmdline-tools") | Out-Null
        $CmdToolsZip = Join-Path $env:TEMP "commandlinetools-win.zip"
        Invoke-WebRequest -Uri "https://dl.google.com/android/repository/commandlinetools-win-11076708_latest.zip" -OutFile $CmdToolsZip -UseBasicParsing
        $ExtractTmp = Join-Path $env:TEMP "cmdline_extract_$Timestamp"
        Expand-Archive -Path $CmdToolsZip -DestinationPath $ExtractTmp -Force
        $TargetLatest = Join-Path $SdkRoot "cmdline-tools\latest"
        if (Test-Path $TargetLatest) { Remove-Item -Recurse -Force $TargetLatest }
        Move-Item -Path (Join-Path $ExtractTmp "cmdline-tools") -Destination $TargetLatest
        Remove-Item -Force $CmdToolsZip -ErrorAction SilentlyContinue
        Remove-Item -Recurse -Force $ExtractTmp -ErrorAction SilentlyContinue
    }

    Write-Step "Installing Android SDK 36, Build-Tools 35.0.0, and Platform-Tools"
    $YesLines = ("y`n" * 40)
    $YesLines | & $SdkManager --sdk_root="$SdkRoot" --licenses | Out-Null
    & $SdkManager --sdk_root="$SdkRoot" "platform-tools" "platforms;android-36" "build-tools;35.0.0"

    # 3. Locate or clone repository
    $AndroidDir = $PSScriptRoot
    if (-not (Test-Path (Join-Path $AndroidDir "gradlew.bat"))) {
        $CloneTarget = Join-Path (Get-Location) "BrickEmuPy"
        if (-not (Test-Path $CloneTarget)) {
            Write-Step "Cloning $RepoUrl ($Branch) into $CloneTarget"
            git clone --branch $Branch $RepoUrl $CloneTarget
        } else {
            Write-Step "Updating existing repository at $CloneTarget"
            git -C $CloneTarget pull
        }
        $AndroidDir = Join-Path $CloneTarget "android"
    }

    # Write local.properties for Gradle
    $EscapedSdk = $SdkRoot.Replace("\", "\\")
    Set-Content -Path (Join-Path $AndroidDir "local.properties") -Value "sdk.dir=$EscapedSdk" -Encoding ASCII

    # 4. Generate release signing keystore if absent
    $SigningDir = Join-Path $AndroidDir "signing"
    $KeystoreFile = Join-Path $SigningDir "brickemupy-release.jks"
    if (-not (Test-Path $KeystoreFile)) {
        Write-Step "Generating Release Signing Keystore"
        New-Item -ItemType Directory -Force -Path $SigningDir | Out-Null
        keytool -genkeypair -noprompt `
            -keystore $KeystoreFile `
            -storetype JKS `
            -keyalg RSA `
            -keysize 2048 `
            -validity 10000 `
            -alias $KeyAlias `
            -storepass $KeystorePassword `
            -keypass $KeystorePassword `
            -dname "CN=BrickEmuPy Android, OU=OpenSource, O=BrickEmuPy, L=Local, ST=CA, C=US"
    }

    # 5. Build and sign Wear OS + Phone Release APKs (Wear APK is also embedded in Phone APK)
    Write-Step "Building & Signing BrickEmuPy Wear OS and Phone Release APKs"
    Push-Location $AndroidDir
    try {
        & .\gradlew.bat :wear:assembleRelease :app:assembleRelease --stacktrace
        if ($LASTEXITCODE -ne 0) {
            throw "Gradle build failed with exit code $LASTEXITCODE"
        }
    } finally {
        Pop-Location
    }

    $BuiltPhoneApk = Join-Path $AndroidDir "app\build\outputs\apk\release\app-release.apk"
    $BuiltWearApk  = Join-Path $AndroidDir "wear\build\outputs\apk\release\wear-release.apk"
    if (-not (Test-Path $BuiltPhoneApk)) {
        throw "Expected Phone APK not found at $BuiltPhoneApk"
    }
    if (-not (Test-Path $BuiltWearApk)) {
        throw "Expected Wear OS APK not found at $BuiltWearApk"
    }

    $FinalPhoneApk = Join-Path $AndroidDir "BrickEmuPy-Android-signed.apk"
    $FinalWearApk  = Join-Path $AndroidDir "BrickEmuPy-WearOS-signed.apk"
    Copy-Item -Path $BuiltPhoneApk -Destination $FinalPhoneApk -Force
    Copy-Item -Path $BuiltWearApk  -Destination $FinalWearApk  -Force

    # Verify APK signatures with apksigner
    $ApkSigner = Join-Path $SdkRoot "build-tools\35.0.0\apksigner.bat"
    if (Test-Path $ApkSigner) {
        Write-Step "Verifying Phone & Wear OS APK Signatures"
        & $ApkSigner verify --verbose $FinalPhoneApk
        & $ApkSigner verify --verbose $FinalWearApk
    }

    Write-Step "BUILD SUCCEEDED!"
    Write-Host "Signed Phone APK (with embedded Wear companion): $FinalPhoneApk" -ForegroundColor Green
    Write-Host "Signed Wear OS APK (standalone watch install):   $FinalWearApk" -ForegroundColor Green
    Write-Host "Full build log: $LogFile" -ForegroundColor Green
}
catch {
    Write-Host "`n[ERROR] Build failed: $_" -ForegroundColor Red
    Write-Host "Inspect the full build log at: $LogFile" -ForegroundColor Yellow
    exit 1
}
finally {
    Stop-Transcript | Out-Null
}
