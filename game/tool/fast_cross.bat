@echo off
setlocal EnableExtensions
chcp 65001 > nul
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

:: 只修改game工程代码时，可以用这个快速更新服务器，省略工程打包的编译过程。 
set copytotarget=1

call %workspace%\game\tool\update_copy.bat

call %workspace%\game\tool\packet_game_7z.bat

call %workspace%\game\tool\upload_cross.bat

pause
