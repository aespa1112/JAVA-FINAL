package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AccountDao;
import com.ledger.dao.AuditDao;
import com.ledger.dao.FiscalPeriodDao;
import com.ledger.dao.VoucherDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.Account;
import com.ledger.model.FiscalPeriod;
import com.ledger.model.TrialBalanceItem;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.policy.TaxPolicy;
import com.ledger.service.AccountService;
import com.ledger.service.ReportService;
import com.ledger.service.TaxService;
import com.ledger.service.VoucherService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 工作流 A（Tax + Chart of Accounts）測試：台灣營業稅 5% 拆分、
 * 含稅銷貨／進貨傳票、應納營業稅淨額，以及 v4 階層化會計科目。
 *
 * <p>測試資料庫獨立於 LedgerSystemTest（data/test_tax_chart.db），
 * 每個測試皆重建全新資料庫（含 schema.sql 之 v4 科目種子）。</p>
 */
public class TaxChartTest {

    private static final String TEST_DB_PATH = "data/test_tax_chart.db";

    /** 原有 v3 之 28 筆科目代碼，遷移後必須全數保留。 */
    private static final List<String> LEGACY_28_CODES = List.of(
            "1101", "1102", "1122", "1141", "1201", "1401",
            "2101", "2121", "2122", "2124", "2125",
            "3101", "3201", "3301", "3302",
            "4101", "4102", "4201",
            "5101", "5201", "5202", "5203", "5204", "5205", "5206", "5207", "5208",
            "5301");

    private VoucherService voucherService;
    private VoucherDao voucherDao;
    private AccountDao accountDao;
    private FiscalPeriodDao periodDao;
    private TaxService taxService;
    private ReportService reportService;

    @BeforeEach
    void setUp() throws SQLException, IOException {
        DbManager.closeCurrent();
        Path testDb = Paths.get(TEST_DB_PATH);
        Files.deleteIfExists(testDb);
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-wal"));
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-shm"));

        SessionContext.clear();
        System.setProperty("ledger.test", "true");
        SessionContext.enableTestIdentityProvider("Amy");
        DbManager.switchDatabase(TEST_DB_PATH);

        voucherDao = new VoucherDao();
        accountDao = new AccountDao();
        periodDao = new FiscalPeriodDao();
        AuditDao auditDao = new AuditDao();
        voucherService = new VoucherService(voucherDao, periodDao, auditDao, accountDao);
        taxService = new TaxService(accountDao, periodDao, voucherService);
        reportService = new ReportService();
    }

    @AfterEach
    void tearDown() {
        SessionContext.clear();
        DbManager.closeCurrent();
    }

    private VoucherEntry entry(String accountCode, String debitStr, String creditStr) throws SQLException {
        Account acc = accountDao.findByCode(accountCode)
                .orElseThrow(() -> new IllegalArgumentException("Unknown account: " + accountCode));
        return new VoucherEntry(0, acc.id(), "測試分錄",
                new BigDecimal(debitStr), new BigDecimal(creditStr));
    }

    private long periodId(int year, int month) throws SQLException {
        try (Connection conn = DbManager.get()) {
            FiscalPeriod p = periodDao.findByYearMonth(conn, year, month).orElseThrow();
            return p.id();
        }
    }

    private Voucher postTaxedSale(String date, String gross) {
        Voucher draft = taxService.createTaxedSaleVoucher(date, "含稅銷貨測試", "Amy", new BigDecimal(gross));
        voucherService.post(draft.id(), "Bob");
        return draft;
    }

    private Voucher postTaxedPurchase(String date, String gross, String costCode) {
        Voucher draft = taxService.createTaxedPurchaseVoucher(date, "含稅進貨測試", "Amy",
                new BigDecimal(gross), costCode);
        voucherService.post(draft.id(), "Bob");
        return draft;
    }

    // ================= 稅額拆分 =================

