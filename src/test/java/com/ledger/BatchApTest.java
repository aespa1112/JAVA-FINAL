package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AccountDao;
import com.ledger.dao.AuditDao;
import com.ledger.dao.FiscalPeriodDao;
import com.ledger.dao.VoucherDao;
import com.ledger.model.Account;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.service.AttachmentService;
import com.ledger.service.BackupService;
import com.ledger.service.SignatureImageService;
import com.ledger.service.VoucherService;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

/**
 * AP 批：附件／簽名圖檔納入備份。加密容器內改 ZIP bundle
 * （database.db＋manifest.json＋attachments/＋signatures/），
 * 還原驗證 manifest 雜湊與附件／簽名 HMAC，不一致拒絕；
 * 舊純 DB 加密／明文格式相容還原；演練涵蓋圖檔。
 */
public class BatchApTest {

    private static final String TEST_DB_PATH = "data/test_batch_ap.db";
    private static final Path ATTACH_DIR = Paths.get("attachments", "test_batch_ap");

    @TempDir
    Path tempDir;

    private Path backupDir;
    private String prevBackupKeystore;
    private String prevHmacKeystore;
    private VoucherService voucherService;
    private VoucherDao voucherDao;
    private AccountDao accountDao;
    private AttachmentService attachmentService;
    private SignatureImageService signatureService;
    private BackupService backupService;

    @BeforeEach
    void setUp(TestInfo testInfo) throws Exception {
        String method = testInfo.getTestMethod().map(m -> m.getName()).orElse("unknown")
                .replaceAll("[^A-Za-z0-9_]", "_");
        backupDir = tempDir.resolve("backups-" + method);
        Files.createDirectories(backupDir);
        prevBackupKeystore = System.getProperty("ledger.backup.keystore.path");
        System.setProperty("ledger.backup.keystore.path",
                tempDir.resolve("backup_keys.properties").toAbsolutePath().toString());
        BackupService.clearInMemoryKeyCacheForTest();
        prevHmacKeystore = System.getProperty("ledger.hmac.keystore.path");
        System.setProperty("ledger.hmac.keystore.path",
                tempDir.resolve("hmac_keys.properties").toAbsolutePath().toString());

        DbManager.closeCurrent();
        deleteDbFiles(TEST_DB_PATH);
        deleteTree(ATTACH_DIR);
        SessionContext.clear();
        System.setProperty("ledger.test", "true");
        SessionContext.enableTestIdentityProvider("Amy");
        DbManager.switchDatabase(TEST_DB_PATH);

        voucherDao = new VoucherDao();
        accountDao = new AccountDao();
        voucherService = new VoucherService(voucherDao, new FiscalPeriodDao(),
                new AuditDao(), accountDao);
        attachmentService = new AttachmentService();
        signatureService = new SignatureImageService();
        backupService = new BackupService();
    }

    @AfterEach
    void tearDown() throws IOException {
        SessionContext.clear();
        DbManager.closeCurrent();
        restoreProp("ledger.backup.keystore.path", prevBackupKeystore);
        restoreProp("ledger.hmac.keystore.path", prevHmacKeystore);
        BackupService.clearInMemoryKeyCacheForTest();
        deleteDbFiles(TEST_DB_PATH);
        deleteTree(ATTACH_DIR);
    }

