@echo off
cd /d "%~dp0"
if not exist "target\classes\ru\miacomsoft\nikon\Main.class" call build.bat
java -cp "target\classes" ru.miacomsoft.nikon.Main
