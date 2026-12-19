param(
    [int]$Requests = 30,
    [int]$Concurrency = 10,
    [string]$ApiKey = 'qf_live_datapilot_demo_key_2026',
    [string]$AdminToken = $(if ($env:QF_ADMIN_TOKEN) { $env:QF_ADMIN_TOKEN } else { 'qf_admin_local_2026' })
)
$ErrorActionPreference = 'Stop'
$base = 'http://localhost:8080'
$adminHeaders = @{ 'X-Admin-Token' = $AdminToken }

$beforeWallet = (Invoke-RestMethod "$base/api/billing/wallets/1" -Headers $adminHeaders).data
Write-Host "[LoadTest] Starting $Requests requests (concurrency=$Concurrency) | Initial Redis balance = $($beforeWallet.redisBalanceMicroUsd) microUSD"

$sw = [System.Diagnostics.Stopwatch]::StartNew()
$results = 1..$Requests | ForEach-Object -ThrottleLimit $Concurrency -Parallel {
    $idx = $_
    $body = @{
        model = 'gpt-6.1-sol'
        messages = @(@{ role = 'user'; content = "Concurrent quota load test #$idx" })
        max_tokens = 64
    } | ConvertTo-Json -Depth 5
    $t = [System.Diagnostics.Stopwatch]::StartNew()
    $res = Invoke-WebRequest -Uri "http://localhost:8080/v1/chat/completions" -Method Post `
        -ContentType 'application/json' -Headers @{ Authorization = "Bearer $using:ApiKey" } `
        -Body $body -SkipHttpErrorCheck
    $t.Stop()
    $costRaw = ($res.Headers['X-QuotaFlow-Cost-MicroUsd'] | Select-Object -First 1)
    $costVal = if ($costRaw) { [long]$costRaw } else { 0L }
    [PSCustomObject]@{
        Status = $res.StatusCode
        Cost   = $costVal
        Ms     = $t.ElapsedMilliseconds
    }
}
$sw.Stop()

$ok = $results | Where-Object { $_.Status -eq 200 }
$sumCost = ($ok | Measure-Object -Property Cost -Sum).Sum
$latencies = ($results | Select-Object -ExpandProperty Ms | Sort-Object)
$p50 = $latencies[[math]::Floor($latencies.Count * 0.50)]
$p95 = $latencies[[math]::Min($latencies.Count - 1, [math]::Floor($latencies.Count * 0.95))]
$maxMs = $latencies[$latencies.Count - 1]
$avgMs = [math]::Round(($results | Measure-Object -Property Ms -Average).Average, 2)
$afterWallet = (Invoke-RestMethod "$base/api/billing/wallets/1" -Headers $adminHeaders).data
$actualDelta = $beforeWallet.redisBalanceMicroUsd - $afterWallet.redisBalanceMicroUsd

Write-Host "`n=== Concurrent Quota Integrity Report ==="
Write-Host "Total requests: $Requests | 200 OK: $($ok.Count) | Non-200: $($Requests - $ok.Count)"
Write-Host "Elapsed: $($sw.ElapsedMilliseconds) ms | Throughput: $([math]::Round($Requests / $sw.Elapsed.TotalSeconds, 2)) req/s"
Write-Host "Latency (ms)  : Avg=$avgMs | P50=$p50 | P95=$p95 | Max=$maxMs"
Write-Host "Sum of charged microUSD: $sumCost | Actual Redis delta: $actualDelta"
if ($sumCost -eq $actualDelta) {
    Write-Host "EXACT MATCH (ZERO OVERDRAW / ZERO LOST UPDATES)!" -ForegroundColor Green
} else {
    Write-Host "MISMATCH DETECTED: sumCost=$sumCost vs actualDelta=$actualDelta" -ForegroundColor Red
}
