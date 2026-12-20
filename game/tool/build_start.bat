:: build_start.bat
@echo off
:: 设置编码，防止乱码
chcp 65001 > nul

echo ========================================================
echo              正在初始化构建环境...
echo ========================================================

:: ---------------------------------------------------------
:: 1. 路径锚定（默认绑定当前仓库根目录，避免全局 workspace 污染多分支工作区）
:: ---------------------------------------------------------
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

:: 检查路径是否真的存在
if not exist "%workspace%" (
    echo.
    echo [致命错误] workspace 指向的路径不存在！
    echo 当前值: "%workspace%"
    echo.
    exit /b 1
)

:: 自动探测平级 ..\configs\Server
if not defined metafolder (
    if exist "%REPO_ROOT%\..\configs\Server" (
        for %%I in ("%REPO_ROOT%\..\configs\Server") do set "metafolder=%%~fI"
    )
)

:: 检查 metafolder
if not defined metafolder (
    echo.
    echo [致命错误] 环境变量 metafolder 未定义，且未找到平级 ..\configs\Server！
    echo.
    exit /b 1
)

if not exist "%metafolder%" (
    echo.
    echo [致命错误] metafolder 指向的路径不存在！
    echo 当前值: "%metafolder%"
    echo.
    exit /b 1
)

echo [环境检查] Workspace : "%workspace%"
echo [环境检查] Metafolder: "%metafolder%"
echo.

:: ---------------------------------------------------------
:: 2. 参数配置
:: ---------------------------------------------------------
set BRANCH_DEV=dev
set BRANCH_RELEASE=pre_release

set SCRIPT_UPDATE=update_copy.bat
set SCRIPT_PACKET=packet.bat

:: ---------------------------------------------------------
:: 3. 菜单选择
:: ---------------------------------------------------------
:MENU
echo ========================================================
echo           自动化构建系统
echo ========================================================
echo 1. 构建 开发环境包 (%BRANCH_DEV%)
echo 2. 构建 正式发布包 (%BRANCH_RELEASE%)
echo.
set /p choice=请输入选项 (1 或 2): 

if "%choice%"=="1" (
    set TARGET_CODE_BRANCH=%BRANCH_DEV%
    set BUILD_TYPE=开发版
    goto GIT_PROCESS
)
if "%choice%"=="2" (
    set TARGET_CODE_BRANCH=%BRANCH_RELEASE%
    set BUILD_TYPE=正式版
    goto GIT_PROCESS
)
echo [错误] 输入无效，请重新输入。
goto MENU

:: ---------------------------------------------------------
:: 4. Git 处理
:: ---------------------------------------------------------
:GIT_PROCESS
echo.
echo [阶段 1/3] 处理主工程 Git...
echo 正在进入目录: "%workspace%"
cd /d "%workspace%"

echo [Git] 切换到分支: %TARGET_CODE_BRANCH%
git checkout %TARGET_CODE_BRANCH%
if errorlevel 1 goto ERROR_EXIT

echo [Git] 拉取最新代码...
git pull
if errorlevel 1 goto ERROR_EXIT

:: ---------------------------------------------------------
:: 5. 执行子脚本
:: ---------------------------------------------------------
:RUN_SCRIPTS
:: 切回脚本所在目录，确保能找到 update_copy.bat
cd /d "%~dp0"

echo.
echo [阶段 2/3] 执行资源同步 (%SCRIPT_UPDATE%)...
if not exist "%SCRIPT_UPDATE%" (
    echo [错误] 找不到脚本: %SCRIPT_UPDATE%
    goto ERROR_EXIT
)
call "%SCRIPT_UPDATE%"
if errorlevel 1 goto ERROR_EXIT

echo.
echo [阶段 3/3] 执行 Maven 打包 (%SCRIPT_PACKET%)...
if not exist "%SCRIPT_PACKET%" (
    echo [错误] 找不到脚本: %SCRIPT_PACKET%
    goto ERROR_EXIT
)
call "%SCRIPT_PACKET%"
if errorlevel 1 goto ERROR_EXIT

echo.
echo ========================================================
echo        %BUILD_TYPE% 构建全部完成！
echo ========================================================
pause
exit /b 0

:: ---------------------------------------------------------
:: 错误处理模块
:: ---------------------------------------------------------
:ERROR_EXIT
echo.
echo [流程终止] 出现错误，请检查上方红色报错信息。
pause
exit /b 1