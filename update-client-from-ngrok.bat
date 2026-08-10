@echo off
cd /d "%~dp0"
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0tools\update-client-from-ngrok.ps1"
if errorlevel 1 (
  pause
  exit /b 1
)
echo.
echo Building installer...
call "%~dp0build-installer.bat"
echo.
echo DONE: dist\RetroTanks-Setup.exe
pause
