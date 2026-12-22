# Runs the Convert backend distribution as a WinSW service process.
# Configuration comes from C:\ProgramData\ConvertMesh\node.env (KEY=VALUE lines).
$ErrorActionPreference = 'Stop'
$home = if ($env:CONVERT_MESH_HOME) { $env:CONVERT_MESH_HOME } else { Join-Path $env:ProgramData 'ConvertMesh' }
$envFile = Join-Path $home 'node.env'
if (Test-Path $envFile) {
  foreach ($line in Get-Content $envFile) {
    $trimmed = $line.Trim()
    if ($trimmed -eq '' -or $trimmed.StartsWith('#')) { continue }
    $idx = $trimmed.IndexOf('=')
    if ($idx -gt 0) {
      $name = $trimmed.Substring(0, $idx).Trim()
      $value = $trimmed.Substring($idx + 1).Trim()
      [Environment]::SetEnvironmentVariable($name, $value, 'Process')
    }
  }
}
if (-not $env:MESH_IDENTITY_FILE) { $env:MESH_IDENTITY_FILE = Join-Path $home 'data\node-identity.json' }
if (-not $env:LOCAL_STORAGE_DIR) { $env:LOCAL_STORAGE_DIR = Join-Path $home 'data\uploads' }
if (-not $env:LOG_DIR) { $env:LOG_DIR = Join-Path $home 'logs' }
New-Item -ItemType Directory -Force -Path (Split-Path $env:MESH_IDENTITY_FILE) | Out-Null
New-Item -ItemType Directory -Force -Path $env:LOCAL_STORAGE_DIR | Out-Null
$batch = Join-Path $home 'app\bin\backend.bat'
if (-not (Test-Path $batch)) { Write-Error "Backend distribution not found: $batch"; exit 1 }
& cmd.exe /c "`"$batch`""
exit $LASTEXITCODE
