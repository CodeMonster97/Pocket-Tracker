#requires -Version 5.1
<#
.SYNOPSIS
  Runs the backend test suite and prints its output.

.DESCRIPTION
  Windows PowerShell can hang when a native command that spawns a child database
  process (embedded-postgres) is piped into another cmdlet, because the child
  inherits the pipe handle. This wrapper redirects the test run to a temp file
  and prints the file, which avoids the problem.

  Requires backend/node_modules to be installed (cd backend; npm install).
#>
param(
    [string]$Reporter = 'spec'
)

$ErrorActionPreference = 'Stop'
$backend = Join-Path (Split-Path -Parent $PSScriptRoot) 'backend'
$log = Join-Path $env:TEMP 'pocketfinder-backend-test.log'
$err = Join-Path $env:TEMP 'pocketfinder-backend-test.err'
Remove-Item $log, $err -ErrorAction SilentlyContinue

$nodeArgs = @('--test', '--test-concurrency=1', "--test-reporter=$Reporter", 'test/api.test.js')
$p = Start-Process -FilePath 'node' -ArgumentList $nodeArgs -WorkingDirectory $backend `
    -RedirectStandardOutput $log -RedirectStandardError $err -PassThru -WindowStyle Hidden
if (-not $p.WaitForExit(180000)) {
    try { $p.Kill() } catch {}
    Write-Error 'Backend tests did not finish within 180 s.'
    exit 1
}
if (Test-Path $log) { Get-Content $log }
if ((Test-Path $err) -and (Get-Item $err).Length -gt 0) {
    Write-Host '--- stderr ---'
    Get-Content $err
}
exit $p.ExitCode
