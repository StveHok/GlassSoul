@echo off
chcp 65001 >nul
cd /d "%~dp0"
if not exist "%~dp0.venv\Scripts\python.exe" (
    echo [ERROR] Virtual environment not found: %~dp0.venv\Scripts\python.exe
    pause
    exit /b 1
)
"%~dp0.venv\Scripts\python.exe" "%~dp0scripts\run_gateway.py"
echo.
echo [Gateway exited. Press any key to close...]
pause >nul
