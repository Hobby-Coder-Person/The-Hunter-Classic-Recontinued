@echo off
rem Regenerates the local CA and the *.thehunter.com server certificate.
rem
rem Why this exists: a certificate that expires is a dead man's switch on a
rem preservation project. These are minted for 100 years and use nothing but
rem keytool, which ships with every Java install - so the toolkit can always
rem rebuild its own trust, on any PC, long after this repository is a fossil.
rem
rem After running this, re-install the CA (scripts\install_cert.cmd or the
rem "Install local CA certificate" button) - the old one no longer matches.
setlocal
cd /d "%~dp0"

call "%~dp0..\scripts\find_java.cmd"
if errorlevel 1 (
    pause
    exit /b 1
)

set "KEYTOOL=%KEYTOOL_EXE%"
if not exist "%KEYTOOL%" (
    echo.
    echo keytool.exe was not found on this PC.
    echo.
    echo It ships with every Java install, but Oracle's launcher shim on PATH
    echo does not contain it. Set JAVA_HOME to a real Java folder - the one
    echo with bin\keytool.exe inside it - and run this again:
    echo.
    echo     set JAVA_HOME=C:\Program Files\Java\jdk-21
    echo     certs\regenerate.cmd
    echo.
    pause
    exit /b 1
)
echo Using keytool: %KEYTOOL%

set "PW=offline"
set "DAYS=36500"
set "SAN=san=dns:thehunter.com,dns:*.thehunter.com,dns:thehunterbeta.com,dns:*.thehunterbeta.com,dns:thehunterdev.com,dns:*.thehunterdev.com,dns:huntoffline.test,dns:*.huntoffline.test,dns:localhost,ip:127.0.0.1"

echo Backing up the current certificates...
if exist ca.crt     copy /y ca.crt     ca.crt.bak     >nul
if exist server.p12 copy /y server.p12 server.p12.bak >nul
del /q ca.p12 server.p12 server.csr server.crt chain.crt 2>nul

echo Creating the certificate authority ^(valid %DAYS% days^)...
"%KEYTOOL%" -genkeypair -alias ca -keyalg RSA -keysize 2048 -validity %DAYS% ^
  -dname "CN=theHunter Offline CA, O=theHunter Offline Preservation" ^
  -ext "bc:c=ca:true,pathlen:1" -ext "ku:c=keyCertSign,cRLSign" ^
  -keystore ca.p12 -storetype PKCS12 -storepass %PW% -keypass %PW% || goto :fail

"%KEYTOOL%" -exportcert -rfc -alias ca -keystore ca.p12 -storepass %PW% -file ca.crt || goto :fail

echo Creating the server key for *.thehunter.com...
"%KEYTOOL%" -genkeypair -alias offline -keyalg RSA -keysize 2048 -validity %DAYS% ^
  -dname "CN=gameserver.thehunter.com, O=theHunter Offline Preservation" ^
  -keystore server.p12 -storetype PKCS12 -storepass %PW% -keypass %PW% || goto :fail

"%KEYTOOL%" -certreq -alias offline -keystore server.p12 -storepass %PW% -file server.csr || goto :fail

echo Signing it with the CA...
"%KEYTOOL%" -gencert -alias ca -keystore ca.p12 -storepass %PW% -validity %DAYS% -rfc ^
  -infile server.csr -outfile server.crt ^
  -ext "%SAN%" -ext "bc=ca:false" ^
  -ext "ku=digitalSignature,keyEncipherment" -ext "eku=serverAuth" || goto :fail

echo Installing the signed chain into the keystore...
copy /b server.crt + ca.crt chain.crt >nul
"%KEYTOOL%" -importcert -noprompt -alias ca -file ca.crt -keystore server.p12 -storepass %PW% || goto :fail
"%KEYTOOL%" -importcert -noprompt -alias offline -file chain.crt -keystore server.p12 -storepass %PW% || goto :fail

del /q ca.p12 server.csr chain.crt 2>nul

echo.
echo Done. New certificates:
"%KEYTOOL%" -list -v -keystore server.p12 -storepass %PW% 2>nul | findstr /c:"Valid from" /c:"DNSName"
echo.
echo NOW RE-INSTALL THE CA:  scripts\install_cert.cmd
echo (the old "theHunter Offline CA" in your store no longer matches this key)
pause
exit /b 0

:fail
echo.
echo Certificate generation FAILED. The previous files are still in ca.crt.bak
echo and server.p12.bak - rename them back if you need them.
pause
exit /b 1
