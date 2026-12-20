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

set project=protocol

set "file=%workspace%\%project%\pom.xml"
:: mvn clean install
if defined clean (mvn -f %file% clean install ) else ( mvn -f %file% install)


:: 检查 Maven 命令的执行结果
if %ERRORLEVEL% neq 0 (
    echo Maven 命令执行失败，错误代码：%ERRORLEVEL%
    pause
    exit /b %ERRORLEVEL%
)