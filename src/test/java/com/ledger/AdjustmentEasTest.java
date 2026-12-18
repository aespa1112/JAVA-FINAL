package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AccountDao;
import com.ledger.dao.AuditDao;
import com.ledger.dao.FiscalPeriodDao;
import com.ledger.dao.VoucherDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.Account;
import com.ledger.model.FinancialStatementItem;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.service.AdjustmentService;
import com.ledger.service.ClosingService;
import com.ledger.service.ReportReconciliationService;
import com.ledger.service.ReportService;
import com.ledger.service.VoucherService;
import com.ledger.service.YearEndClosingService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
* 工作流程 B：結帳前調整分錄＋EAS 報表＋年結一致性測試。
*
* <p>注意：本測試檔使用獨立測試庫 {@code data/test_adjust_eas.db}，
* 不動 LedgerSystemTest.java。金額以「分」計（1 元 = 100 分）。</p>
*/
public class AdjustmentEasTest {

private static final String TEST_DB_PATH = "data/test_adjust_eas.db";

private VoucherService voucherService;
private VoucherDao voucherDao;
private AccountDao accountDao;
private FiscalPeriodDao periodDao;
private ClosingService closingService;
private ReportService reportService;
private AdjustmentService adjustmentService;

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
periodDao = new FiscalPeriodDao();
voucherService = new VoucherService(voucherDao, periodDao, new AuditDao(), accountDao);
closingService = new ClosingService(periodDao, new AuditDao());
reportService = new ReportService();
adjustmentService = new AdjustmentService(voucherService, accountDao);

// 確保調整分錄所需的新科目存在（即使科目表合併方式改變，測試仍可獨立成立）
ensureAccount("1511", "累計折舊", "ASSET", "CREDIT");
ensureAccount("1123", "備抵呆帳", "ASSET", "CREDIT");
ensureAccount("5210", "呆帳費用", "EXPENSE", "DEBIT");
ensureAccount("1701", "無形資產", "ASSET", "DEBIT");
ensureAccount("1711", "累計攤銷", "ASSET", "CREDIT");
ensureAccount("5211", "攤銷費用", "EXPENSE", "DEBIT");
ensureAccount("2130", "預收款項", "LIABILITY", "CREDIT");
}

@AfterEach
void tearDown() {
SessionContext.clear();
DbManager.closeCurrent();
}

private void ensureAccount(String code, String name, String type, String normalSide) throws SQLException {
if (accountDao.findByCode(code).isEmpty()) {
try (Connection conn = DbManager.get()) {
accountDao.create(conn, new Account(code, name, type, normalSide));
}
}
}

private VoucherEntry entry(String accountCode, String debitStr, String creditStr) throws SQLException {
Account acc = accountDao.findByCode(accountCode)
.orElseThrow(() -> new IllegalArgumentException("Unknown account: " + accountCode));
return new VoucherEntry(0, acc.id(), "測試分錄",
new BigDecimal(debitStr), new BigDecimal(creditStr));
}

private Voucher post(String date, String summary, List<VoucherEntry> entries) throws SQLException {
Voucher draft = voucherService.createDraft(date, summary, "Amy", entries);
voucherService.post(draft.id(), "Bob");
return voucherDao.findById(draft.id()).orElseThrow();
}

private static long amountOf(List<FinancialStatementItem> items, String code) {
return items.stream().filter(i -> code.equals(i.code()))
.mapToLong(FinancialStatementItem::amountMinor).findFirst().orElse(0L);
}

private static String sectionOf(List<FinancialStatementItem> items, String code) {
return items.stream().filter(i -> code.equals(i.code()))
.map(FinancialStatementItem::section).findFirst().orElse("");
}

private void closeMonths1to11(int year) throws SQLException {
try (Connection conn = DbManager.get()) {
for (int m = 1; m <= 12; m++) {
periodDao.getOrCreate(conn, year, m);
}
}
for (int m = 1; m <= 11; m++) {
closingService.closePeriod(year, m, "Bob");
}
}

