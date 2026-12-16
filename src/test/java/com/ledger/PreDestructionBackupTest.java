package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AccountDao;
import com.ledger.dao.AuditDao;
import com.ledger.dao.FiscalPeriodDao;
import com.ledger.dao.VoucherDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.service.AttachmentService;
import com.ledger.service.BackupService;
import com.ledger.service.ClosingService;
import com.ledger.service.DestructionExecutionService;
import com.ledger.service.RetentionPolicyService;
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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * O 批：銷毀前備份保存政策（標記與修剪豁免、90 天到期兩條件
 * 自動清理、CHECKER 填理由提前刪除、證明不可變，不升 schema）。
 *
 * <p>時間條件以清理 API 的判定基準時間參數模擬（正式環境未來
 * 時間不生效、僅測試模式可傳入，比照 todayOverrideForTest 慣例），
 * 不真的等待 90 天。</p>
 */
@TestMethodOrder(MethodOrderer.DisplayName.class)
public class PreDestructionBackupTest {

    private static final String TEST_DB_PATH = "data/test_pre_destruction_backup.db";
    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private Path backupDir;
    private Path offsiteDir;
    private Path keystoreDir;
    private String prevKeystoreProp;

    private VoucherService voucherService;
    private AccountDao accountDao;
    private FiscalPeriodDao periodDao;
    private ClosingService closingService;
    private RetentionPolicyService retentionService;
    private AttachmentService attachmentService;
    private BackupService backupService;
    private DestructionExecutionService destructionService;