    @Test
    @DisplayName("TAX-01: 銷貨拆分 含稅 105,000 → 淨額 100,000＋銷項稅額 5,000")
    void testTax01_SplitSale() {
        TaxService.TaxSplit split = taxService.splitSale(new BigDecimal("105000"));
        assertEquals(new BigDecimal("100000"), split.netAmount());
        assertEquals(new BigDecimal("5000"), split.vatAmount());
        assertEquals(new BigDecimal("105000"), split.grossAmount());
        assertEquals(split.grossAmount(), split.netAmount().add(split.vatAmount()),
                "淨額＋稅額必須等於含稅總額，分毫不差");
    }

    @Test
    @DisplayName("TAX-02: 進貨拆分 含稅 105,000 → 淨額 100,000＋進項稅額 5,000")
    void testTax02_SplitPurchase() {
        TaxService.TaxSplit split = taxService.splitPurchase(new BigDecimal("105000"));
        assertEquals(new BigDecimal("100000"), split.netAmount());
        assertEquals(new BigDecimal("5000"), split.vatAmount());
    }

    @Test
    @DisplayName("TAX-03: 拆分進位 含稅 1,000 → 稅額 48、淨額 952（HALF_UP 至元）")
    void testTax03_SplitRounding() {
        TaxService.TaxSplit split = taxService.splitSale(new BigDecimal("1000"));
        assertEquals(new BigDecimal("48"), split.vatAmount(), "1,000×5/105=47.619…應進位為 48（元）");
        assertEquals(new BigDecimal("952"), split.netAmount());
        assertEquals(split.grossAmount(), split.netAmount().add(split.vatAmount()));
    }

    @Test
    @DisplayName("TAX-03b: 拆分進位 含稅 1,001 → 稅額 48、淨額 953（47.666…進位）")
    void testTax03b_SplitRoundingBoundary() {
        TaxService.TaxSplit split = taxService.splitSale(new BigDecimal("1001"));
        assertEquals(new BigDecimal("48"), split.vatAmount());
        assertEquals(new BigDecimal("953"), split.netAmount());
        assertEquals(split.grossAmount(), split.netAmount().add(split.vatAmount()));
    }

    @Test
    @DisplayName("TAX-04: 拆分拒絕空值、零與負數含稅金額")
    void testTax04_SplitRejectsInvalidGross() {
        assertThrows(BusinessException.class, () -> taxService.splitSale(null));
        assertThrows(BusinessException.class, () -> taxService.splitSale(BigDecimal.ZERO));
        assertThrows(BusinessException.class, () -> taxService.splitSale(new BigDecimal("-105000")));
        assertThrows(BusinessException.class, () -> taxService.splitPurchase(new BigDecimal("-1")));
    }

    // ================= 含稅傳票 =================

    @Test
    @DisplayName("TAX-05: 含稅銷貨傳票絕不以總額入收入：4101 貸方 100,000、2126 貸方 5,000")
    void testTax05_TaxedSaleVoucherDoesNotBookGrossAsRevenue() throws SQLException {
        Voucher draft = taxService.createTaxedSaleVoucher("2026-11-05", "含稅銷貨", "Amy",
                new BigDecimal("105000"));
        assertEquals(3, draft.entries().size(), "銷貨傳票應有 3 筆分錄：應收／收入／銷項稅額");
        assertTrue(draft.isBalanced(), "含稅銷貨傳票必須借貸平衡");
        voucherService.post(draft.id(), "Bob");

        List<TrialBalanceItem> tb = reportService.getTrialBalance("2026-11-01", "2026-11-30");
        long revCredit = tb.stream().filter(i -> "4101".equals(i.accountCode()))
                .mapToLong(TrialBalanceItem::totalCreditMinor).sum();
        long outputVatCredit = tb.stream().filter(i -> "2126".equals(i.accountCode()))
                .mapToLong(TrialBalanceItem::totalCreditMinor).sum();
        long arDebit = tb.stream().filter(i -> "1122".equals(i.accountCode()))
                .mapToLong(TrialBalanceItem::totalDebitMinor).sum();

        assertEquals(10_000_000L, revCredit, "銷貨收入貸方必須是未稅淨額 100,000.00，而非含稅 105,000");
        assertEquals(500_000L, outputVatCredit, "銷項稅額貸方應為 5,000.00");
        assertEquals(10_500_000L, arDebit, "應收帳款借方為含稅總額 105,000.00");
    }

