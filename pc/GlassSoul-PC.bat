@echo off
cd /d "%~dp0"
if not exist ".venv\Scripts\pythonw.exe" (
    echo Please install requirements-desktop.txt in .venv first.
    pause
    exit /b 1
)
start "" ".venv\Scripts\pythonw.exe" "mirror.pyw"