// =========================================================================
// (a) 折舊
// =========================================================================

@Test
@DisplayName("B01: 直線法折舊分錄平衡且月提金額正確")
void testB01_DepreciationBalancedAndCorrectAmount() throws SQLException {
// 成本 120,000.00 元／60 個月 → 每月 2,000.00 元（200,000 分）
Voucher draft = adjustmentService.createDepreciationDraft(
"2041-03-31", "Amy", "FA-001", 12_000_000L, 60);
assertTrue(draft.isBalanced(), "調整分錄必須借貸平衡");
assertEquals(200_000L, draft.totalDebitMinor());
assertEquals(200_000L, draft.totalCreditMinor());
assertTrue(AdjustmentService.isAdjustmentVoucher(draft), "摘要須標示");
assertTrue(draft.summary().startsWith(
AdjustmentService.ADJUSTMENT_SUMMARY_PREFIX + "折舊費用"),
"調整分錄摘要應以【調整】前綴開頭，實際摘要：" + draft.summary());
assertFalse(AdjustmentService.isAdjustmentVoucher(null), "無傳票時不應判為調整分錄");

adjustmentService.postAdjustment(draft.id(), "Bob");
Voucher posted = voucherDao.findById(draft.id()).orElseThrow();
assertEquals("POSTED", posted.status());

var tb = reportService.getTrialBalance("2041-03-01", "2041-03-31");
assertEquals(200_000L, amountOfTb(tb, "5208"), "折舊費用借方淨額應為 200,000 分");
assertEquals(200_000L, amountOfTb(tb, "1511"), "累計折舊貸方淨額應為 200,000 分");
}

private static long amountOfTb(List<com.ledger.model.TrialBalanceItem> tb, String code) {
return tb.stream().filter(i -> code.equals(i.accountCode()))
.mapToLong(com.ledger.model.TrialBalanceItem::netMinor).findFirst().orElse(0L);
}

@Test
@DisplayName("B01b: 一般傳票不得判為調整分錄（isAdjustmentVoucher 須能區分，空字串前綴時期此斷言恆為真）")
void testB01b_NormalVoucherIsNotAdjustmentVoucher() throws SQLException {
Voucher normal = post("2041-03-31", "一般銷貨傳票", List.of(
entry("1101", "1000.00", "0"),
entry("4101", "0", "1000.00")));
assertFalse(AdjustmentService.isAdjustmentVoucher(normal),
"一般傳票摘要無【調整】前綴，不得判為調整分錄");
Voucher draft = adjustmentService.createDepreciationDraft(
"2041-03-31", "Amy", "FA-001", 12_000_000L, 60);
assertTrue(AdjustmentService.isAdjustmentVoucher(draft), "調整分錄應判為真");
}

@Test
@DisplayName("B02: 直線法月提金額 HALF_UP 且不得超過成本（提足即停）")
void testB02_DepreciationCappedAtCost() throws SQLException {
// 成本 1,000.00 元（100,000 分）／3 個月 → 每月 333.33 元 HALF_UP 為 33,333 分
assertEquals(33_333L, AdjustmentService.monthlyStraightLineMinor(100_000L, 3));
assertThrows(BusinessException.class,
() -> AdjustmentService.monthlyStraightLineMinor(0L, 12));
assertThrows(BusinessException.class,
() -> AdjustmentService.monthlyStraightLineMinor(100_000L, 0));

for (int day = 5; day <= 7; day++) {
Voucher d = adjustmentService.createDepreciationDraft(
String.format("2041-03-%02d", day), "Amy", "FA-CAP", 100_000L, 3);
adjustmentService.postAdjustment(d.id(), "Bob");
}
// 已提 99,999 分，剩 1 分：第 4 次僅能提 1 分
Voucher last = adjustmentService.createDepreciationDraft(
"2041-03-08", "Amy", "FA-CAP", 100_000L, 3);
assertEquals(1L, last.totalDebitMinor(), "最後一個月應以剩餘帳面價值為上限");
adjustmentService.postAdjustment(last.id(), "Bob");
// 已提足：第 5 次應拒絕
assertThrows(BusinessException.class, () ->
adjustmentService.createDepreciationDraft("2041-03-09", "Amy", "FA-CAP", 100_000L, 3));
}

