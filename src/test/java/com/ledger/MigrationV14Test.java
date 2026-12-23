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
 * Schema v14（v13 → v14，簽名圖檔 K 批）遷移測試。
 *
 * <p>v13 基準庫以 {@code git show 2abce9fc29e1d4aadf9bbe88baa563490c3698c4:src/main/resources/sql/schema.sql}
 * 取得 v13 版 schema.sql 建出（非工作目錄的 v14 版），寫入已過帳
 * 傳票與附件樣本後以 {@code DbManager.switchDatabase} 觸發遷移，
 * 再斷言版本 15（經 v14）、user_signatures 表與不可變 trigger、傳票簽名
 * 快照欄位、既有列保留且舊傳票快照為 NULL、遷移稽核與冪等。
 * 基準必須釘選在最後一個 v13 版 main 提交 2abce9f（PR #17 合併），
 * 不可取 origin/main——本批合併後 origin/main 將是 v14。</p>
 */
@TestMethodOrder(MethodOrderer.DisplayName.class)
public class MigrationV14Test {

    private static final String UPGRADE_DB_PATH = "data/test_migration_v14.db";
    private static final String FRESH_DB_PATH = "data/test_migration_v14_fresh.db";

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
    @DisplayName("v14-01: v13 資料庫升級至 v15（經 v14），既有傳票／附件保留、快照為 NULL，簽名表與 trigger 生效")
    void v13DatabaseUpgradesToV14PreservingData() throws Exception {
        buildV13Database(Paths.get(UPGRADE_DB_PATH).toAbsolutePath().normalize());

        DbManager.switchDatabase(UPGRADE_DB_PATH);
        try (Connection conn = DbManager.get(); Statement st = conn.createStatement()) {
            assertEquals(17, DbManager.getSchemaVersion(conn), "升級後版本應為 17");
            assertEquals(DbManager.CURRENT_SCHEMA_VERSION, DbManager.getSchemaVersion(conn));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                    + "WHERE type = 'table' AND name = 'user_signatures'"));
            for (String column : new String[]{"preparer_signature_id",
                    "preparer_signature_version", "preparer_signature_sha256",
                    "reviewer_signature_id", "reviewer_signature_version",
                    "reviewer_signature_sha256"}) {
                assertTrue(columnExists(conn, "vouchers", column),
                        "vouchers." + column + " 應存在");
            }
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                    + "WHERE type = 'trigger' AND name = 'trg_user_signatures_no_update'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                    + "WHERE type = 'trigger' AND name = 'trg_user_signatures_no_delete'"));

