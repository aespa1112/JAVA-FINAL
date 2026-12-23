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
import com.ledger.model.Voucher.VoucherKind;
import com.ledger.model.VoucherEntry;
import com.ledger.service.BackupService;
import com.ledger.service.VoucherService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Batch AG：必要附件規則與備份排程預設啟用（不升 schema）。
 *
 * <p>全新帳套（DbManager.migrateSchema 的 !tablesExist 路徑）初始化即
 * 寫入明確 system_meta 預設：附件規則 WARN＋收款／付款傳票＋門檻 0、
 * 備份排程啟用＋間隔 24 小時＋保留 14 份。既有帳套（現行版本重開與
 * 舊版升級路徑皆同）完全不寫入，未設定者維持舊預設回傳（附件規則
 * 未啟用、排程停用），須由 CHECKER 自行啟用；CHECKER 改設定權限與
 * 職責分離不變，排程仍僅 CHECKER 登入時執行。</p>
 */
public class BatchAgTest {

    private static final String TEST_DB_PATH = "data/test_batch_ag.db";

    private static final List<String> AG_META_KEYS = List.of(
            "attachment_rule_mode", "attachment_rule_types",
            "attachment_rule_threshold_minor", "backup_schedule_enabled",
            "backup_schedule_interval_hours", "backup_retention_count");

    private VoucherService voucherService;
    private BackupService backupService;
    private VoucherDao voucherDao;
    private AccountDao accountDao;

    @BeforeEach
    void setUp() throws SQLException, IOException {
        DbManager.closeCurrent();
        deleteDbFiles(TEST_DB_PATH);
        SessionContext.clear();
        System.setProperty("ledger.test", "true");
        SessionContext.enableTestIdentityProvider("Amy");
        DbManager.switchDatabase(TEST_DB_PATH);

        voucherDao = new VoucherDao();
        accountDao = new AccountDao();
        voucherService = new VoucherService(voucherDao, new FiscalPeriodDao(),
                new AuditDao(), accountDao);
        backupService = new BackupService();
    }

    @AfterEach
    void tearDown() {
        SessionContext.clear();
        DbManager.closeCurrent();
    }

    private static void deleteDbFiles(String path) throws IOException {
        Files.deleteIfExists(Paths.get(path));
        Files.deleteIfExists(Paths.get(path + "-wal"));
        Files.deleteIfExists(Paths.get(path + "-shm"));
    }

    private void reopenDatabase() throws SQLException {
        DbManager.closeCurrent();
        DbManager.switchDatabase(TEST_DB_PATH);
    }

