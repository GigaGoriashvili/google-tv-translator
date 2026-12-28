param(
    [Parameter(Mandatory = $true)]
    [string]$TvIp,
    [switch]$SkipBuild
)

$ErrorActionPreference = "Stop"
$PackageName = "ge.gtv.translator"
$A11yComponent = "$PackageName/$PackageName.accessibility.TranslatorAccessibilityService"
$Target = if ($TvIp -match ":\d+$") { $TvIp } else { "$($TvIp):5555" }
$ApkPath = Join-Path $PSScriptRoot "..\app\build\outputs\apk\debug\app-debug.apk"

if (-not $env:ANDROID_HOME -and (Test-Path "$env:LOCALAPPDATA\Android\Sdk")) {
    $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
}

if (-not $SkipBuild) {
    Write-Host "==> Building debug APK..." -ForegroundColor Cyan
    Push-Location (Join-Path $PSScriptRoot "..")
    try {
        & .\gradlew.bat assembleDebug
        if ($LASTEXITCODE -ne 0) { throw "Gradle build failed with exit code $LASTEXITCODE" }
    } finally {
        Pop-Location
    }
}

if (-not (Test-Path $ApkPath)) {
    throw "APK not found at $ApkPath"
}

Write-Host "==> Connecting to $Target..." -ForegroundColor Cyan
adb connect $Target
if ($LASTEXITCODE -ne 0) { throw "adb connect failed" }

Write-Host "==> Installing APK..." -ForegroundColor Cyan
adb -s $Target install -r $ApkPath
if ($LASTEXITCODE -ne 0) { throw "adb install failed" }

Write-Host "==> Granting one-time permissions (RECORD_AUDIO + PROJECT_MEDIA + APP_AUTO_START)..." -ForegroundColor Cyan
adb -s $Target shell pm grant $PackageName android.permission.RECORD_AUDIO
adb -s $Target shell cmd appops set --user 0 $PackageName PROJECT_MEDIA allow
adb -s $Target shell cmd appops set --user 0 $PackageName APP_AUTO_START allow

Write-Host "==> Ensuring package is in TCL TGuard KillWhiteList..." -ForegroundColor Cyan
$tguardDump = adb -s $Target shell dumpsys activity service com.tcl.guard/.memorymanager.TGuardService
if ($tguardDump -match "KillWhiteList:\s+$PackageName(\s|$)") {
    Write-Host "    Already whitelisted in TGuardService." -ForegroundColor DarkGray
} else {
    adb -s $Target shell dumpsys activity service com.tcl.guard/.memorymanager.TGuardService --ma mKillWhiteList $PackageName
}

Write-Host "==> Enabling AccessibilityService (cycling to clear crashed state)..." -ForegroundColor Cyan
$existing = (adb -s $Target shell settings get secure enabled_accessibility_services).Trim()
if ([string]::IsNullOrWhiteSpace($existing) -or $existing -eq "null") {
    $updated = $A11yComponent
} elseif ($existing -split ":" -contains $A11yComponent) {
    $updated = $existing
} else {
    $updated = "$existing`:$A11yComponent"
}
adb -s $Target shell settings put secure accessibility_enabled 0
adb -s $Target shell settings delete secure enabled_accessibility_services
Start-Sleep -Seconds 1
adb -s $Target shell settings put secure enabled_accessibility_services $updated
adb -s $Target shell settings put secure accessibility_enabled 1

Write-Host "==> Adding to Doze whitelist..." -ForegroundColor Cyan
adb -s $Target shell dumpsys deviceidle whitelist "+$PackageName"

Write-Host "==> Verifying PROJECT_MEDIA, APP_AUTO_START, TGuard whitelist, and Accessibility binding..." -ForegroundColor Cyan
adb -s $Target shell cmd appops get --user 0 $PackageName
adb -s $Target shell dumpsys activity service com.tcl.guard/.memorymanager.TGuardService | Select-String -Pattern $PackageName
Start-Sleep -Seconds 2
adb -s $Target shell dumpsys accessibility | Select-String -Pattern "Bound services|Enabled services|Crashed services|$PackageName" -Context 0,3

Write-Host "==> Done! Ready for Stage 1 testing." -ForegroundColor Green
