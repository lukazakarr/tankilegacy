@echo off
cd /d "%~dp0"
echo Building PUBLIC installer (requires start-ngrok.bat running)...
call "tools\installer\build-installer.bat"
