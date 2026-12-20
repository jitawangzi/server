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

@echo upload 
pscp -pw root %workspace%\login/target/login.zip root@test:/server/game

@echo stop
plink -pw root root@test source /etc/profile; cd /server/game/loginserver; ./login.sh stop
::ping -n 5 127.1>nul

@echo install 
plink -pw root root@test source /etc/profile; /server/bin/install_login.sh; 

ping -n 1 127.1>nul

@echo start
plink -pw root root@test source /etc/profile; cd /server/game/loginserver; ./login.sh start

pause