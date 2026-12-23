package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AuditDao;
import org.junit.jupiter.api.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Schema v12（v11 → v12，保管索引／用量歷史作廢更正 H1＋H3）遷移測試。
 *
 * <p>v11 基準庫以 {@code git show 6de1caa9cb768f0ae77b412f1e0f5d538605adc9:src/main/resources/sql/schema.sql}
 * 取得 v11 版 schema.sql 建出（非工作目錄的 v12 版），寫入保管紀錄（含調閱
 * 紀錄）與用量歷史樣本後以 {@code DbManager.switchDatabase} 觸發遷移，再斷言
 * 版本 12、新欄位、既有列 ACTIVE 且資料保留、partial unique（作廢後可重登
 * 同 custody_no／同資產同月份）、不可變觸發器新定義（作廢標記與補連結可、
 * 竄改與刪除拒絕）、遷移稽核與冪等。注意：基準必須釘選在最後一個 v11 版
 * main 提交 6de1caa（PR #14 合併），不可取 origin/main——本批合併後
 * origin/main 將是 v12，取它建出的就不是 v11 基準庫。</p>
 */
@TestMethodOrder(MethodOrderer.DisplayName.class)
public class MigrationV12Test {

    private static final String UPGRADE_DB_PATH = "data/test_migration_v12.db";
    private static final String FRESH_DB_PATH = "data/test_migration_v12_fresh.db";

    @BeforeEach
    void setUp() throws IOException {
        DbManager.closeCurrent();
        deleteDbFiles(UPGRADE_DB_PATH);
        deleteDbFiles(FRESH_DB_PATH);

        SessionContext.clear();
        System.setProperty("ledger.test", "true");
        SessionContext.enableTestIdentityProvider("Amy");
    }

    @AfterEach
    void tearDown() {
        SessionContext.clear();
        DbManager.closeCurrent();
    }

    @Test
    @DisplayName("v12-01: v11 資料庫升級至 v12，既有保管／調閱／用量保留為 ACTIVE，partial unique 與觸發器新定義生效")
    void v11DatabaseUpgradesToV12PreservingCustodyAndUsage() throws Exception {
        Path v11Db = Paths.get(UPGRADE_DB_PATH).toAbsolutePath().normalize();
        buildV11Database(v11Db);

        DbManager.switchDatabase(UPGRADE_DB_PATH);
        try (Connection conn = DbManager.get(); Statement st = conn.createStatement()) {
            assertEquals(17, DbManager.getSchemaVersion(conn), "升級後版本應為 17");
            assertEquals(DbManager.CURRENT_SCHEMA_VERSION, DbManager.getSchemaVersion(conn));
            for (String column : new String[]{"status", "void_reason", "voided_by", "voided_at", "supersedes_id"}) {
                assertTrue(columnExists(conn, "custody_records", column),
                        "custody_records." + column + " 應存在");
                assertTrue(columnExists(conn, "depreciation_usage_history", column),
                        "depreciation_usage_history." + column + " 應存在");
            }
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                    + "WHERE type = 'index' AND name = 'idx_custody_no_active'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                    + "WHERE type = 'index' AND name = 'idx_dep_usage_asset_period'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                    + "WHERE type = 'index' AND name = 'idx_dep_usage_asset_period_active'"));

