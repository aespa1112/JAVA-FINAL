package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AccountDao;
import com.ledger.dao.AuditDao;
import com.ledger.dao.FiscalPeriodDao;
import com.ledger.dao.VoucherDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.Account;
import com.ledger.model.FixedAsset;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.service.FixedAssetService;
import com.ledger.service.VoucherService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Batch AI＋AJ（不升 schema）。
 *
 * <p>AI：稅務匯出子分頁 401／營所稅列改 FlowPane（換行不截斷）、
 * 傳票 PDF 表格底框落在最後一列之下（座標測試見
 * {@code VoucherPdfExportTest.ai01}）、逾期草稿對話框 ListView 加寬。</p>
 *
 * <p>AJ：公司名稱過帳強制（空白拒絕過帳、CHECKER 補設定後可過、
 * 建立草稿警告審計保留、開新帳套 initialize 僅空白時寫入、測試模式
 * 種子揭露）；手工折舊警告審計不阻擋；處分／報廢草稿作廢回復
 * ACTIVE（狀態已被覆蓋者警告不改動）。職責分離與 minor units 不變。</p>
 */
public class BatchAiAjTest {

    private static final String TEST_DB_PATH = "data/test_batch_ai_aj.db";

    private VoucherService voucherService;
    private FixedAssetService fixedAssetService;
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
        fixedAssetService = new FixedAssetService();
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

    private VoucherEntry entry(String accountCode, String debitStr, String creditStr)
            throws SQLException {
        Account acc = accountDao.findByCode(accountCode)
                .orElseThrow(() -> new IllegalArgumentException("Unknown account: " + accountCode));
        return new VoucherEntry(0, acc.id(), "測試分錄",
                new BigDecimal(debitStr), new BigDecimal(creditStr));
    }

