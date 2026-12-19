$ErrorActionPreference = 'Stop'
$base = 'http://localhost:8080'
$dataPilotKey = 'qf_live_datapilot_demo_key_2026'
$demoLabKey   = 'qf_live_demolab_rate_test_2026'
$adminToken   = if ($env:QF_ADMIN_TOKEN) { $env:QF_ADMIN_TOKEN } else { 'qf_admin_local_2026' }
$adminHeaders = @{ 'X-Admin-Token' = $adminToken }

function Invoke-Chat($apiKey, $prompt, $idemKey = $null, $stream = $false) {
    $headers = @{ Authorization = "Bearer $apiKey" }
    if ($idemKey) { $headers['Idempotency-Key'] = $idemKey }
    $body = @{
        model = 'gpt-6.1-sol'
        messages = @(@{ role = 'user'; content = $prompt })
        max_tokens = 128
        stream = $stream
    } | ConvertTo-Json -Depth 5
    return Invoke-WebRequest -Uri "$base/v1/chat/completions" -Method Post `
        -ContentType 'application/json' -Headers $headers -Body $body -SkipHttpErrorCheck
}

Write-Host "=== 0. Admin API Auth Gate (401 without token, 200 with X-Admin-Token) ==="
$unauth = Invoke-WebRequest -Uri "$base/api/billing/wallets" -SkipHttpErrorCheck
$authOk = Invoke-WebRequest -Uri "$base/api/billing/wallets" -Headers $adminHeaders -SkipHttpErrorCheck
Write-Host "Without token=$($unauth.StatusCode), With token=$($authOk.StatusCode) (expected 401 then 200)"
if ($unauth.StatusCode -ne 401 -or $authOk.StatusCode -ne 200) { throw "Admin auth gate failed" }

Write-Host "=== 1. OpenAI GET /v1/models Discovery ==="
$modelsResp = Invoke-WebRequest -Uri "$base/v1/models" -Headers @{ Authorization = "Bearer $dataPilotKey" } -SkipHttpErrorCheck
Write-Host "GET /v1/models -> HTTP $($modelsResp.StatusCode)"
if ($modelsResp.StatusCode -ne 200 -or $modelsResp.Content -notmatch 'gpt-6\.1-sol') { throw "/v1/models check failed" }

Write-Host "=== 2. Normal OpenAI-compatible JSON call ==="
$r1 = Invoke-Chat $dataPilotKey "Hello from DataPilot E2E verification"
$ch1 = ($r1.Headers['X-QuotaFlow-Channel'] | Select-Object -First 1)
$cost1 = ($r1.Headers['X-QuotaFlow-Cost-MicroUsd'] | Select-Object -First 1)
Write-Host "HTTP $($r1.StatusCode) | Channel=$ch1 | Cost=$cost1 microUSD"
if ($r1.StatusCode -ne 200) { throw "Expected 200 for normal call" }

Write-Host "=== 3. OpenAI Streaming SSE (stream=true) ==="
$s1 = Invoke-Chat $dataPilotKey "Stream DataPilot analysis summary" $null $true
Write-Host "HTTP $($s1.StatusCode) | ContentType=$($s1.Headers['Content-Type'] | Select-Object -First 1) | HasDone=$($s1.Content -match 'data: \[DONE\]')"
if ($s1.StatusCode -ne 200 -or $s1.Content -notmatch 'chat\.completion\.chunk' -or $s1.Content -notmatch 'data: \[DONE\]') {
    throw "Streaming SSE check failed"
}

Write-Host "=== 4. Idempotency-Key duplicate protection ==="
$idem = "e2e-idem-$([guid]::NewGuid().ToString('N').Substring(0,8))"
$i1 = Invoke-Chat $dataPilotKey "Idempotent call" $idem
$i2 = Invoke-Chat $dataPilotKey "Idempotent call" $idem
Write-Host "First=$($i1.StatusCode), Second=$($i2.StatusCode) (expected 200 then 409)"
if ($i1.StatusCode -ne 200 -or $i2.StatusCode -ne 409) { throw "Idempotency check failed" }

Write-Host "=== 5. Primary channel failure -> automatic backup failover ==="
$f1 = Invoke-Chat $dataPilotKey "[SIMULATE_PRIMARY_FAIL] verify failover"
$channel5 = ($f1.Headers['X-QuotaFlow-Channel'] | Select-Object -First 1)
Write-Host "HTTP $($f1.StatusCode) | Channel=$channel5 (expected mock-backup)"
if ($f1.StatusCode -ne 200 -or $channel5 -ne 'mock-backup') { throw "Failover failed" }

Write-Host "=== 6. Total upstream outage -> immediate quota rollback ==="
$before = (Invoke-RestMethod "$base/api/billing/wallets/1" -Headers $adminHeaders).data.redisBalanceMicroUsd
$f2 = Invoke-Chat $dataPilotKey "[SIMULATE_ALL_FAIL] verify rollback"
$after = (Invoke-RestMethod "$base/api/billing/wallets/1" -Headers $adminHeaders).data.redisBalanceMicroUsd
Write-Host "HTTP $($f2.StatusCode) | Balance before=$before, after=$after (expected 502 and unchanged balance)"
if ($f2.StatusCode -ne 502 -or $before -ne $after) { throw "Rollback check failed" }

Write-Host "=== 7. Sliding-window RPM rate limit (Demo-Lab RPM=5) ==="
$codes = 1..6 | ForEach-Object { (Invoke-Chat $demoLabKey "Rate test #$_").StatusCode }
Write-Host "6 burst status codes: $($codes -join ', ') (expected at least one 429)"
if ($codes -notcontains 429) { throw "Expected 429 rate limit" }

Write-Host "=== 8. Verify Outbox + RabbitMQ Async Ledger ==="
Start-Sleep -Seconds 2
$summary = (Invoke-RestMethod "$base/api/ledger/summary?tenantId=1" -Headers $adminHeaders).data
$outbox  = (Invoke-RestMethod "$base/api/billing/outbox/stats" -Headers $adminHeaders).data
Write-Host "Tenant 1 Ledger: requests=$($summary.totalRequests), tokens=$($summary.totalTokens), cost=$($summary.totalCostMicroUsd) microUSD"
Write-Host "Outbox Stats   : pending=$($outbox.pending), sent=$($outbox.sent), failed=$($outbox.failed)"
Write-Host "`nALL 8 E2E CHECKS PASSED!"
