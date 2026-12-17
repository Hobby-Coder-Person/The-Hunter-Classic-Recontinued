@echo off
rem One-step build, test, run, and packaging entry point for theHunter Classic Offline.
rem
rem Usage:
rem   build.cmd            Compile Java (+ hunting assist if gcc is on PATH) and run all tests
rem   build.cmd run        Compile if needed and launch the offline launcher
rem   build.cmd test       Run all Java and Python regression test suites
rem   build.cmd package    Build a self-contained redistributable ZIP (needs JDK 17+ with jpackage)
rem   build.cmd install    Build and install "theHunter Offline.exe" right into this folder

setlocal
cd /d "%~dp0"

set "CMD=%~1"
if "%CMD%"=="" set "CMD=all"

if /i "%CMD%"=="run" (
    call "%~dp0Play Offline.cmd"
    exit /b %errorlevel%
)

if /i "%CMD%"=="package" (
    call :run_ps "scripts\package_player.ps1"
    exit /b %errorlevel%
)

if /i "%CMD%"=="install" (
    call :run_ps "scripts\package_player.ps1" -InstallHere
    exit /b %errorlevel%
)

if /i "%CMD%"=="test" goto :tests

rem Default: build Java + optional assist helper, then run tests
echo [1/3] Building Java emulator and launcher...
call "%~dp0java\build.cmd" nopause
if errorlevel 1 exit /b 1

where gcc >nul 2>nul
if %errorlevel%==0 (
    echo [2/3] Building hunting assist helper ^(assist\hunter-assist.exe^)...
    call "%~dp0assist\build.cmd"
    if errorlevel 1 exit /b 1
) else (
    echo [2/3] Skipping assist\hunter-assist.exe ^(gcc not on PATH; optional^).
)

:tests
echo [3/3] Running test suites...
call "%~dp0java\test.cmd"
if errorlevel 1 exit /b 1

where python >nul 2>nul
if %errorlevel%==0 (
    python -B "%~dp0trainer\tools\test_load.py"
    if errorlevel 1 exit /b 1
    python -B "%~dp0trainer\tools\test_schema.py"
    if errorlevel 1 exit /b 1
    python -B "%~dp0trainer\tools\test_remote.py"
    if errorlevel 1 exit /b 1
) else (
    echo Note: Python 3 not found on PATH; skipped Python trainer tests.
)

echo.
echo All builds and tests passed. Run "Play Offline.cmd" to launch, or "build.cmd package" to create a standalone EXE.
exit /b 0

:run_ps
where pwsh >nul 2>nul
if %errorlevel%==0 (
    pwsh -NoProfile -ExecutionPolicy Bypass -File "%~1" %2 %3 %4
) else (
    powershell -NoProfile -ExecutionPolicy Bypass -File "%~1" %2 %3 %4
)
exit /b %errorlevel%
