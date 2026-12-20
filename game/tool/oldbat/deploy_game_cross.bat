@echo off
setlocal EnableExtensions
chcp 65001 > nul
for %%I in ("%~dp0..\..\..") do set "REPO_ROOT=%%~fI"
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

REM  部署跨服，和game服，调试跨服功能时方便一点

call %workspace%\game\tool\update_copy.bat

call %workspace%\game\tool\packet.bat


call %workspace%\game\tool\upload_cross.bat

call %workspace%\game\tool\upload_game_2.bat

call %workspace%\game\tool\upload.bat

:: pause
