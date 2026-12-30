param(
    [ValidateRange(1, 10)][int]$WorkerCount = 1,
    [switch]$InjectDuplicates,
    [switch]$CrashRecovery
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin/java.exe' } else { (Get-Command java).Source }
$logs = Join-Path $root 'target/smoke'
New-Item -ItemType Directory -Force -Path $logs | Out-Null
$api = $null
$workers = @()

function Start-QueueWorker([int]$number) {
    $workerJar = Join-Path $root 'worker-service/target/worker-service-0.1.0-SNAPSHOT.jar'
    Start-Process -FilePath $java -ArgumentList @('-jar', "`"$workerJar`"") -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput (Join-Path $logs "worker-$number.log") -RedirectStandardError (Join-Path $logs "worker-$number-error.log")
}

function Assert-HttpStatus([int]$expected, [scriptblock]$request) {
    $actual = 0
    try { & $request | Out-Null }
    catch { if ($_.Exception.Response) { $actual = [int]$_.Exception.Response.StatusCode } else { throw } }
    if ($actual -ne $expected) { throw "Expected HTTP $expected, received $actual" }
}

try {
    $apiJar = Join-Path $root 'api-service/target/api-service-0.1.0-SNAPSHOT.jar'
    $api = Start-Process -FilePath $java -ArgumentList @('-jar', "`"$apiJar`"") -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput (Join-Path $logs 'api.log') -RedirectStandardError (Join-Path $logs 'api-error.log')
    $headers = @{ 'X-API-Key' = 'local-dev-api-key' }
    $deadline = (Get-Date).AddSeconds(60)
    $started = $false
    do {
        if ($api.HasExited) { throw 'API exited; inspect target/smoke/api.log' }
        try {
            Invoke-RestMethod -Uri 'http://localhost:8080/jobs?limit=1' -Headers $headers | Out-Null
            $started = $true
        } catch { Start-Sleep -Seconds 1 }
    } while (-not $started -and (Get-Date) -lt $deadline)
    if (-not $started) { throw 'API startup timed out; inspect target/smoke/api.log' }

    for ($i = 1; $i -le $WorkerCount; $i++) {
        $workers += Start-QueueWorker $i
    }
    $body = @{
        type = 'SIMULATED_EMAIL'
        payload = @{ recipient = 'demo@example.com'; subject = 'Welcome' }
        idempotencyKey = "smoke-$([guid]::NewGuid())"
    } | ConvertTo-Json -Depth 5
    $job = Invoke-RestMethod -Method Post -Uri 'http://localhost:8080/jobs' -Headers $headers -ContentType 'application/json' -Body $body
    $repeat = Invoke-RestMethod -Method Post -Uri 'http://localhost:8080/jobs' -Headers $headers -ContentType 'application/json' -Body $body
    if ($job.id -ne $repeat.id) { throw 'Idempotency failed' }
    Assert-HttpStatus 401 { Invoke-RestMethod -Uri 'http://localhost:8080/jobs' }
    $conflict = $body | ConvertFrom-Json
    $conflict.payload.subject = 'Different input'
    $conflictBody = $conflict | ConvertTo-Json -Depth 5
    Assert-HttpStatus 409 { Invoke-RestMethod -Method Post -Uri 'http://localhost:8080/jobs' -Headers $headers -ContentType 'application/json' -Body $conflictBody }
    $invalidBody = '{"type":"SIMULATED_EMAIL","payload":{"recipient":"invalid","subject":"Test"},"idempotencyKey":"invalid"}'
    Assert-HttpStatus 400 { Invoke-RestMethod -Method Post -Uri 'http://localhost:8080/jobs' -Headers $headers -ContentType 'application/json' -Body $invalidBody }
    $deadline = (Get-Date).AddSeconds(60)
    do {
        if ($workers | Where-Object HasExited) { throw 'A worker exited; inspect target/smoke/worker-*.log' }
        $current = Invoke-RestMethod -Uri "http://localhost:8080/jobs/$($job.id)" -Headers $headers
        if ($current.status -in @('SUCCEEDED', 'DEAD')) { break }
        Start-Sleep -Seconds 1
    } while ((Get-Date) -lt $deadline)
    if ($current.status -ne 'SUCCEEDED') { throw "Job ended or timed out with status $($current.status)" }
    Write-Output "PASS: job $($job.id) succeeded and duplicate submission reused its ID."
    $dashboard = Invoke-RestMethod -Uri 'http://localhost:8080/dashboard/data' -Headers $headers
    if (-not ($dashboard.workers | Where-Object live)) { throw 'Dashboard has no live workers' }
    if (-not ($dashboard.counts | Where-Object status -eq 'SUCCEEDED')) { throw 'Dashboard counts missing' }
    $page = Invoke-WebRequest -UseBasicParsing -Uri 'http://localhost:8080/dashboard.html'
    if ($page.StatusCode -ne 200) { throw 'Dashboard page unavailable' }
    Write-Output 'PASS: Dashboard page, job counts and worker liveness are available.'

    if ($InjectDuplicates) {
        $ids = @($job.id) * 20
        docker compose exec -T redis redis-cli RPUSH jobqueue:ids @ids | Out-Null
        if ($LASTEXITCODE -ne 0) { throw 'Could not inject duplicate IDs' }
        $deadline = (Get-Date).AddSeconds(60)
        do {
            if ($workers | Where-Object HasExited) { throw 'A worker exited during duplicate delivery' }
            $length = docker compose exec -T redis redis-cli LLEN jobqueue:ids
            if ($LASTEXITCODE -ne 0) { throw 'Could not inspect Redis queue' }
            if ([int]$length -eq 0) { break }
            Start-Sleep -Seconds 1
        } while ((Get-Date) -lt $deadline)
        if ([int]$length -ne 0) { throw 'Duplicate queue did not drain' }
        Start-Sleep -Seconds 1
        $current = Invoke-RestMethod -Uri "http://localhost:8080/jobs/$($job.id)" -Headers $headers
        if ($current.attempts -ne 1 -or $current.status -ne 'SUCCEEDED') { throw 'Duplicate delivery changed the job' }
        Write-Output "PASS: With $WorkerCount workers, 20 duplicate IDs left attempts at 1."
    }

    Add-Type -AssemblyName System.Drawing
    $bitmap = [System.Drawing.Bitmap]::new(2, 2)
    $stream = [System.IO.MemoryStream]::new()
    try {
        $bitmap.Save($stream, [System.Drawing.Imaging.ImageFormat]::Png)
        $image = [Convert]::ToBase64String($stream.ToArray())
    } finally { $bitmap.Dispose(); $stream.Dispose() }
    $resizeBody = @{
        type = 'IMAGE_RESIZE'
        payload = @{ imageBase64 = $image; targetWidth = 4; targetHeight = 3 }
        idempotencyKey = "resize-$([guid]::NewGuid())"
    } | ConvertTo-Json -Depth 5
    $resize = Invoke-RestMethod -Method Post -Uri 'http://localhost:8080/jobs' -Headers $headers -ContentType 'application/json' -Body $resizeBody
    $deadline = (Get-Date).AddSeconds(60)
    do {
        $current = Invoke-RestMethod -Uri "http://localhost:8080/jobs/$($resize.id)" -Headers $headers
        if ($current.status -in @('SUCCEEDED', 'DEAD')) { break }
        Start-Sleep -Seconds 1
    } while ((Get-Date) -lt $deadline)
    if ($current.status -ne 'SUCCEEDED' -or $current.result.width -ne 4 -or $current.result.height -ne 3 -or -not $current.result.imageBase64) {
        throw "Resize failed or timed out with status $($current.status)"
    }
    Write-Output "PASS: resize job $($resize.id) returned a 4x3 PNG."

    $retryBody = @{
        type = 'SIMULATED_EMAIL'
        payload = @{ recipient = 'demo@example.com'; subject = 'Retry test'; failUntilAttempt = 2 }
        idempotencyKey = "retry-$([guid]::NewGuid())"
    } | ConvertTo-Json -Depth 5
    $retry = Invoke-RestMethod -Method Post -Uri 'http://localhost:8080/jobs' -Headers $headers -ContentType 'application/json' -Body $retryBody
    $deadline = (Get-Date).AddSeconds(90)
    do {
        $current = Invoke-RestMethod -Uri "http://localhost:8080/jobs/$($retry.id)" -Headers $headers
        if ($current.status -in @('SUCCEEDED', 'DEAD')) { break }
        Start-Sleep -Seconds 1
    } while ((Get-Date) -lt $deadline)
    if ($current.status -ne 'SUCCEEDED' -or $current.attempts -ne 3) { throw 'Scheduled retry failed' }
    Write-Output "PASS: Retry job succeeded on attempt 3."

    if ($CrashRecovery) {
        if ($WorkerCount -ne 1) { throw 'CrashRecovery requires WorkerCount 1' }
        $deadBody = @{
            type = 'SIMULATED_EMAIL'
            payload = @{ recipient = 'demo@example.com'; subject = 'Dead letter test'; failUntilAttempt = 5 }
            idempotencyKey = "dead-$([guid]::NewGuid())"
        } | ConvertTo-Json -Depth 5
        $dead = Invoke-RestMethod -Method Post -Uri 'http://localhost:8080/jobs' -Headers $headers -ContentType 'application/json' -Body $deadBody
        $deadline = (Get-Date).AddSeconds(120)
        do {
            $current = Invoke-RestMethod -Uri "http://localhost:8080/jobs/$($dead.id)" -Headers $headers
            if ($current.status -in @('SUCCEEDED', 'DEAD')) { break }
            Start-Sleep -Seconds 1
        } while ((Get-Date) -lt $deadline)
        if ($current.status -ne 'DEAD' -or $current.attempts -ne 5) { throw 'Dead-letter handling failed' }
        $reset = Invoke-RestMethod -Method Post -Uri "http://localhost:8080/jobs/$($dead.id)/retry" -Headers $headers
        if ($reset.status -ne 'QUEUED' -or $reset.attempts -ne 0) { throw 'Manual retry failed' }
        Write-Output 'PASS: Exhausted attempts reached DEAD; manual retry reset the budget.'
        $crashBody = @{
            type = 'SIMULATED_EMAIL'
            payload = @{ recipient = 'demo@example.com'; subject = 'Crash test'; delayMs = 35000 }
            idempotencyKey = "crash-$([guid]::NewGuid())"
        } | ConvertTo-Json -Depth 5
        $crash = Invoke-RestMethod -Method Post -Uri 'http://localhost:8080/jobs' -Headers $headers -ContentType 'application/json' -Body $crashBody
        $deadline = (Get-Date).AddSeconds(60)
        do {
            $current = Invoke-RestMethod -Uri "http://localhost:8080/jobs/$($crash.id)" -Headers $headers
            if ($current.status -eq 'RUNNING') { break }
            Start-Sleep -Seconds 1
        } while ((Get-Date) -lt $deadline)
        if ($current.status -ne 'RUNNING') { throw 'Crash test job was not claimed' }
        Start-Sleep -Seconds 7
        Stop-Process -Id $workers[0].Id -Force
        $workers += Start-QueueWorker 2
        $deadline = (Get-Date).AddSeconds(150)
        do {
            $current = Invoke-RestMethod -Uri "http://localhost:8080/jobs/$($crash.id)" -Headers $headers
            if ($current.status -in @('SUCCEEDED', 'DEAD')) { break }
            Start-Sleep -Seconds 2
        } while ((Get-Date) -lt $deadline)
        if ($current.status -ne 'SUCCEEDED' -or $current.attempts -ne 2) { throw 'Crash recovery failed' }
        Write-Output 'PASS: Killed worker mid-job; replacement completed attempt 2.'
    }
} finally {
    foreach ($worker in $workers) {
        if (-not $worker.HasExited) { Stop-Process -Id $worker.Id }
    }
    if ($api -and -not $api.HasExited) { Stop-Process -Id $api.Id }
}
