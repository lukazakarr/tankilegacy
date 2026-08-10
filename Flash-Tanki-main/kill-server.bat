@echo off
title Kill FlashTanki Server
cd /d "%~dp0"

echo Stopping FlashTanki server processes...
powershell -NoProfile -ExecutionPolicy Bypass -Command ^
  "$killed=0; Get-CimInstance Win32_Process -Filter \"Name='java.exe'\" | Where-Object { $_.CommandLine -match 'flashtanki-server' } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue; Write-Host ('Killed PID ' + $_.ProcessId); $killed++ }; if ($killed -eq 0) { Write-Host 'No flashtanki-server java process found.' } else { Write-Host ('Stopped ' + $killed + ' process(es).') }"

echo.
pause
