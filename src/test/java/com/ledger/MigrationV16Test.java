package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AuditDao;
import com.ledger.dao.RegulationVersionDao;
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
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Schema v16（v15 → v16，R 批法規批）遷移測試。
 *
 * <p>商業會計處理準則 2026-07-03 修正（經濟部經商字第11568001020號令，
 * 修正第 15、25、26、33～35、45 條，2028-01-01 施行，得自願自 2026
 * 會計年度提前適用；全國法規資料庫 pcode=J0080010）：新增科目 1125
 * 合約資產／2135 合約負債（科目表 68 → 70 筆），法規版本登記處理準則
 * v2（結構化前綴 AMENDMENT＋官方來源）。</p>
 *
 * <p>v15 基準庫以 {@code git show fbdf00fc6b068374f2b08f7fb5fe8d51db0ba075:src/main/resources/sql/schema.sql}
 * 取得 v15 版 schema.sql 建出（非工作目錄的 v16 版），寫入樣本後以
 * {@code DbManager.switchDatabase} 觸發遷移，再斷言版本 17（經 v16，AQ 批）、兩科目
 * 存在且屬性正確、法規 v2 列內容、v1 列舊敘述不改寫、遷移稽核與
 * 冪等。基準釘選最後一個 v15 版 main 提交 fbdf00f，不可取
 * origin/main——現行已是 v17（AQ 批）。</p>
 */
@TestMethodOrder(MethodOrderer.DisplayName.class)
public class MigrationV16Test {

