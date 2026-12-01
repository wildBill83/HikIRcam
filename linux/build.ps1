# Builds dist\ircam_<version>_amd64.deb from Windows using WSL:  pwsh linux\build.ps1
# Ubuntu 22.04 is the default build host: its glibc (2.35) keeps the package
# installable on Ubuntu 22.04+, Debian 12+, Mint 21+ and Pop!_OS 22.04+.
param([string]$Distro = 'Ubuntu-22.04')
$ErrorActionPreference = 'Stop'
wsl -d $Distro --cd $PSScriptRoot -- bash ./build.sh
if ($LASTEXITCODE) { throw "Linux build failed ($LASTEXITCODE)" }
