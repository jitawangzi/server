@echo off
setlocal EnableExtensions
chcp 65001 > nul

for %%I in ("%~dp0..\..") do set "REPO_ROOT=%%~fI"
if not defined metafolder (
    if exist "%REPO_ROOT%\..\configs\Server" (
        for %%I in ("%REPO_ROOT%\..\configs\Server") do set "metafolder=%%~fI"
    )
)

cd /D "%metafolder%\..\Proto"

git pull

if %errorlevel% neq 0 (
  echo.
  echo git pull失败，手动处理后重试
  echo.
  pause
  goto :eof
)

git add all.proto ProtosMessageID.ts ProtosMessageName.ts

cd /D %metafolder%\..\Excels

git pull

git add ErrorMsgEnum.xlsx

git commit -m "update proto"
setlocal enabledelayedexpansion

REM 推送到远程仓库
 for /f "tokens=*" %%i in ('git rev-parse --abbrev-ref HEAD') do set currentBranch=%%i

git push origin !currentBranch!

endlocal
pause
