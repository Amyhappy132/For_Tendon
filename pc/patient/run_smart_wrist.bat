@echo off
rem Smart Wrist Monitor launcher (ASCII-only to avoid encoding issues)
rem Activates the project virtual environment and runs the monitor.
chcp 65001 >nul
cd /d "%~dp0"
".venv\Scripts\python.exe" -u smart_wrist_monitor.py
pause
