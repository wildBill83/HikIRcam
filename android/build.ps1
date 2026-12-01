# Builds the debug APK and copies it to ..\dist\IRCam.apk.
#   pwsh android\build.ps1            build
#   pwsh android\build.ps1 -Install   build and install on the phone connected over USB (adb)
param([switch]$Install)
$ErrorActionPreference = 'Stop'
$tc = "$env:LOCALAPPDATA\IRCam\toolchain"
if (-not $env:JAVA_HOME) { $env:JAVA_HOME = (Get-ChildItem "$tc\jdk-extract" -Directory | Select-Object -First 1).FullName }
if (-not $env:ANDROID_HOME) { $env:ANDROID_HOME = "$tc\android-sdk" }
$cache = "$env:LOCALAPPDATA\IRCam\android-build\.gradle"

Push-Location $PSScriptRoot
try {
    & .\gradlew.bat assembleDebug --project-cache-dir $cache
    if ($LASTEXITCODE) { throw "Gradle build failed" }
} finally { Pop-Location }

$apk = "$env:LOCALAPPDATA\IRCam\android-build\app\outputs\apk\debug\app-debug.apk"
$dist = Join-Path $PSScriptRoot "..\dist"
New-Item -ItemType Directory -Force $dist | Out-Null
Copy-Item $apk "$dist\IRCam.apk" -Force
Write-Host "APK: $(Resolve-Path "$dist\IRCam.apk")"

if ($Install) {
    & "$env:ANDROID_HOME\platform-tools\adb.exe" install -r "$dist\IRCam.apk"
}
