@echo off
setlocal
cd /d "%~dp0"

rem Switch console to UTF-8 first. A code page of 437/1252 cannot encode Chinese,
rem which is why Chinese banners used to print as "???".
chcp 65001 >nul 2>&1

rem --- 找一个 JDK 17：优先仓库自带的，其次 JAVA_HOME；全部用相对路径，换盘符也能跑 ---
set "JDK="
if exist "%~dp0..\.tools\jdk17" for /d %%D in ("%~dp0..\.tools\jdk17\jdk-*") do if not defined JDK set "JDK=%%D"
if not defined JDK if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JDK=%JAVA_HOME%"
if not defined JDK (
  echo JDK 17 not found.
  echo   put a JDK 17 under ..\.tools\jdk17\jdk-* or set JAVA_HOME.
  pause
  exit /b 1
)

set "CFG=%~1"
if not defined CFG set "CFG=config.demo.properties"
rem out 必须先建好，否则下面的 copy 会因为目标目录不存在而静默失败（配置/页面全都缺）。
if not exist out mkdir out
copy /Y config*.properties out\ >nul 2>&1
if not exist "out\web\login.html" xcopy /E /Y /Q web out\web\ >nul
if not exist "out\sql\backend_auth.sql" xcopy /E /Y /Q sql out\sql\ >nul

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
