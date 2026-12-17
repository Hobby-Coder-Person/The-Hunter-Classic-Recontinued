@echo off
rem Builds hunter-assist.exe from hunter_assist.c with MinGW-w64 gcc (x86_64).
rem Static, so the exe needs no runtime DLLs; GUI subsystem, so starting it
rem from the launcher opens no console window. Its output still reaches the
rem launcher through the pipe.
setlocal
cd /d "%~dp0"
where gcc >nul 2>&1
if errorlevel 1 (
    echo gcc was not found. Install MinGW-w64, for example: winget install BrechtSanders.WinLibs.POSIX.UCRT
    exit /b 1
)
gcc -O2 -Wall -Wextra -std=c11 -static -mwindows -o hunter-assist.exe hunter_assist.c -luser32 -lgdi32
if errorlevel 1 (
    echo Build FAILED
    exit /b 1
)
echo Build OK: %~dp0hunter-assist.exe
exit /b 0
