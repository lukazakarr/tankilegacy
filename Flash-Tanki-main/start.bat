@echo off
title FlashTanki Server
cd /d "%~dp0"

where java >nul 2>&1
if errorlevel 1 (
  echo [ERROR] java not found in PATH
  pause
  exit /b 1
)

if not exist "build\libs\flashtanki-server-1.0.0-all.jar" (
  echo [ERROR] Missing build\libs\flashtanki-server-1.0.0-all.jar
  pause
  exit /b 1
)

REM Ensure portable MariaDB is running (required for login / garage)
set "MARIADB=%~dp0..\tools\mariadb"
if exist "%MARIADB%\bin\mysqld.exe" (
  tasklist /FI "IMAGENAME eq mysqld.exe" 2>nul | find /I "mysqld.exe" >nul
  if errorlevel 1 (
    echo Starting MariaDB...
    start "" /MIN "%MARIADB%\bin\mysqld.exe" --datadir="%MARIADB%\data" --port=3306 --bind-address=127.0.0.1 --console
    timeout /t 4 /nobreak >nul
  ) else (
    echo MariaDB already running.
  )
) else (
  echo [WARN] Portable MariaDB not found at tools\mariadb — make sure MySQL is running on 3306
)

echo Starting FlashTanki server...
echo Ports: game 2351, resources 8080
echo Keep this window open.
echo.
java -jar "build\libs\flashtanki-server-1.0.0-all.jar"
echo.
echo Server exited with code %ERRORLEVEL%
pause
