param(
    [int]$RowCount = 100000,
    [long]$BenchTenantId = 999001,
    [string]$MysqlContainer = "quotaflow-mysql"
)

$ErrorActionPreference = "Stop"
$PeerTenantId = $BenchTenantId + 1

function Invoke-MysqlSql([string]$Sql, [switch]$TableFormat) {
    if ($TableFormat) {
        $Sql | docker exec -i -e MYSQL_PWD=quotaflow_app_pass $MysqlContainer mysql -uquotaflow quotaflow_ledger -t
    } else {
        $Sql | docker exec -i -e MYSQL_PWD=quotaflow_app_pass $MysqlContainer mysql -uquotaflow quotaflow_ledger -N -B
    }
}

Write-Host "=== QuotaFlow MySQL 8.4 Deep-Pagination Benchmark (OFFSET vs Keyset Cursor) ===" -ForegroundColor Cyan
Write-Host "Target: $RowCount rows for tenant_id=$BenchTenantId interleaved with peer tenant_id=$PeerTenantId (cleaned up after run)"

try {
    Invoke-MysqlSql "DELETE FROM usage_ledger WHERE tenant_id IN ($BenchTenantId, $PeerTenantId);" | Out-Null

    $totalInsert = $RowCount * 2
    Write-Host "[1/4] Seeding $totalInsert interleaved multi-tenant rows ($RowCount per tenant) via recursive CTE..."
    $swSeed = [System.Diagnostics.Stopwatch]::StartNew()
    $seedSql = @"
SET SESSION cte_max_recursion_depth = $totalInsert;
INSERT INTO usage_ledger (
    request_id, tenant_id, api_key_id, model_name, channel_name,
    prompt_tokens, completion_tokens, total_tokens,
    reserved_micro_usd, actual_cost_micro_usd, balance_after_micro_usd,
    latency_ms, status, occurred_at
)
WITH RECURSIVE seq(n) AS (
    SELECT 1
    UNION ALL
    SELECT n + 1 FROM seq WHERE n < $totalInsert
)
SELECT
    CONCAT('bench-dp-', $BenchTenantId, '-', n),
    IF(MOD(n, 2) = 0, $BenchTenantId, $PeerTenantId),
    1,
    IF(MOD(n, 4) < 2, 'gpt-4o-mini', 'deepseek-chat'),
    'mock-primary',
    40, 60, 100,
    120, 42, 10000000 - n * 42,
    12 + MOD(n, 25),
    'SUCCEEDED',
    TIMESTAMPADD(SECOND, n, '2026-01-01 00:00:00')
FROM seq;
ANALYZE TABLE usage_ledger;
"@
    Invoke-MysqlSql $seedSql | Out-Null
    $swSeed.Stop()
    Write-Host ("Seeded {0} rows in {1:N2}s." -f $totalInsert, $swSeed.Elapsed.TotalSeconds)

    $depths = @(10000, 30000, 50000, 70000, 90000)
    $results = @()

    Write-Host "[2/4] Benchmarking server-side InnoDB execution time via MySQL 8.4 EXPLAIN ANALYZE (3 runs avg)..."
    foreach ($offset in $depths) {
        $cursorId = (Invoke-MysqlSql "SELECT id FROM usage_ledger WHERE tenant_id = $BenchTenantId ORDER BY id DESC LIMIT 1 OFFSET $offset;" | Select-Object -First 1).Trim()

        $offsetTimes = @()
        $keysetTimes = @()
        for ($run = 1; $run -le 3; $run++) {
            $outOffset = (Invoke-MysqlSql "EXPLAIN ANALYZE SELECT id, request_id, model_name, actual_cost_micro_usd, latency_ms FROM usage_ledger WHERE tenant_id = $BenchTenantId ORDER BY occurred_at DESC LIMIT 20 OFFSET $offset;") -join "`n"
            if ($outOffset -match "actual time=[\d\.]+\.\.([\d\.]+)") {
                $offsetTimes += [double]$Matches[1]
            }

            $outKeyset = (Invoke-MysqlSql "EXPLAIN ANALYZE SELECT id, request_id, model_name, actual_cost_micro_usd, latency_ms FROM usage_ledger WHERE tenant_id = $BenchTenantId AND id < $cursorId ORDER BY id DESC LIMIT 20;") -join "`n"
            if ($outKeyset -match "actual time=[\d\.]+\.\.([\d\.]+)") {
                $keysetTimes += [double]$Matches[1]
            }
        }

        $avgOffset = [math]::Round(($offsetTimes | Measure-Object -Average).Average, 3)
        $avgKeyset = [math]::Round(($keysetTimes | Measure-Object -Average).Average, 3)
        $speedup = if ($avgKeyset -gt 0) { [math]::Round($avgOffset / $avgKeyset, 1) } else { 0 }

        $results += [PSCustomObject]@{
            Depth        = $offset
            OffsetAvgMs  = $avgOffset
            KeysetAvgMs  = $avgKeyset
            Speedup      = "${speedup}x"
        }
    }

    Write-Host "[3/4] Capturing MySQL 8.4 EXPLAIN & EXPLAIN ANALYZE at OFFSET 90000..."
    $cursor90k = (Invoke-MysqlSql "SELECT id FROM usage_ledger WHERE tenant_id = $BenchTenantId ORDER BY id DESC LIMIT 1 OFFSET 90000;" | Select-Object -First 1).Trim()
    Write-Host "--- EXPLAIN (Traditional OFFSET 90000) ---" -ForegroundColor Yellow
    Invoke-MysqlSql "EXPLAIN SELECT id, request_id, model_name, actual_cost_micro_usd, latency_ms FROM usage_ledger WHERE tenant_id = $BenchTenantId ORDER BY occurred_at DESC LIMIT 20 OFFSET 90000;" -TableFormat
    Write-Host "--- EXPLAIN (Keyset id < $cursor90k) ---" -ForegroundColor Green
    Invoke-MysqlSql "EXPLAIN SELECT id, request_id, model_name, actual_cost_micro_usd, latency_ms FROM usage_ledger WHERE tenant_id = $BenchTenantId AND id < $cursor90k ORDER BY id DESC LIMIT 20;" -TableFormat

    Write-Host "--- EXPLAIN ANALYZE (OFFSET 90000) ---" -ForegroundColor Yellow
    Invoke-MysqlSql "EXPLAIN ANALYZE SELECT id, request_id, model_name, actual_cost_micro_usd, latency_ms FROM usage_ledger WHERE tenant_id = $BenchTenantId ORDER BY occurred_at DESC LIMIT 20 OFFSET 90000;"
    Write-Host "--- EXPLAIN ANALYZE (Keyset id < $cursor90k) ---" -ForegroundColor Green
    Invoke-MysqlSql "EXPLAIN ANALYZE SELECT id, request_id, model_name, actual_cost_micro_usd, latency_ms FROM usage_ledger WHERE tenant_id = $BenchTenantId AND id < $cursor90k ORDER BY id DESC LIMIT 20;"

    Write-Host "`n--- Benchmark Summary Table (MySQL 8.4 Server-Side Execution Time) ---" -ForegroundColor Cyan
    $results | Format-Table -AutoSize
} finally {
    Write-Host "[4/4] Cleaning up synthetic benchmark rows (tenant_id IN $BenchTenantId, $PeerTenantId)..."
    Invoke-MysqlSql "DELETE FROM usage_ledger WHERE tenant_id IN ($BenchTenantId, $PeerTenantId);" | Out-Null
    Invoke-MysqlSql "ANALYZE TABLE usage_ledger;" | Out-Null
    Write-Host "Cleanup complete." -ForegroundColor Green
}
