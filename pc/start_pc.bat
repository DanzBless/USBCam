@echo off
rem Windows entry point for the USBCam receiver (launches without keeping CMD open).
setlocal
cd /d "%~dp0"
if exist "..\.venv\Scripts\pythonw.exe" (
  start "" "..\.venv\Scripts\pythonw.exe" receiver.py %*
  exit /b 0
)
where pythonw >nul 2>nul
if not errorlevel 1 (
  start "" pythonw receiver.py %*
  exit /b 0
)
where python >nul 2>nul
if errorlevel 1 (
  echo Python not found. Install Python 3.10+ first.
  pause
  exit /b 1
)
start "" python receiver.py %*
