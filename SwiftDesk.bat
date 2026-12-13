@echo off
setlocal EnableExtensions
cd /d "%~dp0"

set "PY_EXE="

if exist "%~dp0venv\Scripts\python.exe" set "PY_EXE=%~dp0venv\Scripts\python.exe"
if not defined PY_EXE if exist "%~dp0.venv\Scripts\python.exe" set "PY_EXE=%~dp0.venv\Scripts\python.exe"

if not defined PY_EXE (
    for /f "delims=" %%P in ('where python 2^>nul') do (
        echo %%P | findstr /I /C:"WindowsApps" >nul
        if errorlevel 1 (
            if not defined PY_EXE set "PY_EXE=%%P"
        )
    )
)

if not defined PY_EXE (
    for /f "delims=" %%P in ('py -3 -c "import sys; print(sys.executable)" 2^>nul') do (
        if not defined PY_EXE set "PY_EXE=%%P"
    )
)

if not defined PY_EXE (
    if exist "%~dp0dist\SwiftDesk.exe" (
        start "SwiftDesk" "%~dp0dist\SwiftDesk.exe" %*
        exit /b 0
    )
    echo [SwiftDesk] Python 3.10+ was not found on this PC.
    echo Install Python from https://www.python.org/downloads/ and try again.
    pause
    exit /b 1
)

for %%I in ("%PY_EXE%") do set "PYW_EXE=%%~dpIpythonw.exe"
if not exist "%PYW_EXE%" set "PYW_EXE=%PY_EXE%"

"%PY_EXE%" -c "import webview, swiftdesk, fastapi, uvicorn, websockets, av, cryptography, numpy" >nul 2>&1
if errorlevel 1 (
    echo [SwiftDesk] Installing required packages...
    "%PY_EXE%" -m pip install -r "%~dp0requirements.txt"
    if errorlevel 1 (
        echo.
        echo [SwiftDesk] Failed to install dependencies. Please check your internet connection.
        pause
        exit /b 1
    )
)

for %%A in (%*) do if /I "%%~A"=="--headless" goto :run_console

start "SwiftDesk" "%PYW_EXE%" "%~dp0run_swiftdesk.py" %*
exit /b 0

:run_console
"%PY_EXE%" "%~dp0run_swiftdesk.py" %*
exit /b %errorlevel%
