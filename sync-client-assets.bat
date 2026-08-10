@echo off
cd /d "%~dp0"
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0tools\sync-client-assets.ps1"
if errorlevel 1 (
  pause
  exit /b 1
)
echo.
pause
