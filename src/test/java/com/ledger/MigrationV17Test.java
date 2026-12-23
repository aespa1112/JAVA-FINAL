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
 * Schema v17（v16 → v17，AQ 批帳冊本體銷毀）遷移測試。
 *
 * <p>destruction_batches.batch_type CHECK 擴充 LEDGER、
 * destruction_batch_items.item_type CHECK 擴充 VOUCHER（兩表重建
 * 逐欄複製既有列），並新增未結 VOUCHER 項目唯一索引。v16 基準庫以
 * {@code git show ccd7f43ec3d04b940615d97fd50274e8cbe199ba:src/main/resources/sql/schema.sql}
 * 取得（AG 批 PR #40 合併後 main，最後一個 v16 版；AQ 批才升 v17，
 * 故其 schema.sql 含合約資產科目、無 LEDGER 批次類型），寫入
 * 樣本批次／項目／證明後以 {@code DbManager.switchDatabase} 觸發
 * 遷移，再斷言版本 17、既有列保留、LEDGER／VOUCHER 可寫入、證明
 * 不可變 trigger 保留、遷移稽核與冪等。基準釘選 ccd7f43（遠端
 * main 歷史上的合併提交，與其他 migration 測試釘選的歷次 PR 合併後
 * main hash 同性質，如 V9 3124c1d、V16 fbdf00f，皆存在於遠端 main
 * 歷史），不可取移動中的分支——本批合併後 main 將是 v17。原釘選
 * AQ 批起點本地提交 0139d67，PR #41 squash 合併後該物件不存在於
 * 遠端歷史（Batch AS 健檢 P0），故改釘 ccd7f43。</p>
 */
@TestMethodOrder(MethodOrderer.DisplayName.class)
public class MigrationV17Test {

    private static final String UPGRADE_DB_PATH = "data/test_migration_v17.db";
    private static final String FRESH_DB_PATH = "data/test_migration_v17_fresh.db";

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
    @DisplayName("v17-01: v16 資料庫升級至 v17，LEDGER／VOUCHER CHECK 生效，既有批次／項目／證明列與不可變 trigger 保留")
    void v16DatabaseUpgradesToV17() throws Exception {
        buildV16Database(Paths.get(UPGRADE_DB_PATH).toAbsolutePath().normalize());

        DbManager.switchDatabase(UPGRADE_DB_PATH);
        try (Connection conn = DbManager.get(); Statement st = conn.createStatement()) {
            assertEquals(17, DbManager.getSchemaVersion(conn), "升級後版本應為 17");
            assertEquals(DbManager.CURRENT_SCHEMA_VERSION, DbManager.getSchemaVersion(conn));

            // 既有列逐欄保留
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM destruction_batches "
                    + "WHERE id = 'DST-2020-OLD' AND batch_type = 'RETENTION' "
                    + "AND fiscal_year = 2020 AND status = 'EXECUTED' "
                    + "AND requested_by = 'Bob' AND approved_by = 'David'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM destruction_batch_items "
                    + "WHERE batch_id = 'DST-2020-OLD' AND item_key = 'C:7' "
                    + "AND item_type = 'CUSTODY' AND custody_no = 'CUS-OLD-7' "
                    + "AND status = 'DESTROYED'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM destruction_certificates "
                    + "WHERE batch_id = 'DST-2020-OLD' AND hash = 'cert-hash-old'"));