    @Test
    @DisplayName("TAX-06: 含稅進貨傳票：存貨借方 100,000、進項稅額 1142 借方 5,000")
    void testTax06_TaxedPurchaseVoucher() throws SQLException {
        Voucher draft = taxService.createTaxedPurchaseVoucher("2026-11-06", "含稅進貨", "Amy",
                new BigDecimal("105000"), "1201");
        assertEquals(3, draft.entries().size());
        assertTrue(draft.isBalanced());
        voucherService.post(draft.id(), "Bob");

        List<TrialBalanceItem> tb = reportService.getTrialBalance("2026-11-01", "2026-11-30");
        long invDebit = tb.stream().filter(i -> "1201".equals(i.accountCode()))
                .mapToLong(TrialBalanceItem::totalDebitMinor).sum();
        long inputVatDebit = tb.stream().filter(i -> "1142".equals(i.accountCode()))
                .mapToLong(TrialBalanceItem::totalDebitMinor).sum();
        assertEquals(10_000_000L, invDebit, "存貨借方必須是未稅淨額 100,000.00");
        assertEquals(500_000L, inputVatDebit, "進項稅額借方應為 5,000.00");
    }

    // ================= 應納營業稅淨額 =================

    @Test
    @DisplayName("TAX-07: 應納營業稅淨額＝銷項 5,000－進項 2,500＝2,500")
    void testTax07_NetVatPayable() throws SQLException {
        postTaxedSale("2026-11-05", "105000");          // 銷項稅額 5,000
        postTaxedPurchase("2026-11-06", "52500", "1201"); // 進項稅額 2,500
        long pid = periodId(2026, 11);

        assertEquals(new BigDecimal("5000.00"), taxService.computeOutputVat(pid));
        assertEquals(new BigDecimal("2500.00"), taxService.computeInputVat(pid));
        assertEquals(new BigDecimal("2500.00"), taxService.computeNetVatPayable(pid));
        assertEquals(new BigDecimal("2500.00"), taxService.computeNetVatPayable(2026, 11));
    }

    @Test
    @DisplayName("TAX-08: 進項大於銷項時應納稅額為負數（留抵稅額），不得為應繳數")
    void testTax08_NetVatPayableNegativeIsCarryForward() throws SQLException {
        postTaxedPurchase("2026-11-06", "52500", "1201"); // 僅進貨，進項稅額 2,500
        long pid = periodId(2026, 11);
        assertEquals(new BigDecimal("-2500.00"), taxService.computeNetVatPayable(pid),
                "無銷項時應納稅額為 −2,500，表示留抵稅額");
    }

    @Test
    @DisplayName("TAX-09: 草稿不計入應納稅額；紅字沖銷過帳後應納稅額歸零")
    void testTax09_DraftExcludedAndReversalZeroesVat() throws SQLException {
        // 草稿銷貨不應計入
        taxService.createTaxedSaleVoucher("2026-11-05", "草稿銷貨", "Amy", new BigDecimal("105000"));
        long pid = periodId(2026, 11);
        assertEquals(new BigDecimal("0.00"), taxService.computeNetVatPayable(pid),
                "未過帳草稿不得計入應納營業稅");

        // 過帳銷貨後沖銷，應納稅額歸零
        Voucher sale = postTaxedSale("2026-11-07", "105000");
        assertEquals(new BigDecimal("5000.00"), taxService.computeNetVatPayable(pid));
        // 沖銷傳票須落在同一會計期間（11 月），否則沖銷會記入 12 月期間，
        // 11 月應納稅額不會歸零（會計上正確，但本測試要驗證同期間沖回）。
        Voucher reversal = voucherService.reverse(sale.id(), "2026-11-08", "銷貨退回沖銷", "Bob");
        voucherService.post(reversal.id(), "David");
        assertEquals(new BigDecimal("0.00"), taxService.computeNetVatPayable(pid),
                "紅字沖銷過帳後銷項稅額應全數沖回");
    }

