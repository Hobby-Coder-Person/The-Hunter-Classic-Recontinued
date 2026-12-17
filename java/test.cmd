@echo off
setlocal
cd /d "%~dp0"
call "%~dp0..\scripts\find_java.cmd"
if errorlevel 1 exit /b 1
if not defined JAVAC_EXE (
    echo Tests require a JDK.
    exit /b 1
)
call "%~dp0build.cmd" nopause
if errorlevel 1 exit /b 1
cd /d "%~dp0"
if not exist test-bin mkdir test-bin
"%JAVAC_EXE%" -encoding UTF-8 -cp bin -d test-bin test\offline\*.java
if errorlevel 1 exit /b 1
"%JAVA_EXE%" -cp "bin;test-bin" offline.RegressionTests
if errorlevel 1 exit /b 1
"%JAVA_EXE%" -cp "bin;test-bin" offline.PreservationTests
if errorlevel 1 exit /b 1
"%JAVA_EXE%" -cp "bin;test-bin" offline.CaptureTests
if errorlevel 1 exit /b 1
"%JAVA_EXE%" -cp "bin;test-bin" offline.SessionTests
if errorlevel 1 exit /b 1
"%JAVA_EXE%" -cp "bin;test-bin" offline.PlayerTests
exit /b %errorlevel%
