param([string]$InstallDir = (Join-Path $env:ProgramData 'ConvertMesh'), [switch]$RemoveData)
$ErrorActionPreference = 'Stop'
$exe = Join-Path $InstallDir 'ConvertMeshNode.exe'
if (Test-Path $exe) { & $exe stop 2>$null | Out-Null; & $exe uninstall 2>$null | Out-Null }
if ($RemoveData) { Remove-Item -Recurse -Force $InstallDir -ErrorAction SilentlyContinue }
else { Write-Host "Service removed. Data preserved in $InstallDir" }