    @Test
    @DisplayName("TAX-10: 期間不存在時計算應納稅額應明確報錯")
    void testTax10_NetVatPayableUnknownPeriod() {
        BusinessException be = assertThrows(BusinessException.class,
                () -> taxService.computeNetVatPayable(2099, 1));
        assertTrue(be.getMessage().contains("不存在"));
    }

    // ================= 稅別（v6） =================

    @Test
    @DisplayName("TAX-11: 零稅率銷貨——稅額 0、收入即含稅總額，不產生銷項稅額分錄")
    void testTax11_ZeroRateSale() throws SQLException {
        TaxService.TaxSplit split = taxService.splitSale(new BigDecimal("105000"),
                TaxPolicy.TaxCategory.ZERO_RATE);
        assertEquals(new BigDecimal("0"), split.vatAmount());
        assertEquals(new BigDecimal("105000"), split.netAmount());

        Voucher draft = taxService.createTaxedSaleVoucher("2026-11-05", "外銷銷貨", "Amy",
                new BigDecimal("105000"), "1122", "4101", TaxPolicy.TaxCategory.ZERO_RATE);
        assertEquals(2, draft.entries().size(), "零稅率銷貨僅 2 筆分錄：應收／收入");
        assertTrue(draft.isBalanced());
        assertTrue(draft.entries().stream().noneMatch(e -> "2126".equals(e.accountCode())),
                "零稅率不得產生銷項稅額分錄");
        voucherService.post(draft.id(), "Bob");
        long pid = periodId(2026, 11);
        assertEquals(new BigDecimal("0.00"), taxService.computeOutputVat(pid),
                "零稅率銷貨不計入銷項稅額");
    }

    @Test
    @DisplayName("TAX-12: 免稅進貨——稅額 0、成本即含稅總額，不產生進項稅額分錄")
    void testTax12_ExemptPurchase() {
        TaxService.TaxSplit split = taxService.splitPurchase(new BigDecimal("105000"),
                TaxPolicy.TaxCategory.EXEMPT);
        assertEquals(new BigDecimal("0"), split.vatAmount());
        assertEquals(new BigDecimal("105000"), split.netAmount());

        Voucher draft = taxService.createTaxedPurchaseVoucher("2026-11-06", "免稅進貨", "Amy",
                new BigDecimal("105000"), "1201", "2122", TaxPolicy.TaxCategory.EXEMPT);
        assertEquals(2, draft.entries().size(), "免稅進貨僅 2 筆分錄：成本／應付");
        assertTrue(draft.isBalanced());
        assertTrue(draft.entries().stream().noneMatch(e -> "1142".equals(e.accountCode())),
                "免稅不得產生進項稅額分錄");
        assertEquals(10_500_000L, draft.totalDebitMinor(), "成本借方為含稅總額 105,000.00");
    }

    @Test
    @DisplayName("TAX-13: 不可扣抵進貨（營業稅法第 19 條）——進項稅額併入成本，不入 1142")
    void testTax13_NonDeductiblePurchaseGoesToCost() throws SQLException {
        Voucher draft = taxService.createTaxedPurchaseVoucher("2026-11-06", "交際應酬餐費", "Amy",
                new BigDecimal("105000"), "5205", "2122", TaxPolicy.TaxCategory.NON_DEDUCTIBLE);
        assertEquals(2, draft.entries().size(), "不可扣抵進貨僅 2 筆分錄：成本／應付");
        assertTrue(draft.isBalanced());
        assertTrue(draft.entries().stream().noneMatch(e -> "1142".equals(e.accountCode())),
                "不可扣抵進項稅額不得入 1142");
        assertEquals(10_500_000L, draft.totalDebitMinor(), "成本借方為含稅總額 105,000.00（已含稅額）");
        assertTrue(draft.summary().contains("不可扣抵"), "摘要應標記稅別以利稽核");
        voucherService.post(draft.id(), "Bob");
        long pid = periodId(2026, 11);
        assertEquals(new BigDecimal("0.00"), taxService.computeInputVat(pid),
                "不可扣抵進貨不計入進項稅額");
    }

