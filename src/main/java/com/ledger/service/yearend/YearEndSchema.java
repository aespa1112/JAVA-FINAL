package com.ledger.service.yearend;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Set;

/**
 * 年結相關資料表結構與遷移：建立 {@code year_end_closings} /
 * {@code closing_recovery}、舊版結構升級（v3 多版本歷史、復原表
 * {@code operation_id} 升級）、{@code vouchers} 補欄與索引。
 *
 * <p>本類別只執行 DDL，不管理交易：呼叫端（門面
 * {@code YearEndClosingService.ensureTable}）負責
 * {@code setAutoCommit(false) / commit() / rollback()} 邊界。
 */
public final class YearEndSchema {

    private YearEndSchema() {}

    /** 執行全部建表與遷移 DDL（不控制交易、不 commit、不 rollback）。 */
    public static void ensureSchema(Connection conn) throws SQLException {
        // 1. 建立年結主表與持久化復原表（若不存在）
        try (Statement st = conn.createStatement()) {
            st.execute(
                "CREATE TABLE IF NOT EXISTS year_end_closings (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "fiscal_year INTEGER NOT NULL, " +
                "closing_sequence INTEGER NOT NULL DEFAULT 1, " +
                "closing_version INTEGER NOT NULL DEFAULT 1, " +
                "voucher_id INTEGER REFERENCES vouchers(id), " +
                "reverse_voucher_id INTEGER REFERENCES vouchers(id), " +
                "status TEXT NOT NULL CHECK (status IN ('PENDING_DRAFT','DRAFT','POSTED','REOPEN_PENDING','REOPEN_DRAFT','REVERSED','REOPENED','FAILED')), " +
                "idempotency_key TEXT NOT NULL, " +
                "created_by TEXT NOT NULL, " +
                "reviewed_by TEXT, " +
                "created_at TEXT NOT NULL DEFAULT (datetime('now','localtime')), " +
                "reviewed_at TEXT, " +
                "closed_at TEXT, " +
                "fail_reason TEXT, " +
                "reopen_initiated_by TEXT, " +
                "reopen_initiated_at TEXT, " +
                "reopen_reviewed_by TEXT, " +
                "reopen_reviewed_at TEXT, " +
                "reopen_reason TEXT, " +
                "UNIQUE(fiscal_year, closing_sequence))"
            );

            st.execute(
                "CREATE TABLE IF NOT EXISTS closing_recovery (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "operation_id TEXT NOT NULL UNIQUE, " +
                "fiscal_year INTEGER NOT NULL, " +
                "month INTEGER NOT NULL, " +
                "original_status TEXT NOT NULL, " +
                "action_type TEXT NOT NULL, " +
                "recovery_status TEXT NOT NULL CHECK (recovery_status IN ('IN_PROGRESS','COMPLETED','RECOVERED')), " +
                "created_at TEXT NOT NULL DEFAULT (datetime('now','localtime')), " +
                "recovered_at TEXT)"
            );
        }

        // 2. 檢查 year_end_closings 結構遷移（區分欄位已存在與真正遷移失敗）
        Set<String> yeCols = getTableColumns(conn, "year_end_closings");
        String ddl = null;
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT sql FROM sqlite_master WHERE type='table' AND name='year_end_closings'")) {
            if (rs.next()) ddl = rs.getString(1);
        }

