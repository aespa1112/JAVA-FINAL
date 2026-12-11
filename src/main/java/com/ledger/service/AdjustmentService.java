package com.ledger.service;

import com.ledger.config.DbManager;
import com.ledger.dao.AccountDao;
import com.ledger.dao.AccountQueryService;
import com.ledger.exception.BusinessException;
import com.ledger.model.Account;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.util.MoneyUtil;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;

/**
* 結帳前調整分錄服務（Closing Adjustments，EAS / 商業會計法之期末調整）。
*
* <p>設計要點（請與工作流程 A 併讀）：</p>
* <ul>
* <li>所有調整分錄一律經 {@link VoucherService#createDraft} 建立草稿、再由另一位
* 會計師（CHECKER）{@link VoucherService#post} 過帳；本類別不做任何直接 DB
* 寫入傳票主檔／明細（fixed_assets 資產主檔除外，該表為主檔資料、非傳票，
* 其寫入方式與 {@code AccountDao.create} 相同）。</li>
* <li>調整分錄的身分標記為摘要前綴 {@link #ADJUSTMENT_SUMMARY_PREFIX}（「【調整】」），
* 可用 {@link #isAdjustmentVoucher(Voucher)} 判別。刻意不寫入
* {@code vouchers.voucher_type}：schema.sql 並無該欄位（由
* {@code YearEndClosingService.ensureTable} 於執行期補欄），且
* {@code VoucherService} 沒有傳票類型參數；更重要的是，
* {@code YearEndClosingService.balancesByType} 只結轉
* {@code voucher_type IS NULL / 'NORMAL' / ''} 的傳票——調整分錄保持
* NULL，才能在年結時被正常結轉；若未來以直接 SQL 改寫類型，反而會使
* 調整金額逃過年結，造成損益表／資產負債表不一致。
* 注意：此摘要前綴僅為人工識別與 {@code isAdjustmentVoucher} 判別之用，
* 現金流量表的折舊／攤銷／呆帳加回是依費用科目代號（5208／5211／5209／5210）
* 取已過帳實際發生額，年結識別則依 {@code voucher_type}，皆不依賴本前綴。</li>
* <li>科目一律以「代號」指定、執行期以 {@link AccountDao#findByCode} 解析。
* 累計折舊、備抵呆帳、攤銷費用等科目由工作流程 A 補入標準科目表；
* 若代號不存在，本服務拋出指明代號的 {@link BusinessException}，
* 不以硬編碼金額或靜默零值帶過。預設代號見下方常數（已與工作流程 A 的科目表合併確認）。</li>
* <li>金額以「分」（long minor）計價，直線法月折舊／攤銷採 HALF_UP 四捨五入，
* 並以可折舊總額（成本 − 估計殘值，v6）為上限（已提列累計數＋本月數不得超過
* 可折舊總額；殘值為 0 時等同舊版以成本為上限）。</li>
* </ul>
*/
public class AdjustmentService {

/** 調整分錄摘要前綴（人工識別與 isAdjustmentVoucher 判別之用；現金流量表加回與年結識別皆不依賴本前綴，見類別說明）。 */
public static final String ADJUSTMENT_SUMMARY_PREFIX = "【調整】";

/** 折舊費用（種子科目表已有）。 */
public static final String DEFAULT_DEPRECIATION_EXPENSE_CODE = "5208";
/** 累計折舊（1511 累計折舊—不動產、廠房及設備，工作流程 A 科目表）。 */
public static final String DEFAULT_ACCUMULATED_DEPRECIATION_CODE = "1511";
/** 攤銷費用（5211，工作流程 A 科目表）。 */
public static final String DEFAULT_AMORTISATION_EXPENSE_CODE = "5211";
/** 累計攤銷（1711 累計攤銷—電腦軟體，工作流程 A 科目表）。 */
public static final String DEFAULT_ACCUMULATED_AMORTISATION_CODE = "1711";
/** 無形資產（1701 電腦軟體，工作流程 A 科目表）。 */
public static final String DEFAULT_INTANGIBLE_ASSET_CODE = "1701";
/** 呆帳費用（5210，工作流程 A 科目表）。 */
public static final String DEFAULT_BAD_DEBT_EXPENSE_CODE = "5210";
/** 備抵呆帳（1123，工作流程 A 科目表）。 */
public static final String DEFAULT_ALLOWANCE_DOUBTFUL_CODE = "1123";

/** 預付款項（種子科目表已有）。 */
public static final String DEFAULT_PREPAID_EXPENSE_CODE = "1141";
/** 存貨（種子科目表已有）。 */
public static final String DEFAULT_INVENTORY_CODE = "1201";
/** 存貨盤虧：暫以雜項支出 5301（種子科目表已有）列帳。 */
public static final String DEFAULT_INVENTORY_LOSS_CODE = "5301";
/** 存貨盤盈：暫以其他營業收入 4201（種子科目表已有）列帳。 */
public static final String DEFAULT_INVENTORY_GAIN_CODE = "4201";
/** 應付帳款（種子科目表已有），預設應計費用貸方。 */
public static final String DEFAULT_PAYABLE_CODE = "2122";
/** 應收帳款（種子科目表已有），預設應計收入借方。 */
public static final String DEFAULT_RECEIVABLE_CODE = "1122";

private final VoucherCommandService voucherService;
private final AccountQueryService accountDao;

public AdjustmentService() {
this(new VoucherService(), new AccountDao());
}

public AdjustmentService(VoucherCommandService voucherService, AccountQueryService accountDao) {
this.voucherService = voucherService;
this.accountDao = accountDao;
}

// =========================================================================
// 共用工具
// =========================================================================

/** 判別一張傳票是否為本服務建立的調整分錄（摘要前綴判別）。 */
public static boolean isAdjustmentVoucher(Voucher voucher) {
return voucher!= null && voucher.summary()!= null
&& voucher.summary().startsWith(ADJUSTMENT_SUMMARY_PREFIX);
}

/**
* 直線法每月折舊／攤銷金額（分），HALF_UP。
*
* @param costMinor 成本（分），須 &gt; 0
* @param usefulLifeMonths 耐用年限（月），須 &gt; 0
*/
public static long monthlyStraightLineMinor(long costMinor, int usefulLifeMonths) {
if (costMinor <= 0) {
throw new BusinessException("資產成本必須大於零");
}
if (usefulLifeMonths <= 0) {
throw new BusinessException("耐用年限（月）必須大於零");
}
return BigDecimal.valueOf(costMinor)
.divide(BigDecimal.valueOf(usefulLifeMonths), 0, RoundingMode.HALF_UP)
.longValueExact();
}

private Account requireAccount(String code, String roleDescription) {
if (code == null || code.isBlank()) {
throw new BusinessException(roleDescription + "：未指定會計科目代號");
}
try {
return accountDao.findByCode(code.trim())
.orElseThrow(() -> new BusinessException(
roleDescription + "：會計科目 " + code.trim() + " 不存在，"
+ "請先由工作流程 A 補入標準科目表（或於呼叫時指定已存在的代號）"));
} catch (SQLException e) {
throw new BusinessException("查詢會計科目失敗: " + e.getMessage(), e);
}
}

/**
 * {@link #requireAccount(String, String)} 的共用 Connection 版本：於呼叫端
 * 交易內以同一條連線查詢科目（逐次租用制下，交易內不得再以
 * {@code DbManager.get()} 取得第二條連線，否則讀到交易外快照、寫入亦
 * 不加入同一交易）。
 */
private Account requireAccount(Connection conn, String code, String roleDescription) {
if (code == null || code.isBlank()) {
throw new BusinessException(roleDescription + "：未指定會計科目代號");
}
try {
return accountDao.findByCode(conn, code.trim())
.orElseThrow(() -> new BusinessException(
roleDescription + "：會計科目 " + code.trim() + " 不存在，"
+ "請先由工作流程 A 補入標準科目表（或於呼叫時指定已存在的代號）"));
} catch (SQLException e) {
throw new BusinessException("查詢會計科目失敗: " + e.getMessage(), e);
}
}

private static void requirePositiveAmount(long amountMinor) {
if (amountMinor <= 0) {
throw new BusinessException("調整金額必須大於零（分）: " + amountMinor);
}
}

private static String requireDate(String voucherDate) {
if (voucherDate == null || voucherDate.isBlank()) {
throw new BusinessException("調整分錄日期不可為空");
}
try {
return LocalDate.parse(voucherDate.trim()).toString();
} catch (Exception e) {
throw new BusinessException("調整分錄日期格式無效，請使用 YYYY-MM-DD 格式: " + voucherDate);
}
}

private Voucher createTwoLineDraft(String voucherDate, String maker,
String debitCode, String creditCode,
long amountMinor, String summary) {
requirePositiveAmount(amountMinor);
Account debit = requireAccount(debitCode, "借方科目");
Account credit = requireAccount(creditCode, "貸方科目");
List<VoucherEntry> entries = List.of(
new VoucherEntry(1, debit.id(), "調整：借 " + debit.code(), amountMinor, 0),
new VoucherEntry(2, credit.id(), "調整：貸 " + credit.code(), 0, amountMinor)
);
// VoucherService.validateBalance 會再驗證借貸平衡；此處借貸同額，必平衡。
return voucherService.createDraft(requireDate(voucherDate), summary, maker, entries);
}

/** 由 CHECKER 過帳一張調整分錄草稿（職責分離：制單人不得自行過帳）。 */
public void postAdjustment(long voucherId, String checker) {
voucherService.post(voucherId, checker);
}

// =========================================================================
// (a) 直線法折舊
// =========================================================================

/**
* 建立每月折舊調整分錄草稿：借 折舊費用、貸 累計折舊。
*
* @param assetCode 資產編號（可為 null；提供時寫入摘要並用於累計提列上限控管）
* @param costMinor 資產成本（分）
* @param usefulLifeMonths 耐用年限（月）
*/
public Voucher createDepreciationDraft(String voucherDate, String maker,
String assetCode, long costMinor, int usefulLifeMonths,
String accumulatedDepreciationCode,
String depreciationExpenseCode) {
return createDepreciationDraft(voucherDate, maker, assetCode, costMinor, 0L,
usefulLifeMonths, accumulatedDepreciationCode, depreciationExpenseCode);
}

/**
* 建立每月折舊調整分錄草稿（含估計殘值，v6）。
*
* <p>可折舊總額＝成本 − 殘值（EAS 第 8 號、所得稅法第 54 條）；月折舊額＝
* HALF_UP（可折舊總額 ÷ 耐用月數），累計提列以可折舊總額為上限（殘值部分
* 永不折舊，帳面價值最低為殘值）。殘值為 0 時與舊版行為完全一致。</p>
*
* @param salvageMinor 估計殘值（分），須 &gt;= 0 且 &lt; 成本
*/
public Voucher createDepreciationDraft(String voucherDate, String maker,
String assetCode, long costMinor, long salvageMinor, int usefulLifeMonths,
String accumulatedDepreciationCode,
String depreciationExpenseCode) {
if (salvageMinor < 0 || salvageMinor >= costMinor) {
throw new BusinessException("估計殘值必須 >= 0 且小於成本: 殘值 "
+ MoneyUtil.format(salvageMinor) + " 元，成本 " + MoneyUtil.format(costMinor) + " 元");
}
long baseMinor = costMinor - salvageMinor;
long monthly = monthlyStraightLineMinor(baseMinor, usefulLifeMonths);
if (assetCode!= null &&!assetCode.isBlank()) {
long already = accumulatedDepreciationPosted(assetCode.trim(), accumulatedDepreciationCode);
long remaining = baseMinor - already;
if (remaining <= 0) {
throw new BusinessException("資產 " + assetCode.trim() + " 已提足折舊（累計 "
+ MoneyUtil.format(already) + " 元），不得再提列");
}
monthly = Math.min(monthly, remaining);
}
String assetLabel = (assetCode == null || assetCode.isBlank())? "": "（資產編號：" + assetCode.trim() + "）";
String salvageLabel = salvageMinor > 0
? "（殘值 " + MoneyUtil.format(salvageMinor) + " 元）": "";
String summary = ADJUSTMENT_SUMMARY_PREFIX + "折舊費用" + assetLabel
+ " 每月 " + MoneyUtil.format(monthly) + " 元（成本 "
+ MoneyUtil.format(costMinor) + " 元" + salvageLabel + "／" + usefulLifeMonths + " 個月，直線法）";
return createTwoLineDraft(voucherDate, maker,
depreciationExpenseCode, accumulatedDepreciationCode, monthly, summary);
}

/** 以預設科目（5208／1511）建立每月折舊草稿。 */
public Voucher createDepreciationDraft(String voucherDate, String maker,
String assetCode, long costMinor, int usefulLifeMonths) {
return createDepreciationDraft(voucherDate, maker, assetCode, costMinor, usefulLifeMonths,
DEFAULT_ACCUMULATED_DEPRECIATION_CODE, DEFAULT_DEPRECIATION_EXPENSE_CODE);
}

/**
* 該資產已提列之累計折舊（分）：以已過帳調整分錄摘要含資產編號者、貸記累計折舊科目之合計。
* 若累計折舊科目不存在，回傳 0（由後續 createTwoLineDraft 的科目檢查拋錯）。
* 比對規則與沖銷排除見 {@link #accumulatedDepreciationPosted(Connection, String, String)}：
* 資產編號須以完整分隔標籤出現（FA-001 不誤計 FA-0010），已被已過帳紅字沖銷
* 沖銷的原分錄不計入。攤銷路徑無對應的已提列查詢方法（createAmortisationDraft
* 不做上限控管），故無相同問題可修；其摘要沿用同一標籤格式，日後若新增
* 攤銷已提列查詢，須沿用同一分隔標籤規則。
*/
public long accumulatedDepreciationPosted(String assetCode, String accumulatedDepreciationCode) {
if (assetCode == null || assetCode.isBlank()) {
return 0L;
}
try (Connection conn = DbManager.get()) {
return accumulatedDepreciationPosted(conn, assetCode, accumulatedDepreciationCode);
} catch (SQLException e) {
throw new BusinessException("查詢已提列累計折舊失敗: " + e.getMessage(), e);
}
}

/**
 * {@link #accumulatedDepreciationPosted(String, String)} 的共用 Connection 版本：
 * 於呼叫端交易內以同一條連線查詢（逐次租用制：交易內不得再 get()，
 * 否則讀到交易外快照——例如處分／耐用年限變更交易內須看到同一交易的已過帳數）。
 */
public long accumulatedDepreciationPosted(Connection conn, String assetCode, String accumulatedDepreciationCode) {
if (assetCode == null || assetCode.isBlank()) {
return 0L;
}
String escaped = escapeLike(assetCode.trim());
try (PreparedStatement ps = conn.prepareStatement(
"SELECT COALESCE(SUM(e.credit_minor - e.debit_minor), 0) "
+ "FROM voucher_entries e "
+ "JOIN vouchers v ON v.id = e.voucher_id "
+ "JOIN accounts a ON a.id = e.account_id "
+ "WHERE v.status = 'POSTED' AND a.code =? "
+ "AND (v.summary LIKE ? ESCAPE '\\' OR v.summary LIKE ? ESCAPE '\\') "
+ "AND NOT EXISTS (SELECT 1 FROM vouchers r "
+ "WHERE r.reversed_id = v.id AND r.status = 'POSTED')")) {
ps.setString(1, accumulatedDepreciationCode);
// 折舊／追補／迴轉分錄摘要：「（資產編號：<code>）」；處分／報廢分錄摘要：
// 「資產編號：<code>，」。兩種皆以分隔符結尾，故 FA-001 不會誤計 FA-0010。
ps.setString(2, "%" + ASSET_CODE_LABEL_PREFIX + escaped + ASSET_CODE_LABEL_SUFFIX + "%");
ps.setString(3, "%資產編號：" + escaped + "，%");
try (ResultSet rs = ps.executeQuery()) {
return rs.next()? rs.getLong(1): 0L;
}
} catch (SQLException e) {
throw new BusinessException("查詢已提列累計折舊失敗: " + e.getMessage(), e);
}
}

/** 將 LIKE 萬用字元（%／_）與跳脫字元本身跳脫（ESCAPE '\\'），供摘要比對使用。 */
private static String escapeLike(String value) {
return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
}

/** 每月折舊摘要中資產編號的完整標籤（createDepreciationDraft 寫入的格式；本類別不改摘要格式）。 */
public static final String ASSET_CODE_LABEL_PREFIX = "（資產編號：";
/** 每月折舊摘要中資產編號標籤的結尾。 */
public static final String ASSET_CODE_LABEL_SUFFIX = "）";

/** 重複提列拒絕訊息（草稿建立與過帳共用同一措辭）。 */
private static String duplicateMonthlyDepreciationMessage(String assetCode, String yearMonth) {
return "資產 " + assetCode + " 在 " + yearMonth
+ " 已有已過帳折舊分錄，不得重複提列；如需更正請先以紅字沖銷原分錄";
}

/**
* 該資產在指定年月是否已有已過帳的「每月折舊」分錄。
*
* <p>僅認每月折舊摘要（{@code 【調整】折舊費用（資產編號：<code>） 每月 …}）；
* 耐用年限追補／迴轉分錄（摘要不含「 每月 」）與處分／報廢分錄不計入。
* 已被已過帳紅字沖銷沖銷的原分錄不計（沖銷傳票摘要不含資產編號，以
* {@code reversed_id} 連結排除；僅 DRAFT 的沖銷尚未生效，原分錄仍計入）；
* VOID 分錄從未過帳，本來就不計入。</p>
*
* @param yearMonth 年月（YYYY-MM，例如 2026-02）
*/
public boolean hasPostedMonthlyDepreciation(String assetCode, String yearMonth) {
if (assetCode == null || assetCode.isBlank() || yearMonth == null || yearMonth.isBlank()) {
return false;
}
try (Connection conn = DbManager.get()) {
return hasPostedMonthlyDepreciation(conn, assetCode.trim(), yearMonth.trim());
} catch (SQLException e) {
throw new BusinessException("查詢當月已過帳折舊失敗: " + e.getMessage(), e);
}
}

/**
* {@link #hasPostedMonthlyDepreciation(String, String)} 的共用 Connection 版本：
* 於呼叫端交易內以同一條連線查詢（逐次租用制）。
*/
public static boolean hasPostedMonthlyDepreciation(Connection conn, String assetCode, String yearMonth) {
if (assetCode == null || assetCode.isBlank() || yearMonth == null || yearMonth.isBlank()) {
return false;
}
String escaped = escapeLike(assetCode.trim());
try (PreparedStatement ps = conn.prepareStatement(
"SELECT COUNT(*) FROM vouchers v "
+ "WHERE v.status = 'POSTED' AND substr(v.voucher_date, 1, 7) = ? "
+ "AND v.summary LIKE ? ESCAPE '\\' "
+ "AND NOT EXISTS (SELECT 1 FROM vouchers r "
+ "WHERE r.reversed_id = v.id AND r.status = 'POSTED')")) {
ps.setString(1, yearMonth.trim());
ps.setString(2, "%" + ASSET_CODE_LABEL_PREFIX + escaped + ASSET_CODE_LABEL_SUFFIX + " 每月 %");
try (ResultSet rs = ps.executeQuery()) {
return rs.next() && rs.getInt(1) > 0;
}
} catch (SQLException e) {
throw new BusinessException("查詢當月已過帳折舊失敗: " + e.getMessage(), e);
}
}

/**
* 過帳時點的每月折舊重複提列檢查（供 {@code VoucherService.post} 委派呼叫；
* 本方法為靜態、無狀態，{@code VoucherService} 不因此持有
* {@code AdjustmentService} 實例，post() 本身保持通用）。
*
* <p>僅攔截「每月折舊」草稿（摘要以「【調整】折舊費用（資產編號：…） 每月 」
* 開頭），且僅當該資產登記於 {@code fixed_assets} 登記簿時才攔截——
* 登記簿是每月折舊循環的適用範圍；未登記的臨時調整分錄（例如測試 B02 的
* FA-CAP，以通用調整路徑多次提列）不在此攔截，其上限仍由
* {@code createDepreciationDraft} 的提足檢查控管。耐用年限追補／迴轉分錄
* （{@code createDepreciationAmountDraft}）摘要不含「 每月 」，不受影響；
* 處分／報廢分錄亦非每月折舊摘要，不受影響。</p>
*
* <p>草稿建立時點的檢查見 {@link #createDepreciationForAssetDraft}；過帳時點
* 的本檢查補上「先建兩張草稿、再逐張過帳」的缺口（草稿建立時另一張尚未過帳，
* 故草稿檢查看不到它）。</p>
*/
public static void assertNoDuplicateMonthlyDepreciation(Connection conn, Voucher voucher) {
if (voucher == null || voucher.summary() == null || voucher.voucherDate() == null) {
return;
}
String summary = voucher.summary();
if (!summary.startsWith(ADJUSTMENT_SUMMARY_PREFIX + "折舊費用")) {
return;
}
int labelStart = summary.indexOf(ASSET_CODE_LABEL_PREFIX);
if (labelStart < 0) {
return;
}
int codeStart = labelStart + ASSET_CODE_LABEL_PREFIX.length();
int labelEnd = summary.indexOf(ASSET_CODE_LABEL_SUFFIX, codeStart);
if (labelEnd < 0) {
return;
}
if (!summary.substring(labelEnd).contains(" 每月 ")) {
return;
}
String assetCode = summary.substring(codeStart, labelEnd).trim();
if (assetCode.isEmpty() || voucher.voucherDate().length() < 7) {
return;
}
try {
ensureFixedAssetTable(conn);
try (PreparedStatement ps = conn.prepareStatement(
"SELECT COUNT(*) FROM fixed_assets WHERE asset_code = ?")) {
ps.setString(1, assetCode);
try (ResultSet rs = ps.executeQuery()) {
if (!rs.next() || rs.getInt(1) == 0) {
return;
}
}
}
} catch (SQLException e) {
throw new BusinessException("查詢固定資產登記簿失敗: " + e.getMessage(), e);
}
String yearMonth = voucher.voucherDate().substring(0, 7);
if (hasPostedMonthlyDepreciation(conn, assetCode, yearMonth)) {
throw new BusinessException(duplicateMonthlyDepreciationMessage(assetCode, yearMonth));
}
}

// =========================================================================
// (b) 攤銷（無形資產，直線法，與折舊同一模式）
// =========================================================================

/** 建立每月攤銷調整分錄草稿：借 攤銷費用、貸 累計攤銷。 */
public Voucher createAmortisationDraft(String voucherDate, String maker,
String assetCode, long costMinor, int usefulLifeMonths,
String accumulatedAmortisationCode,
String amortisationExpenseCode) {
long monthly = monthlyStraightLineMinor(costMinor, usefulLifeMonths);
String assetLabel = (assetCode == null || assetCode.isBlank())? "": "（資產編號：" + assetCode.trim() + "）";
String summary = ADJUSTMENT_SUMMARY_PREFIX + "攤銷費用" + assetLabel
+ " 每月 " + MoneyUtil.format(monthly) + " 元（成本 "
+ MoneyUtil.format(costMinor) + " 元／" + usefulLifeMonths + " 個月，直線法）";
return createTwoLineDraft(voucherDate, maker,
amortisationExpenseCode, accumulatedAmortisationCode, monthly, summary);
}

/** 以預設科目（5211／1711）建立每月攤銷草稿。 */
public Voucher createAmortisationDraft(String voucherDate, String maker,
String assetCode, long costMinor, int usefulLifeMonths) {
return createAmortisationDraft(voucherDate, maker, assetCode, costMinor, usefulLifeMonths,
DEFAULT_ACCUMULATED_AMORTISATION_CODE, DEFAULT_AMORTISATION_EXPENSE_CODE);
}

// =========================================================================
// (c) 應計／遞延範本（參數化科目對＋金額）
// =========================================================================

/** 應計費用：借 費用、貸 應付項目（預設貸方 2122 應付帳款）。 */
public Voucher createAccruedExpenseDraft(String voucherDate, String maker,
String expenseCode, String payableCode,
long amountMinor, String description) {
return createTwoLineDraft(voucherDate, maker, expenseCode, payableCode, amountMinor,
ADJUSTMENT_SUMMARY_PREFIX + "應計費用：" + nullSafe(description));
}

/** 應計收入：借 應收項目（預設借方 1122 應收帳款）、貸 收入。 */
public Voucher createAccruedRevenueDraft(String voucherDate, String maker,
String receivableCode, String revenueCode,
long amountMinor, String description) {
return createTwoLineDraft(voucherDate, maker, receivableCode, revenueCode, amountMinor,
ADJUSTMENT_SUMMARY_PREFIX + "應計收入：" + nullSafe(description));
}

/**
* 預付費用攤銷（遞延費用實現）：借 費用、貸 預付款項（預設貸方 1141）。
* 注意：預付當下支付現金的分錄屬一般傳票，不屬調整分錄。
*/
public Voucher createPrepaidExpenseAmortisationDraft(String voucherDate, String maker,
String expenseCode, String prepaidCode,
long amountMinor, String description) {
return createTwoLineDraft(voucherDate, maker, expenseCode, prepaidCode, amountMinor,
ADJUSTMENT_SUMMARY_PREFIX + "預付費用攤銷：" + nullSafe(description));
}

/**
* 預收收入實現（遞延收入實現）：借 預收項目、貸 收入。
* 種子科目表無預收收入科目，呼叫端須傳入已存在的預收負債科目代號
*（例如工作流程 A 補入之 2130 預收款項，合併時確認）。
*/
public Voucher createUnearnedRevenueDraft(String voucherDate, String maker,
String unearnedCode, String revenueCode,
long amountMinor, String description) {
return createTwoLineDraft(voucherDate, maker, unearnedCode, revenueCode, amountMinor,
ADJUSTMENT_SUMMARY_PREFIX + "預收收入實現：" + nullSafe(description));
}

private static String nullSafe(String s) {
return (s == null || s.isBlank())? "": s.trim();
}

// =========================================================================
// (d) 存貨盤點調整
// =========================================================================

/**
* 存貨盤點調整。
*
* @param bookMinor 帳面存貨（分）
* @param countedMinor 盤點存貨（分）
* @param inventoryCode 存貨科目（預設 1201）
* @param lossCode 盤虧損失科目（預設 5301 雜項支出）
* @param gainCode 盤盈利益科目（預設 4201 其他營業收入）
* @return 已建立的草稿；帳實相符（差額為零）時拋錯、不建立分錄
*/
public Voucher createInventoryAdjustmentDraft(String voucherDate, String maker,
long bookMinor, long countedMinor,
String inventoryCode, String lossCode, String gainCode) {
long diff = countedMinor - bookMinor;
if (diff == 0) {
throw new BusinessException("存貨帳實相符，無須盤點調整分錄");
}
if (diff < 0) {
long shortage = -diff;
return createTwoLineDraft(voucherDate, maker, lossCode, inventoryCode, shortage,
ADJUSTMENT_SUMMARY_PREFIX + "存貨盤虧 " + MoneyUtil.format(shortage)
+ " 元（帳面 " + MoneyUtil.format(bookMinor) + " 元，盤點 "
+ MoneyUtil.format(countedMinor) + " 元）");
}
return createTwoLineDraft(voucherDate, maker, inventoryCode, gainCode, diff,
ADJUSTMENT_SUMMARY_PREFIX + "存貨盤盈 " + MoneyUtil.format(diff)
+ " 元（帳面 " + MoneyUtil.format(bookMinor) + " 元，盤點 "
+ MoneyUtil.format(countedMinor) + " 元）");
}

/** 以預設科目（1201／5301／4201）建立存貨盤點調整草稿。 */
public Voucher createInventoryAdjustmentDraft(String voucherDate, String maker,
long bookMinor, long countedMinor) {
return createInventoryAdjustmentDraft(voucherDate, maker, bookMinor, countedMinor,
DEFAULT_INVENTORY_CODE, DEFAULT_INVENTORY_LOSS_CODE, DEFAULT_INVENTORY_GAIN_CODE);
}

// =========================================================================
// (e) 備抵呆帳
// =========================================================================

/** 備抵呆帳提列：借 呆帳費用（預設 5210）、貸 備抵呆帳（預設 1123）。 */
public Voucher createBadDebtAllowanceDraft(String voucherDate, String maker,
long allowanceAmountMinor,
String badDebtExpenseCode, String allowanceCode) {
return createTwoLineDraft(voucherDate, maker, badDebtExpenseCode, allowanceCode,
allowanceAmountMinor,
ADJUSTMENT_SUMMARY_PREFIX + "備抵呆帳提列 " + MoneyUtil.format(allowanceAmountMinor) + " 元");
}

/** 以預設科目（5210／1123）提列備抵呆帳。 */
public Voucher createBadDebtAllowanceDraft(String voucherDate, String maker, long allowanceAmountMinor) {
return createBadDebtAllowanceDraft(voucherDate, maker, allowanceAmountMinor,
DEFAULT_BAD_DEBT_EXPENSE_CODE, DEFAULT_ALLOWANCE_DOUBTFUL_CODE);
}

/**
* 依應收帳款餘額 × 呆帳率提列備抵呆帳（金額 HALF_UP 至分）。
*
* @param receivableBalanceMinor 應收帳款餘額（分），須 &gt; 0
* @param allowanceRate 呆帳率（例如 0.02 表 2%），須 &gt; 0 且 &lt;= 1
*/
public Voucher createBadDebtAllowanceByRateDraft(String voucherDate, String maker,
long receivableBalanceMinor, BigDecimal allowanceRate,
String badDebtExpenseCode, String allowanceCode) {
if (receivableBalanceMinor <= 0) {
throw new BusinessException("應收帳款餘額必須大於零");
}
if (allowanceRate == null || allowanceRate.compareTo(BigDecimal.ZERO) <= 0
|| allowanceRate.compareTo(BigDecimal.ONE) > 0) {
throw new BusinessException("呆帳率必須介於 0 與 1 之間");
}
long amount = BigDecimal.valueOf(receivableBalanceMinor)
.multiply(allowanceRate)
.setScale(0, RoundingMode.HALF_UP)
.longValueExact();
return createBadDebtAllowanceDraft(voucherDate, maker, amount, badDebtExpenseCode, allowanceCode);
}

/**
* 以指定金額建立折舊／折舊迴轉調整分錄草稿（兩行分錄，借／貸科目由呼叫端指定）。
*
* <p>供 {@code FixedAssetService.changeUsefulLife} 的追補／迴轉分錄使用：
* 追補提列時借 折舊費用、貸 累計折舊；迴轉時借 累計折舊、貸 折舊費用。
* 與 {@link #createDepreciationDraft} 不同，本方法不重算直線法月折舊、
* 不做「已提足」上限檢查——金額由呼叫端依新耐用年限重算後傳入。
* 摘要含資產編號，故過帳後會計入
* {@link #accumulatedDepreciationPosted} 的已提列累計數，後續每月折舊的
* 上限控管保持一致。</p>
*
* @param amountMinor 分錄金額（分），須 &gt; 0
* @param description 分錄說明（寫入摘要）
*/
public Voucher createDepreciationAmountDraft(String voucherDate, String maker,
String assetCode, long amountMinor,
String debitCode, String creditCode, String description) {
try (Connection conn = DbManager.get()) {
boolean originAutoCommit = conn.getAutoCommit();
conn.setAutoCommit(false);
try {
Voucher created = createDepreciationAmountDraft(conn, voucherDate, maker,
assetCode, amountMinor, debitCode, creditCode, description);
conn.commit();
return created;
} catch (Exception e) {
conn.rollback();
if (e instanceof BusinessException be) {
throw be;
}
throw new BusinessException("建立折舊調整分錄草稿失敗: " + e.getMessage(), e);
} finally {
conn.setAutoCommit(originAutoCommit);
}
} catch (SQLException e) {
throw new BusinessException("資料庫操作異常: " + e.getMessage(), e);
}
}

/**
* {@link #createDepreciationAmountDraft(String, String, String, long, String, String, String)}
* 的共用 Connection 版本：不管理交易，供需在同一交易內同時異動資產主檔的
* 流程（如耐用年限變更）使用，交易邊界由呼叫端負責。
*/
public Voucher createDepreciationAmountDraft(Connection conn, String voucherDate, String maker,
String assetCode, long amountMinor,
String debitCode, String creditCode, String description) {
requirePositiveAmount(amountMinor);
Account debit = requireAccount(conn, debitCode, "借方科目");
Account credit = requireAccount(conn, creditCode, "貸方科目");
// 注意：此為共用 Connection 版本，科目查詢必須用同一條 conn（逐次租用制下
// 交易內不得再以 DbManager.get() 取得第二條連線，否則寫入不加入同一交易）。
String assetLabel = (assetCode == null || assetCode.isBlank())? "": "（資產編號：" + assetCode.trim() + "）";
String summary = ADJUSTMENT_SUMMARY_PREFIX + nullSafe(description) + assetLabel
+ " " + MoneyUtil.format(amountMinor) + " 元";
List<VoucherEntry> entries = List.of(
new VoucherEntry(1, debit.id(), "調整：借 " + debit.code(), amountMinor, 0),
new VoucherEntry(2, credit.id(), "調整：貸 " + credit.code(), 0, amountMinor)
);
return voucherService.createDraft(conn, requireDate(voucherDate), summary, maker, entries);
}

// =========================================================================
// 最小固定資產登記簿（主檔；供折舊按資產編號提列與上限控管）
// =========================================================================

/**
* 登記一筆固定資產（主檔寫入，非傳票；寫入方式與 {@code AccountDao.create} 相同）。
* 若 {@code fixed_assets} 表尚未建立（未執行 MIGRATION-v4），先行建表。
* 殘值預設 0（與舊版全額攤提一致）。
*/
public void registerAsset(String assetCode, String name, String assetAccountCode,
long costMinor, int usefulLifeMonths,
String accumulatedDepreciationCode, String depreciationExpenseCode,
String startDate) {
registerAsset(assetCode, name, assetAccountCode, costMinor, 0L, usefulLifeMonths,
accumulatedDepreciationCode, depreciationExpenseCode, startDate);
}

/**
* 登記一筆固定資產（含估計殘值，v6）。
*
* @param salvageMinor 估計殘值（分），須 &gt;= 0 且 &lt; 成本（EAS 第 8 號、
*                      所得稅法第 54 條：應折舊總額＝成本 − 殘值）
*/
public void registerAsset(String assetCode, String name, String assetAccountCode,
long costMinor, long salvageMinor, int usefulLifeMonths,
String accumulatedDepreciationCode, String depreciationExpenseCode,
String startDate) {
try (Connection conn = DbManager.get()) {
registerAsset(conn, assetCode, name, assetAccountCode, costMinor, salvageMinor,
usefulLifeMonths, accumulatedDepreciationCode, depreciationExpenseCode, startDate);
} catch (SQLException e) {
throw new BusinessException("登記固定資產失敗: " + e.getMessage(), e);
}
}

/**
 * {@link #registerAsset(String, String, String, long, long, int, String, String, String)}
 * 的共用 Connection 版本：不取得新連線，供需在同一交易內同時建立傳票的流程
 * （如 {@code FixedAssetService.acquireAsset}）使用，登記寫入與傳票建立共用
 * 同一條租用連線、同一交易，任一步失敗即整體回滾。
 */
public void registerAsset(Connection conn, String assetCode, String name, String assetAccountCode,
long costMinor, long salvageMinor, int usefulLifeMonths,
String accumulatedDepreciationCode, String depreciationExpenseCode,
String startDate) {
if (assetCode == null || assetCode.isBlank()) {
throw new BusinessException("資產編號不可為空");
}
if (costMinor <= 0 || usefulLifeMonths <= 0) {
throw new BusinessException("資產成本與耐用年限（月）必須大於零");
}
if (salvageMinor < 0 || salvageMinor >= costMinor) {
throw new BusinessException("估計殘值必須 >= 0 且小於成本: 殘值 "
+ MoneyUtil.format(salvageMinor) + " 元，成本 " + MoneyUtil.format(costMinor) + " 元");
}
requireAccount(conn, assetAccountCode, "資產科目");
requireAccount(conn, accumulatedDepreciationCode, "累計折舊科目");
requireAccount(conn, depreciationExpenseCode, "折舊費用科目");
try {
ensureFixedAssetTable(conn);
try (PreparedStatement ps = conn.prepareStatement(
"INSERT INTO fixed_assets (asset_code, name, asset_account_code, cost_minor, "
+ "salvage_value_minor, useful_life_months, accumulated_depreciation_account_code, "
+ "depreciation_expense_account_code, start_date, status) "
+ "VALUES (?,?,?,?,?,?,?,?,?, 'ACTIVE')")) {
ps.setString(1, assetCode.trim());
ps.setString(2, name == null? assetCode.trim(): name.trim());
ps.setString(3, assetAccountCode.trim());
ps.setLong(4, costMinor);
ps.setLong(5, salvageMinor);
ps.setInt(6, usefulLifeMonths);
ps.setString(7, accumulatedDepreciationCode.trim());
ps.setString(8, depreciationExpenseCode.trim());
ps.setString(9, requireDate(startDate));
ps.executeUpdate();
}
} catch (SQLException e) {
throw new BusinessException("登記固定資產失敗: " + e.getMessage(), e);
}
}

/** 依資產登記簿提列該資產當月折舊草稿（金額與上限控管同直線法）。
* 同一資產同一月份已有已過帳折舊時拒絕重複提列（見 hasPostedMonthlyDepreciation；
* 作廢或已沖銷的原分錄不計入，故不阻擋重提）。 */
public Voucher createDepreciationForAssetDraft(String voucherDate, String maker, String assetCode) {
if (assetCode == null || assetCode.isBlank()) {
throw new BusinessException("資產編號不可為空");
}
try (Connection conn = DbManager.get()) {
ensureFixedAssetTable(conn);
try (PreparedStatement ps = conn.prepareStatement(
"SELECT cost_minor, salvage_value_minor, useful_life_months, accumulated_depreciation_account_code, "
+ "depreciation_expense_account_code FROM fixed_assets "
+ "WHERE asset_code =? AND status = 'ACTIVE'")) {
ps.setString(1, assetCode.trim());
try (ResultSet rs = ps.executeQuery()) {
if (!rs.next()) {
throw new BusinessException("固定資產登記簿無此資產編號（或已停用）: " + assetCode.trim());
}
// 重複提列防線（草稿建立時點；過帳時點另由 VoucherService.post 委派
// assertNoDuplicateMonthlyDepreciation 把關，補上「先建兩張草稿再逐張過帳」的缺口）。
// 僅登記簿路徑受限：通用調整路徑 createDepreciationDraft（未登記資產，
// 例如測試 B02 的 FA-CAP）不在此攔截，其上限仍由提足檢查控管。
String month = requireDate(voucherDate).substring(0, 7);
if (hasPostedMonthlyDepreciation(conn, assetCode.trim(), month)) {
throw new BusinessException(
duplicateMonthlyDepreciationMessage(assetCode.trim(), month));
}
return createDepreciationDraft(voucherDate, maker, assetCode.trim(),
rs.getLong("cost_minor"), rs.getLong("salvage_value_minor"),
rs.getInt("useful_life_months"),
rs.getString("accumulated_depreciation_account_code"),
rs.getString("depreciation_expense_account_code"));
}
}
} catch (SQLException e) {
throw new BusinessException("查詢固定資產登記簿失敗: " + e.getMessage(), e);
}
}

/** 建表（若不存在）：與 MIGRATION-v6-optimization.sql／schema.sql 相同定義，冪等。
* 既有表不因 CREATE TABLE IF NOT EXISTS 而改變，故再以 safeAddColumn
* 逐一補上 v5／v6 新增欄位（disposal_date／disposal_proceeds_minor／
* retired_date／disposal_voucher_id／salvage_value_minor）。注意：status CHECK 擴充與
* 殘值 CHECK 無法以 ADD COLUMN 完成，舊表須經 DbManager.migrateToV5／migrateToV6
* 重建；本方法不重建表（新建庫由 schema.sql 直接建立正確定義；舊庫升級走
* migrateSchema 的 v5／v6 分支）。 */
public static void ensureFixedAssetTable(Connection conn) throws SQLException {
try (PreparedStatement ps = conn.prepareStatement(
"CREATE TABLE IF NOT EXISTS fixed_assets ("
+ "id INTEGER PRIMARY KEY AUTOINCREMENT, "
+ "asset_code TEXT NOT NULL UNIQUE, "
+ "name TEXT NOT NULL, "
+ "asset_account_code TEXT NOT NULL, "
+ "cost_minor INTEGER NOT NULL CHECK (cost_minor > 0), "
+ "useful_life_months INTEGER NOT NULL CHECK (useful_life_months > 0), "
+ "salvage_value_minor INTEGER NOT NULL DEFAULT 0 "
+ "CHECK (salvage_value_minor >= 0 AND salvage_value_minor < cost_minor), "
+ "accumulated_depreciation_account_code TEXT NOT NULL, "
+ "depreciation_expense_account_code TEXT NOT NULL, "
+ "start_date TEXT NOT NULL, "
+ "status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','DISPOSED','RETIRED')), "
+ "disposal_date TEXT, "
+ "disposal_proceeds_minor INTEGER, "
+ "retired_date TEXT, "
+ "disposal_voucher_id INTEGER REFERENCES vouchers(id)"
+ ")")) {
ps.execute();
}
safeAddColumn(conn, "fixed_assets", "disposal_date", "TEXT");
safeAddColumn(conn, "fixed_assets", "disposal_proceeds_minor", "INTEGER");
safeAddColumn(conn, "fixed_assets", "retired_date", "TEXT");
safeAddColumn(conn, "fixed_assets", "disposal_voucher_id", "INTEGER REFERENCES vouchers(id)");
safeAddColumn(conn, "fixed_assets", "salvage_value_minor", "INTEGER NOT NULL DEFAULT 0");
}

/** 與 YearEndSchema.safeAddColumn 相同模式：欄位不存在時才 ALTER TABLE 補欄。 */
private static void safeAddColumn(Connection conn, String table, String column, String definition) throws SQLException {
java.util.Set<String> cols = new java.util.HashSet<>();
try (java.sql.Statement st = conn.createStatement();
java.sql.ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
while (rs.next()) {
cols.add(rs.getString("name").toLowerCase());
}
}
if (!cols.contains(column.toLowerCase())) {
try (java.sql.Statement st = conn.createStatement()) {
st.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
} catch (SQLException e) {
java.util.Set<String> recheck = new java.util.HashSet<>();
try (java.sql.Statement st = conn.createStatement();
java.sql.ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
while (rs.next()) {
recheck.add(rs.getString("name").toLowerCase());
}
}
if (!recheck.contains(column.toLowerCase())) {
throw new SQLException("資料表 [" + table + "] 結構升級失敗，無法新增欄位 [" + column + "]: " + e.getMessage(), e);
}
}
}
}
}
