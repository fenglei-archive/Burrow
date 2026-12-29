@echo off
setlocal EnableExtensions
rem burrowin desktop launcher (Windows 10/11 x64). ASCII only for safe parsing in cmd.exe.
chcp 65001 >nul
cd /d "%~dp0"
set "APP_HOME=%CD%"
set "JAVAW=%APP_HOME%\jre\bin\javaw.exe"
set "TOR=%APP_HOME%\tor\tor.exe"

if /I "%~1"=="--version" goto :console_version
if /I "%~1"=="--help" goto :console_help

if not exist "%JAVAW%" (
  where javaw >nul 2>nul
  if errorlevel 1 (
    echo burrowin: jre\bin\javaw.exe was not found and Java 17+ is not on PATH.
    echo Extract the complete burrowin Windows package, or install Java 17+ and try again.
    pause
    exit /b 1
  )
  set "JAVAW=javaw"
)

if exist "%TOR%" (
  start "" "%JAVAW%" -Xmx512m -Dfile.encoding=UTF-8 -Dburrowin.bundledTor="%TOR%" -jar "%APP_HOME%\burrowin.jar" %*
) else (
  start "" "%JAVAW%" -Xmx512m -Dfile.encoding=UTF-8 -jar "%APP_HOME%\burrowin.jar" %*
)
exit /b 0

:console_version
if exist "%APP_HOME%\jre\bin\java.exe" (
  "%APP_HOME%\jre\bin\java.exe" -jar "%APP_HOME%\burrowin.jar" --version
) else (
  java -jar "%APP_HOME%\burrowin.jar" --version
)
exit /b %ERRORLEVEL%

:console_help
if exist "%APP_HOME%\jre\bin\java.exe" (
  "%APP_HOME%\jre\bin\java.exe" -jar "%APP_HOME%\burrowin.jar" --help
) else (
  java -jar "%APP_HOME%\burrowin.jar" --help
)
exit /b %ERRORLEVEL%
