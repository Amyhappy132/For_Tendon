@echo off
title WristGuard - LAN Host
cd /d "%~dp0"
echo ========================================================
echo  WristGuard - LAN Host Mode
echo.
echo  If Windows Firewall asks, allow PRIVATE networks.
echo ========================================================
echo.
".venv\Scripts\python.exe" -u wristguard_client.py --lan %*
echo.
echo WristGuard has exited. Press any key to close...
pause >nul
