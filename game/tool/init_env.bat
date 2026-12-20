
for /f "usebackq delims==, tokens=1,2" %%i in ("%~dp0env.txt") do (
	set %%i=%%j
	echo %%i=%%j
)