            // LEDGER／VOUCHER 可寫入，未結唯一索引存在
            st.execute("INSERT INTO destruction_batches (id, batch_type, fiscal_year, reason, "
                    + "requested_by, requested_at, status) VALUES ('DST-LEDGER-2010-T', "
                    + "'LEDGER', 2010, '帳冊屆滿', 'Bob', '2026-12-23 10:00:00', 'REQUESTED')");
            st.execute("INSERT INTO destruction_batch_items (batch_id, item_key, item_type, "
                    + "voucher_date, file_name, sha256_hex, status) VALUES "
                    + "('DST-LEDGER-2010-T', 'V:42', 'VOUCHER', '2010-06-01', 'V20100601-001', "
                    + "'abc123', 'PENDING')");
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                    + "WHERE type = 'index' AND name = 'idx_destruction_item_voucher_open'"));
            // 同一傳票不得同時存在於兩個未結批次（item_key 唯一索引）
            st.execute("INSERT INTO destruction_batches (id, batch_type, fiscal_year, reason, "
                    + "requested_by, requested_at, status) VALUES ('DST-LEDGER-2010-U', "
                    + "'LEDGER', 2010, '重複', 'David', '2026-12-23 11:00:00', 'REQUESTED')");
            assertThrows(SQLException.class, () -> st.execute(
                    "INSERT INTO destruction_batch_items (batch_id, item_key, item_type, status) "
                            + "VALUES ('DST-LEDGER-2010-U', 'V:42', 'VOUCHER', 'PENDING')"));

            // 證明不可變 trigger 保留
            assertThrows(SQLException.class,
                    () -> st.executeUpdate("UPDATE destruction_certificates SET details = 'x'"));
            assertThrows(SQLException.class,
                    () -> st.executeUpdate("DELETE FROM destruction_certificates"));

            // 遷移稽核與雜湊鏈、外鍵完整性
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM schema_migrations WHERE version = 17"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM audit_log WHERE action = 'SCHEMA_MIGRATE' "
                    + "AND target = 'schema' AND record_id = 17 AND old_data = 'v16' AND new_data = 'v17'"));
            AuditDao.ChainVerification verification = new AuditDao().verifyAuditChain(conn);
            assertTrue(verification.valid(), "審計雜湊鏈應有效，問題：" + verification.problems());
            assertEquals(0, count(conn, "SELECT COUNT(*) FROM pragma_foreign_key_check"));
        }
    }

    @Test
    @DisplayName("v17-02: 重複執行 v17 遷移冪等，既有列不重複、不產生重複稽核列")
    void migrationIsIdempotent() throws Exception {
        buildV16Database(Paths.get(UPGRADE_DB_PATH).toAbsolutePath().normalize());

        DbManager.switchDatabase(UPGRADE_DB_PATH);
        try (Connection conn = DbManager.get()) {
            assertEquals(17, DbManager.getSchemaVersion(conn));
            DbManager.migrateToV17(conn);
            DbManager.migrateToV17(conn);
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM destruction_batches "
                    + "WHERE id = 'DST-2020-OLD'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM destruction_batch_items "
                    + "WHERE batch_id = 'DST-2020-OLD'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM destruction_certificates "
                    + "WHERE batch_id = 'DST-2020-OLD'"));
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
    @DisplayName("v17-03: 全新資料庫直接就是完整 v17（LEDGER／VOUCHER CHECK 與未結唯一索引齊全）")
    void freshDatabaseIsCompleteV17() throws Exception {
        DbManager.switchDatabase(FRESH_DB_PATH);
        try (Connection conn = DbManager.get(); Statement st = conn.createStatement()) {
            assertEquals(17, DbManager.getSchemaVersion(conn), "新鮮庫版本應直接為 17");
            String batchesSql = queryString(conn, "SELECT sql FROM sqlite_master "
                    + "WHERE type = 'table' AND name = 'destruction_batches'");
            assertTrue(batchesSql != null && batchesSql.contains("LEDGER"), batchesSql);
            String itemsSql = queryString(conn, "SELECT sql FROM sqlite_master "
                    + "WHERE type = 'table' AND name = 'destruction_batch_items'");
            assertTrue(itemsSql != null && itemsSql.contains("VOUCHER"), itemsSql);
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM sqlite_master "
                    + "WHERE type = 'index' AND name = 'idx_destruction_item_voucher_open'"));
            st.execute("INSERT INTO destruction_batches (id, batch_type, fiscal_year, reason, "
                    + "requested_by, requested_at, status) VALUES ('DST-LEDGER-FRESH', "
                    + "'LEDGER', 2010, '帳冊屆滿', 'Bob', '2026-12-23 10:00:00', 'REQUESTED')");
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM schema_migrations WHERE version = 17"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM audit_log WHERE action = 'SCHEMA_MIGRATE' "
                    + "AND target = 'schema' AND record_id = 17 AND old_data = 'v0' AND new_data = 'v17'"));
        }
    }

    @Test
    @DisplayName("v17-04: 部分升級（版本號已是 17 但 CHECK 未擴充）開庫守衛冪等補齊表重建，資料保留")
    void partialUpgradeGuardRepairsCheck() throws Exception {
        Path dbPath = Paths.get(UPGRADE_DB_PATH).toAbsolutePath().normalize();
        buildV16Database(dbPath);
        // 模擬部分升級：版本號先被寫為 17、表結構仍為 v16。
        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
             Statement st = raw.createStatement()) {
            st.execute("UPDATE system_meta SET meta_value = '17' "
                    + "WHERE meta_key = 'schema_version'");
            st.execute("PRAGMA user_version = 17;");
        }

        DbManager.switchDatabase(UPGRADE_DB_PATH);
        try (Connection conn = DbManager.get(); Statement st = conn.createStatement()) {
            assertEquals(17, DbManager.getSchemaVersion(conn));
            String batchesSql = queryString(conn, "SELECT sql FROM sqlite_master "
                    + "WHERE type = 'table' AND name = 'destruction_batches'");
            assertTrue(batchesSql != null && batchesSql.contains("LEDGER"),
                    "守衛應補齊 LEDGER CHECK：" + batchesSql);
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM destruction_batches "
                    + "WHERE id = 'DST-2020-OLD' AND status = 'EXECUTED'"), "既有列保留");
            st.execute("INSERT INTO destruction_batches (id, batch_type, fiscal_year, reason, "
                    + "requested_by, requested_at, status) VALUES ('DST-LEDGER-GUARD', "
                    + "'LEDGER', 2010, '帳冊屆滿', 'Bob', '2026-12-23 10:00:00', 'REQUESTED')");
            assertEquals(0, count(conn, "SELECT COUNT(*) FROM pragma_foreign_key_check"));
        }
    }

    // ---------- v16 基準庫建立 ----------

    /** 以 git show 取得釘選提交 ccd7f43（AG 批合併後 main、最後一個 v16 版）的 schema.sql 建出 v16 資料庫。 */
    private static void buildV16Database(Path dbPath) throws Exception {
        deleteDbFiles(dbPath.toString());
        Files.createDirectories(dbPath.getParent());
        List<String> statements = splitSqlStatements(loadV16SchemaSql());
        assertFalse(statements.isEmpty(), "v16 schema.sql 切分後不可為空");

        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
             Statement st = raw.createStatement()) {
            for (String sql : statements) {
                st.execute(sql);
            }
            st.execute("INSERT INTO system_meta (meta_key, meta_value) VALUES ('schema_version', '16') "
                    + "ON CONFLICT(meta_key) DO UPDATE SET meta_value = excluded.meta_value");
            st.execute("PRAGMA user_version = 16;");
            // 樣本銷毀批次／項目／證明（重建遷移須逐欄保留）
            st.execute("INSERT INTO destruction_batches (id, batch_type, fiscal_year, reason, "
                    + "requested_by, requested_at, status, approved_by, approved_at, "
                    + "executed_by, executed_at, backup_path, backup_sha256) VALUES "
                    + "('DST-2020-OLD', 'RETENTION', 2020, '屆滿銷毀', 'Bob', "
                    + "'2026-01-01 09:00:00', 'EXECUTED', 'David', '2026-01-01 10:00:00', "
                    + "'David', '2026-01-01 11:00:00', 'backup/old.enc', 'backup-sha-old')");
            st.execute("INSERT INTO destruction_batch_items (batch_id, item_key, item_type, "
                    + "custody_no, status, destroyed_at) VALUES "
                    + "('DST-2020-OLD', 'C:7', 'CUSTODY', 'CUS-OLD-7', 'DESTROYED', "
                    + "'2026-01-01 11:00:00')");
            st.execute("INSERT INTO destruction_certificates (batch_id, fiscal_year, "
                    + "requested_by, approved_by, executed_by, executed_at, backup_path, "
                    + "backup_sha256, result_status, destroyed_count, failed_count, details, "
                    + "prev_hash, hash) VALUES ('DST-2020-OLD', 2020, 'Bob', 'David', 'David', "
                    + "'2026-01-01 11:00:00', 'backup/old.enc', 'backup-sha-old', 'EXECUTED', "
                    + "1, 0, 'itemKey=C:7', 'GENESIS', 'cert-hash-old')");
        }
        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
             Statement st = raw.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT sql FROM sqlite_master "
                    + "WHERE type = 'table' AND name = 'destruction_batches'")) {
                assertTrue(rs.next());
                assertFalse(rs.getString(1).contains("LEDGER"),
                        "v16 基準庫 batch_type CHECK 不可含 LEDGER");
            }
            assertThrows(SQLException.class, () -> st.execute(
                    "INSERT INTO destruction_batches (id, batch_type, fiscal_year, reason, "
                            + "requested_by, requested_at, status) VALUES ('DST-X', 'LEDGER', "
                            + "2010, 'x', 'Bob', '2026-01-01 09:00:00', 'REQUESTED')"),
                    "v16 基準庫應拒絕 LEDGER（AQ 卡點原貌）");
        }
    }

    /**
     * 執行 {@code git show ccd7f43ec3d04b940615d97fd50274e8cbe199ba:src/main/resources/sql/schema.sql}
     * 取得 v16 版 schema。基準提交釘選 AG 批 PR #40 合併後 main
     * ccd7f43（最後一個 v16 版，AQ 批才升 v17）；不可用移動中的
     * 分支，本批合併後 main 將指向 v17。
     */
    private static String loadV16SchemaSql() throws Exception {
        Path repoRoot = findRepoRoot();
        ProcessBuilder pb = new ProcessBuilder("git", "-C", repoRoot.toString(),
                "show", "ccd7f43ec3d04b940615d97fd50274e8cbe199ba:src/main/resources/sql/schema.sql");
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exit = proc.waitFor();
        assertEquals(0, exit, "git show ccd7f43 schema.sql 應成功（repo=" + repoRoot + "），輸出：" + output);
        assertFalse(output.isBlank(), "v16 schema.sql 不可為空");
        assertTrue(output.contains("合約資產"),
                "ccd7f43 的 schema.sql 應為 v16（含合約資產科目）");
        assertFalse(output.contains("LEDGER"),
                "ccd7f43 的 schema.sql 應為 v16（無 LEDGER 批次類型）");
        return output;
    }

    /** 自目前工作目錄向上尋找含有 src/main/resources/sql/schema.sql 的倉庫根目錄（同 MigrationV16Test）。 */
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

    private static String queryString(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }
}