// =========================================================================
// (b) 攤銷
// =========================================================================

@Test
@DisplayName("B03: 無形資產攤銷分錄平衡且月提金額正確")
void testB03_AmortisationBalancedAndCorrectAmount() throws SQLException {
// 成本 60,000.00 元／24 個月 → 每月 2,500.00 元（250,000 分）
Voucher draft = adjustmentService.createAmortisationDraft(
"2041-03-31", "Amy", "IA-001", 6_000_000L, 24);
assertTrue(draft.isBalanced());
assertEquals(250_000L, draft.totalDebitMinor());
adjustmentService.postAdjustment(draft.id(), "Bob");

var tb = reportService.getTrialBalance("2041-03-01", "2041-03-31");
assertEquals(250_000L, amountOfTb(tb, "5211"), "攤銷費用應為 250,000 分");
assertEquals(250_000L, amountOfTb(tb, "1711"), "累計攤銷應為 250,000 分");
}

// =========================================================================
// (c) 應計／遞延
// =========================================================================

@Test
@DisplayName("B04: 應計費用／應計收入／預付攤銷／預收實現皆平衡且方向正確")
void testB04_AccrualAndDeferral() throws SQLException {
Voucher accruedExp = adjustmentService.createAccruedExpenseDraft(
"2041-03-31", "Amy", "5201", "2122", 500_000L, "3月薪資應計");
assertEquals(500_000L, accruedExp.totalDebitMinor());
adjustmentService.postAdjustment(accruedExp.id(), "Bob");

Voucher accruedRev = adjustmentService.createAccruedRevenueDraft(
"2041-03-31", "Amy", "1122", "4101", 300_000L, "3月勞務已提供未收款");
adjustmentService.postAdjustment(accruedRev.id(), "Bob");

Voucher prepaid = adjustmentService.createPrepaidExpenseAmortisationDraft(
"2041-03-31", "Amy", "5202", "1141", 120_000L, "3月租金攤銷");
adjustmentService.postAdjustment(prepaid.id(), "Bob");

Voucher unearned = adjustmentService.createUnearnedRevenueDraft(
"2041-03-31", "Amy", "2130", "4101", 800_000L, "3月預收收入實現");
adjustmentService.postAdjustment(unearned.id(), "Bob");

var tb = reportService.getTrialBalance("2041-03-01", "2041-03-31");
assertEquals(500_000L, amountOfTb(tb, "5201"));
assertEquals(500_000L, amountOfTb(tb, "2122"));
assertEquals(300_000L, amountOfTb(tb, "1122"));
assertEquals(1_100_000L, amountOfTb(tb, "4101"), "4101 收入合計 3,000 + 8,000 元");
assertEquals(120_000L, amountOfTb(tb, "5202"));
assertEquals(-120_000L, amountOfTb(tb, "1141"), "預付款項借方淨額減少 120,000 分");
assertEquals(-800_000L, amountOfTb(tb, "2130"), "預收收入貸方淨額減少 800,000 分");
}

// =========================================================================
// (d) 存貨盤點
// =========================================================================

@Test
@DisplayName("B05: 存貨盤虧借損失貸存貨；盤盈借存貨貸利益；帳實相符不建分錄")
void testB05_InventoryAdjustment() throws SQLException {
Voucher shortage = adjustmentService.createInventoryAdjustmentDraft(
"2041-03-31", "Amy", 10_000_000L, 9_500_000L);
assertEquals(500_000L, shortage.totalDebitMinor());
assertEquals("5301", voucherDao.findById(shortage.id()).orElseThrow()
.entries().get(0).accountCode(), "盤虧借方應為損失科目");
adjustmentService.postAdjustment(shortage.id(), "Bob");

Voucher surplus = adjustmentService.createInventoryAdjustmentDraft(
"2041-03-31", "Amy", 10_000_000L, 10_500_000L);
adjustmentService.postAdjustment(surplus.id(), "Bob");

assertThrows(BusinessException.class, () ->
adjustmentService.createInventoryAdjustmentDraft("2041-03-31", "Amy", 10_000_000L, 10_000_000L));

var tb = reportService.getTrialBalance("2041-03-01", "2041-03-31");
assertEquals(500_000L, amountOfTb(tb, "5301"));
assertEquals(500_000L, amountOfTb(tb, "4201"));
assertEquals(0L, amountOfTb(tb, "1201"), "盤虧與盤盈對存貨的影響相抵為零");
}