            // 既有列保留：已過帳傳票與附件不遺失，舊傳票快照維持 NULL（不臆測簽名）
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM vouchers "
                    + "WHERE voucher_no = '202001-0001' AND status = 'POSTED' "
                    + "AND preparer_signature_id IS NULL "
                    + "AND preparer_signature_version IS NULL "
                    + "AND preparer_signature_sha256 IS NULL "
                    + "AND reviewer_signature_id IS NULL "
                    + "AND reviewer_signature_version IS NULL "
                    + "AND reviewer_signature_sha256 IS NULL"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM voucher_attachments "
                    + "WHERE file_name = 'invoice.pdf' AND status = 'ACTIVE'"));
            assertEquals(0, count(conn, "SELECT COUNT(*) FROM pragma_foreign_key_check"));

            // 簽名版本列：INSERT 可，UPDATE／DELETE 被 trigger 拒絕
            st.execute("INSERT INTO user_signatures (username, version, file_name, "
                    + "stored_path, content_type, file_size, width, height, sha256_hex, "
                    + "hmac_signature, key_version) VALUES ('Amy', 1, 'amy.png', "
                    + "'attachments/test/signatures/amy/v1.png', 'image/png', 123, 160, 60, "
                    + "'abc', 'def', 'v1')");
            assertThrows(SQLException.class, () -> st.execute(
                    "UPDATE user_signatures SET sha256_hex = 'tampered'"),
                    "簽名版本列 UPDATE 應被 trigger 拒絕");
            assertThrows(SQLException.class, () -> st.execute(
                    "DELETE FROM user_signatures"),
                    "簽名版本列 DELETE 應被 trigger 拒絕");

            assertEquals(1, count(conn, "SELECT COUNT(*) FROM schema_migrations WHERE version = 17"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM audit_log WHERE action = 'SCHEMA_MIGRATE' "
                    + "AND target = 'schema' AND record_id = 17 AND old_data = 'v13' AND new_data = 'v17'"));
            AuditDao.ChainVerification verification = new AuditDao().verifyAuditChain(conn);
            assertTrue(verification.valid(), "審計雜湊鏈應有效，問題：" + verification.problems());
        }
    }

    @Test
    @DisplayName("v14-02: 重複執行 v14 遷移冪等，簽名列不被重置、不產生重複稽核列")
    void migrationIsIdempotent() throws Exception {
        buildV13Database(Paths.get(UPGRADE_DB_PATH).toAbsolutePath().normalize());

        DbManager.switchDatabase(UPGRADE_DB_PATH);
        try (Connection conn = DbManager.get(); Statement st = conn.createStatement()) {
            assertEquals(17, DbManager.getSchemaVersion(conn));
            st.execute("INSERT INTO user_signatures (username, version, file_name, "
                    + "stored_path, content_type, file_size, width, height, sha256_hex, "
                    + "hmac_signature, key_version) VALUES ('Bob', 1, 'bob.png', "
                    + "'attachments/test/signatures/bob/v1.png', 'image/png', 123, 160, 60, "
                    + "'abc', 'def', 'v1')");
            DbManager.migrateToV14(conn);
            DbManager.migrateToV14(conn);
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM user_signatures "
                    + "WHERE username = 'Bob' AND version = 1 AND sha256_hex = 'abc'"),
                    "重跑遷移不可改寫簽名版本列");
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM vouchers "
                    + "WHERE voucher_no = '202001-0001' AND status = 'POSTED'"));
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
    @DisplayName("v14-03: 全新資料庫直接就是完整 v15（含 v14 簽名表，含簽名表、快照欄位與不可變 trigger）")
    void freshDatabaseIsCompleteV14() throws Exception {
        DbManager.switchDatabase(FRESH_DB_PATH);
        try (Connection conn = DbManager.get()) {
            assertEquals(17, DbManager.getSchemaVersion(conn), "新鮮庫版本應直接為 17");
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                    + "WHERE type = 'table' AND name = 'user_signatures'"));
            for (String column : new String[]{"preparer_signature_id",
                    "preparer_signature_sha256", "reviewer_signature_id",
                    "reviewer_signature_sha256"}) {
                assertTrue(columnExists(conn, "vouchers", column));
            }
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                    + "WHERE type = 'trigger' AND name = 'trg_user_signatures_no_update'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                    + "WHERE type = 'trigger' AND name = 'trg_user_signatures_no_delete'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM schema_migrations WHERE version = 17"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM audit_log WHERE action = 'SCHEMA_MIGRATE' "
                    + "AND target = 'schema' AND record_id = 17 AND old_data = 'v0' AND new_data = 'v17'"));
        }
    }

    // ---------- v13 基準庫建立 ----------

    /** 以 git show 取得釘選提交 2abce9f（最後一個 v13 版 main）的 schema.sql 建出 v13 資料庫並寫入樣本。 */
    private static void buildV13Database(Path dbPath) throws Exception {
        deleteDbFiles(dbPath.toString());
        Files.createDirectories(dbPath.getParent());
        List<String> statements = splitSqlStatements(loadV13SchemaSql());
        assertFalse(statements.isEmpty(), "v13 schema.sql 切分後不可為空");

        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + dbPath)) {
            try (Statement st = raw.createStatement()) {
                for (String sql : statements) {
                    st.execute(sql);
                }
                st.execute("INSERT INTO system_meta (meta_key, meta_value) VALUES ('schema_version', '13') "
                        + "ON CONFLICT(meta_key) DO UPDATE SET meta_value = excluded.meta_value");
                st.execute("PRAGMA user_version = 13;");
                st.execute("INSERT INTO fiscal_periods (year, month, status) VALUES (2020, 1, 'OPEN')");
                long periodId;
                try (ResultSet rs = st.executeQuery("SELECT id FROM fiscal_periods WHERE year = 2020 AND month = 1")) {
                    assertTrue(rs.next());
                    periodId = rs.getLong(1);
                }
                List<Long> accountIds = new ArrayList<>();
                try (ResultSet rs = st.executeQuery(
                        "SELECT id FROM accounts WHERE is_leaf = 1 ORDER BY id LIMIT 2")) {
                    while (rs.next()) {
                        accountIds.add(rs.getLong(1));
                    }
                }
                assertEquals(2, accountIds.size(), "v13 種子科目應至少有兩個明細科目");
                st.execute("INSERT INTO vouchers (period_id, voucher_no, voucher_date, summary, voucher_name, company_name, status, preparer) "
                        + "VALUES (" + periodId + ", '202001-0001', '2020-01-10', 'v14 遷移保留驗證傳票', '轉帳傳票', '測試商號', 'DRAFT', 'Amy')");
                long voucherId;
                try (ResultSet rs = st.executeQuery("SELECT id FROM vouchers WHERE voucher_no = '202001-0001'")) {
                    assertTrue(rs.next());
                    voucherId = rs.getLong(1);
                }
                st.execute("INSERT INTO voucher_entries (voucher_id, line_no, account_id, memo, debit_minor, credit_minor) "
                        + "VALUES (" + voucherId + ", 1, " + accountIds.get(0) + ", '借方', 100000, 0)");
                st.execute("INSERT INTO voucher_entries (voucher_id, line_no, account_id, memo, debit_minor, credit_minor) "
                        + "VALUES (" + voucherId + ", 2, " + accountIds.get(1) + ", '貸方', 0, 100000)");
                st.execute("UPDATE vouchers SET status = 'POSTED', reviewer = 'Bob', "
                        + "posted_at = '2020-01-11 10:00:00' WHERE id = " + voucherId);
                st.execute("INSERT INTO voucher_attachments (voucher_id, file_name, stored_path, "
                        + "file_size, uploaded_by, sha256_hex, status) VALUES (" + voucherId
                        + ", 'invoice.pdf', 'attachments/invoice.pdf', 123, 'Amy', 'abc', 'ACTIVE')");
            }
        }
        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
             Statement st = raw.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'user_signatures'")) {
            assertTrue(rs.next());
            assertEquals(0, rs.getInt(1), "v13 基準庫不可含有 v14 表 user_signatures");
        }
    }

    /**
     * 執行 {@code git show 2abce9fc29e1d4aadf9bbe88baa563490c3698c4:src/main/resources/sql/schema.sql}
     * 取得 v13 版 schema。基準提交釘選為 2abce9f（PR #17 合併後的 main，
     * 最後一個 v13 版）；不可用 origin/main，因為本批合併後它將指向 v14。
     */
    private static String loadV13SchemaSql() throws Exception {
        Path repoRoot = findRepoRoot();
        ProcessBuilder pb = new ProcessBuilder("git", "-C", repoRoot.toString(),
                "show", "2abce9fc29e1d4aadf9bbe88baa563490c3698c4:src/main/resources/sql/schema.sql");
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exit = proc.waitFor();
        assertEquals(0, exit, "git show 2abce9f schema.sql 應成功（repo=" + repoRoot + "），輸出：" + output);
        assertFalse(output.isBlank(), "v13 schema.sql 不可為空");
        assertTrue(output.contains("destruction_batches"),
                "2abce9f 的 schema.sql 應為 v13（含 destruction_batches 表）");
        assertFalse(output.contains("user_signatures"),
                "2abce9f 的 schema.sql 應為 v13（無 user_signatures 表）");
        return output;
    }

    /** 自目前工作目錄向上尋找含有 src/main/resources/sql/schema.sql 的倉庫根目錄（同 MigrationV13Test）。 */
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
}
