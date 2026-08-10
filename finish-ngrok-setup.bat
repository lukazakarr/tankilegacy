@echo off
title RetroTanks finish ngrok public setup
cd /d "%~dp0"
echo This expects start-ngrok.bat already running in another window.
echo.
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0tools\update-client-from-ngrok.ps1"
if errorlevel 1 (
  pause
  exit /b 1
)
call "%~dp0build-installer.bat"
echo.
echo ============================================
echo  Friends install: dist\RetroTanks-Setup.exe
echo  You play:        Client\RetroTanks.exe
echo  Keep running:    game server + start-ngrok.bat
echo  Later updates:   sync-client-assets.bat (no new Setup)
echo ============================================
pause
