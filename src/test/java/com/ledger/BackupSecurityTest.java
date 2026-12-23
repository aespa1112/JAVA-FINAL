package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AccountDao;
import com.ledger.dao.AuditDao;
import com.ledger.dao.FiscalPeriodDao;
import com.ledger.dao.VoucherDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.Account;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.service.BackupService;
import com.ledger.service.VoucherService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P0-04 備份安全測試（schema v9）。
 *
 * <p>覆蓋：加密備份往返（備份→還原→資料一致）、舊未加密備份仍可還原
 * （標示未加密）、checksum 不符拒絕還原、異地複製＋驗證、復原演練紀錄寫入、
 * 備份／還原紀錄表寫入、CHECKER-only 權限。既有測試未刪除、未弱化。</p>
 *
 * <p>每測試以獨立 keystore 目錄（{@code ledger.backup.keystore.path}）隔離金鑰，
 * 避免 KEK 快取跨測試共用；測試結束清除 keystore 目錄與系統屬性。</p>
 */
@TestMethodOrder(MethodOrderer.DisplayName.class)
public class BackupSecurityTest {

    private static final String TEST_DB_PATH = "data/test_backup_security.db";

    private Path backupDir;
    private Path offsiteDir;
    private Path keystoreDir;
    private String prevKeystoreProp;

    private VoucherService voucherService;
    private VoucherDao voucherDao;
    private AccountDao accountDao;
    private AuditDao auditDao;
    private BackupService backupService;

    @BeforeEach
    void setUp(TestInfo testInfo) throws Exception {
        String method = testInfo.getTestMethod().map(m -> m.getName()).orElse("unknown")
                .replaceAll("[^A-Za-z0-9_]", "_");
        backupDir = Paths.get("target/test-backup-security", method);
        offsiteDir = Paths.get("target/test-backup-offsite", method);
        keystoreDir = Paths.get("target/test-backup-keystore", method);
        deleteTree(backupDir);
        deleteTree(offsiteDir);
        deleteTree(keystoreDir);
        Files.createDirectories(backupDir);
        Files.createDirectories(offsiteDir);
        Files.createDirectories(keystoreDir);

        prevKeystoreProp = System.getProperty("ledger.backup.keystore.path");
        System.setProperty("ledger.backup.keystore.path",
                keystoreDir.resolve("backup_keys.properties").toAbsolutePath().toString());
        BackupService.clearInMemoryKeyCacheForTest();

        DbManager.closeCurrent();
        deleteDbFiles(TEST_DB_PATH);

        SessionContext.clear();
        System.setProperty("ledger.test", "true");
        SessionContext.enableTestIdentityProvider("Amy");
        DbManager.switchDatabase(TEST_DB_PATH);

        voucherDao = new VoucherDao();
        accountDao = new AccountDao();
        auditDao = new AuditDao();
        voucherService = new VoucherService(voucherDao, new FiscalPeriodDao(), auditDao, accountDao);
        backupService = new BackupService();
    }

    @AfterEach
    void tearDown() {
        SessionContext.clear();
        DbManager.closeCurrent();
        if (prevKeystoreProp == null) {
            System.clearProperty("ledger.backup.keystore.path");
        } else {
            System.setProperty("ledger.backup.keystore.path", prevKeystoreProp);
        }
        BackupService.clearInMemoryKeyCacheForTest();
        try {
            deleteDbFiles(TEST_DB_PATH);
            deleteTree(backupDir);
            deleteTree(offsiteDir);
            deleteTree(keystoreDir);
        } catch (IOException ignored) {
        }
    }

    @Test
    @DisplayName("B01: 加密備份往返（備份→還原→資料一致），紀錄表與審計齊全")
    void encryptedBackupRoundTrip() throws Exception {
        Voucher v = createPostedVoucher("2026-11-05", "備份往返測試", "2500.00");
        assertEquals(1, voucherDao.countAll());

        Path backupFile = backupService.backup(Paths.get(TEST_DB_PATH), backupDir, "Bob");

        // 加密格式：.db.enc、ENC1 檔頭、非 SQLite 明文
        assertTrue(Files.exists(backupFile), "加密備份檔應存在");
        assertTrue(backupFile.getFileName().toString().endsWith(".db.enc"), "加密備份應為 .db.enc");
        assertTrue(BackupService.isEncryptedBackup(backupFile), "應偵測為加密備份");
        // I4 三態：加密檔非 SQLite 明文 → 損壞（NOT_A_DATABASE），非「無法檢查」。
        var encIntegrity = backupService.checkFileIntegrity(backupFile);
        assertEquals(BackupService.FileIntegrityStatus.CORRUPT, encIntegrity.status(),
                "加密檔不可被當作 SQLite 明文開啟");
        assertEquals(BackupService.FileIntegrityReason.NOT_A_DATABASE, encIntegrity.reason());
        assertFalse(encIntegrity.passed());
        byte[] head = Files.readAllBytes(backupFile);
        assertTrue(head.length > 20 && head[0] == 'E' && head[1] == 'N' && head[2] == 'C' && head[3] == '1',
                "檔頭應為 ENC1");

        // sidecar 與 backup_records
        Path sidecar = BackupService.checksumSidecarPath(backupFile);
        assertTrue(Files.exists(sidecar), "應有 .sha256 sidecar");
        String recordedHash;
        try (Connection conn = DbManager.get();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT sha256_hex, encrypted, offsite_verified, offsite_path, file_size_bytes "
                     + "FROM backup_records ORDER BY id DESC LIMIT 1")) {
            assertTrue(rs.next(), "應有一筆 backup_records");
            recordedHash = rs.getString("sha256_hex");
            assertEquals(1, rs.getInt("encrypted"), "新備份應標示加密");
            assertEquals(0, rs.getInt("offsite_verified"), "未設定異地時 offsite_verified=0");
            assertNull(rs.getString("offsite_path"), "未設定異地時 offsite_path 為空");
            assertTrue(rs.getLong("file_size_bytes") > 0, "應記錄檔案大小");
        }
        assertEquals(BackupService.computeSha256Hex(backupFile), recordedHash, "紀錄雜湊應等於檔案實際 SHA-256");
        assertEquals(recordedHash, backupService.readChecksumSidecar(backupFile), "sidecar 雜湊應與紀錄一致");
        assertEquals(1, backupRecordCount(), "備份應寫入一筆 backup_records");

