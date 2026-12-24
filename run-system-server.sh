#!/bin/sh
# 系統server（headless） — Batch AZ 五單元拆分
# 須先設定環境變數 LEDGER_SYSTEM_KEYSTORE_PASSWORD、LEDGER_SYSTEM_ADMIN_USER、
# LEDGER_SYSTEM_ADMIN_PASSWORD、LEDGER_RELEASE_PUBLIC_KEY（見 docs/deployment-units.md）
JAR="target/accountant-ledger-1.0.0-system-server.jar"
[ -f "$JAR" ] || JAR="accountant-ledger-1.0.0-system-server.jar"
if [ ! -f "$JAR" ]; then
    echo "[錯誤] 找不到 $JAR，請先執行 mvn -Prelease package -DskipTests 打包。" >&2
    exit 1
fi
if [ $# -eq 0 ]; then set -- 8444 data/system.db data/system-server.p12; fi
exec java -jar "$JAR" "$@"
