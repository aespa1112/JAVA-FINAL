package com.ledger.service;

import com.ledger.config.DbManager;
import com.ledger.dao.AccountDao;
import com.ledger.dao.AccountQueryService;
import com.ledger.exception.BusinessException;
import com.ledger.model.Account;
import com.ledger.model.FixedAsset;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.util.MoneyUtil;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
* 固定資產流程服務：取得、折舊、處分、報廢、耐用年限變更與查詢。
*
* <h2>累計折舊與帳面價值的計算方式（本服務的核心約定）</h2>
* <p>本服務採「直線法、按整月計提」：</p>
* <ul>
* <li>可折舊總額 {@code base = 成本 − 估計殘值}（v6；殘值預設 0 時等同舊版成本）。
* 每月折舊額 {@code monthly = HALF_UP(base ÷ 耐用年限月數)}，
* 與 {@link AdjustmentService#monthlyStraightLineMinor} 完全相同（不另寫公式）。</li>
* <li>經過月數 {@code elapsedMonths} 為自 {@code start_date} 起至指定日期止的
* 「整月數」（{@code ChronoUnit.MONTHS.between}，未滿一個月不計；指定日期
* 早於啟用日時為 0）。</li>
* <li>累計折舊 {@code accumulated = min(monthly × elapsedMonths, base)}，
* 以可折舊總額為上限；帳面價值 {@code bookValue = 成本 − 累計折舊}，
* 最低為殘值（殘值部分永不折舊）。</li>
* <li>這是「應計基礎的理論累計數」，假設每月折舊皆已按月提列；它不直接等於
* 已過帳折舊傳票的合計（後者見
* {@link AdjustmentService#accumulatedDepreciationPosted}，以傳票摘要含
* 資產編號「完整分隔標籤」（資產編號：FA-001）者為準，前綴相同編號不互相
* 誤計；已被已過帳紅字沖銷沖銷的原分錄不計入）。兩者在每月折舊皆按時建立
* 並過帳時一致；若有月份漏提
* 或多提，處分／報廢分錄會在同一張傳票內先做差額 true-up：漏提時借記
* 折舊費用（理論累計數 − 已過帳累計數）、累計折舊僅借記已過帳數；
* 多提時貸記折舊費用迴轉超提數、累計折舊借記已過帳全數。如此處分後
* 累計折舊科目餘額歸零，處分損益仍按理論帳面價值衡量，且漏提的折舊
* 以折舊費用入帳（現金流量表 5208 加回項得以正確加回），而非埋入
* 處分損益。耐用年限變更的追補／迴轉亦以「已過帳累計數」為已提列數，
* 使過帳後累計數等於新年限應有數。</li>
* <li>已處分／報廢資產的帳面價值以處分／報廢日凍結：{@code bookValueAt} 對
* 晚於處分／報廢日的指定日期，改以處分／報廢日計算。</li>
* </ul>
*
* <h2>處分損益科目（v6）</h2>
* <p>依《商業會計處理準則》第 32、36 條，處分不動產、廠房及設備之損益屬於
* 「營業外收益及費損」，不得混入營業收入／營業費用，否則扭曲營業利益：
* 處分利益貸記 {@code 7201 處分不動產、廠房及設備利益}（REVENUE），
* 處分／報廢損失借記 {@code 7202 處分不動產、廠房及設備損失}（EXPENSE）。
* 代號依經濟部「商業會計項目表」（104 年 12 月）：720 處分不動產、廠房及
* 設備損益 → 7201 利益、7202 損失。損益表已將 7xxx 歸類為營業外收支
* （{@code ReportDao.isNonOperatingCode}），故營業利益不再含處分損益；
* 存貨盤盈／盤虧仍沿用 4201／5301（屬營業項目，與處分損益無關）。</p>
*
* <h2>職責分離</h2>
* <p>本服務建立的所有傳票皆為 DRAFT；過帳一律由另一位 CHECKER 經
* {@link VoucherService#post} 執行，本服務不自行過帳。</p>
*/
public class FixedAssetService {

/** 預設價金科目：1101 庫存現金（取得價款／支付價款皆同）。 */
public static final String DEFAULT_CASH_CODE = "1101";
/** 處分利益科目：7201 處分不動產、廠房及設備利益（營業外收益）。 */
public static final String DEFAULT_GAIN_CODE = "7201";
/** 處分／報廢損失科目：7202 處分不動產、廠房及設備損失（營業外費損）。 */
public static final String DEFAULT_LOSS_CODE = "7202";

/** 某資產於某日的帳面價值試算（純計算，不建立傳票）。 */
public record BookValue(
String assetCode,
String asOfDate,
long costMinor,
long salvageValueMinor,
long accumulatedDepreciationMinor,
long bookValueMinor,
long monthlyMinor,
int elapsedMonths
) {
}

private final VoucherCommandService voucherService;
private final AccountQueryService accountDao;
private final AdjustmentService adjustmentService;

public FixedAssetService() {
this(new VoucherService(), new AccountDao(), new AdjustmentService());
}

public FixedAssetService(VoucherCommandService voucherService,
AccountQueryService accountDao,
AdjustmentService adjustmentService) {
this.voucherService = voucherService;
this.accountDao = accountDao;
this.adjustmentService = adjustmentService;
}

// =========================================================================
// 1. 取得
// =========================================================================

/**
* 取得固定資產：於同一交易內建立取得傳票草稿（借 資產科目、貸 現金或應付科目）
* 並登記資產主檔。任一步失敗即整體回滾，不留孤立傳票或孤立主檔。
*
* @param acquisitionDate 取得日期（亦為資產啟用日 start_date 與傳票日期）
* @param paymentAccountCode 支付科目代號（例如 1101 庫存現金、2122 應付帳款）
* @return 已建立的取得傳票草稿（DRAFT）
*/
public Voucher acquireAsset(String assetCode, String name, String assetAccountCode,
long costMinor, int usefulLifeMonths,
String accumulatedDepreciationCode, String depreciationExpenseCode,
String acquisitionDate, String paymentAccountCode, String maker) {
return acquireAsset(assetCode, name, assetAccountCode, costMinor, 0L, usefulLifeMonths,
accumulatedDepreciationCode, depreciationExpenseCode, acquisitionDate,
paymentAccountCode, maker);
}

/**
* 取得固定資產（含估計殘值，v6）：於同一交易內建立取得傳票草稿
* （借 資產科目、貸 現金或應付科目）並登記資產主檔。
*
* @param salvageMinor 估計殘值（分），須 &gt;= 0 且 &lt; 成本
*/
public Voucher acquireAsset(String assetCode, String name, String assetAccountCode,
long costMinor, long salvageMinor, int usefulLifeMonths,
String accumulatedDepreciationCode, String depreciationExpenseCode,
String acquisitionDate, String paymentAccountCode, String maker) {
String date = requireDate(acquisitionDate, "取得日期");
String paymentCode = (paymentAccountCode == null || paymentAccountCode.isBlank())
? DEFAULT_CASH_CODE: paymentAccountCode.trim();
try (Connection conn = DbManager.get()) {
boolean originAutoCommit = conn.getAutoCommit();
conn.setAutoCommit(false);
try {
// 先登記主檔（重複編號、科目不存在、殘值不合法等驗證失敗時，尚未建立任何傳票）。
// 逐次租用制：以同一條交易連線登記，主檔寫入與傳票建立共用同一交易、
// 同一租用連線，任一步失敗即整體回滾（不得再以 DbManager.get() 另取連線）。
adjustmentService.registerAsset(conn, assetCode, name, assetAccountCode,
costMinor, salvageMinor, usefulLifeMonths,
accumulatedDepreciationCode, depreciationExpenseCode, date);
Account asset = requireAccount(conn, assetAccountCode, "資產科目");
Account payment = requireAccount(conn, paymentCode, "支付科目");
String summary = "資產編號：" + assetCode.trim()
+ "（" + (name == null? assetCode.trim(): name.trim()) + "），成本 "
+ MoneyUtil.format(costMinor) + " 元"
+ (salvageMinor > 0? "（殘值 " + MoneyUtil.format(salvageMinor) + " 元）": "")
+ "，耐用年限 " + usefulLifeMonths + " 個月";
List<VoucherEntry> entries = List.of(
new VoucherEntry(1, asset.id(), "取得：借 " + asset.code(), costMinor, 0),
new VoucherEntry(2, payment.id(), "取得：貸 " + payment.code(), 0, costMinor)
);
Voucher created = voucherService.createDraft(conn, date, summary, maker, entries);
conn.commit();
return created;
} catch (Exception e) {
conn.rollback();
if (e instanceof BusinessException be) {
throw be;
}
throw new BusinessException("取得固定資產失敗: " + e.getMessage(), e);
} finally {
conn.setAutoCommit(originAutoCommit);
}
} catch (SQLException e) {
throw new BusinessException("資料庫操作異常: " + e.getMessage(), e);
}
}

/** 以現金（1101 庫存現金）支付的取得。 */
public Voucher acquireAsset(String assetCode, String name, String assetAccountCode,
long costMinor, int usefulLifeMonths,
String accumulatedDepreciationCode, String depreciationExpenseCode,
String acquisitionDate, String maker) {
return acquireAsset(assetCode, name, assetAccountCode, costMinor, usefulLifeMonths,
accumulatedDepreciationCode, depreciationExpenseCode,
acquisitionDate, DEFAULT_CASH_CODE, maker);
}

/** 以現金支付、含估計殘值的取得（v6）。 */
public Voucher acquireAsset(String assetCode, String name, String assetAccountCode,
long costMinor, long salvageMinor, int usefulLifeMonths,
String accumulatedDepreciationCode, String depreciationExpenseCode,
String acquisitionDate, String maker) {
return acquireAsset(assetCode, name, assetAccountCode, costMinor, salvageMinor,
usefulLifeMonths, accumulatedDepreciationCode, depreciationExpenseCode,
acquisitionDate, DEFAULT_CASH_CODE, maker);
}

// =========================================================================
// 2. 每月折舊
// =========================================================================

/** 依資產登記簿提列該資產當月折舊草稿（委派 AdjustmentService；已處分／報廢者拒絕）。 */
public Voucher depreciateAsset(String voucherDate, String maker, String assetCode) {
return adjustmentService.createDepreciationForAssetDraft(voucherDate, maker, assetCode);
}

/**
* 對全部 ACTIVE 資產各提列當月折舊草稿一張。
*
* <p>跳過（不建立分錄、不拋錯）：已提足折舊者（帳面價值已等於殘值或已過帳累計數
* 已達可折舊總額）、月折舊額為零者（可折舊總額極小、年限極長致 HALF_UP 為 0 分）。
* 其餘資產各以自身交易建立一張草稿；某資產建立失敗不影響已建立的其他草稿。</p>
*
* @return 已建立的折舊草稿（依資產編號排序）
*/
public List<Voucher> depreciateAllActiveAssets(String voucherDate, String maker) {
List<Voucher> created = new ArrayList<>();
for (FixedAsset asset: listAssets("ACTIVE")) {
long monthly = AdjustmentService.monthlyStraightLineMinor(
depreciableBaseMinor(asset), asset.usefulLifeMonths());
if (monthly <= 0) {
continue;
}
if (computeBookValue(asset, requireDate(voucherDate, "折舊日期")).bookValueMinor()
<= asset.salvageValueMinor()) {
continue;
}
long posted = adjustmentService.accumulatedDepreciationPosted(
asset.assetCode(), asset.accumulatedDepreciationAccountCode());
if (depreciableBaseMinor(asset) - posted <= 0) {
continue;
}
// 該資產本月已有已過帳折舊時跳過（與已提足者同列；否則批次會因單一資產
// 的重複提列拒絕而整批失敗）。作廢或已沖銷的原分錄不計入，故不影響重提。
if (adjustmentService.hasPostedMonthlyDepreciation(asset.assetCode(),
requireDate(voucherDate, "折舊日期").substring(0, 7))) {
continue;
}
created.add(adjustmentService.createDepreciationForAssetDraft(
voucherDate, maker, asset.assetCode()));
}
return created;
}

// =========================================================================
// 3. 處分
// =========================================================================

/**
* 處分固定資產：於同一交易內建立處分傳票草稿並將資產標記為 DISPOSED。
*
* <p>分錄（金額皆為分；為零的項目不列行）：借 現金／應收（價金）、
* 借 累計折舊（已過帳累計數）、借／貸 折舊費用（僅於已過帳累計數與理論
* 累計數有差額時：漏提補提、多提迴轉，見類別說明）、借 處分損失 7202
* （價金＋理論累計折舊仍不足成本時）、貸 資產科目（成本）、貸 處分利益
* 7201（價金＋理論累計折舊超過成本時）。
* 帳面價值＝成本－理論累計折舊，理論累計折舊＝月折舊額×自啟用日至處分日的整月數、
* 以可折舊總額（成本 − 殘值）為上限（見類別說明）。</p>
*
* @param proceedsMinor 處分價金（分），須 &gt;= 0
* @return 已建立的處分傳票草稿（DRAFT）
*/
public Voucher disposeAsset(String assetCode, String disposalDate, long proceedsMinor, String maker) {
return disposeAsset(assetCode, disposalDate, proceedsMinor, DEFAULT_CASH_CODE, maker);
}

/** 處分固定資產（價金入指定科目，例如 1122 應收帳款）。 */
public Voucher disposeAsset(String assetCode, String disposalDate, long proceedsMinor,
String proceedsAccountCode, String maker) {
return removeAsset(assetCode, disposalDate, proceedsMinor, proceedsAccountCode, maker, false);
}

// =========================================================================
// 4. 報廢
// =========================================================================

/**
* 報廢固定資產（無價金）：與處分相同，價金為 0，剩餘帳面價值全數認列損失
* （借 7202 處分不動產、廠房及設備損失），狀態改為 RETIRED，並記錄 retired_date。
*
* @return 已建立的報廢傳票草稿（DRAFT）
*/
public Voucher retireAsset(String assetCode, String retireDate, String maker) {
return removeAsset(assetCode, retireDate, 0L, DEFAULT_CASH_CODE, maker, true);
}

/**
* 處分／報廢共用實作（同一交易：建立傳票草稿＋更新資產狀態）。
*
* @param retired true 為報廢（狀態 RETIRED、填 retired_date、價金恆為 0），
* false 為處分（狀態 DISPOSED、填 disposal_date／disposal_proceeds_minor）
*/
private Voucher removeAsset(String assetCode, String removeDate, long proceedsMinor,
String proceedsAccountCode, String maker, boolean retired) {
if (proceedsMinor < 0) {
throw new BusinessException("處分價金不得為負數: " + proceedsMinor);
}
if (retired && proceedsMinor!= 0) {
throw new BusinessException("報廢無處分價金，價金必須為 0");
}
String date = requireDate(removeDate, retired? "報廢日期": "處分日期");
String code = requireAssetCode(assetCode);
try (Connection conn = DbManager.get()) {
boolean originAutoCommit = conn.getAutoCommit();
conn.setAutoCommit(false);
try {
FixedAsset asset = loadAsset(conn, code);
if (!asset.isActive()) {
throw new BusinessException("資產 " + code + " 目前狀態為 " + asset.status()
+ "，僅 ACTIVE 資產可" + (retired? "報廢": "處分"));
}
LocalDate start = LocalDate.parse(asset.startDate());
LocalDate remove = LocalDate.parse(date);
if (remove.isBefore(start)) {
throw new BusinessException((retired? "報廢日期": "處分日期")
+ "不得早於資產啟用日 " + asset.startDate());
}
BookValue bv = computeBookValue(asset, date);
long accumulated = bv.accumulatedDepreciationMinor();
// 逐次租用制：以同一條交易連線查詢已過帳累計數（不得再 get()，否則讀到交易外快照）。
long posted = adjustmentService.accumulatedDepreciationPosted(
conn, code, asset.accumulatedDepreciationAccountCode());
long cost = asset.costMinor();
long diff = proceedsMinor + accumulated - cost; // >0 利益，<0 損失
long gain = Math.max(0L, diff);
long loss = Math.max(0L, -diff);

Account assetAccount = requireAccount(conn, asset.assetAccountCode(), "資產科目");
Account accDep = requireAccount(conn, asset.accumulatedDepreciationAccountCode(), "累計折舊科目");
String action = retired? "報廢": "處分";
String summary = "資產編號：" + code
+ "，" + action + "日 " + date + "，帳面價值 "
+ MoneyUtil.format(bv.bookValueMinor()) + " 元（成本 "
+ MoneyUtil.format(cost) + " 元－累計折舊 "
+ MoneyUtil.format(accumulated) + " 元），價金 "
+ MoneyUtil.format(proceedsMinor) + " 元"
+ (gain > 0? "，處分利益 " + MoneyUtil.format(gain) + " 元"
: loss > 0? "，處分損失 " + MoneyUtil.format(loss) + " 元": "")
+ (accumulated > posted? "，補提漏提折舊 "
+ MoneyUtil.format(accumulated - posted) + " 元（已過帳提列 "
+ MoneyUtil.format(posted) + " 元）"
: posted > accumulated? "，迴轉多提折舊 "
+ MoneyUtil.format(posted - accumulated) + " 元（已過帳提列 "
+ MoneyUtil.format(posted) + " 元）": "");
List<VoucherEntry> entries = new ArrayList<>();
int line = 1;
if (proceedsMinor > 0) {
Account proceedsAccount = requireAccount(conn,
(proceedsAccountCode == null || proceedsAccountCode.isBlank())
? DEFAULT_CASH_CODE: proceedsAccountCode.trim(), "價金科目");
entries.add(new VoucherEntry(line++, proceedsAccount.id(),
action + "：借 " + proceedsAccount.code(), proceedsMinor, 0));
}
if (posted > 0) {
entries.add(new VoucherEntry(line++, accDep.id(),
action + "：借 " + accDep.code(), posted, 0));
}
if (accumulated != posted) {
Account depExpense = requireAccount(conn,
asset.depreciationExpenseAccountCode(), "折舊費用科目");
if (accumulated > posted) {
entries.add(new VoucherEntry(line++, depExpense.id(),
action + "：借 " + depExpense.code() + "（補提漏提折舊）",
accumulated - posted, 0));
} else {
entries.add(new VoucherEntry(line++, depExpense.id(),
action + "：貸 " + depExpense.code() + "（迴轉多提折舊）",
0, posted - accumulated));
}
}
if (loss > 0) {
Account lossAccount = requireAccount(conn, DEFAULT_LOSS_CODE, "處分損失科目");
entries.add(new VoucherEntry(line++, lossAccount.id(),
action + "：借 " + lossAccount.code(), loss, 0));
}
entries.add(new VoucherEntry(line++, assetAccount.id(),
action + "：貸 " + assetAccount.code(), 0, cost));
if (gain > 0) {
Account gainAccount = requireAccount(conn, DEFAULT_GAIN_CODE, "處分利益科目");
entries.add(new VoucherEntry(line++, gainAccount.id(),
action + "：貸 " + gainAccount.code(), 0, gain));
}
Voucher created = voucherService.createDraft(conn, date, summary, maker, entries);

String updateSql = retired
? "UPDATE fixed_assets SET status = 'RETIRED', retired_date =?, "
+ "disposal_proceeds_minor = 0, disposal_voucher_id =? "
+ "WHERE asset_code =? AND status = 'ACTIVE'"
: "UPDATE fixed_assets SET status = 'DISPOSED', disposal_date =?, "
+ "disposal_proceeds_minor =?, disposal_voucher_id =? "
+ "WHERE asset_code =? AND status = 'ACTIVE'";
try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
ps.setString(1, date);
if (retired) {
ps.setLong(2, created.id());
ps.setString(3, code);
} else {
ps.setLong(2, proceedsMinor);
ps.setLong(3, created.id());
ps.setString(4, code);
}
int updated = ps.executeUpdate();
if (updated!= 1) {
throw new BusinessException("資產 " + code + " 狀態更新失敗（可能已被處分／報廢）");
}
}
conn.commit();
return created;
} catch (Exception e) {
conn.rollback();
if (e instanceof BusinessException be) {
throw be;
}
throw new BusinessException("固定資產" + (retired? "報廢": "處分") + "失敗: " + e.getMessage(), e);
} finally {
conn.setAutoCommit(originAutoCommit);
}
} catch (SQLException e) {
throw new BusinessException("資料庫操作異常: " + e.getMessage(), e);
}
}

// =========================================================================
// 5. 耐用年限變更＋追補／迴轉
// =========================================================================

/**
* 變更耐用年限並按新年限追補或迴轉折舊（同一交易：更新主檔＋建立追補分錄草稿）。
*
* <p>重算邏輯（皆以 {@code asOfDate} 當日的整月經過月數為準）：</p>
* <ul>
* <li>已提列 {@code taken} 為「已過帳累計折舊」
* （{@link AdjustmentService#accumulatedDepreciationPosted}），而非
* 理論數：若有月份漏提或多提，追補／迴轉額會一併補足／沖回，使過帳後
* 累計數等於新年限應有數；每月皆按時提列時兩者相同。</li>
* <li>新月折舊額 {@code newMonthly = HALF_UP(可折舊總額 ÷ 新年限)}；
* 依新年限應有累計 {@code shouldHave = min(newMonthly × 經過月數, 可折舊總額)}。</li>
* <li>追補額 {@code catchUp = shouldHave − taken}：為正時建立追補分錄
* （借 折舊費用、貸 累計折舊），為負時建立迴轉分錄
* （借 累計折舊、貸 折舊費用），為零時不建立分錄、僅更新年限。</li>
* <li>追補後剩餘帳面價值 {@code 成本 − shouldHave} 恰為
* {@code 殘值 ＋ newMonthly × (新年限 − 經過月數)}（HALF_UP 尾差至多每月 1 分），
* 故未來每月折舊額（可折舊總額 ÷ 新年限）即等於「（剩餘帳面價值 − 殘值）÷ 剩餘月數」，
* 無須另存剩餘價值欄位；上限為可折舊總額的保護亦使追補額永不超過剩餘可折舊額。</li>
* </ul>
*
* @return 追補／迴轉分錄草稿；無須追補（catchUp 為 0）時回傳 {@code null}
*/
public Voucher changeUsefulLife(String assetCode, int newLifeMonths, String asOfDate, String maker) {
if (newLifeMonths <= 0) {
throw new BusinessException("耐用年限（月）必須大於零: " + newLifeMonths);
}
String date = requireDate(asOfDate, "耐用年限變更日");
String code = requireAssetCode(assetCode);
try (Connection conn = DbManager.get()) {
boolean originAutoCommit = conn.getAutoCommit();
conn.setAutoCommit(false);
try {
FixedAsset asset = loadAsset(conn, code);
if (!asset.isActive()) {
throw new BusinessException("資產 " + code + " 目前狀態為 " + asset.status()
+ "，僅 ACTIVE 資產可變更耐用年限");
}
int elapsed = elapsedMonths(LocalDate.parse(asset.startDate()), LocalDate.parse(date));
long newMonthly = AdjustmentService.monthlyStraightLineMinor(
depreciableBaseMinor(asset), newLifeMonths);
// 逐次租用制：以同一條交易連線查詢已過帳累計數（不得再 get()）。
long taken = adjustmentService.accumulatedDepreciationPosted(
conn, code, asset.accumulatedDepreciationAccountCode());
long shouldHave = cappedProduct(newMonthly, elapsed, depreciableBaseMinor(asset));
long catchUp = shouldHave - taken;

Voucher created = null;
if (catchUp > 0) {
created = adjustmentService.createDepreciationAmountDraft(conn, date, maker, code,
catchUp, asset.depreciationExpenseAccountCode(),
asset.accumulatedDepreciationAccountCode(),
"耐用年限變更追補折舊（" + asset.usefulLifeMonths() + " 個月 → "
+ newLifeMonths + " 個月）");
} else if (catchUp < 0) {
created = adjustmentService.createDepreciationAmountDraft(conn, date, maker, code,
-catchUp, asset.accumulatedDepreciationAccountCode(),
asset.depreciationExpenseAccountCode(),
"耐用年限變更迴轉折舊（" + asset.usefulLifeMonths() + " 個月 → "
+ newLifeMonths + " 個月）");
}
try (PreparedStatement ps = conn.prepareStatement(
"UPDATE fixed_assets SET useful_life_months =? "
+ "WHERE asset_code =? AND status = 'ACTIVE'")) {
ps.setInt(1, newLifeMonths);
ps.setString(2, code);
int updated = ps.executeUpdate();
if (updated!= 1) {
throw new BusinessException("資產 " + code + " 耐用年限更新失敗（可能已被處分／報廢）");
}
}
conn.commit();
return created;
} catch (Exception e) {
conn.rollback();
if (e instanceof BusinessException be) {
throw be;
}
throw new BusinessException("變更耐用年限失敗: " + e.getMessage(), e);
} finally {
conn.setAutoCommit(originAutoCommit);
}
} catch (SQLException e) {
throw new BusinessException("資料庫操作異常: " + e.getMessage(), e);
}
}

// =========================================================================
// 6. 查詢
// =========================================================================

/** 列出資產；statusFilter 為 null／空白時列出全部，否則須為 ACTIVE／DISPOSED／RETIRED。 */
public List<FixedAsset> listAssets(String statusFilter) {
String filter = (statusFilter == null || statusFilter.isBlank())
? null: statusFilter.trim().toUpperCase();
if (filter!= null &&!"ACTIVE".equals(filter) &&!"DISPOSED".equals(filter)
&&!"RETIRED".equals(filter)) {
throw new BusinessException("未知的資產狀態篩選條件: " + statusFilter.trim());
}
try (Connection conn = DbManager.get()) {
AdjustmentService.ensureFixedAssetTable(conn);
String sql = "SELECT " + ASSET_COLUMNS + " FROM fixed_assets"
+ (filter == null? "": " WHERE status =?")
+ " ORDER BY asset_code";
try (PreparedStatement ps = conn.prepareStatement(sql)) {
if (filter!= null) {
ps.setString(1, filter);
}
List<FixedAsset> list = new ArrayList<>();
try (ResultSet rs = ps.executeQuery()) {
while (rs.next()) {
list.add(mapRow(rs));
}
}
return list;
}
} catch (SQLException e) {
throw new BusinessException("查詢固定資產失敗: " + e.getMessage(), e);
}
}

/** 依編號查詢資產；不存在時回傳空 Optional。 */
public Optional<FixedAsset> findByCode(String assetCode) {
if (assetCode == null || assetCode.isBlank()) {
return Optional.empty();
}
try (Connection conn = DbManager.get()) {
AdjustmentService.ensureFixedAssetTable(conn);
try (PreparedStatement ps = conn.prepareStatement(
"SELECT " + ASSET_COLUMNS + " FROM fixed_assets WHERE asset_code =?")) {
ps.setString(1, assetCode.trim());
try (ResultSet rs = ps.executeQuery()) {
return rs.next()? Optional.of(mapRow(rs)): Optional.empty();
}
}
} catch (SQLException e) {
throw new BusinessException("查詢固定資產失敗: " + e.getMessage(), e);
}
}

/** 計算某資產於指定日期的帳面價值（純計算，不建立傳票）。 */
public BookValue bookValueAt(String assetCode, String date) {
String asOf = requireDate(date, "帳面價值計算日");
FixedAsset asset = findByCode(assetCode)
.orElseThrow(() -> new BusinessException("固定資產登記簿無此資產編號: "
+ requireAssetCode(assetCode)));
return computeBookValue(asset, asOf);
}

// =========================================================================
// 共用計算與查詢
// =========================================================================

/**
* 自啟用日至指定日期的整月數（未滿一個月不計；指定日期早於啟用日時為 0）。
* 例如啟用日 2026-01-15、指定日 2026-06-14 為 4 個月，2026-06-15 為 5 個月。
*/
public static int elapsedMonths(LocalDate startDate, LocalDate asOfDate) {
if (startDate == null || asOfDate == null) {
return 0;
}
return (int) Math.max(0L, ChronoUnit.MONTHS.between(startDate, asOfDate));
}

/** 依資產主檔與指定日期計算帳面價值（純計算）。已處分／報廢者以處分／報廢日凍結。 */
public static BookValue computeBookValue(FixedAsset asset, String asOfDate) {
LocalDate asOf = LocalDate.parse(asOfDate);
if (asset.isDisposed() && asset.disposalDate()!= null) {
LocalDate disposed = LocalDate.parse(asset.disposalDate());
if (asOf.isAfter(disposed)) {
asOf = disposed;
}
}
if (asset.isRetired() && asset.retiredDate()!= null) {
LocalDate retired = LocalDate.parse(asset.retiredDate());
if (asOf.isAfter(retired)) {
asOf = retired;
}
}
int elapsed = elapsedMonths(LocalDate.parse(asset.startDate()), asOf);
long monthly = AdjustmentService.monthlyStraightLineMinor(
depreciableBaseMinor(asset), asset.usefulLifeMonths());
long accumulated = cappedProduct(monthly, elapsed, depreciableBaseMinor(asset));
return new BookValue(asset.assetCode(), asOf.toString(), asset.costMinor(),
asset.salvageValueMinor(), accumulated, asset.costMinor() - accumulated, monthly, elapsed);
}

/** {@code min(monthly × months, cap)}，以溢位保護處理極端值（溢位時直接取上限）。 */
private static long cappedProduct(long monthly, int months, long cap) {
if (monthly <= 0 || months <= 0) {
return 0L;
}
if (monthly > Long.MAX_VALUE / months) {
return cap;
}
return Math.min(monthly * months, cap);
}

/** 可折舊總額＝成本 − 估計殘值（v6；殘值為 0 時等同成本）。 */
public static long depreciableBaseMinor(FixedAsset asset) {
return asset.costMinor() - asset.salvageValueMinor();
}

private static final String ASSET_COLUMNS = "id, asset_code, name, asset_account_code, "
+ "cost_minor, salvage_value_minor, useful_life_months, accumulated_depreciation_account_code, "
+ "depreciation_expense_account_code, start_date, status, "
+ "disposal_date, disposal_proceeds_minor, retired_date, disposal_voucher_id";

private static FixedAsset mapRow(ResultSet rs) throws SQLException {
Long proceeds = rs.getLong("disposal_proceeds_minor");
if (rs.wasNull()) {
proceeds = null;
}
Long voucherId = rs.getLong("disposal_voucher_id");
if (rs.wasNull()) {
voucherId = null;
}
return new FixedAsset(
rs.getLong("id"),
rs.getString("asset_code"),
rs.getString("name"),
rs.getString("asset_account_code"),
rs.getLong("cost_minor"),
rs.getLong("salvage_value_minor"),
rs.getInt("useful_life_months"),
rs.getString("accumulated_depreciation_account_code"),
rs.getString("depreciation_expense_account_code"),
rs.getString("start_date"),
rs.getString("status"),
rs.getString("disposal_date"),
proceeds,
rs.getString("retired_date"),
voucherId
);
}

private FixedAsset loadAsset(Connection conn, String assetCode) throws SQLException {
AdjustmentService.ensureFixedAssetTable(conn);
try (PreparedStatement ps = conn.prepareStatement(
"SELECT " + ASSET_COLUMNS + " FROM fixed_assets WHERE asset_code =?")) {
ps.setString(1, assetCode);
try (ResultSet rs = ps.executeQuery()) {
if (!rs.next()) {
throw new BusinessException("固定資產登記簿無此資產編號: " + assetCode);
}
return mapRow(rs);
}
}
}

private Account requireAccount(Connection conn, String code, String roleDescription) {
if (code == null || code.isBlank()) {
throw new BusinessException(roleDescription + "：未指定會計科目代號");
}
try {
return accountDao.findByCode(conn, code.trim())
.orElseThrow(() -> new BusinessException(
roleDescription + "：會計科目 " + code.trim() + " 不存在"));
} catch (SQLException e) {
throw new BusinessException("查詢會計科目失敗: " + e.getMessage(), e);
}
}

private static String requireAssetCode(String assetCode) {
if (assetCode == null || assetCode.isBlank()) {
throw new BusinessException("資產編號不可為空");
}
return assetCode.trim();
}

private static String requireDate(String date, String fieldName) {
if (date == null || date.isBlank()) {
throw new BusinessException(fieldName + "不可為空");
}
try {
return LocalDate.parse(date.trim()).toString();
} catch (Exception e) {
throw new BusinessException(fieldName + "格式無效，請使用 YYYY-MM-DD 格式: " + date);
}
}
}
