@echo off
setlocal EnableExtensions
chcp 65001 > nul

for %%I in ("%~dp0..\..") do set "REPO_ROOT=%%~fI"

if defined COPY_WORKSPACE (
    set "workspace=%COPY_WORKSPACE%"
) else (
    if defined workspace (
        if /I not "%workspace%"=="%REPO_ROOT%" (
            echo [WARN] 检测到外部环境变量 workspace="%workspace%"，已强制锚定到当前仓库 "%REPO_ROOT%"。
            echo        如需显式指定其他目录，请改用 COPY_WORKSPACE 环境变量。
        )
    )
    set "workspace=%REPO_ROOT%"
)

if not defined metafolder (
    if exist "%REPO_ROOT%\..\configs\Server" (
        for %%I in ("%REPO_ROOT%\..\configs\Server") do set "metafolder=%%~fI"
    )
)

echo metafolder=%metafolder%
echo workspace=%workspace%
echo copytotarget=%copytotarget%

:: 检查变量是否为空及目录存在性
if "%metafolder%"=="" (
    echo [ERROR] metafolder变量未定义，且未找到平级 ..\configs\Server!
    exit /b 1
)
if not exist "%metafolder%" (
    echo [ERROR] metafolder路径不存在: "%metafolder%"
    exit /b 1
)
if "%workspace%"=="" (
    echo [ERROR] workspace变量未定义!
    exit /b 1
)
if not exist "%workspace%" (
    echo [ERROR] workspace路径不存在: "%workspace%"
    exit /b 1
)

echo start copying svn files

echo copy config
xcopy /Y /Q "%metafolder%\output\java\entity" "%workspace%\protocol\src\main\java\cn\game\protocol\generated\config"

echo copy enum
xcopy /Y /Q /EXCLUDE:%workspace%\game\tool\exclude.txt "%metafolder%\output\java\enum" "%workspace%\protocol\src\main\java\cn\game\protocol\generated\enume"

echo copy xml
xcopy /Y /Q "%metafolder%\output\xml\data" "%workspace%\game\src\main\resources\xml"
xcopy /Y /Q "%metafolder%\output\xml\data\GlobalConst.xml" "%workspace%\login\src\main\resources\xml"

if "%copytotarget%"=="1" (
    xcopy /Y /Q "%metafolder%\output\xml\data" "%workspace%\game\target\classes\xml"
    xcopy /Y /Q "%metafolder%\output\xml\data\GlobalConst.xml" "%workspace%\login\target\classes\xml"
)

echo copy manager helper 
xcopy /Y /Q "%metafolder%\output\java\init" "%workspace%\protocol\src\main\java\cn\game\protocol\generated\helper"

echo copy manager 
xcopy /Y /Q "%metafolder%\output\java\manager" "%workspace%\protocol\src\main\java\cn\game\protocol\generated\manager"
