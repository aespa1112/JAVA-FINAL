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
 * Schema v9（v8 → v9）遷移測試。
 *
 * <p>v8 基準庫以 {@code git show 3124c1d:src/main/resources/sql/schema.sql}
 * 取得 v8 版 schema.sql 建出（非工作目錄的 v9 版），寫入樣本資料後以
 * {@code DbManager.switchDatabase} 觸發遷移，再斷言版本、新表／新欄位、
 * 樣本資料完整無損與種子資料。本測試不刪除或弱化任何既有測試。
 * 注意：基準必須釘選在最後一個 v8 版 main 提交 3124c1d，不可取
 * origin/main——合併 PR #7 後 origin/main 已是 v9，取它建出的就不是
 * v8 基準庫，v9-01／v9-02 會誤判失敗。</p>
 *
 * <p>v10 後調整（C2）：v8 基準庫開啟後一路遷移至目前版本 v10，
 * 故最終版本／遷移稽核目標版本斷言由 9 改為 10（稽核 old_data 仍為
 * 起始版本 v8／v0）；v9 新表／新欄位／種子斷言不變，基準 pin 3124c1d 不變。</p>
 */
@TestMethodOrder(MethodOrderer.DisplayName.class)
public class MigrationV9Test {

    private static final String UPGRADE_DB_PATH = "data/test_migration_v9.db";
    private static final String FRESH_DB_PATH = "data/test_migration_v9_fresh.db";

    private static final String[] V9_TABLES = {
            "voucher_signatures", "custody_records", "custody_access_log",
            "backup_records", "restore_drill_records", "schema_migrations",
            "depreciation_method_history", "report_notes",
            "tax_rate_versions", "regulation_versions"
    };

    @BeforeEach
    void setUp() throws IOException {
        DbManager.closeCurrent();
        deleteDbFiles(UPGRADE_DB_PATH);
        deleteDbFiles(FRESH_DB_PATH);

        SessionContext.clear();
        System.setProperty("ledger.test", "true");
        SessionContext.enableTestIdentityProvider("Amy");
    }

