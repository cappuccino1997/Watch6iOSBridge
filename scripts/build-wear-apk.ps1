$ErrorActionPreference = "Stop"

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$rootDir = Split-Path -Parent $scriptDir
$wearDir = Join-Path $rootDir "wear-app"
$distDir = Join-Path $rootDir "dist"

$jbrPath = "C:\Program Files\Android\Android Studio\jbr"
if (Test-Path $jbrPath) {
    $env:JAVA_HOME = $jbrPath
}

$sdkPath = "$env:LOCALAPPDATA\Android\Sdk"
if (Test-Path $sdkPath) {
    $env:ANDROID_HOME = $sdkPath
}

Write-Host "Dang chay Unit Test va bien dich APK Release (R8 Shrink, Zero-Compose)..." -ForegroundColor Cyan
Push-Location $wearDir
try {
    $localGradle = Join-Path $env:TEMP "gradle-8.9-extract\gradle-8.9\bin\gradle.bat"
    if (Test-Path $localGradle) {
        & $localGradle testReleaseUnitTest assembleRelease --no-daemon
    } else {
        & ".\gradlew.bat" testReleaseUnitTest assembleRelease --no-daemon
    }
    if ($LASTEXITCODE -ne 0) {
        throw "Bien dich Gradle that bai voi ma loi $LASTEXITCODE"
    }
} finally {
    Pop-Location
}

$apkSource = Join-Path $wearDir "app\build\outputs\apk\release\app-release.apk"
if (-not (Test-Path $apkSource)) {
    throw "Khong tim thay file APK tai $apkSource"
}

New-Item -ItemType Directory -Force -Path $distDir | Out-Null
$apkDest = Join-Path $distDir "Watch6iOSBridge-wear.apk"
Copy-Item -Path $apkSource -Destination $apkDest -Force

$bytes = (Get-Item $apkDest).Length
$sizeKb = [math]::Round($bytes / 1KB, 1)
$sizeMb = [math]::Round($bytes / 1MB, 3)
Write-Host "THANH CONG! Da xuat file APK Release ($sizeKb KB / $sizeMb MB): $apkDest" -ForegroundColor Green
