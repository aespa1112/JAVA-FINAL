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

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Step 4：固定資產取得／折舊／處分／報廢／耐用年限變更測試。
 *
 * <p>本測試檔使用獨立測試庫 {@code data/test_fixed_asset.db}。金額以「分」計
 * （1 元 = 100 分）。制單人 Amy（MAKER），審核人 Bob（CHECKER）。</p>
 */
public class FixedAssetTest {

    private static final String TEST_DB_PATH = "data/test_fixed_asset.db";

    private static final String ASSET_ACCOUNT = "1401";
    private static final String ACC_DEP_ACCOUNT = "1511";
    private static final String DEP_EXP_ACCOUNT = "5208";
    private static final String CASH_ACCOUNT = "1101";
    private static final String PAYABLE_ACCOUNT = "2122";
    private static final String GAIN_ACCOUNT = "7201";
    private static final String LOSS_ACCOUNT = "7202";

    private VoucherService voucherService;
    private VoucherDao voucherDao;
    private AccountDao accountDao;
    private AdjustmentService adjustmentService;
    private FixedAssetService fixedAssetService;

    @BeforeEach
    void setUp() throws SQLException, java.io.IOException {
        DbManager.closeCurrent();
        Path testDb = Paths.get(TEST_DB_PATH);
        if (Files.exists(testDb)) {
            Files.delete(testDb);
        }
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-wal"));
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-shm"));

        SessionContext.clear();
        System.setProperty("ledger.test", "true");
        SessionContext.enableTestIdentityProvider("Amy");
        DbManager.switchDatabase(TEST_DB_PATH);

        voucherDao = new VoucherDao();
        accountDao = new AccountDao();
        voucherService = new VoucherService(voucherDao, new FiscalPeriodDao(), new AuditDao(), accountDao);
        adjustmentService = new AdjustmentService(voucherService, accountDao);
        fixedAssetService = new FixedAssetService(voucherService, accountDao, adjustmentService);
    }

    @AfterEach
    void tearDown() {
        SessionContext.clear();
        DbManager.closeCurrent();
    }

    // =========================================================================
    // helpers
    // =========================================================================

    /** 取得並過帳一筆資產（成本 120,000 分、年限 12 個月、啟用日 2026-01-01）。 */
    private FixedAsset acquireStandardAsset(String code) {
        Voucher draft = fixedAssetService.acquireAsset(code, "測試資產 " + code,
                ASSET_ACCOUNT, 120_000L, 12,
                ACC_DEP_ACCOUNT, DEP_EXP_ACCOUNT, "2026-01-01", "Amy");
        voucherService.post(draft.id(), "Bob", "測試治具歷史日期例外核准");
        return fixedAssetService.findByCode(code).orElseThrow();
    }

