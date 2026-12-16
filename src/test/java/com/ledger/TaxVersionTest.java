package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.controller.system.SystemTabController;
import com.ledger.dao.TaxRateVersionDao.TaxRateVersion;
import com.ledger.config.SessionContext;
import com.ledger.dao.AccountDao;
import com.ledger.dao.FiscalPeriodDao;
import com.ledger.dao.VoucherDao;
import com.ledger.exception.BusinessException;
import com.ledger.policy.TaxPolicy;
import com.ledger.service.TaiwanTaxComplianceService;
import com.ledger.service.TaxRateVersionService;
import com.ledger.service.TaxService;
import com.ledger.service.VoucherService;
import com.ledger.util.MoneyUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P1-05 稅率版本管理測試：按交易日期取適用版本、營所稅／扣繳邊界、
 * 進項扣抵規則與特殊稅別。
 *
 * <p>測試資料庫獨立（data/test_tax_version.db），每個測試皆重建全新資料庫
 *（含 schema.sql 之 v9 稅率版本種子 5 筆與 L4 扣繳率種子 16 筆）。</p>
 */
public class TaxVersionTest {

    private static final String TEST_DB_PATH = "data/test_tax_version.db";

    private TaxRateVersionService rateService;
    private TaiwanTaxComplianceService complianceService;
    private TaxService taxService;

    @BeforeEach
    void setUp() throws Exception {
        DbManager.closeCurrent();
        Path testDb = Paths.get(TEST_DB_PATH);
        Files.deleteIfExists(testDb);
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-wal"));
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-shm"));

        SessionContext.clear();
        System.setProperty("ledger.test", "true");
        // L4：稅率登記僅限 CHECKER，測試身分改為 Bob（CHECKER）；
        // 其餘試算不分角色，結果不受影響。
        SessionContext.enableTestIdentityProvider("Bob");
        DbManager.switchDatabase(TEST_DB_PATH);

        rateService = new TaxRateVersionService();
        complianceService = new TaiwanTaxComplianceService(rateService);
        VoucherDao voucherDao = new VoucherDao();
        FiscalPeriodDao periodDao = new FiscalPeriodDao();
        AccountDao accountDao = new AccountDao();
        VoucherService voucherService = new VoucherService(voucherDao, periodDao, new com.ledger.dao.AuditDao(), accountDao);
        taxService = new TaxService(accountDao, periodDao, voucherService, rateService);
    }

    @AfterEach
    void tearDown() {
        SessionContext.clear();
        DbManager.closeCurrent();
    }

    @Test
    @DisplayName("P1-05: 營業稅率按交易日取適用版本（新版生效前後分界，舊版保留）")
    void vatRateByTransactionDate() {
        assertEquals(0, new BigDecimal("0.05").compareTo(rateService.vatRate(LocalDate.of(2026, 6, 1))));
        assertEquals(0, new BigDecimal("0.05").compareTo(rateService.vatRate(LocalDate.of(2026, 12, 31))));

        // 登記未來版本：2027-01-01 起營業稅 6%（測試用假設稅率，僅驗證版本查詢語意）
        rateService.registerRate("VAT", new BigDecimal("0.06"), LocalDate.of(2027, 1, 1), null, "測試用未來稅率");

        assertEquals(0, new BigDecimal("0.05").compareTo(rateService.vatRate(LocalDate.of(2026, 12, 31))));
        assertEquals(0, new BigDecimal("0.06").compareTo(rateService.vatRate(LocalDate.of(2027, 1, 1))));
        assertEquals(0, new BigDecimal("0.06").compareTo(rateService.vatRate(LocalDate.of(2027, 6, 1))));
        // 舊版保留：VAT 共有 2 筆版本
        assertEquals(2, rateService.listVersions("VAT").size());
        // 重複登記同一版本拒絕
        assertThrows(BusinessException.class, () ->
                rateService.registerRate("VAT", new BigDecimal("0.06"), LocalDate.of(2027, 1, 1), null, "重複"));
    }