    @Test
    @DisplayName("TAX-14: 銷貨不得使用不可扣抵稅別")
    void testTax14_NonDeductibleSaleRejected() {
        assertThrows(BusinessException.class, () ->
                taxService.splitSale(new BigDecimal("105000"), TaxPolicy.TaxCategory.NON_DEDUCTIBLE));
        assertThrows(BusinessException.class, () ->
                taxService.createTaxedSaleVoucher("2026-11-05", "銷貨", "Amy",
                        new BigDecimal("105000"), "1122", "4101", TaxPolicy.TaxCategory.NON_DEDUCTIBLE));
    }

    @Test
    @DisplayName("TAX-15: 含稅銷貨傳票以元進位入帳——含稅 1,000：應收 100,000 分、收入 95,200 分、銷項稅 4,800 分")
    void testTax15_TaxedSaleVoucherBooksYuanRoundedAmounts() {
        Voucher draft = taxService.createTaxedSaleVoucher("2026-11-05", "含稅銷貨", "Amy",
                new BigDecimal("1000"));
        assertTrue(draft.isBalanced());
        assertEquals(100_000L, draft.totalDebitMinor(), "應收借方為含稅總額 1,000.00");
        long revCredit = draft.entries().stream()
                .filter(e -> "4101".equals(e.accountCode())).mapToLong(VoucherEntry::creditMinor).sum();
        long vatCredit = draft.entries().stream()
                .filter(e -> "2126".equals(e.accountCode())).mapToLong(VoucherEntry::creditMinor).sum();
        assertEquals(95_200L, revCredit, "收入貸方為未稅淨額 952.00（元進位）");
        assertEquals(4_800L, vatCredit, "銷項稅額貸方為 48.00（元進位）");
    }

    // ================= v4 會計科目 =================

    @Test
    @DisplayName("CHART-01: 原有 28 筆科目全數保留（代碼、名稱皆未變動）")
    void testChart01_Legacy28AccountsPreserved() throws SQLException {
        List<Account> all = accountDao.findAll();
        assertEquals(70, all.size(), "32 筆原有（含 v8 新增 1103／1104／2123／2201）＋31 筆 v4 新增＋2 筆 v6 營業外（7201／7202）＋3 筆 v9 其他綜合損益（3401／3402／3403）＋2 筆 v16 合約資產／負債（1125／2135，R 批）＝70 筆科目");
        for (String code : LEGACY_28_CODES) {
            assertTrue(accountDao.findByCode(code).isPresent(), "原有科目不得消失: " + code);
        }
        Account sales = accountDao.findByCode("4101").orElseThrow();
        assertEquals("銷貨收入", sales.name());
        assertEquals("REVENUE", sales.type());
        assertTrue(sales.isLeaf(), "原有 4101 仍為末級可記帳科目");
    }

