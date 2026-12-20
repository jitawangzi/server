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

@echo upload 
"C:\Program Files\PuTTY"\pscp -i D:\key.ppk "%workspace%\game\target\game.zip" root@gsali:/server/game

@echo stop
"C:\Program Files\PuTTY"\plink -i D:\key.ppk root@gsali source /etc/profile; cd /server/game/gameserver; /server/game/gameserver/game.sh stop
ping -n 3 127.1>nul

@echo install 
"C:\Program Files\PuTTY"\plink -i D:\key.ppk root@gsali source /etc/profile; /server/game/bin/install_game.sh; 

@echo start
"C:\Program Files\PuTTY"\plink -i D:\key.ppk root@gsali source /etc/profile; cd /server/game/gameserver; /server/game/gameserver/game.sh start

pause