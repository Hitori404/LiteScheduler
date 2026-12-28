[CmdletBinding()]
param([switch]$TestProject, [switch]$Rebuild)

$ErrorActionPreference = 'Stop'
$project = if ($TestProject) { 'litescheduler-it' } else { 'litescheduler-console' }
$compose = @('compose', '-p', $project, '-f', 'compose.yaml', '-f', 'compose.console.yaml')
$state = "$PSScriptRoot/.litescheduler/$project"
Push-Location $PSScriptRoot
try {
    if ([Net.NetworkInformation.IPGlobalProperties]::GetIPGlobalProperties().GetActiveTcpListeners().Port -contains 8090) {
        throw 'Port 8090 is already in use. Stop the active Admin before starting.'
    }
    $image = docker image ls -q "${project}:console"
    if ($LASTEXITCODE) { throw 'Docker is unavailable' }
    $runner = docker image ls -q "${project}:runner"
    if ($Rebuild -or !$image -or !$runner -or !(Test-Path -LiteralPath admin/target/admin.jar)) {
        & "$PSScriptRoot/build.ps1" -TestProject:$TestProject
    }
    try {
        docker @compose up -d --no-build --wait --wait-timeout 75 program-s3
        if ($LASTEXITCODE) { throw 'Object storage startup failed' }
    } catch {
        Write-Warning 'Object storage unavailable. Simulated jobs and benchmarks can still run. Check program-s3 and seaweedfs.'
    }
    docker @compose up -d --no-build --wait --wait-timeout 180 app-a app-b
    if ($LASTEXITCODE) { throw 'Compose startup failed. Check Docker and db-init logs.' }

    # Capture the two fixed-length values in memory. Neither appears in process arguments or files.
    $secrets = docker @compose run --rm --no-deps -T --entrypoint cat credentials /run/admin-client/password /run/db-client/console.token
    if ($LASTEXITCODE -or $secrets -isnot [string] -or $secrets -cnotmatch '^[a-f0-9]{96}$') {
        throw 'Console credentials unavailable'
    }
    [void][IO.Directory]::CreateDirectory("$PSScriptRoot/.litescheduler")
    if (Test-Path -LiteralPath "$state.stop") { Remove-Item -LiteralPath "$state.stop" }
    $settings = @{
        SPRING_DATASOURCE_URL = 'jdbc:mysql://127.0.0.1:13306/lite_scheduler?serverTimezone=UTC&characterEncoding=UTF-8&allowPublicKeyRetrieval=true&connectTimeout=2000&socketTimeout=5000'
        SPRING_DATASOURCE_USERNAME = 'console_reader'
        SPRING_DATASOURCE_PASSWORD = $secrets.Substring(0,48)
        CONSOLE_TOKEN = $secrets.Substring(48)
        CONSOLE_PROJECT = $project
        LITE_IMAGE = "${project}:console"
    }
    $previous = @{}
    try {
        foreach ($key in $settings.Keys) {
            $previous[$key] = [Environment]::GetEnvironmentVariable($key)
            [Environment]::SetEnvironmentVariable($key, $settings[$key])
        }
        $admin = Start-Process java -ArgumentList '-Duser.timezone=UTC','-jar','admin/target/admin.jar' `
            -WorkingDirectory $PSScriptRoot -WindowStyle Hidden -PassThru `
            -RedirectStandardOutput "$state.log" -RedirectStandardError "$state.err"
    } finally {
        foreach ($key in $previous.Keys) {
            [Environment]::SetEnvironmentVariable($key, $previous[$key])
        }
    }
    Set-Content -LiteralPath "$state.pid" -Value @($admin.Id, $admin.StartTime.ToFileTimeUtc()) -Encoding ASCII
    $deadline = [DateTime]::UtcNow.AddSeconds(90)
    while (!$admin.HasExited -and [DateTime]::UtcNow -lt $deadline) {
        try {
            if ((Invoke-RestMethod -Uri 'http://127.0.0.1:8090/api/admin/ready' -TimeoutSec 2).ready) {
                Write-Host 'LiteScheduler is ready at http://localhost:8090'
                return
            }
        } catch {}
        Start-Sleep -Milliseconds 500
    }
    throw 'Admin did not become ready. See the local .litescheduler logs.'
} finally {
    Pop-Location
}
