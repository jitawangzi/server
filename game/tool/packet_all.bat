@echo off
setlocal EnableExtensions
chcp 65001 > nul
:: 打全量包

for %%I in ("%~dp0..\..") do set "REPO_ROOT=%%~fI"
if defined BUILD_WORKSPACE (
    set "workspace=%BUILD_WORKSPACE%"
) else (
    if defined workspace (
        if /I not "%workspace%"=="%REPO_ROOT%" (
            echo [WARN] 检测到外部环境变量 workspace="%workspace%"，已强制锚定到当前仓库 "%REPO_ROOT%"。
        )
    )
    set "workspace=%REPO_ROOT%"
)

:: 初始化变量
call "%~dp0init_env.bat"

set lib.clear=1

:: 指定game工程assembly插件的描述文件xml
set game.assembly.descriptor="-Dgame.assembly.descriptor=package_full.xml"

:: 设置服务器配置目录
:: set game.server=-Dgame.server=%server.id%

::打包
call "%~dp0packet.bat"

pause
