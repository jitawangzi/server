@echo off
chcp 65001 > nul
title CrossServer (cross_test)
setlocal

if not defined JAVA_HOME set "JAVA_HOME=D:\Java\jdk-25.0.5.0.2"
if not exist "%JAVA_HOME%\bin\java.exe" set "JAVA_HOME=D:\Java\jdk-25.0.5.0.2"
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
  -Djdk.xml.elementAttributeLimit=0 ^
  -Djdk.xml.entityExpansionLimit=0 ^
  -Djdk.xml.totalEntitySizeLimit=0 ^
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
