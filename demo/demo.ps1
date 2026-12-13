<#
.SYNOPSIS
LedgerGuard demo: PostgreSQL in Docker, the Python risk service, the app, the live dashboard, traffic and simulated
analysts working the review desk.

.DESCRIPTION
Windows PowerShell 5.1. Run it through demo.cmd in the repository root:

  demo.cmd                 start everything and open http://localhost:8081/dashboard
  demo.cmd risk-stop       kill the risk service: new payments are decided by the fallback rules
  demo.cmd risk-start      start it again: the breaker's trial call succeeds and the model decides again
  demo.cmd analysts-stop   stop the simulated analysts and put them off duty: cases wait in the shared queue
  demo.cmd analysts-start  start them again: they go on duty and take the queued cases
  demo.cmd status          what is running, the risk state, the review desk and the traffic so far
  demo.cmd stop            stop everything (the database container is stopped and keeps its data)

Options for start: -Port 8081 (the app), -RiskPort 8090 (the risk service; if that port is taken by another
program, the next free port from 8091 to 8099 is used), -Rate 20 (traffic, payments/s), -Analysts
Asha,Ravi,Neha,Arjun,Priya (the analysts the app creates and the simulator plays; a simulated supervisor, Meera,
rebalances their cases), -NoTraffic, -NoAnalysts (no simulator: work the cases yourself on the dashboard, "Acting
as"), -NoBrowser.

The demo runs the desk faster than the defaults so that things happen while you watch: a lease of 60 s (default
15 min), a deadline of 10 min after the payment (default 2 h) and 1-minute deadline slots (default 5 min).

Process ids and logs are in target\demo\. Needs Docker Desktop, JDK 25 and Python 3.14 (only to create
risk-service\.venv the first time).
#>
param(
    [Parameter(Position = 0)]
    [ValidateSet('start', 'stop', 'risk-stop', 'risk-start', 'analysts-stop', 'analysts-start', 'status')]
    [string]$Command = 'start',
    [int]$Port = 8081,
    [int]$RiskPort = 8090,
    [double]$Rate = 20,
    [string]$Analysts = 'Asha,Ravi,Neha,Arjun,Priya',
    [switch]$NoTraffic,
    [switch]$NoAnalysts,
    [switch]$NoBrowser
)

$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent $PSScriptRoot
$StateDir = Join-Path $Root 'target\demo'
$ServiceDir = Join-Path $Root 'risk-service'
$VenvPython = Join-Path $ServiceDir '.venv\Scripts\python.exe'
$PortsFile = Join-Path $StateDir 'ports.json'
$NamesFile = Join-Path $StateDir 'analysts.names'
# The desk runs faster in the demo than by default, so that leases run out and deadlines come while you watch.
$DeskArgs = @('--ledgerguard.review.lease=60s', '--ledgerguard.review.sla=10m', '--ledgerguard.review.deadline-slot=1m')

function Write-Step([string]$Message) {
    Write-Host "==> $Message" -ForegroundColor Cyan
}

function Get-Quoted([string]$Value) {
    # Start-Process joins -ArgumentList with spaces and does not quote: quote anything that may hold a space.
    return '"' + $Value + '"'
}

function Get-SavedId([string]$Name) {
    $file = Join-Path $StateDir "$Name.pid"
    if (Test-Path $file) {
        return [int](Get-Content $file -TotalCount 1)
    }
    return $null
}

function Test-Running([string]$Name) {
    $id = Get-SavedId $Name
    if ($null -eq $id) {
        return $false
    }
    return $null -ne (Get-Process -Id $id -ErrorAction SilentlyContinue)
}

function Stop-Saved([string]$Name, [string]$Label) {
    $id = Get-SavedId $Name
    $file = Join-Path $StateDir "$Name.pid"
    if ($null -ne $id -and $null -ne (Get-Process -Id $id -ErrorAction SilentlyContinue)) {
        # /T: the process tree (the venv's python.exe starts the real interpreter as a child). /F: no shutdown.
        & taskkill.exe /PID $id /T /F | Out-Null
        Write-Host "    stopped $Label (pid $id)"
    } else {
        Write-Host "    $Label was not running"
    }
    if (Test-Path $file) {
        Remove-Item $file -Force
    }
}

function Get-PortOwner([int]$Number) {
    $listener = Get-NetTCPConnection -State Listen -LocalPort $Number -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($null -eq $listener) {
        return $null
    }
    return $listener.OwningProcess
}

function Get-ProcessLabel([int]$Id) {
    $p = Get-Process -Id $Id -ErrorAction SilentlyContinue
    if ($null -eq $p) {
        return "pid $Id"
    }
    return "$($p.ProcessName) (pid $Id)"
}

function Test-Url([string]$Url) {
    try {
        $r = Invoke-WebRequest -Uri $Url -UseBasicParsing -TimeoutSec 2
        return $r.StatusCode -eq 200
    } catch {
        return $false
    }
}

function Wait-Url([string]$Url, [int]$Seconds, [string]$What, [string]$Name, [string]$Log) {
    $deadline = (Get-Date).AddSeconds($Seconds)
    while (-not (Test-Url $Url)) {
        if (-not (Test-Running $Name)) {
            Write-Host "--- last lines of $Log ---"
            if (Test-Path $Log) { Get-Content $Log -Tail 30 }
            throw "$What exited before answering $Url; see $Log"
        }
        if ((Get-Date) -gt $deadline) {
            throw "$What did not answer $Url within $Seconds s; see $Log"
        }
        Start-Sleep -Milliseconds 500
    }
}

function Read-Ports {
    if (Test-Path $PortsFile) {
        return Get-Content $PortsFile -Raw | ConvertFrom-Json
    }
    return New-Object PSObject -Property @{ port = $Port; riskPort = $RiskPort }
}

function Save-Ports([int]$AppPort, [int]$ServicePort) {
    $json = New-Object PSObject -Property @{ port = $AppPort; riskPort = $ServicePort } | ConvertTo-Json
    Set-Content -Path $PortsFile -Value $json -Encoding ASCII
}

function Assert-Tools {
    Write-Step 'Checking Docker, Java and Python'
    if ($null -eq (Get-Command docker -ErrorAction SilentlyContinue)) {
        throw 'docker was not found. Install Docker Desktop and start it.'
    }
    cmd /c "docker info >nul 2>&1"
    if ($LASTEXITCODE -ne 0) {
        throw 'Docker is installed but not running. Start Docker Desktop and run the demo again.'
    }
    if ($null -eq (Get-Command java -ErrorAction SilentlyContinue)) {
        throw 'java was not found. Install JDK 25 (for example Eclipse Temurin 25) and put it on PATH.'
    }
    $javaVersion = (cmd /c "java -version 2>&1") -join ' '
    if ($javaVersion -notmatch 'version "(\d+)') {
        throw "Could not read the Java version from: $javaVersion"
    }
    if ([int]$Matches[1] -lt 25) {
        throw "Java $($Matches[1]) found; LedgerGuard needs Java 25 or later."
    }
    Write-Host "    docker: running; java: $($Matches[1])"
    if (-not (Test-Path $VenvPython)) {
        Initialize-Venv
    }
    Write-Host "    risk service environment: $VenvPython"
}

function Initialize-Venv {
    Write-Step 'Creating risk-service\.venv (first run only)'
    $base = $null
    if ($null -ne (Get-Command py -ErrorAction SilentlyContinue)) {
        cmd /c "py -3.14 -c ""import sys"" >nul 2>&1"
        if ($LASTEXITCODE -eq 0) { $base = @('py', '-3.14') }
    }
    if ($null -eq $base -and $null -ne (Get-Command python -ErrorAction SilentlyContinue)) {
        $v = (cmd /c "python -c ""import sys; print('%d.%d' % sys.version_info[:2])"" 2>&1") -join ''
        if ($v -eq '3.14') { $base = @('python') }
    }
    if ($null -eq $base) {
        throw 'Python 3.14 was not found (tried "py -3.14" and "python"). Install Python 3.14 and run the demo again.'
    }
    $venvDir = Join-Path $ServiceDir '.venv'
    $rest = @()
    if ($base.Length -gt 1) { $rest = $base[1..($base.Length - 1)] }
    & $base[0] @rest -m venv $venvDir
    if ($LASTEXITCODE -ne 0) { throw 'python -m venv failed' }
    & $VenvPython -m pip install --disable-pip-version-check -r (Join-Path $ServiceDir 'requirements.txt')
    if ($LASTEXITCODE -ne 0) { throw 'pip install -r risk-service\requirements.txt failed' }
}

function Start-Database {
    Write-Step 'Starting PostgreSQL (docker compose)'
    Push-Location $Root
    try {
        cmd /c "docker compose up -d --wait 2>&1" | ForEach-Object { Write-Host "    $_" }
        if ($LASTEXITCODE -ne 0) { throw 'docker compose up failed' }
    } finally {
        Pop-Location
    }
}

function Select-RiskPort([int]$Preferred) {
    $owner = Get-PortOwner $Preferred
    if ($null -eq $owner) {
        return $Preferred
    }
    foreach ($candidate in ($Preferred + 1)..($Preferred + 9)) {
        if ($null -eq (Get-PortOwner $candidate)) {
            Write-Host "    port $Preferred is taken by $(Get-ProcessLabel $owner); using $candidate for the risk service" -ForegroundColor Yellow
            return $candidate
        }
    }
    throw "Ports $Preferred to $($Preferred + 9) are all taken. Pass a free one: demo.cmd start -RiskPort <port>"
}

function Start-Risk([int]$ServicePort) {
    if (Test-Running 'risk') {
        Write-Host "    the risk service is already running (pid $(Get-SavedId 'risk'))"
        return
    }
    $owner = Get-PortOwner $ServicePort
    if ($null -ne $owner) {
        throw "Port $ServicePort is taken by $(Get-ProcessLabel $owner). Run demo.cmd stop, or start with -RiskPort <port>."
    }
    Write-Step "Starting the risk service on http://127.0.0.1:$ServicePort"
    $log = Join-Path $StateDir 'risk.log'
    $p = Start-Process -FilePath $VenvPython -WorkingDirectory $ServiceDir -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput (Join-Path $StateDir 'risk.out.log') -RedirectStandardError $log `
        -ArgumentList @('-m', 'uvicorn', 'risk_service.app:app', '--host', '127.0.0.1', '--port', "$ServicePort",
            '--timeout-keep-alive', '30', '--no-access-log')
    Set-Content -Path (Join-Path $StateDir 'risk.pid') -Value $p.Id -Encoding ASCII
    Wait-Url "http://127.0.0.1:$ServicePort/health" 90 'The risk service' 'risk' $log
    $health = Invoke-RestMethod "http://127.0.0.1:$ServicePort/health" -TimeoutSec 5
    Write-Host "    up: model $($health.model.version) (pid $($p.Id))"
}

function Start-App([int]$AppPort, [int]$ServicePort, [string]$Names) {
    if (Test-Running 'app') {
        Write-Host "    the app is already running (pid $(Get-SavedId 'app'))"
        return
    }
    $owner = Get-PortOwner $AppPort
    if ($null -ne $owner) {
        throw "Port $AppPort is taken by $(Get-ProcessLabel $owner). Start with another port: demo.cmd start -Port <port>"
    }
    Write-Step 'Building the app (mvnw package, tests skipped: run .\mvnw.cmd test for them)'
    Push-Location $Root
    try {
        # Remove jars from earlier builds first: after a version change, an old ledgerguard-<version>.jar would
        # stay in target\ and could be the one started below. (Their timestamps are fixed by the reproducible
        # build, so "the newest jar" cannot tell them apart.)
        Get-ChildItem (Join-Path $Root 'target') -Filter 'ledgerguard-*.jar*' -ErrorAction SilentlyContinue |
            Remove-Item -Force
        & (Join-Path $Root 'mvnw.cmd') -q -B -ntp -DskipTests package
        if ($LASTEXITCODE -ne 0) { throw 'mvnw package failed' }
    } finally {
        Pop-Location
    }
    $jar = Get-ChildItem (Join-Path $Root 'target') -Filter 'ledgerguard-*.jar' |
        Where-Object { $_.Name -notlike '*.original' } | Select-Object -First 1
    if ($null -eq $jar) { throw 'target\ledgerguard-*.jar was not built' }

    Write-Step "Starting the app on http://localhost:$AppPort"
    $log = Join-Path $StateDir 'app.log'
    $env:SERVER_PORT = "$AppPort"
    $env:LEDGERGUARD_RISK_URL = "http://127.0.0.1:$ServicePort"
    $p = Start-Process -FilePath 'java' -WorkingDirectory $Root -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput $log -RedirectStandardError (Join-Path $StateDir 'app.err.log') `
        -ArgumentList (@('-jar', (Get-Quoted $jar.FullName), "--ledgerguard.analysts=$Names") + $DeskArgs)
    Set-Content -Path (Join-Path $StateDir 'app.pid') -Value $p.Id -Encoding ASCII
    Wait-Url "http://127.0.0.1:$AppPort/health" 120 'The app' 'app' $log
    Write-Host "    up (pid $($p.Id)); risk service: http://127.0.0.1:$ServicePort; analysts: $Names"
    Write-Host "    review desk: $($DeskArgs -join ' ')"
}

function Start-Traffic([int]$AppPort) {
    if (Test-Running 'traffic') {
        Write-Host "    the traffic generator is already running (pid $(Get-SavedId 'traffic'))"
        return
    }
    Write-Step "Starting the traffic generator ($Rate payments/s)"
    $p = Start-Process -FilePath $VenvPython -WorkingDirectory $Root -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput (Join-Path $StateDir 'traffic.log') -RedirectStandardError (Join-Path $StateDir 'traffic.err.log') `
        -ArgumentList @('-u', (Get-Quoted (Join-Path $Root 'demo\traffic.py')), '--base-url', "http://127.0.0.1:$AppPort",
            '--rate', "$Rate", '--summary-json', (Get-Quoted (Join-Path $StateDir 'traffic-summary.json')))
    Set-Content -Path (Join-Path $StateDir 'traffic.pid') -Value $p.Id -Encoding ASCII
    Write-Host "    running (pid $($p.Id)); follow it with: Get-Content target\demo\traffic.log -Wait"
}

function Get-AnalystNames {
    if (Test-Path $NamesFile) {
        return (Get-Content $NamesFile -TotalCount 1).Trim()
    }
    return $Analysts
}

function Start-Analysts([int]$AppPort, [string]$Names) {
    if (Test-Running 'analysts') {
        Write-Host "    the simulated analysts are already running (pid $(Get-SavedId 'analysts'))"
        return
    }
    Write-Step "Starting the simulated analysts ($Names)"
    $p = Start-Process -FilePath $VenvPython -WorkingDirectory $Root -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput (Join-Path $StateDir 'analysts.log') -RedirectStandardError (Join-Path $StateDir 'analysts.err.log') `
        -ArgumentList @('-u', (Get-Quoted (Join-Path $Root 'demo\analysts.py')), '--base-url', "http://127.0.0.1:$AppPort",
            '--names', $Names, '--summary-json', (Get-Quoted (Join-Path $StateDir 'analysts-summary.json')))
    Set-Content -Path (Join-Path $StateDir 'analysts.pid') -Value $p.Id -Encoding ASCII
    Write-Host "    running (pid $($p.Id)); follow them with: Get-Content target\demo\analysts.log -Wait"
}

function Stop-Analysts([int]$AppPort, [string]$Names) {
    # The simulator first: otherwise one coming back from a break would go on duty again.
    Stop-Saved 'analysts' 'the simulated analysts'
    if (-not (Test-Url "http://127.0.0.1:$AppPort/health")) {
        Write-Host '    the app is not running: nobody to put off duty'
        return
    }
    $wanted = $Names.Split(',') | ForEach-Object { $_.Trim().ToLowerInvariant() }
    $desk = Invoke-RestMethod "http://127.0.0.1:$AppPort/admin/analysts" -TimeoutSec 10
    foreach ($a in $desk.analysts) {
        if ($a.onDuty -and ($wanted -contains $a.name.ToLowerInvariant())) {
            $r = Invoke-RestMethod -Method Post -Uri "http://127.0.0.1:$AppPort/admin/analysts/$($a.id)/duty" `
                -ContentType 'application/json' -Body '{"onDuty":false}' -TimeoutSec 30
            Write-Host "    $($a.name) is off duty; cases moved: $(@($r.moves).Count)"
        }
    }
}

function Show-Desk([int]$AppPort) {
    $desk = Invoke-RestMethod "http://127.0.0.1:$AppPort/admin/analysts" -TimeoutSec 10
    $oldest = 'none waiting'
    if ($null -ne $desk.queue.oldestQueuedSeconds) { $oldest = "longest wait $($desk.queue.oldestQueuedSeconds) s" }
    Write-Host "    review desk:   $($desk.queue.count) in the shared queue ($oldest)"
    foreach ($a in $desk.analysts) {
        $duty = 'off duty'
        if ($a.onDuty) { $duty = 'on duty' }
        Write-Host ("      {0,-12} {1,-9} open {2}/{3}, cleared today {4}" -f $a.name, $duty, $a.openCases, $a.maxOpenCases, $a.clearedToday)
    }
}

function Show-Status {
    $ports = Read-Ports
    Write-Step 'Status'
    Push-Location $Root
    try {
        $db = (cmd /c "docker compose ps --status running --services 2>&1") -join ' '
    } finally {
        Pop-Location
    }
    if ($db -match 'postgres') { Write-Host '    database:      running' } else { Write-Host '    database:      not running' }
    $risk = 'down'
    if (Test-Url "http://127.0.0.1:$($ports.riskPort)/health") { $risk = 'up' }
    Write-Host "    risk service:  $risk on port $($ports.riskPort) (pid file: $(Get-SavedId 'risk'))"
    $appUp = Test-Url "http://127.0.0.1:$($ports.port)/health"
    if ($appUp) { Write-Host "    app:           up, http://localhost:$($ports.port)/dashboard" } else { Write-Host "    app:           down (port $($ports.port))" }
    if (Test-Running 'traffic') { Write-Host "    traffic:       running (pid $(Get-SavedId 'traffic'))" } else { Write-Host '    traffic:       not running' }
    if (Test-Running 'analysts') { Write-Host "    analysts:      simulated, running (pid $(Get-SavedId 'analysts'))" } else { Write-Host '    analysts:      simulator not running' }
    if ($appUp) {
        $state = Invoke-RestMethod "http://127.0.0.1:$($ports.port)/admin/risk" -TimeoutSec 5
        Write-Host "    deciding by:   $($state.state)"
        Show-Desk $ports.port
        $report = Invoke-RestMethod "http://127.0.0.1:$($ports.port)/admin/reconciliation" -TimeoutSec 30
        Write-Host "    reconciliation clean: $($report.clean); SUSPENSE $($report.suspenseBalancePaise) paise = $($report.reviewCount) payments in review"
        $d = $report.reviewDesk
        Write-Host "    desk check:    $($d.assignedCount) assigned + $($d.queuedCount) queued; problems: $(@($d.problems).Count)"
    }
    foreach ($name in @('traffic', 'analysts')) {
        $log = Join-Path $StateDir "$name.log"
        if (Test-Path $log) {
            Write-Host "    $name, last lines:"
            Get-Content $log -Tail 3 | ForEach-Object { Write-Host "      $_" }
        }
    }
}

New-Item -ItemType Directory -Force -Path $StateDir | Out-Null

switch ($Command) {
    'start' {
        Assert-Tools
        Start-Database
        $servicePort = $RiskPort
        if (-not (Test-Running 'risk')) {
            $servicePort = Select-RiskPort $RiskPort
        } elseif (Test-Path $PortsFile) {
            $servicePort = (Read-Ports).riskPort
        }
        Save-Ports $Port $servicePort
        Set-Content -Path $NamesFile -Value $Analysts -Encoding ASCII
        Start-Risk $servicePort
        Start-App $Port $servicePort $Analysts
        if (-not $NoTraffic) {
            Start-Traffic $Port
        }
        if (-not $NoAnalysts) {
            Start-Analysts $Port $Analysts
        }
        $url = "http://localhost:$Port/dashboard"
        if (-not $NoBrowser) {
            Start-Process $url
        }
        Write-Host ''
        Write-Host "LedgerGuard is running: $url" -ForegroundColor Green
        Write-Host '  demo.cmd risk-stop       kill the risk service (decisions switch to the fallback rules)'
        Write-Host '  demo.cmd risk-start      start it again'
        Write-Host '  demo.cmd analysts-stop   stop the simulated analysts (they go off duty; work the cases yourself)'
        Write-Host '  demo.cmd analysts-start  start them again'
        Write-Host '  demo.cmd status          what is running'
        Write-Host '  demo.cmd stop            stop everything'
    }
    'risk-stop' {
        Write-Step 'Killing the risk service'
        Stop-Saved 'risk' 'the risk service'
        Write-Host '    new payments are decided by the fallback rules; the breaker opens after 5 failed calls'
    }
    'risk-start' {
        $ports = Read-Ports
        Start-Risk $ports.riskPort
        Write-Host '    the breaker lets a trial call through within 10 s; then the model decides again'
    }
    'analysts-stop' {
        Write-Step 'Stopping the simulated analysts'
        Stop-Analysts (Read-Ports).port (Get-AnalystNames)
        Write-Host '    new cases wait in the shared queue; put an analyst on duty on the dashboard and act as them'
    }
    'analysts-start' {
        Start-Analysts (Read-Ports).port (Get-AnalystNames)
    }
    'status' {
        Show-Status
    }
    'stop' {
        Write-Step 'Stopping'
        Stop-Saved 'analysts' 'the simulated analysts'
        Stop-Saved 'traffic' 'the traffic generator'
        Stop-Saved 'app' 'the app'
        Stop-Saved 'risk' 'the risk service'
        Push-Location $Root
        try {
            cmd /c "docker compose stop 2>&1" | ForEach-Object { Write-Host "    $_" }
        } finally {
            Pop-Location
        }
        $summaryFile = Join-Path $StateDir 'traffic-summary.json'
        if (Test-Path $summaryFile) {
            $s = Get-Content $summaryFile -Raw | ConvertFrom-Json
            Write-Step "Traffic mix produced: $($s.requests) requests in $($s.seconds) s, non-201: $($s.non201)"
            foreach ($kind in $s.kinds.PSObject.Properties) {
                $outs = ($kind.Value.outcomes.PSObject.Properties | ForEach-Object { "$($_.Name) $($_.Value)" }) -join ', '
                Write-Host ("    {0,-10} {1,6}  {2}" -f $kind.Name, $kind.Value.sent, $outs)
            }
        }
        $deskFile = Join-Path $StateDir 'analysts-summary.json'
        if (Test-Path $deskFile) {
            $s = Get-Content $deskFile -Raw | ConvertFrom-Json
            Write-Step "Simulated analysts, $($s.seconds) s"
            foreach ($a in $s.analysts.PSObject.Properties) {
                $counts = ($a.Value.PSObject.Properties | ForEach-Object { "$($_.Name) $($_.Value)" }) -join ', '
                Write-Host ("    {0,-10} {1}" -f $a.Name, $counts)
            }
        }
        Write-Host '    logs: target\demo\'
    }
}