    @Test
    @DisplayName("P1-05: TaxService 拆分按傳票日期取適用版本稅率（5% vs 6%）")
    void taxServiceSplitByVoucherDate() {
        rateService.registerRate("VAT", new BigDecimal("0.06"), LocalDate.of(2027, 1, 1), null, "測試用未來稅率");

        TaxService.TaxSplit at5 = taxService.splitSale(new BigDecimal("105000"),
                TaxPolicy.TaxCategory.TAXABLE, LocalDate.of(2026, 6, 1));
        assertEquals(new BigDecimal("100000"), at5.netAmount());
        assertEquals(new BigDecimal("5000"), at5.vatAmount());

        // 含稅 105,000 × 6/106 = 5943.39… → 5943；淨額 99,057；淨額＋稅額＝含稅總額
        TaxService.TaxSplit at6 = taxService.splitSale(new BigDecimal("105000"),
                TaxPolicy.TaxCategory.TAXABLE, LocalDate.of(2027, 6, 1));
        assertEquals(new BigDecimal("5943"), at6.vatAmount());
        assertEquals(new BigDecimal("99057"), at6.netAmount());
        assertEquals(new BigDecimal("105000"), at6.netAmount().add(at6.vatAmount()));

        // TaxPolicy.forRate 與版本稅率一致
        TaxPolicy.Split p = TaxPolicy.forRate(new BigDecimal("0.06")).split(new BigDecimal("105000"));
        assertEquals(new BigDecimal("5943"), p.vatAmount());
        assertEquals("v1", TaxPolicy.DEFAULT.regulationVersion());
    }

    @Test
    @DisplayName("P1-05: 營所稅 12 萬起徵額與 20 萬半數上限邊界（2026 年度 20%）")
    void citThresholdBoundaries() {
        // 未逾 12 萬免稅；恰為 12 萬免稅
        assertEquals(0L, complianceService.calculateCorporateIncomeTax(MoneyUtil.toMinor("120000")).taxPayableMinor());
        // 120,001 元：全額稅 24,000.20 元，半數上限 (120001-120000)/2 = 0.50 元 → 應納 0.50 元
        assertEquals(50L, complianceService.calculateCorporateIncomeTax(MoneyUtil.toMinor("120001")).taxPayableMinor());
        // 150,000 元：半數上限 (150000-120000)/2 = 15,000 元
        assertEquals(MoneyUtil.toMinor("15000"),
                complianceService.calculateCorporateIncomeTax(MoneyUtil.toMinor("150000")).taxPayableMinor());
        // 200,000 元：全額稅 40,000 元＝半數上限 40,000 元（交界）
        assertEquals(MoneyUtil.toMinor("40000"),
                complianceService.calculateCorporateIncomeTax(MoneyUtil.toMinor("200000")).taxPayableMinor());
        // 200,001 元：全額稅 40,000.20 元＜半數上限 40,000.50 元 → 全額稅
        assertEquals(MoneyUtil.toMinor("40000.20"),
                complianceService.calculateCorporateIncomeTax(MoneyUtil.toMinor("200001")).taxPayableMinor());
        // 300,000 元：全額稅 60,000 元
        assertEquals(MoneyUtil.toMinor("60000"),
                complianceService.calculateCorporateIncomeTax(MoneyUtil.toMinor("300000")).taxPayableMinor());
    }

    @Test
    @DisplayName("P1-05: 營所稅率按課稅年度取版本（2017 17% vs 2018 20%；未來版本 2030 22%）")
    void citRateByTaxYear() {
        assertEquals(MoneyUtil.toMinor("170000"),
                complianceService.calculateCorporateIncomeTax(MoneyUtil.toMinor("1000000"), 2017).taxPayableMinor());
        assertEquals(MoneyUtil.toMinor("200000"),
                complianceService.calculateCorporateIncomeTax(MoneyUtil.toMinor("1000000"), 2018).taxPayableMinor());
        assertThrows(BusinessException.class, () ->
                complianceService.calculateCorporateIncomeTax(MoneyUtil.toMinor("500000"), 2008));

        rateService.registerRate("CIT", new BigDecimal("0.22"), LocalDate.of(2030, 1, 1), 2030, "測試用未來稅率");
        assertEquals(MoneyUtil.toMinor("220000"),
                complianceService.calculateCorporateIncomeTax(MoneyUtil.toMinor("1000000"), 2030).taxPayableMinor());
        assertEquals(MoneyUtil.toMinor("200000"),
                complianceService.calculateCorporateIncomeTax(MoneyUtil.toMinor("1000000"), 2029).taxPayableMinor());
        assertTrue(complianceService.calculateCorporateIncomeTax(MoneyUtil.toMinor("1000000"), 2030)
                .ruleApplied().contains("22%"));
    }