    @Test
    @DisplayName("v9-01: v8 資料庫升級至目前版本 v10（含 v9 物件），樣本資料完整無損")
    void v8DatabaseUpgradesToV9PreservingData() throws Exception {
        Path v8Db = Paths.get(UPGRADE_DB_PATH).toAbsolutePath().normalize();
        buildV8Database(v8Db);

        DbManager.switchDatabase(UPGRADE_DB_PATH);
        try (Connection conn = DbManager.get()) {
            assertEquals(16, DbManager.getSchemaVersion(conn), "升級後版本應為 16（v8 一路遷移至 v16）");
            assertEquals(DbManager.CURRENT_SCHEMA_VERSION, DbManager.getSchemaVersion(conn));

            // 全部 v9 新表與新欄位存在（MIGRATION-v9-acceptance.sql 第 1–11 項）
            for (String table : V9_TABLES) {
                assertTrue(tableExists(conn, table), "v9 新表應存在: " + table);
            }
            assertTrue(columnExists(conn, "vouchers", "voucher_name"), "vouchers.voucher_name 應存在");
            assertTrue(columnExists(conn, "fixed_assets", "depreciation_method"), "fixed_assets.depreciation_method 應存在");
            // 升級庫與新鮮庫結構等同：voucher_type 由遷移檔第 1b 項補齊（既有列補預設值），
            // 7a 節收納表由遷移檔第 11 項補齊（定義逐字抄 schema.sql §7a）
            assertTrue(columnExists(conn, "vouchers", "voucher_type"), "vouchers.voucher_type 應存在");
            assertEquals("NORMAL", queryString(conn,
                    "SELECT voucher_type FROM vouchers WHERE voucher_no = '202601-0001'"),
                    "既有傳票 voucher_type 應補預設值 NORMAL");
            assertTrue(tableExists(conn, "voucher_attachments"), "v9 升級庫應含 voucher_attachments");
            assertTrue(tableExists(conn, "retention_closing"), "v9 升級庫應含 retention_closing");
            assertTrue(tableExists(conn, "annual_closing_completion_history"), "v9 升級庫應含 annual_closing_completion_history");
            assertTrue(tableExists(conn, "tenant_acl"), "v9 升級庫應含 tenant_acl");
            assertTrue(tableExists(conn, "user_tenants"), "v9 升級庫應含 user_tenants");

            // 樣本資料完整無損
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM accounts WHERE code = '9991' AND name = '測試保留科目'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM vouchers WHERE voucher_no = '202601-0001' AND summary = 'v9 遷移保留驗證傳票'"));
            assertEquals(2, count(conn, "SELECT COUNT(*) FROM voucher_entries WHERE voucher_id = "
                    + "(SELECT id FROM vouchers WHERE voucher_no = '202601-0001')"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM fixed_assets WHERE asset_code = 'FA-V9-001' AND cost_minor = 120000"));
            assertEquals("STRAIGHT_LINE", queryString(conn,
                    "SELECT depreciation_method FROM fixed_assets WHERE asset_code = 'FA-V9-001'"),
                    "既有資產折舊方法應補預設值 STRAIGHT_LINE");

            // OCI 科目種子
            assertEquals("未實現評價損益", queryString(conn, "SELECT name FROM accounts WHERE code = '3401'"));
            assertEquals("國外營運機構財務報表換算之兌換差額", queryString(conn, "SELECT name FROM accounts WHERE code = '3402'"));
            assertEquals("確定福利計畫再衡量數", queryString(conn, "SELECT name FROM accounts WHERE code = '3403'"));
            assertEquals(3, count(conn, "SELECT COUNT(*) FROM accounts WHERE code IN ('3401','3402','3403') AND type = 'EQUITY'"));

            // 稅率種子（21 筆：v9 原 5 筆＋L4 扣繳版本化種子 16 筆）
            assertEquals(21, count(conn, "SELECT COUNT(*) FROM tax_rate_versions"));
            assertEquals(0.05, queryDouble(conn, "SELECT rate FROM tax_rate_versions WHERE tax_type = 'VAT'"), 1e-9);
            assertEquals(0.17, queryDouble(conn, "SELECT rate FROM tax_rate_versions WHERE tax_type = 'CIT' AND effective_date = '2010-01-01'"), 1e-9);
            assertEquals(0.20, queryDouble(conn, "SELECT rate FROM tax_rate_versions WHERE tax_type = 'CIT' AND effective_date = '2018-01-01'"), 1e-9);
            assertEquals(0.20, queryDouble(conn, "SELECT rate FROM tax_rate_versions WHERE tax_type = 'DIV_NONRES' AND effective_date = '2010-01-01'"), 1e-9);
            assertEquals(0.21, queryDouble(conn, "SELECT rate FROM tax_rate_versions WHERE tax_type = 'DIV_NONRES' AND effective_date = '2018-01-01'"), 1e-9);

            // 法規種子（v1 四筆＋R 批 v16 登記之商業會計處理準則 v2 一筆；
            // 升級路徑 v1 列不改寫，其 transition_note 舊敘述保留為歷史）
            assertEquals(4, count(conn, "SELECT COUNT(*) FROM regulation_versions WHERE version = 'v1' AND applicable_year = 2026"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM regulation_versions WHERE regulation_name = '商業會計法'"));
            assertEquals(2, count(conn, "SELECT COUNT(*) FROM regulation_versions WHERE regulation_name = '商業會計處理準則'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM regulation_versions WHERE regulation_name = '營業稅法'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM regulation_versions WHERE regulation_name = '電子會計資料處理辦法'"));
            String note = queryString(conn,
                    "SELECT transition_note FROM regulation_versions WHERE regulation_name = '商業會計處理準則' AND version = 'v1'");
            assertTrue(note != null && note.contains("2026-07-03"), "v1 列 transition_note 舊敘述保留為歷史");

            // 遷移稽核紀錄：schema_migrations 一筆＋audit_log 一筆（v8 → v10，目標版本為目前版本），操作人一致
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM schema_migrations WHERE version = 16"));
            String migOperator = queryString(conn, "SELECT operator FROM schema_migrations WHERE version = 16");
            assertNotNull(migOperator, "schema_migrations.operator 不可為空");
            assertFalse(migOperator.isBlank(), "schema_migrations.operator 不可為空白");
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM audit_log WHERE action = 'SCHEMA_MIGRATE' "
                    + "AND target = 'schema' AND record_id = 16 AND old_data = 'v8' AND new_data = 'v16'"));
            assertEquals(migOperator, queryString(conn,
                    "SELECT operator FROM audit_log WHERE action = 'SCHEMA_MIGRATE' AND record_id = 16"),
                    "audit_log 操作人應與 schema_migrations 一致");

            // 遷移稽核列須在雜湊鏈內有效（非 LEGACY_NO_HASH）
            AuditDao auditDao = new AuditDao();
            AuditDao.ChainVerification verification = auditDao.verifyAuditChain(conn);
            assertTrue(verification.valid(), "審計雜湊鏈應有效，問題：" + verification.problems());
        }
    }

    @Test
    @DisplayName("v9-02: 重複執行 v9 遷移冪等，不產生重複種子或重複稽核列")
    void migrationIsIdempotent() throws Exception {
        Path v8Db = Paths.get(UPGRADE_DB_PATH).toAbsolutePath().normalize();
        buildV8Database(v8Db);

        DbManager.switchDatabase(UPGRADE_DB_PATH);
        try (Connection conn = DbManager.get()) {
            assertEquals(16, DbManager.getSchemaVersion(conn));
        }

        // 直接重複執行 migrateToV9 不可拋錯，且種子資料不重複
        try (Connection conn = DbManager.get()) {
            DbManager.migrateToV9(conn);
            assertEquals(21, count(conn, "SELECT COUNT(*) FROM tax_rate_versions"));
            assertEquals(5, count(conn, "SELECT COUNT(*) FROM regulation_versions"));
            assertEquals(3, count(conn, "SELECT COUNT(*) FROM accounts WHERE code IN ('3401','3402','3403')"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM fixed_assets WHERE asset_code = 'FA-V9-001'"));
        }

        // 再次開啟已是目前版本（v10）的資料庫：不應再跑遷移、不應新增稽核列
        DbManager.closeCurrent();
        DbManager.switchDatabase(UPGRADE_DB_PATH);
        try (Connection conn = DbManager.get()) {
            assertEquals(16, DbManager.getSchemaVersion(conn));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM schema_migrations WHERE version = 16"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM audit_log WHERE action = 'SCHEMA_MIGRATE' AND record_id = 16"));
            assertEquals(21, count(conn, "SELECT COUNT(*) FROM tax_rate_versions"));
            assertEquals(5, count(conn, "SELECT COUNT(*) FROM regulation_versions"));
        }
    }

    @Test
    @DisplayName("v9-03: 全新資料庫直接就是完整目前版本 v10（含 v9 物件），不依賴 Service 啟動順序補表")
    void freshDatabaseIsCompleteV9() throws Exception {
        DbManager.switchDatabase(FRESH_DB_PATH);
        try (Connection conn = DbManager.get()) {
            assertEquals(16, DbManager.getSchemaVersion(conn), "新鮮庫版本應直接為 16");
            for (String table : V9_TABLES) {
                assertTrue(tableExists(conn, table), "新鮮庫應含 v9 新表: " + table);
            }
            assertTrue(columnExists(conn, "vouchers", "voucher_name"));
            assertTrue(columnExists(conn, "vouchers", "voucher_type"));
            assertTrue(columnExists(conn, "fixed_assets", "depreciation_method"));
            assertTrue(tableExists(conn, "voucher_attachments"));
            assertTrue(tableExists(conn, "retention_closing"));
            assertTrue(tableExists(conn, "annual_closing_completion_history"));
            assertTrue(tableExists(conn, "tenant_acl"));
            assertTrue(tableExists(conn, "user_tenants"));
            assertEquals(3, count(conn, "SELECT COUNT(*) FROM accounts WHERE code IN ('3401','3402','3403')"));
            assertEquals(21, count(conn, "SELECT COUNT(*) FROM tax_rate_versions"));
            assertEquals(5, count(conn, "SELECT COUNT(*) FROM regulation_versions"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM schema_migrations WHERE version = 16"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM audit_log WHERE action = 'SCHEMA_MIGRATE' "
                    + "AND target = 'schema' AND record_id = 16 AND old_data = 'v0' AND new_data = 'v16'"));
        }
    }

    // ---------- v8 基準庫建立 ----------

    /** 以 git show 取得釘選提交 3124c1d（最後一個 v8 版 main）的 schema.sql 建出 v8 資料庫並寫入樣本資料。 */
    private static void buildV8Database(Path dbPath) throws Exception {
        deleteDbFiles(dbPath.toString());
        String v8Schema = loadV8SchemaSql();
        List<String> statements = splitSqlStatements(v8Schema);
        assertFalse(statements.isEmpty(), "v8 schema.sql 切分後不可為空");

        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + dbPath)) {
            try (Statement st = raw.createStatement()) {
                for (String sql : statements) {
                    st.execute(sql);
                }
                // 標示為 v8（system_meta 優先於 PRAGMA user_version）
                st.execute("INSERT INTO system_meta (meta_key, meta_value) VALUES ('schema_version', '8') "
                        + "ON CONFLICT(meta_key) DO UPDATE SET meta_value = excluded.meta_value");
                st.execute("PRAGMA user_version = 8;");
                // 樣本資料：科目、傳票（含兩筆分錄）、固定資產各一筆
                st.execute("INSERT INTO accounts (code, name, type, normal_side, is_leaf, enabled, classification) "
                        + "VALUES ('9991', '測試保留科目', 'ASSET', 'DEBIT', 1, 1, 'CURRENT')");
                st.execute("INSERT INTO fiscal_periods (year, month, status) VALUES (2026, 1, 'OPEN')");
                long periodId;
                try (ResultSet rs = st.executeQuery("SELECT id FROM fiscal_periods WHERE year = 2026 AND month = 1")) {
                    assertTrue(rs.next());
                    periodId = rs.getLong(1);
                }
                st.execute("INSERT INTO vouchers (period_id, voucher_no, voucher_date, summary, status, preparer) "
                        + "VALUES (" + periodId + ", '202601-0001', '2026-01-15', 'v9 遷移保留驗證傳票', 'DRAFT', 'tester')");
                long voucherId;
                try (ResultSet rs = st.executeQuery("SELECT id FROM vouchers WHERE voucher_no = '202601-0001'")) {
                    assertTrue(rs.next());
                    voucherId = rs.getLong(1);
                }
                st.execute("INSERT INTO voucher_entries (voucher_id, line_no, account_id, debit_minor, credit_minor) "
                        + "VALUES (" + voucherId + ", 1, (SELECT id FROM accounts WHERE code = '1101'), 10000, 0)");
                st.execute("INSERT INTO voucher_entries (voucher_id, line_no, account_id, debit_minor, credit_minor) "
                        + "VALUES (" + voucherId + ", 2, (SELECT id FROM accounts WHERE code = '4101'), 0, 10000)");
                st.execute("INSERT INTO fixed_assets (asset_code, name, asset_account_code, cost_minor, "
                        + "useful_life_months, accumulated_depreciation_account_code, "
                        + "depreciation_expense_account_code, start_date, status) "
                        + "VALUES ('FA-V9-001', '測試資產', '1401', 120000, 12, '1511', '5208', '2026-01-01', 'ACTIVE')");
            }
        }
        // 建庫後確認確為 v8（無 v9 物件），避免誤用 v9 schema 建庫導致測試失效
        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
             Statement st = raw.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'tax_rate_versions'")) {
            assertTrue(rs.next());
            assertEquals(0, rs.getInt(1), "v8 基準庫不可含有 v9 表 tax_rate_versions");
        }
    }

    /**
     * 執行 {@code git show 3124c1d:src/main/resources/sql/schema.sql} 取得 v8 版 schema。
     * 基準提交釘選為 3124c1d（PR #6 合併後的 main，最後一個 v8 版）；不可用
     * origin/main，因為合併 PR #7 後它已指向 v9，取回的將是 v9 schema。
     */
    private static String loadV8SchemaSql() throws Exception {
        Path repoRoot = findRepoRoot();
        ProcessBuilder pb = new ProcessBuilder("git", "-C", repoRoot.toString(),
                "show", "3124c1d4630402a3ede73641f2c4ca02dd769e5a:src/main/resources/sql/schema.sql");
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exit = proc.waitFor();
        assertEquals(0, exit, "git show 3124c1d schema.sql 應成功（repo=" + repoRoot + "），輸出：" + output);
        assertFalse(output.isBlank(), "v8 schema.sql 不可為空");
        return output;
    }

    /** 自目前工作目錄向上尋找含有 src/main/resources/sql/schema.sql 的倉庫根目錄。 */
    private static Path findRepoRoot() {
        List<Path> candidates = new ArrayList<>();
        Path cwd = Paths.get("").toAbsolutePath().normalize();
        candidates.add(cwd);
        Path p = cwd;
        for (int i = 0; i < 5 && p != null; i++) {
            candidates.add(p);
            // run-tests.sh 自 java-final-build-libs/run 執行：倉庫為祖先目錄的兄弟目錄
            candidates.add(p.resolve("java-final"));
            p = p.getParent();
        }
        candidates.add(cwd.resolve("..").resolve("java-final").normalize());
        // 注意：本機 JVM 的 user.home 為 /root，與 shell 的 HOME（/home/hatch）不同，
        // 故以 HOME 環境變數為主、user.home 為輔。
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

    /**
     * SQL 切分：與 DbManager.loadSchemaStatements 相同規則（跳過 {@code --} 註解行
     * 與空行；觸發器以 BEGIN ... END; 為句界，其餘以行尾 {@code ;} 為句界）。
     */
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

    private static double queryDouble(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getDouble(1);
        }
    }
}
