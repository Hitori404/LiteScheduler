[CmdletBinding()]
param([switch]$TestProject)

$ErrorActionPreference = 'Stop'
$project = if ($TestProject) { 'litescheduler-it' } else { 'litescheduler-console' }

Push-Location "$PSScriptRoot/frontend"
try {
    npm.cmd ci --registry=https://registry.npmjs.org --no-audit --no-fund
    if ($LASTEXITCODE) { throw 'Dependency installation failed' }
    npm.cmd run build
    if ($LASTEXITCODE) { throw 'Frontend build failed' }
} finally {
    Pop-Location
}

Push-Location $PSScriptRoot
try {
    .\mvnw.cmd -pl admin -DskipTests clean package
    if ($LASTEXITCODE) { throw 'Admin build failed' }
    docker compose -p $project -f compose.yaml -f compose.console.yaml build app-a runner-a
    if ($LASTEXITCODE) { throw 'Scheduler image build failed' }
} finally {
    Pop-Location
}
