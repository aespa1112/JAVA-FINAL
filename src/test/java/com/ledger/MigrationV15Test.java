package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AuditDao;
import com.ledger.service.ReportNoteService;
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
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Schema v15（v14 → v15，L 批 L1+L2 附註結構化欄位）遷移測試。
 *
 * <p>v14 基準庫以 {@code git show 1db2a8c7b16ddae83159c3be66322c66e1bacad4:src/main/resources/sql/schema.sql}
 * 取得 v14 版 schema.sql 建出（非工作目錄的 v15 版），寫入舊自由文字
 * 附註樣本後以 {@code DbManager.switchDatabase} 觸發遷移，再斷言
 * 版本 15、report_note_fields 表與不可變 trigger、舊附註保留且
 * content 對應說明欄位（零改寫）、遷移後可寫結構化欄位與 OCI 類別、
 * 遷移稽核與冪等。基準必須釘選在最後一個 v14 版 main 提交
 * 1db2a8c（PR #18 合併），不可取 origin/main——本批合併後
 * origin/main 將是 v15。</p>
 */
@TestMethodOrder(MethodOrderer.DisplayName.class)
public class MigrationV15Test {

    private static final String UPGRADE_DB_PATH = "data/test_migration_v15.db";
    private static final String FRESH_DB_PATH = "data/test_migration_v15_fresh.db";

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
    @DisplayName("v15-01: v14 資料庫升級至 v15，舊自由文字附註保留並對應說明欄位，欄位子表與 trigger 生效")
    void v14DatabaseUpgradesToV15PreservingNotes() throws Exception {
        buildV14Database(Paths.get(UPGRADE_DB_PATH).toAbsolutePath().normalize());

        DbManager.switchDatabase(UPGRADE_DB_PATH);
        try (Connection conn = DbManager.get(); Statement st = conn.createStatement()) {
            assertEquals(17, DbManager.getSchemaVersion(conn), "升級後版本應為 17");
            assertEquals(DbManager.CURRENT_SCHEMA_VERSION, DbManager.getSchemaVersion(conn));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                    + "WHERE type = 'table' AND name = 'report_note_fields'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                    + "WHERE type = 'trigger' AND name = 'trg_report_note_fields_no_update'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                    + "WHERE type = 'trigger' AND name = 'trg_report_note_fields_no_delete'"));

            // 舊附註保留、零改寫，子表無回填列
            assertEquals(2, count(conn, "SELECT COUNT(*) FROM report_notes WHERE fiscal_year = 2020"));
            assertEquals(0, count(conn, "SELECT COUNT(*) FROM report_note_fields"),
                    "舊自由文字不回填子表列（說明即 content）");
            assertEquals(0, count(conn, "SELECT COUNT(*) FROM pragma_foreign_key_check"));