// =========================================================================
// (e) 備抵呆帳
// =========================================================================

@Test
@DisplayName("B06: 備抵呆帳依率提列與指定金額提列皆平衡")
void testB06_BadDebtAllowance() throws SQLException {
// 應收帳款 1,000,000.00 元 × 2% = 20,000.00 元（2,000,000 分）
Voucher byRate = adjustmentService.createBadDebtAllowanceByRateDraft(
"2041-03-31", "Amy", 100_000_000L, new BigDecimal("0.02"),
"5210", "1123");
assertEquals(2_000_000L, byRate.totalDebitMinor());
adjustmentService.postAdjustment(byRate.id(), "Bob");

Voucher fixed = adjustmentService.createBadDebtAllowanceDraft(
"2041-03-31", "Amy", 150_000L);
adjustmentService.postAdjustment(fixed.id(), "Bob");

var tb = reportService.getTrialBalance("2041-03-01", "2041-03-31");
assertEquals(2_150_000L, amountOfTb(tb, "5210"));
assertEquals(2_150_000L, amountOfTb(tb, "1123"));
}

// =========================================================================
// (f) 合約資產／合約負債（R 批，處理準則第 15／25 條 2026-07-03 修正）
// =========================================================================

@Test
@DisplayName("B09: 應計收入借 1125 合約資產、預收實現借 2135 合約負債皆平衡且方向正確")
void testB09_ContractAssetAndLiability() throws SQLException {
assertEquals("1125", AdjustmentService.DEFAULT_CONTRACT_ASSET_CODE);
assertEquals("2135", AdjustmentService.DEFAULT_CONTRACT_LIABILITY_CODE);
assertEquals("1122", AdjustmentService.DEFAULT_RECEIVABLE_CODE, "預設應計收入借方維持 1122 不變");

// 已移轉勞務、未具無條件收款權：借合約資產而非應收帳款
Voucher accruedRev = adjustmentService.createAccruedRevenueDraft(
"2041-03-31", "Amy", AdjustmentService.DEFAULT_CONTRACT_ASSET_CODE, "4102",
400_000L, "3月勞務已移轉未具無條件收款權");
assertTrue(accruedRev.isBalanced());
adjustmentService.postAdjustment(accruedRev.id(), "Bob");

// 合約負債實現：借 2135、貸收入
Voucher unearned = adjustmentService.createUnearnedRevenueDraft(
"2041-03-31", "Amy", AdjustmentService.DEFAULT_CONTRACT_LIABILITY_CODE, "4102",
250_000L, "合約負債移轉勞務實現");
assertTrue(unearned.isBalanced());
adjustmentService.postAdjustment(unearned.id(), "Bob");

var tb = reportService.getTrialBalance("2041-03-01", "2041-03-31");
assertEquals(400_000L, amountOfTb(tb, "1125"), "合約資產借方淨額 400,000 分");
assertEquals(-250_000L, amountOfTb(tb, "2135"), "合約負債貸方淨額減少 250,000 分");
assertEquals(650_000L, amountOfTb(tb, "4102"), "勞務收入合計 4,000 + 2,500 元");
}

