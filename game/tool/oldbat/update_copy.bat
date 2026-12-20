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
if not defined metafolder (
    if exist "%REPO_ROOT%\..\configs\Server" (
        for %%I in ("%REPO_ROOT%\..\configs\Server") do set "metafolder=%%~fI"
    )
)

:: 更新

git -C %metafolder% pull

if %errorlevel% neq 0 (
  echo.
  echo git pull失败，手动处理后重试
  echo.
  pause
  exit /b %ERRORLEVEL%
)

:: svn revert -R .
:: svn cleanup .
:: svn update .


:: pull 一下，防止冲突

:: cd /D %workspace%\game
:: git pull

call %workspace%\game\tool\copy.bat
