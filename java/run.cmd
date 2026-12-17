@echo off
rem Starts the theHunter offline launcher tool.
rem Runs from the toolkit root so it finds certs\, data\ and logs\.
cd /d "%~dp0.."

call "%~dp0..\scripts\find_java.cmd"
if errorlevel 1 (
    pause
    exit /b 1
)

if not exist "java\bin\offline\App.class" (
    echo The tool is not built yet - running java\build.cmd first.
    call "%~dp0build.cmd" nopause
    if errorlevel 1 (
        pause
        exit /b 1
    )
)

cd /d "%~dp0.."
start "" "%JAVAW_EXE%" -cp "java\bin;." offline.App
