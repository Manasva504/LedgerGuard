@echo off
rem LedgerGuard demo. "demo.cmd" starts everything and opens http://localhost:8081/dashboard.
rem Also: demo.cmd risk-stop ^| risk-start ^| status ^| stop. See demo\demo.ps1 for the options.
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0demo\demo.ps1" %*
