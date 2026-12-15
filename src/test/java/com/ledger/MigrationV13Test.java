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
 * Schema v13（v12 → v13，保存屆滿實際銷毀 J 批）遷移測試。
 *
 * <p>v12 基準庫以 {@code git show dd954f902f15603ea719d41509af7d95f458c9e7:src/main/resources/sql/schema.sql}
 * 取得 v12 版 schema.sql 建出（非工作目錄的 v13 版），寫入附件、保管
 * （ACTIVE＋VOID）與調閱樣本後以 {@code DbManager.switchDatabase} 觸發
 * 遷移，再斷言版本 13、銷毀標記欄位、既有列保留、custody DESTROYED
 * 狀態可標記、銷毀批次／項目／證明表與證明不可變 trigger、遷移稽核
 * 與冪等。基準必須釘選在最後一個 v12 版 main 提交 dd954f9（PR #16
 * 合併），不可取 origin/main——本批合併後 origin/main 將是 v13。</p>
 */
@TestMethodOrder(MethodOrderer.DisplayName.class)
public class MigrationV13Test {

    private static final String UPGRADE_DB_PATH = "data/test_migration_v13.db";
    private static final String FRESH_DB_PATH = "data/test_migration_v13_fresh.db";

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
    @DisplayName("v13-01: v12 資料庫升級至 v13，既有附件／保管／調閱保留，銷毀表與證明 trigger 生效")
    void v12DatabaseUpgradesToV13PreservingData() throws Exception {
        buildV12Database(Paths.get(UPGRADE_DB_PATH).toAbsolutePath().normalize());

        DbManager.switchDatabase(UPGRADE_DB_PATH);
        try (Connection conn = DbManager.get(); Statement st = conn.createStatement()) {
            assertEquals(15, DbManager.getSchemaVersion(conn), "升級後版本應為 15");
            assertEquals(DbManager.CURRENT_SCHEMA_VERSION, DbManager.getSchemaVersion(conn));
            for (String column : new String[]{"destroyed_at", "destroyed_by", "destruction_batch_id"}) {
                assertTrue(columnExists(conn, "voucher_attachments", column),
                        "voucher_attachments." + column + " 應存在");
                assertTrue(columnExists(conn, "custody_records", column),
                        "custody_records." + column + " 應存在");
            }
            for (String table : new String[]{"destruction_log", "destruction_batches",
                    "destruction_batch_items", "destruction_certificates"}) {
                assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                        + "WHERE type = 'table' AND name = '" + table + "'"), table + " 應存在");
            }
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                    + "WHERE type = 'trigger' AND name = 'trg_destruction_cert_immutable_update'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                    + "WHERE type = 'trigger' AND name = 'trg_destruction_cert_immutable_delete'"));

