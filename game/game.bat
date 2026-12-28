@echo off
setlocal enabledelayedexpansion

:: Server Name
set "ServerName=GameServer"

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
    pause
    exit /b 1
)

:: jvm arguments
set JVM_ARGS=-XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=oom.dump ^
-Xmx4g ^
-Xms256m ^
-Xss256k ^
-XX:MaxDirectMemorySize=256m ^
-XX:+UseG1GC ^
-XX:+UseCompressedOops ^
-XX:+SegmentedCodeCache ^
-verbose:gc ^
-XX:+PrintCommandLineFlags ^
-XX:+ExplicitGCInvokesConcurrent ^
-Djava.security.egd=file:/dev/./urandom ^
-Xlog:gc*,safepoint:gc.log:time,uptime:filecount=100,filesize=50M ^
--enable-native-access=ALL-UNNAMED ^
--add-opens java.base/java.lang=ALL-UNNAMED ^
--add-opens java.base/java.util=ALL-UNNAMED -Dio.netty.tryReflectionSetAccessible=true

:: set DEBUG=-agentlib:jdwp=transport=dt_socket,address=*:8011,server=y,suspend=n
:: set PROFILER=-agentpath:/game/jprofiler/bin/linux-x64/libjprofilerti.so=port=8849,nowait

set "APP_CLASSPATH=-cp .;.\resources;.\lib\*;..\lib\*"
set "PROPERTY=-Djava.library.path=C:\usr\local\lib -Djdk.attach.allowAttachSelf=true"
:: set "JPROFILER=-agentpath:C:\server\jprofiler14.0.3\bin\windows-x64\jprofilerti.dll=port=8011,nowait,address=0.0.0.0"
set "APOLLO_ARGS=-Dapp.id=game -Denv=dev -Dapollo.cluster=SYQ -Dserver.run.mode=test -Ddev_meta=http://test:9888"
:: set RUN_MODULE=-Dserver.run.mode=test
:: set LOG_PATH=-DSEVER_PATH=.\logs
set "MAIN_CLASS=cn.game.games.net.game.GameServer"

:: application arguments
set "APP_ARGS=SYQ"


:start
echo begin start %ServerName% server....
echo %APP_ARGS%
"%JAVA_HOME%\bin\java.exe" %JVM_ARGS% %JPROFILER% %PROPERTY% %APOLLO_ARGS% %APP_CLASSPATH% %MAIN_CLASS% %APP_ARGS%

endlocal

pause