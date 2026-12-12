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
 * Schema v10（v9 → v10，用量型折舊）遷移測試。
 *
 * <p>v9 基準庫以 {@code git show e0124ca:src/main/resources/sql/schema.sql}
 * 取得 v9 版 schema.sql 建出（非工作目錄的 v10 版），寫入樣本資料後以
 * {@code DbManager.switchDatabase} 觸發遷移，再斷言版本 10、新欄位／
 * 新表／觸發器、樣本資料完整無損。注意：基準必須釘選在最後一個 v9 版
 * main 提交 e0124ca（PR #10 合併），不可取 origin/main——本批合併後
 * origin/main 將是 v10，取它建出的就不是 v9 基準庫。</p>
 */
@TestMethodOrder(MethodOrderer.DisplayName.class)
public class MigrationV10Test {

    private static final String UPGRADE_DB_PATH = "data/test_migration_v10.db";
    private static final String FRESH_DB_PATH = "data/test_migration_v10_fresh.db";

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
    @DisplayName("v10-01: v9 資料庫升級至 v10，預估總量欄位與用量歷史表建立，樣本資料完整無損")
    void v9DatabaseUpgradesToV10PreservingData() throws Exception {
        Path v9Db = Paths.get(UPGRADE_DB_PATH).toAbsolutePath().normalize();
        buildV9Database(v9Db);

        DbManager.switchDatabase(UPGRADE_DB_PATH);
        try (Connection conn = DbManager.get()) {
            assertEquals(10, DbManager.getSchemaVersion(conn), "升級後版本應為 10");
            assertEquals(DbManager.CURRENT_SCHEMA_VERSION, DbManager.getSchemaVersion(conn));

            // v10 新欄位／新表／索引／觸發器存在
            assertTrue(columnExists(conn, "fixed_assets", "estimated_total_units"),
                    "fixed_assets.estimated_total_units 應存在");
            assertTrue(columnExists(conn, "fixed_assets", "estimated_total_hours"),
                    "fixed_assets.estimated_total_hours 應存在");
            assertTrue(tableExists(conn, "depreciation_usage_history"),
                    "depreciation_usage_history 應存在");
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                    + "WHERE type = 'index' AND name = 'idx_dep_usage_asset_period'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                    + "WHERE type = 'trigger' AND name = 'trg_dep_usage_immutable_update'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                    + "WHERE type = 'trigger' AND name = 'trg_dep_usage_immutable_delete'"));
            // 既有觸發器只增不減（抽查傳票保護觸發器仍在）
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                    + "WHERE type = 'trigger' AND name = 'trg_voucher_no_delete'"));

            // 樣本資料完整無損；既有資產預估總量為 NULL（不臆測總量）
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM accounts WHERE code = '9992' AND name = '測試保留科目二'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM vouchers WHERE voucher_no = '202601-0002' AND summary = 'v10 遷移保留驗證傳票'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM fixed_assets WHERE asset_code = 'FA-V10-001' "
                    + "AND cost_minor = 100000 AND depreciation_method = 'UNITS_OF_PRODUCTION' "
                    + "AND estimated_total_units IS NULL AND estimated_total_hours IS NULL"));

            // 遷移稽核紀錄：schema_migrations 一筆＋audit_log 一筆（v9 → v10），操作人一致
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM schema_migrations WHERE version = 10"));
            String migOperator = queryString(conn, "SELECT operator FROM schema_migrations WHERE version = 10");
            assertNotNull(migOperator, "schema_migrations.operator 不可為空");
            assertFalse(migOperator.isBlank(), "schema_migrations.operator 不可為空白");
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM audit_log WHERE action = 'SCHEMA_MIGRATE' "
                    + "AND target = 'schema' AND record_id = 10 AND old_data = 'v9' AND new_data = 'v10'"));
            assertEquals(migOperator, queryString(conn,
                    "SELECT operator FROM audit_log WHERE action = 'SCHEMA_MIGRATE' AND record_id = 10"),
                    "audit_log 操作人應與 schema_migrations 一致");

            AuditDao.ChainVerification verification = new AuditDao().verifyAuditChain(conn);
            assertTrue(verification.valid(), "審計雜湊鏈應有效，問題：" + verification.problems());
        }
    }

    @Test
    @DisplayName("v10-02: 重複執行 v10 遷移冪等，不產生重複稽核列")
    void migrationIsIdempotent() throws Exception {
        Path v9Db = Paths.get(UPGRADE_DB_PATH).toAbsolutePath().normalize();
        buildV9Database(v9Db);

        DbManager.switchDatabase(UPGRADE_DB_PATH);
        try (Connection conn = DbManager.get()) {
            assertEquals(10, DbManager.getSchemaVersion(conn));
            // 直接重複執行 migrateToV10 不可拋錯
            DbManager.migrateToV10(conn);
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM fixed_assets WHERE asset_code = 'FA-V10-001'"));
            assertEquals(0, count(conn, "SELECT COUNT(*) FROM depreciation_usage_history"));
        }

        DbManager.closeCurrent();
        DbManager.switchDatabase(UPGRADE_DB_PATH);
        try (Connection conn = DbManager.get()) {
            assertEquals(10, DbManager.getSchemaVersion(conn));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM schema_migrations WHERE version = 10"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM audit_log "
                    + "WHERE action = 'SCHEMA_MIGRATE' AND record_id = 10"));
        }
    }

    @Test
    @DisplayName("v10-03: 全新資料庫直接就是完整 v10，不依賴 Service 啟動順序補表")
    void freshDatabaseIsCompleteV10() throws Exception {
        DbManager.switchDatabase(FRESH_DB_PATH);
        try (Connection conn = DbManager.get()) {
            assertEquals(10, DbManager.getSchemaVersion(conn), "新鮮庫版本應直接為 10");
            assertTrue(columnExists(conn, "fixed_assets", "estimated_total_units"));
            assertTrue(columnExists(conn, "fixed_assets", "estimated_total_hours"));
            assertTrue(tableExists(conn, "depreciation_usage_history"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                    + "WHERE type = 'trigger' AND name = 'trg_dep_usage_immutable_update'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM schema_migrations WHERE version = 10"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM audit_log WHERE action = 'SCHEMA_MIGRATE' "
                    + "AND target = 'schema' AND record_id = 10 AND old_data = 'v0' AND new_data = 'v10'"));
        }
    }

    // ---------- v9 基準庫建立 ----------

    /** 以 git show 取得釘選提交 e0124ca（最後一個 v9 版 main）的 schema.sql 建出 v9 資料庫並寫入樣本資料。 */
    private static void buildV9Database(Path dbPath) throws Exception {
        deleteDbFiles(dbPath.toString());
        String v9Schema = loadV9SchemaSql();
        List<String> statements = splitSqlStatements(v9Schema);
        assertFalse(statements.isEmpty(), "v9 schema.sql 切分後不可為空");

        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + dbPath)) {
            try (Statement st = raw.createStatement()) {
                for (String sql : statements) {
                    st.execute(sql);
                }
                st.execute("INSERT INTO system_meta (meta_key, meta_value) VALUES ('schema_version', '9') "
                        + "ON CONFLICT(meta_key) DO UPDATE SET meta_value = excluded.meta_value");
                st.execute("PRAGMA user_version = 9;");
                st.execute("INSERT INTO accounts (code, name, type, normal_side, is_leaf, enabled, classification) "
                        + "VALUES ('9992', '測試保留科目二', 'ASSET', 'DEBIT', 1, 1, 'CURRENT')");
                st.execute("INSERT INTO fiscal_periods (year, month, status) VALUES (2026, 1, 'OPEN')");
                long periodId;
                try (ResultSet rs = st.executeQuery("SELECT id FROM fiscal_periods WHERE year = 2026 AND month = 1")) {
                    assertTrue(rs.next());
                    periodId = rs.getLong(1);
                }
                st.execute("INSERT INTO vouchers (period_id, voucher_no, voucher_date, summary, status, preparer) "
                        + "VALUES (" + periodId + ", '202601-0002', '2026-01-15', 'v10 遷移保留驗證傳票', 'DRAFT', 'tester')");
                // v9 資產：含 depreciation_method，無 estimated_total_* 欄位
                st.execute("INSERT INTO fixed_assets (asset_code, name, asset_account_code, cost_minor, "
                        + "useful_life_months, accumulated_depreciation_account_code, "
                        + "depreciation_expense_account_code, start_date, status, depreciation_method) "
                        + "VALUES ('FA-V10-001', '測試用量資產', '1401', 100000, 60, '1511', '5208', "
                        + "'2026-01-01', 'ACTIVE', 'UNITS_OF_PRODUCTION')");
            }
        }
        // 建庫後確認確為 v9（無 v10 物件），避免誤用 v10 schema 建庫導致測試失效
        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
             Statement st = raw.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM sqlite_master "
                     + "WHERE type = 'table' AND name = 'depreciation_usage_history'")) {
            assertTrue(rs.next());
            assertEquals(0, rs.getInt(1), "v9 基準庫不可含有 v10 表 depreciation_usage_history");
        }
    }

    /**
     * 執行 {@code git show e0124ca:src/main/resources/sql/schema.sql} 取得 v9 版 schema。
     * 基準提交釘選為 e0124ca（PR #10 合併後的 main，最後一個 v9 版）；不可用
     * origin/main，因為本批合併後它將指向 v10，取回的將是 v10 schema。
     */
    private static String loadV9SchemaSql() throws Exception {
        Path repoRoot = findRepoRoot();
        ProcessBuilder pb = new ProcessBuilder("git", "-C", repoRoot.toString(),
                "show", "e0124ca2202885bad172a310b8c3c4340e200135:src/main/resources/sql/schema.sql");
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exit = proc.waitFor();
        assertEquals(0, exit, "git show e0124ca schema.sql 應成功（repo=" + repoRoot + "），輸出：" + output);
        assertFalse(output.isBlank(), "v9 schema.sql 不可為空");
        assertFalse(output.contains("estimated_total_units"),
                "e0124ca 的 schema.sql 應為 v9（無 estimated_total_units）");
        return output;
    }

    /** 自目前工作目錄向上尋找含有 src/main/resources/sql/schema.sql 的倉庫根目錄（同 MigrationV9Test）。 */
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
        String homeEnv = System.getenv("HOME");
        if (homeEnv != null && !homeEnv.isBlank()) {
            candidates.add(Paths.get(homeEnv, "workspace", "java-final"));
        }
        candidates.add(Paths.get(System.getProperty("user.home"), "workspace", "java-final"));
        String override = System.getProperty("ledger.repo.root");
        if (override != null && !override.isBlank()) {
            candidates.add(0, Paths.get(override));
        }
        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate.resolve("src/main/resources/sql/schema.sql"))) {
                return candidate;
            }
        }
        fail("找不到 JAVA-FINAL 倉庫根目錄（cwd=" + cwd + "，HOME=" + homeEnv + "）");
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

    private static boolean tableExists(Connection conn, String table) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = '" + table + "'")) {
            return rs.next() && rs.getInt(1) > 0;
        }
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

    private static String queryString(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }
}
