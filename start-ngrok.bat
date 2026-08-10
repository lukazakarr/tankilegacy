@echo off
title RetroTanks ngrok tunnels
cd /d "%~dp0"
set "NGROK=%~dp0tools\ngrok\ngrok.exe"
set "TUNNELS=%~dp0tools\ngrok\tunnels.yml"
set "DEFAULT=%LOCALAPPDATA%\ngrok\ngrok.yml"

if not exist "%NGROK%" (
  echo [ERROR] Missing tools\ngrok\ngrok.exe
  pause
  exit /b 1
)
if not exist "%DEFAULT%" (
  echo [ERROR] ngrok not authenticated. Run setup-ngrok.bat first.
  pause
  exit /b 1
)

echo Starting ngrok: TCP 2351 (game) + HTTP 8080 (resources)
echo Keep this window OPEN while friends play.
echo After it connects, run: update-client-from-ngrok.bat
echo.
"%NGROK%" start --all --config "%DEFAULT%" --config "%TUNNELS%"
pause
