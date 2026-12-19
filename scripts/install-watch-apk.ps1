$ErrorActionPreference = "Stop"

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$rootDir = Split-Path -Parent $scriptDir
$apkPath = Join-Path $rootDir "dist\Watch6iOSBridge-wear.apk"

if (-not (Test-Path $apkPath)) {
    Write-Host "Chua tim thay file APK. Hay chay .\scripts\build-wear-apk.ps1 truoc." -ForegroundColor Red
    exit 1
}

function Find-Adb {
    $candidates = @(
        "C:\Users\NGOC\AppData\Local\Android\Sdk\platform-tools\adb.exe",
        "C:\Users\NGOC\Downloads\Compressed\platform-tools-latest-windows\platform-tools\adb.exe",
        "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
    )
    foreach ($c in $candidates) {
        if (Test-Path $c) { return $c }
    }
    $cmd = Get-Command adb -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    return $null
}

$adb = Find-Adb
if (-not $adb) {
    Write-Host "Khong tim thay adb.exe tren may tinh!" -ForegroundColor Red
    exit 1
}

Write-Host "=== CAI DAT WATCH6 IOS BRIDGE LEN GALAXY WATCH 6 ===" -ForegroundColor Cyan
Write-Host "Su dung ADB: $adb" -ForegroundColor DarkGray
Write-Host ""
Write-Host "Tren Galaxy Watch 6, hay lam theo thu tu sau:" -ForegroundColor Yellow
Write-Host "  1. Mo Cai dat > Thong tin dong ho > Thong tin phan mem -> Cham 7 lan vao 'So hieu ban tao' (Build number) de mo Che do nha phat trien."
Write-Host "  2. Quay lai Cai dat > Tuy chon nha phat trien -> Bat 'Go loi ADB' va 'Go loi khong day' (Wireless debugging)."
Write-Host "  3. Dam bao Watch 6 va may tinh dang dung chung 1 mang Wi-Fi."
Write-Host ""

$devicesOut = & $adb devices
$activeSerials = @()
foreach ($line in $devicesOut) {
    if ($line -match "^(\S+)\s+device(\s|$)") {
        $activeSerials += $Matches[1]
    }
}

$targetSerial = $null
if ($activeSerials.Count -gt 0) {
    $ipSerial = $activeSerials | Where-Object { $_ -match "^\d+\.\d+\.\d+\.\d+:\d+$" } | Select-Object -First 1
    if ($ipSerial) {
        $targetSerial = $ipSerial
    } else {
        $targetSerial = $activeSerials[0]
    }
    Write-Host "Da phat hien thiet bi ADB: $targetSerial" -ForegroundColor Green
} else {
    $pairAddr = Read-Host "Nhap IP:Port ghep doi (VD: 192.168.1.50:37123) [Bo trong neu da ghep doi]"
    if (-not [string]::IsNullOrWhiteSpace($pairAddr)) {
        $pairCode = Read-Host "Nhap ma ghep doi 6 so tren dong ho"
        Write-Host "Dang ghep doi ADB..." -ForegroundColor Cyan
        & $adb pair $pairAddr.Trim() $pairCode.Trim()
        if ($LASTEXITCODE -ne 0) {
            Write-Host "Ghep doi that bai. Hay kiem tra lai IP:Port va ma 6 so." -ForegroundColor Red
            exit 1
        }
    }

    $connectAddr = Read-Host "Nhap IP:Port ket noi (o man hinh Go loi khong day, VD: 192.168.1.50:41234)"
    if (-not [string]::IsNullOrWhiteSpace($connectAddr)) {
        $targetSerial = $connectAddr.Trim()
        Write-Host "Dang ket noi toi Watch 6 ($targetSerial)..." -ForegroundColor Cyan
        & $adb connect $targetSerial
        if ($LASTEXITCODE -ne 0) {
            Write-Host "Ket noi ADB that bai." -ForegroundColor Red
            exit 1
        }
    }
}

if (-not $targetSerial) {
    Write-Host "Khong co thiet bi ADB nao dang ket noi!" -ForegroundColor Red
    exit 1
}

Write-Host ""
Write-Host "Dang cai dat Watch6iOSBridge-wear.apk len Galaxy Watch 6 ($targetSerial)..." -ForegroundColor Cyan
& $adb -s $targetSerial install -r $apkPath
if ($LASTEXITCODE -ne 0) {
    Write-Host "Cai dat APK that bai!" -ForegroundColor Red
    exit 1
}

Write-Host "Dang cap quyen Bluetooth, Thong bao, Cam bien va Bo qua toi uu pin..." -ForegroundColor Cyan
$pkg = "com.nlstudio.watch6bridge"
$perms = @(
    "android.permission.BLUETOOTH_CONNECT",
    "android.permission.BLUETOOTH_ADVERTISE",
    "android.permission.BLUETOOTH_SCAN",
    "android.permission.POST_NOTIFICATIONS",
    "android.permission.BODY_SENSORS",
    "android.permission.ACTIVITY_RECOGNITION",
    "android.permission.health.READ_HEART_RATE"
)
foreach ($p in $perms) {
    & $adb -s $targetSerial shell pm grant $pkg $p 2>$null
}
& $adb -s $targetSerial shell dumpsys deviceidle whitelist "+$pkg" | Out-Null
& $adb -s $targetSerial shell appops set $pkg SYSTEM_ALERT_WINDOW allow 2>$null
& $adb -s $targetSerial shell appops set $pkg USE_FULL_SCREEN_INTENT allow 2>$null
& $adb -s $targetSerial shell settings put system enable_notification_without_tap_or_tilt 1 2>$null
Write-Host "Dang bien dich AOT (speed) toi uu hoa native ARM64 tren dong ho..." -ForegroundColor Cyan
& $adb -s $targetSerial shell cmd package compile -m speed -f $pkg | Out-Null

Write-Host "Dang mo ung dung Watch6 iOS Bridge tren dong ho..." -ForegroundColor Cyan
& $adb -s $targetSerial shell input keyevent KEYCODE_WAKEUP
& $adb -s $targetSerial shell am start -n "$pkg/.MainActivity"

Write-Host ""
Write-Host "HOAN TAT! Hay nhin len Galaxy Watch 6 va cap quyen cho ung dung." -ForegroundColor Green
