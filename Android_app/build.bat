@echo off
setlocal
cd /d "%~dp0"

rem Android 构建入口：自动使用仓库自带的 JDK 17（.tools\jdk17），免去手配 JAVA_HOME。
set "JDK="
if exist "%~dp0..\.tools\jdk17" for /d %%D in ("%~dp0..\.tools\jdk17\jdk-*") do if not defined JDK set "JDK=%%D"
if not defined JDK if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JDK=%JAVA_HOME%"
if not defined JDK (
  echo JDK 17 not found.
  echo   put a JDK 17 under ..\.tools\jdk17\jdk-* or set JAVA_HOME.
  pause
  exit /b 1
)

set "JAVA_HOME=%JDK%"
echo Using JDK: %JAVA_HOME%

if "%~1"=="" (
  call "%~dp0gradlew.bat" assembleDebug
) else (
  call "%~dp0gradlew.bat" %*
)
