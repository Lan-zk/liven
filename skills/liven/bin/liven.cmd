@echo off
setlocal
set "JAR=%~dp0liven.jar"
if not exist "%JAR%" set "JAR=%USERPROFILE%\.liven\bin\liven.jar"
java -jar "%JAR%" %*
