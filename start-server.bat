@echo off
chcp 65001 >nul
title TankiLegacy Server
cd /d "%~dp0"

echo ==========================================
echo   TankiLegacy - Sync ^& Start Server
echo ==========================================

echo.
echo [1/2] Syncing latest changes from GitHub...
git pull
if errorlevel 1 (
    echo WARNING: git pull failed. Starting server with local files.
)

echo.
echo [2/2] Starting local server on http://localhost:8080 ...
echo Press Ctrl+C to stop the server.
echo.

where python >nul 2>nul
if %errorlevel%==0 (
    start "" http://localhost:8080
    python -m http.server 8080
    goto :eof
)

where py >nul 2>nul
if %errorlevel%==0 (
    start "" http://localhost:8080
    py -m http.server 8080
    goto :eof
)

where node >nul 2>nul
if %errorlevel%==0 (
    start "" http://localhost:8080
    npx --yes http-server -p 8080 .
    goto :eof
)

echo ERROR: Neither Python nor Node.js found. Please install one of them.
pause
