<#
.SYNOPSIS
Benchmarks POST /payments with the risk service up (scoring on) and with it killed (fallback), and writes
bench\results.json.

.DESCRIPTION
Windows PowerShell 5.1. Needs the demo running (demo.cmd start); it uses the demo's ports (8081 by default) and
stops the demo's traffic generator first so it does not compete with the benchmark. Between the two scenarios it
runs demo.cmd risk-stop, and afterwards demo.cmd risk-start.

  powershell -NoProfile -ExecutionPolicy Bypass -File bench\run.ps1 [-Clients 16] [-Duration 30] [-Warmup 5]
#>
param(
    [int]$Port = 0,
    [int]$Clients = 16,
    [int]$Duration = 30,
    [int]$Warmup = 5
)

$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent $PSScriptRoot
$Demo = Join-Path $Root 'demo\demo.ps1'
$StateDir = Join-Path $Root 'target\demo'
$OutDir = Join-Path $Root 'target\bench'
$Results = Join-Path $Root 'bench\results.json'

if ($Port -eq 0) {
    $Port = 8081
    $portsFile = Join-Path $StateDir 'ports.json'
    if (Test-Path $portsFile) {
        $Port = (Get-Content $portsFile -Raw | ConvertFrom-Json).port
    }
}
$Base = "http://127.0.0.1:$Port"

function Test-AppUp {
    try {
        return (Invoke-WebRequest -Uri "$Base/health" -UseBasicParsing -TimeoutSec 3).StatusCode -eq 200
    } catch {
        return $false
    }
}

function Wait-RiskReady([int]$Seconds) {
    # The breaker only closes on a successful call, and calls come only with payments: with no traffic it stays
    # OPEN after the service is back. So wait until the app's health probe sees the service up and the breaker's
    # open period is over; the first warm-up payment is then the trial call that closes it.
    $deadline = (Get-Date).AddSeconds($Seconds)
    while ($true) {
        $risk = Invoke-RestMethod "$Base/admin/risk" -TimeoutSec 5
        $openOver = ($risk.breaker.state -ne 'OPEN') -or
            ([DateTime]::Parse($risk.breaker.openUntil).ToUniversalTime() -lt [DateTime]::UtcNow)
        if ($risk.health.up -and $openOver) {
            return
        }
        if ((Get-Date) -gt $deadline) {
            throw "the risk service is not ready for the app after $Seconds s: $($risk | ConvertTo-Json -Depth 4 -Compress)"
        }
        Start-Sleep -Milliseconds 500
    }
}

function Invoke-Scenario([string]$Name, [string]$File) {
    & java (Join-Path $Root 'bench\Benchmark.java') --base-url $Base --scenario $Name --clients $Clients `
        --duration $Duration --warmup $Warmup --out $File
    if ($LASTEXITCODE -ne 0) {
        throw "scenario '$Name' had non-201 responses or an unclean reconciliation (exit $LASTEXITCODE)"
    }
}

if (-not (Test-AppUp)) {
    throw "The app is not answering $Base/health. Start it first: demo.cmd start"
}
$trafficPid = Join-Path $StateDir 'traffic.pid'
if (Test-Path $trafficPid) {
    $id = [int](Get-Content $trafficPid -TotalCount 1)
    if ($null -ne (Get-Process -Id $id -ErrorAction SilentlyContinue)) {
        & taskkill.exe /PID $id /T /F | Out-Null
        Write-Host "==> Stopped the demo's traffic generator (pid $id) so it does not compete with the benchmark"
    }
    Remove-Item $trafficPid -Force
}
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$scoringOn = Join-Path $OutDir 'scoring-on.json'
$riskDown = Join-Path $OutDir 'risk-down.json'

Write-Host '==> Scenario A: scoring on'
& $Demo risk-start
Wait-RiskReady 30
Invoke-Scenario 'scoring on' $scoringOn

Write-Host '==> Scenario B: risk service down'
try {
    & $Demo risk-stop
    Invoke-Scenario 'risk service down' $riskDown
} finally {
    & $Demo risk-start
}

$a = (Get-Content $scoringOn -Raw).Trim()
$b = (Get-Content $riskDown -Raw).Trim()
$indent = { param($text) ($text -split "`r?`n" | ForEach-Object { '    ' + $_ }) -join "`n" }
$json = "{`n  ""generatedBy"": ""bench/run.ps1"",`n  ""scenarios"": [`n" + (& $indent $a) + ",`n" + (& $indent $b) + "`n  ]`n}`n"
[System.IO.File]::WriteAllText($Results, $json, (New-Object System.Text.UTF8Encoding $false))

$parsed = $json | ConvertFrom-Json
Write-Host ''
Write-Host "Results ($Clients clients, $Duration s measured after $Warmup s warm-up), written to bench\results.json:"
Write-Host '| Scenario | Payments/s | p50 ms | p95 ms | p99 ms | max ms | Non-201 | Reconciliation clean |'
Write-Host '|---|---:|---:|---:|---:|---:|---:|---|'
foreach ($s in $parsed.scenarios) {
    Write-Host ("| {0} | {1} | {2} | {3} | {4} | {5} | {6} | {7} |" -f $s.scenario, $s.paymentsPerSecond, $s.latencyMs.p50,
        $s.latencyMs.p95, $s.latencyMs.p99, $s.latencyMs.max, $s.non201, $s.reconciliationClean)
}