    /** 按月提列並過帳折舊（每月一張草稿，逐月過帳，使帳載累計數與理論數一致）。 */
    private void postMonthlyDepreciation(String assetCode, String... voucherDates) {
        for (String date : voucherDates) {
            Voucher draft = fixedAssetService.depreciateAsset(date, "Amy", assetCode);
            voucherService.post(draft.id(), "Bob", "測試治具歷史日期例外核准");
        }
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

    /** 已過帳傳票在某科目的借減貸淨額（分）。 */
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
    // F00：schema v5
    // =========================================================================

    @Test
    @DisplayName("F00: 遷移後 schema_version 為 10（v10），fixed_assets 具備處分／報廢欄位、殘值欄位且狀態含 RETIRED")
    void testF00_SchemaV5() throws SQLException {
        try (Connection conn = DbManager.get()) {
            assertEquals(10, DbManager.getSchemaVersion(conn));
            boolean hasDisposalDate = false, hasProceeds = false, hasRetiredDate = false, hasVoucherId = false;
            boolean hasSalvage = false;
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("PRAGMA table_info(fixed_assets)")) {
                while (rs.next()) {
                    switch (rs.getString("name")) {
                        case "disposal_date" -> hasDisposalDate = true;
                        case "disposal_proceeds_minor" -> hasProceeds = true;
                        case "retired_date" -> hasRetiredDate = true;
                        case "disposal_voucher_id" -> hasVoucherId = true;
                        case "salvage_value_minor" -> hasSalvage = true;
                    }
                }
            }
            assertTrue(hasDisposalDate && hasProceeds && hasRetiredDate && hasVoucherId && hasSalvage,
                    "fixed_assets 應有 disposal_date／disposal_proceeds_minor／retired_date／disposal_voucher_id／salvage_value_minor");
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT sql FROM sqlite_master WHERE type='table' AND name='fixed_assets'")) {
                assertTrue(rs.next(), "fixed_assets 表應存在");
                assertTrue(rs.getString(1).contains("RETIRED"), "status CHECK 應含 RETIRED");
                assertTrue(rs.getString(1).contains("salvage_value_minor"), "應含殘值欄位與 CHECK");
            }
            // 營業外損益科目 7201／7202 已種入科目表
            assertTrue(accountDao.findByCode("7201").isPresent(), "應有 7201 處分不動產、廠房及設備利益");
            assertTrue(accountDao.findByCode("7202").isPresent(), "應有 7202 處分不動產、廠房及設備損失");
        }
    }

    // =========================================================================
    // F01：取得
    // =========================================================================

    @Test
    @DisplayName("F01: 取得資產——同一交易建立取得草稿（借資產／貸現金）並登記主檔")
    void testF01_AcquireAssetCash() {
        Voucher draft = fixedAssetService.acquireAsset("FA-001", "辦公電腦",
                ASSET_ACCOUNT, 120_000L, 12,
                ACC_DEP_ACCOUNT, DEP_EXP_ACCOUNT, "2026-01-01", "Amy");

        assertEquals("DRAFT", draft.status());
        assertTrue(draft.isBalanced());
        assertEquals(120_000L, entryOf(draft, ASSET_ACCOUNT).debitMinor());
        assertEquals(120_000L, entryOf(draft, CASH_ACCOUNT).creditMinor());
        assertEquals(2, draft.entries().size());

        FixedAsset asset = fixedAssetService.findByCode("FA-001").orElseThrow();
        assertEquals("ACTIVE", asset.status());
        assertEquals(120_000L, asset.costMinor());
        assertEquals(12, asset.usefulLifeMonths());
        assertEquals("2026-01-01", asset.startDate());
        assertEquals(ASSET_ACCOUNT, asset.assetAccountCode());
    }

    @Test
    @DisplayName("F02: 取得資產——賒購時貸記應付帳款")
    void testF02_AcquireAssetPayable() {
        Voucher draft = fixedAssetService.acquireAsset("FA-002", "賒購設備",
                ASSET_ACCOUNT, 60_000L, 6,
                ACC_DEP_ACCOUNT, DEP_EXP_ACCOUNT, "2026-01-01", PAYABLE_ACCOUNT, "Amy");

        assertEquals("DRAFT", draft.status());
        assertEquals(60_000L, entryOf(draft, ASSET_ACCOUNT).debitMinor());
        assertEquals(60_000L, entryOf(draft, PAYABLE_ACCOUNT).creditMinor());
        assertNoEntry(draft, CASH_ACCOUNT);
        assertEquals("ACTIVE", fixedAssetService.findByCode("FA-002").orElseThrow().status());
    }

    // =========================================================================
    // F03：每月折舊
    // =========================================================================

    @Test
    @DisplayName("F03: 每月折舊——直線法月折舊額 10,000 分，借折舊費用／貸累計折舊")
    void testF03_MonthlyDepreciation() {
        acquireStandardAsset("FA-010");
        Voucher draft = fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-010");

        assertEquals("DRAFT", draft.status());
        assertEquals(10_000L, entryOf(draft, DEP_EXP_ACCOUNT).debitMinor());
        assertEquals(10_000L, entryOf(draft, ACC_DEP_ACCOUNT).creditMinor());
        assertTrue(draft.summary().contains("FA-010"));

        voucherService.post(draft.id(), "Bob", "測試治具歷史日期例外核准");
        assertEquals(10_000L, adjustmentService.accumulatedDepreciationPosted("FA-010", ACC_DEP_ACCOUNT));
    }

    @Test
    @DisplayName("F04: 每月折舊——累計提列以成本為上限，提足後拒絕再提列")
    void testF04_DepreciationCap() {
        fixedAssetService.acquireAsset("FA-011", "尾差資產",
                ASSET_ACCOUNT, 10_000L, 3,
                ACC_DEP_ACCOUNT, DEP_EXP_ACCOUNT, "2026-01-01", "Amy");
        // 月折舊 HALF_UP(10,000/3)=3,333；三個月共 9,999，剩餘 1 分
        postMonthlyDepreciation("FA-011", "2026-02-01", "2026-03-01", "2026-04-01");
        assertEquals(9_999L, adjustmentService.accumulatedDepreciationPosted("FA-011", ACC_DEP_ACCOUNT));

        Voucher last = fixedAssetService.depreciateAsset("2026-05-01", "Amy", "FA-011");
        assertEquals(1L, entryOf(last, DEP_EXP_ACCOUNT).debitMinor());
        voucherService.post(last.id(), "Bob", "測試治具歷史日期例外核准");
        assertEquals(10_000L, adjustmentService.accumulatedDepreciationPosted("FA-011", ACC_DEP_ACCOUNT));

        BusinessException be = assertThrows(BusinessException.class, () ->
                fixedAssetService.depreciateAsset("2026-06-01", "Amy", "FA-011"));
        assertTrue(be.getMessage().contains("已提足折舊"), be.getMessage());
    }

    @Test
    @DisplayName("F05: depreciateAllActiveAssets——每筆 ACTIVE 資產一張草稿，跳過已提足與月折舊為零者")
    void testF05_DepreciateAllActiveAssets() {
        acquireStandardAsset("FA-020"); // 成本 120,000、年限 12，每月 10,000
        fixedAssetService.acquireAsset("FA-021", "一年攤提完畢",
                ASSET_ACCOUNT, 10_000L, 1,
                ACC_DEP_ACCOUNT, DEP_EXP_ACCOUNT, "2026-01-01", "Amy");
        postMonthlyDepreciation("FA-021", "2026-02-01"); // 已提足 10,000
        fixedAssetService.acquireAsset("FA-022", "極小成本",
                ASSET_ACCOUNT, 10L, 100,
                ACC_DEP_ACCOUNT, DEP_EXP_ACCOUNT, "2026-01-01", "Amy"); // 月折舊 HALF_UP(0.1)=0

        List<Voucher> drafts = fixedAssetService.depreciateAllActiveAssets("2026-02-01", "Amy");

        assertEquals(1, drafts.size(), "僅 FA-020 應建立折舊草稿");
        assertTrue(drafts.get(0).summary().contains("FA-020"));
        assertEquals(10_000L, entryOf(drafts.get(0), DEP_EXP_ACCOUNT).debitMinor());
    }

    // =========================================================================
    // F06：處分（利益／損失）
    // =========================================================================

    @Test
    @DisplayName("F06: 處分有利益——價金 100,000＋累計折舊 30,000－成本 120,000＝利益 10,000")
    void testF06_DisposalWithGain() throws SQLException {
        acquireStandardAsset("FA-030");
        postMonthlyDepreciation("FA-030", "2026-02-01", "2026-03-01", "2026-04-01");

        Voucher draft = fixedAssetService.disposeAsset("FA-030", "2026-04-01", 100_000L, "Amy");

        assertEquals("DRAFT", draft.status());
        assertTrue(draft.isBalanced());
        assertEquals(100_000L, entryOf(draft, CASH_ACCOUNT).debitMinor());
        assertEquals(30_000L, entryOf(draft, ACC_DEP_ACCOUNT).debitMinor());
        assertEquals(120_000L, entryOf(draft, ASSET_ACCOUNT).creditMinor());
        assertEquals(10_000L, entryOf(draft, GAIN_ACCOUNT).creditMinor());
        assertNoEntry(draft, LOSS_ACCOUNT);

        FixedAsset asset = fixedAssetService.findByCode("FA-030").orElseThrow();
        assertEquals("DISPOSED", asset.status());
        assertEquals("2026-04-01", asset.disposalDate());
        assertEquals(100_000L, asset.disposalProceedsMinor());
        assertEquals(draft.id(), asset.disposalVoucherId());
        assertNull(asset.retiredDate());

        voucherService.post(draft.id(), "Bob", "測試治具歷史日期例外核准");
        assertEquals(0L, postedNetMinor(ASSET_ACCOUNT), "資產科目過帳後應歸零");
        assertEquals(0L, postedNetMinor(ACC_DEP_ACCOUNT), "累計折舊科目過帳後應歸零");
    }

    @Test
    @DisplayName("F07: 處分有損失——價金 50,000＋累計折舊 30,000－成本 120,000＝損失 40,000")
    void testF07_DisposalWithLoss() throws SQLException {
        acquireStandardAsset("FA-031");
        postMonthlyDepreciation("FA-031", "2026-02-01", "2026-03-01", "2026-04-01");

        Voucher draft = fixedAssetService.disposeAsset("FA-031", "2026-04-01", 50_000L, "Amy");

        assertEquals("DRAFT", draft.status());
        assertTrue(draft.isBalanced());
        assertEquals(50_000L, entryOf(draft, CASH_ACCOUNT).debitMinor());
        assertEquals(30_000L, entryOf(draft, ACC_DEP_ACCOUNT).debitMinor());
        assertEquals(40_000L, entryOf(draft, LOSS_ACCOUNT).debitMinor());
        assertEquals(120_000L, entryOf(draft, ASSET_ACCOUNT).creditMinor());
        assertNoEntry(draft, GAIN_ACCOUNT);

        FixedAsset asset = fixedAssetService.findByCode("FA-031").orElseThrow();
        assertEquals("DISPOSED", asset.status());
        assertEquals(50_000L, asset.disposalProceedsMinor());

        voucherService.post(draft.id(), "Bob", "測試治具歷史日期例外核准");
        assertEquals(0L, postedNetMinor(ASSET_ACCOUNT), "資產科目過帳後應歸零");
    }

    @Test
    @DisplayName("F08: 處分損益兩平——價金等於帳面價值時無損益分錄")
    void testF08_DisposalBreakEven() {
        acquireStandardAsset("FA-032");
        postMonthlyDepreciation("FA-032", "2026-02-01", "2026-03-01", "2026-04-01");

        // 帳面價值 90,000，價金 90,000，損益為零
        Voucher draft = fixedAssetService.disposeAsset("FA-032", "2026-04-01", 90_000L, "Amy");

        assertTrue(draft.isBalanced());
        assertNoEntry(draft, GAIN_ACCOUNT);
        assertNoEntry(draft, LOSS_ACCOUNT);
        assertEquals(3, draft.entries().size());
    }

    // =========================================================================
    // F09：報廢
    // =========================================================================

    @Test
    @DisplayName("F09: 報廢——剩餘帳面價值 90,000 全數認列損失，狀態 RETIRED")
    void testF09_Retirement() throws SQLException {
        acquireStandardAsset("FA-040");
        postMonthlyDepreciation("FA-040", "2026-02-01", "2026-03-01", "2026-04-01");

        Voucher draft = fixedAssetService.retireAsset("FA-040", "2026-04-01", "Amy");

        assertEquals("DRAFT", draft.status());
        assertTrue(draft.isBalanced());
        assertEquals(30_000L, entryOf(draft, ACC_DEP_ACCOUNT).debitMinor());
        assertEquals(90_000L, entryOf(draft, LOSS_ACCOUNT).debitMinor());
        assertEquals(120_000L, entryOf(draft, ASSET_ACCOUNT).creditMinor());
        assertNoEntry(draft, CASH_ACCOUNT);
        assertNoEntry(draft, GAIN_ACCOUNT);

        FixedAsset asset = fixedAssetService.findByCode("FA-040").orElseThrow();
        assertEquals("RETIRED", asset.status());
        assertEquals("2026-04-01", asset.retiredDate());
        assertEquals(0L, asset.disposalProceedsMinor());
        assertEquals(draft.id(), asset.disposalVoucherId());
        assertNull(asset.disposalDate());

        voucherService.post(draft.id(), "Bob", "測試治具歷史日期例外核准");
        assertEquals(0L, postedNetMinor(ASSET_ACCOUNT), "資產科目過帳後應歸零");
    }

    // =========================================================================
    // F10：耐用年限變更
    // =========================================================================

    @Test
    @DisplayName("F10: 耐用年限縮短——追補折舊 30,000（應有 60,000－已提 30,000）")
    void testF10_UsefulLifeShortenedCatchUp() {
        acquireStandardAsset("FA-050");
        postMonthlyDepreciation("FA-050", "2026-02-01", "2026-03-01", "2026-04-01");

        Voucher catchUp = fixedAssetService.changeUsefulLife("FA-050", 6, "2026-04-01", "Amy");

        assertNotNull(catchUp, "應建立追補折舊草稿");
        assertEquals("DRAFT", catchUp.status());
        assertEquals(30_000L, entryOf(catchUp, DEP_EXP_ACCOUNT).debitMinor());
        assertEquals(30_000L, entryOf(catchUp, ACC_DEP_ACCOUNT).creditMinor());
        assertTrue(catchUp.summary().contains("FA-050"));

        assertEquals(6, fixedAssetService.findByCode("FA-050").orElseThrow().usefulLifeMonths());

        voucherService.post(catchUp.id(), "Bob", "測試治具歷史日期例外核准");
        assertEquals(60_000L, adjustmentService.accumulatedDepreciationPosted("FA-050", ACC_DEP_ACCOUNT));

        FixedAssetService.BookValue bv = fixedAssetService.bookValueAt("FA-050", "2026-04-01");
        assertEquals(20_000L, bv.monthlyMinor(), "新月折舊額＝成本 120,000／6 個月");
        assertEquals(60_000L, bv.accumulatedDepreciationMinor());
        assertEquals(60_000L, bv.bookValueMinor(), "剩餘帳面價值＝新月折舊額 20,000×剩餘 3 個月");
    }

    @Test
    @DisplayName("F11: 耐用年限延長——迴轉折舊 15,000（應有 15,000－已提 30,000）")
    void testF11_UsefulLifeExtendedReversal() {
        acquireStandardAsset("FA-051");
        postMonthlyDepreciation("FA-051", "2026-02-01", "2026-03-01", "2026-04-01");

        Voucher reversal = fixedAssetService.changeUsefulLife("FA-051", 24, "2026-04-01", "Amy");

        assertNotNull(reversal, "應建立迴轉折舊草稿");
        assertEquals("DRAFT", reversal.status());
        assertEquals(15_000L, entryOf(reversal, ACC_DEP_ACCOUNT).debitMinor());
        assertEquals(15_000L, entryOf(reversal, DEP_EXP_ACCOUNT).creditMinor());

        assertEquals(24, fixedAssetService.findByCode("FA-051").orElseThrow().usefulLifeMonths());

        voucherService.post(reversal.id(), "Bob", "測試治具歷史日期例外核准");
        assertEquals(15_000L, adjustmentService.accumulatedDepreciationPosted("FA-051", ACC_DEP_ACCOUNT));

        FixedAssetService.BookValue bv = fixedAssetService.bookValueAt("FA-051", "2026-04-01");
        assertEquals(5_000L, bv.monthlyMinor(), "新月折舊額＝成本 120,000／24 個月");
        assertEquals(15_000L, bv.accumulatedDepreciationMinor());
        assertEquals(105_000L, bv.bookValueMinor(), "剩餘帳面價值＝新月折舊額 5,000×剩餘 21 個月");
    }

    @Test
    @DisplayName("F12: 耐用年限不變——追補額為零，不建立分錄，僅回傳 null")
    void testF12_UsefulLifeUnchangedNoDraft() {
        acquireStandardAsset("FA-052");
        postMonthlyDepreciation("FA-052", "2026-02-01", "2026-03-01", "2026-04-01");

        assertNull(fixedAssetService.changeUsefulLife("FA-052", 12, "2026-04-01", "Amy"));
        assertEquals(12, fixedAssetService.findByCode("FA-052").orElseThrow().usefulLifeMonths());
    }

    // =========================================================================
    // F13：拒絕情形
    // =========================================================================

    @Test
    @DisplayName("F13: 重複處分與處分後報廢皆拒絕")
    void testF13_DoubleDisposalRejected() {
        acquireStandardAsset("FA-060");
        fixedAssetService.disposeAsset("FA-060", "2026-04-01", 10_000L, "Amy");

        BusinessException be = assertThrows(BusinessException.class, () ->
                fixedAssetService.disposeAsset("FA-060", "2026-05-01", 10_000L, "Amy"));
        assertTrue(be.getMessage().contains("DISPOSED"), be.getMessage());

        BusinessException be2 = assertThrows(BusinessException.class, () ->
                fixedAssetService.retireAsset("FA-060", "2026-05-01", "Amy"));
        assertTrue(be2.getMessage().contains("DISPOSED"), be2.getMessage());
    }

    @Test
    @DisplayName("F14: 已處分資產不得再提折舊；已報廢資產不得變更耐用年限")
    void testF14_DepreciateDisposedAndChangeLifeRetiredRejected() {
        acquireStandardAsset("FA-061");
        fixedAssetService.disposeAsset("FA-061", "2026-04-01", 10_000L, "Amy");
        BusinessException be = assertThrows(BusinessException.class, () ->
                fixedAssetService.depreciateAsset("2026-05-01", "Amy", "FA-061"));
        assertTrue(be.getMessage().contains("FA-061"), be.getMessage());

        acquireStandardAsset("FA-062");
        fixedAssetService.retireAsset("FA-062", "2026-04-01", "Amy");
        BusinessException be2 = assertThrows(BusinessException.class, () ->
                fixedAssetService.changeUsefulLife("FA-062", 24, "2026-04-01", "Amy"));
        assertTrue(be2.getMessage().contains("RETIRED"), be2.getMessage());
    }

    @Test
    @DisplayName("F15: 無效輸入——負價金、年限 <= 0、處分日早於啟用日、查無資產皆拒絕")
    void testF15_InvalidInputs() {
        acquireStandardAsset("FA-070");

        assertThrows(BusinessException.class, () ->
                fixedAssetService.disposeAsset("FA-070", "2026-04-01", -1L, "Amy"));
        assertThrows(BusinessException.class, () ->
                fixedAssetService.changeUsefulLife("FA-070", 0, "2026-04-01", "Amy"));
        assertThrows(BusinessException.class, () ->
                fixedAssetService.changeUsefulLife("FA-070", -6, "2026-04-01", "Amy"));
        assertThrows(BusinessException.class, () ->
                fixedAssetService.disposeAsset("FA-070", "2025-12-31", 10_000L, "Amy"));
        assertThrows(BusinessException.class, () ->
                fixedAssetService.disposeAsset("FA-NOT-EXIST", "2026-04-01", 10_000L, "Amy"));
        assertThrows(BusinessException.class, () ->
                fixedAssetService.retireAsset("FA-NOT-EXIST", "2026-04-01", "Amy"));
        assertThrows(BusinessException.class, () ->
                fixedAssetService.bookValueAt("FA-NOT-EXIST", "2026-04-01"));
        assertThrows(BusinessException.class, () -> fixedAssetService.listAssets("BOGUS"));
    }

    // =========================================================================
    // F16：查詢與帳面價值
    // =========================================================================

    @Test
    @DisplayName("F16: listAssets／findByCode／bookValueAt 正確性（含提足上限與處分日凍結）")
    void testF16_ListQueryAndBookValue() {
        acquireStandardAsset("FA-080");
        acquireStandardAsset("FA-081");
        acquireStandardAsset("FA-082");
        fixedAssetService.disposeAsset("FA-081", "2026-04-01", 90_000L, "Amy");
        fixedAssetService.retireAsset("FA-082", "2026-04-01", "Amy");

        assertEquals(3, fixedAssetService.listAssets(null).size());
        assertEquals(3, fixedAssetService.listAssets("").size());
        assertEquals(1, fixedAssetService.listAssets("ACTIVE").size());
        assertEquals("FA-080", fixedAssetService.listAssets("ACTIVE").get(0).assetCode());
        assertEquals(1, fixedAssetService.listAssets("DISPOSED").size());
        assertEquals(1, fixedAssetService.listAssets("RETIRED").size());

        Optional<FixedAsset> found = fixedAssetService.findByCode("FA-080");
        assertTrue(found.isPresent());
        assertEquals("ACTIVE", found.get().status());
        assertTrue(fixedAssetService.findByCode("FA-NOT-EXIST").isEmpty());
        assertTrue(fixedAssetService.findByCode(null).isEmpty());

        FixedAssetService.BookValue atStart = fixedAssetService.bookValueAt("FA-080", "2026-01-01");
        assertEquals(0, atStart.elapsedMonths());
        assertEquals(0L, atStart.accumulatedDepreciationMinor());
        assertEquals(120_000L, atStart.bookValueMinor());
        assertEquals(10_000L, atStart.monthlyMinor());

        FixedAssetService.BookValue atApr = fixedAssetService.bookValueAt("FA-080", "2026-04-01");
        assertEquals(3, atApr.elapsedMonths());
        assertEquals(30_000L, atApr.accumulatedDepreciationMinor());
        assertEquals(90_000L, atApr.bookValueMinor());

        FixedAssetService.BookValue capped = fixedAssetService.bookValueAt("FA-080", "2027-06-01");
        assertEquals(120_000L, capped.accumulatedDepreciationMinor(), "累計折舊以成本為上限");
        assertEquals(0L, capped.bookValueMinor());

        // 已處分資產以處分日凍結：2026-04-01 後的帳面價值不再變動
        FixedAssetService.BookValue frozen = fixedAssetService.bookValueAt("FA-081", "2026-12-01");
        assertEquals(30_000L, frozen.accumulatedDepreciationMinor());
        assertEquals(90_000L, frozen.bookValueMinor());
    }

    // =========================================================================
    // F17–F19：漏提／多提月份的 true-up（2026-12-10 追蹤補強）
    // =========================================================================

    @Test
    @DisplayName("F17: 處分時有漏提月份——累計折舊僅沖銷已過帳數，差額以折舊費用補提，處分後累計折舊歸零")
    void testF17_DisposalWithMissedMonthsTrueUp() throws SQLException {
        acquireStandardAsset("FA-090"); // 成本 120,000、年限 12，每月 10,000
        postMonthlyDepreciation("FA-090", "2026-02-01"); // 僅提列 1 個月 10,000
        // 2026-04-01 理論累計 30,000，漏提 20,000；價金 100,000，理論帳面價值 90,000，利益 10,000
        Voucher draft = fixedAssetService.disposeAsset("FA-090", "2026-04-01", 100_000L, "Amy");

        assertEquals("DRAFT", draft.status());
        assertTrue(draft.isBalanced());
        assertEquals(100_000L, entryOf(draft, CASH_ACCOUNT).debitMinor());
        assertEquals(10_000L, entryOf(draft, ACC_DEP_ACCOUNT).debitMinor(),
                "累計折舊僅沖銷已過帳數 10,000，不得以理論數 30,000 沖銷（否則科目出現借方餘額）");
        assertEquals(20_000L, entryOf(draft, DEP_EXP_ACCOUNT).debitMinor(),
                "漏提的 20,000 應以折舊費用補提，而非埋入處分損益");
        assertEquals(120_000L, entryOf(draft, ASSET_ACCOUNT).creditMinor());
        assertEquals(10_000L, entryOf(draft, GAIN_ACCOUNT).creditMinor(),
                "處分利益仍按理論帳面價值衡量（100,000＋30,000－120,000）");
        assertNoEntry(draft, LOSS_ACCOUNT);
        assertTrue(draft.summary().contains("補提漏提折舊"));

        voucherService.post(draft.id(), "Bob", "測試治具歷史日期例外核准");
        assertEquals(0L, postedNetMinor(ACC_DEP_ACCOUNT), "處分過帳後累計折舊科目應歸零");
        assertEquals(0L, postedNetMinor(ASSET_ACCOUNT), "處分過帳後資產科目應歸零");
        assertEquals(30_000L, postedNetMinor(DEP_EXP_ACCOUNT),
                "折舊費用合計應等於理論累計折舊 30,000（已提 10,000＋補提 20,000）");
    }

    @Test
    @DisplayName("F18: 報廢時有漏提月份——漏提差額以折舊費用補提，剩餘帳面價值認列損失，報廢後累計折舊歸零")
    void testF18_RetirementWithMissedMonthsTrueUp() throws SQLException {
        acquireStandardAsset("FA-091");
        postMonthlyDepreciation("FA-091", "2026-02-01"); // 僅提列 1 個月 10,000

        Voucher draft = fixedAssetService.retireAsset("FA-091", "2026-04-01", "Amy");

        assertTrue(draft.isBalanced());
        assertEquals(10_000L, entryOf(draft, ACC_DEP_ACCOUNT).debitMinor());
        assertEquals(20_000L, entryOf(draft, DEP_EXP_ACCOUNT).debitMinor(),
                "漏提的 20,000 應以折舊費用補提");
        assertEquals(90_000L, entryOf(draft, LOSS_ACCOUNT).debitMinor(),
                "報廢損失為理論帳面價值 90,000（非 110,000）");
        assertEquals(120_000L, entryOf(draft, ASSET_ACCOUNT).creditMinor());
        assertNoEntry(draft, CASH_ACCOUNT);
        assertNoEntry(draft, GAIN_ACCOUNT);

        voucherService.post(draft.id(), "Bob", "測試治具歷史日期例外核准");
        assertEquals(0L, postedNetMinor(ACC_DEP_ACCOUNT), "報廢過帳後累計折舊科目應歸零");
        assertEquals(0L, postedNetMinor(ASSET_ACCOUNT), "報廢過帳後資產科目應歸零");
        assertEquals(30_000L, postedNetMinor(DEP_EXP_ACCOUNT), "折舊費用合計應等於理論累計折舊 30,000");
    }

    @Test
    @DisplayName("F19: 耐用年限變更時有漏提月份——追補額以已過帳累計數為準，過帳後累計數等於新年限應有數")
    void testF19_UsefulLifeChangeWithMissedMonths() {
        acquireStandardAsset("FA-092");
        postMonthlyDepreciation("FA-092", "2026-02-01"); // 僅提列 1 個月 10,000

        // 新年限 6 個月，2026-04-01 應有累計 20,000×3＝60,000；
        // 以已過帳 10,000 為已提列數，追補 50,000（舊算法以理論 30,000 計，僅追補 30,000）
        Voucher catchUp = fixedAssetService.changeUsefulLife("FA-092", 6, "2026-04-01", "Amy");

        assertNotNull(catchUp, "應建立追補折舊草稿");
        assertTrue(catchUp.isBalanced());
        assertEquals(50_000L, entryOf(catchUp, DEP_EXP_ACCOUNT).debitMinor());
        assertEquals(50_000L, entryOf(catchUp, ACC_DEP_ACCOUNT).creditMinor());

        voucherService.post(catchUp.id(), "Bob", "測試治具歷史日期例外核准");
        assertEquals(60_000L, adjustmentService.accumulatedDepreciationPosted("FA-092", ACC_DEP_ACCOUNT),
                "過帳後累計折舊應等於新年限應有數 60,000");
    }

    // =========================================================================
    // F20–F23：估計殘值（v6）
    // =========================================================================

    /** 取得一筆含殘值的資產：成本 120,000、殘值 20,000、年限 10 個月，月折舊 10,000。 */
    private FixedAsset acquireSalvageAsset(String code) {
        Voucher draft = fixedAssetService.acquireAsset(code, "含殘值資產 " + code,
                ASSET_ACCOUNT, 120_000L, 20_000L, 10,
                ACC_DEP_ACCOUNT, DEP_EXP_ACCOUNT, "2026-01-01", "Amy");
        voucherService.post(draft.id(), "Bob", "測試治具歷史日期例外核准");
        return fixedAssetService.findByCode(code).orElseThrow();
    }

    @Test
    @DisplayName("F20: 殘值資產每月折舊以可折舊總額（成本−殘值）計提，帳面價值最低為殘值")
    void testF20_SalvageMonthlyDepreciation() {
        FixedAsset asset = acquireSalvageAsset("FA-100");
        assertEquals(20_000L, asset.salvageValueMinor());

        FixedAssetService.BookValue atStart = fixedAssetService.bookValueAt("FA-100", "2026-01-01");
        assertEquals(10_000L, atStart.monthlyMinor(), "月折舊＝(120,000−20,000)÷10＝10,000");
        assertEquals(120_000L, atStart.bookValueMinor());

        FixedAssetService.BookValue atApr = fixedAssetService.bookValueAt("FA-100", "2026-04-01");
        assertEquals(3, atApr.elapsedMonths());
        assertEquals(30_000L, atApr.accumulatedDepreciationMinor());
        assertEquals(90_000L, atApr.bookValueMinor());

        // 提足後帳面價值停在殘值 20,000，不再下降
        FixedAssetService.BookValue capped = fixedAssetService.bookValueAt("FA-100", "2027-06-01");
        assertEquals(100_000L, capped.accumulatedDepreciationMinor(), "累計折舊以可折舊總額 100,000 為上限");
        assertEquals(20_000L, capped.bookValueMinor(), "帳面價值最低為殘值 20,000");

        // 實際提列一張折舊草稿亦為月折舊 10,000
        Voucher draft = fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-100");
        assertEquals(10_000L, entryOf(draft, DEP_EXP_ACCOUNT).debitMinor());
        assertEquals(10_000L, entryOf(draft, ACC_DEP_ACCOUNT).creditMinor());
    }

    @Test
    @DisplayName("F21: 殘值資產提足後不得再提列（depreciateAllActiveAssets 跳過）")
    void testF21_SalvageFullyDepreciatedSkipped() {
        acquireSalvageAsset("FA-101");
        // 10 個月提足可折舊總額 100,000
        postMonthlyDepreciation("FA-101",
                "2026-02-01", "2026-03-01", "2026-04-01", "2026-05-01", "2026-06-01",
                "2026-07-01", "2026-08-01", "2026-09-01", "2026-10-01", "2026-11-01");
        assertEquals(100_000L, adjustmentService.accumulatedDepreciationPosted("FA-101", ACC_DEP_ACCOUNT));
        assertEquals(20_000L, fixedAssetService.bookValueAt("FA-101", "2026-11-01").bookValueMinor());

        assertThrows(BusinessException.class,
                () -> fixedAssetService.depreciateAsset("2026-12-01", "Amy", "FA-101"),
                "已提足可折舊總額不得再提列");
        assertTrue(fixedAssetService.depreciateAllActiveAssets("2026-12-01", "Amy").isEmpty(),
                "提足資產應被跳過");
    }

    @Test
    @DisplayName("F22: 殘值資產處分——處分損益入 7201／7202 營業外科目，不再經 4201／5301")
    void testF22_SalvageDisposalGoesToNonOperating() throws SQLException {
        acquireSalvageAsset("FA-102");
        postMonthlyDepreciation("FA-102", "2026-02-01", "2026-03-01", "2026-04-01"); // 累計 30,000
        // 帳面價值 90,000，價金 100,000 → 利益 10,000 應入 7201
        Voucher draft = fixedAssetService.disposeAsset("FA-102", "2026-04-01", 100_000L, "Amy");
        assertTrue(draft.isBalanced());
        assertEquals(10_000L, entryOf(draft, GAIN_ACCOUNT).creditMinor(), "處分利益應入 7201 營業外收益");
        assertNoEntry(draft, LOSS_ACCOUNT);
        assertNoEntry(draft, "4201");
        assertNoEntry(draft, "5301");
        voucherService.post(draft.id(), "Bob", "測試治具歷史日期例外核准");

        // 報廢：提足可折舊總額後帳面價值停在殘值 20,000，報廢損失即為殘值，入 7202
        acquireSalvageAsset("FA-103");
        postMonthlyDepreciation("FA-103",
                "2026-02-01", "2026-03-01", "2026-04-01", "2026-05-01", "2026-06-01",
                "2026-07-01", "2026-08-01", "2026-09-01", "2026-10-01", "2026-11-01");
        Voucher retired = fixedAssetService.retireAsset("FA-103", "2026-11-01", "Amy");
        assertEquals(20_000L, entryOf(retired, LOSS_ACCOUNT).debitMinor(),
                "提足後帳面價值為殘值 20,000，報廢損失即為 20,000（無殘值時損失為 0），應入 7202");
        assertNoEntry(retired, "5301");
        voucherService.post(retired.id(), "Bob", "測試治具歷史日期例外核准");
        assertEquals(0L, postedNetMinor(ACC_DEP_ACCOUNT), "報廢過帳後累計折舊科目應歸零");
    }

    @Test
    @DisplayName("F23: 殘值須 >= 0 且 < 成本，否則拒絕登記／取得")
    void testF23_SalvageValidation() {
        assertThrows(BusinessException.class, () ->
                fixedAssetService.acquireAsset("FA-104", "殘值等於成本",
                        ASSET_ACCOUNT, 120_000L, 120_000L, 10,
                        ACC_DEP_ACCOUNT, DEP_EXP_ACCOUNT, "2026-01-01", "Amy"),
                "殘值等於成本（可折舊總額為 0）應拒絕");
        assertThrows(BusinessException.class, () ->
                fixedAssetService.acquireAsset("FA-105", "殘值大於成本",
                        ASSET_ACCOUNT, 120_000L, 130_000L, 10,
                        ACC_DEP_ACCOUNT, DEP_EXP_ACCOUNT, "2026-01-01", "Amy"),
                "殘值大於成本應拒絕");
        assertThrows(BusinessException.class, () ->
                fixedAssetService.acquireAsset("FA-106", "殘值為負",
                        ASSET_ACCOUNT, 120_000L, -1L, 10,
                        ACC_DEP_ACCOUNT, DEP_EXP_ACCOUNT, "2026-01-01", "Amy"),
                "殘值為負應拒絕");
        assertTrue(fixedAssetService.findByCode("FA-104").isEmpty(), "驗證失敗不得留下主檔");
    }

    // =========================================================================
    // F24–F28：Batch B（正確性）——資產編號 LIKE 誤計與重複提列防線
    // =========================================================================

    @Test
    @DisplayName("F24: 資產編號前綴不得誤計——FA-001 不計 FA-0010 的折舊；萬用字元須跳脫")
    void testF24_AssetCodePrefixNoCrossCount() {
        // 第一組：FA-001／FA-0010，僅提列 FA-0010
        acquireStandardAsset("FA-001");
        acquireStandardAsset("FA-0010");
        postMonthlyDepreciation("FA-0010", "2026-02-01");
        assertEquals(0L, adjustmentService.accumulatedDepreciationPosted("FA-001", ACC_DEP_ACCOUNT),
                "FA-001 未提列，FA-0010 的折舊不得誤計入 FA-001");
        assertEquals(10_000L, adjustmentService.accumulatedDepreciationPosted("FA-0010", ACC_DEP_ACCOUNT),
                "FA-0010 的折舊應正確計入");

        // 第二組：FA-002／FA-0020，僅提列 FA-0020
        acquireStandardAsset("FA-002");
        acquireStandardAsset("FA-0020");
        postMonthlyDepreciation("FA-0020", "2026-02-01");
        assertEquals(0L, adjustmentService.accumulatedDepreciationPosted("FA-002", ACC_DEP_ACCOUNT),
                "FA-002 未提列，FA-0020 的折舊不得誤計入 FA-002");
        assertEquals(10_000L, adjustmentService.accumulatedDepreciationPosted("FA-0020", ACC_DEP_ACCOUNT));

        // 萬用字元跳脫：FA_005 的底線在 LIKE 為萬用字元，未跳脫會誤 match FA-005
        acquireStandardAsset("FA-005");
        acquireStandardAsset("FA_005");
        postMonthlyDepreciation("FA-005", "2026-02-01");
        assertEquals(0L, adjustmentService.accumulatedDepreciationPosted("FA_005", ACC_DEP_ACCOUNT),
                "FA_005 未提列，FA-005 的折舊不得因底線萬用字元誤計入 FA_005");
        assertEquals(10_000L, adjustmentService.accumulatedDepreciationPosted("FA-005", ACC_DEP_ACCOUNT));
        postMonthlyDepreciation("FA_005", "2026-03-01");
        assertEquals(10_000L, adjustmentService.accumulatedDepreciationPosted("FA_005", ACC_DEP_ACCOUNT),
                "FA_005 三月折舊應正確計入");
        assertEquals(10_000L, adjustmentService.accumulatedDepreciationPosted("FA-005", ACC_DEP_ACCOUNT),
                "FA-005 的累計數不應被 FA_005 的提列影響");
    }

    @Test
    @DisplayName("F25: 處分 true-up 仍正確——處分 FA-0010 不影響 FA-001 的累計數，處分後 FA-0010 累計歸零")
    void testF25_DisposalTrueUpNoCrossCount() {
        acquireStandardAsset("FA-001");
        acquireStandardAsset("FA-0010");
        postMonthlyDepreciation("FA-001", "2026-02-01");
        postMonthlyDepreciation("FA-0010", "2026-02-01");

        // 2026-04-01 處分 FA-0010：理論累計 30,000（3 個月），已過帳 10,000，
        // 補提 20,000；價金 100,000＋理論累計 30,000－成本 120,000＝利益 10,000
        Voucher draft = fixedAssetService.disposeAsset("FA-0010", "2026-04-01", 100_000L, "Amy");
        assertTrue(draft.isBalanced());
        assertEquals(100_000L, entryOf(draft, CASH_ACCOUNT).debitMinor());
        assertEquals(10_000L, entryOf(draft, ACC_DEP_ACCOUNT).debitMinor());
        assertEquals(20_000L, entryOf(draft, DEP_EXP_ACCOUNT).debitMinor(),
                "漏提的 20,000 應以折舊費用補提");
        assertEquals(120_000L, entryOf(draft, ASSET_ACCOUNT).creditMinor());
        assertEquals(10_000L, entryOf(draft, GAIN_ACCOUNT).creditMinor());

        voucherService.post(draft.id(), "Bob", "測試治具歷史日期例外核准");
        assertEquals(0L, adjustmentService.accumulatedDepreciationPosted("FA-0010", ACC_DEP_ACCOUNT),
                "處分過帳後 FA-0010 的累計折舊應歸零（處分分錄沖銷已提列數）");
        assertEquals(10_000L, adjustmentService.accumulatedDepreciationPosted("FA-001", ACC_DEP_ACCOUNT),
                "處分 FA-0010 不得影響 FA-001 的累計數");
    }

    @Test
    @DisplayName("F26: 同一資產同月重複提列應拒絕——草稿建立與過帳兩道防線皆攔截")
    void testF26_DuplicateMonthlyDepreciationRejected() {
        // 草稿防線：二月已過帳後，同月再建草稿即拒絕
        acquireStandardAsset("FA-110");
        postMonthlyDepreciation("FA-110", "2026-02-01");
        BusinessException be = assertThrows(BusinessException.class, () ->
                fixedAssetService.depreciateAsset("2026-02-15", "Amy", "FA-110"));
        assertTrue(be.getMessage().contains("重複提列"), "拒絕訊息應指明重複提列，實際訊息: " + be.getMessage());

        // 過帳防線：兩張三月草稿皆在未過帳狀態下建立，過帳第一張後第二張須被攔截
        acquireStandardAsset("FA-111");
        Voucher first = fixedAssetService.depreciateAsset("2026-03-01", "Amy", "FA-111");
        Voucher second = fixedAssetService.depreciateAsset("2026-03-05", "Amy", "FA-111");
        voucherService.post(first.id(), "Bob", "測試治具歷史日期例外核准");
        BusinessException be2 = assertThrows(BusinessException.class, () ->
                voucherService.post(second.id(), "Bob", "測試治具歷史日期例外核准"));
        assertTrue(be2.getMessage().contains("重複提列"), "過帳時拒絕訊息應指明重複提列，實際訊息: " + be2.getMessage());
        assertEquals(10_000L, adjustmentService.accumulatedDepreciationPosted("FA-111", ACC_DEP_ACCOUNT),
                "第二張被攔截後累計數應仍為第一張的 10,000");
    }

    @Test
    @DisplayName("F27: 不同月份提列應放行——二月、三月各一張皆可過帳")
    void testF27_DifferentMonthDepreciationAllowed() {
        acquireStandardAsset("FA-112");
        postMonthlyDepreciation("FA-112", "2026-02-01", "2026-03-01");
        assertEquals(20_000L, adjustmentService.accumulatedDepreciationPosted("FA-112", ACC_DEP_ACCOUNT));
    }

    @Test
    @DisplayName("F28: 作廢或沖銷後的同月折舊不阻擋重提——VOID 草稿與已沖銷原分錄皆不計入")
    void testF28_VoidedOrReversedDepreciationDoesNotBlock() {
        // VOID：草稿作廢後從未過帳，同月重建草稿應放行
        acquireStandardAsset("FA-113");
        Voucher draft = fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-113");
        voucherService.voidDraft(draft.id(), "作廢測試", "Bob");
        Voucher rebuilt = fixedAssetService.depreciateAsset("2026-02-15", "Amy", "FA-113");
        voucherService.post(rebuilt.id(), "Bob", "測試治具歷史日期例外核准");
        assertEquals(10_000L, adjustmentService.accumulatedDepreciationPosted("FA-113", ACC_DEP_ACCOUNT));

        // 沖銷：二月折舊過帳後以紅字沖銷（Bob 發起、David 過帳），同月重提應放行
        acquireStandardAsset("FA-114");
        Voucher feb = fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-114");
        voucherService.post(feb.id(), "Bob", "測試治具歷史日期例外核准");
        assertEquals(10_000L, adjustmentService.accumulatedDepreciationPosted("FA-114", ACC_DEP_ACCOUNT));
        Voucher reversal = voucherService.reverse(feb.id(), "二月折舊更正重提", "Bob");
        voucherService.post(reversal.id(), "David", "測試治具歷史日期例外核准");
        assertEquals(0L, adjustmentService.accumulatedDepreciationPosted("FA-114", ACC_DEP_ACCOUNT),
                "已沖銷的折舊不應再計入已提列累計數");
        Voucher retried = fixedAssetService.depreciateAsset("2026-02-20", "Amy", "FA-114");
        voucherService.post(retried.id(), "Bob", "測試治具歷史日期例外核准");
        assertEquals(10_000L, adjustmentService.accumulatedDepreciationPosted("FA-114", ACC_DEP_ACCOUNT),
                "沖銷後重提的二月折舊應正確計入");
    }

    @Test
    @DisplayName("F29: C4 資產清單唯讀檢視——listAssets 提供全部欄位（含用量型預估總量）且 system-tab 接線一致")
    void testF29_AssetListViewDataAndWiring() throws Exception {
        acquireStandardAsset("FA-120");
        acquireStandardAsset("FA-121");
        fixedAssetService.changeDepreciationMethod("FA-121", "UNITS_OF_PRODUCTION",
                "2026-02-01", "Bob", 10_000L);

        List<FixedAsset> all = fixedAssetService.listAssets(null);
        assertEquals(2, all.size());
        FixedAsset straight = all.get(0);
        assertEquals("FA-120", straight.assetCode());
        assertEquals("測試資產 FA-120", straight.name());
        assertEquals(ASSET_ACCOUNT, straight.assetAccountCode());
        assertEquals(120_000L, straight.costMinor());
        assertEquals(0L, straight.salvageValueMinor());
        assertEquals(12, straight.usefulLifeMonths());
        assertEquals("2026-01-01", straight.startDate());
        assertEquals("ACTIVE", straight.status());
        assertEquals("直線法", straight.depreciationMethodName());
        assertNull(straight.estimatedTotalForCurrentMethod(), "非用量型不列預估總量");

        FixedAsset usage = all.get(1);
        assertEquals("FA-121", usage.assetCode());
        assertEquals("生產數量法", usage.depreciationMethodName());
        assertEquals(10_000L, usage.estimatedTotalForCurrentMethod(),
                "用量型清單應列主檔預估總量");
        assertEquals(2, fixedAssetService.listAssets("ACTIVE").size());
        assertEquals(0, fixedAssetService.listAssets("DISPOSED").size());

        // FXML 靜態接線：資產清單區塊 fx:id／onAction 與 SystemTabController 對應
        String fxml;
        try (java.io.InputStream is = getClass().getResourceAsStream("/fxml/system-tab.fxml")) {
            assertNotNull(is, "system-tab.fxml 應在 classpath");
            fxml = new String(is.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        Class<?> controller = Class.forName("com.ledger.controller.system.SystemTabController");
        for (String fxId : List.of("assetStatusFilterCombo", "refreshAssetListButton",
                "assetListHint", "assetTable", "colAssetCode", "colAssetName",
                "colAssetAccount", "colAssetCost", "colAssetSalvage", "colAssetLife",
                "colAssetStartDate", "colAssetStatus", "colAssetMethod",
                "colAssetEstimatedTotal")) {
            assertTrue(fxml.contains("fx:id=\"" + fxId + "\""),
                    "system-tab.fxml 應含 fx:id " + fxId);
            var field = controller.getDeclaredField(fxId);
            assertNotNull(field.getAnnotation(javafx.fxml.FXML.class),
                    fxId + " 應為 @FXML 欄位");
        }
        assertTrue(fxml.contains("onAction=\"#onRefreshAssetList\""),
                "system-tab.fxml 應含 onAction #onRefreshAssetList");
        assertNotNull(controller.getDeclaredMethod("onRefreshAssetList"));
    }
}
