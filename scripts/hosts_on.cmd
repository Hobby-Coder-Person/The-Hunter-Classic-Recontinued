@echo off
rem Points theHunter's server names at this PC (requires admin).
rem Undo with hosts_off.cmd.
rem
rem   hosts_on.cmd          the names the game needs. This is what you want.
rem   hosts_on.cmd local    those, plus the optional local-mode names.
rem   hosts_on.cmd live     API-only live capture; leaves website/assets/NAT online.
rem
rem The local-mode names are only for the experimental "client's own local
rem mode" (PROTOCOL.md section 2), so they are not added by default: an
rem experimental feature has no business changing how this machine resolves
rem names until you ask it to.
rem
rem Safe to run repeatedly, and safe to run to switch between the two sets:
rem any existing theHunter block is removed first, so there is never a stale
rem half-updated state to get stuck in.
rem
rem Written with subroutines rather than nested ( ) blocks on purpose - cmd
rem misparses a redirect inside an if-block and silently writes nothing.
rem
rem Keep this list in step with Setup.HOSTNAMES in java\src\offline\Setup.java -
rem the tool's readiness check reports any name that is missing here.
setlocal
rem HOSTS can be pre-set to point at a copy, so this can be tested without
rem touching the machine's real name resolution.
if not defined HOSTS set "HOSTS=%SystemRoot%\System32\drivers\etc\hosts"
set "TMPF=%TEMP%\hosts.thehunter.new"

copy /y "%HOSTS%" "%HOSTS%.thehunter.bak" >nul
if not %errorlevel%==0 (
    echo FAILED to back up the hosts file - run this script as administrator.
    pause
    exit /b 1
)

rem Drop any block we wrote before, so this script is idempotent.
rem The temp is deleted first: a stale one from an interrupted run would be
rem copied over the real hosts file below and merge two generations of
rem entries, which is exactly how this file gets corrupted.
del "%TMPF%" >nul 2>&1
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
 /c:"offline.local" > "%TMPF%"

rem Three things must hold before the filtered file may replace the real
rem one. Without them a failed type/findstr writes an empty or truncated
rem file over the hosts file, deleting entries this script never wrote -
rem telemetry blocks, work intranet names. That has happened.
if not exist "%TMPF%" goto :filterfailed
rem Sizes come from cmd's own %%~z expansion. An external find or wc would
rem be whatever is first on PATH - Git Bash ships a completely different
rem find - and a broken pipe there hangs the script on console input.
set "OLDSIZE=0"
set "NEWSIZE=0"
for %%A in ("%HOSTS%") do set "OLDSIZE=%%~zA"
for %%A in ("%TMPF%") do set "NEWSIZE=%%~zA"
rem Our own block is at most ~25 short lines, so ~900 bytes covers it.
set /a "FLOOR=%OLDSIZE%-900"
if %FLOOR% LSS 0 set "FLOOR=0"
if %NEWSIZE% LSS %FLOOR% goto :filterfailed
rem If our own marker survived, findstr did not filter at all.
findstr /i /c:"theHunter offline emulator" "%TMPF%" >nul 2>&1
if %errorlevel%==0 goto :filterfailed
copy /y "%TMPF%" "%HOSTS%" >nul
if not %errorlevel%==0 (
    echo FAILED to write the hosts file - run this script as administrator.
    pause
    exit /b 1
)
del "%TMPF%" >nul 2>&1

call :line ""
call :line "# --- theHunter offline emulator ---"
if /i "%~1"=="live" goto :livehosts
call :host gameserver.thehunter.com
call :host apiv2.thehunter.com
call :host api.thehunter.com
call :host www.thehunter.com
call :host static.thehunter.com
call :host avatar.thehunter.com
call :host map.thehunter.com
call :host punchthrough.thehunter.com
call :host gameserver.thehunterbeta.com
call :host apiv2.thehunterbeta.com
call :host static.thehunterbeta.com
call :host avatar.thehunterbeta.com
call :host map.thehunterbeta.com

if /i "%~1"=="local" call :addlocal
if /i not "%~1"=="local" echo Local-mode names left out. Run "hosts_on.cmd local" for those.
goto :finishhosts

:livehosts
call :host gameserver.thehunter.com
call :host api.thehunter.com
call :host apiv2.thehunter.com
call :host gameserver.thehunterbeta.com
call :host api.thehunterbeta.com
call :host apiv2.thehunterbeta.com
if /i "%~2"=="nopunch" (
    call :host punchthrough.thehunter.com
    echo Live capture, NAT punchthrough BLACKHOLED.
    echo   Nothing listens on UDP 9090, so the game cannot reach the
    echo   punchthrough server. A host streams to it continuously, so this
    echo   is the test of whether hosting survives without it.
) else (
    echo Live capture: API hosts only. Website, artwork and NAT use official servers.
)

:finishhosts

call :line "# --- end theHunter offline emulator ---"

rem A live-mode redirect without a recorder behind it is a dead socket, and
rem the only symptom the player sees is a launcher stuck on the login screen
rem forever. Say so here, where the mistake is actually being made.
if /i not "%~1"=="live" goto :skiprecordercheck
set "RECORDER="
for /f %%A in ('curl.exe -s -m 2 -o nul -w "%%{http_code}" http://127.0.0.1/_offline/live-status 2^>nul') do set "RECORDER=%%A"
if "%RECORDER%"=="200" (
    echo Recorder is running - the redirected hosts will be answered.
) else (
    echo.
    echo   ********************************************************************
    echo   *  THE RECORDER IS NOT RUNNING.                                  *
    echo   *                                                                *
    echo   *  api.thehunter.com now points at this machine and nothing      *
    echo   *  is listening, so the launcher will hang on the login          *
    echo   *  screen. That is the only symptom you will see.                *
    echo   *                                                                *
    echo   *  Start it before launching the game:                           *
    echo   *      scripts\record_live.cmd                                   *
    echo   *                                                                *
    echo   *  Or undo these redirects with:                                 *
    echo   *      scripts\hosts_off.cmd                                     *
    echo   ********************************************************************
    echo.
)
:skiprecordercheck

if not defined HUNTER_HOSTS_TEST ipconfig /flushdns >nul 2>&1
echo.
echo Hosts entries written. Backup: %HOSTS%.thehunter.bak
pause
exit /b 0

:addlocal
call :host gameserver.huntoffline.test
call :host apiv2.huntoffline.test
call :host api.huntoffline.test
call :host www.huntoffline.test
call :host static.huntoffline.test
call :host avatar.huntoffline.test
call :host map.huntoffline.test
echo Local-mode names included.
goto :eof

:host
>>"%HOSTS%" echo 127.0.0.1 %~1
goto :eof

:line
rem An empty argument must become a blank line, not "ECHO is off." - and the
rem redirect stays out of the if-block, which cmd misparses.
if "%~1"=="" goto :blankline
>>"%HOSTS%" echo %~1
goto :eof
:blankline
>>"%HOSTS%" echo.
goto :eof

:filterfailed
echo.
echo FAILED: the hosts filter did not produce a usable file.
echo The hosts file was NOT changed. Nothing to undo.
del "%TMPF%" >nul 2>&1
pause
exit /b 1
