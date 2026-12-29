@echo off
setlocal EnableExtensions
chcp 65001 >nul
cd /d "%~dp0"
set "APP_HOME=%CD%"
set "TOR=%APP_HOME%\tor\tor.exe"
if exist "%TOR%" (
  set "TORARG=-Dburrowin.bundledTor=%TOR%"
) else (
  set "TORARG="
)
if exist "%APP_HOME%\jre\bin\java.exe" (
  "%APP_HOME%\jre\bin\java.exe" -Xmx512m -Dfile.encoding=UTF-8 %TORARG% -jar "%APP_HOME%\burrowin.jar"
) else (
  java -Xmx512m -Dfile.encoding=UTF-8 %TORARG% -jar "%APP_HOME%\burrowin.jar"
)
echo.
echo burrowin exited with code %ERRORLEVEL%.
pause
