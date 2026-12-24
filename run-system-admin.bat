@echo off
chcp 65001 > nul
REM 系統後台（JavaFX） — Batch AZ 五單元拆分
REM 連系統server（預設 ::1:8444），管理員身分獨立於租戶使用者
set JAR=target\accountant-ledger-1.0.0-system-admin.jar
if not exist "%JAR%" set JAR=accountant-ledger-1.0.0-system-admin.jar
if not exist "%JAR%" (
    echo [錯誤] 找不到 %JAR%，請先執行 mvn -Prelease package -DskipTests 打包。
    pause
    exit /b 1
)
set ARGS=%*
java -jar "%JAR%" %ARGS%