        // 干擾資料後還原，應完全回到備份瞬間
        createDraftVoucher("2026-11-06", "額外干擾資料", "100.00");
        assertEquals(2, voucherDao.countAll());

        backupService.restore(backupFile, Paths.get(TEST_DB_PATH), "Bob");

        assertEquals(1, voucherDao.countAll(), "還原後應完全恢復至備份瞬間");
        Voucher restored = voucherDao.findById(v.id()).orElseThrow();
        assertEquals("POSTED", restored.status());
        assertEquals("備份往返測試", restored.summary());
        assertTrue(auditActionCount("BACKUP") >= 1, "應有 BACKUP 審計");
        assertTrue(auditActionCount("RESTORE") >= 1, "應有 RESTORE 審計");
        assertEquals(0, auditActionCount("RESTORE_LEGACY_PLAINTEXT"), "加密備份還原不應標示為舊明文");
        // 還原寫入的 backup_records 列位於已還原的新庫（備份檔內不含備份當下才寫入的列，
        // 故還原後為 1 筆：還原事件本身）；備份當下 live 庫亦有 1 筆（備份前已在 B01 內斷言過雜湊）。
        assertEquals(1, backupRecordCount(), "還原應寫入一筆 backup_records");
    }

    @Test
    @DisplayName("B02: 舊未加密備份須 CHECKER 明確確認才可還原（F4，未確認拒絕＋稽核警告）")
    void legacyPlaintextBackupStillRestorable() throws Exception {
        Voucher v = createPostedVoucher("2026-11-05", "舊備份相容測試", "1200.00");

        // 以舊版方式產出明文備份（VACUUM INTO，無 sidecar、無紀錄）
        Path legacy = backupDir.resolve("client_legacy_20261105_120000.db");
        try (Connection conn = DbManager.get();
             Statement st = conn.createStatement()) {
            st.execute("PRAGMA wal_checkpoint(TRUNCATE);");
            String p = legacy.toAbsolutePath().toString().replace("'", "''");
            Files.deleteIfExists(legacy);
            st.execute("VACUUM INTO '" + p + "';");
        }
        assertTrue(Files.exists(legacy));
        assertFalse(BackupService.isEncryptedBackup(legacy), "舊備份應偵測為未加密");
        assertFalse(Files.exists(BackupService.checksumSidecarPath(legacy)), "舊備份無 sidecar");

        createDraftVoucher("2026-11-06", "干擾資料", "50.00");
        assertEquals(2, voucherDao.countAll());

        // F4：未明確確認時拒絕還原並寫稽核警告，現行庫不受影響
        IOException denied = assertThrows(IOException.class,
                () -> backupService.restore(legacy, Paths.get(TEST_DB_PATH), "Bob"));
        assertTrue(denied.getMessage().contains("明確確認"), denied.getMessage());
        assertEquals(2, voucherDao.countAll(), "未確認拒絕後現行庫不變");
        assertEquals(1, auditActionCount("RESTORE_PLAINTEXT_DENIED"));

        backupService.restore(legacy, Paths.get(TEST_DB_PATH), "Bob", true);

        assertEquals(1, voucherDao.countAll(), "舊備份還原後應回到備份瞬間");
        assertEquals("POSTED", voucherDao.findById(v.id()).orElseThrow().status());
        assertEquals(1, auditActionCount("RESTORE_LEGACY_PLAINTEXT"),
                "舊未加密備份還原應寫入 RESTORE_LEGACY_PLAINTEXT 審計");
    }

    @Test
    @DisplayName("B03: checksum 不符拒絕還原（檔案竄改與 sidecar 竄改皆拒絕），現行庫不受影響")
    void checksumMismatchRejectsRestore() throws Exception {
        createPostedVoucher("2026-11-05", "校驗測試", "800.00");
        Path backupFile = backupService.backup(Paths.get(TEST_DB_PATH), backupDir, "Bob");

        // 情境一：竄改備份檔內容（密文區翻一個位元組）
        byte[] bytes = Files.readAllBytes(backupFile);
        bytes[100] = (byte) (bytes[100] ^ 0xFF);
        Files.write(backupFile, bytes);

        IOException e1 = assertThrows(IOException.class,
                () -> backupService.restore(backupFile, Paths.get(TEST_DB_PATH), "Bob"));
        assertTrue(e1.getMessage().contains("校驗和"), "應提示校驗和不符：" + e1.getMessage());
        assertEquals(1, voucherDao.countAll(), "拒絕還原後現行庫應不受影響");
        assertTrue(auditActionCount("RESTORE_CHECKSUM_MISMATCH") >= 1, "應寫入 checksum 不符審計");

        // 情境二：備份檔完好、竄改 sidecar 期望雜湊
        Path backupFile2 = backupService.backup(Paths.get(TEST_DB_PATH), backupDir, "Bob");
        Path sidecar2 = BackupService.checksumSidecarPath(backupFile2);
        String tampered = "0".repeat(64) + "  " + backupFile2.getFileName().toString() + System.lineSeparator();
        Files.writeString(sidecar2, tampered);
        IOException e2 = assertThrows(IOException.class,
                () -> backupService.restore(backupFile2, Paths.get(TEST_DB_PATH), "Bob"));
        assertTrue(e2.getMessage().contains("校驗和"), "sidecar 竄改亦應提示校驗和不符：" + e2.getMessage());
        assertEquals(1, voucherDao.countAll(), "拒絕還原後現行庫應不受影響");
    }

    @Test
    @DisplayName("B04: 異地複製＋驗證（SHA-256 比對，紀錄 offsite_verified=1）；非 CHECKER 不可設定")
    void offsiteCopyAndVerification() throws Exception {
        createPostedVoucher("2026-11-05", "異地測試", "3000.00");

        // 非 CHECKER 不可設定異地目錄
        assertThrows(BusinessException.class,
                () -> backupService.setOffsiteDir(offsiteDir.toString(), "Amy"));
        // 異地目錄不得與主備份目錄相同（主備份目錄為工作目錄下的 backup/）
        assertThrows(BusinessException.class,
                () -> backupService.setOffsiteDir(Paths.get("backup").toAbsolutePath().toString(), "Bob"));

        backupService.setOffsiteDir(offsiteDir.toAbsolutePath().toString(), "Bob");
        assertEquals(offsiteDir.toAbsolutePath().toString(), backupService.getOffsiteDir());

        Path backupFile = backupService.backup(Paths.get(TEST_DB_PATH), backupDir, "Bob");

        Path offsiteCopy = offsiteDir.resolve(backupFile.getFileName().toString());
        assertTrue(Files.exists(offsiteCopy), "異地應有一份加密備份複本");
        assertTrue(Files.exists(BackupService.checksumSidecarPath(offsiteCopy)), "異地應同步複製 sidecar");
        assertEquals(BackupService.computeSha256Hex(backupFile), BackupService.computeSha256Hex(offsiteCopy),
                "異地複本 SHA-256 應與主備份一致");
        assertTrue(BackupService.isEncryptedBackup(offsiteCopy), "異地複本應同為加密格式");

        try (Connection conn = DbManager.get();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT offsite_path, offsite_verified FROM backup_records "
                     + "ORDER BY id DESC LIMIT 1")) {
            assertTrue(rs.next());
            assertEquals(offsiteCopy.toAbsolutePath().toString(), rs.getString("offsite_path"));
            assertEquals(1, rs.getInt("offsite_verified"), "異地驗證通過應記 offsite_verified=1");
        }
    }

    @Test
    @DisplayName("B05: 復原演練寫入紀錄（PASS／FAIL），演練不動現行庫；非 CHECKER 不可演練")
    void restoreDrillRecordsResult() throws Exception {
        createPostedVoucher("2026-11-05", "演練測試", "1500.00");
        Path backupFile = backupService.backup(Paths.get(TEST_DB_PATH), backupDir, "Bob");

        assertThrows(BusinessException.class,
                () -> backupService.runRestoreDrill(backupFile, "Amy"));

        BackupService.RestoreDrillResult ok = backupService.runRestoreDrill(backupFile, "Bob");
        assertTrue(ok.passed(), "完好備份演練應通過：" + ok.notes());
        assertNotNull(ok.backupId(), "演練應關聯 backup_records");
        assertEquals(1, voucherDao.countAll(), "演練不得更動現行庫資料");
        assertTrue(ok.notes().contains("integrity_check=ok"), "演練紀錄應含 integrity_check 結果：" + ok.notes());

        try (Connection conn = DbManager.get();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT backup_id, result, notes FROM restore_drill_records "
                     + "ORDER BY id DESC LIMIT 1")) {
            assertTrue(rs.next(), "應有一筆 restore_drill_records");
            assertEquals(ok.backupId().longValue(), rs.getLong("backup_id"));
            assertEquals("PASS", rs.getString("result"));
            assertNotNull(rs.getString("notes"));
        }
        assertTrue(auditActionCount("RESTORE_DRILL") >= 1, "演練應寫入 RESTORE_DRILL 審計");

        // 演練失敗情境：複製備份＋sidecar 後竄改複本內容，演練應 FAIL 並留紀錄
        Path badCopy = backupDir.resolve("drill_bad_copy.db.enc");
        Files.copy(backupFile, badCopy);
        Files.copy(BackupService.checksumSidecarPath(backupFile),
                BackupService.checksumSidecarPath(badCopy));
        byte[] bytes = Files.readAllBytes(badCopy);
        bytes[120] = (byte) (bytes[120] ^ 0x01);
        Files.write(badCopy, bytes);

        BackupService.RestoreDrillResult fail = backupService.runRestoreDrill(badCopy, "Bob");
        assertFalse(fail.passed(), "竄改備份演練應失敗");
        assertTrue(fail.notes().contains("校驗和"), "失敗原因應為校驗和不符：" + fail.notes());
        try (Connection conn = DbManager.get();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT result FROM restore_drill_records ORDER BY id DESC LIMIT 1")) {
            assertTrue(rs.next());
            assertEquals("FAIL", rs.getString("result"), "失敗演練應寫入 FAIL 紀錄");
        }
        assertEquals(1, voucherDao.countAll(), "失敗演練亦不得更動現行庫");
    }

    @Test
    @DisplayName("B06: 備份／還原／演練維持 CHECKER-only（ADMIN、MAKER、AUDITOR 一律拒絕）")
    void backupRestoreDrillCheckerOnly() throws Exception {
        createPostedVoucher("2026-11-05", "權限測試", "500.00");
        Path backupFile = backupService.backup(Paths.get(TEST_DB_PATH), backupDir, "Bob");

        assertThrows(BusinessException.class,
                () -> backupService.backup(Paths.get(TEST_DB_PATH), backupDir, "Admin"));
        assertThrows(BusinessException.class,
                () -> backupService.backup(Paths.get(TEST_DB_PATH), backupDir, "Amy"));
        assertThrows(BusinessException.class,
                () -> backupService.backup(Paths.get(TEST_DB_PATH), backupDir, "Charlie"));
        assertThrows(BusinessException.class,
                () -> backupService.restore(backupFile, Paths.get(TEST_DB_PATH), "Admin"));
        assertThrows(BusinessException.class,
                () -> backupService.restore(backupFile, Paths.get(TEST_DB_PATH), "Charlie"));
        assertThrows(BusinessException.class,
                () -> backupService.runRestoreDrill(backupFile, "Amy"));
        assertThrows(BusinessException.class,
                () -> backupService.setOffsiteDir(offsiteDir.toString(), "Charlie"));
    }

    // ---------- 輔助 ----------

    private Voucher createPostedVoucher(String date, String summary, String amount) throws SQLException {
        Voucher d = createDraftVoucher(date, summary, amount);
        voucherService.post(d.id(), "Bob");
        return voucherDao.findById(d.id()).orElseThrow();
    }

    private Voucher createDraftVoucher(String date, String summary, String amount) throws SQLException {
        var entries = List.of(
                entry("1101", amount, "0"),
                entry("4101", "0", amount));
        return voucherService.createDraft(date, summary, "Amy", entries);
    }

    private VoucherEntry entry(String accountCode, String debitStr, String creditStr) throws SQLException {
        Account acc = accountDao.findByCode(accountCode)
                .orElseThrow(() -> new IllegalArgumentException("Unknown account: " + accountCode));
        return new VoucherEntry(0, acc.id(), "測試分錄",
                new BigDecimal(debitStr), new BigDecimal(creditStr));
    }

    private int auditActionCount(String action) throws SQLException {
        try (Connection conn = DbManager.get();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM audit_log WHERE action = '" + action + "'")) {
            assertTrue(rs.next());
            return rs.getInt(1);
        }
    }

    private int backupRecordCount() throws SQLException {
        try (Connection conn = DbManager.get();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM backup_records")) {
            assertTrue(rs.next());
            return rs.getInt(1);
        }
    }

    private static void deleteDbFiles(String dbPath) throws IOException {
        Files.deleteIfExists(Paths.get(dbPath));
        Files.deleteIfExists(Paths.get(dbPath + "-wal"));
        Files.deleteIfExists(Paths.get(dbPath + "-shm"));
    }

    private static void deleteTree(Path dir) throws IOException {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (var stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(f -> {
                try {
                    Files.deleteIfExists(f);
                } catch (IOException ignored) {
                }
            });
        }
    }

    @Test
    @DisplayName("B07: 金鑰輪替後新備份可還原、舊備份仍可還原，非 CHECKER 不可輪替")
    void keyRotationKeepsOldBackupsRestorable() throws Exception {
        createPostedVoucher("2026-11-05", "輪替前備份", "1000.00");
        String v1 = BackupService.getCurrentBackupKeyVersion();
        Path oldBackup = backupService.backup(Paths.get(TEST_DB_PATH), backupDir, "Bob");

        assertThrows(Exception.class, () -> backupService.rotateBackupKey("Amy"),
                "MAKER 不可輪替金鑰");
        assertThrows(Exception.class, () -> backupService.rotateBackupKey("Admin"),
                "ADMIN 不可輪替金鑰（職責分離）");

        String v2 = backupService.rotateBackupKey("Bob");
        assertNotEquals(v1, v2, "輪替應產生新版本");
        assertEquals(v2, BackupService.getCurrentBackupKeyVersion());
        assertEquals(1, auditActionCount("BACKUP_KEY_ROTATED"));

        createDraftVoucher("2026-11-06", "輪替後資料", "50.00");
        Thread.sleep(1100); // 備份檔名含秒級時間戳，避免與舊備份同名覆寫
        Path newBackup = backupService.backup(Paths.get(TEST_DB_PATH), backupDir, "Bob");
        assertEquals(2, voucherDao.countAll());

        // 舊備份（舊版金鑰）仍可還原
        backupService.restore(oldBackup, Paths.get(TEST_DB_PATH), "Bob");
        assertEquals(1, voucherDao.countAll(), "舊版金鑰備份應仍可還原");

        // 新備份（新版金鑰）可還原
        backupService.restore(newBackup, Paths.get(TEST_DB_PATH), "Bob");
        assertEquals(2, voucherDao.countAll(), "新版金鑰備份應可還原");
    }

    @Test
    @DisplayName("B08: 備份後備份目錄無明文暫存殘留（F5）")
    void noPlaintextTempLeftAfterBackup() throws Exception {
        createPostedVoucher("2026-11-05", "暫存清理測試", "1000.00");
        Path backupFile = backupService.backup(Paths.get(TEST_DB_PATH), backupDir, "Bob");
        assertTrue(Files.exists(backupFile));
        try (var stream = Files.list(backupDir)) {
            List<Path> leftovers = stream
                    .filter(p -> p.getFileName().toString().contains(".plain")
                            || p.getFileName().toString().startsWith(".plain-"))
                    .toList();
            assertTrue(leftovers.isEmpty(), "備份目錄不應殘留明文暫存：" + leftovers);
        }
    }

    @Test
    @DisplayName("B09: 排程設定 CHECKER-only，到期才備份，非 CHECKER 跳過不備份")
    void scheduledBackupDueAndRoleGate() throws Exception {
        createPostedVoucher("2026-11-05", "排程測試", "1000.00");
        java.time.LocalDateTime now = java.time.LocalDateTime.of(2026, 11, 6, 10, 0);

        // AG 批：全新帳套排程預設啟用（間隔 24 小時、保留 14 份）；
        // 既有帳套未設定維持停用，見 BatchAgTest。
        var defaults = backupService.getScheduleSettings();
        assertTrue(defaults.enabled(), "全新帳套排程應預設啟用");
        assertEquals("INTERVAL", defaults.mode());
        assertEquals(24, defaults.intervalHours());
        assertEquals(14, defaults.retentionCount());

        // CHECKER 停用後：不備份（DISABLED 路徑維持原斷言）
        backupService.updateScheduleSettings(false, "INTERVAL", 24, "02:00", 14, "Bob");
        var disabled = backupService.runScheduledBackupIfDue(
                Paths.get(TEST_DB_PATH), backupDir, "Bob", now);
        assertEquals(BackupService.ScheduledBackupStatus.DISABLED, disabled.status());

        // 設定變更 CHECKER-only
        assertThrows(Exception.class, () -> backupService.updateScheduleSettings(
                true, "INTERVAL", 24, "02:00", 14, "Amy"));
        assertThrows(Exception.class, () -> backupService.updateScheduleSettings(
                true, "INTERVAL", 24, "02:00", 14, "Admin"));
        assertThrows(Exception.class, () -> backupService.updateScheduleSettings(
                true, "WEEKLY", 24, "02:00", 14, "Bob"));
        backupService.updateScheduleSettings(true, "INTERVAL", 24, "02:00", 14, "Bob");
        // AG 批 fixture：上方先停用一次，本次啟用為第二次設定寫入
        assertEquals(2, auditActionCount("BACKUP_SCHEDULE_SET"));

        // 非 CHECKER 登入：跳過、不備份（不繞過 session／職責分離）
        var skipped = backupService.runScheduledBackupIfDue(
                Paths.get(TEST_DB_PATH), backupDir, "Amy", now);
        assertEquals(BackupService.ScheduledBackupStatus.SKIPPED_NOT_CHECKER, skipped.status());
        try (var stream = Files.list(backupDir)) {
            assertEquals(0, stream.filter(p -> p.toString().endsWith(".db.enc")).count());
        }

        // CHECKER 到期（從未執行）：備份成功＋稽核
        var success = backupService.runScheduledBackupIfDue(
                Paths.get(TEST_DB_PATH), backupDir, "Bob", now);
        assertEquals(BackupService.ScheduledBackupStatus.SUCCESS, success.status());
        assertTrue(Files.exists(success.backupFile()));
        assertEquals(1, auditActionCount("BACKUP_SCHEDULED"));

        // 未到期（24 小時內）：不重複備份
        var notDue = backupService.runScheduledBackupIfDue(
                Paths.get(TEST_DB_PATH), backupDir, "Bob", now.plusHours(1));
        assertEquals(BackupService.ScheduledBackupStatus.NOT_DUE, notDue.status());

        // DAILY 模式到期判斷
        backupService.updateScheduleSettings(true, "DAILY", 24, "09:00", 14, "Bob");
        var dailyDue = backupService.runScheduledBackupIfDue(
                Paths.get(TEST_DB_PATH), backupDir, "Bob",
                java.time.LocalDateTime.of(2026, 11, 7, 9, 30));
        assertEquals(BackupService.ScheduledBackupStatus.SUCCESS, dailyDue.status());
        var dailyNotDue = backupService.runScheduledBackupIfDue(
                Paths.get(TEST_DB_PATH), backupDir, "Bob",
                java.time.LocalDateTime.of(2026, 11, 7, 10, 0));
        assertEquals(BackupService.ScheduledBackupStatus.NOT_DUE, dailyNotDue.status());
    }

    @Test
    @DisplayName("B10: 修剪只刪有紀錄舊備份、保留最新 N 份與最後一份，未知檔案不刪")
    void pruneKeepsNewestAndUnknownFiles() throws Exception {
        createPostedVoucher("2026-11-05", "修剪測試", "1000.00");
        Path unknown = backupDir.resolve("unknown_keep.db.enc");
        Files.writeString(unknown, "not a system backup");
        Path first = backupService.backup(Paths.get(TEST_DB_PATH), backupDir, "Bob");
        Thread.sleep(1100);
        Path second = backupService.backup(Paths.get(TEST_DB_PATH), backupDir, "Bob");
        Thread.sleep(1100);
        Path third = backupService.backup(Paths.get(TEST_DB_PATH), backupDir, "Bob");

        int pruned = backupService.pruneOldBackups(backupDir, 2, "Bob");
        assertEquals(1, pruned, "保留 2 份應修剪最舊 1 份");
        assertFalse(Files.exists(first), "最舊備份應被修剪");
        assertFalse(Files.exists(BackupService.checksumSidecarPath(first)), "sidecar 一併刪除");
        assertTrue(Files.exists(second) && Files.exists(third), "最新 2 份保留");
        assertTrue(Files.exists(unknown), "未知檔案不刪");
        assertEquals(1, auditActionCount("BACKUP_PRUNED"));

        // 保留 1 份：永遠保留最後一份成功備份
        assertEquals(1, backupService.pruneOldBackups(backupDir, 1, "Bob"));
        assertTrue(Files.exists(third), "最後一份成功備份永遠保留");
        assertEquals(0, backupService.pruneOldBackups(backupDir, 1, "Bob"));
        assertTrue(Files.exists(third));
    }

    @Test
    @DisplayName("B11: 排程失敗寫稽核並保存提示，確認後清除")
    void scheduledFailureNoticeLifecycle() throws Exception {
        createPostedVoucher("2026-11-05", "排程失敗測試", "1000.00");
        backupService.updateScheduleSettings(true, "INTERVAL", 1, "02:00", 14, "Bob");
        // 備份來源不存在 → 排程備份失敗
        var failed = backupService.runScheduledBackupIfDue(
                Paths.get("data/no_such_db_for_schedule.db"), backupDir, "Bob",
                java.time.LocalDateTime.of(2026, 11, 6, 10, 0));
        assertEquals(BackupService.ScheduledBackupStatus.FAILED, failed.status());
        assertEquals(1, auditActionCount("BACKUP_SCHEDULED_FAILED"));
        assertNotNull(backupService.pendingScheduleFailure(), "失敗應保存供下次登入提示");

        assertThrows(Exception.class, () -> backupService.acknowledgeScheduleFailure("Amy"));
        backupService.acknowledgeScheduleFailure("Bob");
        assertNull(backupService.pendingScheduleFailure(), "確認後清除提示");
    }

    @Test
    @DisplayName("B12: 完整性檢查三態可分辨（通過／損壞／無法檢查附原因，I4）")
    void fileIntegrityTriStateClassification() throws Exception {
        createPostedVoucher("2026-11-05", "三態分類測試", "1000.00");

        // 正常檔案 → 通過。
        var ok = backupService.checkFileIntegrity(Paths.get(TEST_DB_PATH));
        assertEquals(BackupService.FileIntegrityStatus.PASSED, ok.status());
        assertEquals(BackupService.FileIntegrityReason.NONE, ok.reason());
        assertTrue(ok.passed());

        // 損壞檔案（非 SQLite 內容）→ 損壞，不是無法檢查。
        Path garbage = backupDir.resolve("garbage.db");
        byte[] junk = new byte[4096];
        for (int i = 0; i < junk.length; i++) {
            junk[i] = (byte) (i * 31 + 7);
        }
        Files.write(garbage, junk);
        var corrupt = backupService.checkFileIntegrity(garbage);
        assertEquals(BackupService.FileIntegrityStatus.CORRUPT, corrupt.status());
        assertEquals(BackupService.FileIntegrityReason.NOT_A_DATABASE, corrupt.reason());
        assertFalse(corrupt.passed());

        // 路徑拒絕（系統庫目錄下）→ 無法檢查，原因與損壞可分辨。
        Path systemProbe = Paths.get("data/system/i4_path_reject_probe.db");
        Files.createDirectories(systemProbe.getParent());
        Files.copy(Paths.get(TEST_DB_PATH), systemProbe,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        try {
            var rejected = backupService.checkFileIntegrity(systemProbe);
            assertEquals(BackupService.FileIntegrityStatus.UNABLE_TO_CHECK, rejected.status());
            assertEquals(BackupService.FileIntegrityReason.PATH_REJECTED, rejected.reason());
            assertFalse(rejected.passed(), "無法檢查絕不誤報通過");
        } finally {
            Files.deleteIfExists(systemProbe);
        }

        // 檔案不存在 → 無法檢查（FILE_NOT_FOUND），且不建立檔案。
        Path missing = backupDir.resolve("no_such_backup.db");
        var notFound = backupService.checkFileIntegrity(missing);
        assertEquals(BackupService.FileIntegrityStatus.UNABLE_TO_CHECK, notFound.status());
        assertEquals(BackupService.FileIntegrityReason.FILE_NOT_FOUND, notFound.reason());
        assertFalse(notFound.passed());
        assertFalse(Files.exists(missing), "完整性檢查不得建立檔案");
    }

    @Test
    @DisplayName("B13: 租賃上限滿時完整性檢查回無法檢查（系統忙），還原仍拒絕且訊息不誤報損壞（I4）")
    void leaseCapacityFullRestoreStillRejectedAsUnableToCheck() throws Exception {
        createPostedVoucher("2026-11-05", "租賃滿還原測試", "1000.00");

        // 舊明文備份（無 sidecar、無紀錄），還原路徑依賴完整性檢查放行。
        // 檔名與目標庫同基底：租賃滿時 client_id 讀取退回檔名推導，
        // 仍須通過身分比對、走到完整性檢查才被拒（本測試標的）。
        Path legacy = backupDir.resolve("test_backup_security_20261105_120000.db");
        try (Connection conn = DbManager.get();
             Statement st = conn.createStatement()) {
            st.execute("PRAGMA wal_checkpoint(TRUNCATE);");
            String p = legacy.toAbsolutePath().toString().replace("'", "''");
            Files.deleteIfExists(legacy);
            st.execute("VACUUM INTO '" + p + "';");
        }
        createDraftVoucher("2026-11-06", "干擾資料", "50.00");
        assertEquals(2, voucherDao.countAll());

        // 租賃上限壓到 0：任何新租賃（含 BACKUP 輔助租賃）皆被拒絕。
        DbManager.maxLeasesOverrideForTest = 0;
        try {
            var busy = backupService.checkFileIntegrity(legacy);
            assertEquals(BackupService.FileIntegrityStatus.UNABLE_TO_CHECK, busy.status(),
                    "租賃上限滿應回無法檢查，而非損壞");
            assertEquals(BackupService.FileIntegrityReason.LEASE_CAPACITY_EXCEEDED, busy.reason());
            assertFalse(busy.passed(), "無法檢查絕不誤報通過");

            // 依賴檢查放行的還原路徑在無法檢查時維持拒絕（fail-safe），
            // 訊息明示無法檢查／系統忙，不誤報檔案損壞。
            IOException denied = assertThrows(IOException.class,
                    () -> backupService.restore(legacy, Paths.get(TEST_DB_PATH), "Bob", true));
            assertTrue(denied.getMessage().contains("無法進行完整性檢查"), denied.getMessage());
            assertTrue(denied.getMessage().contains("上限"), denied.getMessage());
            assertFalse(denied.getMessage().contains("檔案損壞"), denied.getMessage());
        } finally {
            DbManager.maxLeasesOverrideForTest = null;
        }

        // 排除系統忙後同一檔案檢查通過、還原成功——證明先前是忙、不是壞。
        assertEquals(2, voucherDao.countAll(), "無法檢查拒絕後現行庫不變");
        assertTrue(backupService.checkFileIntegrity(legacy).passed());
        backupService.restore(legacy, Paths.get(TEST_DB_PATH), "Bob", true);
        assertEquals(1, voucherDao.countAll(), "系統忙排除後還原應成功");
    }

    @Test
    @DisplayName("B14: 還原成功後明文安全快照保留最近 3 份（M3：逾此覆寫刪除＋審計；其他檔案與符號連結不刪）")
    void safetySnapshotRetentionAfterRestore() throws Exception {
        assertEquals(3, BackupService.SAFETY_PRE_RESTORE_RETENTION_COUNT);
        createPostedVoucher("2026-11-05", "快照保留測試", "1000.00");
        Path backupFile = backupService.backup(Paths.get(TEST_DB_PATH), backupDir, "Bob");

        // 預置 5 份舊安全快照（檔名時間戳遞增）＋不符合模式的檔案
        List<Path> oldSnapshots = new java.util.ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            Path snap = backupDir.resolve("safety_pre_restore_" + (1_000_000_000_000L + i * 1000L) + ".db");
            Files.writeString(snap, "old plaintext snapshot " + i);
            oldSnapshots.add(snap);
        }
        Path otherFile = backupDir.resolve("keep_me.db");
        Files.writeString(otherFile, "not a safety snapshot");
        Path lookalike = backupDir.resolve("safety_pre_restore_abc.db");
        Files.writeString(lookalike, "timestamp not numeric");
        Path dirLookalike = backupDir.resolve("safety_pre_restore_9999999999999.db");
        Files.createDirectories(dirLookalike);
        // 符號連結（檔名符合模式、時間戳最舊）：不跟隨、不刪連結與目標
        Path linkTarget = backupDir.resolve("link_target.db");
        Files.writeString(linkTarget, "link target must survive");
        Path link = backupDir.resolve("safety_pre_restore_1.db");
        boolean linkCreated = true;
        try {
            Files.createSymbolicLink(link, linkTarget);
        } catch (IOException | UnsupportedOperationException e) {
            linkCreated = false; // 平台不支援符號連結時略過連結斷言
        }

        createDraftVoucher("2026-11-06", "干擾資料", "50.00");
        backupService.restore(backupFile, Paths.get(TEST_DB_PATH), "Bob");
        assertEquals(1, voucherDao.countAll(), "還原本身應成功");

        // 保留最近 3 份一般檔案快照：本次還原新快照＋最舊中最新 2 份；
        // 其餘 3 份舊快照已刪除
        assertFalse(Files.exists(oldSnapshots.get(0)), "最舊快照應被清理");
        assertFalse(Files.exists(oldSnapshots.get(1)), "次舊快照應被清理");
        assertFalse(Files.exists(oldSnapshots.get(2)), "第三舊快照應被清理");
        assertTrue(Files.exists(oldSnapshots.get(3)), "保留範圍內快照不刪");
        assertTrue(Files.exists(oldSnapshots.get(4)), "保留範圍內快照不刪");
        try (var stream = Files.list(backupDir)) {
            long regularSnapshots = stream
                    .filter(f -> f.getFileName().toString()
                            .matches("safety_pre_restore_\\d+\\.db"))
                    .filter(f -> Files.isRegularFile(f, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                    .count();
            assertEquals(3, regularSnapshots, "一般檔案安全快照應只剩最近 3 份（含本次）");
        }
        // 不符合模式／目錄／符號連結目標皆不刪
        assertTrue(Files.exists(otherFile), "其他檔案不刪");
        assertTrue(Files.exists(lookalike), "時間戳非數字者不符合模式，不刪");
        assertTrue(Files.isDirectory(dirLookalike), "目錄不刪");
        if (linkCreated) {
            assertTrue(Files.isSymbolicLink(link), "符號連結本身不刪");
            assertEquals("link target must survive", Files.readString(linkTarget),
                    "符號連結目標不跟隨刪除");
        }
        // 清理審計寫入還原後新庫
        assertEquals(1, auditActionCount("SAFETY_SNAPSHOT_PRUNED"));
        assertEquals(0, auditActionCount("SAFETY_SNAPSHOT_PRUNE_FAILED"));

        // 再次還原：快照數仍維持 3（新快照加入、最舊一份被清理），不累積
        backupService.restore(backupFile, Paths.get(TEST_DB_PATH), "Bob");
        try (var stream = Files.list(backupDir)) {
            long regularSnapshots = stream
                    .filter(f -> f.getFileName().toString()
                            .matches("safety_pre_restore_\\d+\\.db"))
                    .filter(f -> Files.isRegularFile(f, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                    .count();
            assertEquals(3, regularSnapshots, "再次還原後仍只保留最近 3 份");
        }
        assertFalse(Files.exists(oldSnapshots.get(3)), "第二次清理應刪當時最舊一份");
        assertTrue(Files.exists(oldSnapshots.get(4)));
    }

    @Test
    @DisplayName("B15: 復原演練業務內容檢查（N3：借貸平衡＋審計雜湊鏈＋筆數入 notes；竄改備份 FAIL 不拋例外）")
    void restoreDrillBusinessCheck() throws Exception {
        Voucher posted = createPostedVoucher("2026-11-05", "演練業務檢查測試", "1500.00");
        Path backupFile = backupService.backup(Paths.get(TEST_DB_PATH), backupDir, "Bob");

        // 完好備份：notes 含傳票／已過帳／分錄筆數與業務檢查結果
        BackupService.RestoreDrillResult ok = backupService.runRestoreDrill(backupFile, "Bob");
        assertTrue(ok.passed(), "完好備份演練應通過：" + ok.notes());
        assertTrue(ok.notes().contains("vouchers=1"), ok.notes());
        assertTrue(ok.notes().contains("posted_vouchers=1"), ok.notes());
        assertTrue(ok.notes().contains("entries=2"), ok.notes());
        assertTrue(ok.notes().contains("posted_balance=ok"), ok.notes());
        assertTrue(ok.notes().contains("audit_chain=ok"), ok.notes());
        assertTrue(ok.notes().contains("business_check=ok"), ok.notes());

        // 竄改明文備份副本：移除保護觸發器後改已過帳分錄金額（借貸不平衡）
        // 與審計內容（雜湊鏈損壞），模擬備份內容遭竄改
        Path tampered = backupDir.resolve("client_tampered_20261105_120000.db");
        try (Connection conn = DbManager.get();
             Statement st = conn.createStatement()) {
            st.execute("PRAGMA wal_checkpoint(TRUNCATE);");
            String path = tampered.toAbsolutePath().toString().replace("'", "''");
            Files.deleteIfExists(tampered);
            st.execute("VACUUM INTO '" + path + "';");
        }
        try (Connection raw = java.sql.DriverManager.getConnection(
                     "jdbc:sqlite:" + tampered.toAbsolutePath());
             Statement st = raw.createStatement()) {
            st.execute("DROP TRIGGER IF EXISTS trg_entry_no_update_on_posted");
            st.execute("DROP TRIGGER IF EXISTS trg_audit_immutable_update");
            st.execute("UPDATE voucher_entries SET debit_minor = debit_minor + 100 "
                    + "WHERE voucher_id = " + posted.id() + " AND debit_minor > 0");
            st.execute("UPDATE audit_log SET new_data = 'tampered' "
                    + "WHERE id = (SELECT MAX(id) FROM audit_log)");
        }

        // 演練記 FAIL 並在 notes 指出原因，不拋例外（維持現行回傳慣例）
        BackupService.RestoreDrillResult fail = backupService.runRestoreDrill(tampered, "Bob");
        assertFalse(fail.passed(), "業務內容遭竄改的備份演練應失敗：" + fail.notes());
        assertTrue(fail.notes().contains("business_check=FAIL"), fail.notes());
        assertTrue(fail.notes().contains("posted_balance=FAIL"), fail.notes());
        assertTrue(fail.notes().contains(posted.voucherNo()), fail.notes());
        assertTrue(fail.notes().contains("audit_chain=FAIL"), fail.notes());
        assertTrue(fail.notes().contains("vouchers=1"), fail.notes());
        assertTrue(fail.notes().contains("entries=2"), fail.notes());
        try (Connection conn = DbManager.get();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT result, notes FROM restore_drill_records "
                     + "ORDER BY id DESC LIMIT 1")) {
            assertTrue(rs.next());
            assertEquals("FAIL", rs.getString("result"), "業務檢查失敗應寫入 FAIL 紀錄");
            assertTrue(rs.getString("notes").contains("business_check=FAIL"));
        }
        // 現行帳套不受演練影響：資料與審計鏈完好
        assertEquals(1, voucherDao.countAll(), "演練不得更動現行庫");
        assertTrue(auditDao.verifyAuditChain().valid(), "現行庫審計鏈應完好");
    }
}
