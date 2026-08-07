@echo off
chcp 65001 >nul
title TankiLegacy Sync
cd /d "%~dp0"

echo Syncing latest changes from GitHub...
git pull
echo.
echo Done.
pause