    @Test
    @DisplayName("CHART-02: 新增稅務與備抵科目存在、為末級且可記帳")
    void testChart02_NewVatAccountsExistAndAreLeaf() throws SQLException {
        for (String code : List.of("1142", "1143", "2126", "2127", "2128", "2129",
                "1123", "1202", "1511", "1512", "1701", "1711",
                "5102", "5209", "5210", "5211", "6101", "6102", "6103", "6201")) {
            Account acc = accountDao.findByCode(code).orElseThrow(() -> new AssertionError("缺少科目: " + code));
            assertTrue(acc.isLeaf(), "新增科目應為末級: " + code);
            assertTrue(acc.enabled(), "新增科目應為啟用: " + code);
        }
        // 備抵／累計折舊／累計攤銷為貸方正常方向之抵減科目
        assertEquals("CREDIT", accountDao.findByCode("1123").orElseThrow().normalSide());
        assertEquals("CREDIT", accountDao.findByCode("1511").orElseThrow().normalSide());
        assertEquals("CREDIT", accountDao.findByCode("1711").orElseThrow().normalSide());
        assertEquals("CREDIT", accountDao.findByCode("1202").orElseThrow().normalSide());
        assertEquals("DEBIT", accountDao.findByCode("1142").orElseThrow().normalSide());
    }

    @Test
    @DisplayName("CHART-03: 累計折舊科目可記帳（借：折舊費用／貸：累計折舊）")
    void testChart03_AccumulatedDepreciationPostable() throws SQLException {
        Voucher draft = voucherService.createDraft("2026-11-10", "提列折舊", "Amy", List.of(
                entry("5208", "1000.00", "0"),
                entry("1511", "0", "1000.00")
        ));
        voucherService.post(draft.id(), "Bob");
        List<TrialBalanceItem> tb = reportService.getTrialBalance("2026-11-01", "2026-11-30");
        long depCredit = tb.stream().filter(i -> "1511".equals(i.accountCode()))
                .mapToLong(TrialBalanceItem::totalCreditMinor).sum();
        assertEquals(100_000L, depCredit, "累計折舊貸方應為 1,000.00");
    }

    @Test
    @DisplayName("CHART-04: 父子階層—統制科目為非末級且不得記帳，末級科目正確掛接父科目")
    void testChart04_ParentChildHierarchy() throws SQLException {
        Account arParent = accountDao.findByCode("1120").orElseThrow();
        Account allowance = accountDao.findByCode("1123").orElseThrow();
        assertFalse(arParent.isLeaf(), "1120 應收帳款（統制）為非末級");
        assertEquals(arParent.id(), allowance.parentId(), "1123 備抵呆帳之父科目應為 1120");

        Account ppeParent = accountDao.findByCode("1500").orElseThrow();
        assertFalse(ppeParent.isLeaf());
        assertEquals(ppeParent.id(), accountDao.findByCode("1511").orElseThrow().parentId());

        Account taxParent = accountDao.findByCode("2120").orElseThrow();
        assertFalse(taxParent.isLeaf());
        assertEquals(taxParent.id(), accountDao.findByCode("2126").orElseThrow().parentId());
        assertEquals(taxParent.id(), accountDao.findByCode("2127").orElseThrow().parentId());

        Account mfgParent = accountDao.findByCode("6100").orElseThrow();
        assertFalse(mfgParent.isLeaf());
        assertEquals(mfgParent.id(), accountDao.findByCode("6101").orElseThrow().parentId());

        // 非末級統制科目不得直接記帳
        BusinessException be = assertThrows(BusinessException.class, () ->
                voucherService.createDraft("2026-11-10", "誤記統制科目", "Amy", List.of(
                        entry("1120", "1000.00", "0"),
                        entry("4101", "0", "1000.00")
                )));
        assertTrue(be.getMessage().contains("非明細") || be.getMessage().contains("不得直接記帳"),
                "應提示統制科目不得記帳，實際訊息: " + be.getMessage());
        assertEquals(0, voucherDao.countAll(), "違規分錄不得留下任何傳票");
    }

