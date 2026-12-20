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

plink -batch -ssh -T -pw root root@test exit

@echo upload
pscp -batch -pw root "%workspace%\game\target\game.zip" root@test:/server/game

@echo stop
plink -batch -T -pw root root@test bash -lc 'source /etc/profile; cd /server/game/gameserver; ./game.sh stop'

@echo install
plink -batch -T -pw root root@test bash -lc 'export LIB_CLEAR=%lib.clear%; source /etc/profile; /server/bin/install_game.sh'

ping -n 1 127.1>nul

@echo start
plink -batch -T -pw root root@test bash -lc 'source /etc/profile; cd /server/game/gameserver; ./game.sh start'

pause