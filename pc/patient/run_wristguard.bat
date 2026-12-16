@echo off
rem WristGuard Client launcher (ASCII-only to avoid encoding issues)
rem Starts the local client service and opens the console in a browser.
chcp 65001 >nul
title WristGuard - Tendinitis Prevention System
cd /d "%~dp0"

echo ========================================================
echo  Tendinitis Prevention System - WristGuard Client
echo  The browser will open automatically. Keep this window
echo  open; closing it stops the service.
echo ========================================================
echo.

".venv\Scripts\python.exe" -u wristguard_client.py

echo.
echo WristGuard has exited. Press any key to close this window...
pause >nul
