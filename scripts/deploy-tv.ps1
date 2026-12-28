param(
    [Parameter(Mandatory = $true)]
    [string]$TvIp,
    [switch]$SkipBuild,
    [switch]$Release,
    [switch]$VerifyOnly
)

$ErrorActionPreference = "Stop"
$PackageName = "ge.gtv.translator"
$A11yComponent = "$PackageName/$PackageName.accessibility.TranslatorAccessibilityService"
$Target = if ($TvIp -match ":\d+$") { $TvIp } else { "$($TvIp):5555" }
$Variant = if ($Release) { "release" } else { "debug" }
$ApkPath = Join-Path $PSScriptRoot "..\app\build\outputs\apk\$Variant\app-$Variant.apk"

if (-not $env:ANDROID_HOME -and (Test-Path "$env:LOCALAPPDATA\Android\Sdk")) {
    $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
}

Write-Host "==> Connecting to $Target..." -ForegroundColor Cyan
adb connect $Target
if ($LASTEXITCODE -ne 0) { throw "adb connect failed" }

if (-not $VerifyOnly) {
    if (-not $SkipBuild) {
        $gradleTask = if ($Release) { "assembleRelease" } else { "assembleDebug" }
        Write-Host "==> Building $Variant APK ($gradleTask)..." -ForegroundColor Cyan
        Push-Location (Join-Path $PSScriptRoot "..")
        try {
            & .\gradlew.bat $gradleTask
            if ($LASTEXITCODE -ne 0) { throw "Gradle build failed with exit code $LASTEXITCODE" }
        } finally {
            Pop-Location
        }
    }

    if (-not (Test-Path $ApkPath)) {
        throw "APK not found at $ApkPath"
    }

    Write-Host "==> Installing $Variant APK..." -ForegroundColor Cyan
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
    Start-Sleep -Seconds 2
}

Write-Host "==> Verifying permissions, TGuard whitelist, Doze whitelist, and Accessibility binding..." -ForegroundColor Cyan
adb -s $Target shell cmd appops get --user 0 $PackageName
Write-Host "--- TGuard KillWhiteList ---" -ForegroundColor DarkGray
adb -s $Target shell dumpsys activity service com.tcl.guard/.memorymanager.TGuardService | Select-String -Pattern $PackageName
Write-Host "--- Doze whitelist ---" -ForegroundColor DarkGray
adb -s $Target shell dumpsys deviceidle whitelist | Select-String -Pattern $PackageName
Write-Host "--- Accessibility ---" -ForegroundColor DarkGray
adb -s $Target shell dumpsys accessibility | Select-String -Pattern "Bound services|Enabled services|Crashed services|$PackageName" -Context 0,3

Write-Host "==> Done! ($Variant / VerifyOnly=$VerifyOnly)" -ForegroundColor Green
