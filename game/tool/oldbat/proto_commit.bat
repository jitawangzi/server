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

:: 协议修改后，提交到svn供客户端下载,这个工程不用了，不用svn

cd /D %metafolder%\protos

svn revert * -R

svn update

xcopy /Y /Q %workspace%\protocol\src\main\java\cn\game\protocol\protos %metafolder%\protos

xcopy /Y /Q d:\ProtosMessageID.ts %metafolder%\protos\output

xcopy /Y /Q d:\ProtosMessageName.ts %metafolder%\protos\output

xcopy /Y /Q d:\protos.d.ts %metafolder%\protos\output

xcopy /Y /Q d:\ProtosEnum.ts %metafolder%\protos\output


svn add . --no-ignore --force
svn add .\output --no-ignore --force

@echo off
set commitDesc="commit proto file"
set /p commitDesc=Write a log message, or press Enter:

svn ci -m %commitDesc%

pause
