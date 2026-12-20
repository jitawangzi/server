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

:: set server.id=test

call %workspace%\game\tool\update_copy.bat
::打包
call %workspace%\game\tool\packet_all.bat
::部署
call %workspace%\game\tool\upload.bat
pause
