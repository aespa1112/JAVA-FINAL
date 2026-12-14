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
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P1-02：固定資產折舊方法測試（v9）。
 *
 * <p>本測試檔使用獨立測試庫 {@code data/test_depreciation_method.db}。
 * 金額以「分」計（1 元 = 100 分）。制單人 Amy（MAKER），審核人 Bob（CHECKER）。
 * 期望金額皆以各方法公式獨立試算（見各測試註解），非直接複誦被測程式的
 * 中間值；定率／年數合計的逐月金額以 HALF_UP 逐月四捨五入為準。</p>
 */
public class DepreciationMethodTest {

    private static final String TEST_DB_PATH = "data/test_depreciation_method.db";

    private static final String ASSET_ACCOUNT = "1401";
    private static final String ACC_DEP_ACCOUNT = "1511";
    private static final String DEP_EXP_ACCOUNT = "5208";
    private static final String CASH_ACCOUNT = "1101";
    private static final String GAIN_ACCOUNT = "7201";
    private static final String LOSS_ACCOUNT = "7202";

    private VoucherService voucherService;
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

        accountDao = new AccountDao();
        voucherService = new VoucherService(new VoucherDao(), new FiscalPeriodDao(), new AuditDao(), accountDao);
        adjustmentService = new AdjustmentService(voucherService, accountDao);
        fixedAssetService = new FixedAssetService(voucherService, accountDao, adjustmentService);
    }

    @AfterEach
    void tearDown() {
        SessionContext.clear();
        DbManager.closeCurrent();
    }

    /** 過帳（CHECKER 例外理由版）：本檔固定資產皆為 2026-01..2026-04 歷史日期，
     * 依 P1-04 登帳期限規則（商會法第 34 條，逾兩個月須 CHECKER 例外理由）一律
     * 以例外理由過帳；理由寫入審計紀錄。 */
    private static final String POST_EXCEPTION_REASON = "測試例外：歷史日期傳票（2026 年固定資產測試資料）";

    private void post(Voucher draft) {
        voucherService.post(draft.id(), "Bob", POST_EXCEPTION_REASON);
    }


    // =========================================================================
    // helpers
    // =========================================================================

    /** 以指定方法取得資產（成本、殘值、年限、啟用日皆由呼叫端指定，現金支付）。 */
    private FixedAsset acquireWithMethod(String code, long costMinor, long salvageMinor,
                                         int usefulLifeMonths, String method) {
        Voucher draft = fixedAssetService.acquireAsset(code, "測試資產 " + code,
                ASSET_ACCOUNT, costMinor, salvageMinor, usefulLifeMonths,
                ACC_DEP_ACCOUNT, DEP_EXP_ACCOUNT, "2026-01-01", "1101", "Amy", method);
        post(draft);
        return fixedAssetService.findByCode(code).orElseThrow();
    }

    private void postMonthlyDepreciation(String assetCode, String... voucherDates) {
        for (String date : voucherDates) {
            Voucher draft = fixedAssetService.depreciateAsset(date, "Amy", assetCode);
            post(draft);
        }
    }

    private void postMonthlyDepreciation(String assetCode, BigDecimal usage,
                                         BigDecimal estimatedTotal, String... voucherDates) {
        for (String date : voucherDates) {
            Voucher draft = fixedAssetService.depreciateAsset(date, "Amy", assetCode,
                    usage, estimatedTotal);
            post(draft);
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

    /** 自啟用日 2026-01-01 起第 k 張月折舊草稿的日期（k 自 1 起）。 */
    private static String monthDate(int k) {
        return LocalDate.of(2026, 1, 1).plusMonths(k).toString();
    }

    // =========================================================================
    // M01：舊資產／舊 overload 預設直線法
    // =========================================================================

    @Test
    @DisplayName("M01: 舊 overload 取得資產預設直線法，月提 10,000 分，摘要標明直線法")
    void testM01_DefaultStraightLine() {
        Voucher draft = fixedAssetService.acquireAsset("FA-M01", "預設方法資產",
                ASSET_ACCOUNT, 120_000L, 12,
                ACC_DEP_ACCOUNT, DEP_EXP_ACCOUNT, "2026-01-01", "Amy");
        post(draft);

        FixedAsset asset = fixedAssetService.findByCode("FA-M01").orElseThrow();
        assertEquals("STRAIGHT_LINE", asset.depreciationMethod());
        assertEquals(FixedAsset.DepreciationMethod.STRAIGHT_LINE, asset.depreciationMethodEnum());
        assertEquals("直線法", asset.depreciationMethodName());

        Voucher dep = fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-M01");
        assertEquals(10_000L, entryOf(dep, DEP_EXP_ACCOUNT).debitMinor());
        assertTrue(dep.summary().contains("直線法"), "摘要應標明方法名稱，實際摘要：" + dep.summary());
        assertTrue(dep.summary().contains("FA-M01"));
        post(dep);
        assertEquals(10_000L, adjustmentService.accumulatedDepreciationPosted("FA-M01", ACC_DEP_ACCOUNT));
    }

    @Test
    @DisplayName("M01b: 未知方法代號應拒絕（取得與登記皆然），不靜默 fallback")
    void testM01b_UnknownMethodRejected() {
        assertThrows(BusinessException.class, () ->
                fixedAssetService.acquireAsset("FA-M01B", "未知方法資產",
                        ASSET_ACCOUNT, 120_000L, 0L, 12,
                        ACC_DEP_ACCOUNT, DEP_EXP_ACCOUNT, "2026-01-01", "1101", "Amy", "BOGUS"));
        assertTrue(fixedAssetService.findByCode("FA-M01B").isEmpty(), "驗證失敗不得留下主檔");
        assertThrows(BusinessException.class, () ->
                adjustmentService.registerAsset("FA-M01C", "未知方法資產",
                        ASSET_ACCOUNT, 120_000L, 0L, 12,
                        ACC_DEP_ACCOUNT, DEP_EXP_ACCOUNT, "2026-01-01", "NO_SUCH_METHOD"));
    }

    @Test
    @DisplayName("M01c: 平均法即直線法（平均年限法），代號 AVERAGE 對應 STRAIGHT_LINE")
    void testM01c_AverageMethodIsStraightLine() {
        assertEquals(FixedAsset.DepreciationMethod.STRAIGHT_LINE,
                FixedAsset.DepreciationMethod.fromCode("AVERAGE"));
        assertEquals(FixedAsset.DepreciationMethod.STRAIGHT_LINE,
                FixedAsset.DepreciationMethod.fromCode("average"));
        Voucher draft = fixedAssetService.acquireAsset("FA-M01D", "平均法資產",
                ASSET_ACCOUNT, 120_000L, 0L, 12,
                ACC_DEP_ACCOUNT, DEP_EXP_ACCOUNT, "2026-01-01", "1101", "Amy", "AVERAGE");
        post(draft);
        FixedAsset asset = fixedAssetService.findByCode("FA-M01D").orElseThrow();
        assertEquals("STRAIGHT_LINE", asset.depreciationMethod());
    }

    // =========================================================================
    // M02：定率遞減法（成本 120,000、殘值 20,000、60 個月）
    // =========================================================================

    @Test
    @DisplayName("M02: 定率遞減法——定率 30.11728812%，首三月 3,012／2,936／2,862，帳面價值正確")
    void testM02_DecliningBalance() {
        // 定率＝1−(20,000÷120,000)^(1÷5)＝1−(1/6)^0.2＝0.3011728812
        assertEquals(new BigDecimal("0.3011728812"),
                AdjustmentService.decliningBalanceRate(120_000L, 20_000L, 60));

        acquireWithMethod("FA-M02", 120_000L, 20_000L, 60, "DECLINING_BALANCE");

        Voucher m1 = fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-M02");
        assertEquals(3_012L, entryOf(m1, DEP_EXP_ACCOUNT).debitMinor(),
                "首月＝120,000×0.3011728812÷12＝3,011.7→3,012");
        assertTrue(m1.summary().contains("定率遞減法"), "摘要應標明定率遞減法，實際摘要：" + m1.summary());
        post(m1);

        Voucher m2 = fixedAssetService.depreciateAsset("2026-03-01", "Amy", "FA-M02");
        assertEquals(2_936L, entryOf(m2, DEP_EXP_ACCOUNT).debitMinor(),
                "次月＝116,988×0.3011728812÷12＝2,936.4→2,936");
        post(m2);

        Voucher m3 = fixedAssetService.depreciateAsset("2026-04-01", "Amy", "FA-M02");
        assertEquals(2_862L, entryOf(m3, DEP_EXP_ACCOUNT).debitMinor(),
                "第三月＝114,052×0.3011728812÷12＝2,862.5→2,862");
        post(m3);

        assertEquals(8_810L, adjustmentService.accumulatedDepreciationPosted("FA-M02", ACC_DEP_ACCOUNT));
        FixedAssetService.BookValue bv = fixedAssetService.bookValueAt("FA-M02", "2026-04-01");
        assertEquals(8_810L, bv.accumulatedDepreciationMinor());
        assertEquals(111_190L, bv.bookValueMinor());
        assertEquals(2_791L, bv.monthlyMinor(),
                "下月（五月）提列額＝111,190×0.3011728812÷12＝2,790.7→2,791");
    }

    // =========================================================================
    // M03：定率遞減法殘值為 0＋末年提足（成本 120,000、殘值 0、24 個月）
    // =========================================================================

    @Test
    @DisplayName("M03: 定率遞減法殘值為 0——定率為 1，末年改按剩餘額平均提足，24 個月恰提足 120,000")
    void testM03_DecliningBalanceZeroSalvageFinalYearTopUp() {
        assertEquals(BigDecimal.ONE,
                AdjustmentService.decliningBalanceRate(120_000L, 0L, 24),
                "殘值為 0 時定率為 1（每月＝期初帳面價值÷12），不另設假設殘值");
        acquireWithMethod("FA-M03", 120_000L, 0L, 24, "DECLINING_BALANCE");

        long[] expected = new long[25];
        expected[1] = 10_000L; // 120,000÷12
        expected[2] = 9_167L;  // 110,000÷12＝9,166.7→9,167
        expected[12] = 3_840L; // 第 12 個月仍按帳面價值÷12
        expected[13] = 3_520L; // 進入末年：剩餘 42,239÷12＝3,519.9→3,520
        expected[23] = 3_520L;
        expected[24] = 3_519L; // 末月提足剩餘額
        for (int k = 1; k <= 24; k++) {
            Voucher draft = fixedAssetService.depreciateAsset(monthDate(k), "Amy", "FA-M03");
            if (expected[k] != 0) {
                assertEquals(expected[k], entryOf(draft, DEP_EXP_ACCOUNT).debitMinor(),
                        "第 " + k + " 個月提列額不符");
            }
            post(draft);
        }
        assertEquals(120_000L, adjustmentService.accumulatedDepreciationPosted("FA-M03", ACC_DEP_ACCOUNT));
        assertEquals(0L, fixedAssetService.bookValueAt("FA-M03", "2028-01-01").bookValueMinor(),
                "提足後帳面價值為殘值 0");
        BusinessException be = assertThrows(BusinessException.class, () ->
                fixedAssetService.depreciateAsset("2028-02-01", "Amy", "FA-M03"));
        assertTrue(be.getMessage().contains("已提足折舊"), be.getMessage());
    }

    // =========================================================================
    // M04：年數合計法（成本 120,000、殘值 0、36 個月）
    // =========================================================================

    @Test
    @DisplayName("M04: 年數合計法——年數合計 6，第 1 年每月 5,000、第 2 年 3,333、第 3 年 1,667，末月提足")
    void testM04_SumOfYearsDigits() {
        acquireWithMethod("FA-M04", 120_000L, 0L, 36, "SUM_OF_YEARS_DIGITS");

        long[] expected = new long[37];
        expected[1] = 5_000L;  // 第 1 年：年折舊 120,000×3/6＝60,000，每月 5,000
        expected[12] = 5_000L; // 第 1 年第 12 個月仍為 5,000（年度切換於第 13 個月）
        expected[13] = 3_333L; // 第 2 年：年折舊 120,000×2/6＝40,000，每月 3,333.3→3,333
        expected[24] = 3_333L;
        expected[25] = 1_667L; // 第 3 年：年折舊 120,000×1/6＝20,000，每月 1,666.7→1,667
        expected[35] = 1_667L;
        expected[36] = 1_667L; // 末月提足剩餘額 1,667（吸收每月 HALF_UP 尾差）
        for (int k = 1; k <= 36; k++) {
            Voucher draft = fixedAssetService.depreciateAsset(monthDate(k), "Amy", "FA-M04");
            if (expected[k] != 0) {
                assertEquals(expected[k], entryOf(draft, DEP_EXP_ACCOUNT).debitMinor(),
                        "第 " + k + " 個月提列額不符");
            }
            assertTrue(draft.summary().contains("年數合計法"),
                    "摘要應標明年數合計法，實際摘要：" + draft.summary());
            post(draft);
        }
        assertEquals(120_000L, adjustmentService.accumulatedDepreciationPosted("FA-M04", ACC_DEP_ACCOUNT));
        assertEquals(0L, fixedAssetService.bookValueAt("FA-M04", "2029-01-01").bookValueMinor());

        // 年度切換點的理論累計數：第 12 個月末 60,000，第 24 個月末 99,996
        FixedAssetService.BookValue atYear1 = fixedAssetService.bookValueAt("FA-M04", "2027-01-01");
        assertEquals(60_000L, atYear1.accumulatedDepreciationMinor());
        FixedAssetService.BookValue atYear2 = fixedAssetService.bookValueAt("FA-M04", "2028-01-01");
        assertEquals(99_996L, atYear2.accumulatedDepreciationMinor(),
                "第 2 年每月 3,333×12＝39,996（HALF_UP 尾差由末月吸收）");
    }

    // =========================================================================
    // M05／M06：生產數量法／工作時間法
    // =========================================================================

    @Test
    @DisplayName("M05: 生產數量法——本期 100／預計總量 10,000，提列 1,000；未提供 usage 明確報錯")
    void testM05_UnitsOfProduction() {
        acquireWithMethod("FA-M05", 100_000L, 0L, 60, "UNITS_OF_PRODUCTION");

        // 未提供本期產量：明確報錯，不可靜默用直線法代替
        BusinessException be = assertThrows(BusinessException.class, () ->
                fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-M05"));
        assertTrue(be.getMessage().contains("必須提供本期產量"), be.getMessage());
        // 未提供預計總產量：亦報錯
        BusinessException be2 = assertThrows(BusinessException.class, () ->
                fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-M05",
                        new BigDecimal("100"), null));
        assertTrue(be2.getMessage().contains("預計總產量"), be2.getMessage());
        // 本期產量為 0：報錯
        BusinessException be3 = assertThrows(BusinessException.class, () ->
                fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-M05",
                        BigDecimal.ZERO, new BigDecimal("10000")));
        assertTrue(be3.getMessage().contains("必須大於零"), be3.getMessage());

        Voucher draft = fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-M05",
                new BigDecimal("100"), new BigDecimal("10000"));
        assertEquals(1_000L, entryOf(draft, DEP_EXP_ACCOUNT).debitMinor(),
                "100×(100,000−0)÷10,000＝1,000");
        assertTrue(draft.summary().contains("生產數量法"), "摘要應標明生產數量法，實際摘要：" + draft.summary());
        assertTrue(draft.summary().contains("本期產量 100"), "摘要應記載本期產量，實際摘要：" + draft.summary());
        post(draft);
        assertEquals(1_000L, adjustmentService.accumulatedDepreciationPosted("FA-M05", ACC_DEP_ACCOUNT));

        // 提足上限：本期產量極大時以剩餘可折舊額 99,000 為上限
        Voucher capped = fixedAssetService.depreciateAsset("2026-03-01", "Amy", "FA-M05",
                new BigDecimal("20000"), new BigDecimal("10000"));
        assertEquals(99_000L, entryOf(capped, DEP_EXP_ACCOUNT).debitMinor(),
                "20,000×100,000÷10,000＝200,000，應以剩餘可折舊額 99,000 為上限");
        post(capped);
        assertEquals(100_000L, adjustmentService.accumulatedDepreciationPosted("FA-M05", ACC_DEP_ACCOUNT));
    }

    @Test
    @DisplayName("M06: 工作時間法——本期 10 小時／預計總工時 1,000 小時，提列 1,000")
    void testM06_WorkingHours() {
        acquireWithMethod("FA-M06", 100_000L, 0L, 60, "WORKING_HOURS");

        BusinessException be = assertThrows(BusinessException.class, () ->
                fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-M06",
                        new BigDecimal("10"), null));
        assertTrue(be.getMessage().contains("預計總工時"), be.getMessage());

        Voucher draft = fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-M06",
                new BigDecimal("10"), new BigDecimal("1000"));
        assertEquals(1_000L, entryOf(draft, DEP_EXP_ACCOUNT).debitMinor(),
                "10×(100,000−0)÷1,000＝1,000");
        assertTrue(draft.summary().contains("工作時間法"), "摘要應標明工作時間法，實際摘要：" + draft.summary());
        post(draft);
        assertEquals(1_000L, adjustmentService.accumulatedDepreciationPosted("FA-M06", ACC_DEP_ACCOUNT));
    }

    // =========================================================================
    // M07：方法變更（僅 CHECKER、歷程、生效日）
    // =========================================================================

    @Test
    @DisplayName("M07: 方法變更——僅 CHECKER 可變更，歷程記錄 old→new，生效日前用舊法、生效日後用新法")
    void testM07_ChangeDepreciationMethod() {
        acquireWithMethod("FA-M07", 120_000L, 0L, 60, "STRAIGHT_LINE");
        postMonthlyDepreciation("FA-M07", "2026-02-01", "2026-03-01"); // 直線法各 2,000

        // MAKER 不得變更方法
        BusinessException be = assertThrows(BusinessException.class, () ->
                fixedAssetService.changeDepreciationMethod("FA-M07", "DECLINING_BALANCE", "2026-04-01", "Amy"));
        assertTrue(be.getMessage().contains("僅會計師"), be.getMessage());
        // AUDITOR 亦不得變更
        assertThrows(BusinessException.class, () ->
                fixedAssetService.changeDepreciationMethod("FA-M07", "DECLINING_BALANCE", "2026-04-01", "Charlie"));
        // 生效日早於啟用日拒絕
        assertThrows(BusinessException.class, () ->
                fixedAssetService.changeDepreciationMethod("FA-M07", "DECLINING_BALANCE", "2025-12-31", "Bob"));
        // 未知方法拒絕
        assertThrows(BusinessException.class, () ->
                fixedAssetService.changeDepreciationMethod("FA-M07", "BOGUS", "2026-04-01", "Bob"));

        fixedAssetService.changeDepreciationMethod("FA-M07", "DECLINING_BALANCE", "2026-04-01", "Bob");
        FixedAsset asset = fixedAssetService.findByCode("FA-M07").orElseThrow();
        assertEquals("DECLINING_BALANCE", asset.depreciationMethod());

        List<FixedAssetService.DepreciationMethodHistory> history =
                fixedAssetService.listDepreciationMethodHistory("FA-M07");
        assertEquals(1, history.size());
        assertEquals("STRAIGHT_LINE", history.get(0).oldMethod());
        assertEquals("DECLINING_BALANCE", history.get(0).newMethod());
        assertEquals("2026-04-01", history.get(0).effectiveDate());
        assertEquals("Bob", history.get(0).operator());

        // 相同方法拒絕變更
        BusinessException be2 = assertThrows(BusinessException.class, () ->
                fixedAssetService.changeDepreciationMethod("FA-M07", "DECLINING_BALANCE", "2026-05-01", "Bob"));
        assertTrue(be2.getMessage().contains("無須變更"), be2.getMessage());

        // 生效日後的新提列用新方法：2026-04-01，期初帳面價值 116,000（已提 4,000），
        // 定率為 1（殘值 0），每月＝116,000÷12＝9,666.7→9,667
        Voucher apr = fixedAssetService.depreciateAsset("2026-04-01", "Amy", "FA-M07");
        assertEquals(9_667L, entryOf(apr, DEP_EXP_ACCOUNT).debitMinor());
        assertTrue(apr.summary().contains("定率遞減法"), "生效日後摘要應為定率遞減法，實際摘要：" + apr.summary());
        post(apr);

        // 之前已提列的不重算：二、三月仍為直線法各 2,000，累計 4,000＋9,667＝13,667
        assertEquals(13_667L, adjustmentService.accumulatedDepreciationPosted("FA-M07", ACC_DEP_ACCOUNT));

        // 回溯草稿：生效日前的日期仍用舊法（另一筆資產，避免同月重複提列衝突）
        acquireWithMethod("FA-M07B", 120_000L, 0L, 60, "STRAIGHT_LINE");
        fixedAssetService.changeDepreciationMethod("FA-M07B", "DECLINING_BALANCE", "2026-04-01", "Bob");
        Voucher backdated = fixedAssetService.depreciateAsset("2026-02-01", "Amy", "FA-M07B");
        assertEquals(2_000L, entryOf(backdated, DEP_EXP_ACCOUNT).debitMinor(),
                "生效日前的回溯提列仍用直線法 2,000");
        assertTrue(backdated.summary().contains("直線法"), "回溯摘要應為直線法，實際摘要：" + backdated.summary());
    }

    // =========================================================================
    // M08／M09：處分 true-up（定率遞減法漏提、年數合計法無漏提）
    // =========================================================================

    @Test
    @DisplayName("M08: 定率遞減法處分 true-up——僅提 1 個月即處分，漏提 17,570 以折舊費用補提")
    void testM08_DisposalTrueUpDecliningBalance() throws SQLException {
        acquireWithMethod("FA-M08", 120_000L, 0L, 24, "DECLINING_BALANCE");
        postMonthlyDepreciation("FA-M08", "2026-02-01"); // 僅提列 1 個月 10,000

        // 2026-04-01 理論累計＝10,000＋9,167＋8,403＝27,570；已過帳 10,000，漏提 17,570；
        // 價金 100,000＋理論累計 27,570－成本 120,000＝利益 7,570
        Voucher draft = fixedAssetService.disposeAsset("FA-M08", "2026-04-01", 100_000L, "Amy");

        assertTrue(draft.isBalanced());
        assertEquals(100_000L, entryOf(draft, CASH_ACCOUNT).debitMinor());
        assertEquals(10_000L, entryOf(draft, ACC_DEP_ACCOUNT).debitMinor(),
                "累計折舊僅沖銷已過帳數 10,000");
        assertEquals(17_570L, entryOf(draft, DEP_EXP_ACCOUNT).debitMinor(),
                "漏提的 17,570 應以折舊費用補提，而非埋入處分損益");
        assertEquals(120_000L, entryOf(draft, ASSET_ACCOUNT).creditMinor());
        assertEquals(7_570L, entryOf(draft, GAIN_ACCOUNT).creditMinor(),
                "處分利益仍按理論帳面價值衡量（100,000＋27,570－120,000）");
        assertNoEntry(draft, LOSS_ACCOUNT);
        assertTrue(draft.summary().contains("補提漏提折舊"));

        post(draft);
        assertEquals(0L, postedNetMinor(ACC_DEP_ACCOUNT), "處分過帳後累計折舊科目應歸零");
        assertEquals(0L, postedNetMinor(ASSET_ACCOUNT), "處分過帳後資產科目應歸零");
        assertEquals(27_570L, postedNetMinor(DEP_EXP_ACCOUNT),
                "折舊費用合計應等於理論累計折舊 27,570（已提 10,000＋補提 17,570）");
    }

    @Test
    @DisplayName("M09: 年數合計法處分無漏提——理論累計等於已過帳數，不做 true-up，損失按理論帳面價值衡量")
    void testM09_DisposalSumOfYearsDigitsNoMissedMonths() throws SQLException {
        acquireWithMethod("FA-M09", 120_000L, 0L, 36, "SUM_OF_YEARS_DIGITS");
        postMonthlyDepreciation("FA-M09", "2026-02-01", "2026-03-01", "2026-04-01"); // 各 5,000

        // 2026-04-01 理論累計 15,000＝已過帳 15,000；價金 100,000＋15,000－120,000＝損失 5,000
        Voucher draft = fixedAssetService.disposeAsset("FA-M09", "2026-04-01", 100_000L, "Amy");

        assertTrue(draft.isBalanced());
        assertEquals(15_000L, entryOf(draft, ACC_DEP_ACCOUNT).debitMinor());
        assertNoEntry(draft, DEP_EXP_ACCOUNT);
        assertEquals(5_000L, entryOf(draft, LOSS_ACCOUNT).debitMinor());
        assertEquals(120_000L, entryOf(draft, ASSET_ACCOUNT).creditMinor());
        assertNoEntry(draft, GAIN_ACCOUNT);

        post(draft);
        assertEquals(0L, postedNetMinor(ACC_DEP_ACCOUNT), "處分過帳後累計折舊科目應歸零");
    }

    // =========================================================================
    // M10：重複提列防護與標籤比對（新方法摘要）
    // =========================================================================

    @Test
    @DisplayName("M10: 定率法摘要仍受重複提列防護與分隔標籤比對保護——同月重提拒絕，累計數正確")
    void testM10_DuplicateProtectionWithNewMethodSummary() {
        acquireWithMethod("FA-M10", 120_000L, 20_000L, 60, "DECLINING_BALANCE");
        postMonthlyDepreciation("FA-M10", "2026-02-01");
        assertEquals(3_012L, adjustmentService.accumulatedDepreciationPosted("FA-M10", ACC_DEP_ACCOUNT),
                "定率法草稿摘要須能被分隔標籤比對正確計入");

        BusinessException be = assertThrows(BusinessException.class, () ->
                fixedAssetService.depreciateAsset("2026-02-15", "Amy", "FA-M10"));
        assertTrue(be.getMessage().contains("重複提列"), "拒絕訊息應指明重複提列，實際訊息：" + be.getMessage());

        // 不同月份放行
        Voucher mar = fixedAssetService.depreciateAsset("2026-03-01", "Amy", "FA-M10");
        assertEquals(2_936L, entryOf(mar, DEP_EXP_ACCOUNT).debitMinor());
        post(mar);
        assertEquals(5_948L, adjustmentService.accumulatedDepreciationPosted("FA-M10", ACC_DEP_ACCOUNT));
    }

    // =========================================================================
    // M11：批次提列（定率法納入、按量法未登錄用量跳過；H4 已登錄者納入，見 U15）
    // =========================================================================

    @Test
    @DisplayName("M11: 批次提列——定率法資產依方法提列，按量法未登錄用量資產跳過")
    void testM11_DepreciateAllActiveAssets() {
        acquireWithMethod("FA-M11A", 120_000L, 20_000L, 60, "DECLINING_BALANCE");
        acquireWithMethod("FA-M11B", 100_000L, 0L, 60, "UNITS_OF_PRODUCTION");

        List<Voucher> drafts = fixedAssetService.depreciateAllActiveAssets("2026-02-01", "Amy");
        assertEquals(1, drafts.size(), "僅定率法資產應建立草稿，未登錄用量的按量法資產須跳過");
        assertTrue(drafts.get(0).summary().contains("FA-M11A"));
        assertEquals(3_012L, entryOf(drafts.get(0), DEP_EXP_ACCOUNT).debitMinor());
    }

    // =========================================================================
    // M12：定率法耐用年限變更追補
    // =========================================================================

    @Test
    @DisplayName("M12: 定率法耐用年限縮短——新年限 30 個月應有累計 14,703，已提 8,810，追補 5,893")
    void testM12_UsefulLifeChangeDecliningBalance() {
        acquireWithMethod("FA-M12", 120_000L, 20_000L, 60, "DECLINING_BALANCE");
        postMonthlyDepreciation("FA-M12", "2026-02-01", "2026-03-01", "2026-04-01"); // 共 8,810

        // 新年限 30 個月：定率＝1−(1/6)^(1/2.5)，三個月理論數 5,116＋4,898＋4,689＝14,703
        Voucher catchUp = fixedAssetService.changeUsefulLife("FA-M12", 30, "2026-04-01", "Amy");
        assertNotNull(catchUp, "應建立追補折舊草稿");
        assertEquals(5_893L, entryOf(catchUp, DEP_EXP_ACCOUNT).debitMinor(),
                "追補額＝應有 14,703－已提 8,810");
        assertEquals(5_893L, entryOf(catchUp, ACC_DEP_ACCOUNT).creditMinor());

        post(catchUp);
        assertEquals(14_703L, adjustmentService.accumulatedDepreciationPosted("FA-M12", ACC_DEP_ACCOUNT));
        assertEquals(30, fixedAssetService.findByCode("FA-M12").orElseThrow().usefulLifeMonths());
    }

    // =========================================================================
    // M13：定率遞減法定率邊界（D 批：BigDecimal 牛頓法，移除 double/Math.pow）
    // 期望值以 50 位有效數字獨立驗算後 HALF_UP 取 10 位小數。
    // =========================================================================

    @Test
    @DisplayName("M13: 定率邊界——殘值極小／年限 1 個月／成本極小／率趨近 0 與 1，BigDecimal 精確捨入")
    void testM13_DecliningBalanceRateBoundaries() {
        // 殘值 1 分、成本 120,000、60 個月：1−(1/120000)^0.2
        assertEquals(new BigDecimal("0.9035807496"),
                AdjustmentService.decliningBalanceRate(120_000L, 1L, 60));
        // 年限恰 12 個月：定率＝1−殘值/成本
        assertEquals(new BigDecimal("0.0100000000"),
                AdjustmentService.decliningBalanceRate(100L, 99L, 12));
        assertEquals(new BigDecimal("0.9900000000"),
                AdjustmentService.decliningBalanceRate(100L, 1L, 12));
        // 年限 1 個月：1−(1/2)^12＝0.999755859375→0.9997558594（率趨近 1）
        assertEquals(new BigDecimal("0.9997558594"),
                AdjustmentService.decliningBalanceRate(100L, 50L, 1));
        // 成本極小（2 分／3 分）
        assertEquals(new BigDecimal("0.5000000000"),
                AdjustmentService.decliningBalanceRate(2L, 1L, 12));
        assertEquals(new BigDecimal("0.1835034191"),
                AdjustmentService.decliningBalanceRate(3L, 2L, 24));
        // 殘值 1 分、成本 10 億分、12 個月：1−10^-9
        assertEquals(new BigDecimal("0.9999999990"),
                AdjustmentService.decliningBalanceRate(1_000_000_000L, 1L, 12));
        // 殘值趨近成本、年限 600 個月：率趨近 0 但不為 0
        assertEquals(new BigDecimal("0.0000000200"),
                AdjustmentService.decliningBalanceRate(1_000_000L, 999_999L, 600));
        // 殘值 0：定率為 1（與 M03 一致，不另設假設殘值）
        assertEquals(BigDecimal.ONE,
                AdjustmentService.decliningBalanceRate(120_000L, 0L, 60));
    }
}
