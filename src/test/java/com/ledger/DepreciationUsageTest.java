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

    /** 批次結果中指定資產的已建立草稿（摘要完整標籤比對，避免編號前綴誤認）。 */
    private static Voucher createdOf(FixedAssetService.BatchDepreciationResult result,
                                     String assetCode) {
        return result.created().stream()
                .filter(v -> v.summary().contains("（資產編號：" + assetCode + "）"))
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        "批次結果應含資產 " + assetCode + " 的折舊草稿"));
    }

    /** 批次結果中指定資產的跳過紀錄。 */
    private static FixedAssetService.SkippedAsset skippedOf(
            FixedAssetService.BatchDepreciationResult result, String assetCode) {
        return result.skipped().stream()
                .filter(s -> s.assetCode().equals(assetCode))
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        "批次跳過清單應含資產 " + assetCode));
    }

    /** 傳票目前狀態（直接查 vouchers）。 */
    private String voucherStatus(long voucherId) throws SQLException {
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT status FROM vouchers WHERE id = ?")) {
            ps.setLong(1, voucherId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), "傳票應存在 ID " + voucherId);
                return rs.getString(1);
            }
        }
    }

    /** 指定 action／record_id 的審計筆數。 */
    private int auditCount(String action, long recordId) throws SQLException {
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM audit_log WHERE action = ? AND record_id = ?")) {
            ps.setString(1, action);
            ps.setLong(2, recordId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getInt(1);
            }
        }
    }

    /** 指定 action／record_id 的審計 new_data（多筆以換行串接，無筆回空字串）。 */
    private String auditNewData(String action, long recordId) throws SQLException {
        StringBuilder sb = new StringBuilder();
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT new_data FROM audit_log WHERE action = ? AND record_id = ? "
                             + "ORDER BY id")) {
            ps.setString(1, action);
            ps.setLong(2, recordId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    sb.append(rs.getString(1)).append('\n');
                }
            }
        }
        return sb.toString();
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
                "recordUsageButton", "depreciationUsageReasonField", "correctUsageButton",
                "depreciationVoucherDatePicker",
                "depreciateUsageAssetButton", "depreciationUsageList",
                "depreciationHint"
        };
        for (String fxId : fxIds) {
            assertTrue(fxml.contains("fx:id=\"" + fxId + "\""),
                    "system-tab.fxml 應含 fx:id " + fxId);
        }
        String[] handlers = {
                "onQueryDepreciationAsset", "onChangeDepreciationMethod",
                "onChangeEstimatedTotal", "onRecordUsage", "onCorrectUsage", "onDepreciateUsageAsset"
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

    // =========================================================================
    // U09：用量作廢更正成功（原列 VOID、新列生效、理論累計依新用量重算、審計）
    // =========================================================================

    @Test
    @DisplayName("U09: 用量作廢更正成功，原列 VOID 保留、新列 supersedes，理論累計依新用量重算")
    void testU09_CorrectUsageSuccess() throws SQLException {
        acquireUsage("FA-U09", 100_000L, "UNITS_OF_PRODUCTION", 10_000L);
        fixedAssetService.recordUsage("FA-U09", "2026-02", new BigDecimal("100"), "Amy");
        // 更正前理論累計＝100×100,000÷10,000＝1,000
        assertEquals(1_000L, fixedAssetService.bookValueAt("FA-U09", "2026-02-01")
                .accumulatedDepreciationMinor());

        AdjustmentService.DepreciationUsage created = fixedAssetService.correctUsage(
                "FA-U09", "2026-02", new BigDecimal("250"), "產量誤植", "Bob");
        assertEquals("ACTIVE", created.status());
        assertEquals(0, new BigDecimal("250").compareTo(created.usage()));
        assertNotNull(created.supersedesId());
        assertEquals(0, new BigDecimal("10000").compareTo(created.estimatedTotal()),
                "預估總量快照取主檔現行估計");

        List<AdjustmentService.DepreciationUsage> active =
                fixedAssetService.listUsageHistory("FA-U09");
        assertEquals(1, active.size(), "預設查詢僅回 ACTIVE 列");
        assertEquals(created.id(), active.get(0).id());

        List<AdjustmentService.DepreciationUsage> history =
                fixedAssetService.listUsageHistoryIncludingVoid("FA-U09");
        assertEquals(2, history.size(), "歷史查詢見 ACTIVE＋VOID 兩列");
        AdjustmentService.DepreciationUsage voided = history.stream()
                .filter(r -> !r.isActive()).findFirst().orElseThrow();
        assertEquals(created.supersedesId(), voided.id());
        assertEquals("產量誤植", voided.voidReason());
        assertEquals("Bob", voided.voidedBy());
        assertNotNull(voided.voidedAt());
        assertEquals(0, new BigDecimal("100").compareTo(voided.usage()), "原列數值保留不改寫");

        // 理論累計依新用量重算＝250×100,000÷10,000＝2,500（VOID 列不計）
        FixedAssetService.BookValue bv = fixedAssetService.bookValueAt("FA-U09", "2026-02-01");
        assertEquals(2_500L, bv.accumulatedDepreciationMinor());
        assertEquals(97_500L, bv.bookValueMinor());

        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM audit_log WHERE action = 'USAGE_VOID_CORRECT' "
                             + "AND record_id = ?")) {
            ps.setLong(1, created.id());
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "審計應有 USAGE_VOID_CORRECT 一筆");
            }
        }

        // 更正後依新用量提列：250×100,000÷10,000＝2,500，並補連結新列
        Voucher dep = fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-U09");
        assertEquals(2_500L, entryOf(dep, DEP_EXP_ACCOUNT).debitMinor());
        post(dep);
        assertEquals(dep.id(), fixedAssetService.listUsageHistory("FA-U09").get(0).voucherId());
    }

    @Test
    @DisplayName("U10: 已過帳月份用量更正拒絕，訊息含紅字沖銷提示")
    void testU10_CorrectUsagePostedMonthRejected() {
        acquireUsage("FA-U10", 100_000L, "UNITS_OF_PRODUCTION", 10_000L);
        Voucher dep = fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-U10",
                new BigDecimal("100"), null);
        post(dep);
        BusinessException ex = assertThrows(BusinessException.class, () ->
                fixedAssetService.correctUsage("FA-U10", "2026-02",
                        new BigDecimal("250"), "產量誤植", "Bob"));
        assertTrue(ex.getMessage().contains("紅字沖銷"), ex.getMessage());
        assertEquals(1, fixedAssetService.listUsageHistory("FA-U10").size());
        assertEquals(0, new BigDecimal("100").compareTo(
                fixedAssetService.listUsageHistory("FA-U10").get(0).usage()),
                "拒絕後原用量仍有效");
    }

    @Test
    @DisplayName("U11: 用量更正僅 CHECKER，MAKER／AUDITOR／ADMIN 拒絕；理由必填、新用量須大於零")
    void testU11_CorrectUsageCheckerOnly() {
        acquireUsage("FA-U11", 100_000L, "UNITS_OF_PRODUCTION", 10_000L);
        fixedAssetService.recordUsage("FA-U11", "2026-02", new BigDecimal("100"), "Amy");
        for (String operator : new String[]{"Amy", "Charlie", "Admin"}) {
            assertThrows(BusinessException.class, () ->
                    fixedAssetService.correctUsage("FA-U11", "2026-02",
                            new BigDecimal("250"), "產量誤植", operator),
                    operator + " 不可作廢更正用量");
        }
        assertThrows(BusinessException.class, () ->
                fixedAssetService.correctUsage("FA-U11", "2026-02",
                        new BigDecimal("250"), " ", "Bob"), "更正理由必填");
        assertThrows(BusinessException.class, () ->
                fixedAssetService.correctUsage("FA-U11", "2026-02",
                        BigDecimal.ZERO, "產量誤植", "Bob"), "新用量須大於零");
    }

    @Test
    @DisplayName("U12: 無用量列更正拒絕並提示直接登錄；非用量型資產更正拒絕")
    void testU12_CorrectUsageWithoutRowRejected() {
        acquireUsage("FA-U12", 100_000L, "UNITS_OF_PRODUCTION", 10_000L);
        BusinessException ex = assertThrows(BusinessException.class, () ->
                fixedAssetService.correctUsage("FA-U12", "2026-02",
                        new BigDecimal("100"), "產量誤植", "Bob"));
        assertTrue(ex.getMessage().contains("直接登錄"), ex.getMessage());

        Voucher straight = fixedAssetService.acquireAsset("FA-U12B", "直線資產",
                ASSET_ACCOUNT, 120_000L, 60, ACC_DEP_ACCOUNT, DEP_EXP_ACCOUNT,
                "2026-01-01", "Amy");
        post(straight);
        assertThrows(BusinessException.class, () ->
                fixedAssetService.correctUsage("FA-U12B", "2026-02",
                        new BigDecimal("100"), "產量誤植", "Bob"));
    }

    @Test
    @DisplayName("U13: 作廢後同月 recordUsage 重登成功（partial unique）；重複登錄訊息提示作廢更正")
    void testU13_RecordUsageAfterVoid() throws SQLException {
        acquireUsage("FA-U13", 100_000L, "UNITS_OF_PRODUCTION", 10_000L);
        fixedAssetService.recordUsage("FA-U13", "2026-02", new BigDecimal("100"), "Amy");
        BusinessException dup = assertThrows(BusinessException.class, () ->
                fixedAssetService.recordUsage("FA-U13", "2026-02", new BigDecimal("100"), "Amy"));
        assertTrue(dup.getMessage().contains("作廢更正"), dup.getMessage());

        // 直接以 SQL 作廢原列（觸發器允許作廢標記）後，同月重登應成功
        try (Connection conn = DbManager.get(); Statement st = conn.createStatement()) {
            st.executeUpdate("UPDATE depreciation_usage_history SET status = 'VOID', "
                    + "void_reason = '誤植', voided_by = 'Bob', "
                    + "voided_at = '2026-03-01 10:00:00' WHERE asset_code = 'FA-U13'");
        }
        fixedAssetService.recordUsage("FA-U13", "2026-02", new BigDecimal("120"), "Amy");
        List<AdjustmentService.DepreciationUsage> active =
                fixedAssetService.listUsageHistory("FA-U13");
        assertEquals(1, active.size());
        assertEquals(0, new BigDecimal("120").compareTo(active.get(0).usage()));
        assertEquals(2, fixedAssetService.listUsageHistoryIncludingVoid("FA-U13").size());
    }

    @Test
    @DisplayName("U14: 直接 UPDATE 竄改 usage_amount 仍被觸發器拒絕（作廢標記以外一律拒絕）")
    void testU14_DirectUsageTamperStillRejected() throws SQLException {
        acquireUsage("FA-U14", 100_000L, "UNITS_OF_PRODUCTION", 10_000L);
        fixedAssetService.recordUsage("FA-U14", "2026-02", new BigDecimal("100"), "Amy");
        fixedAssetService.correctUsage("FA-U14", "2026-02", new BigDecimal("120"),
                "產量誤植", "Bob");
        try (Connection conn = DbManager.get(); Statement st = conn.createStatement()) {
            assertThrows(SQLException.class, () -> st.executeUpdate(
                    "UPDATE depreciation_usage_history SET usage_amount = '999' "
                            + "WHERE asset_code = 'FA-U14' AND status = 'ACTIVE'"));
            assertThrows(SQLException.class, () -> st.executeUpdate(
                    "UPDATE depreciation_usage_history SET usage_amount = '999' "
                            + "WHERE asset_code = 'FA-U14' AND status = 'VOID'"));
            // 作廢標記同時竄改數值亦拒絕
            assertThrows(SQLException.class, () -> st.executeUpdate(
                    "UPDATE depreciation_usage_history SET status = 'VOID', "
                            + "void_reason = 'x', voided_by = 'Bob', "
                            + "voided_at = '2026-03-01 10:00:00', usage_amount = '999' "
                            + "WHERE asset_code = 'FA-U14' AND status = 'ACTIVE'"));
            assertThrows(SQLException.class, () -> st.executeUpdate(
                    "DELETE FROM depreciation_usage_history WHERE asset_code = 'FA-U14'"));
        }
        assertEquals(0, new BigDecimal("120").compareTo(
                fixedAssetService.listUsageHistory("FA-U14").get(0).usage()));
    }

    // =========================================================================
    // U15：按量法批次折舊（H4）——已登錄當月用量者納入，金額與個別提列一致
    // =========================================================================

    @Test
    @DisplayName("U15: 按量法已登錄當月用量——批次建立折舊草稿，金額與個別提列一致，用量列補連結")
    void testU15_BatchDepreciationUsageRecorded() {
        // 兩筆條件相同的按量法資產：A 個別提列、B 批次提列，金額應一致
        acquireUsage("FA-U15A", 100_000L, "UNITS_OF_PRODUCTION", 10_000L);
        acquireUsage("FA-U15B", 100_000L, "UNITS_OF_PRODUCTION", 10_000L);
        fixedAssetService.recordUsage("FA-U15A", "2026-02", new BigDecimal("100"), "Amy");
        fixedAssetService.recordUsage("FA-U15B", "2026-02", new BigDecimal("100"), "Amy");

        Voucher individual = fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-U15A");
        assertEquals(1_000L, entryOf(individual, DEP_EXP_ACCOUNT).debitMinor(),
                "100×100,000÷10,000＝1,000");
        post(individual);

        FixedAssetService.BatchDepreciationResult result =
                fixedAssetService.depreciateAllActiveAssetsWithReport("2026-02-01", "Amy");
        assertEquals(1, result.created().size(), "僅 FA-U15B 應由批次建立");
        Voucher batch = createdOf(result, "FA-U15B");
        assertEquals(entryOf(individual, DEP_EXP_ACCOUNT).debitMinor(),
                entryOf(batch, DEP_EXP_ACCOUNT).debitMinor(),
                "批次金額應與個別提列一致");
        assertEquals(1_000L, entryOf(batch, ACC_DEP_ACCOUNT).creditMinor());
        assertEquals(batch.id(),
                fixedAssetService.listUsageHistory("FA-U15B").get(0).voucherId(),
                "用量列應補連結批次折舊草稿");
        // A 該月已過帳，列入跳過清單明示（不重複建立）
        assertEquals(FixedAssetService.BatchSkipReason.ALREADY_POSTED_THIS_MONTH,
                skippedOf(result, "FA-U15A").reason());
        post(batch);
        assertEquals(1_000L,
                adjustmentService.accumulatedDepreciationPosted("FA-U15B", ACC_DEP_ACCOUNT));
    }

    @Test
    @DisplayName("U16: 按量法未登錄用量——批次不建立、跳過清單明示未登錄用量，其他資產照常建立")
    void testU16_BatchDepreciationUsageNotRecorded() {
        acquireUsage("FA-U16A", 100_000L, "UNITS_OF_PRODUCTION", 10_000L);
        Voucher straight = fixedAssetService.acquireAsset("FA-U16B", "直線資產",
                ASSET_ACCOUNT, 120_000L, 60, ACC_DEP_ACCOUNT, DEP_EXP_ACCOUNT,
                "2026-01-01", "Amy");
        post(straight);

        FixedAssetService.BatchDepreciationResult result =
                fixedAssetService.depreciateAllActiveAssetsWithReport("2026-02-01", "Amy");
        assertEquals(1, result.created().size(), "直線資產應照常建立");
        assertEquals(2_000L,
                entryOf(createdOf(result, "FA-U16B"), DEP_EXP_ACCOUNT).debitMinor(),
                "120,000÷60＝2,000");
        assertEquals(1, result.skipped().size());
        FixedAssetService.SkippedAsset skipped = skippedOf(result, "FA-U16A");
        assertEquals(FixedAssetService.BatchSkipReason.USAGE_NOT_RECORDED, skipped.reason());
        assertTrue(skipped.reason().chineseLabel().contains("未登錄用量"),
                skipped.reason().chineseLabel());
        assertTrue(skipped.detail().contains("未登錄用量"), skipped.detail());
        assertTrue(fixedAssetService.listUsageHistory("FA-U16A").isEmpty(),
                "批次不代填用量，不得寫入用量歷史");
    }

    @Test
    @DisplayName("U17: 按量法該月已過帳折舊——批次跳過明示、不重複建立、整批不失敗")
    void testU17_BatchDepreciationUsageAlreadyPosted() {
        acquireUsage("FA-U17A", 100_000L, "WORKING_HOURS", 1_000L);
        fixedAssetService.recordUsage("FA-U17A", "2026-02", new BigDecimal("10"), "Amy");
        Voucher individual = fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-U17A");
        assertEquals(1_000L, entryOf(individual, DEP_EXP_ACCOUNT).debitMinor(),
                "10×100,000÷1,000＝1,000");
        post(individual);
        Voucher straight = fixedAssetService.acquireAsset("FA-U17B", "直線資產",
                ASSET_ACCOUNT, 120_000L, 60, ACC_DEP_ACCOUNT, DEP_EXP_ACCOUNT,
                "2026-01-01", "Amy");
        post(straight);

        FixedAssetService.BatchDepreciationResult result =
                fixedAssetService.depreciateAllActiveAssetsWithReport("2026-02-01", "Amy");
        assertEquals(1, result.created().size(), "僅直線資產應建立，整批不因重複提列失敗");
        createdOf(result, "FA-U17B");
        FixedAssetService.SkippedAsset skipped = skippedOf(result, "FA-U17A");
        assertEquals(FixedAssetService.BatchSkipReason.ALREADY_POSTED_THIS_MONTH,
                skipped.reason());
        assertTrue(skipped.detail().contains("已有已過帳"), skipped.detail());
        assertEquals(1_000L,
                adjustmentService.accumulatedDepreciationPosted("FA-U17A", ACC_DEP_ACCOUNT),
                "不得重複提列");
        assertEquals(individual.id(),
                fixedAssetService.listUsageHistory("FA-U17A").get(0).voucherId(),
                "用量列連結仍為原個別提列草稿");
    }

    @Test
    @DisplayName("U18: 用量作廢未重登視同未登錄跳過；作廢更正重登後批次依新用量建立")
    void testU18_BatchDepreciationVoidedUsage() throws SQLException {
        acquireUsage("FA-U18A", 100_000L, "UNITS_OF_PRODUCTION", 10_000L);
        acquireUsage("FA-U18B", 100_000L, "UNITS_OF_PRODUCTION", 10_000L);
        fixedAssetService.recordUsage("FA-U18A", "2026-02", new BigDecimal("100"), "Amy");
        fixedAssetService.recordUsage("FA-U18B", "2026-02", new BigDecimal("100"), "Amy");

        // A：用量列作廢且未重登（觸發器允許作廢標記，比照 U13）
        try (Connection conn = DbManager.get(); Statement st = conn.createStatement()) {
            st.executeUpdate("UPDATE depreciation_usage_history SET status = 'VOID', "
                    + "void_reason = '誤植', voided_by = 'Bob', "
                    + "voided_at = '2026-03-01 10:00:00' WHERE asset_code = 'FA-U18A'");
        }
        // B：CHECKER 作廢更正重登正確用量 250（H3）
        fixedAssetService.correctUsage("FA-U18B", "2026-02",
                new BigDecimal("250"), "產量誤植", "Bob");

        FixedAssetService.BatchDepreciationResult result =
                fixedAssetService.depreciateAllActiveAssetsWithReport("2026-02-01", "Amy");
        assertEquals(1, result.created().size(), "僅重登用量的 FA-U18B 應建立");
        Voucher batch = createdOf(result, "FA-U18B");
        assertEquals(2_500L, entryOf(batch, DEP_EXP_ACCOUNT).debitMinor(),
                "依新用量 250×100,000÷10,000＝2,500");
        assertEquals(batch.id(),
                fixedAssetService.listUsageHistory("FA-U18B").get(0).voucherId(),
                "新用量列應補連結批次草稿");
        FixedAssetService.SkippedAsset skipped = skippedOf(result, "FA-U18A");
        assertEquals(FixedAssetService.BatchSkipReason.USAGE_NOT_RECORDED, skipped.reason(),
                "作廢未重登視同未登錄用量");
        assertTrue(fixedAssetService.listUsageHistory("FA-U18A").isEmpty());
        assertEquals(1, fixedAssetService.listUsageHistoryIncludingVoid("FA-U18A").size());
    }

    @Test
    @DisplayName("U19: 舊方法 depreciateAllActiveAssets 行為不變——回傳建立清單，已登錄用量者納入")
    void testU19_LegacyBatchMethodUnchanged() {
        acquireUsage("FA-U19A", 100_000L, "UNITS_OF_PRODUCTION", 10_000L);
        acquireUsage("FA-U19B", 100_000L, "UNITS_OF_PRODUCTION", 10_000L);
        Voucher straight = fixedAssetService.acquireAsset("FA-U19C", "直線資產",
                ASSET_ACCOUNT, 120_000L, 60, ACC_DEP_ACCOUNT, DEP_EXP_ACCOUNT,
                "2026-01-01", "Amy");
        post(straight);
        fixedAssetService.recordUsage("FA-U19A", "2026-02", new BigDecimal("100"), "Amy");
        // FA-U19B 未登錄用量，應跳過

        List<Voucher> drafts = fixedAssetService.depreciateAllActiveAssets("2026-02-01", "Amy");
        assertEquals(2, drafts.size(), "已登錄用量的按量法與直線資產各一張");
        assertTrue(drafts.get(0).summary().contains("（資產編號：FA-U19A）"),
                drafts.get(0).summary());
        assertEquals(1_000L, entryOf(drafts.get(0), DEP_EXP_ACCOUNT).debitMinor());
        assertTrue(drafts.get(1).summary().contains("（資產編號：FA-U19C）"),
                drafts.get(1).summary());
        assertEquals(2_000L, entryOf(drafts.get(1), DEP_EXP_ACCOUNT).debitMinor());
    }

    @Test
    @DisplayName("U20: 跳過清單含非按量法原因——已提足與月折舊額為零明示，其他資產照常建立")
    void testU20_BatchSkipReasonsNonUsage() {
        Voucher fully = fixedAssetService.acquireAsset("FA-U20A", "一年攤提完畢",
                ASSET_ACCOUNT, 10_000L, 1, ACC_DEP_ACCOUNT, DEP_EXP_ACCOUNT,
                "2026-01-01", "Amy");
        post(fully);
        post(fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-U20A")); // 提足 10,000
        Voucher tiny = fixedAssetService.acquireAsset("FA-U20B", "極小成本",
                ASSET_ACCOUNT, 10L, 100, ACC_DEP_ACCOUNT, DEP_EXP_ACCOUNT,
                "2026-01-01", "Amy"); // 月折舊 HALF_UP(0.1)＝0
        post(tiny);
        Voucher straight = fixedAssetService.acquireAsset("FA-U20C", "直線資產",
                ASSET_ACCOUNT, 120_000L, 60, ACC_DEP_ACCOUNT, DEP_EXP_ACCOUNT,
                "2026-01-01", "Amy");
        post(straight);

        FixedAssetService.BatchDepreciationResult result =
                fixedAssetService.depreciateAllActiveAssetsWithReport("2026-03-01", "Amy");
        assertEquals(1, result.created().size());
        assertEquals(2_000L,
                entryOf(createdOf(result, "FA-U20C"), DEP_EXP_ACCOUNT).debitMinor());
        assertEquals(2, result.skipped().size());
        assertEquals(FixedAssetService.BatchSkipReason.FULLY_DEPRECIATED,
                skippedOf(result, "FA-U20A").reason());
        assertTrue(skippedOf(result, "FA-U20A").detail().contains("已達可折舊總額"),
                skippedOf(result, "FA-U20A").detail());
        assertEquals(FixedAssetService.BatchSkipReason.ZERO_MONTHLY_AMOUNT,
                skippedOf(result, "FA-U20B").reason());
    }

    @Test
    @DisplayName("U21: 按量法未設定預估總量／用量過小月額為零——業務拒絕轉跳過清單，整批不失敗")
    void testU21_BatchUsageRejectionsBecomeSkips() {
        acquireUsage("FA-U21A", 100_000L, "UNITS_OF_PRODUCTION", null);
        fixedAssetService.recordUsage("FA-U21A", "2026-02", new BigDecimal("100"), "Amy");
        acquireUsage("FA-U21B", 1_000L, "UNITS_OF_PRODUCTION", 100_000L);
        fixedAssetService.recordUsage("FA-U21B", "2026-02", new BigDecimal("1"), "Amy");
        Voucher straight = fixedAssetService.acquireAsset("FA-U21C", "直線資產",
                ASSET_ACCOUNT, 120_000L, 60, ACC_DEP_ACCOUNT, DEP_EXP_ACCOUNT,
                "2026-01-01", "Amy");
        post(straight);

        FixedAssetService.BatchDepreciationResult result =
                fixedAssetService.depreciateAllActiveAssetsWithReport("2026-02-01", "Amy");
        assertEquals(1, result.created().size(), "直線資產應照常建立");
        createdOf(result, "FA-U21C");
        assertEquals(2, result.skipped().size());
        FixedAssetService.SkippedAsset noTotal = skippedOf(result, "FA-U21A");
        assertEquals(FixedAssetService.BatchSkipReason.ESTIMATED_TOTAL_NOT_SET,
                noTotal.reason());
        assertTrue(noTotal.detail().contains("預計總"), noTotal.detail());
        FixedAssetService.SkippedAsset zeroAmount = skippedOf(result, "FA-U21B");
        assertEquals(FixedAssetService.BatchSkipReason.ZERO_MONTHLY_AMOUNT,
                zeroAmount.reason(), "1×1,000÷100,000＝0 分應跳過");
        assertTrue(zeroAmount.detail().contains("折舊額為 0 分"), zeroAmount.detail());
    }

    // =========================================================================
    // U22：批次跳過分類只看結構化原因碼、不看訊息措辭（Batch I2）
    // =========================================================================

    @Test
    @DisplayName("U22: 跳過分類依原因碼——任意訊息文字分類正確、誤導措辭不影響、無原因碼照舊拋出")
    void testU22_BatchSkipClassificationByReasonCodeNotMessage() {
        Voucher straight = fixedAssetService.acquireAsset("FA-U22", "直線資產",
                ASSET_ACCOUNT, 120_000L, 60, ACC_DEP_ACCOUNT, DEP_EXP_ACCOUNT,
                "2026-01-01", "Amy");
        post(straight);

        // 建立路徑替身：拋出測試指定的例外，驗證分類只看原因碼。
        BusinessException[] toThrow = new BusinessException[1];
        AdjustmentService stub = new AdjustmentService(voucherService, new AccountDao()) {
            @Override
            public Voucher createDepreciationForAssetDraft(String voucherDate, String maker,
                                                           String assetCode) {
                throw toThrow[0];
            }
        };
        FixedAssetService batchService =
                new FixedAssetService(voucherService, new AccountDao(), stub);

        // 訊息為任意文字（不含任何舊措辭標記）時，五種原因碼各分類正確，
        // detail 仍帶原訊息。
        Object[][] cases = {
                {BusinessException.ReasonCode.DEPRECIATION_ALREADY_POSTED_THIS_MONTH,
                        FixedAssetService.BatchSkipReason.ALREADY_POSTED_THIS_MONTH},
                {BusinessException.ReasonCode.DEPRECIATION_FULLY_DEPRECIATED,
                        FixedAssetService.BatchSkipReason.FULLY_DEPRECIATED},
                {BusinessException.ReasonCode.DEPRECIATION_ZERO_MONTHLY_AMOUNT,
                        FixedAssetService.BatchSkipReason.ZERO_MONTHLY_AMOUNT},
                {BusinessException.ReasonCode.DEPRECIATION_USAGE_NOT_PROVIDED,
                        FixedAssetService.BatchSkipReason.USAGE_NOT_RECORDED},
                {BusinessException.ReasonCode.DEPRECIATION_ESTIMATED_TOTAL_NOT_PROVIDED,
                        FixedAssetService.BatchSkipReason.ESTIMATED_TOTAL_NOT_SET},
        };
        for (Object[] c : cases) {
            toThrow[0] = new BusinessException("任意文字 XYZ，與原因無關",
                    (BusinessException.ReasonCode) c[0]);
            FixedAssetService.BatchDepreciationResult result =
                    batchService.depreciateAllActiveAssetsWithReport("2026-02-01", "Amy");
            assertTrue(result.created().isEmpty());
            FixedAssetService.SkippedAsset skipped = skippedOf(result, "FA-U22");
            assertEquals(c[1], skipped.reason(),
                    "原因碼 " + c[0] + " 應分類為 " + c[1] + "，與訊息措辭無關");
            assertEquals("任意文字 XYZ，與原因無關", skipped.detail());
        }

        // 訊息含其他原因的舊措辭標記、原因碼不同時，以原因碼為準。
        toThrow[0] = new BusinessException("已提足折舊，必須提供本期產量",
                BusinessException.ReasonCode.DEPRECIATION_ZERO_MONTHLY_AMOUNT);
        FixedAssetService.BatchDepreciationResult misleading =
                batchService.depreciateAllActiveAssetsWithReport("2026-02-01", "Amy");
        assertEquals(FixedAssetService.BatchSkipReason.ZERO_MONTHLY_AMOUNT,
                skippedOf(misleading, "FA-U22").reason(),
                "分類以原因碼為準，不受訊息措辭誤導");

        // 無原因碼的拒絕即使訊息含全部舊措辭標記，仍照舊拋出不吞（fail-closed）。
        toThrow[0] = new BusinessException("已有已過帳折舊分錄；已提足折舊；"
                + "折舊額為 0 分；必須提供本期產量；必須提供預計總產量");
        assertNull(toThrow[0].reasonCode(), "未標記的業務拒絕原因碼為 null");
        BusinessException thrown = assertThrows(BusinessException.class, () ->
                batchService.depreciateAllActiveAssetsWithReport("2026-02-01", "Amy"));
        assertSame(toThrow[0], thrown, "無原因碼的拒絕應原樣拋出");
    }

    @Test
    @DisplayName("U23: 真實提列拒絕攜帶結構化原因碼，使用者訊息措辭維持不變")
    void testU23_RealRejectionsCarryReasonCodes() {
        // 未提供本期用量
        acquireUsage("FA-U23A", 100_000L, "UNITS_OF_PRODUCTION", 10_000L);
        BusinessException noUsage = assertThrows(BusinessException.class, () ->
                fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-U23A"));
        assertEquals(BusinessException.ReasonCode.DEPRECIATION_USAGE_NOT_PROVIDED,
                noUsage.reasonCode());
        assertTrue(noUsage.getMessage().contains("必須提供本期產量"), noUsage.getMessage());

        // 未提供預估總量
        acquireUsage("FA-U23B", 100_000L, "UNITS_OF_PRODUCTION", null);
        fixedAssetService.recordUsage("FA-U23B", "2026-02", new BigDecimal("100"), "Amy");
        BusinessException noTotal = assertThrows(BusinessException.class, () ->
                fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-U23B"));
        assertEquals(BusinessException.ReasonCode.DEPRECIATION_ESTIMATED_TOTAL_NOT_PROVIDED,
                noTotal.reasonCode());
        assertTrue(noTotal.getMessage().contains("必須提供預計總產量"), noTotal.getMessage());

        // 月折舊額為零
        acquireUsage("FA-U23C", 1_000L, "UNITS_OF_PRODUCTION", 100_000L);
        fixedAssetService.recordUsage("FA-U23C", "2026-02", new BigDecimal("1"), "Amy");
        BusinessException zero = assertThrows(BusinessException.class, () ->
                fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-U23C"));
        assertEquals(BusinessException.ReasonCode.DEPRECIATION_ZERO_MONTHLY_AMOUNT,
                zero.reasonCode());
        assertTrue(zero.getMessage().contains("折舊額為 0 分"), zero.getMessage());

        // 該月已過帳折舊、重複提列
        acquireUsage("FA-U23D", 100_000L, "UNITS_OF_PRODUCTION", 10_000L);
        fixedAssetService.recordUsage("FA-U23D", "2026-02", new BigDecimal("100"), "Amy");
        post(fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-U23D"));
        BusinessException duplicate = assertThrows(BusinessException.class, () ->
                fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-U23D"));
        assertEquals(BusinessException.ReasonCode.DEPRECIATION_ALREADY_POSTED_THIS_MONTH,
                duplicate.reasonCode());
        assertTrue(duplicate.getMessage().contains("已有已過帳折舊分錄"),
                duplicate.getMessage());

        // 已提足折舊
        Voucher fully = fixedAssetService.acquireAsset("FA-U23E", "一年攤提完畢",
                ASSET_ACCOUNT, 10_000L, 1, ACC_DEP_ACCOUNT, DEP_EXP_ACCOUNT,
                "2026-01-01", "Amy");
        post(fully);
        post(fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-U23E"));
        BusinessException fullyDepreciated = assertThrows(BusinessException.class, () ->
                fixedAssetService.depreciateAsset("2026-03-01", "Amy", "FA-U23E"));
        assertEquals(BusinessException.ReasonCode.DEPRECIATION_FULLY_DEPRECIATED,
                fullyDepreciated.reasonCode());
        assertTrue(fullyDepreciated.getMessage().contains("已提足折舊"),
                fullyDepreciated.getMessage());
    }

    // =========================================================================
    // U24：用量更正連動未過帳草稿（Batch I3）
    // =========================================================================

    @Test
    @DisplayName("U24: 用量更正同交易作廢連結未過帳草稿，審計明示連動，不自動重建，重新提列按新用量")
    void testU24_CorrectUsageVoidsLinkedDraft() throws SQLException {
        acquireUsage("FA-U24", 100_000L, "UNITS_OF_PRODUCTION", 10_000L);
        fixedAssetService.recordUsage("FA-U24", "2026-02", new BigDecimal("100"), "Amy");
        Voucher oldDraft = fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-U24");
        assertEquals(1_000L, entryOf(oldDraft, DEP_EXP_ACCOUNT).debitMinor(),
                "舊用量 100×100,000÷10,000＝1,000");
        assertEquals(oldDraft.id(),
                fixedAssetService.listUsageHistory("FA-U24").get(0).voucherId(),
                "用量列應連結折舊草稿");
        assertEquals("DRAFT", voucherStatus(oldDraft.id()));

        AdjustmentService.DepreciationUsage created = fixedAssetService.correctUsage(
                "FA-U24", "2026-02", new BigDecimal("250"), "產量誤植", "Bob");

        // 舊草稿同交易作廢；新用量列未連結任何傳票（不自動重建新草稿）
        assertEquals("VOID", voucherStatus(oldDraft.id()), "舊草稿應連動作廢");
        assertNull(created.voucherId(), "更正不自動重建／連結新草稿");
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM vouchers WHERE status = 'DRAFT' "
                             + "AND summary LIKE '%（資產編號：FA-U24） 每月 %'")) {
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1), "更正後不得留有按舊用量的折舊草稿");
            }
        }

        // 審計：VOID 理由明示用量更正連動；USAGE_VOID_CORRECT 記載連結傳票與結果
        assertEquals(1, auditCount("VOID", oldDraft.id()));
        String voidAudit = auditNewData("VOID", oldDraft.id());
        assertTrue(voidAudit.contains("用量作廢更正連動"), voidAudit);
        assertTrue(voidAudit.contains("產量誤植"), voidAudit);
        assertTrue(voidAudit.contains("不自動重建"), voidAudit);
        String correctAudit = auditNewData("USAGE_VOID_CORRECT", created.id());
        assertTrue(correctAudit.contains("linkedVoucherId=" + oldDraft.id()), correctAudit);
        assertTrue(correctAudit.contains("linkedVoucherStatusBefore=DRAFT"), correctAudit);
        assertTrue(correctAudit.contains("linkedDraftVoided=true"), correctAudit);

        // 重新提列按新用量：250×100,000÷10,000＝2,500，並補連結新用量列
        Voucher rebuilt = fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-U24");
        assertEquals(2_500L, entryOf(rebuilt, DEP_EXP_ACCOUNT).debitMinor());
        assertEquals(rebuilt.id(),
                fixedAssetService.listUsageHistory("FA-U24").get(0).voucherId());
        post(rebuilt);
        assertEquals(2_500L,
                adjustmentService.accumulatedDepreciationPosted("FA-U24", ACC_DEP_ACCOUNT));
        assertEquals("VOID", voucherStatus(oldDraft.id()), "舊草稿維持作廢終態");
    }

    @Test
    @DisplayName("U25: 連結草稿已作廢——用量更正不重複作廢，VOID 審計不新增，重新提列按新用量")
    void testU25_CorrectUsageLinkedDraftAlreadyVoid() throws SQLException {
        acquireUsage("FA-U25", 100_000L, "UNITS_OF_PRODUCTION", 10_000L);
        fixedAssetService.recordUsage("FA-U25", "2026-02", new BigDecimal("100"), "Amy");
        Voucher oldDraft = fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-U25");
        voucherService.voidDraft(oldDraft.id(), "人工先行作廢", "Bob");
        assertEquals("VOID", voucherStatus(oldDraft.id()));
        assertEquals(1, auditCount("VOID", oldDraft.id()));

        AdjustmentService.DepreciationUsage created = fixedAssetService.correctUsage(
                "FA-U25", "2026-02", new BigDecimal("250"), "產量誤植", "Bob");

        assertEquals("VOID", voucherStatus(oldDraft.id()));
        assertEquals(1, auditCount("VOID", oldDraft.id()),
                "已作廢草稿不重複處理，不得新增 VOID 審計");
        String correctAudit = auditNewData("USAGE_VOID_CORRECT", created.id());
        assertTrue(correctAudit.contains("linkedVoucherId=" + oldDraft.id()), correctAudit);
        assertTrue(correctAudit.contains("linkedVoucherStatusBefore=VOID"), correctAudit);
        assertTrue(correctAudit.contains("linkedDraftVoided=false"), correctAudit);

        Voucher rebuilt = fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-U25");
        assertEquals(2_500L, entryOf(rebuilt, DEP_EXP_ACCOUNT).debitMinor(),
                "250×100,000÷10,000＝2,500");
        post(rebuilt);
        assertEquals(2_500L,
                adjustmentService.accumulatedDepreciationPosted("FA-U25", ACC_DEP_ACCOUNT));
    }

    @Test
    @DisplayName("U26: 連結傳票已過帳維持拒絕；紅字沖銷後更正成功且原傳票不作廢，重新提列按新用量")
    void testU26_CorrectUsagePostedThenReversed() throws SQLException {
        acquireUsage("FA-U26", 100_000L, "UNITS_OF_PRODUCTION", 10_000L);
        fixedAssetService.recordUsage("FA-U26", "2026-02", new BigDecimal("100"), "Amy");
        Voucher posted = fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-U26");
        post(posted);

        // 已過帳未沖銷：維持拒絕，草稿／用量皆不動
        BusinessException ex = assertThrows(BusinessException.class, () ->
                fixedAssetService.correctUsage("FA-U26", "2026-02",
                        new BigDecimal("250"), "產量誤植", "Bob"));
        assertTrue(ex.getMessage().contains("紅字沖銷"), ex.getMessage());
        assertEquals("POSTED", voucherStatus(posted.id()));
        assertEquals(0, new BigDecimal("100").compareTo(
                fixedAssetService.listUsageHistory("FA-U26").get(0).usage()));

        // 紅字沖銷（Bob 發起、David 過帳）後更正放行；原傳票維持 POSTED 不作廢
        Voucher reversal = voucherService.reverse(posted.id(), "用量誤植沖銷", "Bob");
        voucherService.post(reversal.id(), "David", POST_EXCEPTION_REASON);
        AdjustmentService.DepreciationUsage created = fixedAssetService.correctUsage(
                "FA-U26", "2026-02", new BigDecimal("250"), "產量誤植", "Bob");
        assertEquals("POSTED", voucherStatus(posted.id()), "已沖銷原傳票不得作廢");
        assertEquals(0, auditCount("VOID", posted.id()));
        String correctAudit = auditNewData("USAGE_VOID_CORRECT", created.id());
        assertTrue(correctAudit.contains("linkedVoucherStatusBefore=POSTED"), correctAudit);
        assertTrue(correctAudit.contains("linkedDraftVoided=false"), correctAudit);

        Voucher rebuilt = fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-U26");
        assertEquals(2_500L, entryOf(rebuilt, DEP_EXP_ACCOUNT).debitMinor(),
                "250×100,000÷10,000＝2,500");
        post(rebuilt);
        assertEquals(2_500L,
                adjustmentService.accumulatedDepreciationPosted("FA-U26", ACC_DEP_ACCOUNT),
                "已沖銷原分錄不計，累計僅新提列 2,500");
    }

    // =========================================================================
    // U27：批次折舊 UI 入口（I1）靜態接線與結果呈現格式
    // =========================================================================

    @Test
    @DisplayName("U27: 系統設定分頁含批次折舊月份／按鈕／結果清單接線，結果逐筆明示建立與跳過原因")
    void testU27_BatchDepreciationUiWiringAndResultRows() throws Exception {
        String fxml;
        try (java.io.InputStream is = getClass().getResourceAsStream("/fxml/system-tab.fxml")) {
            assertNotNull(is, "system-tab.fxml 應在 classpath");
            fxml = new String(is.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        for (String fxId : new String[]{"batchDepreciationPeriodField",
                "batchDepreciationButton", "batchDepreciationResultList"}) {
            assertTrue(fxml.contains("fx:id=\"" + fxId + "\""),
                    "system-tab.fxml 應含 fx:id " + fxId);
        }
        assertTrue(fxml.contains("onAction=\"#onBatchDepreciateAllAssets\""),
                "system-tab.fxml 應接線 onAction #onBatchDepreciateAllAssets");
        assertNotNull(com.ledger.controller.system.SystemTabController.class
                        .getMethod("onBatchDepreciateAllAssets"),
                "SystemTabController 應有公開方法 onBatchDepreciateAllAssets");
        assertTrue(fxml.contains("批次折舊月份（YYYY-MM）"),
                "批次月份欄位應沿用 YYYY-MM 格式標示");

        // 結果呈現：已建立草稿列傳票編號＋摘要，跳過列資產編號＋原因分類＋說明
        Voucher draft = new Voucher(1L, 1L, "2026020001", "2026-02-01",
                "（資產編號：FA-U27A） 每月折舊", "轉帳傳票", "", "NORMAL",
                "DRAFT", "Amy", null, null, null, null, List.of());
        FixedAssetService.BatchDepreciationResult result =
                new FixedAssetService.BatchDepreciationResult(
                        List.of(draft),
                        List.of(new FixedAssetService.SkippedAsset("FA-U27B",
                                FixedAssetService.BatchSkipReason.USAGE_NOT_RECORDED,
                                "生產數量法資產於 2026-02 未登錄用量")));
        List<String> rows = com.ledger.controller.system.SystemTabController
                .describeBatchDepreciationRows(result);
        assertEquals(2, rows.size());
        assertTrue(rows.get(0).contains("已建立草稿 2026020001"), rows.get(0));
        assertTrue(rows.get(0).contains("FA-U27A"), rows.get(0));
        assertTrue(rows.get(1).contains("跳過 FA-U27B"), rows.get(1));
        assertTrue(rows.get(1).contains(
                FixedAssetService.BatchSkipReason.USAGE_NOT_RECORDED.chineseLabel()),
                rows.get(1));
        assertTrue(rows.get(1).contains("未登錄用量"), rows.get(1));

        String summary = com.ledger.controller.system.SystemTabController
                .describeBatchDepreciationSummary(java.time.YearMonth.of(2026, 2), result);
        assertTrue(summary.contains("2026-02"), summary);
        assertTrue(summary.contains("草稿日期 2026-02-01"), summary);
        assertTrue(summary.contains("已建立草稿 1 張"), summary);
        assertTrue(summary.contains("跳過 1 筆"), summary);
        assertTrue(summary.contains("CHECKER"), summary);

        // 無 ACTIVE 資產：明示未建立，不靜默空白
        FixedAssetService.BatchDepreciationResult empty =
                new FixedAssetService.BatchDepreciationResult(List.of(), List.of());
        List<String> emptyRows = com.ledger.controller.system.SystemTabController
                .describeBatchDepreciationRows(empty);
        assertEquals(1, emptyRows.size());
        assertTrue(emptyRows.get(0).contains("無 ACTIVE 資產"), emptyRows.get(0));
        assertTrue(com.ledger.controller.system.SystemTabController
                .describeBatchDepreciationSummary(java.time.YearMonth.of(2026, 2), empty)
                .contains("未建立任何草稿"));
    }

    // =========================================================================
    // U28：用量更正連動範圍補齊（Batch N2）
    // =========================================================================

    @Test
    @DisplayName("U28: 用量更正一併作廢同資產同月未連結折舊草稿（完整標籤），前綴資產／他月／攤銷／已過帳不誤傷")
    void testU28_CorrectUsageVoidsUnlinkedSameMonthDrafts() throws SQLException {
        acquireUsage("FA-U28", 100_000L, "UNITS_OF_PRODUCTION", 10_000L);
        fixedAssetService.recordUsage("FA-U28", "2026-02", new BigDecimal("100"), "Amy");
        Voucher linked = fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-U28");

        AccountDao accountDao = new AccountDao();
        long depExpId = accountDao.findByCode(DEP_EXP_ACCOUNT).orElseThrow().id();
        long accDepId = accountDao.findByCode(ACC_DEP_ACCOUNT).orElseThrow().id();
        java.util.function.BiFunction<String, String, Voucher> manualDraft = (date, summary) ->
                voucherService.createDraft(date, summary, "Amy", List.of(
                        new VoucherEntry(1, depExpId, "N2 測試", 1_000L, 0L),
                        new VoucherEntry(2, accDepId, "N2 測試", 0L, 1_000L)));

        // 未連結原用量列的同資產同月折舊草稿：每月折舊＋追補折舊各一張
        Voucher unlinkedMonthly = manualDraft.apply("2026-02-15",
                "【調整】折舊費用（資產編號：FA-U28） 每月 10.00 元（通用調整路徑）");
        Voucher unlinkedCatchUp = manualDraft.apply("2026-02-20",
                "【調整】預估總產量變更追補折舊（資產編號：FA-U28） 10.00 元");
        // 不應誤傷：前綴相同資產（FA-U280）、同資產他月、攤銷草稿
        Voucher prefixAsset = manualDraft.apply("2026-02-15",
                "【調整】折舊費用（資產編號：FA-U280） 每月 10.00 元");
        Voucher otherMonth = manualDraft.apply("2026-03-01",
                "【調整】折舊費用（資產編號：FA-U28） 每月 10.00 元");
        Voucher amortisation = manualDraft.apply("2026-02-15",
                "【調整】攤銷費用（資產編號：FA-U28） 每月 10.00 元");
        // 已過帳的同資產同月追補折舊：不動（維持先紅字沖銷）
        Voucher postedCatchUp = manualDraft.apply("2026-02-10",
                "【調整】追補折舊（資產編號：FA-U28） 10.00 元");
        post(postedCatchUp);
        // 已作廢的同資產同月草稿：不重複處理
        Voucher alreadyVoid = manualDraft.apply("2026-02-15",
                "【調整】折舊費用（資產編號：FA-U28） 每月 10.00 元（已人工作廢）");
        voucherService.voidDraft(alreadyVoid.id(), "人工先行作廢", "Bob");
        assertEquals(1, auditCount("VOID", alreadyVoid.id()));

        AdjustmentService.DepreciationUsage created = fixedAssetService.correctUsage(
                "FA-U28", "2026-02", new BigDecimal("250"), "產量誤植", "Bob");

        assertEquals("VOID", voucherStatus(linked.id()), "連結草稿連動作廢（I3）");
        assertEquals("VOID", voucherStatus(unlinkedMonthly.id()), "未連結每月折舊草稿應連動作廢（N2）");
        assertEquals("VOID", voucherStatus(unlinkedCatchUp.id()), "未連結追補折舊草稿應連動作廢（N2）");
        assertEquals("DRAFT", voucherStatus(prefixAsset.id()), "完整標籤比對：FA-U28 不得誤傷 FA-U280");
        assertEquals("DRAFT", voucherStatus(otherMonth.id()), "他月草稿不連動");
        assertEquals("DRAFT", voucherStatus(amortisation.id()), "攤銷草稿不連動");
        assertEquals("POSTED", voucherStatus(postedCatchUp.id()), "已過帳者不動");
        assertEquals(0, auditCount("VOID", postedCatchUp.id()));
        assertEquals("VOID", voucherStatus(alreadyVoid.id()));
        assertEquals(1, auditCount("VOID", alreadyVoid.id()), "已作廢不重複處理");

        // 逐張 VOID 審計註明用量更正連動；USAGE_VOID_CORRECT 記載額外清單
        for (Voucher v : List.of(unlinkedMonthly, unlinkedCatchUp)) {
            assertEquals(1, auditCount("VOID", v.id()));
            String voidAudit = auditNewData("VOID", v.id());
            assertTrue(voidAudit.contains("用量作廢更正連動"), voidAudit);
            assertTrue(voidAudit.contains("未連結原用量列"), voidAudit);
            assertTrue(voidAudit.contains("不自動重建"), voidAudit);
        }
        String correctAudit = auditNewData("USAGE_VOID_CORRECT", created.id());
        assertTrue(correctAudit.contains("additionalVoidedDraftCount=2"), correctAudit);
        assertTrue(correctAudit.contains(String.valueOf(unlinkedMonthly.id())), correctAudit);
        assertTrue(correctAudit.contains(String.valueOf(unlinkedCatchUp.id())), correctAudit);
        assertNull(created.voucherId(), "不自動重建新草稿");
    }
}
