@echo off
rem Double-click to start the Eye Lab link (keep this window open while testing)
cd /d "%~dp0"
where py >nul 2>nul && (py -3 eyelab_link.py %*) || (python eyelab_link.py %*)
pause
