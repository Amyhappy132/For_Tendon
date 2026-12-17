@echo off
setlocal
cd /d "%~dp0"

rem Switch console to UTF-8 first. A code page of 437/1252 cannot encode Chinese,
rem which is why Chinese banners used to print as "???".
chcp 65001 >nul 2>&1

rem --- 查找可用 JDK（要求 17 及以上，21/25 等新版本也可以） ---
rem 优先级：JAVA_HOME > 仓库内置 .tools\jdk17\jdk-* > PATH 里的 javac
rem 全部用相对路径，换盘符也能跑。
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

echo Using JDK: %JDK%

set "CFG=%~1"
if not defined CFG set "CFG=config.demo.properties"
rem out 必须先建好，否则下面的 copy 会因为目标目录不存在而静默失败（配置/页面全都缺）。
if not exist out mkdir out
copy /Y config*.properties out\ >nul 2>&1
rem /D 只复制更新的文件：新增 sql/*.sql 或改 web 页面不用手动删 out
xcopy /E /Y /Q /D sql out\sql\ >nul
xcopy /E /Y /Q /D web out\web\ >nul

rem Always compile: a stale Main.class silently hides source changes.
echo Compiling backend...
rem 源码清单两个坑：仓库路径含空格（Tendon device）必须加引号；javac 读 @file 时把反斜杠当转义，
rem 会把 \t 吃掉，所以统一换成斜杠。占位符是仓库内相对路径，不写死盘符。
setlocal enabledelayedexpansion
> "out\sources.txt" (
  for /r "src\main\java" %%F in (*.java) do (
    set "SRC=%%F"
    echo "!SRC:\=/!"
  )
)
endlocal
"%JDK%\bin\javac.exe" -encoding UTF-8 -cp "lib\*" -d out @out\sources.txt
if errorlevel 1 (
  echo Compilation failed.
  pause
  exit /b 1
)

cd /d out
echo Starting TendonAI backend with %CFG% ...
echo Open http://localhost:8080/login
"%JDK%\bin\java.exe" -Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8 -cp ".;..\lib\*" com.tendonai.backend.Main "%CFG%"
pause
goto :eof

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
