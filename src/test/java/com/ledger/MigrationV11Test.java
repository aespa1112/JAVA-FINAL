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
 * Schema v11（v10 → v11，公司名稱逐張快照）遷移測試。
 *
 * <p>v10 基準庫以 {@code git show ab27165:src/main/resources/sql/schema.sql}
 * 取得 v10 版 schema.sql 建出（非工作目錄的 v11 版），寫入樣本資料
 * （含已過帳傳票與 system_meta.company_name）後以
 * {@code DbManager.switchDatabase} 觸發遷移，再斷言版本 11、
 * company_name 欄位、舊傳票回填、已過帳唯讀觸發器重建且仍生效。
 * 注意：基準必須釘選在最後一個 v10 版 main 提交 ab27165（PR #11 合併），
 * 不可取 origin/main——本批合併後 origin/main 將是 v11，取它建出的
 * 就不是 v10 基準庫。</p>
 */
@TestMethodOrder(MethodOrderer.DisplayName.class)
public class MigrationV11Test {

    private static final String UPGRADE_DB_PATH = "data/test_migration_v11.db";
    private static final String FRESH_DB_PATH = "data/test_migration_v11_fresh.db";
    private static final String NO_NAME_DB_PATH = "data/test_migration_v11_noname.db";

    @BeforeEach
    void setUp() throws IOException {
        DbManager.closeCurrent();
        deleteDbFiles(UPGRADE_DB_PATH);
        deleteDbFiles(FRESH_DB_PATH);
        deleteDbFiles(NO_NAME_DB_PATH);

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
    @DisplayName("v11-01: v10 資料庫升級至 v11，舊傳票以 system_meta 公司名稱回填（含已過帳），觸發器仍保護")
    void v10DatabaseUpgradesToV11BackfillingCompanyName() throws Exception {
        Path v10Db = Paths.get(UPGRADE_DB_PATH).toAbsolutePath().normalize();
        buildV10Database(v10Db, "範例股份有限公司");

        DbManager.switchDatabase(UPGRADE_DB_PATH);
        try (Connection conn = DbManager.get()) {
            assertEquals(13, DbManager.getSchemaVersion(conn), "升級後版本應為 13");
            assertEquals(DbManager.CURRENT_SCHEMA_VERSION, DbManager.getSchemaVersion(conn));
            assertTrue(columnExists(conn, "vouchers", "company_name"),
                    "vouchers.company_name 應存在");

            // 舊傳票（含已過帳）皆回填目前 system_meta 公司名稱
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM vouchers WHERE voucher_no = '202601-0001' "
                    + "AND status = 'POSTED' AND company_name = '範例股份有限公司'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM vouchers WHERE voucher_no = '202601-0002' "
                    + "AND status = 'DRAFT' AND company_name = '範例股份有限公司'"));

            // 已過帳唯讀觸發器已重建且仍生效：直接 UPDATE 已過帳傳票應被拒絕
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                    + "WHERE type = 'trigger' AND name = 'trg_voucher_no_update'"));
            try (Statement st = conn.createStatement()) {
                SQLException ex = assertThrows(SQLException.class, () ->
                        st.execute("UPDATE vouchers SET company_name = '竄改' WHERE voucher_no = '202601-0001'"));
                assertTrue(ex.getMessage().contains("唯讀"), "已過帳傳票應仍唯讀：" + ex.getMessage());
            }

            // 遷移稽核紀錄：schema_migrations 一筆＋audit_log 一筆（v10 → v11）
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM schema_migrations WHERE version = 13"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM audit_log WHERE action = 'SCHEMA_MIGRATE' "
                    + "AND target = 'schema' AND record_id = 13 AND old_data = 'v10' AND new_data = 'v13'"));

            AuditDao.ChainVerification verification = new AuditDao().verifyAuditChain(conn);
            assertTrue(verification.valid(), "審計雜湊鏈應有效，問題：" + verification.problems());
        }
    }

    @Test
    @DisplayName("v11-02: system_meta 未設定公司名稱時舊傳票不回填（維持 NULL，不發明名稱）")
    void noCompanyNameLeavesBackfillNull() throws Exception {
        Path v10Db = Paths.get(NO_NAME_DB_PATH).toAbsolutePath().normalize();
        buildV10Database(v10Db, null);

        DbManager.switchDatabase(NO_NAME_DB_PATH);
        try (Connection conn = DbManager.get()) {
            assertEquals(13, DbManager.getSchemaVersion(conn));
            assertEquals(2, count(conn, "SELECT COUNT(*) FROM vouchers WHERE company_name IS NULL"),
                    "未設定公司名稱時舊傳票 company_name 應維持 NULL");
        }
    }

    @Test
    @DisplayName("v11-03: 重複執行 v11 遷移冪等，已有快照不被改寫")
    void migrationIsIdempotent() throws Exception {
        Path v10Db = Paths.get(UPGRADE_DB_PATH).toAbsolutePath().normalize();
        buildV10Database(v10Db, "範例股份有限公司");

        DbManager.switchDatabase(UPGRADE_DB_PATH);
        try (Connection conn = DbManager.get();
             Statement st = conn.createStatement()) {
            assertEquals(13, DbManager.getSchemaVersion(conn));
            // 草稿快照改為其他值後重跑遷移，不可被回填覆寫（僅回填 NULL）
            st.execute("UPDATE vouchers SET company_name = '草稿快照' WHERE voucher_no = '202601-0002'");
            DbManager.migrateToV11(conn);
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM vouchers WHERE voucher_no = '202601-0002' "
                    + "AND company_name = '草稿快照'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM vouchers WHERE voucher_no = '202601-0001' "
                    + "AND company_name = '範例股份有限公司'"));
        }

        DbManager.closeCurrent();
        DbManager.switchDatabase(UPGRADE_DB_PATH);
        try (Connection conn = DbManager.get()) {
            assertEquals(13, DbManager.getSchemaVersion(conn));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM schema_migrations WHERE version = 13"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM audit_log "
                    + "WHERE action = 'SCHEMA_MIGRATE' AND record_id = 13"));
        }
    }

    @Test
    @DisplayName("v11-04: 全新資料庫直接就是完整 v11（含 company_name 欄位）")
    void freshDatabaseIsCompleteV11() throws Exception {
        DbManager.switchDatabase(FRESH_DB_PATH);
        try (Connection conn = DbManager.get()) {
            assertEquals(13, DbManager.getSchemaVersion(conn), "新鮮庫版本應直接為 13");
            assertTrue(columnExists(conn, "vouchers", "company_name"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                    + "WHERE type = 'trigger' AND name = 'trg_voucher_no_update'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM schema_migrations WHERE version = 13"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM audit_log WHERE action = 'SCHEMA_MIGRATE' "
                    + "AND target = 'schema' AND record_id = 13 AND old_data = 'v0' AND new_data = 'v13'"));
        }
    }

    // ---------- v10 基準庫建立 ----------

    /** 以 git show 取得釘選提交 ab27165（最後一個 v10 版 main）的 schema.sql 建出 v10 資料庫並寫入樣本資料。 */
    private static void buildV10Database(Path dbPath, String companyName) throws Exception {
        deleteDbFiles(dbPath.toString());
        String v10Schema = loadV10SchemaSql();
        List<String> statements = splitSqlStatements(v10Schema);
        assertFalse(statements.isEmpty(), "v10 schema.sql 切分後不可為空");

        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + dbPath)) {
            try (Statement st = raw.createStatement()) {
                for (String sql : statements) {
                    st.execute(sql);
                }
                st.execute("INSERT INTO system_meta (meta_key, meta_value) VALUES ('schema_version', '10') "
                        + "ON CONFLICT(meta_key) DO UPDATE SET meta_value = excluded.meta_value");
                if (companyName != null) {
                    st.execute("INSERT INTO system_meta (meta_key, meta_value) VALUES ('company_name', '"
                            + companyName + "') ON CONFLICT(meta_key) DO UPDATE SET meta_value = excluded.meta_value");
                }
                st.execute("PRAGMA user_version = 10;");
                st.execute("INSERT INTO fiscal_periods (year, month, status) VALUES (2026, 1, 'OPEN')");
                long periodId;
                try (ResultSet rs = st.executeQuery("SELECT id FROM fiscal_periods WHERE year = 2026 AND month = 1")) {
                    assertTrue(rs.next());
                    periodId = rs.getLong(1);
                }
                // 已過帳傳票：先以草稿建立＋分錄，再標記過帳（觸發器要求借貸平衡）
                st.execute("INSERT INTO vouchers (period_id, voucher_no, voucher_date, summary, voucher_name, status, preparer) "
                        + "VALUES (" + periodId + ", '202601-0001', '2026-01-10', 'v11 遷移保留驗證已過帳傳票', '轉帳傳票', 'DRAFT', 'tester')");
                long postedId;
                try (ResultSet rs = st.executeQuery("SELECT id FROM vouchers WHERE voucher_no = '202601-0001'")) {
                    assertTrue(rs.next());
                    postedId = rs.getLong(1);
                }
                long cashId;
                long revenueId;
                try (ResultSet rs = st.executeQuery("SELECT id FROM accounts WHERE code = '1101'")) {
                    assertTrue(rs.next(), "v10 種子科目應含 1101");
                    cashId = rs.getLong(1);
                }
                try (ResultSet rs = st.executeQuery("SELECT id FROM accounts WHERE code = '4101'")) {
                    assertTrue(rs.next(), "v10 種子科目應含 4101");
                    revenueId = rs.getLong(1);
                }
                st.execute("INSERT INTO voucher_entries (voucher_id, line_no, account_id, memo, debit_minor, credit_minor) "
                        + "VALUES (" + postedId + ", 1, " + cashId + ", '借', 100000, 0)");
                st.execute("INSERT INTO voucher_entries (voucher_id, line_no, account_id, memo, debit_minor, credit_minor) "
                        + "VALUES (" + postedId + ", 2, " + revenueId + ", '貸', 0, 100000)");
                st.execute("UPDATE vouchers SET status = 'POSTED', reviewer = 'checker', "
                        + "posted_at = '2026-01-11 10:00:00' WHERE id = " + postedId);
                st.execute("INSERT INTO vouchers (period_id, voucher_no, voucher_date, summary, voucher_name, status, preparer) "
                        + "VALUES (" + periodId + ", '202601-0002', '2026-01-15', 'v11 遷移保留驗證草稿', '收款傳票', 'DRAFT', 'tester')");
            }
        }
        // 建庫後確認確為 v10（無 company_name 欄位），避免誤用 v11 schema 建庫導致測試失效
        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
             Statement st = raw.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(vouchers)")) {
            boolean hasCompanyName = false;
            while (rs.next()) {
                if ("company_name".equals(rs.getString("name"))) {
                    hasCompanyName = true;
                }
            }
            assertFalse(hasCompanyName, "v10 基準庫不可含有 v11 欄位 company_name");
        }
    }

    /**
     * 執行 {@code git show ab27165:src/main/resources/sql/schema.sql} 取得 v10 版 schema。
     * 基準提交釘選為 ab27165（PR #11 合併後的 main，最後一個 v10 版）；不可用
     * origin/main，因為本批合併後它將指向 v11，取回的將是 v11 schema。
     */
    private static String loadV10SchemaSql() throws Exception {
        Path repoRoot = findRepoRoot();
        ProcessBuilder pb = new ProcessBuilder("git", "-C", repoRoot.toString(),
                "show", "ab271651b7baa0f3dde749be6a5788e9b94bad5d:src/main/resources/sql/schema.sql");
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exit = proc.waitFor();
        assertEquals(0, exit, "git show ab27165 schema.sql 應成功（repo=" + repoRoot + "），輸出：" + output);
        assertFalse(output.isBlank(), "v10 schema.sql 不可為空");
        assertFalse(output.contains("company_name TEXT"),
                "ab27165 的 schema.sql 應為 v10（vouchers 無 company_name 欄位）");
        return output;
    }

    /** 自目前工作目錄向上尋找含有 src/main/resources/sql/schema.sql 的倉庫根目錄（同 MigrationV10Test）。 */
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
