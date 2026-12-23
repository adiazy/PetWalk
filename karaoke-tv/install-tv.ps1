# Builds Karaoke TV, installs it on the TV over Wi-Fi and opens it.
# Usage (from the karaoke-tv folder):  .\install-tv.ps1
#        or for another TV:            .\install-tv.ps1 -Tv 192.168.12.50
param(
    [string]$Tv = "192.168.12.199"
)

$ErrorActionPreference = "Stop"
$device = if ($Tv -like "*:*") { $Tv } else { "${Tv}:5555" }

# Find adb (installed with Android Studio).
$platformTools = Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools"
if (-not (Get-Command adb -ErrorAction SilentlyContinue)) {
    if (-not (Test-Path (Join-Path $platformTools "adb.exe"))) {
        Write-Host "adb not found. In Android Studio: Settings > Android SDK > SDK Tools > tick 'Android SDK Platform-Tools'." -ForegroundColor Red
        exit 1
    }
    $env:Path += ";$platformTools"
}

# The Android build needs Java 17-21: older ones (Java 8) can't run the Android plugin, and
# newer ones (Java 25) are too new for this Gradle/Kotlin. Otherwise use Android Studio's Java.
function Get-JavaMajor([string]$javaExe) {
    if (-not $javaExe -or -not (Test-Path $javaExe)) { return 0 }
    # java -version writes to stderr, which "Stop" would turn into a fatal error.
    $ErrorActionPreference = "Continue"
    $line = (& $javaExe -version 2>&1 | Select-Object -First 1 | Out-String).Trim()
    if ($line -match 'version "1\.(\d+)') { return [int]$Matches[1] }   # 1.8.0_x = Java 8
    if ($line -match 'version "(\d+)') { return [int]$Matches[1] }
    return 0
}
$currentJava = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME "bin\java.exe" } else { (Get-Command java -ErrorAction SilentlyContinue).Source }
function Test-JavaOk([int]$major) { $major -ge 17 -and $major -le 21 }
if (-not (Test-JavaOk (Get-JavaMajor $currentJava))) {
    # Where Android Studio (or JetBrains) keeps a suitable Java: the usual install folders, the
    # install location Windows recorded for Android Studio, Toolbox installs and ~\.jdks downloads.
    $candidates = @(
        "$env:ProgramFiles\Android\Android Studio\jbr",
        "$env:ProgramFiles\Android\Android Studio\jre",
        "$env:LOCALAPPDATA\Programs\Android Studio\jbr",
        "${env:ProgramFiles(x86)}\Android\Android Studio\jbr"
    )
    $uninstallKeys = "HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\*",
        "HKLM:\SOFTWARE\WOW6432Node\Microsoft\Windows\CurrentVersion\Uninstall\*",
        "HKCU:\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\*"
    $candidates += Get-ItemProperty $uninstallKeys -ErrorAction SilentlyContinue |
        Where-Object { $_.DisplayName -like "Android Studio*" -and $_.InstallLocation } |
        ForEach-Object { Join-Path $_.InstallLocation "jbr" }
    $candidates += Get-ChildItem "$env:LOCALAPPDATA\JetBrains\Toolbox\apps", "$HOME\.jdks" -Filter java.exe -Recurse -Depth 6 -ErrorAction SilentlyContinue |
        ForEach-Object { $_.Directory.Parent.FullName }
    $studioJava = $candidates | Where-Object { $_ } |
        Where-Object { Test-JavaOk (Get-JavaMajor (Join-Path $_ "bin\java.exe")) } | Select-Object -First 1
    if (-not $studioJava) {
        Write-Host "Java 17-21 is needed (found: $currentJava) and Android Studio's Java wasn't found." -ForegroundColor Red
        Write-Host "Set it with:  `$env:JAVA_HOME = '<Android Studio folder>\jbr'  and run this script again." -ForegroundColor Yellow
        exit 1
    }
    Write-Host "Using Android Studio's Java ($studioJava)" -ForegroundColor DarkGray
    $env:JAVA_HOME = $studioJava
}

Write-Host "1/4 Connecting to the TV at $device ..." -ForegroundColor Cyan
adb connect $device | Out-Host
$state = (adb -s $device get-state 2>&1) -join " "
if ($state -notmatch "device") {
    Write-Host "The TV isn't ready ($state)." -ForegroundColor Red
    Write-Host "Accept the 'Allow USB debugging?' prompt on the TV (tick 'Always allow') and run this script again." -ForegroundColor Yellow
    exit 1
}