    @Test
    @DisplayName("P1-05: 十年虧損扣抵邊界（滿 10 年可扣抵，第 11 年拒絕）")
    void lossCarryforwardTenYearBoundary() {
        // 2016 年度虧損於 2026 申報：恰滿 10 年，可扣抵
        var ok = complianceService.generateCitReconciliationSchedule(2026,
                MoneyUtil.toMinor("500000"), 0L, 0L,
                List.of(new TaiwanTaxComplianceService.AnnualLossRecord(2016, MoneyUtil.toMinor("100000"), true)));
        assertEquals(MoneyUtil.toMinor("400000"), ok.finalTaxableIncomeMinor());
        assertEquals(MoneyUtil.toMinor("80000"), ok.citResult().taxPayableMinor());
        // 2015 年度虧損於 2026 申報：已逾 10 年，拒絕
        assertThrows(BusinessException.class, () ->
                complianceService.generateCitReconciliationSchedule(2026,
                        MoneyUtil.toMinor("500000"), 0L, 0L,
                        List.of(new TaiwanTaxComplianceService.AnnualLossRecord(2015, MoneyUtil.toMinor("100000"), true))));
    }

    @Test
    @DisplayName("P1-05: 扣繳邊界（居住者 2,000 元免扣臨界、非居住者股利 2018 分界與未來版本）")
    void withholdingBoundaries() {
        // 居住者租金 20,000 元 → 應扣 2,000 元，恰為免扣上限 → 免扣
        assertEquals(0L, complianceService.calculateWithholding(MoneyUtil.toMinor("20000"), "RENT", true).taxWithheldMinor());
        // 居住者租金 20,010 元 → 應扣 2,001 元＞2,000 元 → 扣 2,001 元
        assertEquals(MoneyUtil.toMinor("2001"),
                complianceService.calculateWithholding(MoneyUtil.toMinor("20010"), "RENT", true).taxWithheldMinor());
        // 居住者薪資 40,000 元 → 5% = 2,000 元 → 免扣；40,010 元 → 2,000.50 元 → 扣繳
        assertEquals(0L, complianceService.calculateWithholding(MoneyUtil.toMinor("40000"), "SALARY", true).taxWithheldMinor());
        assertEquals(200050L, complianceService.calculateWithholding(MoneyUtil.toMinor("40010"), "SALARY", true).taxWithheldMinor());
        // 非居住者股利：2017-12-31 為 20%，2018-01-01 為 21%
        assertEquals(MoneyUtil.toMinor("20000"),
                complianceService.calculateWithholding(MoneyUtil.toMinor("100000"), "DIVIDEND", false, LocalDate.of(2017, 12, 31)).taxWithheldMinor());
        assertEquals(MoneyUtil.toMinor("21000"),
                complianceService.calculateWithholding(MoneyUtil.toMinor("100000"), "DIVIDEND", false, LocalDate.of(2018, 1, 1)).taxWithheldMinor());
        // 未來版本：2030-01-01 起非居住者股利 22%（測試用）
        rateService.registerRate("DIV_NONRES", new BigDecimal("0.22"), LocalDate.of(2030, 1, 1), 2030, "測試用未來稅率");
        assertEquals(MoneyUtil.toMinor("22000"),
                complianceService.calculateWithholding(MoneyUtil.toMinor("100000"), "DIVIDEND", false, LocalDate.of(2030, 6, 1)).taxWithheldMinor());
        assertEquals(MoneyUtil.toMinor("21000"),
                complianceService.calculateWithholding(MoneyUtil.toMinor("100000"), "DIVIDEND", false, LocalDate.of(2029, 6, 1)).taxWithheldMinor());
        // 居住者股利不扣繳；非居住者須於 10 日內申報
        assertEquals(0L, complianceService.calculateWithholding(MoneyUtil.toMinor("100000"), "DIVIDEND", true).taxWithheldMinor());
        assertTrue(complianceService.calculateWithholding(MoneyUtil.toMinor("100000"), "DIVIDEND", false).requiresFilingImmediately());
        assertEquals(10, complianceService.calculateWithholding(MoneyUtil.toMinor("100000"), "DIVIDEND", false).filingDeadlineDays());
    }

