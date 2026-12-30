# Puts the program "hand" on this computer, so its AI agents can give jobs to hand on your phone.
#   irm https://hand.red9.me/get.ps1 | iex; hand link CODE      the code comes from hand's settings on the phone
$ErrorActionPreference = 'Stop'
$cpu = if ($env:PROCESSOR_ARCHITECTURE -eq 'ARM64') { 'arm64' } else { 'amd64' }
$to = Join-Path $env:LOCALAPPDATA 'hand'
New-Item -ItemType Directory -Force $to | Out-Null
Invoke-WebRequest "https://hand.red9.me/bin/hand-windows-$cpu.exe" -OutFile (Join-Path $to 'hand.exe') -UseBasicParsing
$path = [Environment]::GetEnvironmentVariable('Path', 'User')
if (($path -split ';') -notcontains $to) { [Environment]::SetEnvironmentVariable('Path', "$path;$to", 'User') }
$env:Path += ";$to"
Write-Host "hand is at $to\hand.exe"
