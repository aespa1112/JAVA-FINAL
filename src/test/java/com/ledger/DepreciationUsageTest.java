package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AccountDao;
import com.ledger.dao.AuditDao;
import com.ledger.dao.FiscalPeriodDao;
import com.ledger.dao.VoucherDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.FixedAsset;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.service.AdjustmentService;
import com.ledger.service.FixedAssetService;
import com.ledger.service.VoucherService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * C2（schema v10）：用量型折舊補完測試——預估總量持久化、每月用量歷史、
 * 用量型處分／報廢／耐用年限／預估總量變更 true-up、方法變更帶總量。
 *
 * <p>獨立測試庫 {@code data/test_depreciation_usage.db}。金額以「分」計。
 * 制單人 Amy（MAKER），審核人 Bob（CHECKER）。期望金額皆以
 * 用量×(成本−殘值)÷預估總量獨立試算。</p>
 */
public class DepreciationUsageTest {

    private static final String TEST_DB_PATH = "data/test_depreciation_usage.db";

    private static final String ASSET_ACCOUNT = "1401";
    private static final String ACC_DEP_ACCOUNT = "1511";
    private static final String DEP_EXP_ACCOUNT = "5208";
    private static final String CASH_ACCOUNT = "1101";
    private static final String GAIN_ACCOUNT = "7201";
    private static final String LOSS_ACCOUNT = "7202";

    private VoucherService voucherService;
    private AdjustmentService adjustmentService;
    private FixedAssetService fixedAssetService;

    @BeforeEach
    void setUp() throws SQLException, java.io.IOException {
        DbManager.closeCurrent();
        Path testDb = Paths.get(TEST_DB_PATH);
        Files.deleteIfExists(testDb);
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-wal"));
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-shm"));

        SessionContext.clear();
        System.setProperty("ledger.test", "true");
        SessionContext.enableTestIdentityProvider("Amy");
        DbManager.switchDatabase(TEST_DB_PATH);

        AccountDao accountDao = new AccountDao();
        voucherService = new VoucherService(new VoucherDao(), new FiscalPeriodDao(), new AuditDao(), accountDao);
        adjustmentService = new AdjustmentService(voucherService, accountDao);
        fixedAssetService = new FixedAssetService(voucherService, accountDao, adjustmentService);
    }

    @AfterEach
    void tearDown() {
        SessionContext.clear();
        DbManager.closeCurrent();
    }

    private static final String POST_EXCEPTION_REASON = "測試例外：歷史日期傳票（2026 年固定資產測試資料）";

    private void post(Voucher draft) {
        voucherService.post(draft.id(), "Bob", POST_EXCEPTION_REASON);
    }

    private FixedAsset acquireUsage(String code, long costMinor, String method, Long estimatedTotal) {
        Voucher draft = fixedAssetService.acquireAsset(code, "測試資產 " + code,
                ASSET_ACCOUNT, costMinor, 0L, 60,
                ACC_DEP_ACCOUNT, DEP_EXP_ACCOUNT, "2026-01-01", "1101", "Amy",
                method, estimatedTotal);
        post(draft);
        return fixedAssetService.findByCode(code).orElseThrow();
    }

