@echo off
chcp 65001 > nul
title CrossServer (cross_test)
setlocal

if defined JDK25_HOME set "JAVA_HOME=%JDK25_HOME%"
if not defined JAVA_HOME set "JAVA_HOME=D:\Java\jdk-25.0.5.0.2"
if not exist "%JAVA_HOME%\bin\java.exe" set "JAVA_HOME=D:\Java\jdk-25.0.5.0.2"
if not exist "%JAVA_HOME%\bin\java.exe" (
    echo [ERROR] JDK 25 not found at "%JAVA_HOME%\bin\java.exe". Please set JDK25_HOME or JAVA_HOME to JDK 25.
    pause
    exit /b 1
)
set "JAVA_VER_LINE="
for /f "tokens=3" %%v in ('"%JAVA_HOME%\bin\java.exe" -version 2^>^&1 ^| findstr /i "version"') do (
    if not defined JAVA_VER_LINE set "JAVA_VER_LINE=%%~v"
)
for /f "tokens=1 delims=.-_+" %%m in ("%JAVA_VER_LINE%") do set "JAVA_MAJOR=%%m"
if not "%JAVA_MAJOR%"=="25" (
    echo [ERROR] JDK 25 is required, but "%JAVA_HOME%\bin\java.exe" is version "%JAVA_VER_LINE%" ^(major=%JAVA_MAJOR%^).
    echo         Please set JDK25_HOME or JAVA_HOME to JDK 25.
    pause
    exit /b 1
)
set "PATH=%JAVA_HOME%\bin;%PATH%"
for %%I in ("%~dp0.") do set "REPO_ROOT=%%~fI"
set "workspace=%REPO_ROOT%"
if not defined metafolder (
    if exist "%REPO_ROOT%\..\configs\Server" (
        for %%I in ("%REPO_ROOT%\..\configs\Server") do set "metafolder=%%~fI"
    ) else (
        set "metafolder=D:\work-all\game\configs\Server"
    )
)
if "%APOLLO_META%"=="" set "APOLLO_META=http://127.0.0.1:9888"

cd /d "%workspace%\game"

echo ========================================================
echo   Starting CrossServer [cross_test]...
echo ========================================================

"%JAVA_HOME%\bin\java.exe" ^
  -Dapp.id=cross ^
  -Denv=dev ^
  -Dapollo.cluster=SYQ ^
  -Dapollo.configService=%APOLLO_META% ^
  -Ddev_meta=%APOLLO_META% ^
  -DdefaultNetworkIp=127.0.0.1 ^
  --enable-native-access=ALL-UNNAMED ^
  --add-opens=java.base/java.lang=ALL-UNNAMED ^
  --add-opens=java.base/java.util=ALL-UNNAMED ^
  -Dio.netty.tryReflectionSetAccessible=true ^
  -Dfile.encoding=utf-8 ^
  -Dserver.run.mode=test ^
  -Djdk.attach.allowAttachSelf=true ^
  -Dzookeeper.clientCnxnSocket=org.apache.zookeeper.ClientCnxnSocketNetty ^
  -Dworkspace="%workspace%" ^
  -Dmetafolder="%metafolder%" ^
  -cp ".;target\classes;target\lib\*" ^
  cn.game.games.net.cross.CrossServer ^
  cross_test

pause