@Test
@DisplayName("B10: 備抵呆帳提列基礎含合約資產（應收＋合約資產合計 × 呆帳率）")
void testB10_BadDebtAllowanceIncludesContractAsset() throws SQLException {
// (應收 1,000,000.00 元 + 合約資產 500,000.00 元) × 2% = 30,000.00 元
Voucher byRate = adjustmentService.createBadDebtAllowanceByRateDraft(
"2041-03-31", "Amy", 100_000_000L, 50_000_000L, new BigDecimal("0.02"),
"5210", "1123");
assertEquals(3_000_000L, byRate.totalDebitMinor(),
"提列基礎應含合約資產，僅應收帳款基礎會是 2,000,000 分");
adjustmentService.postAdjustment(byRate.id(), "Bob");

var tb = reportService.getTrialBalance("2041-03-01", "2041-03-31");
assertEquals(3_000_000L, amountOfTb(tb, "5210"));
assertEquals(3_000_000L, amountOfTb(tb, "1123"));

// 驗證：合計為零、任一餘額為負、呆帳率不合皆拒絕
assertThrows(BusinessException.class, () ->
adjustmentService.createBadDebtAllowanceByRateDraft(
"2041-03-31", "Amy", 0L, 0L, new BigDecimal("0.02"), "5210", "1123"));
assertThrows(BusinessException.class, () ->
adjustmentService.createBadDebtAllowanceByRateDraft(
"2041-03-31", "Amy", 100_000L, -1L, new BigDecimal("0.02"), "5210", "1123"));
assertThrows(BusinessException.class, () ->
adjustmentService.createBadDebtAllowanceByRateDraft(
"2041-03-31", "Amy", 0L, 100_000L, BigDecimal.ZERO, "5210", "1123"));
// 僅合約資產有餘額亦可提列（應收為零不拒絕）
Voucher contractOnly = adjustmentService.createBadDebtAllowanceByRateDraft(
"2041-03-31", "Amy", 0L, 10_000_000L, new BigDecimal("0.02"), "5210", "1123");
assertEquals(200_000L, contractOnly.totalDebitMinor());
}

// =========================================================================
// 職責分離與科目防禦
// =========================================================================

@Test
@DisplayName("B07: 調整分錄職責分離（CHECKER 不得制單、MAKER 不得過帳）且缺科目明確報錯")
void testB07_AdjustmentSegregationAndMissingAccount() {
assertThrows(BusinessException.class, () ->
adjustmentService.createDepreciationDraft("2041-03-31", "Bob", "FA-X", 12_000_000L, 60));
Voucher draft = adjustmentService.createDepreciationDraft(
"2041-03-31", "Amy", "FA-X", 12_000_000L, 60);
assertThrows(BusinessException.class, () -> adjustmentService.postAdjustment(draft.id(), "Amy"));
assertThrows(BusinessException.class, () ->
adjustmentService.createDepreciationDraft("2041-03-31", "Amy", "FA-X", 12_000_000L, 60,
"9999", "5208"));
}

// =========================================================================
// 年結關鍵測試
// =========================================================================