    private static void restoreProp(String key, String prev) {
        if (prev == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, prev);
        }
    }

    @Test
    @DisplayName("AP01: 備份含附件+簽名→演練涵蓋圖檔→圖檔遺失/竄改後還原檔案一致")
    void bundleRoundTripAttachmentAndSignature() throws Exception {
        var signature = signatureService.uploadOwnSignature(pngBytes(), "amy.png", "Amy");
        Voucher posted = createPostedVoucher("2026-11-05", "AP bundle 往返", "2500.00");
        Path src = tempDir.resolve("invoice.txt");
        byte[] attachmentBytes = "原始憑證內容 AP01".getBytes(StandardCharsets.UTF_8);
        Files.write(src, attachmentBytes);
        var attachment = attachmentService.addAttachment(posted.id(), src, "AP 附件", "Amy");
        Path attachmentFile = Paths.get(attachment.storedPath());
        Path signatureFile = Paths.get(signature.storedPath());
        byte[] signatureBytes = Files.readAllBytes(signatureFile);
        assertTrue(attachmentService.verifyAttachmentSignature(attachment.id()));

        Path backupFile = backupService.backup(Paths.get(TEST_DB_PATH), backupDir, "Bob");
        assertTrue(BackupService.isEncryptedBackup(backupFile));

        // 演練涵蓋圖檔（manifest＋HMAC 驗證），不安裝、不動現行檔
        var drill = backupService.runRestoreDrill(backupFile, "Bob");
        assertTrue(drill.passed(), drill.notes());
        assertTrue(drill.notes().contains("bundle=" + BackupService.BUNDLE_FORMAT), drill.notes());
        assertTrue(drill.notes().contains("bundle_files=2"), drill.notes());
        assertTrue(drill.notes().contains("bundle_manifest_hmac=ok"), drill.notes());

        // 干擾：附件竄改、簽名刪除、DB 加一張草稿
        Files.writeString(attachmentFile, "竄改後內容", StandardCharsets.UTF_8);
        Files.delete(signatureFile);
        createDraftVoucher("2026-11-06", "干擾草稿", "100.00");
        assertEquals(2, voucherDao.countAll());

        backupService.restore(backupFile, Paths.get(TEST_DB_PATH), "Bob");

        assertEquals(1, voucherDao.countAll(), "還原後 DB 回到備份瞬間");
        assertArrayEquals(attachmentBytes, Files.readAllBytes(attachmentFile),
                "還原後附件檔案一致");
        assertArrayEquals(signatureBytes, Files.readAllBytes(signatureFile),
                "還原後簽名圖檔一致");
        assertTrue(attachmentService.verifyAttachmentSignature(attachment.id()),
                "還原後附件 HMAC 驗證通過");
        assertEquals("VERIFIED", attachmentService.verifyAttachment(attachment.id()).status());
        assertTrue(signatureService.verifyVoucherSignatures(posted.id()).stream()
                .allMatch(v -> v.status() == SignatureImageService.VerificationStatus.VERIFIED
                        || v.status() == SignatureImageService.VerificationStatus.NOT_SET));
    }

    @Test
    @DisplayName("AP02: bundle 圖檔竄改（manifest 不符／manifest 同步竄改）拒絕還原且不動現行庫")
    void tamperedBundleRejected() throws Exception {
        Voucher posted = createPostedVoucher("2026-11-05", "AP 竄改拒絕", "1200.00");
        Path src = tempDir.resolve("receipt.txt");
        Files.writeString(src, "正本內容", StandardCharsets.UTF_8);
        var attachment = attachmentService.addAttachment(posted.id(), src, null, "Amy");
        Path backupFile = backupService.backup(Paths.get(TEST_DB_PATH), backupDir, "Bob");
        createDraftVoucher("2026-11-06", "現行庫標記", "100.00");
        assertEquals(2, voucherDao.countAll());

        // 竄改一：改 ZIP 內附件內容、不改 manifest → manifest 雜湊不符
        Path tampered1 = repackageBundle(backupFile, "tampered1.db.enc", entries -> {
            String key = entries.keySet().stream()
                    .filter(k -> k.startsWith("attachments/")).findFirst().orElseThrow();
            entries.put(key, "竄改內容".getBytes(StandardCharsets.UTF_8));
        });
        IOException ex1 = assertThrows(IOException.class,
                () -> backupService.restore(tampered1, Paths.get(TEST_DB_PATH), "Bob"));
        assertTrue(ex1.getMessage().contains("manifest"), ex1.getMessage());
        assertEquals(2, voucherDao.countAll(), "拒絕還原不得動現行庫");
        assertEquals("正本內容",
                Files.readString(Paths.get(attachment.storedPath()), StandardCharsets.UTF_8),
                "拒絕還原不得動現行圖檔");
        assertTrue(auditActionCount("RESTORE_BUNDLE_MISMATCH") >= 1);

        // 竄改二：同步改 manifest 雜湊 → 與 DB 紀錄 SHA/HMAC 不符仍拒絕
        Path tampered2 = repackageBundle(backupFile, "tampered2.db.enc", entries -> {
            String key = entries.keySet().stream()
                    .filter(k -> k.startsWith("attachments/")).findFirst().orElseThrow();
            byte[] forged = "偽造內容".getBytes(StandardCharsets.UTF_8);
            entries.put(key, forged);
            String manifest = new String(entries.get("manifest.json"), StandardCharsets.UTF_8);
            String forgedSha = AttachmentService.sha256Hex(forged);
            manifest = manifest.replaceAll("\"sha256\": \"[0-9a-f]{64}\", \"size\": \\d+, \"hmacVerified\"",
                    "\"sha256\": \"" + forgedSha + "\", \"size\": " + forged.length
                            + ", \"hmacVerified\"");
            entries.put("manifest.json", manifest.getBytes(StandardCharsets.UTF_8));
        });
        IOException ex2 = assertThrows(IOException.class,
                () -> backupService.restore(tampered2, Paths.get(TEST_DB_PATH), "Bob"));
        assertTrue(ex2.getMessage().contains("資料庫紀錄") || ex2.getMessage().contains("HMAC"),
                ex2.getMessage());
        assertEquals(2, voucherDao.countAll(), "拒絕還原不得動現行庫");

        // 演練對竄改 bundle 記 FAIL 不拋例外
        var drill = backupService.runRestoreDrill(tampered1, "Bob");
        assertFalse(drill.passed(), drill.notes());
    }

    @Test
    @DisplayName("AP03: 舊格式還原（純 DB 加密＋明文確認）相容")
    void legacyFormatsRestorable() throws Exception {
        createPostedVoucher("2026-11-05", "AP 舊格式", "900.00");

        // 舊加密格式：明文 DB 快照直接加密（無 ZIP bundle）
        Path plainSnapshot = tempDir.resolve("legacy_snapshot.db");
        vacuumInto(plainSnapshot);
        Path legacyEnc = backupDir.resolve("test_batch_ap_20261105_120000.db.enc");
        encryptLegacy(plainSnapshot, legacyEnc);
        backupService.writeChecksumSidecar(legacyEnc,
                BackupService.computeSha256Hex(legacyEnc));
        createDraftVoucher("2026-11-06", "干擾", "100.00");
        assertEquals(2, voucherDao.countAll());
        backupService.restore(legacyEnc, Paths.get(TEST_DB_PATH), "Bob");
        assertEquals(1, voucherDao.countAll(), "舊純 DB 加密備份應可還原");
        var drill = backupService.runRestoreDrill(legacyEnc, "Bob");
        assertTrue(drill.passed(), drill.notes());
        assertTrue(drill.notes().contains("bundle=legacy-db-only"), drill.notes());

        // 舊明文格式：CHECKER 明確確認後還原（既有 F4 路徑不變）
        Path legacyPlain = backupDir.resolve("test_batch_ap_20261105_130000.db");
        vacuumInto(legacyPlain);
        createDraftVoucher("2026-11-07", "干擾二", "100.00");
        assertEquals(2, voucherDao.countAll());
        backupService.restore(legacyPlain, Paths.get(TEST_DB_PATH), "Bob", true);
        assertEquals(1, voucherDao.countAll(), "舊明文備份確認後應可還原");
    }

    @Test
    @DisplayName("AP04: 引用圖檔遺失/竄改時備份如實宣告 integrity（不中止銷毀前備份），還原明示異常")
    void backupDeclaresIntegrityIssues() throws Exception {
        Voucher posted = createPostedVoucher("2026-11-05", "AP integrity 宣告", "700.00");
        Path src = tempDir.resolve("gone.txt");
        Files.writeString(src, "將遺失", StandardCharsets.UTF_8);
        var missing = attachmentService.addAttachment(posted.id(), src, null, "Amy");
        Path src2 = tempDir.resolve("tampered.txt");
        Files.writeString(src2, "正本", StandardCharsets.UTF_8);
        var tampered = attachmentService.addAttachment(posted.id(), src2, null, "Amy");
        Files.delete(Paths.get(missing.storedPath()));
        Files.writeString(Paths.get(tampered.storedPath()), "竄改後", StandardCharsets.UTF_8);

        // 備份不中止（銷毀前備份須能為遺失/竄改項目留存），manifest 明示異常
        Path backupFile = backupService.backup(Paths.get(TEST_DB_PATH), backupDir, "Bob");
        var drill = backupService.runRestoreDrill(backupFile, "Bob");
        assertTrue(drill.passed(), drill.notes());
        assertTrue(drill.notes().contains("bundle_files=2"), drill.notes());
        assertTrue(drill.notes().contains("bundle_integrity_issues=2"), drill.notes());

        createDraftVoucher("2026-11-06", "干擾", "100.00");
        backupService.restore(backupFile, Paths.get(TEST_DB_PATH), "Bob");
        assertEquals(1, voucherDao.countAll());
        assertFalse(Files.exists(Paths.get(missing.storedPath())),
                "遺失宣告者還原不安裝檔案");
        assertEquals("FILE_MISSING",
                attachmentService.verifyAttachment(missing.id()).status());
        assertEquals("竄改後",
                Files.readString(Paths.get(tampered.storedPath()), StandardCharsets.UTF_8),
                "竄改狀態如實還原，不假裝完好");
        assertEquals("MISMATCH",
                attachmentService.verifyAttachment(tampered.id()).status(),
                "還原後附件驗證仍呈現 MISMATCH");
    }

    // ---------- helpers ----------

    private interface BundleMutator {
        void mutate(Map<String, byte[]> entries) throws Exception;
    }

    /**
     * 以反射呼叫 BackupService 私有解密／加密，模擬持有金鑰者竄改
     * bundle 內容後重新封裝（checksum sidecar 同步更新，使拒絕原因
     * 純粹來自 manifest／HMAC 驗證）。
     */
    private Path repackageBundle(Path backupFile, String outName, BundleMutator mutator)
            throws Exception {
        Method decrypt = BackupService.class.getDeclaredMethod("decryptBackupToTemp", Path.class);
        decrypt.setAccessible(true);
        Path plainZip = (Path) decrypt.invoke(backupService, backupFile);
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(plainZip))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                entries.put(entry.getName(), zip.readAllBytes());
            }
        } finally {
            Files.deleteIfExists(plainZip);
        }
        assertTrue(entries.containsKey("manifest.json"), "新備份應為 ZIP bundle");
        assertTrue(entries.containsKey("database.db"));
        mutator.mutate(entries);
        Path newZip = tempDir.resolve(outName + ".zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(newZip))) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(e.getKey()));
                zip.write(e.getValue());
                zip.closeEntry();
            }
        }
        Path out = backupDir.resolve(outName);
        encryptLegacy(newZip, out);
        backupService.writeChecksumSidecar(out, BackupService.computeSha256Hex(out));
        return out;
    }

    private void encryptLegacy(Path plain, Path target) throws Exception {
        Method getKey = BackupService.class.getDeclaredMethod("getActiveBackupKey");
        getKey.setAccessible(true);
        Object versionedKey = getKey.invoke(null);
        Method encrypt = BackupService.class.getDeclaredMethod("encryptFile",
                Path.class, Path.class, versionedKey.getClass());
        encrypt.setAccessible(true);
        encrypt.invoke(backupService, plain, target, versionedKey);
    }

    private void vacuumInto(Path target) throws Exception {
        try (Connection conn = DbManager.get(); Statement st = conn.createStatement()) {
            st.execute("PRAGMA wal_checkpoint(TRUNCATE);");
            Files.deleteIfExists(target);
            st.execute("VACUUM INTO '" + target.toAbsolutePath().toString()
                    .replace("'", "''") + "';");
        }
    }

    private static byte[] pngBytes() throws IOException {
        BufferedImage image = new BufferedImage(160, 60, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, 160, 60);
        g.setColor(Color.BLACK);
        g.drawString("Amy", 10, 35);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }

    private Voucher createPostedVoucher(String date, String summary, String amount)
            throws SQLException {
        Voucher draft = createDraftVoucher(date, summary, amount);
        voucherService.post(draft.id(), "Bob");
        return voucherDao.findById(draft.id()).orElseThrow();
    }

    private Voucher createDraftVoucher(String date, String summary, String amount)
            throws SQLException {
        return voucherService.createDraft(date, summary, "Amy", List.of(
                entry("1101", amount, "0"), entry("4101", "0", amount)));
    }

    private VoucherEntry entry(String code, String debit, String credit) throws SQLException {
        Account account = accountDao.findByCode(code)
                .orElseThrow(() -> new IllegalArgumentException("Unknown account: " + code));
        return new VoucherEntry(0, account.id(), "測試分錄",
                new BigDecimal(debit), new BigDecimal(credit));
    }

    private int auditActionCount(String action) throws SQLException {
        try (Connection conn = DbManager.get(); Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT COUNT(*) FROM audit_log WHERE action = '" + action + "'")) {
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
            for (Path p : stream.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }
}