        if (ddl != null && (ddl.contains("fiscal_year INTEGER NOT NULL UNIQUE") || !yeCols.contains("closing_sequence"))) {
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE year_end_closings_v3 (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "fiscal_year INTEGER NOT NULL, " +
                    "closing_sequence INTEGER NOT NULL DEFAULT 1, " +
                    "closing_version INTEGER NOT NULL DEFAULT 1, " +
                    "voucher_id INTEGER REFERENCES vouchers(id), " +
                    "reverse_voucher_id INTEGER REFERENCES vouchers(id), " +
                    "status TEXT NOT NULL CHECK (status IN ('PENDING_DRAFT','DRAFT','POSTED','REOPEN_PENDING','REOPEN_DRAFT','REVERSED','REOPENED','FAILED')), " +
                    "idempotency_key TEXT NOT NULL, " +
                    "created_by TEXT NOT NULL, " +
                    "reviewed_by TEXT, " +
                    "created_at TEXT NOT NULL DEFAULT (datetime('now','localtime')), " +
                    "reviewed_at TEXT, " +
                    "closed_at TEXT, " +
                    "fail_reason TEXT, " +
                    "reopen_initiated_by TEXT, " +
                    "reopen_initiated_at TEXT, " +
                    "reopen_reviewed_by TEXT, " +
                    "reopen_reviewed_at TEXT, " +
                    "reopen_reason TEXT, " +
                    "UNIQUE(fiscal_year, closing_sequence))");

                String copySql = "INSERT INTO year_end_closings_v3 (" +
                    "id, fiscal_year, closing_sequence, closing_version, voucher_id, reverse_voucher_id, " +
                    "status, idempotency_key, created_by, reviewed_by, created_at, reviewed_at, closed_at, " +
                    "fail_reason, reopen_initiated_by, reopen_initiated_at, reopen_reviewed_by, reopen_reviewed_at, reopen_reason) " +
                    "SELECT id, fiscal_year, " +
                    (yeCols.contains("closing_sequence") ? "closing_sequence" : "1") + ", " +
                    (yeCols.contains("closing_version") ? "closing_version" : "1") + ", " +
                    (yeCols.contains("voucher_id") ? "voucher_id" : "NULL") + ", " +
                    (yeCols.contains("reverse_voucher_id") ? "reverse_voucher_id" : "NULL") + ", " +
                    (yeCols.contains("status") ? "status" : "'DRAFT'") + ", " +
                    (yeCols.contains("idempotency_key") ? "idempotency_key" : "('MIG-' || id)") + ", " +
                    (yeCols.contains("created_by") ? "created_by" : "'SYSTEM'") + ", " +
                    (yeCols.contains("reviewed_by") ? "reviewed_by" : "NULL") + ", " +
                    (yeCols.contains("created_at") ? "created_at" : "datetime('now','localtime')") + ", " +
                    (yeCols.contains("reviewed_at") ? "reviewed_at" : "NULL") + ", " +
                    (yeCols.contains("closed_at") ? "closed_at" : "NULL") + ", " +
                    (yeCols.contains("fail_reason") ? "fail_reason" : "NULL") + ", " +
                    (yeCols.contains("reopen_initiated_by") ? "reopen_initiated_by" : "NULL") + ", " +
                    (yeCols.contains("reopen_initiated_at") ? "reopen_initiated_at" : "NULL") + ", " +
                    (yeCols.contains("reopen_reviewed_by") ? "reopen_reviewed_by" : "NULL") + ", " +
                    (yeCols.contains("reopen_reviewed_at") ? "reopen_reviewed_at" : "NULL") + ", " +
                    (yeCols.contains("reopen_reason") ? "reopen_reason" : "NULL") +
                    " FROM year_end_closings";
                st.execute(copySql);
                st.execute("DROP TABLE year_end_closings");
                st.execute("ALTER TABLE year_end_closings_v3 RENAME TO year_end_closings");
            }
            yeCols = getTableColumns(conn, "year_end_closings");
        }

        safeAddColumn(conn, "year_end_closings", "closing_sequence", "INTEGER NOT NULL DEFAULT 1");
        safeAddColumn(conn, "year_end_closings", "closing_version", "INTEGER NOT NULL DEFAULT 1");
        safeAddColumn(conn, "year_end_closings", "reverse_voucher_id", "INTEGER");
        safeAddColumn(conn, "year_end_closings", "idempotency_key", "TEXT");
        safeAddColumn(conn, "year_end_closings", "fail_reason", "TEXT");
        safeAddColumn(conn, "year_end_closings", "reopen_initiated_by", "TEXT");
        safeAddColumn(conn, "year_end_closings", "reopen_initiated_at", "TEXT");
        safeAddColumn(conn, "year_end_closings", "reopen_reviewed_by", "TEXT");
        safeAddColumn(conn, "year_end_closings", "reopen_reviewed_at", "TEXT");
        safeAddColumn(conn, "year_end_closings", "reopen_reason", "TEXT");

        // 3. 檢查 closing_recovery 結構升級（升級 operation_id 欄位）
        Set<String> recCols = getTableColumns(conn, "closing_recovery");
        if (!recCols.contains("operation_id")) {
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE closing_recovery_new (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "operation_id TEXT NOT NULL UNIQUE, " +
                    "fiscal_year INTEGER NOT NULL, " +
                    "month INTEGER NOT NULL, " +
                    "original_status TEXT NOT NULL, " +
                    "action_type TEXT NOT NULL, " +
                    "recovery_status TEXT NOT NULL CHECK (recovery_status IN ('IN_PROGRESS','COMPLETED','RECOVERED')), " +
                    "created_at TEXT NOT NULL DEFAULT (datetime('now','localtime')), " +
                    "recovered_at TEXT)");
                st.execute("INSERT INTO closing_recovery_new (id, operation_id, fiscal_year, month, original_status, action_type, recovery_status, created_at) " +
                    "SELECT id, 'LEGACY-' || id, fiscal_year, month, original_status, " +
                    (recCols.contains("action_type") ? "action_type" : (recCols.contains("action") ? "action" : "'YEAR_END_DRAFT'")) + ", " +
                    (recCols.contains("recovery_status") ? "recovery_status" : (recCols.contains("state") ? "state" : "'COMPLETED'")) + ", " +
                    "created_at FROM closing_recovery");
                st.execute("DROP TABLE closing_recovery");
                st.execute("ALTER TABLE closing_recovery_new RENAME TO closing_recovery");
            }
        }

        // 4. 檢查 vouchers 欄位
        safeAddColumn(conn, "vouchers", "voucher_type", "TEXT NOT NULL DEFAULT 'NORMAL'");
        safeAddColumn(conn, "vouchers", "closing_year", "INTEGER");

        // 5. 索引安全建立
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE INDEX IF NOT EXISTS idx_year_end_fiscal ON year_end_closings(fiscal_year, closing_sequence)");
        }
    }

    static void safeAddColumn(Connection conn, String table, String column, String definition) throws SQLException {
        Set<String> cols = getTableColumns(conn, table);
        if (!cols.contains(column.toLowerCase())) {
            try (Statement st = conn.createStatement()) {
                st.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
            } catch (SQLException e) {
                Set<String> recheck = getTableColumns(conn, table);
                if (!recheck.contains(column.toLowerCase())) {
                    throw new SQLException("資料表 [" + table + "] 結構升級失敗，無法新增欄位 [" + column + "]: " + e.getMessage(), e);
                }
            }
        }
    }

    static Set<String> getTableColumns(Connection conn, String table) throws SQLException {
        Set<String> set = new HashSet<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                set.add(rs.getString("name").toLowerCase());
            }
        }
        return set;
    }
}
