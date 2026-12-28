@echo off
setlocal
if defined JDK25_HOME set "JAVA_HOME=%JDK25_HOME%"
if not defined JAVA_HOME set "JAVA_HOME=D:\Java\jdk-25.0.5.0.2"
if not exist "%JAVA_HOME%\bin\java.exe" set "JAVA_HOME=D:\Java\jdk-25.0.5.0.2"
if not exist "%JAVA_HOME%\bin\java.exe" (
    echo [ERROR] JDK 25 not found at "%JAVA_HOME%\bin\java.exe". Please set JDK25_HOME or JAVA_HOME to JDK 25.
    exit /b 1
)
set "JAVA_VER_LINE="
for /f "tokens=3" %%v in ('"%JAVA_HOME%\bin\java.exe" -version 2^>^&1 ^| findstr /i "version"') do (
    if not defined JAVA_VER_LINE set "JAVA_VER_LINE=%%~v"
)
for /f "tokens=1 delims=.-_+" %%m in ("%JAVA_VER_LINE%") do set "JAVA_MAJOR=%%m"
if not "%JAVA_MAJOR%"=="25" (
    echo [ERROR] JDK 25 is required, but "%JAVA_HOME%\bin\java.exe" is version "%JAVA_VER_LINE%" ^(major=%JAVA_MAJOR%^).
    exit /b 1
)
"%JAVA_HOME%\bin\java.exe" --enable-native-access=ALL-UNNAMED --add-opens=java.base/java.lang=ALL-UNNAMED --add-opens=java.base/java.util=ALL-UNNAMED -Dio.netty.tryReflectionSetAccessible=true -cp .;./target;./target/classes;./target/lib/* cn.game.simulation.test.gen.FriendListRequest_30000001Test %*
endlocal