    @Test
    @DisplayName("P1-05: 進項扣抵規則（第 19 條五類皆不可扣抵；可扣抵類別全額扣抵）")
    void inputVatDeductionRules() {
        long inputVat = MoneyUtil.toMinor("500");
        for (TaiwanTaxComplianceService.InputVatCategory cat :
                List.of(TaiwanTaxComplianceService.InputVatCategory.NON_DEDUCTIBLE_NO_VALID_DOC,
                        TaiwanTaxComplianceService.InputVatCategory.NON_DEDUCTIBLE_NON_BUSINESS,
                        TaiwanTaxComplianceService.InputVatCategory.NON_DEDUCTIBLE_ENTERTAINMENT,
                        TaiwanTaxComplianceService.InputVatCategory.NON_DEDUCTIBLE_EMPLOYEE_WELFARE,
                        TaiwanTaxComplianceService.InputVatCategory.NON_DEDUCTIBLE_PASSENGER_CAR)) {
            var r = complianceService.calculateVatInputDeduction(inputVat, cat);
            assertEquals(0L, r.deductibleVatMinor(), cat.name());
            assertEquals(inputVat, r.nonDeductibleVatMinor(), cat.name());
            assertEquals(TaiwanTaxComplianceService.FilingStatus.INTERNAL_ESTIMATE_ONLY, r.filingStatus());
        }
        var ok = complianceService.calculateVatInputDeduction(inputVat,
                TaiwanTaxComplianceService.InputVatCategory.DEDUCTIBLE_OPERATING);
        assertEquals(inputVat, ok.deductibleVatMinor());
        assertEquals(0L, ok.nonDeductibleVatMinor());
        // 本期留抵：銷項 5,000、進項 6,500 → 應納 0、留抵 1,500
        var period = complianceService.calculatePeriodVatPayable(
                MoneyUtil.toMinor("5000"), MoneyUtil.toMinor("6500"), 0L);
        assertEquals(0L, period.taxPayableMinor());
        assertEquals(MoneyUtil.toMinor("1500"), period.nextCarryforwardCreditMinor());
    }

    @Test
    @DisplayName("P1-05: 特殊營業稅適用情況（零稅率／免稅無稅額；不可扣抵不適用銷貨；1986 前交易拒絕）")
    void specialVatCases() {
        var zero = complianceService.calculateVat(MoneyUtil.toMinor("10000"),
                TaiwanTaxComplianceService.TaxType.ZERO_RATED, false);
        assertEquals(0L, zero.vatAmountMinor());
        assertEquals(MoneyUtil.toMinor("10000"), zero.salesAmountMinor());
        var exempt = complianceService.calculateVat(MoneyUtil.toMinor("10000"),
                TaiwanTaxComplianceService.TaxType.EXEMPT, false);
        assertEquals(0L, exempt.vatAmountMinor());

        TaxService.TaxSplit zeroSale = taxService.splitSale(new BigDecimal("10000"),
                TaxPolicy.TaxCategory.ZERO_RATE, LocalDate.of(2026, 6, 1));
        assertEquals(BigDecimal.ZERO.setScale(0), zeroSale.vatAmount());
        assertEquals(new BigDecimal("10000"), zeroSale.netAmount());
        assertThrows(BusinessException.class, () ->
                taxService.splitSale(new BigDecimal("10000"),
                        TaxPolicy.TaxCategory.NON_DEDUCTIBLE, LocalDate.of(2026, 6, 1)));

        // 1986-04-01（加值型營業稅施行日）前交易拒絕試算
        assertThrows(BusinessException.class, () ->
                complianceService.calculateVat(MoneyUtil.toMinor("10000"),
                        TaiwanTaxComplianceService.TaxType.TAXABLE_5_PERCENT, false, LocalDate.of(1986, 3, 31)));
        // 施行日當日可試算
        assertNotNull(complianceService.calculateVat(MoneyUtil.toMinor("10500"),
                TaiwanTaxComplianceService.TaxType.TAXABLE_5_PERCENT, true, LocalDate.of(1986, 4, 1)));
    }

