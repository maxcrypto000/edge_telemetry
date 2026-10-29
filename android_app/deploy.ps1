# deploy.ps1 - Automated Android Deployment Script for "edge-it"
$adbPath = "C:\Users\maxbu\AppData\Local\Android\Sdk\platform-tools\adb.exe"
$apkPath = "$PSScriptRoot\app\build\outputs\apk\debug\app-debug.apk"

Write-Host "==================================================" -ForegroundColor Cyan
Write-Host "         edge-it Android USB Deployment           " -ForegroundColor Cyan
Write-Host "==================================================" -ForegroundColor Cyan

# 1. Check ADB device connection
Write-Host "[1/3] Checking connected Android devices via ADB..." -ForegroundColor Yellow
$devices = & $adbPath devices | Select-String -Pattern "device$"

if (-not $devices) {
    Write-Host "[ERROR] No authorized Android device detected!" -ForegroundColor Red
    Write-Host "Troubleshooting Checklist:" -ForegroundColor Yellow
    Write-Host "  1. Connect your phone to your laptop using a USB-C data cable."
    Write-Host "  2. On your phone: Go to Settings > Developer options > enable 'USB Debugging'."
    Write-Host "  3. Look at your phone screen: accept the 'Allow USB debugging?' popup (check 'Always allow')."
    Write-Host ""
    Write-Host "Press any key once your phone is connected to retry..."
    $null = $Host.UI.RawUI.ReadKey("NoEcho,IncludeKeyDown")
    $devices = & $adbPath devices | Select-String -Pattern "device$"
    if (-not $devices) {
        Write-Host "[FATAL] Still no device detected. Aborting." -ForegroundColor Red
        Exit 1
    }
}

Write-Host "[OK] Connected device detected: $devices" -ForegroundColor Green

# 2. Check / Build APK
if (-not (Test-Path $apkPath)) {
    Write-Host "[2/3] APK not found. Building debug APK with Gradle..." -ForegroundColor Yellow
    Set-Location $PSScriptRoot
    .\gradlew.bat assembleDebug
    if ($LASTEXITCODE -ne 0) {
        Write-Host "[FATAL] Gradle build failed." -ForegroundColor Red
        Exit 1
    }
} else {
    Write-Host "[2/3] APK found: $apkPath" -ForegroundColor Green
}

# 3. Install APK over USB via ADB
Write-Host "[3/3] Installing APK to phone (bypassing Google Advanced Protection via ADB)..." -ForegroundColor Yellow
& $adbPath install -r -d $apkPath

if ($LASTEXITCODE -eq 0) {
    Write-Host "[SUCCESS] App installed successfully!" -ForegroundColor Green
    Write-Host "Launching Edge-It app on phone..." -ForegroundColor Cyan
    & $adbPath shell am start -n com.example.edgeit/.MainActivity
    Write-Host ""
    Write-Host "Streaming live logs (Press Ctrl+C to exit logcat):" -ForegroundColor Gray
    & $adbPath logcat -v time -s EdgeIt_BLE:I EdgeIt_Camera:I
} else {
    Write-Host "[ERROR] Installation failed. Ensure 'Install via USB' is enabled in Developer Options." -ForegroundColor Red
}

