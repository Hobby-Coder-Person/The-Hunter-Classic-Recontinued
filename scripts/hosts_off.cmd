@echo off
rem Removes theHunter offline emulator entries from the hosts file (requires admin).
rem This restores normal name resolution, so the game talks to the real servers
rem again - while there still are any.
setlocal
rem HOSTS can be pre-set to point at a copy, so this can be tested without
rem touching the machine's real name resolution - same as hosts_on.cmd.
if not defined HOSTS set "HOSTS=%SystemRoot%\System32\drivers\etc\hosts"

findstr /c:"thehunter" "%HOSTS%" >nul 2>&1
if not %errorlevel%==0 (
    echo No theHunter entries found in the hosts file.
    pause
    exit /b 0
)

copy /y "%HOSTS%" "%HOSTS%.thehunter.bak" >nul

del "%TEMP%\hosts.new" >nul 2>&1
type "%HOSTS%" | findstr /v /i ^
 /c:"theHunter offline emulator" ^
 /c:"gameserver.thehunter" ^
 /c:"apiv2.thehunter" ^
 /c:"api.thehunter" ^
 /c:"www.thehunter" ^
 /c:"static.thehunter" ^
 /c:"avatar.thehunter" ^
 /c:"map.thehunter" ^
 /c:"punchthrough.thehunter" ^
 /c:"thehunterbeta" ^
 /c:"huntoffline.test" ^
 /c:"ECHO is off" ^
 /c:"offline.local" > "%TEMP%\hosts.new"

rem Three things must hold before the filtered file may replace the real
rem one. Without them a failed type/findstr writes an empty or truncated
rem file over the hosts file, deleting entries this script never wrote -
rem telemetry blocks, work intranet names. That has happened.
if not exist "%TEMP%\hosts.new" goto :filterfailed
rem Sizes come from cmd's own %%~z expansion. An external find or wc would
rem be whatever is first on PATH - Git Bash ships a completely different
rem find - and a broken pipe there hangs the script on console input.
set "OLDSIZE=0"
set "NEWSIZE=0"
for %%A in ("%HOSTS%") do set "OLDSIZE=%%~zA"
for %%A in ("%TEMP%\hosts.new") do set "NEWSIZE=%%~zA"
rem Our own block is at most ~25 short lines, so ~900 bytes covers it.
set /a "FLOOR=%OLDSIZE%-900"
if %FLOOR% LSS 0 set "FLOOR=0"
if %NEWSIZE% LSS %FLOOR% goto :filterfailed
rem If our own marker survived, findstr did not filter at all.
findstr /i /c:"theHunter offline emulator" "%TEMP%\hosts.new" >nul 2>&1
if %errorlevel%==0 goto :filterfailed
copy /y "%TEMP%\hosts.new" "%HOSTS%" >nul
if not %errorlevel%==0 (
    echo FAILED to write the hosts file - run this script as administrator.
    pause
    exit /b 1
)
del "%TEMP%\hosts.new" >nul 2>&1

ipconfig /flushdns >nul 2>&1
echo Hosts entries removed. Backup: %HOSTS%.thehunter.bak
pause
exit /b 0

:filterfailed
echo.
echo FAILED: the hosts filter did not produce a usable file.
echo The hosts file was NOT changed. Nothing to undo.
del "%TEMP%\hosts.new" >nul 2>&1
pause
exit /b 1
