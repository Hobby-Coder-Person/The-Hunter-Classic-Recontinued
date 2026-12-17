@echo off
rem Opens the offline launcher, which supplies the native client's connect arguments.
rem Use its Launch theHunter (offline) button after the setup checks pass.
setlocal
call "%~dp0java\run.cmd"
exit /b %errorlevel%
