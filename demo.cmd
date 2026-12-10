@echo off
rem LedgerGuard demo. "demo.cmd" starts everything and opens http://localhost:8081/dashboard.
rem Also: demo.cmd risk-stop ^| risk-start ^| analysts-stop ^| analysts-start ^| status ^| stop.
rem Without the simulated analysts: demo.cmd start -NoAnalysts. See demo\demo.ps1 for the options.
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0demo\demo.ps1" %*
