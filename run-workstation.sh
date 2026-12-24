#!/bin/sh
# 工作站（JavaFX 遠端記帳前端） — Batch AZ 五單元拆分
# 連客戶伺服器（預設 ::1:8443）
JAR="target/accountant-ledger-1.0.0-workstation.jar"
[ -f "$JAR" ] || JAR="accountant-ledger-1.0.0-workstation.jar"
if [ ! -f "$JAR" ]; then
    echo "[錯誤] 找不到 $JAR，請先執行 mvn -Prelease package -DskipTests 打包。" >&2
    exit 1
fi

exec java -jar "$JAR" "$@"
