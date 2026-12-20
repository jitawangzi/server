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

call %workspace%\game\tool\packet_gm.bat

@echo upload 
pscp -pw root %workspace%\..\gm\target\gm.war root@test:/server/game/gm

@echo restart
plink -pw root root@test cd /server/game/gm; /server/game/gm/run.sh stop
ping -n 3 127.1>nul

plink -pw root root@test cd /server/game/gm; /server/game/gm/run.sh start


pause