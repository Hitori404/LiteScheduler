[CmdletBinding()]
param([switch]$TestProject)

$ErrorActionPreference = 'Stop'
$project = if ($TestProject) { 'litescheduler-it' } else { 'litescheduler-console' }
$state = "$PSScriptRoot/.litescheduler/$project"
if (Test-Path -LiteralPath "$state.pid") {
    $identity = Get-Content -LiteralPath "$state.pid"
    $admin = Get-Process -Id ([int]$identity[0]) -ErrorAction SilentlyContinue
    if ($admin -and $admin.ProcessName -eq 'java' -and $admin.StartTime.ToFileTimeUtc() -eq [long]$identity[1]) {
        # Stop-Process would skip Java shutdown hooks, including isolated benchmark cleanup.
        Set-Content -LiteralPath "$state.stop" -Value $admin.Id -Encoding ASCII
        if (!$admin.WaitForExit(120000)) { throw 'Admin is still shutting down. Check the local logs.' }
    }
    Remove-Item -LiteralPath "$state.pid"
}

Push-Location $PSScriptRoot
try {
    docker compose -p $project -f compose.yaml -f compose.console.yaml --profile extra down
    if ($LASTEXITCODE) { throw 'Compose shutdown failed' }
} finally {
    Pop-Location
}
