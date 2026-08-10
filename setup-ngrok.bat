@echo off
title RetroTanks ngrok setup
cd /d "%~dp0"
set "NGROK=%~dp0tools\ngrok\ngrok.exe"
if not exist "%NGROK%" (
  echo [ERROR] Missing tools\ngrok\ngrok.exe
  pause
  exit /b 1
)

echo === ngrok auth ===
echo 1. Create free account: https://dashboard.ngrok.com/signup
echo 2. Copy your Authtoken:   https://dashboard.ngrok.com/get-started/your-authtoken
echo.
set /p TOKEN=Paste authtoken here: 
if "%TOKEN%"=="" (
  echo No token entered.
  pause
  exit /b 1
)

"%NGROK%" config add-authtoken %TOKEN%
if errorlevel 1 (
  echo Failed to save token.
  pause
  exit /b 1
)

echo.
echo [OK] Token saved.
echo Next:
echo   1. Start game server (Flash-Tanki-main)
echo   2. start-ngrok.bat
echo   3. update-client-from-ngrok.bat
echo   4. build-installer.bat  -^> send dist\RetroTanks-Setup.exe to friends
pause