    @Test
    @DisplayName("P1-05: 發票檢核按開立日期取適用版本稅率（2027 年 6% 發票不再被 5% 誤判）")
    void invoiceValidationUsesVersionedRate() {
        rateService.registerRate("VAT", new BigDecimal("0.06"), LocalDate.of(2027, 1, 1), null, "測試用未來稅率");

        // 2027-06-01 開立、稅額按 6% 計算的發票應通過（舊寫死 5% 會誤判為不符）
        assertTrue(complianceService.validateUniformInvoiceDetails(
                "AB-12345678", LocalDate.of(2027, 6, 1), 116, 3,
                "22099131", "04595257", true,
                MoneyUtil.toMinor("10000"), MoneyUtil.toMinor("600"), MoneyUtil.toMinor("10600"),
                TaiwanTaxComplianceService.TaxType.TAXABLE_5_PERCENT).valid());
        // 同日若稅額仍按 5% 計算，應判定不符
        assertFalse(complianceService.validateUniformInvoiceDetails(
                "AB-12345678", LocalDate.of(2027, 6, 1), 116, 3,
                "22099131", "04595257", true,
                MoneyUtil.toMinor("10000"), MoneyUtil.toMinor("500"), MoneyUtil.toMinor("10500"),
                TaiwanTaxComplianceService.TaxType.TAXABLE_5_PERCENT).valid());
        // 2026 年發票仍按 5% 驗算
        assertTrue(complianceService.validateUniformInvoiceDetails(
                "AB-12345678", LocalDate.of(2026, 6, 1), 115, 3,
                "22099131", "04595257", true,
                MoneyUtil.toMinor("10000"), MoneyUtil.toMinor("500"), MoneyUtil.toMinor("10500"),
                TaiwanTaxComplianceService.TaxType.TAXABLE_5_PERCENT).valid());
    }

    @Test
    @DisplayName("P1-05: 定位不變（所有試算結果仍帶 INTERNAL_ESTIMATE_ONLY；定位文字說明資料檔）")
    void positioningUnchanged() {
        var cit = complianceService.calculateCorporateIncomeTax(MoneyUtil.toMinor("300000"));
        assertEquals(TaiwanTaxComplianceService.FilingStatus.INTERNAL_ESTIMATE_ONLY, cit.filingStatus());
        assertTrue(TaiwanTaxComplianceService.SYSTEM_POSITIONING_NOTICE.contains("INTERNAL_ESTIMATE_ONLY"));
        assertTrue(TaiwanTaxComplianceService.SYSTEM_POSITIONING_NOTICE.contains("TaxExportService"));
        assertTrue(TaiwanTaxComplianceService.SYSTEM_POSITIONING_NOTICE.contains("非申報本身"));
        assertTrue(TaiwanTaxComplianceService.SYSTEM_POSITIONING_NOTICE.contains("官方申報系統辦理"));
    }

