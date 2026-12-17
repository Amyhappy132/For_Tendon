@echo off
setlocal
cd /d "%~dp0"

rem Android 构建入口：自动查找可用 JDK（要求 17 及以上，21/25 等新版本也可以）。
rem 优先级：JAVA_HOME > 仓库内置 .tools\jdk17\jdk-* > PATH 里的 javac，免去手配环境变量。
set "JDK="
if defined JAVA_HOME call :try_jdk "%JAVA_HOME%"
if not defined JDK if exist "%~dp0..\.tools\jdk17" for /d %%D in ("%~dp0..\.tools\jdk17\jdk-*") do if not defined JDK call :try_jdk "%%~fD"
if not defined JDK for /f "delims=" %%J in ('where javac 2^>nul') do if not defined JDK call :try_jdk "%%~dpJ.."
if not defined JDK (
  echo JDK 17 or newer not found.
  echo   Install JDK 17+ ^(21/25 also work^), set JAVA_HOME, or put it under ..\.tools\jdk17\jdk-*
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
exit /b %ERRORLEVEL%

rem ------------------------------------------------------------
rem 尝试把 %1 当成 JDK 目录：存在 javac/java 且主版本 >= 17 才采用
rem ------------------------------------------------------------
:try_jdk
if defined JDK exit /b 0
if "%~1"=="" exit /b 0
if not exist "%~1\bin\javac.exe" exit /b 0
if not exist "%~1\bin\java.exe" exit /b 0
"%~1\bin\javac.exe" -version > "%TEMP%\tendonai_jdkver.txt" 2>&1
set "JVER="
set "JMAJ="
set /p JVER=<"%TEMP%\tendonai_jdkver.txt" 2>nul
del "%TEMP%\tendonai_jdkver.txt" >nul 2>&1
for /f "tokens=2 delims= " %%V in ("%JVER%") do set "JVER=%%V"
for /f "tokens=1 delims=." %%M in ("%JVER%") do set "JMAJ=%%M"
if not defined JMAJ exit /b 0
echo %JMAJ%| findstr /r "^[0-9][0-9]*$" >nul || exit /b 0
if %JMAJ% LSS 17 (
  echo Skipping JDK %JVER% ^(need 17 or newer^): %~1
  exit /b 0
)
set "JDK=%~1"
exit /b 0