    private boolean auditHas(String action, long recordId) throws SQLException {
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM audit_log WHERE action = ? AND record_id = ?")) {
            ps.setString(1, action);
            ps.setLong(2, recordId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getLong(1) > 0;
            }
        }
    }

    private long auditCount(String action) throws SQLException {
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM audit_log WHERE action = ?")) {
            ps.setString(1, action);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        }
    }

    private String today() {
        return LocalDate.now().toString();
    }

    // ---- AI：FXML 靜態檢查 ----

    @Test
    @DisplayName("AI-01: 稅務匯出 401／營所稅列為 FlowPane、帳套選擇含公司名稱欄位")
    void ai01_fxmlFlowPaneAndCompanyNameField() throws Exception {
        String report;
        try (InputStream in = getClass().getResourceAsStream("/fxml/report-tab.fxml")) {
            assertNotNull(in, "classpath 應有 /fxml/report-tab.fxml");
            report = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertTrue(report.contains(
                        "<FlowPane hgap=\"10\" vgap=\"8\" alignment=\"CENTER_LEFT\">\n"
                                + "                    <Label text=\"401 申報民國年:\"/>"),
                "401 列應為 FlowPane hgap=10 vgap=8");
        assertTrue(report.contains(
                        "<FlowPane hgap=\"10\" vgap=\"8\" alignment=\"CENTER_LEFT\">\n"
                                + "                    <Label text=\"營所稅課稅年度:\"/>"),
                "營所稅列應為 FlowPane hgap=10 vgap=8");

        String clientSelect;
        try (InputStream in = getClass().getResourceAsStream("/fxml/clientSelect.fxml")) {
            assertNotNull(in, "classpath 應有 /fxml/clientSelect.fxml");
            clientSelect = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertTrue(clientSelect.contains("fx:id=\"companyNameField\""),
                "帳套選擇應含公司名稱欄位（AJ 批）");
    }

    // ---- AJ-1：公司名稱強制 ----

    @Test
    @DisplayName("AJ-01: 公司名稱空白拒絕過帳；建立警告審計保留；CHECKER 補設定後可過帳")
    void aj01_blankCompanyNameBlocksPosting() throws SQLException {
        // 測試模式種子（揭露）：新帳套種入測試公司名稱，正式環境不種。
        assertEquals("測試公司（TEST）", voucherService.getCompanyName(),
                "測試模式新帳套應種入測試公司名稱");
        voucherService.setCompanyName("", "Bob");
        assertTrue(voucherService.companyNameWarning().orElseThrow().contains("不得過帳"),
                "警告文字應為強制敘述");

        Voucher draft = voucherService.createDraft(today(), "AJ01 公司名稱強制", "Amy",
                List.of(entry("1101", "1000.00", "0"), entry("4101", "0", "1000.00")));
        assertEquals("", draft.companyName(), "未設定時快照為空（建立不阻擋）");
        assertTrue(auditHas("COMPANY_NAME_MISSING_WARNING", draft.id()),
                "createDraft 警告審計保留");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> voucherService.post(draft.id(), "Bob"));
        assertTrue(ex.getMessage().contains("公司名稱"), "拒絕訊息應指出公司名稱");
        assertTrue(ex.getMessage().contains("CHECKER"), "拒絕訊息應提示 CHECKER 補設定");
        assertEquals("DRAFT", voucherDao.findById(draft.id()).orElseThrow().status(),
                "拒絕後仍為草稿");

        voucherService.setCompanyName("甲公司股份有限公司", "Bob");
        voucherService.post(draft.id(), "Bob");
        assertEquals("POSTED", voucherDao.findById(draft.id()).orElseThrow().status(),
                "補設定後可過帳");
    }

    @Test
    @DisplayName("AJ-02: initializeCompanyNameIfBlank 僅空白時寫入、已設定不覆寫、非 ADMIN")
    void aj02_initializeCompanyNameIfBlank() throws SQLException {
        // 已有測試種子：不覆寫、回傳 false、不寫 COMPANY_NAME_SET 審計
        long before = auditCount("COMPANY_NAME_SET");
        assertFalse(voucherService.initializeCompanyNameIfBlank("乙公司", "Amy"),
                "已有設定不得覆寫");
        assertEquals("測試公司（TEST）", voucherService.getCompanyName());
        assertEquals(before, auditCount("COMPANY_NAME_SET"), "未寫入不應寫審計");

        // 清空後 MAKER 可初始化（開新帳套路徑），寫審計
        voucherService.setCompanyName("", "Bob");
        assertTrue(voucherService.initializeCompanyNameIfBlank("乙公司股份有限公司", "Amy"),
                "空白時應寫入");
        assertEquals("乙公司股份有限公司", voucherService.getCompanyName());
        assertTrue(auditCount("COMPANY_NAME_SET") > before, "初始化應寫 COMPANY_NAME_SET 審計");

        // 再次初始化不覆寫
        assertFalse(voucherService.initializeCompanyNameIfBlank("丙公司", "Bob"));
        assertEquals("乙公司股份有限公司", voucherService.getCompanyName());

        // ADMIN／AUDITOR 拒絕；空白名稱拒絕
        voucherService.setCompanyName("", "Bob");
        assertThrows(BusinessException.class,
                () -> voucherService.initializeCompanyNameIfBlank("丁公司", "Admin"));
        assertThrows(BusinessException.class,
                () -> voucherService.initializeCompanyNameIfBlank("丁公司", "Charlie"));
        assertThrows(BusinessException.class,
                () -> voucherService.initializeCompanyNameIfBlank("  ", "Amy"));
        assertEquals("", voucherService.getCompanyName(), "拒絕後仍為空白");
    }

    // ---- AJ-2：手工折舊警告 ----

    @Test
    @DisplayName("AJ-03: 手工借記折舊費用過帳成功並寫警告審計；【調整】折舊標籤不警告")
    void aj03_manualDepreciationWarning() throws SQLException {
        Voucher manual = voucherService.createDraft(today(), "手工提列本月折舊", "Amy",
                List.of(entry("5208", "1000.00", "0"), entry("1511", "0", "1000.00")));
        voucherService.post(manual.id(), "Bob");
        assertEquals("POSTED", voucherDao.findById(manual.id()).orElseThrow().status(),
                "手工折舊警告不阻擋過帳");
        assertTrue(auditHas("MANUAL_DEPRECIATION_WARNING", manual.id()),
                "手工折舊應寫警告審計");

        Voucher adjustment = voucherService.createDraft(today(), "【調整】折舊費用（測試）", "Amy",
                List.of(entry("5208", "500.00", "0"), entry("1511", "0", "500.00")));
        voucherService.post(adjustment.id(), "Bob");
        assertEquals("POSTED", voucherDao.findById(adjustment.id()).orElseThrow().status());
        assertFalse(auditHas("MANUAL_DEPRECIATION_WARNING", adjustment.id()),
                "折舊調整專屬標籤不應警告");

        // 貸記折舊費用（迴轉）不警告
        Voucher reversal = voucherService.createDraft(today(), "迴轉多提折舊", "Amy",
                List.of(entry("1511", "200.00", "0"), entry("5208", "0", "200.00")));
        voucherService.post(reversal.id(), "Bob");
        assertFalse(auditHas("MANUAL_DEPRECIATION_WARNING", reversal.id()),
                "貸記折舊費用不應警告");
    }

    // ---- AJ-2：處分／報廢草稿作廢回復 ----

    @Test
    @DisplayName("AJ-04: 處分草稿作廢回復 ACTIVE 並清除處分欄位，可重新處分")
    void aj04_disposalDraftVoidRestoresAsset() throws SQLException {
        fixedAssetService.acquireAsset("FA-AJ01", "辦公電腦", "1401", 12_000_000L, 0L, 60,
                "1511", "5208", "2026-01-01", "1101", "Amy", "STRAIGHT_LINE", null);
        Voucher disposal = fixedAssetService.disposeAsset("FA-AJ01", today(), 100_000L, "Amy");
        FixedAsset disposed = fixedAssetService.findByCode("FA-AJ01").orElseThrow();
        assertEquals("DISPOSED", disposed.status());
        assertEquals(disposal.id(), disposed.disposalVoucherId());

        voucherService.voidDraft(disposal.id(), "處分誤建", "Bob");

        FixedAsset restored = fixedAssetService.findByCode("FA-AJ01").orElseThrow();
        assertEquals("ACTIVE", restored.status(), "作廢處分草稿應回復 ACTIVE");
        assertNull(restored.disposalDate(), "disposal_date 應清除");
        assertNull(restored.retiredDate(), "retired_date 應清除");
        assertEquals(0L, restored.disposalProceedsMinor(), "處分價金應歸零");
        assertNull(restored.disposalVoucherId(), "disposal_voucher_id 應清除");
        assertTrue(auditHas("ASSET_STATUS_RESTORED", disposal.id()),
                "回復應寫 ASSET_STATUS_RESTORED 審計");

        // 回復後可重新處分（狀態機可用）
        Voucher again = fixedAssetService.disposeAsset("FA-AJ01", today(), 100_000L, "Amy");
        assertEquals("DISPOSED", fixedAssetService.findByCode("FA-AJ01").orElseThrow().status());
        assertNotEquals(disposal.id(), again.id());
    }

    @Test
    @DisplayName("AJ-05: 報廢草稿作廢回復 ACTIVE；狀態已被覆蓋者警告不改動")
    void aj05_retireVoidRestoresAndSkippedWhenOverwritten() throws SQLException {
        fixedAssetService.acquireAsset("FA-AJ02", "印表機", "1401", 6_000_000L, 0L, 60,
                "1511", "5208", "2026-01-01", "1101", "Amy", "STRAIGHT_LINE", null);
        Voucher retire = fixedAssetService.retireAsset("FA-AJ02", today(), "Amy");
        assertEquals("RETIRED", fixedAssetService.findByCode("FA-AJ02").orElseThrow().status());

        voucherService.voidDraft(retire.id(), "報廢誤建", "Bob");
        FixedAsset restored = fixedAssetService.findByCode("FA-AJ02").orElseThrow();
        assertEquals("ACTIVE", restored.status(), "作廢報廢草稿應回復 ACTIVE");
        assertNull(restored.retiredDate());
        assertNull(restored.disposalVoucherId());
        assertTrue(auditHas("ASSET_STATUS_RESTORED", retire.id()));

        // 狀態已被覆蓋（模擬其他流程改回 ACTIVE 但仍參照原草稿）：
        // 作廢不擅自改動，寫 SKIPPED 警告審計
        Voucher disposal = fixedAssetService.disposeAsset("FA-AJ02", today(), 50_000L, "Amy");
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "UPDATE fixed_assets SET status = 'ACTIVE' WHERE asset_code = 'FA-AJ02'")) {
            ps.executeUpdate();
        }
        voucherService.voidDraft(disposal.id(), "處分誤建", "Bob");
        FixedAsset after = fixedAssetService.findByCode("FA-AJ02").orElseThrow();
        assertEquals("ACTIVE", after.status(), "狀態不符不改動");
        assertEquals(disposal.id(), after.disposalVoucherId(),
                "狀態不符時 disposal_voucher_id 不清除，待人工處理");
        assertTrue(auditHas("ASSET_STATUS_RESTORE_SKIPPED", disposal.id()),
                "應寫 ASSET_STATUS_RESTORE_SKIPPED 警告審計");
        assertFalse(auditHas("ASSET_STATUS_RESTORED", disposal.id()),
                "未回復不應寫 RESTORED 審計");
    }
}