    @Test
    @DisplayName("L4: 扣繳率種子與改版前寫死值一致（全類別居住者／非居住者迴歸；種子日前退回同值 fallback）")
    void withholdingSeedRatesMatchPreL4Hardcoded() {
        long gross = MoneyUtil.toMinor("100000");
        LocalDate date = LocalDate.of(2026, 6, 1);
        // 薪資 5%／18%
        assertEquals(MoneyUtil.toMinor("5000"),
                complianceService.calculateWithholding(gross, "SALARY", true, date).taxWithheldMinor());
        assertEquals(MoneyUtil.toMinor("18000"),
                complianceService.calculateWithholding(gross, "SALARY", false, date).taxWithheldMinor());
        // 租金／執行業務／權利金／佣金／利息／競技競賽獎金 10%／20%
        for (String cat : List.of("RENT", "PROFESSIONAL", "ROYALTY", "COMMISSION", "INTEREST", "COMPETITION_PRIZE")) {
            assertEquals(MoneyUtil.toMinor("10000"),
                    complianceService.calculateWithholding(gross, cat, true, date).taxWithheldMinor(), cat + " 居住者");
            assertEquals(MoneyUtil.toMinor("20000"),
                    complianceService.calculateWithholding(gross, cat, false, date).taxWithheldMinor(), cat + " 非居住者");
        }
        // 退職 6%／18%
        assertEquals(MoneyUtil.toMinor("6000"),
                complianceService.calculateWithholding(gross, "RETIREMENT_SEVERANCE", true, date).taxWithheldMinor());
        assertEquals(MoneyUtil.toMinor("18000"),
                complianceService.calculateWithholding(gross, "RETIREMENT_SEVERANCE", false, date).taxWithheldMinor());
        // 股利：居住者 0%（不登記）、非居住者沿用 DIV_NONRES 21%
        assertEquals(0L, complianceService.calculateWithholding(gross, "DIVIDEND", true, date).taxWithheldMinor());
        assertEquals(MoneyUtil.toMinor("21000"),
                complianceService.calculateWithholding(gross, "DIVIDEND", false, date).taxWithheldMinor());
        // 種子基準日（2010-01-01）前給付：查無適用版本，退回同值 fallback，結果不變
        assertEquals(MoneyUtil.toMinor("20000"),
                complianceService.calculateWithholding(gross, "RENT", false, LocalDate.of(2009, 6, 1)).taxWithheldMinor());
        // 種子列確實入庫（每稅別 1 筆，生效日為種子基準日）
        var seeds = rateService.listVersions("WH_RENT_NONRES");
        assertEquals(1, seeds.size());
        assertEquals(0, new BigDecimal("0.20").compareTo(seeds.get(0).rate()));
        assertEquals(LocalDate.of(2010, 1, 1), seeds.get(0).effectiveDate());
        assertTrue(seeds.get(0).note().contains("沿用既有程式寫死值"));
        // 不支援類別仍拋錯（訊息與改版前相同）
        assertThrows(BusinessException.class, () ->
                complianceService.calculateWithholding(gross, "LOTTERY", false, date));
    }

