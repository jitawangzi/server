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

:: rd "%workspace%\game\target\resources"

del "%workspace%\game\target\game.zip"

:: mkdir "%workspace%\game\target\resources"

:: xcopy /S /Y /Q "%workspace%\game\target\classes" "%workspace%\game\target\resources" /EXCLUDE:%workspace%\game\tool\game.zip_exclude.txt

"%workspace%\game\tool\7z\7za" a "%workspace%\game\target\game.zip" "%workspace%\game\target\classes\*"