    @Test
    @DisplayName("CHART-05: AccountService 允許建立貸方正常方向之抵減科目，仍拒絕一般資產科目用貸方")
    void testChart05_AccountServiceContraAssetRule() throws SQLException {
        AccountService accountService = new AccountService(accountDao, new AuditDao());
        Account created = accountService.createAccount(
                "1513", "累計折舊—其他設備", "ASSET", "CREDIT", null, "Amy");
        assertEquals("1513", created.code());
        assertEquals("CREDIT", created.normalSide());

        // 1103 已為種子科目（零用金），改以同為一般資產、目前空閒的 1105 驗證同一規則。
        BusinessException be = assertThrows(BusinessException.class, () ->
                accountService.createAccount("1105", "其他現金", "ASSET", "CREDIT", null, "Amy"));
        assertTrue(be.getMessage().contains("正常借貸方應為 DEBIT") || be.getMessage().contains("不符"),
                "一般資產科目仍須為借方正常方向，實際訊息: " + be.getMessage());
    }

    @Test
    @DisplayName("CHART-08: v8 種子科目 1103／1104／2123／2201 存在且與 r13 定義一致")
    void testChart08_V8SeedAccountsExist() throws SQLException {
        // 代號／名稱／類別／正常方向皆照 r13 原值；classification 依 main 慣例
        // （1103／1104／2123 CURRENT、2201 長期借款 NON_CURRENT）。
        // Account 未攜帶 classification，故分類以 SQL 直接驗證。
        assertSeedAccount("1103", "零用金", "ASSET", "DEBIT", "CURRENT");
        assertSeedAccount("1104", "約當現金", "ASSET", "DEBIT", "CURRENT");
        assertSeedAccount("2123", "應付設備款", "LIABILITY", "CREDIT", "CURRENT");
        assertSeedAccount("2201", "長期借款", "LIABILITY", "CREDIT", "NON_CURRENT");
    }

    private void assertSeedAccount(String code, String name, String type, String normalSide,
                                   String classification) throws SQLException {
        Account acc = accountDao.findByCode(code).orElseThrow(() -> new AssertionError("缺少科目: " + code));
        assertEquals(name, acc.name(), "科目 " + code + " 名稱須與 r13 一致");
        assertEquals(type, acc.type(), "科目 " + code + " 類別須與 r13 一致");
        assertEquals(normalSide, acc.normalSide(), "科目 " + code + " 正常方向須與 r13 一致");
        assertTrue(acc.isLeaf(), "科目 " + code + " 應為末級");
        assertTrue(acc.enabled(), "科目 " + code + " 應為啟用");
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT classification FROM accounts WHERE code = ?")) {
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), "科目 " + code + " 應存在");
                assertEquals(classification, rs.getString(1), "科目 " + code + " 分類須符合 main 慣例");
            }
        }
    }

    @Test
    @DisplayName("CHART-06: 6xxx 製造成本科目可記帳且屬費用類")
    void testChart06_ManufacturingCostAccountsPostable() throws SQLException {
        Account mfg = accountDao.findByCode("6101").orElseThrow();
        assertEquals("EXPENSE", mfg.type());
        assertTrue(mfg.isLeaf());
        Voucher draft = voucherService.createDraft("2026-11-12", "領用直接材料", "Amy", List.of(
                entry("6101", "20000.00", "0"),
                entry("1201", "0", "20000.00")
        ));
        voucherService.post(draft.id(), "Bob");
        assertEquals("POSTED", voucherDao.findById(draft.id()).orElseThrow().status());
    }

    @Test
    @DisplayName("CHART-07: v6 營業外損益科目 7201／7202 存在、為末級且借貸方向正確")
    void testChart07_NonOperatingAccountsExist() throws SQLException {
        Account gain = accountDao.findByCode("7201").orElseThrow();
        assertEquals("處分不動產、廠房及設備利益", gain.name());
        assertEquals("REVENUE", gain.type());
        assertEquals("CREDIT", gain.normalSide());
        assertTrue(gain.isLeaf());
        Account loss = accountDao.findByCode("7202").orElseThrow();
        assertEquals("處分不動產、廠房及設備損失", loss.name());
        assertEquals("EXPENSE", loss.type());
        assertEquals("DEBIT", loss.normalSide());
        assertTrue(loss.isLeaf());
    }
}
