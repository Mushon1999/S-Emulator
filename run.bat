@echo off
setlocal
cd /d %%~dp0
java -cp "out\console.jar;out\engine.jar" se.emulator.console.Main
endlocal