            // 既有列保留：附件、ACTIVE／VOID 保管、調閱紀錄皆不遺失
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM voucher_attachments "
                    + "WHERE file_name = 'invoice.pdf' AND status = 'ACTIVE' "
                    + "AND destroyed_at IS NULL"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM custody_records "
                    + "WHERE custody_no = 'CUS-V13-0001' AND status = 'ACTIVE'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM custody_records "
                    + "WHERE custody_no = 'CUS-V13-0000' AND status = 'VOID' "
                    + "AND void_reason = '保管處所誤植'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM custody_access_log "
                    + "WHERE accessed_by = 'Charlie'"));
            assertEquals(0, count(conn, "SELECT COUNT(*) FROM pragma_foreign_key_check"));

            // custody DESTROYED 狀態可標記（v13 CHECK 擴充）
            st.execute("UPDATE custody_records SET status = 'DESTROYED', "
                    + "destroyed_at = '2026-03-01 10:00:00', destroyed_by = 'Bob', "
                    + "destruction_batch_id = 'DST-TEST-1' WHERE custody_no = 'CUS-V13-0001'");
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM custody_records "
                    + "WHERE custody_no = 'CUS-V13-0001' AND status = 'DESTROYED' "
                    + "AND destruction_batch_id = 'DST-TEST-1'"));

            // 銷毀證明不可變：INSERT 可，UPDATE／DELETE 拒絕
            st.execute("INSERT INTO destruction_batches (id, fiscal_year, reason, "
                    + "requested_by, requested_at, status, approved_by, approved_at) VALUES "
                    + "('DST-TEST-1', 2020, '屆滿銷毀', 'Bob', '2026-03-01 09:00:00', "
                    + "'EXECUTED', 'David', '2026-03-01 09:30:00')");
            st.execute("INSERT INTO destruction_certificates (batch_id, fiscal_year, "
                    + "requested_by, approved_by, executed_by, executed_at, result_status, "
                    + "destroyed_count, failed_count, details, prev_hash, hash) VALUES "
                    + "('DST-TEST-1', 2020, 'Bob', 'David', 'Bob', '2026-03-01 10:00:00', "
                    + "'EXECUTED', 1, 0, 'item detail', 'GENESIS', 'abc123')");
            assertThrows(SQLException.class, () -> st.execute(
                    "UPDATE destruction_certificates SET details = 'tampered'"),
                    "銷毀證明 UPDATE 應被 trigger 拒絕");
            assertThrows(SQLException.class, () -> st.execute(
                    "DELETE FROM destruction_certificates"),
                    "銷毀證明 DELETE 應被 trigger 拒絕");

            assertEquals(1, count(conn, "SELECT COUNT(*) FROM schema_migrations WHERE version = 15"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM audit_log WHERE action = 'SCHEMA_MIGRATE' "
                    + "AND target = 'schema' AND record_id = 15 AND old_data = 'v12' AND new_data = 'v15'"));
            AuditDao.ChainVerification verification = new AuditDao().verifyAuditChain(conn);
            assertTrue(verification.valid(), "審計雜湊鏈應有效，問題：" + verification.problems());
        }
    }

    @Test
    @DisplayName("v13-02: 重複執行 v13 遷移冪等，DESTROYED／VOID 列不被重置、不產生重複稽核列")
    void migrationIsIdempotent() throws Exception {
        buildV12Database(Paths.get(UPGRADE_DB_PATH).toAbsolutePath().normalize());

        DbManager.switchDatabase(UPGRADE_DB_PATH);
        try (Connection conn = DbManager.get(); Statement st = conn.createStatement()) {
            assertEquals(15, DbManager.getSchemaVersion(conn));
            st.execute("UPDATE custody_records SET status = 'DESTROYED', "
                    + "destroyed_at = '2026-03-01 10:00:00', destroyed_by = 'Bob', "
                    + "destruction_batch_id = 'DST-TEST-2' WHERE custody_no = 'CUS-V13-0001'");
            DbManager.migrateToV13(conn);
            DbManager.migrateToV13(conn);
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM custody_records "
                    + "WHERE status = 'DESTROYED' AND destruction_batch_id = 'DST-TEST-2'"),
                    "重跑遷移不可把 DESTROYED 保管列重置");
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM custody_records "
                    + "WHERE status = 'VOID' AND void_reason = '保管處所誤植'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM custody_access_log"));
        }

        DbManager.closeCurrent();
        DbManager.switchDatabase(UPGRADE_DB_PATH);
        try (Connection conn = DbManager.get()) {
            assertEquals(15, DbManager.getSchemaVersion(conn));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM schema_migrations WHERE version = 15"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM audit_log "
                    + "WHERE action = 'SCHEMA_MIGRATE' AND record_id = 15"));
        }
    }

    @Test
    @DisplayName("v13-03: 全新資料庫直接就是完整 v13（含銷毀表、DESTROYED 狀態與證明 trigger）")
    void freshDatabaseIsCompleteV13() throws Exception {
        DbManager.switchDatabase(FRESH_DB_PATH);
        try (Connection conn = DbManager.get()) {
            assertEquals(15, DbManager.getSchemaVersion(conn), "新鮮庫版本應直接為 15");
            for (String column : new String[]{"destroyed_at", "destroyed_by", "destruction_batch_id"}) {
                assertTrue(columnExists(conn, "voucher_attachments", column));
                assertTrue(columnExists(conn, "custody_records", column));
            }
            for (String table : new String[]{"destruction_batches",
                    "destruction_batch_items", "destruction_certificates"}) {
                assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                        + "WHERE type = 'table' AND name = '" + table + "'"));
            }
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                    + "WHERE type = 'trigger' AND name = 'trg_destruction_cert_immutable_update'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM schema_migrations WHERE version = 15"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM audit_log WHERE action = 'SCHEMA_MIGRATE' "
                    + "AND target = 'schema' AND record_id = 15 AND old_data = 'v0' AND new_data = 'v15'"));
        }
    }

    // ---------- v12 基準庫建立 ----------

    /** 以 git show 取得釘選提交 dd954f9（最後一個 v12 版 main）的 schema.sql 建出 v12 資料庫並寫入樣本。 */
    private static void buildV12Database(Path dbPath) throws Exception {
        deleteDbFiles(dbPath.toString());
        Files.createDirectories(dbPath.getParent());
        List<String> statements = splitSqlStatements(loadV12SchemaSql());
        assertFalse(statements.isEmpty(), "v12 schema.sql 切分後不可為空");

        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + dbPath)) {
            try (Statement st = raw.createStatement()) {
                for (String sql : statements) {
                    st.execute(sql);
                }
                st.execute("INSERT INTO system_meta (meta_key, meta_value) VALUES ('schema_version', '12') "
                        + "ON CONFLICT(meta_key) DO UPDATE SET meta_value = excluded.meta_value");
                st.execute("PRAGMA user_version = 12;");
                st.execute("INSERT INTO fiscal_periods (year, month, status) VALUES (2020, 1, 'OPEN')");
                long periodId;
                try (ResultSet rs = st.executeQuery("SELECT id FROM fiscal_periods WHERE year = 2020 AND month = 1")) {
                    assertTrue(rs.next());
                    periodId = rs.getLong(1);
                }
                st.execute("INSERT INTO vouchers (period_id, voucher_no, voucher_date, summary, voucher_name, status, preparer) "
                        + "VALUES (" + periodId + ", '202001-0001', '2020-01-10', 'v13 遷移保留驗證傳票', '轉帳傳票', 'DRAFT', 'tester')");
                st.execute("UPDATE fiscal_periods SET status = 'CLOSED' WHERE year = 2020 AND month = 1");
                long voucherId;
                try (ResultSet rs = st.executeQuery("SELECT id FROM vouchers WHERE voucher_no = '202001-0001'")) {
                    assertTrue(rs.next());
                    voucherId = rs.getLong(1);
                }
                st.execute("INSERT INTO voucher_attachments (voucher_id, file_name, stored_path, "
                        + "file_size, uploaded_by, sha256_hex, status) VALUES (" + voucherId
                        + ", 'invoice.pdf', 'attachments/invoice.pdf', 123, 'Amy', 'abc', 'ACTIVE')");
                long attachmentId;
                try (ResultSet rs = st.executeQuery("SELECT id FROM voucher_attachments")) {
                    assertTrue(rs.next());
                    attachmentId = rs.getLong(1);
                }
                st.execute("INSERT INTO custody_records (voucher_id, attachment_id, custodian, "
                        + "storage_location, custody_date, custody_no, notes, created_at, status) VALUES ("
                        + voucherId + ", " + attachmentId + ", 'Amy', '憑證櫃 A-3', '2020-01-15', "
                        + "'CUS-V13-0001', '發票正本另存', '2020-01-15 10:00:00', 'ACTIVE')");
                st.execute("INSERT INTO custody_records (voucher_id, custodian, storage_location, "
                        + "custody_date, custody_no, created_at, status, void_reason, voided_by, voided_at) VALUES ("
                        + voucherId + ", 'Amy', '憑證櫃 A-1', '2020-01-10', 'CUS-V13-0000', "
                        + "'2020-01-10 10:00:00', 'VOID', '保管處所誤植', 'Bob', '2020-01-12 10:00:00')");
                long custodyId;
                try (ResultSet rs = st.executeQuery(
                        "SELECT id FROM custody_records WHERE custody_no = 'CUS-V13-0001'")) {
                    assertTrue(rs.next());
                    custodyId = rs.getLong(1);
                }
                st.execute("INSERT INTO custody_access_log (custody_id, accessed_by, accessed_at, purpose) "
                        + "VALUES (" + custodyId + ", 'Charlie', '2020-02-01 10:00:00', '年度查核調閱')");
            }
        }
        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
             Statement st = raw.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(custody_records)")) {
            boolean hasDestroyed = false;
            while (rs.next()) {
                if ("destroyed_at".equals(rs.getString("name"))) {
                    hasDestroyed = true;
                }
            }
            assertFalse(hasDestroyed, "v12 基準庫不可含有 v13 欄位 destroyed_at");
        }
    }

    /**
     * 執行 {@code git show dd954f902f15603ea719d41509af7d95f458c9e7:src/main/resources/sql/schema.sql}
     * 取得 v12 版 schema。基準提交釘選為 dd954f9（PR #16 合併後的 main，
     * 最後一個 v12 版）；不可用 origin/main，因為本批合併後它將指向 v13。
     */
    private static String loadV12SchemaSql() throws Exception {
        Path repoRoot = findRepoRoot();
        ProcessBuilder pb = new ProcessBuilder("git", "-C", repoRoot.toString(),
                "show", "dd954f902f15603ea719d41509af7d95f458c9e7:src/main/resources/sql/schema.sql");
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exit = proc.waitFor();
        assertEquals(0, exit, "git show dd954f9 schema.sql 應成功（repo=" + repoRoot + "），輸出：" + output);
        assertFalse(output.isBlank(), "v12 schema.sql 不可為空");
        assertTrue(output.contains("supersedes_id"),
                "dd954f9 的 schema.sql 應為 v12（含 supersedes_id 欄位）");
        assertFalse(output.contains("destruction_batches"),
                "dd954f9 的 schema.sql 應為 v12（無 destruction_batches 表）");
        return output;
    }

    /** 自目前工作目錄向上尋找含有 src/main/resources/sql/schema.sql 的倉庫根目錄（同 MigrationV12Test）。 */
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