    private String metaValue(String key) throws SQLException {
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT meta_value FROM system_meta WHERE meta_key = ?")) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    /** 模擬 AG 批前既有帳套：移除 AG 預設鍵（當時從未寫入）。 */
    private void deleteAgMetaKeys() throws SQLException {
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "DELETE FROM system_meta WHERE meta_key = ?")) {
            for (String key : AG_META_KEYS) {
                ps.setString(1, key);
                ps.executeUpdate();
            }
        }
    }

    private VoucherEntry entry(String accountCode, String debitStr, String creditStr)
            throws SQLException {
        Account acc = accountDao.findByCode(accountCode)
                .orElseThrow(() -> new IllegalArgumentException("Unknown account: " + accountCode));
        return new VoucherEntry(0, acc.id(), "測試分錄",
                new BigDecimal(debitStr), new BigDecimal(creditStr));
    }

    private Voucher draft(VoucherKind kind) throws SQLException {
        return voucherService.createDraft(LocalDate.now().toString(), "AG 測試" + kind.displayName(),
                kind, "Amy", List.of(
                        entry("1101", "5000.00", "0"), entry("4101", "0", "5000.00")));
    }

    @Test
    @DisplayName("AG01: 全新帳套初始化寫入明確預設（附件 WARN＋收款／付款、排程啟用 24h／保留 14），不升 schema")
    void testAG01_NewDatabaseDefaultsSeeded() throws SQLException {
        assertEquals("WARN", metaValue("attachment_rule_mode"));
        assertEquals("收款傳票,付款傳票", metaValue("attachment_rule_types"));
        assertEquals("0", metaValue("attachment_rule_threshold_minor"));
        assertEquals("true", metaValue("backup_schedule_enabled"));
        assertEquals("24", metaValue("backup_schedule_interval_hours"));
        assertEquals("14", metaValue("backup_retention_count"));

        VoucherService.AttachmentRule rule = voucherService.getAttachmentRule();
        assertEquals("WARN", rule.mode());
        assertEquals(List.of("收款傳票", "付款傳票"), rule.types());
        assertEquals(0L, rule.thresholdMinor());

        BackupService.BackupScheduleSettings settings = backupService.getScheduleSettings();
        assertTrue(settings.enabled());
        assertEquals("INTERVAL", settings.mode());
        assertEquals(24, settings.intervalHours());
        assertEquals(14, settings.retentionCount());

        try (Connection conn = DbManager.get()) {
            assertEquals(17, DbManager.getSchemaVersion(conn), "AG 批不升 schema（現行 v17，AQ 批）");
        }
    }

    @Test
    @DisplayName("AG02: 全新帳套收款／付款無附件無理由拒絕過帳、有理由可過；轉帳不適用")
    void testAG02_NewDatabasePostingBehavior() throws SQLException {
        for (VoucherKind kind : List.of(VoucherKind.RECEIPT, VoucherKind.PAYMENT)) {
            Voucher d = draft(kind);
            BusinessException ex = assertThrows(BusinessException.class,
                    () -> voucherService.post(d.id(), "Bob"),
                    kind.displayName() + "無附件無理由應拒絕過帳");
            assertTrue(ex.getMessage().contains("例外理由"), ex.getMessage());
            voucherService.post(d.id(), "Bob", "原始憑證另行保管，索引另案登記");
            assertTrue(voucherDao.findById(d.id()).orElseThrow().isPosted());
        }

        Voucher transfer = draft(VoucherKind.TRANSFER);
        voucherService.post(transfer.id(), "Bob");
        assertTrue(voucherDao.findById(transfer.id()).orElseThrow().isPosted());
    }

    @Test
    @DisplayName("AG03: 既有帳套（現行版本重開）不自動啟用，維持舊預設回傳與舊過帳行為")
    void testAG03_ExistingDatabaseKeepsOldDefaults() throws Exception {
        deleteAgMetaKeys();
        reopenDatabase();

        for (String key : AG_META_KEYS) {
            assertNull(metaValue(key), "既有帳套重開不得寫入 " + key);
        }
        VoucherService.AttachmentRule rule = voucherService.getAttachmentRule();
        assertEquals("WARN", rule.mode());
        assertTrue(rule.types().isEmpty(), "既有帳套附件規則維持未啟用");
        assertEquals(0L, rule.thresholdMinor());

        BackupService.BackupScheduleSettings settings = backupService.getScheduleSettings();
        assertFalse(settings.enabled(), "既有帳套排程維持停用");
        assertEquals(24, settings.intervalHours());
        assertEquals(14, settings.retentionCount());
        var result = backupService.runScheduledBackupIfDue(
                Paths.get(TEST_DB_PATH), Paths.get("target/test-batch-ag"),
                "Bob", LocalDateTime.now());
        assertEquals(BackupService.ScheduledBackupStatus.DISABLED, result.status());

        // 舊行為：收款傳票無附件、無理由亦可過帳
        Voucher receipt = draft(VoucherKind.RECEIPT);
        voucherService.post(receipt.id(), "Bob");
        assertTrue(voucherDao.findById(receipt.id()).orElseThrow().isPosted());
    }

    @Test
    @DisplayName("AG04: 既有帳套升級路徑（v15→v17）不寫入 AG 預設，維持舊預設回傳")
    void testAG04_UpgradePathDoesNotSeedDefaults() throws SQLException {
        deleteAgMetaKeys();
        try (Connection conn = DbManager.get(); Statement st = conn.createStatement()) {
            st.executeUpdate("UPDATE system_meta SET meta_value = '15' "
                    + "WHERE meta_key = 'schema_version'");
            st.execute("PRAGMA user_version = 15");
        }
        reopenDatabase();

        try (Connection conn = DbManager.get()) {
            assertEquals(17, DbManager.getSchemaVersion(conn), "升級應完成至 v17");
        }
        for (String key : AG_META_KEYS) {
            assertNull(metaValue(key), "升級路徑不得寫入 " + key);
        }
        assertTrue(voucherService.getAttachmentRule().types().isEmpty());
        assertFalse(backupService.getScheduleSettings().enabled());
    }

    @Test
    @DisplayName("AG05: CHECKER 可改兩項設定、MAKER 不可；改後重開不被預設覆寫")
    void testAG05_CheckerCanChangeDefaultsMakerCannot() throws Exception {
        // MAKER（Amy）不得改附件規則或排程設定（職責分離不變）
        assertThrows(BusinessException.class,
                () -> voucherService.setAttachmentRule("ENFORCE", List.of("收款傳票"), 0, "Amy"));
        assertThrows(Exception.class,
                () -> backupService.updateScheduleSettings(false, "INTERVAL", 24, "02:00", 14, "Amy"));

        // CHECKER（Bob）可改：附件改 ENFORCE 僅收款＋門檻、排程停用改間隔／保留
        voucherService.setAttachmentRule("ENFORCE", List.of("收款傳票"), 100_000L, "Bob");
        backupService.updateScheduleSettings(false, "INTERVAL", 48, "02:00", 7, "Bob");

        reopenDatabase();

        VoucherService.AttachmentRule rule = voucherService.getAttachmentRule();
        assertEquals("ENFORCE", rule.mode());
        assertEquals(List.of("收款傳票"), rule.types());
        assertEquals(100_000L, rule.thresholdMinor());

        BackupService.BackupScheduleSettings settings = backupService.getScheduleSettings();
        assertFalse(settings.enabled());
        assertEquals(48, settings.intervalHours());
        assertEquals(7, settings.retentionCount());
    }
}