    @Test
    @DisplayName("L4: 非居住者扣繳率新版本依給付日生效（登記附審計；居住者不受影響）")
    void withholdingFutureVersionByPaymentDate() throws Exception {
        // 測試用假設費率：2030-01-01 起非居住者租金扣繳 25%（僅驗證版本查詢語意）
        rateService.registerRate("WH_RENT_NONRES", new BigDecimal("0.25"),
                LocalDate.of(2030, 1, 1), null, "測試用未來稅率");
        long gross = MoneyUtil.toMinor("100000");
        assertEquals(MoneyUtil.toMinor("20000"),
                complianceService.calculateWithholding(gross, "RENT", false, LocalDate.of(2029, 6, 1)).taxWithheldMinor());
        assertEquals(MoneyUtil.toMinor("25000"),
                complianceService.calculateWithholding(gross, "RENT", false, LocalDate.of(2030, 6, 1)).taxWithheldMinor());
        assertEquals(MoneyUtil.toMinor("10000"),
                complianceService.calculateWithholding(gross, "RENT", true, LocalDate.of(2030, 6, 1)).taxWithheldMinor());
        // 登記審計：TAX_RATE_REGISTER、操作者 Bob（CHECKER）
        try (var conn = DbManager.get();
             var ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM audit_log WHERE action = 'TAX_RATE_REGISTER' AND operator = 'Bob' "
                             + "AND new_data LIKE 'WH_RENT_NONRES%'")) {
            try (var rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
            }
        }
    }

    @Test
    @DisplayName("M1: 已知稅別列舉來自服務層定義（既有稅別＋WH_*_RES／_NONRES 共 19 個）")
    void knownTaxTypesEnumeration() {
        List<String> types = rateService.knownTaxTypes();
        assertEquals(19, types.size(), "VAT／CIT／DIV_NONRES＋8 類扣繳×2＝19，實際 " + types);
        assertEquals(List.of("VAT", "CIT", "DIV_NONRES"), types.subList(0, 3),
                "既有稅別在前");
        for (String cat : List.of("SALARY", "RENT", "PROFESSIONAL", "ROYALTY", "COMMISSION",
                "INTEREST", "COMPETITION_PRIZE", "RETIREMENT_SEVERANCE")) {
            assertTrue(types.contains("WH_" + cat + "_RES"), cat + " 居住者稅別");
            assertTrue(types.contains("WH_" + cat + "_NONRES"), cat + " 非居住者稅別");
        }
        // 列舉與版本表種子一致：每個列舉稅別皆有種子版本（下拉不會選到無版本稅別）
        for (String taxType : types) {
            assertFalse(rateService.listVersions(taxType).isEmpty(),
                    taxType + " 應有種子版本");
        }
        // 唯讀：回傳清單不可修改
        assertThrows(UnsupportedOperationException.class, () -> types.add("HACK"));
    }

    @Test
    @DisplayName("M1: 稅率登記 UI 輔助——現行版本列表列、費率百分比解析與拒絕路徑")
    void taxRateUiHelpers() {
        LocalDate today = LocalDate.of(2026, 12, 16);
        List<TaxRateVersion> versions = List.of(
                new TaxRateVersion(1, "VAT", new BigDecimal("0.05"),
                        LocalDate.of(1986, 4, 1), null, "種子"),
                new TaxRateVersion(2, "VAT", new BigDecimal("0.06"),
                        LocalDate.of(2027, 1, 1), null, "測試用未來稅率"),
                new TaxRateVersion(3, "WH_RENT_RES", new BigDecimal("0.10"),
                        LocalDate.of(2010, 1, 1), null, null));
        List<String> rows = SystemTabController.describeTaxRateVersions(
                List.of("VAT", "WH_RENT_RES", "CIT"), versions, today);
        assertEquals(3, rows.size(), "每稅別一列");
        assertTrue(rows.get(0).contains("VAT：現行 5%"), rows.get(0));
        assertTrue(rows.get(0).contains("未來生效 6%"), rows.get(0));
        assertTrue(rows.get(0).contains("2027-01-01"), rows.get(0));
        assertTrue(rows.get(1).contains("WH_RENT_RES：現行 10%"), rows.get(1));
        assertTrue(rows.get(2).contains("CIT：無適用版本"), rows.get(2));

        // 費率百分比解析：5 → 0.05、5.5 → 0.055
        assertEquals(0, new BigDecimal("0.05").compareTo(
                SystemTabController.parseTaxRatePercent("5")));
        assertEquals(0, new BigDecimal("0.055").compareTo(
                SystemTabController.parseTaxRatePercent(" 5.5 ")));
        for (String bad : List.of("", " ", "abc", "0", "-1", "100", "150")) {
            assertThrows(IllegalArgumentException.class,
                    () -> SystemTabController.parseTaxRatePercent(bad), "應拒絕: '" + bad + "'");
        }
        assertThrows(IllegalArgumentException.class,
                () -> SystemTabController.parseTaxRatePercent(null));
    }

    @Test
    @DisplayName("L4: 稅率登記僅限 CHECKER（MAKER／AUDITOR／ADMIN 拒絕且不入庫）")
    void registerRateRequiresChecker() {
        for (String user : List.of("Amy", "Charlie", "Admin")) {
            SessionContext.enableTestIdentityProvider(user);
            BusinessException ex = assertThrows(BusinessException.class, () ->
                    rateService.registerRate("WH_RENT_NONRES", new BigDecimal("0.30"),
                            LocalDate.of(2031, 1, 1), null, "測試用"), user);
            assertTrue(ex.getMessage().contains("CHECKER"), user + ": " + ex.getMessage());
        }
        SessionContext.enableTestIdentityProvider("Bob");
        // 被拒登記未入庫：WH_RENT_NONRES 仍僅種子 1 筆
        assertEquals(1, rateService.listVersions("WH_RENT_NONRES").size());
    }
}