    private static VoucherEntry entryOf(Voucher voucher, String accountCode) {
        return voucher.entries().stream()
                .filter(e -> accountCode.equals(e.accountCode()))
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        "傳票 " + voucher.voucherNo() + " 缺少科目 " + accountCode + " 的分錄"));
    }

    private static void assertNoEntry(Voucher voucher, String accountCode) {
        assertTrue(voucher.entries().stream().noneMatch(e -> accountCode.equals(e.accountCode())),
                "傳票 " + voucher.voucherNo() + " 不應有科目 " + accountCode + " 的分錄");
    }

    private long postedNetMinor(String accountCode) throws SQLException {
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COALESCE(SUM(e.debit_minor - e.credit_minor), 0) "
                             + "FROM voucher_entries e "
                             + "JOIN vouchers v ON v.id = e.voucher_id "
                             + "JOIN accounts a ON a.id = e.account_id "
                             + "WHERE v.status = 'POSTED' AND a.code = ?")) {
            ps.setString(1, accountCode);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    // =========================================================================
    // U01：預估總量持久化（登記時設定、重開 DB 仍在）
    // =========================================================================

    @Test
    @DisplayName("U01: 登記用量型資產預估總量持久化至主檔，重開 DB 仍在；提列免傳總量並寫用量歷史")
    void testU01_EstimatedTotalPersisted() throws SQLException {
        FixedAsset asset = acquireUsage("FA-U01", 100_000L, "UNITS_OF_PRODUCTION", 10_000L);
        assertEquals(10_000L, asset.estimatedTotalUnits());
        assertNull(asset.estimatedTotalHours());
        assertEquals(10_000L, asset.estimatedTotalForCurrentMethod());

        FixedAsset hours = acquireUsage("FA-U01H", 100_000L, "WORKING_HOURS", 1_000L);
        assertEquals(1_000L, hours.estimatedTotalHours());
        assertNull(hours.estimatedTotalUnits());

        // 非用量型不得設定預估總量；總量須大於零
        assertThrows(BusinessException.class, () ->
                acquireUsage("FA-U01X", 100_000L, "STRAIGHT_LINE", 10_000L));
        assertThrows(BusinessException.class, () ->
                acquireUsage("FA-U01Y", 100_000L, "UNITS_OF_PRODUCTION", 0L));
        assertTrue(fixedAssetService.findByCode("FA-U01X").isEmpty());
        assertTrue(fixedAssetService.findByCode("FA-U01Y").isEmpty());

        // 提列只傳用量、總量用主檔：100×100,000÷10,000＝1,000
        Voucher dep = fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-U01",
                new BigDecimal("100"), null);
        assertEquals(1_000L, entryOf(dep, DEP_EXP_ACCOUNT).debitMinor());
        post(dep);

        List<AdjustmentService.DepreciationUsage> history =
                fixedAssetService.listUsageHistory("FA-U01");
        assertEquals(1, history.size());
        assertEquals("2026-02", history.get(0).periodYearMonth());
        assertEquals(0, new BigDecimal("100").compareTo(history.get(0).usage()));
        assertEquals(0, new BigDecimal("10000").compareTo(history.get(0).estimatedTotal()));
        assertEquals(dep.id(), history.get(0).voucherId());
        assertEquals("Amy", history.get(0).operator());

        // 重開 DB：總量與用量歷史仍在
        DbManager.closeCurrent();
        DbManager.switchDatabase(TEST_DB_PATH);
        FixedAsset reopened = fixedAssetService.findByCode("FA-U01").orElseThrow();
        assertEquals(10_000L, reopened.estimatedTotalUnits());
        assertEquals(1, fixedAssetService.listUsageHistory("FA-U01").size());
    }

    // =========================================================================
    // U02：每月用量登錄 → 依歷史提列；重複／衝突／竄改拒絕
    // =========================================================================

    @Test
    @DisplayName("U02: 用量登錄寫入歷史，提列依歷史用量計算；重複登錄、參數衝突、直接竄改皆拒絕")
    void testU02_RecordUsageAndDepreciateFromHistory() throws SQLException {
        acquireUsage("FA-U02", 100_000L, "UNITS_OF_PRODUCTION", 10_000L);
        Voucher straight = fixedAssetService.acquireAsset("FA-U02B", "直線資產",
                ASSET_ACCOUNT, 120_000L, 60, ACC_DEP_ACCOUNT, DEP_EXP_ACCOUNT,
                "2026-01-01", "Amy");
        post(straight);

        fixedAssetService.recordUsage("FA-U02", "2026-02", new BigDecimal("100"), "Amy");
        BusinessException dup = assertThrows(BusinessException.class, () ->
                fixedAssetService.recordUsage("FA-U02", "2026-02", new BigDecimal("100"), "Amy"));
        assertTrue(dup.getMessage().contains("已登錄用量"), dup.getMessage());
        assertThrows(BusinessException.class, () ->
                fixedAssetService.recordUsage("FA-U02", "2026-03", BigDecimal.ZERO, "Amy"));
        assertThrows(BusinessException.class, () ->
                fixedAssetService.recordUsage("FA-U02", "2026/03", new BigDecimal("10"), "Amy"));
        assertThrows(BusinessException.class, () ->
                fixedAssetService.recordUsage("FA-U02B", "2026-02", new BigDecimal("10"), "Amy"));

        // 提列不傳用量／總量：依歷史用量 100 與主檔總量 10,000 → 1,000，並補連結草稿
        Voucher dep = fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-U02");
        assertEquals(1_000L, entryOf(dep, DEP_EXP_ACCOUNT).debitMinor());
        post(dep);
        assertEquals(dep.id(), fixedAssetService.listUsageHistory("FA-U02").get(0).voucherId());

        // 已登錄用量與提列參數不一致時拒絕
        fixedAssetService.recordUsage("FA-U02", "2026-03", new BigDecimal("200"), "Amy");
        BusinessException conflict = assertThrows(BusinessException.class, () ->
                fixedAssetService.depreciateAsset("2026-03-01", "Amy", "FA-U02",
                        new BigDecimal("150"), null));
        assertTrue(conflict.getMessage().contains("不一致"), conflict.getMessage());
        Voucher mar = fixedAssetService.depreciateAsset("2026-03-01", "Amy", "FA-U02");
        assertEquals(2_000L, entryOf(mar, DEP_EXP_ACCOUNT).debitMinor(),
                "200×100,000÷10,000＝2,000");
        post(mar);
        assertEquals(3_000L, adjustmentService.accumulatedDepreciationPosted("FA-U02", ACC_DEP_ACCOUNT));

        // 帳面價值依用量歷史重算（不再恆為累計 0）
        FixedAssetService.BookValue bv = fixedAssetService.bookValueAt("FA-U02", "2026-03-01");
        assertEquals(3_000L, bv.accumulatedDepreciationMinor());
        assertEquals(97_000L, bv.bookValueMinor());

        // 用量歷史不可直接竄改／刪除（觸發器）
        try (Connection conn = DbManager.get(); Statement st = conn.createStatement()) {
            assertThrows(SQLException.class, () -> st.executeUpdate(
                    "UPDATE depreciation_usage_history SET usage_amount = '999' "
                            + "WHERE asset_code = 'FA-U02'"));
            assertThrows(SQLException.class, () -> st.executeUpdate(
                    "DELETE FROM depreciation_usage_history WHERE asset_code = 'FA-U02'"));
        }
    }

    // =========================================================================
    // U03：用量型處分／報廢 true-up
    // =========================================================================

    @Test
    @DisplayName("U03: 用量型處分 true-up——已登錄未提列用量於處分時補提，損益按理論帳面價值衡量")
    void testU03_DisposalTrueUpUsageBased() throws SQLException {
        acquireUsage("FA-U03", 100_000L, "UNITS_OF_PRODUCTION", 10_000L);
        Voucher feb = fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-U03",
                new BigDecimal("100"), null);
        post(feb); // 已過帳 1,000
        fixedAssetService.recordUsage("FA-U03", "2026-03", new BigDecimal("200"), "Amy");
        fixedAssetService.recordUsage("FA-U03", "2026-04", new BigDecimal("300"), "Amy");

        // 理論累計＝(100+200+300)×100,000÷10,000＝6,000；漏提 5,000；
        // 價金 95,000＋6,000－100,000＝利益 1,000
        Voucher draft = fixedAssetService.disposeAsset("FA-U03", "2026-04-01", 95_000L, "Amy");
        assertTrue(draft.isBalanced());
        assertEquals(95_000L, entryOf(draft, CASH_ACCOUNT).debitMinor());
        assertEquals(1_000L, entryOf(draft, ACC_DEP_ACCOUNT).debitMinor(),
                "累計折舊僅沖銷已過帳數 1,000");
        assertEquals(5_000L, entryOf(draft, DEP_EXP_ACCOUNT).debitMinor(),
                "已登錄未提列的用量折舊應補提 5,000");
        assertEquals(100_000L, entryOf(draft, ASSET_ACCOUNT).creditMinor());
        assertEquals(1_000L, entryOf(draft, GAIN_ACCOUNT).creditMinor());
        assertNoEntry(draft, LOSS_ACCOUNT);
        assertTrue(draft.summary().contains("補提漏提折舊"));

        post(draft);
        assertEquals(0L, postedNetMinor(ACC_DEP_ACCOUNT), "處分過帳後累計折舊科目應歸零");
    }

    @Test
    @DisplayName("U03b: 用量型報廢 true-up——補提漏提後剩餘帳面價值認列損失")
    void testU03b_RetireTrueUpUsageBased() {
        acquireUsage("FA-U03B", 50_000L, "UNITS_OF_PRODUCTION", 5_000L);
        Voucher feb = fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-U03B",
                new BigDecimal("50"), null);
        post(feb); // 50×50,000÷5,000＝500
        fixedAssetService.recordUsage("FA-U03B", "2026-03", new BigDecimal("50"), "Amy");

        // 理論累計＝(50+50)×10＝1,000；漏提 500；損失＝50,000－1,000＝49,000
        Voucher draft = fixedAssetService.retireAsset("FA-U03B", "2026-04-01", "Amy");
        assertTrue(draft.isBalanced());
        assertEquals(500L, entryOf(draft, ACC_DEP_ACCOUNT).debitMinor());
        assertEquals(500L, entryOf(draft, DEP_EXP_ACCOUNT).debitMinor());
        assertEquals(49_000L, entryOf(draft, LOSS_ACCOUNT).debitMinor());
        assertEquals(50_000L, entryOf(draft, ASSET_ACCOUNT).creditMinor());
        post(draft);
    }

    // =========================================================================
    // U04：預估總量變更 true-up（迴轉與追補）
    // =========================================================================

    @Test
    @DisplayName("U04: 預估總量變更 true-up——總量調高迴轉多提、調低追補漏提，主檔同步更新")
    void testU04_ChangeEstimatedTotalTrueUp() {
        acquireUsage("FA-U04", 100_000L, "UNITS_OF_PRODUCTION", 10_000L);
        post(fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-U04",
                new BigDecimal("100"), null));
        post(fixedAssetService.depreciateAsset("2026-03-01", "Amy", "FA-U04",
                new BigDecimal("100"), null));
        assertEquals(2_000L, adjustmentService.accumulatedDepreciationPosted("FA-U04", ACC_DEP_ACCOUNT));

        // 總量 10,000→20,000：應有＝200×100,000÷20,000＝1,000，迴轉 1,000
        Voucher reversal = fixedAssetService.changeEstimatedTotal("FA-U04", 20_000L, "2026-03-01", "Amy");
        assertNotNull(reversal);
        assertEquals(1_000L, entryOf(reversal, ACC_DEP_ACCOUNT).debitMinor());
        assertEquals(1_000L, entryOf(reversal, DEP_EXP_ACCOUNT).creditMinor());
        post(reversal);
        assertEquals(1_000L, adjustmentService.accumulatedDepreciationPosted("FA-U04", ACC_DEP_ACCOUNT));
        assertEquals(20_000L, fixedAssetService.findByCode("FA-U04").orElseThrow().estimatedTotalUnits());

        // 之後提列依新總量：100×100,000÷20,000＝500
        Voucher apr = fixedAssetService.depreciateAsset("2026-04-01", "Amy", "FA-U04",
                new BigDecimal("100"), null);
        assertEquals(500L, entryOf(apr, DEP_EXP_ACCOUNT).debitMinor());
        post(apr);

        // 相同總量／非用量型／非正數拒絕
        assertThrows(BusinessException.class, () ->
                fixedAssetService.changeEstimatedTotal("FA-U04", 20_000L, "2026-04-01", "Amy"));
        assertThrows(BusinessException.class, () ->
                fixedAssetService.changeEstimatedTotal("FA-U04", 0L, "2026-04-01", "Amy"));

        // 總量調低追補：成本 100,000、總量 20,000 提列 500 後改 10,000，應有 1,000 追補 500
        acquireUsage("FA-U04B", 100_000L, "UNITS_OF_PRODUCTION", 20_000L);
        post(fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-U04B",
                new BigDecimal("100"), null));
        Voucher catchUp = fixedAssetService.changeEstimatedTotal("FA-U04B", 10_000L, "2026-02-01", "Amy");
        assertNotNull(catchUp);
        assertEquals(500L, entryOf(catchUp, DEP_EXP_ACCOUNT).debitMinor());
        assertEquals(500L, entryOf(catchUp, ACC_DEP_ACCOUNT).creditMinor());
        post(catchUp);
        assertEquals(1_000L, adjustmentService.accumulatedDepreciationPosted("FA-U04B", ACC_DEP_ACCOUNT));
    }

    // =========================================================================
    // U05：用量型耐用年限變更 true-up
    // =========================================================================

    @Test
    @DisplayName("U05: 用量型耐用年限變更——依用量歷史重算應有累計並追補漏提")
    void testU05_UsefulLifeChangeUsageBased() {
        acquireUsage("FA-U05", 100_000L, "UNITS_OF_PRODUCTION", 10_000L);
        post(fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-U05",
                new BigDecimal("100"), null)); // 已過帳 1,000
        fixedAssetService.recordUsage("FA-U05", "2026-03", new BigDecimal("200"), "Amy");

        // 應有＝(100+200)×10＝3,000，已提 1,000，追補 2,000
        Voucher catchUp = fixedAssetService.changeUsefulLife("FA-U05", 30, "2026-03-01", "Amy");
        assertNotNull(catchUp);
        assertEquals(2_000L, entryOf(catchUp, DEP_EXP_ACCOUNT).debitMinor());
        assertEquals(2_000L, entryOf(catchUp, ACC_DEP_ACCOUNT).creditMinor());
        post(catchUp);
        assertEquals(3_000L, adjustmentService.accumulatedDepreciationPosted("FA-U05", ACC_DEP_ACCOUNT));
        assertEquals(30, fixedAssetService.findByCode("FA-U05").orElseThrow().usefulLifeMonths());
    }

    // =========================================================================
    // U06：方法變更為用量型（CHECKER＋預估總量）
    // =========================================================================

    @Test
    @DisplayName("U06: 變更為生產數量法須 CHECKER 且須提供預估總量並持久化；分段理論數正確")
    void testU06_ChangeMethodToUsageBased() {
        Voucher acquire = fixedAssetService.acquireAsset("FA-U06", "直線轉用量資產",
                ASSET_ACCOUNT, 120_000L, 60, ACC_DEP_ACCOUNT, DEP_EXP_ACCOUNT,
                "2026-01-01", "Amy");
        post(acquire);
        post(fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-U06")); // 直線 2,000

        // 未提供預估總量拒絕；MAKER 拒絕（職責分離）
        BusinessException noTotal = assertThrows(BusinessException.class, () ->
                fixedAssetService.changeDepreciationMethod("FA-U06", "UNITS_OF_PRODUCTION",
                        "2026-03-01", "Bob"));
        assertTrue(noTotal.getMessage().contains("預計總產量"), noTotal.getMessage());
        assertThrows(BusinessException.class, () ->
                fixedAssetService.changeDepreciationMethod("FA-U06", "UNITS_OF_PRODUCTION",
                        "2026-03-01", "Amy", 10_000L));

        fixedAssetService.changeDepreciationMethod("FA-U06", "UNITS_OF_PRODUCTION",
                "2026-03-01", "Bob", 10_000L);
        FixedAsset asset = fixedAssetService.findByCode("FA-U06").orElseThrow();
        assertEquals("UNITS_OF_PRODUCTION", asset.depreciationMethod());
        assertEquals(10_000L, asset.estimatedTotalUnits());

        fixedAssetService.recordUsage("FA-U06", "2026-03", new BigDecimal("100"), "Amy");
        Voucher mar = fixedAssetService.depreciateAsset("2026-03-01", "Amy", "FA-U06");
        assertEquals(1_200L, entryOf(mar, DEP_EXP_ACCOUNT).debitMinor(),
                "100×120,000÷10,000＝1,200");
        post(mar);

        // 分段理論數：二月直線 2,000＋三月用量 1,200＝3,200
        FixedAssetService.BookValue bv = fixedAssetService.bookValueAt("FA-U06", "2026-03-01");
        assertEquals(3_200L, bv.accumulatedDepreciationMinor());
        assertEquals(116_800L, bv.bookValueMinor());

        // 處分無漏提（四月無用量登錄）：不做 true-up，價金等於帳面價值無損益
        Voucher disposal = fixedAssetService.disposeAsset("FA-U06", "2026-04-01", 116_800L, "Amy");
        assertTrue(disposal.isBalanced());
        assertEquals(3_200L, entryOf(disposal, ACC_DEP_ACCOUNT).debitMinor());
        assertNoEntry(disposal, DEP_EXP_ACCOUNT);
        assertNoEntry(disposal, GAIN_ACCOUNT);
        assertNoEntry(disposal, LOSS_ACCOUNT);
        post(disposal);
    }

    // =========================================================================
    // U07：舊資產首次提列補齊總量；提列參數總量不一致拒絕；無歷史舊提列處分 fallback
    // =========================================================================

    @Test
    @DisplayName("U07: 主檔無總量時首次提列參數總量寫入主檔；參數總量與主檔不一致拒絕")
    void testU07_FirstDepreciationPersistsTotal() {
        acquireUsage("FA-U07", 100_000L, "UNITS_OF_PRODUCTION", null);
        assertNull(fixedAssetService.findByCode("FA-U07").orElseThrow().estimatedTotalUnits());

        Voucher feb = fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-U07",
                new BigDecimal("100"), new BigDecimal("10000"));
        assertEquals(1_000L, entryOf(feb, DEP_EXP_ACCOUNT).debitMinor());
        post(feb);
        assertEquals(10_000L, fixedAssetService.findByCode("FA-U07").orElseThrow().estimatedTotalUnits(),
                "首次提列提供之整數總量應寫入主檔");

        BusinessException conflict = assertThrows(BusinessException.class, () ->
                fixedAssetService.depreciateAsset("2026-03-01", "Amy", "FA-U07",
                        new BigDecimal("100"), new BigDecimal("20000")));
        assertTrue(conflict.getMessage().contains("變更預估總量"), conflict.getMessage());

        Voucher mar = fixedAssetService.depreciateAsset("2026-03-01", "Amy", "FA-U07",
                new BigDecimal("100"), null);
        assertEquals(1_000L, entryOf(mar, DEP_EXP_ACCOUNT).debitMinor());
        post(mar);
    }

    @Test
    @DisplayName("U07b: 無用量歷史的舊提列（通用路徑）處分以已過帳累計數為準，不誤迴轉")
    void testU07b_LegacyPostedWithoutUsageHistoryDisposalFallback() {
        acquireUsage("FA-U07B", 100_000L, "UNITS_OF_PRODUCTION", null);
        // 模擬 v10 前提列：通用路徑建立折舊草稿（不寫用量歷史）並過帳 1,000
        Voucher legacy = adjustmentService.createDepreciationDraft("2026-02-01", "Amy",
                "FA-U07B", 100_000L, 0L, 60, ACC_DEP_ACCOUNT, DEP_EXP_ACCOUNT,
                "2026-01-01", FixedAsset.DepreciationMethod.UNITS_OF_PRODUCTION,
                new BigDecimal("100"), new BigDecimal("10000"));
        post(legacy);
        assertTrue(fixedAssetService.listUsageHistory("FA-U07B").isEmpty());

        Voucher disposal = fixedAssetService.disposeAsset("FA-U07B", "2026-03-01", 99_000L, "Amy");
        assertTrue(disposal.isBalanced());
        assertEquals(1_000L, entryOf(disposal, ACC_DEP_ACCOUNT).debitMinor());
        assertNoEntry(disposal, DEP_EXP_ACCOUNT);
        assertNoEntry(disposal, GAIN_ACCOUNT);
        assertNoEntry(disposal, LOSS_ACCOUNT);
        post(disposal);
    }

    // =========================================================================
    // U08：UI FXML 靜態接線（系統設定分頁折舊方法與用量區塊）
    // =========================================================================

    @Test
    @DisplayName("U08: 系統設定分頁含折舊方法／預估總量／用量登錄接線，controller 方法齊全")
    void testU08_UiFxmlStaticWiring() throws Exception {
        String fxml;
        try (java.io.InputStream is = getClass().getResourceAsStream("/fxml/system-tab.fxml")) {
            assertNotNull(is, "system-tab.fxml 應在 classpath");
            fxml = new String(is.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        String[] fxIds = {
                "depreciationAssetCodeField", "depreciationQueryButton",
                "depreciationCurrentLabel", "depreciationMethodCombo",
                "depreciationEffectiveDatePicker", "depreciationEstimatedTotalField",
                "changeDepreciationMethodButton", "depreciationNewTotalField",
                "depreciationTotalAsOfDatePicker", "changeEstimatedTotalButton",
                "depreciationUsagePeriodField", "depreciationUsageField",
                "recordUsageButton", "depreciationVoucherDatePicker",
                "depreciateUsageAssetButton", "depreciationUsageList",
                "depreciationHint"
        };
        for (String fxId : fxIds) {
            assertTrue(fxml.contains("fx:id=\"" + fxId + "\""),
                    "system-tab.fxml 應含 fx:id " + fxId);
        }
        String[] handlers = {
                "onQueryDepreciationAsset", "onChangeDepreciationMethod",
                "onChangeEstimatedTotal", "onRecordUsage", "onDepreciateUsageAsset"
        };
        for (String handler : handlers) {
            assertTrue(fxml.contains("onAction=\"#" + handler + "\""),
                    "system-tab.fxml 應接線 onAction #" + handler);
            assertNotNull(com.ledger.controller.system.SystemTabController.class
                            .getMethod(handler),
                    "SystemTabController 應有公開方法 " + handler);
        }
        // 既有區塊接線保留（商業名稱／法規登記簿）
        assertTrue(fxml.contains("fx:id=\"companyNameField\""));
        assertTrue(fxml.contains("fx:id=\"regulationCurrentList\""));
        assertTrue(fxml.contains("onAction=\"#onRegisterRegulation\""));
    }
}
