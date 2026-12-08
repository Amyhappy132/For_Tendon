@echo off
setlocal
cd /d "%~dp0"

set "JDK="
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JDK=%JAVA_HOME%"
if not defined JDK if exist "D:\Codes\TendonAI\.gradle\jdk17\jdk-17.0.21.1+2\bin\java.exe" set "JDK=D:\Codes\TendonAI\.gradle\jdk17\jdk-17.0.21.1+2"
if not defined JDK (
  echo JDK 17+ not found. Please set JAVA_HOME.
  exit /b 1
)

set "CFG=%~1"
if not defined CFG set "CFG=config.demo.properties"
copy /Y config*.properties out\ >nul 2>&1
if not exist "out\web\login.html" xcopy /E /Y /Q web out\web\ >nul
if not exist "out\sql\backend_auth.sql" xcopy /E /Y /Q sql out\sql\ >nul

if not exist "out\com\tendonai\backend\Main.class" (
  echo Compiling backend...
  if not exist out mkdir out
  dir /b /s "src\main\java\*.java" > "out\sources.txt"
  "%JDK%\bin\javac.exe" -encoding UTF-8 -cp "lib\*" -d out @out\sources.txt
  if errorlevel 1 (
    echo Compilation failed.
    exit /b 1
  )
)

cd /d out
echo Starting TendonAI backend with %CFG% ...
echo Open http://localhost:8080/login
"%JDK%\bin\java.exe" -Dfile.encoding=UTF-8 -cp ".;..\lib\*" com.tendonai.backend.Main "%CFG%"