    @BeforeEach
    void setUp(TestInfo testInfo) throws Exception {
        String method = testInfo.getTestMethod().map(m -> m.getName()).orElse("unknown")
                .replaceAll("[^A-Za-z0-9_]", "_");
        backupDir = Paths.get("target/test-pre-destruction-backup", method);
        offsiteDir = Paths.get("target/test-pre-destruction-offsite", method);
        keystoreDir = Paths.get("target/test-pre-destruction-keystore", method);
        deleteTree(backupDir);
        deleteTree(offsiteDir);
        deleteTree(keystoreDir);
        deleteTree(Paths.get("attachments", "test_pre_destruction_backup"));
        Files.createDirectories(backupDir);
        Files.createDirectories(offsiteDir);
        Files.createDirectories(keystoreDir);

        prevKeystoreProp = System.getProperty("ledger.backup.keystore.path");
        System.setProperty("ledger.backup.keystore.path",
                keystoreDir.resolve("backup_keys.properties").toAbsolutePath().toString());
        BackupService.clearInMemoryKeyCacheForTest();

        DbManager.closeCurrent();
        deleteDbFiles();

        SessionContext.clear();
        System.setProperty("ledger.test", "true");
        SessionContext.enableTestIdentityProvider("Amy");
        DbManager.switchDatabase(TEST_DB_PATH);

        accountDao = new AccountDao();
        periodDao = new FiscalPeriodDao();
        AuditDao auditDao = new AuditDao();
        voucherService = new VoucherService(new VoucherDao(), periodDao, auditDao, accountDao);
        closingService = new ClosingService(periodDao, auditDao);
        retentionService = new RetentionPolicyService();
        attachmentService = new AttachmentService();
        backupService = new BackupService();
        destructionService = new DestructionExecutionService();
        try (Connection conn = DbManager.get()) {
            retentionService.ensureTables(conn);
            attachmentService.ensureTable(conn);
        }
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
            deleteDbFiles();
            deleteTree(backupDir);
            deleteTree(offsiteDir);
            deleteTree(keystoreDir);
            deleteTree(Paths.get("attachments", "test_pre_destruction_backup"));
        } catch (IOException ignored) {
        }
    }

    private void deleteDbFiles() throws IOException {
        Files.deleteIfExists(Paths.get(TEST_DB_PATH));
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-wal"));
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-shm"));
    }

    private void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var stream = Files.walk(root)) {
            stream.sorted(Comparator.reverseOrder()).forEach(f -> {
                try { Files.deleteIfExists(f); } catch (Exception ignored) {}
            });
        }
    }

    // ---------- helpers ----------

    private VoucherEntry entry(String accountCode, String debitStr, String creditStr)
            throws SQLException {
        var acc = accountDao.findByCode(accountCode)
                .orElseThrow(() -> new IllegalArgumentException("Unknown account: " + accountCode));
        return new VoucherEntry(0, acc.id(), "測試分錄",
                new BigDecimal(debitStr), new BigDecimal(creditStr));
    }

    private record ExecutedFixture(String batchId, Path preBackup, String executedAt,
                                   DestructionExecutionService.DestructionCertificate cert) {}

    /** 2020 年度屆滿銷毀完整執行（Bob 申請、David 核准並執行），回傳執行前備份資訊。 */
    private ExecutedFixture executeDestruction2020() throws Exception {
        Voucher draft = voucherService.createDraft("2020-06-01", "屆滿銷毀測試", "Amy", List.of(
                entry("1101", "1000.00", "0"),
                entry("4101", "0", "1000.00")));
        voucherService.post(draft.id(), "Bob");
        try (Connection conn = DbManager.get()) {
            for (int m = 1; m <= 12; m++) {
                periodDao.getOrCreate(conn, 2020, m);
            }
        }
        for (int m = 1; m <= 12; m++) {
            closingService.closePeriod(2020, m, "Bob");
        }
        retentionService.recordAnnualClosingCompletion(2020, LocalDate.of(2021, 5, 1), "Bob");
        Path src = Files.createTempFile("pre-destruction-test-", ".pdf");
        Files.write(src, "原始憑證內容".getBytes(StandardCharsets.UTF_8));
        try {
            attachmentService.addAttachment(draft.id(), src, null, "Amy");
        } finally {
            Files.deleteIfExists(src);
        }
        var batch = destructionService.requestDestruction(2020, "保存年限屆滿，依規定銷毀", "Bob");
        destructionService.approveDestruction(batch.id(), "David");
        var result = destructionService.executeDestruction(
                batch.id(), "David", Paths.get(DbManager.getCurrentDbPath()), backupDir);
        assertEquals(DestructionExecutionService.STATUS_EXECUTED, result.status());
        var executed = destructionService.getBatch(batch.id());
        var certs = destructionService.listCertificates(batch.id());
        assertEquals(1, certs.size());
        return new ExecutedFixture(batch.id(), result.backupPath(),
                executed.executedAt(), certs.get(0));
    }

    /** 間隔 1.1 秒建立一般備份（備份檔名為秒級時間戳，避免同名覆寫）。 */
    private Path ordinaryBackup() throws Exception {
        Thread.sleep(1100);
        return backupService.backup(Paths.get(TEST_DB_PATH), backupDir, "Bob");
    }

    private BackupService.PreDestructionBackupInfo markerOf(String batchId) {
        return destructionService.listPreDestructionBackups("Bob").stream()
                .filter(i -> i.batchId().equals(batchId))
                .findFirst().orElseThrow(() -> new AssertionError("找不到標記: " + batchId));
    }

    private int countAuditAction(String action) throws SQLException {
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM audit_log WHERE action = ?")) {
            ps.setString(1, action);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private String auditDetail(String action) throws SQLException {
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT new_data FROM audit_log WHERE action = ? ORDER BY id DESC LIMIT 1")) {
            ps.setString(1, action);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private void assertCertificateUnchanged(ExecutedFixture f) {
        var certs = destructionService.listCertificates(f.batchId());
        assertEquals(1, certs.size(), "證明筆數不變");
        var cert = certs.get(0);
        assertEquals(f.cert().hash(), cert.hash(), "證明雜湊不變");
        assertEquals(f.cert().details(), cert.details(), "證明明細不變");
        assertEquals(f.cert().backupPath(), cert.backupPath(), "證明備份路徑參照不變");
        assertEquals(f.cert().backupSha256(), cert.backupSha256(), "證明備份雜湊不變");
        var batch = destructionService.getBatch(f.batchId());
        assertEquals(f.preBackup().toString(), batch.backupPath(),
                "批次備份路徑歷史參照保留不清除");
    }

    // ---------- 測試 ----------

    @Test
    @DisplayName("O01: 銷毀前備份標記批次關聯與執行時間，排程修剪豁免（份數超限不刪、不計入保留份數）")
    void markingAndPruneExemption() throws Exception {
        assertEquals(90, BackupService.PRE_DESTRUCTION_BACKUP_RETENTION_DAYS);
        ExecutedFixture f = executeDestruction2020();
        assertTrue(Files.exists(f.preBackup()));

        var marker = markerOf(f.batchId());
        assertEquals(BackupService.PRE_DESTRUCTION_ACTIVE, marker.status());
        assertEquals(f.executedAt(), marker.executedAt(), "標記含銷毀執行時間");
        assertEquals(f.preBackup().toAbsolutePath().normalize(),
                marker.backupPath().toAbsolutePath().normalize(), "標記含備份路徑");
        assertEquals(f.cert().backupSha256(), marker.sha256Hex(), "標記含備份 SHA-256");

        Path first = ordinaryBackup();
        Path second = ordinaryBackup();
        Path third = ordinaryBackup();

        // 保留 1 份一般備份：一般備份修剪 2 份，標記者豁免且不佔保留名額
        int pruned = backupService.pruneOldBackups(backupDir, 1, "Bob");
        assertEquals(2, pruned, "只修剪一般備份");
        assertTrue(Files.exists(f.preBackup()), "銷毀前備份修剪豁免、份數超限也不刪");
        assertTrue(Files.exists(BackupService.checksumSidecarPath(f.preBackup())),
                "銷毀前備份 sidecar 一併保留");
        assertFalse(Files.exists(first));
        assertFalse(Files.exists(second));
        assertTrue(Files.exists(third), "最新一般備份保留（標記者不計入保留份數）");
        assertEquals(2, countAuditAction("BACKUP_PRUNED"));

        // 再次修剪：無可修剪一般備份，標記者仍在
        assertEquals(0, backupService.pruneOldBackups(backupDir, 1, "Bob"));
        assertTrue(Files.exists(f.preBackup()));
    }

    @Test
    @DisplayName("O02: 到期兩條件缺一不刪（未滿 90 天／無銷毀後備份），皆滿自動清理含 sidecar 與異地副本、寫審計、證明不變")
    void expiryRequiresBothConditions() throws Exception {
        backupService.setOffsiteDir(offsiteDir.toAbsolutePath().toString(), "Bob");
        ExecutedFixture f = executeDestruction2020();
        Path offsiteCopy = offsiteDir.resolve(f.preBackup().getFileName().toString());
        assertTrue(Files.exists(offsiteCopy), "執行前備份應有異地副本");
        LocalDateTime executedAt = LocalDateTime.parse(f.executedAt(), TS);

        // 條件二缺：滿 90 天但尚無銷毀後成功備份 → 不刪
        assertEquals(0, backupService.cleanupExpiredPreDestructionBackups(
                "Bob", executedAt.plusDays(91)), "無銷毀後備份不刪");
        assertTrue(Files.exists(f.preBackup()));

        Path postBackup = ordinaryBackup();
        assertTrue(Files.exists(postBackup), "銷毀後備份已建立");

        // 條件一缺：已有銷毀後備份但未滿 90 天 → 不刪
        assertEquals(0, backupService.cleanupExpiredPreDestructionBackups(
                "Bob", executedAt.plusDays(89)), "未滿 90 天不刪");
        assertTrue(Files.exists(f.preBackup()));
        assertEquals(0, countAuditAction("PRE_DESTRUCTION_BACKUP_EXPIRED_DELETED"));

        // 非 CHECKER 不得觸發清理
        assertThrows(Exception.class, () -> backupService.cleanupExpiredPreDestructionBackups(
                "Amy", executedAt.plusDays(90)));
        assertTrue(Files.exists(f.preBackup()));

        // 兩條件皆滿（恰滿 90 天）：自動清理
        assertEquals(1, backupService.cleanupExpiredPreDestructionBackups(
                "Bob", executedAt.plusDays(90)), "兩條件皆滿自動清理");
        assertFalse(Files.exists(f.preBackup()), "銷毀前備份已刪除");
        assertFalse(Files.exists(BackupService.checksumSidecarPath(f.preBackup())),
                "sidecar 一併刪除");
        assertFalse(Files.exists(offsiteCopy), "異地副本一併刪除");
        assertFalse(Files.exists(BackupService.checksumSidecarPath(offsiteCopy)),
                "異地 sidecar 一併刪除");
        assertTrue(Files.exists(postBackup), "銷毀後備份不受影響");
        assertEquals(1, countAuditAction("PRE_DESTRUCTION_BACKUP_EXPIRED_DELETED"));
        assertTrue(auditDetail("PRE_DESTRUCTION_BACKUP_EXPIRED_DELETED")
                .contains("certificateUnchanged=true"));

        var marker = markerOf(f.batchId());
        assertEquals(BackupService.PRE_DESTRUCTION_DELETED_AUTO, marker.status(),
                "刪除事實記於標記紀錄");
        assertNotNull(marker.deletedAt());
        assertEquals("Bob", marker.deletedBy());
        assertCertificateUnchanged(f);

        // 重複清理冪等：不再刪除、不重複審計
        assertEquals(0, backupService.cleanupExpiredPreDestructionBackups(
                "Bob", executedAt.plusDays(120)));
        assertEquals(1, countAuditAction("PRE_DESTRUCTION_BACKUP_EXPIRED_DELETED"));
    }

    @Test
    @DisplayName("O03: 提前刪除 CHECKER 與理由強制（非 CHECKER 拒、無理由拒），成功刪除寫審計、證明不變")
    void earlyDeletionRequiresCheckerAndReason() throws Exception {
        backupService.setOffsiteDir(offsiteDir.toAbsolutePath().toString(), "Bob");
        ExecutedFixture f = executeDestruction2020();
        Path offsiteCopy = offsiteDir.resolve(f.preBackup().getFileName().toString());
        assertTrue(Files.exists(offsiteCopy));

        // 非 CHECKER（MAKER／ADMIN／AUDITOR）一律拒絕
        assertThrows(Exception.class, () -> destructionService
                .deletePreDestructionBackupsEarly(f.batchId(), "理由", "Amy"));
        assertThrows(Exception.class, () -> destructionService
                .deletePreDestructionBackupsEarly(f.batchId(), "理由", "Admin"));
        assertThrows(Exception.class, () -> destructionService
                .deletePreDestructionBackupsEarly(f.batchId(), "理由", "Charlie"));
        // CHECKER 無理由／空白理由拒絕
        assertThrows(BusinessException.class, () -> destructionService
                .deletePreDestructionBackupsEarly(f.batchId(), null, "Bob"));
        assertThrows(BusinessException.class, () -> destructionService
                .deletePreDestructionBackupsEarly(f.batchId(), "  ", "Bob"));
        // 不存在批次拒絕
        assertThrows(BusinessException.class, () -> destructionService
                .deletePreDestructionBackupsEarly("DST-NOPE", "理由", "Bob"));
        assertTrue(Files.exists(f.preBackup()), "拒絕時備份不刪");
        assertEquals(0, countAuditAction("PRE_DESTRUCTION_BACKUP_EARLY_DELETED"));

        int deleted = destructionService.deletePreDestructionBackupsEarly(
                f.batchId(), "已確認銷毀無誤，提前清理銷毀前備份", "David");
        assertEquals(1, deleted);
        assertFalse(Files.exists(f.preBackup()));
        assertFalse(Files.exists(BackupService.checksumSidecarPath(f.preBackup())));
        assertFalse(Files.exists(offsiteCopy), "異地副本一併刪除");
        assertFalse(Files.exists(BackupService.checksumSidecarPath(offsiteCopy)));
        assertEquals(1, countAuditAction("PRE_DESTRUCTION_BACKUP_EARLY_DELETED"));
        assertTrue(auditDetail("PRE_DESTRUCTION_BACKUP_EARLY_DELETED")
                .contains("已確認銷毀無誤"), "審計含提前刪除理由");

        var marker = markerOf(f.batchId());
        assertEquals(BackupService.PRE_DESTRUCTION_DELETED_EARLY, marker.status());
        assertEquals("David", marker.deletedBy());
        assertEquals("已確認銷毀無誤，提前清理銷毀前備份", marker.deletionReason());
        assertCertificateUnchanged(f);

        // 已刪除後重複提前刪除拒絕
        assertThrows(BusinessException.class, () -> destructionService
                .deletePreDestructionBackupsEarly(f.batchId(), "再刪一次", "Bob"));
    }

    @Test
    @DisplayName("O04: 排程備份成功後觸發到期清理；非 CHECKER 排程跳過不清理（session 規則不破）")
    void scheduledBackupTriggersExpiryCleanup() throws Exception {
        ExecutedFixture f = executeDestruction2020();
        LocalDateTime executedAt = LocalDateTime.parse(f.executedAt(), TS);
        backupService.updateScheduleSettings(true, "INTERVAL", 24, "02:00", 14, "Bob");
        Thread.sleep(1100);

        // 非 CHECKER：排程跳過、不備份、不清理
        var skipped = backupService.runScheduledBackupIfDue(
                Paths.get(TEST_DB_PATH), backupDir, "Amy", executedAt.plusDays(91));
        assertEquals(BackupService.ScheduledBackupStatus.SKIPPED_NOT_CHECKER, skipped.status());
        assertTrue(Files.exists(f.preBackup()), "非 CHECKER 不觸發清理");

        // CHECKER 排程到期：本次排程備份即銷毀後成功備份，清理觸發
        var success = backupService.runScheduledBackupIfDue(
                Paths.get(TEST_DB_PATH), backupDir, "Bob", executedAt.plusDays(91));
        assertEquals(BackupService.ScheduledBackupStatus.SUCCESS, success.status());
        assertTrue(Files.exists(success.backupFile()));
        assertFalse(Files.exists(f.preBackup()), "排程備份後到期清理刪除銷毀前備份");
        assertEquals(1, countAuditAction("PRE_DESTRUCTION_BACKUP_EXPIRED_DELETED"));
        assertEquals(BackupService.PRE_DESTRUCTION_DELETED_AUTO,
                markerOf(f.batchId()).status());
        assertCertificateUnchanged(f);
    }

    @Test
    @DisplayName("O05: O 批前既有批次／證明所指備份（無標記）同受修剪豁免與到期清理（legacy 推導）")
    void legacyPreDestructionBackupProtected() throws Exception {
        ExecutedFixture f = executeDestruction2020();
        // 模擬 O 批前狀態：移除 system_meta 標記，僅剩批次／證明參照
        try (Connection conn = DbManager.get(); Statement st = conn.createStatement()) {
            int removed = st.executeUpdate(
                    "DELETE FROM system_meta WHERE meta_key LIKE 'destruction_pre_backup:%'");
            assertEquals(1, removed, "應移除一筆標記以模擬 legacy");
        }
        var legacy = markerOf(f.batchId());
        assertEquals(BackupService.PRE_DESTRUCTION_ACTIVE, legacy.status(),
                "legacy 推導仍列為保存中");
        assertEquals(f.executedAt(), legacy.executedAt(), "legacy 執行時間取自證明");

        Path ordinary = ordinaryBackup();
        assertEquals(0, backupService.pruneOldBackups(backupDir, 1, "Bob"),
                "legacy 銷毀前備份修剪豁免（一般備份保留 1 份）");
        assertTrue(Files.exists(f.preBackup()));
        assertTrue(Files.exists(ordinary));

        LocalDateTime executedAt = LocalDateTime.parse(f.executedAt(), TS);
        assertEquals(1, backupService.cleanupExpiredPreDestructionBackups(
                "Bob", executedAt.plusDays(90)), "legacy 到期清理");
        assertFalse(Files.exists(f.preBackup()));
        assertEquals(BackupService.PRE_DESTRUCTION_DELETED_AUTO,
                markerOf(f.batchId()).status(), "legacy 刪除事實補建標記紀錄");
        assertCertificateUnchanged(f);
    }
}
