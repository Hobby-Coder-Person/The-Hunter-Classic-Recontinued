@echo off
rem Locates Java and sets JAVA_EXE / JAVAW_EXE / JAVAC_EXE / KEYTOOL_EXE.
rem
rem Called by java\run.cmd, java\build.cmd and certs\regenerate.cmd. Plenty of
rem people have Java installed but not on PATH, and "'java' is not recognized"
rem is a miserable first impression for a tool meant to outlive its own game.
rem
rem The tools are looked up individually rather than assumed to sit together:
rem Oracle's installer puts a shim directory on PATH
rem (C:\Program Files\Common Files\Oracle\Java\javapath) that contains java.exe
rem and javac.exe but NOT keytool.exe, so deriving one path from another finds
rem a file that is not there.
rem
rem Deliberately no setlocal: the caller needs the variables back.

set "JAVA_EXE="
set "JAVAW_EXE="
set "JAVAC_EXE="
set "KEYTOOL_EXE="

rem 1. JAVA_HOME
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" call :use "%JAVA_HOME%\bin"

rem 2. whatever is on PATH
if not defined JAVA_EXE for %%I in (java.exe) do if not "%%~$PATH:I"=="" call :use "%%~dp$PATH:I"

rem 3. the usual install roots - also fills in any tool the hits above lacked
if not defined KEYTOOL_EXE call :scan
if not defined JAVAC_EXE call :scan
if not defined JAVA_EXE call :scan

if not defined JAVA_EXE goto :nojava
if not defined JAVAW_EXE set "JAVAW_EXE=%JAVA_EXE%"
exit /b 0

:scan
for %%R in (
    "%ProgramFiles%\Java"
    "%ProgramFiles%\Eclipse Adoptium"
    "%ProgramFiles%\Microsoft"
    "%ProgramFiles%\Zulu"
    "%ProgramFiles%\Amazon Corretto"
    "%ProgramFiles%\BellSoft"
    "%ProgramFiles(x86)%\Java"
    "%LOCALAPPDATA%\Programs\Eclipse Adoptium"
) do (
    if exist "%%~R" for /d %%D in ("%%~R\*") do call :use "%%~D\bin"
)
goto :eof

:use
set "_JD=%~1"
if "%_JD:~-1%"=="\" set "_JD=%_JD:~0,-1%"
if not defined JAVA_EXE    if exist "%_JD%\java.exe"    set "JAVA_EXE=%_JD%\java.exe"
if not defined JAVAW_EXE   if exist "%_JD%\javaw.exe"   set "JAVAW_EXE=%_JD%\javaw.exe"
if not defined JAVAC_EXE   if exist "%_JD%\javac.exe"   set "JAVAC_EXE=%_JD%\javac.exe"
if not defined KEYTOOL_EXE if exist "%_JD%\keytool.exe" set "KEYTOOL_EXE=%_JD%\keytool.exe"
set "_JD="
goto :eof

:nojava
echo.
echo Java was not found on this PC.
echo.
echo theHunter Offline needs Java 8 or newer. A free build is at:
echo     https://adoptium.net/
echo.
echo If Java IS installed, set JAVA_HOME to its folder and try again.
exit /b 1