@Test
@DisplayName("B08: 年結前後報表一致——3301/3302正確、資產=負債+權益、損益表不歸零")
void testB08_YearEndConsistency() throws SQLException {
int year = 2040;
// 股本 1,000,000 元
post(year + "-01-05", "股東出資", List.of(
entry("1101", "1000000.00", "0"),
entry("3101", "0", "1000000.00")));
// 購置設備 720,000 元
post(year + "-02-10", "購置設備", List.of(
entry("1401", "720000.00", "0"),
entry("1101", "0", "720000.00")));
// 銷貨收入 500,000 元
post(year + "-03-15", "銷貨收入", List.of(
entry("1101", "500000.00", "0"),
entry("4101", "0", "500000.00")));
// 銷貨成本 200,000 元
post(year + "-04-20", "銷貨成本", List.of(
entry("5101", "200000.00", "0"),
entry("1101", "0", "200000.00")));
// 12 月折舊調整：720,000／12 個月 = 每月 60,000 元
Voucher dep = adjustmentService.createDepreciationDraft(
year + "-12-20", "Amy", "FA-2040", 72_000_000L, 12);
assertEquals(6_000_000L, dep.totalDebitMinor());
adjustmentService.postAdjustment(dep.id(), "Bob");

// ---- 年結前：淨利 240,000 元（24,000,000 分）----
var isBefore = reportService.getIncomeStatement(year + "-01-01", year + "-12-31");
assertEquals(50_000_000L, amountOf(isBefore, "OP_REV"), "營業收入淨額 500,000 元");
assertEquals(20_000_000L, amountOf(isBefore, "COGS"), "營業成本 200,000 元");
assertEquals(30_000_000L, amountOf(isBefore, "GROSS_PROFIT"), "營業毛利 300,000 元");
assertEquals(6_000_000L, amountOf(isBefore, "OPEX"), "營業費用 60,000 元（折舊）");
assertEquals(24_000_000L, amountOf(isBefore, "OP_PROFIT"), "營業利益 240,000 元");
assertEquals(24_000_000L, amountOf(isBefore, "NET_INCOME"), "本期淨利 240,000 元");
assertEquals(0L, amountOf(isBefore, "NONOP_INC"), "無營業外收入，佔位為 0");
assertEquals(0L, amountOf(isBefore, "TAX"), "無所得稅費用科目，佔位為 0");

var bsBefore = reportService.getBalanceSheet(year + "-12-31");
assertEquals(24_000_000L, amountOf(bsBefore, "3302"), "年結前 3302 為當年度淨利");
assertEquals(58_000_000L, amountOf(bsBefore, "TOTAL_CUR_ASSET"), "流動資產僅現金 580,000 元");
assertEquals(66_000_000L, amountOf(bsBefore, "TOTAL_NONCUR_ASSET"), "非流動資產 720,000 - 60,000 元");
assertEquals(124_000_000L, amountOf(bsBefore, "TOTAL_ASSET"));
assertEquals(124_000_000L, amountOf(bsBefore, "TOTAL_LIAB_EQUITY"));
assertEquals("流動資產", sectionOf(bsBefore, "1101"));
assertEquals("非流動資產", sectionOf(bsBefore, "1401"));
assertEquals("非流動資產", sectionOf(bsBefore, "1511"), "累計折舊列為非流動資產減項");

// 現金流量表（間接法）：NI 240,000 + 折舊加回 60,000 = CFO 300,000；
// CFI -720,000；CFF +1,000,000；淨變動 +580,000 = 帳列現金
var cfBefore = reportService.getCashFlow(year + "-01-01", year + "-12-31");
assertEquals(24_000_000L, amountOf(cfBefore, "NI"));
assertEquals(6_000_000L, amountOf(cfBefore, "DEP_ADD"), "折舊加回須為實際已過帳金額");
assertEquals(6_000_000L, amountOf(cfBefore, "NONCASH_ADD"));
assertEquals(30_000_000L, amountOf(cfBefore, "CFO"));
assertEquals(-72_000_000L, amountOf(cfBefore, "CFI"));
assertEquals(100_000_000L, amountOf(cfBefore, "CFF"));
assertEquals(58_000_000L, amountOf(cfBefore, "END_CASH"));
assertEquals(58_000_000L, amountOf(cfBefore, "ACTUAL_CASH"));

// ---- 年結 ----
closeMonths1to11(year);
YearEndClosingService ye = new YearEndClosingService();
var ids = ye.closeYear(year, "Amy", "Bob");
assertFalse(ids.isEmpty());
assertEquals(24_000_000L, reportService.getClosingTransferToRetained(year),
"年結轉入 3301 應等於淨利 240,000 元");

// ---- 年結後：3301 含淨利、3302 歸零、資產仍等於負債加權益 ----
var bsAfter = reportService.getBalanceSheet(year + "-12-31");
assertEquals(24_000_000L, amountOf(bsAfter, "3301"), "年結後淨利應轉入保留盈餘");
assertEquals(0L, amountOf(bsAfter, "3302"), "年結後 3302 實際餘額為 0（不得重複計數）");
assertEquals(124_000_000L, amountOf(bsAfter, "TOTAL_ASSET"));
assertEquals(0L, amountOf(bsAfter, "TOTAL_LIAB"));
assertEquals(124_000_000L, amountOf(bsAfter, "TOTAL_EQUITY"));
assertEquals(amountOf(bsAfter, "TOTAL_ASSET"), amountOf(bsAfter, "TOTAL_LIAB_EQUITY"),
"年結後資產負債表必須平衡");

// 損益表年結後不得歸零（年結傳票須排除）
var isAfter = reportService.getIncomeStatement(year + "-01-01", year + "-12-31");
assertEquals(24_000_000L, amountOf(isAfter, "NET_INCOME"), "年結後損益表淨利仍為 240,000 元");
assertEquals(50_000_000L, amountOf(isAfter, "OP_REV"), "年結後營業收入仍為 500,000 元");

// 現金流量表年結後金額不變
var cfAfter = reportService.getCashFlow(year + "-01-01", year + "-12-31");
assertEquals(24_000_000L, amountOf(cfAfter, "NI"));
assertEquals(6_000_000L, amountOf(cfAfter, "DEP_ADD"));
assertEquals(58_000_000L, amountOf(cfAfter, "END_CASH"));
assertEquals(58_000_000L, amountOf(cfAfter, "ACTUAL_CASH"));

// 權益變動表：期初 0 + 淨利 240,000 + 股本 1,000,000 = 期末 1,240,000
var eqAfter = reportService.getEquityChanges(year + "-01-01", year + "-12-31");
assertEquals(0L, amountOf(eqAfter, "BEG"));
assertEquals(24_000_000L, amountOf(eqAfter, "NI"));
assertEquals(100_000_000L, amountOf(eqAfter, "3101"));
assertEquals(0L, amountOf(eqAfter, "OCI"), "其他綜合損益佔位為 0");
assertEquals(24_000_000L, amountOf(eqAfter, "CLOSE_TRANSFER"), "結帳轉入列為資訊列");
assertEquals(124_000_000L, amountOf(eqAfter, "END"), "期末權益 1,240,000 元");

// 全面勾稽（含「損益淨利 vs 3302＋年結轉入」）必須全數通過
var recon = new ReportReconciliationService();
recon.assertAllPass(year + "-01-01", year + "-12-31");
}

