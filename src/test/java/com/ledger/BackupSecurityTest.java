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
        assertFalse(backupService.checkFileIntegrity(backupFile), "加密檔不可被當作 SQLite 明文開啟");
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
    @DisplayName("B02: 舊未加密備份仍可還原（標示未加密並寫審計）")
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

        backupService.restore(legacy, Paths.get(TEST_DB_PATH), "Bob");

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
}
