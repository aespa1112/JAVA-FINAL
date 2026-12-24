#!/bin/sh
# 系統後台（JavaFX） — Batch AZ 五單元拆分
# 連系統server（預設 ::1:8444），管理員身分獨立於租戶使用者
JAR="target/accountant-ledger-1.0.0-system-admin.jar"
[ -f "$JAR" ] || JAR="accountant-ledger-1.0.0-system-admin.jar"
if [ ! -f "$JAR" ]; then
    echo "[錯誤] 找不到 $JAR，請先執行 mvn -Prelease package -DskipTests 打包。" >&2
    exit 1
fi

exec java -jar "$JAR" "$@"
