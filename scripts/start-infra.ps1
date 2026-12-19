$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Write-Host "[QuotaFlow] Starting MySQL(3307), Redis(6379), RabbitMQ(5672/15672), Nacos(8848)..."
docker compose -f "$root\docker\docker-compose.yml" up -d
Write-Host "[QuotaFlow] Waiting for containers to become healthy..."
Start-Sleep -Seconds 5
docker compose -f "$root\docker\docker-compose.yml" ps
Write-Host "`nConsoles:"
Write-Host "  Nacos:    http://localhost:8848/nacos"
Write-Host "  RabbitMQ: http://localhost:15672 (quotaflow / quotaflow_mq_pass)"
