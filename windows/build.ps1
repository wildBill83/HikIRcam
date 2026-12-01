# Builds dist\IRCam.exe (single file). Run from anywhere:  pwsh windows\build.ps1
# The venv and PyInstaller work files live in %LOCALAPPDATA%\IRCam so OneDrive doesn't sync them.
$ErrorActionPreference = 'Stop'
$here = $PSScriptRoot
$work = "$env:LOCALAPPDATA\IRCam"
$venv = "$work\venv"
$py = "$venv\Scripts\python.exe"

if (-not (Test-Path $py)) { python -m venv $venv }
& $py -m pip install -q --upgrade pip
& $py -m pip install -q -r "$here\requirements.txt"

Push-Location $here
try {
    & $py -m PyInstaller --noconfirm --clean --onefile --windowed --name IRCam `
        --collect-data libusb_package `
        --workpath "$work\pyi-build" --specpath "$work\pyi-build" `
        --distpath "$here\..\dist" `
        run_ircam.py
} finally { Pop-Location }
Write-Host "Built: $(Resolve-Path "$here\..\dist\IRCam.exe")"