@Test
@DisplayName("B09: 未結帳年度 3302 取當年度損益；反結後回復未結帳計算")
void testB09_UnclosedYearAndReopenRestore() throws SQLException {
int year = 2042;
post(year + "-02-01", "收入 1,000 元", List.of(
entry("1101", "1000.00", "0"),
entry("4101", "0", "1000.00")));
post(year + "-02-02", "費用 400 元", List.of(
entry("5101", "400.00", "0"),
entry("1101", "0", "400.00")));

var bs = reportService.getBalanceSheet(year + "-12-31");
assertEquals(60_000L, amountOf(bs, "3302"), "未結帳年度 3302 應為淨利 600 元");
assertEquals(0L, amountOf(bs, "3301"));
assertEquals(amountOf(bs, "TOTAL_ASSET"), amountOf(bs, "TOTAL_LIAB_EQUITY"));

closeMonths1to11(year);
YearEndClosingService ye = new YearEndClosingService();
ye.closeYear(year, "Amy", "Bob");
var bsClosed = reportService.getBalanceSheet(year + "-12-31");
assertEquals(60_000L, amountOf(bsClosed, "3301"), "結帳後淨利轉入 3301");
assertEquals(0L, amountOf(bsClosed, "3302"));

// 反結：3301 轉回、3302 回復為當年度損益，且仍平衡
ye.reopenYear(year, "Bob", "測試反結");
var bsReopened = reportService.getBalanceSheet(year + "-12-31");
assertEquals(0L, amountOf(bsReopened, "3301"), "反結後 3301 不再含該年度淨利");
assertEquals(60_000L, amountOf(bsReopened, "3302"), "反結後 3302 回復為當年度淨利");
assertEquals(amountOf(bsReopened, "TOTAL_ASSET"), amountOf(bsReopened, "TOTAL_LIAB_EQUITY"));
}
}
