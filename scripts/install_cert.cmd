@echo off
rem Installs the offline emulator CA into the CURRENT USER trusted root store.
rem No admin rights required.
rem Reversible:  certutil -user -delstore Root "theHunter Offline CA"
setlocal
set "CA=%~dp0..\certs\ca.crt"

if not exist "%CA%" (
    echo Missing %CA%
    echo Run certs\regenerate.cmd first to create a CA.
    pause
    exit /b 1
)

certutil -user -addstore Root "%CA%"
if %errorlevel%==0 (echo CA installed OK) else (echo FAILED to install CA)
pause