            // 既有列保留且 status=ACTIVE；調閱紀錄不因表重建遺失
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM custody_records "
                    + "WHERE custody_no = 'CUS-V12-0001' AND custodian = 'Amy' "
                    + "AND storage_location = '憑證櫃 A-3' AND status = 'ACTIVE' "
                    + "AND void_reason IS NULL AND supersedes_id IS NULL"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM custody_access_log "
                    + "WHERE accessed_by = 'Charlie' AND purpose = '年度查核調閱'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM depreciation_usage_history "
                    + "WHERE asset_code = 'FA-V12-001' AND period_year_month = '2026-02' "
                    + "AND usage_amount = '100' AND estimated_total = '10000' "
                    + "AND status = 'ACTIVE' AND supersedes_id IS NULL"));
            assertEquals(0, count(conn, "SELECT COUNT(*) FROM pragma_foreign_key_check"));

            // partial unique（保管）：作廢原列後可沿用同一 custody_no 重登，
            // 但兩個 ACTIVE 同編號仍被擋
            st.execute("UPDATE custody_records SET status = 'VOID', void_reason = '保管處所誤植', "
                    + "voided_by = 'Bob', voided_at = '2026-03-01 10:00:00' "
                    + "WHERE custody_no = 'CUS-V12-0001'");
            long voucherId = queryLong(conn, "SELECT id FROM vouchers WHERE voucher_no = '202601-0001'");
            st.execute("INSERT INTO custody_records (voucher_id, custodian, storage_location, "
                    + "custody_date, custody_no, created_at, status, supersedes_id) VALUES ("
                    + voucherId + ", 'Amy', '憑證櫃 B-1', '2026-03-01', 'CUS-V12-0001', "
                    + "'2026-03-01 10:00:00', 'ACTIVE', "
                    + "(SELECT id FROM custody_records WHERE status = 'VOID'))");
            assertEquals(2, count(conn, "SELECT COUNT(*) FROM custody_records "
                    + "WHERE custody_no = 'CUS-V12-0001'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM custody_records "
                    + "WHERE custody_no = 'CUS-V12-0001' AND status = 'ACTIVE' "
                    + "AND supersedes_id IS NOT NULL"));
            assertThrows(SQLException.class, () -> st.execute(
                    "INSERT INTO custody_records (voucher_id, custodian, storage_location, "
                            + "custody_date, custody_no, created_at) VALUES (" + voucherId
                            + ", 'Bob', '憑證櫃 C-1', '2026-03-02', 'CUS-V12-0001', "
                            + "'2026-03-02 10:00:00')"),
                    "ACTIVE 保管編號重複應被 partial unique 擋下");

            // 觸發器新定義（用量）：作廢標記可、同資產同月份重登可、
            // ACTIVE 重複被擋、補連結可、竄改用量與刪除拒絕
            st.execute("UPDATE depreciation_usage_history SET status = 'VOID', "
                    + "void_reason = '用量誤植', voided_by = 'Bob', "
                    + "voided_at = '2026-03-01 10:00:00' WHERE asset_code = 'FA-V12-001'");
            st.execute("INSERT INTO depreciation_usage_history (asset_code, period_year_month, "
                    + "usage_amount, estimated_total, operator, created_at, status, supersedes_id) "
                    + "VALUES ('FA-V12-001', '2026-02', '120', '10000', 'Bob', "
                    + "'2026-03-01 10:00:00', 'ACTIVE', "
                    + "(SELECT id FROM depreciation_usage_history WHERE status = 'VOID'))");
            assertEquals(2, count(conn, "SELECT COUNT(*) FROM depreciation_usage_history "
                    + "WHERE asset_code = 'FA-V12-001' AND period_year_month = '2026-02'"));
            assertThrows(SQLException.class, () -> st.execute(
                    "INSERT INTO depreciation_usage_history (asset_code, period_year_month, "
                            + "usage_amount, operator, created_at) VALUES "
                            + "('FA-V12-001', '2026-02', '130', 'Amy', '2026-03-02 10:00:00')"),
                    "ACTIVE 用量同資產同月份重複應被 partial unique 擋下");
            st.execute("UPDATE depreciation_usage_history SET voucher_id = " + voucherId
                    + " WHERE asset_code = 'FA-V12-001' AND status = 'ACTIVE'");
            assertThrows(SQLException.class, () -> st.execute(
                    "UPDATE depreciation_usage_history SET usage_amount = '999' "
                            + "WHERE asset_code = 'FA-V12-001' AND status = 'ACTIVE'"),
                    "直接竄改 usage_amount 應被觸發器拒絕");
            assertThrows(SQLException.class, () -> st.execute(
                    "DELETE FROM depreciation_usage_history WHERE asset_code = 'FA-V12-001'"),
                    "刪除用量歷史應被觸發器拒絕");

            // 遷移稽核紀錄：schema_migrations 一筆＋audit_log 一筆（v11 → v12）
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM schema_migrations WHERE version = 17"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM audit_log WHERE action = 'SCHEMA_MIGRATE' "
                    + "AND target = 'schema' AND record_id = 17 AND old_data = 'v11' AND new_data = 'v17'"));
            AuditDao.ChainVerification verification = new AuditDao().verifyAuditChain(conn);
            assertTrue(verification.valid(), "審計雜湊鏈應有效，問題：" + verification.problems());
        }
    }

    @Test
    @DisplayName("v12-02: 重複執行 v12 遷移冪等，已作廢列不被重置、不產生重複稽核列")
    void migrationIsIdempotent() throws Exception {
        Path v11Db = Paths.get(UPGRADE_DB_PATH).toAbsolutePath().normalize();
        buildV11Database(v11Db);

        DbManager.switchDatabase(UPGRADE_DB_PATH);
        try (Connection conn = DbManager.get(); Statement st = conn.createStatement()) {
            assertEquals(17, DbManager.getSchemaVersion(conn));
            st.execute("UPDATE custody_records SET status = 'VOID', void_reason = '誤植', "
                    + "voided_by = 'Bob', voided_at = '2026-03-01 10:00:00'");
            st.execute("UPDATE depreciation_usage_history SET status = 'VOID', "
                    + "void_reason = '誤植', voided_by = 'Bob', "
                    + "voided_at = '2026-03-01 10:00:00'");
            DbManager.migrateToV12(conn);
            DbManager.migrateToV12(conn);
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM custody_records "
                    + "WHERE status = 'VOID' AND void_reason = '誤植'"),
                    "重跑遷移不可把 VOID 保管列重置為 ACTIVE");
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM depreciation_usage_history "
                    + "WHERE status = 'VOID' AND void_reason = '誤植'"),
                    "重跑遷移不可把 VOID 用量列重置為 ACTIVE");
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM custody_access_log"));
        }

        DbManager.closeCurrent();
        DbManager.switchDatabase(UPGRADE_DB_PATH);
        try (Connection conn = DbManager.get()) {
            assertEquals(17, DbManager.getSchemaVersion(conn));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM schema_migrations WHERE version = 17"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM audit_log "
                    + "WHERE action = 'SCHEMA_MIGRATE' AND record_id = 17"));
        }
    }

    @Test
    @DisplayName("v12-03: 全新資料庫直接就是完整 v12（含作廢欄位、partial unique 與觸發器新定義）")
    void freshDatabaseIsCompleteV12() throws Exception {
        DbManager.switchDatabase(FRESH_DB_PATH);
        try (Connection conn = DbManager.get()) {
            assertEquals(17, DbManager.getSchemaVersion(conn), "新鮮庫版本應直接為 17");
            for (String column : new String[]{"status", "void_reason", "voided_by", "voided_at", "supersedes_id"}) {
                assertTrue(columnExists(conn, "custody_records", column));
                assertTrue(columnExists(conn, "depreciation_usage_history", column));
            }
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                    + "WHERE type = 'index' AND name = 'idx_custody_no_active'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                    + "WHERE type = 'index' AND name = 'idx_dep_usage_asset_period_active'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                    + "WHERE type = 'trigger' AND name = 'trg_dep_usage_immutable_update'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                    + "WHERE type = 'trigger' AND name = 'trg_dep_usage_immutable_delete'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM schema_migrations WHERE version = 17"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM audit_log WHERE action = 'SCHEMA_MIGRATE' "
                    + "AND target = 'schema' AND record_id = 17 AND old_data = 'v0' AND new_data = 'v17'"));
        }
    }

    // ---------- v11 基準庫建立 ----------

    /** 以 git show 取得釘選提交 6de1caa（最後一個 v11 版 main）的 schema.sql 建出 v11 資料庫並寫入樣本資料。 */
    private static void buildV11Database(Path dbPath) throws Exception {
        deleteDbFiles(dbPath.toString());
        String v11Schema = loadV11SchemaSql();
        List<String> statements = splitSqlStatements(v11Schema);
        assertFalse(statements.isEmpty(), "v11 schema.sql 切分後不可為空");

        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + dbPath)) {
            try (Statement st = raw.createStatement()) {
                for (String sql : statements) {
                    st.execute(sql);
                }
                st.execute("INSERT INTO system_meta (meta_key, meta_value) VALUES ('schema_version', '11') "
                        + "ON CONFLICT(meta_key) DO UPDATE SET meta_value = excluded.meta_value");
                st.execute("PRAGMA user_version = 11;");
                st.execute("INSERT INTO fiscal_periods (year, month, status) VALUES (2026, 1, 'OPEN')");
                long periodId;
                try (ResultSet rs = st.executeQuery("SELECT id FROM fiscal_periods WHERE year = 2026 AND month = 1")) {
                    assertTrue(rs.next());
                    periodId = rs.getLong(1);
                }
                st.execute("INSERT INTO vouchers (period_id, voucher_no, voucher_date, summary, voucher_name, status, preparer) "
                        + "VALUES (" + periodId + ", '202601-0001', '2026-01-10', 'v12 遷移保留驗證傳票', '轉帳傳票', 'DRAFT', 'tester')");
                long voucherId;
                try (ResultSet rs = st.executeQuery("SELECT id FROM vouchers WHERE voucher_no = '202601-0001'")) {
                    assertTrue(rs.next());
                    voucherId = rs.getLong(1);
                }
                st.execute("INSERT INTO custody_records (voucher_id, custodian, storage_location, "
                        + "custody_date, custody_no, notes, created_at) VALUES (" + voucherId
                        + ", 'Amy', '憑證櫃 A-3', '2026-01-15', 'CUS-V12-0001', '發票正本另存', "
                        + "'2026-01-15 10:00:00')");
                long custodyId;
                try (ResultSet rs = st.executeQuery(
                        "SELECT id FROM custody_records WHERE custody_no = 'CUS-V12-0001'")) {
                    assertTrue(rs.next());
                    custodyId = rs.getLong(1);
                }
                st.execute("INSERT INTO custody_access_log (custody_id, accessed_by, accessed_at, purpose) "
                        + "VALUES (" + custodyId + ", 'Charlie', '2026-02-01 10:00:00', '年度查核調閱')");
                st.execute("INSERT INTO depreciation_usage_history (asset_code, period_year_month, "
                        + "usage_amount, estimated_total, operator, created_at) VALUES "
                        + "('FA-V12-001', '2026-02', '100', '10000', 'Amy', '2026-02-01 10:00:00')");
            }
        }
        // 建庫後確認確為 v11（custody_no 欄位級 UNIQUE、無作廢欄位），避免誤用 v12 schema 建庫導致測試失效
        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
             Statement st = raw.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(custody_records)")) {
            boolean hasStatus = false;
            while (rs.next()) {
                if ("status".equals(rs.getString("name"))) {
                    hasStatus = true;
                }
            }
            assertFalse(hasStatus, "v11 基準庫不可含有 v12 欄位 status");
        }
    }

    /**
     * 執行 {@code git show 6de1caa9cb768f0ae77b412f1e0f5d538605adc9:src/main/resources/sql/schema.sql}
     * 取得 v11 版 schema。基準提交釘選為 6de1caa（PR #14 合併後的 main，
     * 最後一個 v11 版）；不可用 origin/main，因為本批合併後它將指向 v12，
     * 取回的將是 v12 schema。
     */
    private static String loadV11SchemaSql() throws Exception {
        Path repoRoot = findRepoRoot();
        ProcessBuilder pb = new ProcessBuilder("git", "-C", repoRoot.toString(),
                "show", "6de1caa9cb768f0ae77b412f1e0f5d538605adc9:src/main/resources/sql/schema.sql");
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exit = proc.waitFor();
        assertEquals(0, exit, "git show 6de1caa schema.sql 應成功（repo=" + repoRoot + "），輸出：" + output);
        assertFalse(output.isBlank(), "v11 schema.sql 不可為空");
        assertTrue(output.contains("custody_no TEXT NOT NULL UNIQUE"),
                "6de1caa 的 schema.sql 應為 v11（custody_no 欄位級 UNIQUE）");
        assertFalse(output.contains("supersedes_id"),
                "6de1caa 的 schema.sql 應為 v11（無 supersedes_id 欄位）");
        return output;
    }

    /** 自目前工作目錄向上尋找含有 src/main/resources/sql/schema.sql 的倉庫根目錄（同 MigrationV11Test）。 */
    private static Path findRepoRoot() {
        List<Path> candidates = new ArrayList<>();
        Path cwd = Paths.get("").toAbsolutePath().normalize();
        candidates.add(cwd);
        Path p = cwd;
        for (int i = 0; i < 5 && p != null; i++) {
            candidates.add(p);
            candidates.add(p.resolve("java-final"));
            p = p.getParent();
        }
        candidates.add(cwd.resolve("..").resolve("java-final").normalize());
        String homeEnv = System.getProperty("ledger.repo.root");
        if (homeEnv != null && !homeEnv.isBlank()) {
            candidates.add(0, Paths.get(homeEnv));
        }
        String home = System.getenv("HOME");
        if (home != null && !home.isBlank()) {
            candidates.add(Paths.get(home, "workspace", "java-final"));
        }
        candidates.add(Paths.get(System.getProperty("user.home"), "workspace", "java-final"));
        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate.resolve("src/main/resources/sql/schema.sql"))) {
                return candidate;
            }
        }
        fail("找不到 JAVA-FINAL 倉庫根目錄（cwd=" + cwd + "）");
        return null;
    }

    /** SQL 切分：與 DbManager.loadSchemaStatements 相同規則（觸發器以 BEGIN ... END; 為句界）。 */
    private static List<String> splitSqlStatements(String sql) {
        List<String> list = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        boolean inTrigger = false;
        for (String line : sql.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("--") || trimmed.isEmpty()) {
                continue;
            }
            if (trimmed.toUpperCase().contains("CREATE TRIGGER")) {
                inTrigger = true;
            }
            sb.append(line).append("\n");
            if (!inTrigger) {
                if (trimmed.endsWith(";")) {
                    list.add(sb.toString().trim());
                    sb.setLength(0);
                }
            } else if (trimmed.equalsIgnoreCase("END;")) {
                list.add(sb.toString().trim());
                sb.setLength(0);
                inTrigger = false;
            }
        }
        if (!sb.toString().trim().isEmpty()) {
            list.add(sb.toString().trim());
        }
        return list;
    }

    // ---------- 小工具 ----------

    private static void deleteDbFiles(String dbPath) throws IOException {
        Files.deleteIfExists(Paths.get(dbPath));
        Files.deleteIfExists(Paths.get(dbPath + "-wal"));
        Files.deleteIfExists(Paths.get(dbPath + "-shm"));
    }

    private static boolean columnExists(Connection conn, String table, String column) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                if (column.equalsIgnoreCase(rs.getString("name"))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static int count(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getInt(1);
        }
    }

    private static long queryLong(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getLong(1);
        }
    }
}