            assertEquals(1, count(conn, "SELECT COUNT(*) FROM schema_migrations WHERE version = 17"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM audit_log WHERE action = 'SCHEMA_MIGRATE' "
                    + "AND target = 'schema' AND record_id = 17 AND old_data = 'v14' AND new_data = 'v17'"));
            AuditDao.ChainVerification verification = new AuditDao().verifyAuditChain(conn);
            assertTrue(verification.valid(), "審計雜湊鏈應有效，問題：" + verification.problems());
        }

        // 舊附註讀回：fields 僅含說明欄位＝原 content
        ReportNoteService noteService = new ReportNoteService();
        var legacy = noteService.getLatest(2020, "GENERAL").orElseThrow();
        assertEquals("v14 舊自由文字附註。", legacy.content());
        assertEquals(Map.of("description", "v14 舊自由文字附註。"), legacy.fields());
        assertEquals("v14 舊分類標準文字。", noteService.getClassificationDisclosure(2020),
                "舊分類標準附註仍為揭露文字來源");

        // 遷移後可寫結構化欄位與 OCI 類別；欄位列不可改刪
        var saved = noteService.saveNoteFields(2020, "OTHER_COMPREHENSIVE_INCOME", "",
                Map.of("oci_component", "3403 確定福利計畫再衡量數",
                        "oci_amount", "300000.00",
                        "description", "遷移後 OCI 附註。"),
                "Amy");
        assertEquals("300000.00", saved.fieldValue("oci_amount"));
        try (Connection conn = DbManager.get(); Statement st = conn.createStatement()) {
            assertEquals(30_000_000L, count(conn,
                    "SELECT value_minor FROM report_note_fields WHERE field_key = 'oci_amount'"),
                    "金額以 minor units 儲存");
            assertThrows(SQLException.class, () -> st.execute(
                    "UPDATE report_note_fields SET value_minor = 1"),
                    "欄位值列 UPDATE 應被 trigger 拒絕");
            assertThrows(SQLException.class, () -> st.execute(
                    "DELETE FROM report_note_fields"),
                    "欄位值列 DELETE 應被 trigger 拒絕");
        }
    }

    @Test
    @DisplayName("v15-02: 重複執行 v15 遷移冪等，欄位列與舊附註不被重置、不產生重複稽核列")
    void migrationIsIdempotent() throws Exception {
        buildV14Database(Paths.get(UPGRADE_DB_PATH).toAbsolutePath().normalize());

        DbManager.switchDatabase(UPGRADE_DB_PATH);
        ReportNoteService noteService = new ReportNoteService();
        noteService.saveNoteFields(2020, "CONTINGENT_LIABILITY", "",
                Map.of("estimated_amount", "50000", "description", "或有負債說明。"), "Amy");
        try (Connection conn = DbManager.get()) {
            assertEquals(17, DbManager.getSchemaVersion(conn));
            DbManager.migrateToV15(conn);
            DbManager.migrateToV15(conn);
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM report_note_fields "
                    + "WHERE field_key = 'estimated_amount' AND value_minor = 5000000"),
                    "重跑遷移不可改寫欄位值列");
            assertEquals(3, count(conn, "SELECT COUNT(*) FROM report_notes WHERE fiscal_year = 2020"),
                    "重跑遷移不可改寫附註列");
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
    @DisplayName("v15-03: 全新資料庫直接就是完整 v15（含欄位子表、不可變 trigger 與 L5 區段 3 簽名銷毀結構）")
    void freshDatabaseIsCompleteV15() throws Exception {
        DbManager.switchDatabase(FRESH_DB_PATH);
        try (Connection conn = DbManager.get()) {
            assertEquals(17, DbManager.getSchemaVersion(conn), "新鮮庫版本應直接為 17");
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                    + "WHERE type = 'table' AND name = 'report_note_fields'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                    + "WHERE type = 'trigger' AND name = 'trg_report_note_fields_no_update'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                    + "WHERE type = 'trigger' AND name = 'trg_report_note_fields_no_delete'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM schema_migrations WHERE version = 17"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM audit_log WHERE action = 'SCHEMA_MIGRATE' "
                    + "AND target = 'schema' AND record_id = 17 AND old_data = 'v0' AND new_data = 'v17'"));
            // L5 區段 3：簽名銷毀標記欄位、批次類型、SIGNATURE 項目索引
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM pragma_table_info('user_signatures') "
                    + "WHERE name = 'destroyed_at'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM pragma_table_info('destruction_batches') "
                    + "WHERE name = 'batch_type'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM pragma_table_info('destruction_batch_items') "
                    + "WHERE name = 'signature_id'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                    + "WHERE type = 'index' AND name = 'idx_destruction_item_signature_open'"));
        }
    }

    @Test
    @DisplayName("v15-04（L5 區段 3）: v14 升級保留既有簽名列與銷毀批次／項目，trigger 僅允許一次性銷毀標記，SIGNATURE 項目可寫入")
    void section3UpgradePreservesDataAndTrigger() throws Exception {
        buildV14Database(Paths.get(UPGRADE_DB_PATH).toAbsolutePath().normalize());
        // v14 既有資料：簽名版本列、年度銷毀批次與項目（舊 item_type CHECK）
        try (Connection raw = DriverManager.getConnection(
                "jdbc:sqlite:" + Paths.get(UPGRADE_DB_PATH).toAbsolutePath().normalize());
             Statement st = raw.createStatement()) {
            st.execute("INSERT INTO user_signatures (username, version, file_name, stored_path, "
                    + "content_type, file_size, width, height, sha256_hex, hmac_signature, "
                    + "key_version, uploaded_at) VALUES ('Amy', 1, 'amy.png', "
                    + "'attachments/x/signatures/amy/v1.png', 'image/png', 100, 160, 60, "
                    + "'" + "a".repeat(64) + "', '" + "b".repeat(64) + "', 'v1', "
                    + "'2026-01-01 10:00:00')");
            st.execute("INSERT INTO destruction_batches (id, fiscal_year, reason, requested_by, "
                    + "requested_at, status) VALUES ('DST-2020-OLD', 2020, '屆滿銷毀', 'Bob', "
                    + "'2026-01-02 10:00:00', 'REQUESTED')");
            st.execute("INSERT INTO destruction_batch_items (batch_id, item_key, item_type, "
                    + "custody_no, status) VALUES ('DST-2020-OLD', 'C:7', 'CUSTODY', "
                    + "'CUS-OLD-7', 'PENDING')");
        }

        DbManager.switchDatabase(UPGRADE_DB_PATH);
        try (Connection conn = DbManager.get(); Statement st = conn.createStatement()) {
            assertEquals(17, DbManager.getSchemaVersion(conn));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM user_signatures "
                    + "WHERE username = 'Amy' AND version = 1 AND destroyed_at IS NULL"),
                    "既有簽名列保留且未標記銷毀");
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM destruction_batches "
                    + "WHERE id = 'DST-2020-OLD' AND batch_type = 'RETENTION' "
                    + "AND fiscal_year = 2020"), "既有批次保留並預設 RETENTION");
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM destruction_batch_items "
                    + "WHERE batch_id = 'DST-2020-OLD' AND item_key = 'C:7' "
                    + "AND custody_no = 'CUS-OLD-7' AND status = 'PENDING'"),
                    "表重建保留既有項目列");

            // trigger：一般 UPDATE 拒絕；一次性銷毀標記允許；第二次標記拒絕；DELETE 拒絕
            assertThrows(SQLException.class, () -> st.execute(
                    "UPDATE user_signatures SET sha256_hex = 'x' WHERE username = 'Amy'"));
            st.execute("UPDATE user_signatures SET destroyed_at = '2026-02-01 10:00:00', "
                    + "destroyed_by = 'David', destruction_batch_id = 'DST-SIG-TEST' "
                    + "WHERE username = 'Amy'");
            assertThrows(SQLException.class, () -> st.execute(
                    "UPDATE user_signatures SET destroyed_by = 'Bob' WHERE username = 'Amy'"));
            assertThrows(SQLException.class, () -> st.execute(
                    "DELETE FROM user_signatures WHERE username = 'Amy'"));

            // SIGNATURE 批次與項目可寫入（CHECK 擴充生效）
            st.execute("INSERT INTO destruction_batches (id, batch_type, fiscal_year, reason, "
                    + "requested_by, requested_at, status) VALUES ('DST-SIG-TEST', "
                    + "'SIGNATURE', 0, '簽名清理', 'Bob', '2026-02-01 09:00:00', 'EXECUTED')");
            long signatureId;
            try (ResultSet rs = st.executeQuery(
                    "SELECT id FROM user_signatures WHERE username = 'Amy'")) {
                assertTrue(rs.next());
                signatureId = rs.getLong(1);
            }
            st.execute("INSERT INTO destruction_batch_items (batch_id, item_key, item_type, "
                    + "signature_id, signature_username, signature_version, sha256_hex, status) "
                    + "VALUES ('DST-SIG-TEST', 'S:" + signatureId + "', 'SIGNATURE', "
                    + signatureId + ", 'Amy', 1, '" + "a".repeat(64) + "', 'DESTROYED')");
            assertEquals(0, count(conn, "SELECT COUNT(*) FROM pragma_foreign_key_check"));
        }
    }

    @Test
    @DisplayName("v15-05（L5 區段 3）: 已升 v15（僅區段 1、2）帳套升 v17 時守衛冪等補齊區段 3，資料保留、不重跑 v15 遷移稽核")
    void alreadyV15BackfilledByGuard() throws Exception {
        buildV14Database(Paths.get(UPGRADE_DB_PATH).toAbsolutePath().normalize());
        Path dbPath = Paths.get(UPGRADE_DB_PATH).toAbsolutePath().normalize();
        // 模擬 L1-L4 時點已升 v15：僅套用區段 1、2，版本寫 15
        String migrationSql = Files.readString(
                findRepoRoot().resolve("src/main/resources/sql/MIGRATION-v15-batch-l.sql"),
                StandardCharsets.UTF_8);
        String sections12 = migrationSql.split("-- ---- 區段 3", 2)[0];
        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
             Statement st = raw.createStatement()) {
            for (String sql : splitSqlStatements(sections12)) {
                st.execute(sql);
            }
            st.execute("INSERT INTO system_meta (meta_key, meta_value) VALUES ('schema_version', '15') "
                    + "ON CONFLICT(meta_key) DO UPDATE SET meta_value = excluded.meta_value");
            st.execute("PRAGMA user_version = 15;");
            st.execute("INSERT INTO user_signatures (username, version, file_name, stored_path, "
                    + "content_type, file_size, width, height, sha256_hex, hmac_signature, "
                    + "key_version, uploaded_at) VALUES ('Bob', 1, 'bob.png', "
                    + "'attachments/x/signatures/bob/v1.png', 'image/png', 100, 160, 60, "
                    + "'" + "c".repeat(64) + "', '" + "d".repeat(64) + "', 'v1', "
                    + "'2026-01-01 10:00:00')");
            st.execute("INSERT INTO destruction_batches (id, fiscal_year, reason, requested_by, "
                    + "requested_at, status) VALUES ('DST-2019-OLD', 2019, '屆滿銷毀', 'Bob', "
                    + "'2026-01-02 10:00:00', 'APPROVED')");
            st.execute("INSERT INTO destruction_batch_items (batch_id, item_key, item_type, "
                    + "custody_no, status) VALUES ('DST-2019-OLD', 'C:3', 'CUSTODY', "
                    + "'CUS-OLD-3', 'PENDING')");
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM pragma_table_info('user_signatures') "
                            + "WHERE name = 'destroyed_at'")) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1), "模擬帳套尚無區段 3 欄位");
            }
        }

        DbManager.switchDatabase(UPGRADE_DB_PATH);
        try (Connection conn = DbManager.get(); Statement st = conn.createStatement()) {
            assertEquals(17, DbManager.getSchemaVersion(conn), "AQ 批升至 v17");
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM pragma_table_info('user_signatures') "
                    + "WHERE name = 'destroyed_at'"), "守衛補齊銷毀標記欄位");
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM pragma_table_info('destruction_batches') "
                    + "WHERE name = 'batch_type'"), "守衛補齊批次類型");
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                    + "WHERE type = 'index' AND name = 'idx_destruction_item_signature_open'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM user_signatures "
                    + "WHERE username = 'Bob' AND destroyed_at IS NULL"), "簽名列保留");
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM destruction_batch_items "
                    + "WHERE batch_id = 'DST-2019-OLD' AND custody_no = 'CUS-OLD-3'"),
                    "既有項目列保留");
            assertEquals(0, count(conn, "SELECT COUNT(*) FROM schema_migrations "
                    + "WHERE version = 15"), "守衛補齊不重跑 v15 遷移、不寫 v15 遷移稽核");
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM schema_migrations "
                    + "WHERE version = 17"), "升 v17 寫一筆遷移稽核");
            // trigger 已調整：一次性標記允許、其餘拒絕；SIGNATURE 項目可寫入
            assertThrows(SQLException.class, () -> st.execute(
                    "UPDATE user_signatures SET file_name = 'x.png' WHERE username = 'Bob'"));
            st.execute("UPDATE user_signatures SET destroyed_at = '2026-02-01 10:00:00', "
                    + "destroyed_by = 'David', destruction_batch_id = 'DST-SIG-GUARD' "
                    + "WHERE username = 'Bob'");
            st.execute("INSERT INTO destruction_batches (id, batch_type, fiscal_year, reason, "
                    + "requested_by, requested_at, status) VALUES ('DST-SIG-GUARD', "
                    + "'SIGNATURE', 0, '簽名清理', 'David', '2026-02-01 09:00:00', 'EXECUTED')");
            // 守衛冪等：重跑不改資料
            DbManager.ensureSignatureDestructionSchema(conn);
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM user_signatures "
                    + "WHERE username = 'Bob' AND destroyed_by = 'David'"));
            assertEquals(0, count(conn, "SELECT COUNT(*) FROM pragma_foreign_key_check"));
        }
    }

    // ---------- v14 基準庫建立 ----------

    /** 以 git show 取得釘選提交 1db2a8c（最後一個 v14 版 main）的 schema.sql 建出 v14 資料庫並寫入舊附註樣本。 */
    private static void buildV14Database(Path dbPath) throws Exception {
        deleteDbFiles(dbPath.toString());
        Files.createDirectories(dbPath.getParent());
        List<String> statements = splitSqlStatements(loadV14SchemaSql());
        assertFalse(statements.isEmpty(), "v14 schema.sql 切分後不可為空");

        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + dbPath)) {
            try (Statement st = raw.createStatement()) {
                for (String sql : statements) {
                    st.execute(sql);
                }
                st.execute("INSERT INTO system_meta (meta_key, meta_value) VALUES ('schema_version', '14') "
                        + "ON CONFLICT(meta_key) DO UPDATE SET meta_value = excluded.meta_value");
                st.execute("PRAGMA user_version = 14;");
                st.execute("INSERT INTO report_notes (fiscal_year, note_type, title, content, version, created_by, updated_at) "
                        + "VALUES (2020, 'GENERAL', '財務報表附註', 'v14 舊自由文字附註。', 1, 'Amy', '2020-12-31 10:00:00')");
                st.execute("INSERT INTO report_notes (fiscal_year, note_type, title, content, version, created_by, updated_at) "
                        + "VALUES (2020, 'CLASSIFICATION_STANDARD', '流動與非流動分類標準', 'v14 舊分類標準文字。', 1, 'Amy', '2020-12-31 10:00:00')");
            }
        }
        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
             Statement st = raw.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'report_note_fields'")) {
            assertTrue(rs.next());
            assertEquals(0, rs.getInt(1), "v14 基準庫不可含有 v15 表 report_note_fields");
        }
    }

    /**
     * 執行 {@code git show 1db2a8c7b16ddae83159c3be66322c66e1bacad4:src/main/resources/sql/schema.sql}
     * 取得 v14 版 schema。基準提交釘選為 1db2a8c（PR #18 合併後的 main，
     * 最後一個 v14 版）；不可用 origin/main，因為本批合併後它將指向 v15。
     */
    private static String loadV14SchemaSql() throws Exception {
        Path repoRoot = findRepoRoot();
        ProcessBuilder pb = new ProcessBuilder("git", "-C", repoRoot.toString(),
                "show", "1db2a8c7b16ddae83159c3be66322c66e1bacad4:src/main/resources/sql/schema.sql");
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exit = proc.waitFor();
        assertEquals(0, exit, "git show 1db2a8c schema.sql 應成功（repo=" + repoRoot + "），輸出：" + output);
        assertFalse(output.isBlank(), "v14 schema.sql 不可為空");
        assertTrue(output.contains("user_signatures"),
                "1db2a8c 的 schema.sql 應為 v14（含 user_signatures 表）");
        assertFalse(output.contains("report_note_fields"),
                "1db2a8c 的 schema.sql 應為 v14（無 report_note_fields 表）");
        return output;
    }

    /** 自目前工作目錄向上尋找含有 src/main/resources/sql/schema.sql 的倉庫根目錄（同 MigrationV14Test）。 */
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

    private static int count(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getInt(1);
        }
    }
}
