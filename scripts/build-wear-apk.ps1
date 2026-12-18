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

Write-Host "Dang chay Unit Test va bien dich APK Wear OS..." -ForegroundColor Cyan
Push-Location $wearDir
try {
    $localGradle = Join-Path $env:TEMP "gradle-8.9-extract\gradle-8.9\bin\gradle.bat"
    if (Test-Path $localGradle) {
        & $localGradle testDebugUnitTest assembleDebug --no-daemon
    } else {
        & ".\gradlew.bat" testDebugUnitTest assembleDebug --no-daemon
    }
    if ($LASTEXITCODE -ne 0) {
        throw "Bien dich Gradle that bai voi ma loi $LASTEXITCODE"
    }
} finally {
    Pop-Location
}

$apkSource = Join-Path $wearDir "app\build\outputs\apk\debug\app-debug.apk"
if (-not (Test-Path $apkSource)) {
    throw "Khong tim thay file APK tai $apkSource"
}

New-Item -ItemType Directory -Force -Path $distDir | Out-Null
$apkDest = Join-Path $distDir "Watch6iOSBridge-wear.apk"
Copy-Item -Path $apkSource -Destination $apkDest -Force

$sizeMb = [math]::Round((Get-Item $apkDest).Length / 1MB, 2)
Write-Host "THANH CONG! Da xuat file APK ($sizeMb MB): $apkDest" -ForegroundColor Green
