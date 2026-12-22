param([Parameter(Mandatory=$true)][string]$BackendDist, [string]$InstallDir = (Join-Path $env:ProgramData 'ConvertMesh'))
$ErrorActionPreference = 'Stop'
$principal = New-Object Security.Principal.WindowsPrincipal([Security.Principal.WindowsIdentity]::GetCurrent())
if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) { throw 'Run as Administrator.' }
$exe = Join-Path $InstallDir 'ConvertMeshNode.exe'
$backup = Join-Path $InstallDir ("backup-" + (Get-Date -Format 'yyyyMMdd-HHmmss'))
if (Test-Path $exe) { & $exe stop 2>$null | Out-Null }
New-Item -ItemType Directory -Force -Path $backup | Out-Null
Copy-Item -Recurse -Force (Join-Path $InstallDir 'app') $backup -ErrorAction SilentlyContinue
Copy-Item -Recurse -Force (Join-Path $BackendDist '*') (Join-Path $InstallDir 'app')
if (Test-Path $exe) { & $exe start }
Write-Host "Updated. Previous app copy: $backup"
