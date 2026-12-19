param(
    [switch]$StopInfra
)
$ErrorActionPreference = 'Continue'
$root = Split-Path -Parent $PSScriptRoot

$procs = Get-CimInstance Win32_Process -Filter "Name='java.exe'" | Where-Object {
    $_.CommandLine -match 'quotaflow-(tenant|billing|ledger|gateway)'
}

if ($procs) {
    foreach ($p in $procs) {
        Write-Host "[QuotaFlow] Stopping PID $($p.ProcessId): $($p.CommandLine.Substring(0, [Math]::Min(100, $p.CommandLine.Length)))..."
        Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue
    }
} else {
    Write-Host "[QuotaFlow] No running QuotaFlow Java services found."
}

if ($StopInfra) {
    Write-Host "[QuotaFlow] Stopping Docker Compose infrastructure..."
    docker compose -f "$root\docker\docker-compose.yml" down
}
