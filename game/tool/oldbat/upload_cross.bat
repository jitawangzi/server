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
pscp -pw Fe32#@ "%workspace%\game\target\game.zip" root@192.168.1.67:/server/game

@echo stop
plink -pw Fe32#@ root@192.168.1.67 source /etc/profile; cd /server/game/crossserver; /server/game/crossserver/cross.sh stop
ping -n 3 127.1>nul

@echo install 
plink -pw Fe32#@ root@192.168.1.67 source /etc/profile; /server/game/bin/install_cross.sh; 

@echo start
plink -pw Fe32#@ root@192.168.1.67 source /etc/profile; cd /server/game/crossserver; /server/game/crossserver/cross.sh start


:: pause