Write-Host "2/4 Building the app ..." -ForegroundColor Cyan
& "$PSScriptRoot\gradlew.bat" -p $PSScriptRoot :app:assembleDebug
if ($LASTEXITCODE -ne 0) { Write-Host "Build failed; see the errors above." -ForegroundColor Red; exit 1 }

$apk = Join-Path $PSScriptRoot "app\build\outputs\apk\debug\app-debug.apk"
Write-Host "3/4 Installing on the TV (can take 30 seconds over Wi-Fi) ..." -ForegroundColor Cyan
$result = (adb -s $device install -r $apk 2>&1) -join "`n"
Write-Host $result
if ($result -notmatch "Success") {
    Write-Host "Install failed. Copy the message above and send it to Claude." -ForegroundColor Red
    exit 1
}

# Use the app ID the build actually produced (it may differ from com.karaoketv).
$metadata = Join-Path $PSScriptRoot "app\build\outputs\apk\debug\output-metadata.json"
$package = (Get-Content $metadata -Raw | ConvertFrom-Json).applicationId
Write-Host "4/4 Opening Karaoke TV ($package) ..." -ForegroundColor Cyan

# On TVs with several profiles, "adb install" can land in a profile that isn't the one on screen
# (on this TV: installed for user 10, while user 0 is in use). Enable it for every profile.
$users = adb -s $device shell pm list users 2>&1 |
    Select-String 'UserInfo\{(\d+):' | ForEach-Object { $_.Matches[0].Groups[1].Value }
foreach ($u in $users) {
    adb -s $device shell pm install-existing --user $u $package 2>&1 | Out-Null
}

# The screen to open, as listed in the APK (falls back to the usual MainActivity).
$activity = "$package/.MainActivity"
$aapt = Get-ChildItem (Join-Path $env:LOCALAPPDATA "Android\Sdk\build-tools") -Recurse -Filter aapt.exe -ErrorAction SilentlyContinue |
    Sort-Object FullName -Descending | Select-Object -First 1
if ($aapt) {
    $launchable = & $aapt.FullName dump badging $apk 2>&1 | Select-String "leanback-launchable-activity: name='([^']+)'"
    if ($launchable) { $activity = "$package/" + $launchable.Matches[0].Groups[1].Value }
}

# Try the profile on screen first, then each profile explicitly.
$opened = $false
foreach ($target in @("current") + $users) {
    $start = (adb -s $device shell am start --user $target -n $activity 2>&1) -join "`n"
    if ($start -notmatch "Error|Exception") { $opened = $true; $user = $target; break }
}
$activity = if ($opened) { $activity } else { $null }
if (-not $activity) {
    Write-Host "The TV has $package installed but could not be opened in any profile. Diagnostics:" -ForegroundColor Red

    Write-Host "`n--- Manifest on this PC ---" -ForegroundColor Yellow
    Select-String -Path (Join-Path $PSScriptRoot "app\src\main\AndroidManifest.xml") -Pattern "activity|category|<application" |
        ForEach-Object { "{0}: {1}" -f $_.LineNumber, $_.Line.Trim() } | Out-Host

    Write-Host "`n--- Local changes (git status) ---" -ForegroundColor Yellow
    git -C $PSScriptRoot status --short | Out-Host

    if ($aapt) {
        Write-Host "`n--- Inside the built APK ---" -ForegroundColor Yellow
        & $aapt.FullName dump badging $apk 2>&1 | Select-String "package:|launchable|leanback|sdkVersion" | Out-Host
    }

    Write-Host "`n--- On the TV ---" -ForegroundColor Yellow
    adb -s $device shell dumpsys package $package 2>&1 |
        Select-String "karaoketv/|versionName|minSdk|targetSdk|User \d|installed=" | Select-Object -First 25 | Out-Host
    adb -s $device shell getprop ro.build.version.release | ForEach-Object { "Android version: $_" } | Out-Host
    Write-Host "`n--- Profiles on the TV ---" -ForegroundColor Yellow
    adb -s $device shell pm list users | Out-Host
    adb -s $device shell dumpsys activity activities 2>&1 | Select-String "mCurrentUser|mResumedActivity" | Select-Object -First 3 | Out-Host

    Write-Host "`nCopy everything above and send it to Claude." -ForegroundColor Yellow
    exit 1
}

Write-Host "Done! Karaoke TV is open on the TV (profile $user)." -ForegroundColor Green
