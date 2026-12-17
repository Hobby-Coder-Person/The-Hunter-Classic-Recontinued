@echo off
rem Compiles the offline launcher. Needs a JDK (not just a JRE) - Java 8 or newer.
cd /d "%~dp0"

call "%~dp0..\scripts\find_java.cmd"
if errorlevel 1 (
    if not "%1"=="nopause" pause
    exit /b 1
)

if not defined JAVAC_EXE (
    echo.
    echo Found a Java runtime but no compiler ^(javac^):
    echo     %JAVA_EXE%
    echo.
    echo Building needs a JDK. Get one from https://adoptium.net/ - or just use
    echo the java\bin\ classes that ship with the toolkit and skip building.
    if not "%1"=="nopause" pause
    exit /b 1
)

if not exist bin mkdir bin

rem --release needs JDK 9+; fall back to a plain build on an old JDK 8.
"%JAVAC_EXE%" -encoding UTF-8 --release 8 -Xlint:-options -d bin src\offline\*.java 2>nul
if not %errorlevel%==0 "%JAVAC_EXE%" -encoding UTF-8 -d bin src\offline\*.java

set "BUILD_RESULT=%errorlevel%"
if %BUILD_RESULT%==0 (echo Build OK) else (echo Build FAILED)
if not "%1"=="nopause" pause
exit /b %BUILD_RESULT%