    private static final String UPGRADE_DB_PATH = "data/test_migration_v16.db";
    private static final String FRESH_DB_PATH = "data/test_migration_v16_fresh.db";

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
    @DisplayName("v16-01: v15 資料庫升級至 v17（經 v16），合約資產／負債科目與法規 v2 登記生效，v1 列不改寫")
    void v15DatabaseUpgradesToV16() throws Exception {
        buildV15Database(Paths.get(UPGRADE_DB_PATH).toAbsolutePath().normalize());

        DbManager.switchDatabase(UPGRADE_DB_PATH);
        try (Connection conn = DbManager.get()) {
            assertEquals(17, DbManager.getSchemaVersion(conn), "升級後版本應為 17（AQ 批）");
            assertEquals(DbManager.CURRENT_SCHEMA_VERSION, DbManager.getSchemaVersion(conn));

            // 科目表 68 → 70，兩新科目屬性正確、皆末級啟用、流動分類、不掛 parent
            assertEquals(70, count(conn, "SELECT COUNT(*) FROM accounts"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM accounts WHERE code = '1125' "
                    + "AND name = '合約資產' AND type = 'ASSET' AND normal_side = 'DEBIT' "
                    + "AND is_leaf = 1 AND enabled = 1 AND classification = 'CURRENT' "
                    + "AND parent_id IS NULL"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM accounts WHERE code = '2135' "
                    + "AND name = '合約負債' AND type = 'LIABILITY' AND normal_side = 'CREDIT' "
                    + "AND is_leaf = 1 AND enabled = 1 AND classification = 'CURRENT' "
                    + "AND parent_id IS NULL"));
            // 2130 預收款項名稱不改（口徑縮小僅文件註記）
            assertEquals("預收款項", queryString(conn,
                    "SELECT name FROM accounts WHERE code = '2130'"));

            // 法規登記：v1 四筆保留、處理準則另有 v2；v1 舊敘述不改寫
            assertEquals(5, count(conn, "SELECT COUNT(*) FROM regulation_versions"));
            assertEquals(4, count(conn, "SELECT COUNT(*) FROM regulation_versions WHERE version = 'v1'"));
            String v1Note = queryString(conn, "SELECT transition_note FROM regulation_versions "
                    + "WHERE regulation_name = '商業會計處理準則' AND version = 'v1'");
            assertTrue(v1Note != null && v1Note.contains("待取得官方公告本文後再登記"),
                    "既有帳套 v1 列舊敘述保留為歷史、不改寫");

            // 遷移稽核與雜湊鏈
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM schema_migrations WHERE version = 17"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM audit_log WHERE action = 'SCHEMA_MIGRATE' "
                    + "AND target = 'schema' AND record_id = 17 AND old_data = 'v15' AND new_data = 'v17'"));
            AuditDao.ChainVerification verification = new AuditDao().verifyAuditChain(conn);
            assertTrue(verification.valid(), "審計雜湊鏈應有效，問題：" + verification.problems());
            assertEquals(0, count(conn, "SELECT COUNT(*) FROM pragma_foreign_key_check"));
        }

        // v2 登記內容經 DAO 解析：結構化欄位與自由文字
        var current = new RegulationVersionDao().findCurrent("商業會計處理準則").orElseThrow();
        assertEquals("v2", current.version(),
                "currentVersion 取生效日最晚者，v2 登記後即為現行標籤（2028 施行前亦同）");
        assertEquals(LocalDate.of(2028, 1, 1), current.effectiveDate());
        assertEquals(2026, current.applicableYear());
        assertEquals("v2", current.policyVersion());
        assertTrue(current.structuredTransition());
        assertEquals(RegulationVersionDao.RegulationChangeType.AMENDMENT, current.changeType());
        assertEquals("經濟部經商字第11568001020號令；全國法規資料庫 pcode=J0080010",
                current.sourceReference());
        assertTrue(current.transitionNoteText().contains("第15、25、26、33～35、45條"));
        assertTrue(current.transitionNoteText().contains("合約資產"));
        assertTrue(current.transitionNoteText().contains("合約負債"));
        assertTrue(current.transitionNoteText().contains("不驅動程式邏輯"));
    }

    @Test
    @DisplayName("v16-02: 重複執行 v16 遷移冪等，科目與法規列不重複、不產生重複稽核列")
    void migrationIsIdempotent() throws Exception {
        buildV15Database(Paths.get(UPGRADE_DB_PATH).toAbsolutePath().normalize());

        DbManager.switchDatabase(UPGRADE_DB_PATH);
        try (Connection conn = DbManager.get()) {
            assertEquals(17, DbManager.getSchemaVersion(conn));
            DbManager.migrateToV16(conn);
            DbManager.migrateToV16(conn);
            assertEquals(70, count(conn, "SELECT COUNT(*) FROM accounts"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM accounts WHERE code = '1125'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM accounts WHERE code = '2135'"));
            assertEquals(5, count(conn, "SELECT COUNT(*) FROM regulation_versions"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM regulation_versions "
                    + "WHERE regulation_name = '商業會計處理準則' AND version = 'v2'"));
        }

        DbManager.closeCurrent();
        DbManager.switchDatabase(UPGRADE_DB_PATH);
        try (Connection conn = DbManager.get()) {
            assertEquals(17, DbManager.getSchemaVersion(conn));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM schema_migrations WHERE version = 17"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM audit_log "
                    + "WHERE action = 'SCHEMA_MIGRATE' AND record_id = 17"));
            assertEquals(70, count(conn, "SELECT COUNT(*) FROM accounts"));
        }
    }

    @Test
    @DisplayName("v16-03: 全新資料庫直接就是完整 v17（v16 科目／法規齊全，70 科目、法規 v2、v1 種子敘述為已登記事實）")
    void freshDatabaseIsCompleteV16() throws Exception {
        DbManager.switchDatabase(FRESH_DB_PATH);
        try (Connection conn = DbManager.get()) {
            assertEquals(17, DbManager.getSchemaVersion(conn), "新鮮庫版本應直接為 17（AQ 批）");
            assertEquals(70, count(conn, "SELECT COUNT(*) FROM accounts"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM accounts WHERE code = '1125' "
                    + "AND name = '合約資產' AND classification = 'CURRENT'"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM accounts WHERE code = '2135' "
                    + "AND name = '合約負債' AND classification = 'CURRENT'"));
            assertEquals(5, count(conn, "SELECT COUNT(*) FROM regulation_versions"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM regulation_versions "
                    + "WHERE regulation_name = '商業會計處理準則' AND version = 'v2' "
                    + "AND effective_date = '2028-01-01' AND applicable_year = 2026"));
            String v1Note = queryString(conn, "SELECT transition_note FROM regulation_versions "
                    + "WHERE regulation_name = '商業會計處理準則' AND version = 'v1'");
            assertTrue(v1Note != null && v1Note.contains("已依官方本文登記為該準則 v2"),
                    "新鮮庫 v1 種子敘述更新為已登記 v2 之事實");
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM schema_migrations WHERE version = 17"));
            assertEquals(1, count(conn, "SELECT COUNT(*) FROM audit_log WHERE action = 'SCHEMA_MIGRATE' "
                    + "AND target = 'schema' AND record_id = 17 AND old_data = 'v0' AND new_data = 'v17'"));
        }
    }

    // ---------- v15 基準庫建立 ----------

    /** 以 git show 取得釘選提交 fbdf00f（最後一個 v15 版 main）的 schema.sql 建出 v15 資料庫。 */
    private static void buildV15Database(Path dbPath) throws Exception {
        deleteDbFiles(dbPath.toString());
        Files.createDirectories(dbPath.getParent());
        List<String> statements = splitSqlStatements(loadV15SchemaSql());
        assertFalse(statements.isEmpty(), "v15 schema.sql 切分後不可為空");

        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
             Statement st = raw.createStatement()) {
            for (String sql : statements) {
                st.execute(sql);
            }
            st.execute("INSERT INTO system_meta (meta_key, meta_value) VALUES ('schema_version', '15') "
                    + "ON CONFLICT(meta_key) DO UPDATE SET meta_value = excluded.meta_value");
            st.execute("PRAGMA user_version = 15;");
        }
        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
             Statement st = raw.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM accounts")) {
                assertTrue(rs.next());
                assertEquals(68, rs.getInt(1), "v15 基準庫科目應為 68 筆");
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM accounts WHERE code IN ('1125', '2135')")) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1), "v15 基準庫不可含有合約資產／負債科目");
            }
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM regulation_versions")) {
                assertTrue(rs.next());
                assertEquals(4, rs.getInt(1), "v15 基準庫法規登記應為 v1 四筆");
            }
        }
    }

    /**
     * 執行 {@code git show fbdf00fc6b068374f2b08f7fb5fe8d51db0ba075:src/main/resources/sql/schema.sql}
     * 取得 v15 版 schema。基準提交釘選為 fbdf00f（PR #23 合併後的 main，
     * 最後一個 v15 版）；不可用 origin/main，因為本批合併後它將指向 v16。
     */
    private static String loadV15SchemaSql() throws Exception {
        Path repoRoot = findRepoRoot();
        ProcessBuilder pb = new ProcessBuilder("git", "-C", repoRoot.toString(),
                "show", "fbdf00fc6b068374f2b08f7fb5fe8d51db0ba075:src/main/resources/sql/schema.sql");
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exit = proc.waitFor();
        assertEquals(0, exit, "git show fbdf00f schema.sql 應成功（repo=" + repoRoot + "），輸出：" + output);
        assertFalse(output.isBlank(), "v15 schema.sql 不可為空");
        assertTrue(output.contains("report_note_fields"),
                "fbdf00f 的 schema.sql 應為 v15（含 report_note_fields 表）");
        assertFalse(output.contains("合約資產"),
                "fbdf00f 的 schema.sql 應為 v15（無合約資產科目）");
        return output;
    }

    /** 自目前工作目錄向上尋找含有 src/main/resources/sql/schema.sql 的倉庫根目錄（同 MigrationV15Test）。 */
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
