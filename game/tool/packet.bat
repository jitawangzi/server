:: packet.bat
@echo off
setlocal EnableExtensions
chcp 65001 > nul

rem ========================================================
rem 路径锚定（默认绑定当前仓库根目录，避免全局 workspace 污染多分支工作区）
rem ========================================================
for %%I in ("%~dp0..\..") do set "REPO_ROOT=%%~fI"

if defined BUILD_WORKSPACE (
    set "workspace=%BUILD_WORKSPACE%"
) else (
    if defined workspace (
        if /I not "%workspace%"=="%REPO_ROOT%" (
            echo [WARN] 检测到外部环境变量 workspace="%workspace%"，已强制锚定到当前仓库 "%REPO_ROOT%"。
            echo        如需显式指定其他目录，请改用 BUILD_WORKSPACE 环境变量。
        )
    )
    set "workspace=%REPO_ROOT%"
)

if not exist "%workspace%" (
    echo [Packet错误] workspace 路径不存在: "%workspace%"
    exit /b 1
)

rem ========================================================
rem 执行打包
rem ========================================================
echo [Maven] 切换工作目录: "%workspace%"
cd /D "%workspace%"

echo [Maven] 设置 Java 选项...
set MAVEN_OPTS=-Dfile.encoding=UTF-8 -Duser.timezone=GMT+08
set JAVA_TOOL_OPTIONS=-Dfile.encoding=UTF-8

echo [Maven] 开始构建...
echo   - Descriptor: %game.assembly.descriptor%
echo   - Server:     %game.server%

rem 执行 Maven 命令
call mvn clean install -f pom.xml %game.assembly.descriptor% %game.server%

if %ERRORLEVEL% neq 0 (
    echo.
    echo [Packet错误] Maven 构建失败！
    exit /b 1
)

echo [Maven] 构建成功。
exit /b 0