<#
.SYNOPSIS
Installs the Convert Mesh server node as a Windows service (WinSW wrapper).
Requires: Administrator PowerShell, JDK 21, WinSW v3 executable, backend distribution (gradlew :backend:installDist).
.DESCRIPTION
Copies the backend distribution to %ProgramData%\ConvertMesh\app, writes a template node.env
(edit it with DATABASE_URL, SUPABASE_*, LIVEKIT_*, MESH_*), restricts the identity key ACL,
registers the ConvertMeshNode service with restart recovery and starts it.
#>
param(
  [Parameter(Mandatory=$true)][string]$BackendDist,
  [Parameter(Mandatory=$true)][string]$WinSwExe,
  [string]$InstallDir = (Join-Path $env:ProgramData 'ConvertMesh'),
  [int]$Port = 8080,
  [switch]$SkipStart
)
$ErrorActionPreference = 'Stop'
$principal = New-Object Security.Principal.WindowsPrincipal([Security.Principal.WindowsIdentity]::GetCurrent())
if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) { throw 'Run this script as Administrator.' }
if (-not (Test-Path $BackendDist)) { throw "Backend distribution not found: $BackendDist" }
if (-not (Test-Path $WinSwExe)) { throw "WinSW executable not found: $WinSwExe" }
$app = Join-Path $InstallDir 'app'
$data = Join-Path $InstallDir 'data'
$logs = Join-Path $InstallDir 'logs'
$svc = Join-Path $InstallDir 'service'
New-Item -ItemType Directory -Force -Path $InstallDir, $app, $data, $logs, $svc | Out-Null
Copy-Item -Recurse -Force (Join-Path $BackendDist '*') $app
Copy-Item -Force (Join-Path $PSScriptRoot 'service\run-node.ps1') $svc
Copy-Item -Force (Join-Path $PSScriptRoot 'service\ConvertMeshNode.xml') $InstallDir
Copy-Item -Force $WinSwExe (Join-Path $InstallDir 'ConvertMeshNode.exe')
$envFile = Join-Path $InstallDir 'node.env'
if (-not (Test-Path $envFile)) {
  @"
# Convert Mesh node configuration. Fill in external PostgreSQL/Supabase/LiveKit endpoints.
PORT=$Port
DATABASE_URL=jdbc:postgresql://db.example.invalid:5432/postgres
DATABASE_USER=postgres
DATABASE_PASSWORD=change-me
SUPABASE_URL=https://supabase.example.invalid
SUPABASE_ANON_KEY=
SUPABASE_SERVICE_ROLE_KEY=
PUBLIC_URL=http://localhost:$Port
STORAGE_MODE=local
MESH_ENABLED=true
MESH_NAME=Windows Node
MESH_REGION=default
MESH_BASE_URL=http://localhost:$Port
MESH_BOOTSTRAP_URLS=
MESH_IDENTITY_FILE=$data\node-identity.json
LOCAL_STORAGE_DIR=$data\uploads
SUPERADMIN_USERNAME=
"@ | Set-Content -Encoding UTF8 $envFile
  Write-Host "Created template $envFile - edit it before starting the service."
}
$identity = Join-Path $data 'node-identity.json'
if (Test-Path $identity) {
  & icacls $identity /inheritance:r /grant:r 'SYSTEM:(R,W)' 'Administrators:(R,W)' | Out-Null
}
Push-Location $InstallDir
try {
  & (Join-Path $InstallDir 'ConvertMeshNode.exe') stop 2>$null | Out-Null
  & (Join-Path $InstallDir 'ConvertMeshNode.exe') install
  if ($LASTEXITCODE -ne 0) { throw 'WinSW install failed' }
  # Recovery: 5s, 30s, 60s; reset failure counter after 24 hours.
  & sc.exe failure ConvertMeshNode reset= 86400 actions= restart/5000/restart/30000/restart/60000 | Out-Null
  & sc.exe config ConvertMeshNode start= auto | Out-Null
  if (-not $SkipStart) {
    & (Join-Path $InstallDir 'ConvertMeshNode.exe') start
    Write-Host "ConvertMeshNode started. Health: http://localhost:$Port/api/v1/health"
  }
} finally { Pop-Location }
