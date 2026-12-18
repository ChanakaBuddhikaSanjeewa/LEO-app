@echo off
cd /d "%~dp0"
start "" pythonw.exe "%~dp0main.py"
if %ERRORLEVEL% NEQ 0 (
    python "%~dp0main.py"
)
