param(
    [switch]$SkipBuild
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

if (-not $SkipBuild) {
    Write-Host "[QuotaFlow] Building all modules..."
    & "$root\mvnw.cmd" clean package -DskipTests
    if ($LASTEXITCODE -ne 0) { throw "Maven build failed" }
}

$services = @(
    @{ Name = 'tenant';  Jar = 'quotaflow-tenant-service\target\quotaflow-tenant-service-1.0.0-SNAPSHOT.jar';  Port = 8081 },
    @{ Name = 'billing'; Jar = 'quotaflow-billing-service\target\quotaflow-billing-service-1.0.0-SNAPSHOT.jar'; Port = 8082 },
    @{ Name = 'ledger';  Jar = 'quotaflow-ledger-service\target\quotaflow-ledger-service-1.0.0-SNAPSHOT.jar';  Port = 8083 },
    @{ Name = 'gateway'; Jar = 'quotaflow-gateway\target\quotaflow-gateway-1.0.0-SNAPSHOT.jar';                Port = 8080 }
)

New-Item -ItemType Directory -Force -Path "$root\.local\logs" | Out-Null

foreach ($svc in $services) {
    $logOut = "$root\.local\logs\$($svc.Name).out.log"
    $logErr = "$root\.local\logs\$($svc.Name).err.log"
    Write-Host "[QuotaFlow] Launching $($svc.Name) on port $($svc.Port)..."
    Start-Process -FilePath "java" -ArgumentList "-jar", "$root\$($svc.Jar)" `
        -RedirectStandardOutput $logOut -RedirectStandardError $logErr -WindowStyle Minimized
    Start-Sleep -Seconds 3
}

Write-Host "`n[QuotaFlow] All 4 microservices started. Open Dashboard: http://localhost:8080/"
