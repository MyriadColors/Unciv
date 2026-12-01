@echo off
setlocal
where py >nul 2>nul
if %errorlevel%==0 (
    py -3 "%~dp0build.py" %*
    exit /b %errorlevel%
)
python "%~dp0build.py" %*
exit /b %errorlevel%
