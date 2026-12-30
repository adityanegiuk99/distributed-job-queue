param([ValidateRange(1, 100)][int]$Vus = 5, [string]$Duration = '30s')
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin/java.exe' } else { (Get-Command java).Source }
$logs = Join-Path $root 'target/load-test'
New-Item -ItemType Directory -Force -Path $logs | Out-Null
$api = $null
$worker = $null
try {
    $apiJar = Join-Path $root 'api-service/target/api-service-0.1.0-SNAPSHOT.jar'
    $workerJar = Join-Path $root 'worker-service/target/worker-service-0.1.0-SNAPSHOT.jar'
    $api = Start-Process -FilePath $java -ArgumentList @('-jar', "`"$apiJar`"") -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput (Join-Path $logs 'api.log') -RedirectStandardError (Join-Path $logs 'api-error.log')
    $worker = Start-Process -FilePath $java -ArgumentList @('-jar', "`"$workerJar`"") -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput (Join-Path $logs 'worker.log') -RedirectStandardError (Join-Path $logs 'worker-error.log')
    $headers = @{ 'X-API-Key' = 'local-dev-api-key' }
    $deadline = (Get-Date).AddSeconds(60)
    $started = $false
    do {
        if ($api.HasExited -or $worker.HasExited) { throw 'An application exited; inspect target/load-test logs' }
        try {
            Invoke-RestMethod -Uri 'http://localhost:8080/dashboard/data' -Headers $headers | Out-Null
            $started = $true
        } catch { Start-Sleep -Seconds 1 }
    } while (-not $started -and (Get-Date) -lt $deadline)
    if (-not $started) { throw 'API startup timed out' }
    docker run --rm --mount "type=bind,source=$root,target=/work,readonly" grafana/k6:0.57.0 run `
        -e BASE_URL=http://host.docker.internal:8080 -e "VUS=$Vus" -e "DURATION=$Duration" /work/load-tests/jobs.js
    if ($LASTEXITCODE -ne 0) { throw 'k6 failed' }
} finally {
    if ($worker -and -not $worker.HasExited) { Stop-Process -Id $worker.Id }
    if ($api -and -not $api.HasExited) { Stop-Process -Id $api.Id }
}
