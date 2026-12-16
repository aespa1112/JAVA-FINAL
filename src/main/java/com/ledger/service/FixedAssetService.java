package com.ledger.service;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AccountDao;
import com.ledger.dao.AccountQueryService;
import com.ledger.dao.AuditDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.Account;
import com.ledger.model.FixedAsset;
import com.ledger.model.OperatorRole;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.util.MoneyUtil;
import java.math.BigDecimal;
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
* <h2>累計折舊與帳面價值的計算方式（本服務的核心約定，v9 多種折舊方法）</h2>
* <p>本服務依資產登記的折舊方法提列（預設直線法；見
* {@link FixedAsset.DepreciationMethod} 與 {@code docs/depreciation-methods-note.md}）：</p>
* <ul>
* <li>直線法：每月折舊額 {@code monthly = HALF_UP((成本 − 殘值) ÷ 耐用年限月數)}，
* 與 {@link AdjustmentService#monthlyStraightLineMinor} 完全相同（不另寫公式）。</li>
* <li>定率遞減法：定率＝1−(殘值÷成本)^(1÷耐用年數)，每月＝期初帳面價值×定率÷12；
* 末年改按剩餘可折舊額÷剩餘月數提足至殘值（殘值為 0 時定率為 1）。</li>
* <li>年數合計法：年折舊＝(成本−殘值)×剩餘年數÷年數合計，每月＝年折舊÷12，
* 年度切換時重算；末月提足剩餘額。</li>
* <li>生產數量法／工作時間法：每月＝本期產量／工時×(成本−殘值)÷預計總產量／總工時；
* v10 起預計總量持久化於主檔、每月實際用量存 depreciation_usage_history：
* 提列時未另傳參數即用當月用量歷史／主檔現行估計，皆無時報錯、不靜默用
* 直線法代替；理論累計數依用量歷史逐月重算，處分／報廢／年限／預估總量
* 變更皆做 true-up（無用量歷史的舊資產以已過帳累計數為準，見各方法說明）。</li>
* <li>可折舊總額 {@code base = 成本 − 估計殘值}（v6；殘值預設 0 時等同舊版成本），
* 累計折舊以 {@code base} 為上限；帳面價值 {@code bookValue = 成本 − 累計折舊}，
* 最低為殘值（殘值部分永不折舊）。</li>
* <li>經過月數 {@code elapsedMonths} 為自 {@code start_date} 起至指定日期止的
* 「整月數」（{@code ChronoUnit.MONTHS.between}，未滿一個月不計；指定日期
* 早於啟用日時為 0）。</li>
* <li>理論累計折舊 {@code accumulated} 為依方法逐月模擬的應提列數
* （{@link AdjustmentService#theoreticalAccumulatedMinor}；曾變更方法者，
* 處分／年限變更交易內依變更歷程分段重算，生效日前的期間以當時方法重算、
* 不以新方法覆寫，故不重算已提列數；按量法期間依用量歷史重算，
* 無用量歷史時以已過帳累計數為準）。
* 靜態試算 {@link #computeBookValue} 無交易連線可讀歷程，曾變更方法者以
* 現行方法全期重算（近似值，見其說明）；處分／年限變更以交易內分段重算為準。
* 它不直接等於已過帳折舊傳票的合計（後者見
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

/**
* 批次折舊（H4）單一資產被跳過的原因分類。跳過不再靜默：呼叫端可依
* 分類與 {@link SkippedAsset#detail} 明示資產編號與原因。
*/
public enum BatchSkipReason {
/** 按量法資產該折舊月份無有效（ACTIVE）用量登錄（含用量已作廢未重登）。 */
USAGE_NOT_RECORDED("按量法未登錄用量"),
/** 按量法資產主檔與用量歷史快照皆無預估總量，無法計算月折舊額。 */
ESTIMATED_TOTAL_NOT_SET("未設定預估總量"),
/** 已提足折舊：已過帳累計已達可折舊總額，或帳面價值已達殘值。 */
FULLY_DEPRECIATED("已提足折舊"),
/** 月折舊額為零（可折舊總額極小、年限極長或本期用量過小，HALF_UP 為 0 分）。 */
ZERO_MONTHLY_AMOUNT("月折舊額為零"),
/** 該資產該月份已有已過帳折舊分錄，不得重複提列。 */
ALREADY_POSTED_THIS_MONTH("該月已過帳折舊");

private final String chineseLabel;

BatchSkipReason(String chineseLabel) {
this.chineseLabel = chineseLabel;
}

/** 中文原因名稱（供 UI／訊息明示）。 */
public String chineseLabel() {
return chineseLabel;
}
}

/** 批次折舊被跳過的一筆資產：資產編號、原因分類與中文說明。 */
public record SkippedAsset(
String assetCode,
BatchSkipReason reason,
String detail
) {
}

/**
* 批次折舊結果（H4）：已建立的折舊草稿與明示的跳過清單，
* 兩者皆依資產編號排序、皆為不可變清單。
*/
public record BatchDepreciationResult(
List<Voucher> created,
List<SkippedAsset> skipped
) {
public BatchDepreciationResult {
created = List.copyOf(created);
skipped = List.copyOf(skipped);
}
}

private final VoucherCommandService voucherService;
private final AccountQueryService accountDao;
private final AdjustmentService adjustmentService;
private final AuditDao auditDao = new AuditDao();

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
return acquireAsset(assetCode, name, assetAccountCode, costMinor, salvageMinor,
usefulLifeMonths, accumulatedDepreciationCode, depreciationExpenseCode,
acquisitionDate, paymentAccountCode, maker,
FixedAsset.DepreciationMethod.STRAIGHT_LINE.name());
}

/**
* 取得固定資產（含估計殘值與折舊方法，v9）：於同一交易內建立取得傳票草稿
* （借 資產科目、貸 現金或應付科目）並登記資產主檔。
*
* @param depreciationMethod 折舊方法代號（可為 null／空白，視為直線法；未知代號拒絕）
*/
public Voucher acquireAsset(String assetCode, String name, String assetAccountCode,
long costMinor, long salvageMinor, int usefulLifeMonths,
String accumulatedDepreciationCode, String depreciationExpenseCode,
String acquisitionDate, String paymentAccountCode, String maker,
String depreciationMethod) {
return acquireAsset(assetCode, name, assetAccountCode, costMinor, salvageMinor,
usefulLifeMonths, accumulatedDepreciationCode, depreciationExpenseCode,
acquisitionDate, paymentAccountCode, maker, depreciationMethod, null);
}

/**
 * 取得固定資產（含估計殘值、折舊方法與用量型預估總量，v10）：預估總量
 * 持久化至主檔（estimated_total_units／estimated_total_hours），
 * 非用量型方法傳入預估總量時拒絕（見 AdjustmentService.registerAsset）。
 *
 * @param estimatedTotal 用量型預估總產量／總工時（可為 null，提列前須補齊）
 */
public Voucher acquireAsset(String assetCode, String name, String assetAccountCode,
long costMinor, long salvageMinor, int usefulLifeMonths,
String accumulatedDepreciationCode, String depreciationExpenseCode,
String acquisitionDate, String paymentAccountCode, String maker,
String depreciationMethod, Long estimatedTotal) {
String date = requireDate(acquisitionDate, "取得日期");
String paymentCode = (paymentAccountCode == null || paymentAccountCode.isBlank())
? DEFAULT_CASH_CODE: paymentAccountCode.trim();
FixedAsset.DepreciationMethod method =
FixedAsset.DepreciationMethod.fromCode(depreciationMethod);
try (Connection conn = DbManager.get()) {
boolean originAutoCommit = conn.getAutoCommit();
conn.setAutoCommit(false);
try {
// 先登記主檔（重複編號、科目不存在、殘值不合法等驗證失敗時，尚未建立任何傳票）。
// 逐次租用制：以同一條交易連線登記，主檔寫入與傳票建立共用同一交易、
// 同一租用連線，任一步失敗即整體回滾（不得再以 DbManager.get() 另取連線）。
adjustmentService.registerAsset(conn, assetCode, name, assetAccountCode,
costMinor, salvageMinor, usefulLifeMonths,
accumulatedDepreciationCode, depreciationExpenseCode, date, method.name(),
estimatedTotal);
Account asset = requireAccount(conn, assetAccountCode, "資產科目");
Account payment = requireAccount(conn, paymentCode, "支付科目");
String summary = "資產編號：" + assetCode.trim()
+ "（" + (name == null? assetCode.trim(): name.trim()) + "），成本 "
+ MoneyUtil.format(costMinor) + " 元"
+ (salvageMinor > 0? "（殘值 " + MoneyUtil.format(salvageMinor) + " 元）": "")
+ "，耐用年限 " + usefulLifeMonths + " 個月，折舊方法" + method.chineseName()
+ (estimatedTotal != null ? "，預計總"
+ (method == FixedAsset.DepreciationMethod.UNITS_OF_PRODUCTION ? "產量" : "工時")
+ " " + estimatedTotal : "");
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

// 注意：現金支付＋折舊方法請用 12 參數全版 acquireAsset(..., paymentAccountCode,
// maker, depreciationMethod) 並傳 DEFAULT_CASH_CODE；另立
// acquireAsset(..., acquisitionDate, maker, depreciationMethod) 會與
// acquireAsset(..., acquisitionDate, paymentAccountCode, maker) 型別序列相同
// （皆以 String 結尾），Java 視為重複定義，故不提供該 overload。

// =========================================================================
// 2. 每月折舊
// =========================================================================

/** 依資產登記簿提列該資產當月折舊草稿（委派 AdjustmentService；已處分／報廢者拒絕）。 */
public Voucher depreciateAsset(String voucherDate, String maker, String assetCode) {
return depreciateAsset(voucherDate, maker, assetCode, null, null);
}

/**
 * 依資產登記簿提列該資產當月折舊草稿（依登記方法，v9）。
 *
 * @param usage 按量法本期產量／工時（非按量法時忽略）；未提供時用當月
 *              用量歷史，皆無時明確報錯；提列成功時寫入用量歷史
 * @param estimatedTotal 按量法預計總產量／總工時（非按量法時忽略）；未提供時
 *              用主檔現行估計，與主檔不一致時拒絕（須先變更預估總量）
 */
public Voucher depreciateAsset(String voucherDate, String maker, String assetCode,
                               BigDecimal usage, BigDecimal estimatedTotal) {
return adjustmentService.createDepreciationForAssetDraft(
voucherDate, maker, assetCode, usage, estimatedTotal);
}

/**
* 對全部 ACTIVE 資產各提列當月折舊草稿一張，並回傳明示的跳過清單（H4）。
*
* <p>方法判定以草稿日期當日生效的方法為準（依變更歷程解析，與個別提列
* 一致）。按量法資產（生產數量法／工作時間法）若該折舊月份（草稿日期
* 年月）已有有效（ACTIVE）用量登錄，一併提列：走與個別提列相同的
* {@link AdjustmentService#createDepreciationForAssetDraft} 路徑，用量由
* 用量歷史解析、預估總量由主檔／用量快照解析，用量列補連結草稿
* voucher_id，金額口徑與個別提列一致（批次不另行重算金額、不代填
* 用量、不得靜默改用直線法）。用量已作廢（H3）且未重登者視同未登錄。</p>
*
* <p>跳過（不建立分錄、不使整批失敗）並列入跳過清單明示原因：
* 按量法未登錄用量、未設定預估總量、已提足折舊（已過帳累計數已達
* 可折舊總額，或非按量法帳面價值已等於殘值）、月折舊額為零、
* 該月已過帳折舊（重複提列防護與個別提列相同；作廢或已沖銷的原分錄
* 不計入，故不影響重提）。預檢口徑與建立路徑一致：已提足／已過帳／
* 未登錄用量／非按量法月額為零先行判定；按量法月額（用量過小致
* 0 分、預估總量未設定等）不另行預算，交由建立路徑決定，其可跳過的
* 業務拒絕（無用量、無預估總量、已提足、月額為零、重複提列）依例外
* 攜帶的結構化原因碼（Batch I2，不比對訊息措辭）轉入跳過清單並帶
* 原拒絕訊息；其餘例外（科目不存在、制單人無效、資料庫
* 異常等系統／設定錯誤）不吞掉，照舊拋出使整批中止，已建立的其他
* 草稿不受影響（各資產以自身交易建立）。</p>
*
* @return 已建立草稿與跳過清單（皆依資產編號排序）
*/
public BatchDepreciationResult depreciateAllActiveAssetsWithReport(
String voucherDate, String maker) {
List<FixedAsset> assets = listAssets("ACTIVE");
List<Voucher> created = new ArrayList<>();
List<SkippedAsset> skipped = new ArrayList<>();
if (assets.isEmpty()) {
return new BatchDepreciationResult(created, skipped);
}
String date = requireDate(voucherDate, "折舊日期");
String month = date.substring(0, 7);
for (FixedAsset asset: assets) {
// 批次提列亦以草稿日期當日生效的方法為準（依變更歷程解析，與個別提列一致）。
FixedAsset effectiveAsset = asset;
AdjustmentService.DepreciationUsage usageRow = null;
try (Connection conn = DbManager.get()) {
List<AdjustmentService.DepreciationMethodChange> history =
AdjustmentService.loadDepreciationMethodHistory(conn, asset.assetCode());
FixedAsset.DepreciationMethod effective = AdjustmentService.resolveMethodAt(
history, asset.depreciationMethodEnum(), date);
effectiveAsset = AdjustmentService.withMethod(asset, effective);
if (effective.isUsageBased()) {
// 僅 ACTIVE 列（H3 作廢列不計）：作廢未重登視同未登錄用量。
usageRow = AdjustmentService.findDepreciationUsage(
conn, asset.assetCode(), month);
}
} catch (SQLException e) {
throw new BusinessException("查詢折舊方法變更歷程失敗: " + e.getMessage(), e);
}
long posted = adjustmentService.accumulatedDepreciationPosted(
asset.assetCode(), asset.accumulatedDepreciationAccountCode());
long base = depreciableBaseMinor(asset);
if (base - posted <= 0) {
skipped.add(new SkippedAsset(asset.assetCode(),
BatchSkipReason.FULLY_DEPRECIATED,
"已過帳累計折舊 " + MoneyUtil.format(posted)
+ " 元已達可折舊總額 " + MoneyUtil.format(base) + " 元"));
continue;
}
// 該資產本月已有已過帳折舊時跳過（否則批次會因單一資產的重複提列拒絕
// 而整批失敗）；按量法同樣適用。作廢或已沖銷的原分錄不計入，不影響重提。
if (adjustmentService.hasPostedMonthlyDepreciation(asset.assetCode(), month)) {
skipped.add(new SkippedAsset(asset.assetCode(),
BatchSkipReason.ALREADY_POSTED_THIS_MONTH,
month + " 已有已過帳折舊分錄，不得重複提列"));
continue;
}
if (effectiveAsset.isUsageBasedMethod()) {
if (usageRow == null) {
skipped.add(new SkippedAsset(asset.assetCode(),
BatchSkipReason.USAGE_NOT_RECORDED,
effectiveAsset.depreciationMethodName() + "資產於 " + month
+ " 未登錄用量（無有效用量紀錄），請先登錄用量後再提列"));
continue;
}
// 已登錄用量者不做月額預算：金額由建立路徑依用量歷史／主檔總量
// 解析（與個別提列同一口徑，避免雙重解析不一致）；用量過小致
// 月額 0 分、預估總量未設定等業務拒絕於下方轉入跳過清單。
} else {
long monthly = AdjustmentService.monthlyDepreciationMinor(
effectiveAsset, date, posted, null, null);
if (monthly <= 0) {
skipped.add(new SkippedAsset(asset.assetCode(),
BatchSkipReason.ZERO_MONTHLY_AMOUNT, "本月折舊額為 0 分"));
continue;
}
if (computeBookValue(asset, date).bookValueMinor()
<= asset.salvageValueMinor()) {
skipped.add(new SkippedAsset(asset.assetCode(),
BatchSkipReason.FULLY_DEPRECIATED,
"帳面價值已達殘值 " + MoneyUtil.format(asset.salvageValueMinor()) + " 元"));
continue;
}
}
try {
created.add(adjustmentService.createDepreciationForAssetDraft(
date, maker, asset.assetCode()));
} catch (BusinessException e) {
BatchSkipReason reason = classifySkippableBatchRejection(e);
if (reason == null) {
throw e;
}
skipped.add(new SkippedAsset(asset.assetCode(), reason, e.getMessage()));
}
}
return new BatchDepreciationResult(created, skipped);
}

/**
* 將建立路徑的可跳過業務拒絕分類為跳過原因；非可跳過者回傳 null
* （呼叫端照舊拋出，不吞系統／設定錯誤，fail-closed）。
*
* <p>分類只看例外攜帶的結構化原因碼
* （{@link BusinessException#reasonCode()}，Batch I2），不看訊息文字：
* AdjustmentService 的拒絕訊息措辭日後調整不影響分類；未標記原因碼
* 的拒絕（科目不存在、制單人無效、資料庫異常等）一律回傳 null 照舊
* 拋出，即使訊息文字恰含可跳過措辭亦不猜測分類。跳過清單的 detail
* 仍帶原拒絕訊息供使用者閱讀。</p>
*/
private static BatchSkipReason classifySkippableBatchRejection(BusinessException e) {
if (e.reasonCode() == null) {
return null;
}
return switch (e.reasonCode()) {
case DEPRECIATION_ALREADY_POSTED_THIS_MONTH ->
BatchSkipReason.ALREADY_POSTED_THIS_MONTH;
case DEPRECIATION_FULLY_DEPRECIATED -> BatchSkipReason.FULLY_DEPRECIATED;
case DEPRECIATION_ZERO_MONTHLY_AMOUNT -> BatchSkipReason.ZERO_MONTHLY_AMOUNT;
case DEPRECIATION_USAGE_NOT_PROVIDED -> BatchSkipReason.USAGE_NOT_RECORDED;
case DEPRECIATION_ESTIMATED_TOTAL_NOT_PROVIDED ->
BatchSkipReason.ESTIMATED_TOTAL_NOT_SET;
};
}

/**
* 對全部 ACTIVE 資產各提列當月折舊草稿一張（舊簽名保留）。
*
* <p>委派 {@link #depreciateAllActiveAssetsWithReport} 並僅回傳已建立的
* 草稿；跳過情形與原因請用新方法取得明示清單。H4 起按量法資產
* 已登錄當月用量者一併提列，未登錄者跳過（建立行為與新方法一致）。</p>
*
* @return 已建立的折舊草稿（依資產編號排序）
*/
public List<Voucher> depreciateAllActiveAssets(String voucherDate, String maker) {
return new ArrayList<>(
depreciateAllActiveAssetsWithReport(voucherDate, maker).created());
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
* 帳面價值＝成本－理論累計折舊，理論累計折舊為依折舊方法逐月模擬的應提列數
* （直線法：月折舊額×自啟用日至處分日的整月數；定率遞減法／年數合計法：
* 逐月依方法公式模擬，含末期提足邏輯；曾變更方法者依歷程分段重算；
* 按量法：依用量歷史逐月重算並做 true-up，無用量歷史的舊資產
* 以已過帳累計數為準）、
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
// 逐次租用制：以同一條交易連線查詢已過帳累計數（不得再 get()，否則讀到交易外快照）。
long posted = adjustmentService.accumulatedDepreciationPosted(
conn, code, asset.accumulatedDepreciationAccountCode());
// 交易內理論累計數：依方法變更歷程分段重算（生效日前的期間以當時方法重算，
// 不以新方法覆寫；按量法期間依用量歷史重算，無用量歷史時以已過帳數為準）。
long theoretical = theoreticalAccumulatedInTransaction(
conn, asset, bv.asOfDate(), posted);
if (theoretical != bv.accumulatedDepreciationMinor()) {
bv = new BookValue(bv.assetCode(), bv.asOfDate(), bv.costMinor(),
bv.salvageValueMinor(), theoretical, asset.costMinor() - theoretical,
bv.monthlyMinor(), bv.elapsedMonths());
}
long accumulated = bv.accumulatedDepreciationMinor();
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
* <li>依新年限應有累計 {@code shouldHave} 為以新年限、依資產折舊方法逐月模擬的
* 理論累計數（{@link AdjustmentService#theoreticalAccumulatedMinor}；直線法時
* 等同舊公式 {@code min(HALF_UP(可折舊總額 ÷ 新年限) × 經過月數, 可折舊總額)}；
* 曾變更方法者依歷程分段重算；按量法資產依用量歷史重算應有累計數
* 並追補／迴轉（年限本身不改變按量公式，差額來自漏提／多提；
* 無用量歷史的舊資產 {@code shouldHave} 即為已提列數、僅更新年限）。</li>
* <li>追補額 {@code catchUp = shouldHave − taken}：為正時建立追補分錄
* （借 折舊費用、貸 累計折舊），為負時建立迴轉分錄
* （借 累計折舊、貸 折舊費用），為零時不建立分錄、僅更新年限。</li>
* <li>直線法時，追補後剩餘帳面價值 {@code 成本 − shouldHave} 恰為
* {@code 殘值 ＋ newMonthly × (新年限 − 經過月數)}（HALF_UP 尾差至多每月 1 分），
* 故未來每月折舊額（可折舊總額 ÷ 新年限）即等於「（剩餘帳面價值 − 殘值）÷ 剩餘月數」，
* 無須另存剩餘價值欄位；定率遞減法／年數合計法每月金額本就逐月重算，追補後
* 未來提列亦依新年限重算；上限為可折舊總額的保護使追補額永不超過剩餘可折舊額。</li>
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
// 逐次租用制：以同一條交易連線查詢已過帳累計數（不得再 get()）。
long taken = adjustmentService.accumulatedDepreciationPosted(
conn, code, asset.accumulatedDepreciationAccountCode());
FixedAsset newLifeAsset = new FixedAsset(asset.id(), asset.assetCode(), asset.name(),
asset.assetAccountCode(), asset.costMinor(), asset.salvageValueMinor(),
newLifeMonths, asset.accumulatedDepreciationAccountCode(),
asset.depreciationExpenseAccountCode(), asset.startDate(), asset.status(),
asset.disposalDate(), asset.disposalProceedsMinor(), asset.retiredDate(),
asset.disposalVoucherId(), asset.depreciationMethod(),
asset.estimatedTotalUnits(), asset.estimatedTotalHours());
long shouldHave = theoreticalAccumulatedInTransaction(
conn, newLifeAsset, date, taken);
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
// 5b. 折舊方法變更（v9，僅 CHECKER）
// =========================================================================

/**
* 變更資產折舊方法（同一交易：更新主檔＋寫入 depreciation_method_history）。
*
* <p>職責分離白名單：僅 CHECKER 可執行；MAKER、ADMIN、AUDITOR 一律拒絕
* （方法變更影響未來各期折舊認列，屬會計政策變更，須由會計師核定）。
* 政策：生效日後的新提列用新方法；生效日之前已提列的不重算（處分／年限變更
* 的理論累計數依歷程分段重算，生效日前的期間以當時方法重算）；生效日不得
* 早於資產啟用日；新方法與現行方法相同時拒絕（無變更可記錄）。</p>
*
* @param effectiveDate 方法生效日（YYYY-MM-DD）；當日（含）起的新提列用新方法
* @param operator 操作人（須為 CHECKER；寫入歷程 operator 欄位）
*/
public void changeDepreciationMethod(String assetCode, String newMethodCode,
                                     String effectiveDate, String operator) {
changeDepreciationMethod(assetCode, newMethodCode, effectiveDate, operator, null);
}

/**
 * 變更資產折舊方法並設定用量型預估總量（v10）：職責分離與生效日規則同
 * {@link #changeDepreciationMethod(String, String, String, String)}。
 * 變更為按量法時須有預估總量（本參數提供並持久化至主檔，或主檔已有
 * 該型總量），否則拒絕；變更為非按量法時不得傳入預估總量。
 *
 * @param estimatedTotal 新方法為按量法時的預計總產量／總工時（可為 null）
 */
public void changeDepreciationMethod(String assetCode, String newMethodCode,
                                     String effectiveDate, String operator,
                                     Long estimatedTotal) {
String normOp = SessionContext.resolveOperator(operator);
if (OperatorRole.resolve(normOp) != OperatorRole.CHECKER) {
throw new BusinessException("權限不足：僅會計師（CHECKER）可變更折舊方法");
}
FixedAsset.DepreciationMethod newMethod =
FixedAsset.DepreciationMethod.fromCode(newMethodCode);
String effective = requireDate(effectiveDate, "方法生效日");
String code = requireAssetCode(assetCode);
try (Connection conn = DbManager.get()) {
boolean originAutoCommit = conn.getAutoCommit();
conn.setAutoCommit(false);
try {
FixedAsset asset = loadAsset(conn, code);
if (!asset.isActive()) {
throw new BusinessException("資產 " + code + " 目前狀態為 " + asset.status()
+ "，僅 ACTIVE 資產可變更折舊方法");
}
if (LocalDate.parse(effective).isBefore(LocalDate.parse(asset.startDate()))) {
throw new BusinessException("折舊方法生效日不得早於資產啟用日 "
+ asset.startDate() + ": " + effective);
}
FixedAsset.DepreciationMethod oldMethod = asset.depreciationMethodEnum();
if (oldMethod == newMethod) {
throw new BusinessException("資產 " + code + " 折舊方法已為"
+ newMethod.chineseName() + "，無須變更");
}
if (estimatedTotal != null) {
if (estimatedTotal <= 0) {
throw new BusinessException("預估總量必須大於零: " + estimatedTotal);
}
if (!newMethod.isUsageBased()) {
throw new BusinessException("變更為" + newMethod.chineseName()
+ "，非用量型方法不得設定預估總量");
}
}
if (newMethod.isUsageBased() && estimatedTotal == null) {
Long persisted = newMethod == FixedAsset.DepreciationMethod.UNITS_OF_PRODUCTION
? asset.estimatedTotalUnits() : asset.estimatedTotalHours();
if (persisted == null) {
throw new BusinessException("資產 " + code + " 變更為" + newMethod.chineseName()
+ "時必須提供預計總"
+ (newMethod == FixedAsset.DepreciationMethod.UNITS_OF_PRODUCTION ? "產量" : "工時")
+ "（estimatedTotal），並將持久化至主檔");
}
}
String updateSql = "UPDATE fixed_assets SET depreciation_method =?";
if (estimatedTotal != null) {
updateSql += newMethod == FixedAsset.DepreciationMethod.UNITS_OF_PRODUCTION
? ", estimated_total_units =?" : ", estimated_total_hours =?";
}
updateSql += " WHERE asset_code =? AND status = 'ACTIVE'";
try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
ps.setString(1, newMethod.name());
int idx = 2;
if (estimatedTotal != null) {
ps.setLong(idx++, estimatedTotal);
}
ps.setString(idx, code);
int updated = ps.executeUpdate();
if (updated != 1) {
throw new BusinessException("資產 " + code + " 折舊方法更新失敗（可能已被處分／報廢）");
}
}
AdjustmentService.recordDepreciationMethodChange(conn, code,
oldMethod.name(), newMethod.name(), effective, normOp);
conn.commit();
} catch (Exception e) {
conn.rollback();
if (e instanceof BusinessException be) {
throw be;
}
throw new BusinessException("變更折舊方法失敗: " + e.getMessage(), e);
} finally {
conn.setAutoCommit(originAutoCommit);
}
} catch (SQLException e) {
throw new BusinessException("資料庫操作異常: " + e.getMessage(), e);
}
}

/** 折舊方法變更歷程一筆（供查詢／稽核；與 AdjustmentService 歷程記錄同源）。 */
public record DepreciationMethodHistory(
        String oldMethod,
        String newMethod,
        String effectiveDate,
        String operator,
        String createdAt
) {
}

/** 列出資產的折舊方法變更歷程（依生效日升冪；未變更過者為空表）。 */
public List<DepreciationMethodHistory> listDepreciationMethodHistory(String assetCode) {
String code = requireAssetCode(assetCode);
try (Connection conn = DbManager.get()) {
List<AdjustmentService.DepreciationMethodChange> rows =
AdjustmentService.loadDepreciationMethodHistory(conn, code);
List<DepreciationMethodHistory> list = new ArrayList<>();
for (AdjustmentService.DepreciationMethodChange row : rows) {
list.add(new DepreciationMethodHistory(row.oldMethod(), row.newMethod(),
row.effectiveDate(), row.operator(), row.createdAt()));
}
return list;
} catch (SQLException e) {
throw new BusinessException("查詢折舊方法變更歷程失敗: " + e.getMessage(), e);
}
}

// =========================================================================
// 5c. 每月用量登錄／作廢更正與預估總量變更（v10；v12 H3）
// =========================================================================

/**
 * 登錄某資產某折舊月份的實際用量（寫入 depreciation_usage_history）。
 *
 * <p>僅 ACTIVE 且該月份生效方法為按量法的資產可登錄；同一月份僅一筆
 * 有效列，重複登錄拒絕並提示作廢更正（{@link #correctUsage}，僅
 * CHECKER；歷史數值不可直接改寫，資料庫觸發器保護）。登錄本身不建立傳票：
 * 之後以 {@link #depreciateAsset} 提列該月折舊時未另傳用量即用本紀錄，
 * 並將紀錄補連結至折舊草稿。預估總量快照取主檔現行估計（可為 null）。</p>
 *
 * @param periodYearMonth 折舊月份（YYYY-MM，與每月折舊草稿日期年月一致）
 * @param usage 本期實際產量／工時，須 &gt; 0
 * @param operator 登錄者（寫入用量歷史 operator 欄位）
 */
public void recordUsage(String assetCode, String periodYearMonth,
                        BigDecimal usage, String operator) {
String code = requireAssetCode(assetCode);
String period = AdjustmentService.requirePeriodYearMonth(periodYearMonth);
if (usage == null || usage.compareTo(BigDecimal.ZERO) <= 0) {
throw new BusinessException("資產 " + code + " 本期用量必須大於零: " + usage);
}
String normOp = SessionContext.resolveOperator(operator);
if (normOp == null || normOp.isBlank()) {
throw new BusinessException("用量登錄者不可為空");
}
try (Connection conn = DbManager.get()) {
boolean originAutoCommit = conn.getAutoCommit();
conn.setAutoCommit(false);
try {
FixedAsset asset = loadAsset(conn, code);
if (!asset.isActive()) {
throw new BusinessException("資產 " + code + " 目前狀態為 " + asset.status()
+ "，僅 ACTIVE 資產可登錄用量");
}
List<AdjustmentService.DepreciationMethodChange> history =
AdjustmentService.loadDepreciationMethodHistory(conn, code);
FixedAsset.DepreciationMethod effective = AdjustmentService.resolveMethodAt(
history, asset.depreciationMethodEnum(), period + "-01");
if (!effective.isUsageBased()) {
throw new BusinessException("資產 " + code + " 於 " + period + " 採"
+ effective.chineseName() + "，非用量型方法不得登錄用量");
}
Long persisted = effective == FixedAsset.DepreciationMethod.UNITS_OF_PRODUCTION
? asset.estimatedTotalUnits() : asset.estimatedTotalHours();
AdjustmentService.recordDepreciationUsage(conn, code, period, usage,
persisted == null ? null : BigDecimal.valueOf(persisted), null, normOp);
conn.commit();
} catch (Exception e) {
conn.rollback();
if (e instanceof BusinessException be) {
throw be;
}
throw new BusinessException("登錄用量失敗: " + e.getMessage(), e);
} finally {
conn.setAutoCommit(originAutoCommit);
}
} catch (SQLException e) {
throw new BusinessException("資料庫操作異常: " + e.getMessage(), e);
}
}

/** 列出資產的每月用量歷史有效列（僅 ACTIVE，依折舊月份升冪；未登錄者為空表）。 */
public List<AdjustmentService.DepreciationUsage> listUsageHistory(String assetCode) {
String code = requireAssetCode(assetCode);
try (Connection conn = DbManager.get()) {
AdjustmentService.ensureFixedAssetTable(conn);
return AdjustmentService.loadDepreciationUsageHistory(conn, code);
} catch (SQLException e) {
throw new BusinessException("查詢用量歷史失敗: " + e.getMessage(), e);
}
}

/** 列出資產的每月用量歷史含作廢歷史（ACTIVE 與 VOID 皆回傳，供 UI／查詢）。 */
public List<AdjustmentService.DepreciationUsage> listUsageHistoryIncludingVoid(String assetCode) {
String code = requireAssetCode(assetCode);
try (Connection conn = DbManager.get()) {
AdjustmentService.ensureFixedAssetTable(conn);
return AdjustmentService.loadDepreciationUsageHistoryIncludingVoid(conn, code);
} catch (SQLException e) {
throw new BusinessException("查詢用量歷史失敗: " + e.getMessage(), e);
}
}


/**
 * 用量作廢更正（v12 H3）：原用量列標記 VOID 保留備查，同交易插入新列
 * （supersedes_id 指向原列），不改寫歷史數值；理論累計重算僅計有效列，
 * 故更正後 {@link #bookValueAt}／處分 true-up 即依新用量計算。
 *
 * <p>僅 CHECKER 可執行、理由必填、新用量須 &gt; 0；資產須 ACTIVE 且該月
 * 生效方法為按量法（比照 {@link #recordUsage}）。該月無有效用量列時
 * 拒絕並提示直接登錄；該月折舊已過帳時拒絕，須先以紅字沖銷原折舊
 * 傳票再更正用量（不自動變更已過帳金額）。預估總量快照比照
 * recordUsage 取主檔現行估計，主檔未設定時沿用原列快照（不遺失
 * 提列當下估計）。新列不連結傳票，之後提列該月折舊時補連結。</p>
 *
 * <p>連動未過帳草稿（Batch I3）：原列連結（voucher_id）的折舊傳票
 * 尚為 DRAFT 時，其金額按舊用量，同交易一併作廢——走既有
 * {@link VoucherCommandService#voidDraft(Connection, long, String, String)}
 * 路徑（CHECKER、VOID 審計，作廢理由明示係用量更正連動），不自動
 * 重建新草稿，呼叫端依新用量重新提列。連結傳票已非草稿時不重複
 * 處理：已作廢（VOID）跳過；已過帳且未沖銷維持上述拒絕（須先紅字
 * 沖銷），已過帳且已被已過帳紅字沖銷沖銷者跳過。連結傳票不存在或
 * 狀態異常視為資料不一致，fail-closed 拒絕更正、整體回滾。</p>
 *
 * <p>連動範圍補齊（Batch N2）：未連結原用量列、但同資產同月、摘要含
 * 完整資產編號標籤「（資產編號：&lt;code&gt;）」且含「折舊」的未過帳
 * （DRAFT）折舊草稿（每月折舊與追補／迴轉折舊皆然；完整標籤比對
 * 避免 FA-001 誤傷 FA-0010，摘要含「攤銷」者不含「折舊」故不誤傷），
 * 同交易一併作廢，逐張走既有作廢路徑寫 VOID 審計並註明用量更正
 * 連動；已過帳者不動（維持先紅字沖銷；同月每月折舊已過帳時上方已
 * 拒絕更正），已作廢者不重複處理，不自動重建。審計寫入
 * USAGE_VOID_CORRECT 一筆，並記載連結傳票、連動作廢結果與額外
 * 連動作廢草稿 ID 清單。</p>
 *
 * @return 更正後的新用量列（ACTIVE）
 */
public AdjustmentService.DepreciationUsage correctUsage(String assetCode,
                                                        String periodYearMonth,
                                                        BigDecimal newUsage,
                                                        String reason,
                                                        String operator) {
String code = requireAssetCode(assetCode);
String period = AdjustmentService.requirePeriodYearMonth(periodYearMonth);
if (newUsage == null || newUsage.compareTo(BigDecimal.ZERO) <= 0) {
throw new BusinessException("資產 " + code + " 更正後用量必須大於零: " + newUsage);
}
if (reason == null || reason.isBlank()) {
throw new BusinessException("用量作廢更正理由不可為空");
}
String normOp = SessionContext.resolveOperator(operator);
SessionContext.requireOperatorRole(normOp, OperatorRole.CHECKER);
try (Connection conn = DbManager.get()) {
boolean originAutoCommit = conn.getAutoCommit();
conn.setAutoCommit(false);
try {
FixedAsset asset = loadAsset(conn, code);
if (!asset.isActive()) {
throw new BusinessException("資產 " + code + " 目前狀態為 " + asset.status()
+ "，僅 ACTIVE 資產可更正用量");
}
List<AdjustmentService.DepreciationMethodChange> history =
AdjustmentService.loadDepreciationMethodHistory(conn, code);
FixedAsset.DepreciationMethod effective = AdjustmentService.resolveMethodAt(
history, asset.depreciationMethodEnum(), period + "-01");
if (!effective.isUsageBased()) {
throw new BusinessException("資產 " + code + " 於 " + period + " 採"
+ effective.chineseName() + "，非用量型方法不得更正用量");
}
AdjustmentService.DepreciationUsage original =
AdjustmentService.findDepreciationUsage(conn, code, period);
if (original == null) {
throw new BusinessException("資產 " + code + " 在 " + period
+ " 尚無有效用量紀錄，無須作廢更正，請直接登錄用量");
}
if (AdjustmentService.hasPostedMonthlyDepreciation(conn, code, period)) {
throw new BusinessException("資產 " + code + " 在 " + period
+ " 已有已過帳折舊分錄，不得直接更正用量；請先以紅字沖銷原折舊傳票，"
+ "再作廢更正用量並重新提列");
}
// I3：原列連結傳票的狀態先行判定（同一交易連線查詢）。DRAFT 者於
// 用量作廢重登後同交易連動作廢；VOID／已沖銷的 POSTED 不重複處理；
// 未沖銷的 POSTED 維持拒絕（摘要／月份比對未攔到時亦 fail-closed）；
// 連結傳票不存在或狀態異常視為資料不一致，拒絕更正。
Long linkedVoucherId = original.voucherId();
String linkedStatusBefore = null;
if (linkedVoucherId != null) {
linkedStatusBefore = linkedVoucherStatus(conn, linkedVoucherId);
if (linkedStatusBefore == null) {
throw new BusinessException("資產 " + code + " 在 " + period
+ " 的用量紀錄連結傳票 ID " + linkedVoucherId
+ " 不存在，資料不一致，拒絕更正用量");
}
if ("POSTED".equals(linkedStatusBefore)
&& !hasPostedReversal(conn, linkedVoucherId)) {
throw new BusinessException("資產 " + code + " 在 " + period
+ " 連結的折舊傳票已過帳，不得直接更正用量；請先以紅字沖銷原折舊傳票，"
+ "再作廢更正用量並重新提列");
}
if (!"DRAFT".equals(linkedStatusBefore)
&& !"VOID".equals(linkedStatusBefore)
&& !"POSTED".equals(linkedStatusBefore)) {
throw new BusinessException("資產 " + code + " 在 " + period
+ " 連結傳票 ID " + linkedVoucherId + " 狀態異常（"
+ linkedStatusBefore + "），拒絕更正用量");
}
}
String now = java.time.LocalDateTime.now().toString();
int voided = AdjustmentService.markDepreciationUsageVoid(
conn, original.id(), reason.trim(), normOp, now);
if (voided != 1) {
throw new BusinessException("資產 " + code + " 在 " + period
+ " 的用量紀錄已作廢，不可重複作廢更正");
}
Long persisted = effective == FixedAsset.DepreciationMethod.UNITS_OF_PRODUCTION
? asset.estimatedTotalUnits() : asset.estimatedTotalHours();
BigDecimal snapshot = persisted != null
? BigDecimal.valueOf(persisted) : original.estimatedTotal();
long newId = AdjustmentService.recordDepreciationUsage(conn, code, period,
newUsage, snapshot, null, normOp, original.id());
// I3：連結草稿金額按舊用量，同交易走既有作廢路徑一併作廢（CHECKER、
// VOID 審計；理由明示用量更正連動），不自動重建新草稿。任一步失敗
// 整體回滾，用量更正與草稿作廢同生共死。
boolean linkedDraftVoided = false;
if (linkedVoucherId != null && "DRAFT".equals(linkedStatusBefore)) {
voucherService.voidDraft(conn, linkedVoucherId,
"用量作廢更正連動：資產 " + code + " " + period + " 用量由 "
+ original.usage().stripTrailingZeros().toPlainString()
+ " 更正為 " + newUsage.stripTrailingZeros().toPlainString()
+ "（更正理由：" + reason.trim()
+ "），原折舊草稿金額按舊用量，一併作廢；不自動重建新草稿，"
+ "請依新用量重新提列",
normOp);
linkedDraftVoided = true;
}
// N2：同資產同月、摘要含完整資產編號標籤且含「折舊」的其他未過帳
// 折舊草稿（未連結原用量列者，如第二次提列／通用調整路徑草稿），
// 同交易逐張一併作廢並寫 VOID 審計註明用量更正連動；已過帳／已作廢
// 者不在查詢範圍（不動、不重複處理），不自動重建。完整標籤比對
// （（資產編號：<code>））避免 FA-001 誤傷 FA-0010。
java.util.List<Long> additionalVoidedDraftIds = new java.util.ArrayList<>();
String labelPattern = "%" + AdjustmentService.ASSET_CODE_LABEL_PREFIX
+ escapeLike(code) + AdjustmentService.ASSET_CODE_LABEL_SUFFIX + "%";
try (PreparedStatement ps = conn.prepareStatement(
"SELECT id FROM vouchers WHERE status = 'DRAFT' "
+ "AND substr(voucher_date, 1, 7) = ? "
+ "AND summary LIKE ? ESCAPE '\\' "
+ "AND summary LIKE '%折舊%' "
+ (linkedVoucherId != null ? "AND id <> ? " : "")
+ "ORDER BY id")) {
int idx = 1;
ps.setString(idx++, period);
ps.setString(idx++, labelPattern);
if (linkedVoucherId != null) {
ps.setLong(idx, linkedVoucherId);
}
try (ResultSet rs = ps.executeQuery()) {
while (rs.next()) {
additionalVoidedDraftIds.add(rs.getLong(1));
}
}
}
for (Long draftId : additionalVoidedDraftIds) {
voucherService.voidDraft(conn, draftId,
"用量作廢更正連動：資產 " + code + " " + period + " 用量由 "
+ original.usage().stripTrailingZeros().toPlainString()
+ " 更正為 " + newUsage.stripTrailingZeros().toPlainString()
+ "（更正理由：" + reason.trim()
+ "），同資產同月未連結原用量列的折舊草稿金額可能按舊用量，"
+ "一併作廢；不自動重建新草稿，請依新用量重新提列",
normOp);
}
auditDao.log(conn, "USAGE_VOID_CORRECT", "depreciation_usage_history", newId, normOp,
"assetCode=" + code + "; period=" + period
+ "; usage=" + original.usage().stripTrailingZeros().toPlainString(),
"supersedesId=" + original.id() + "; assetCode=" + code + "; period=" + period
+ "; usage=" + newUsage.stripTrailingZeros().toPlainString()
+ "; reason=" + reason.trim()
+ "; linkedVoucherId=" + (linkedVoucherId == null ? "" : linkedVoucherId)
+ "; linkedVoucherStatusBefore="
+ (linkedStatusBefore == null ? "" : linkedStatusBefore)
+ "; linkedDraftVoided=" + linkedDraftVoided
+ "; additionalVoidedDraftCount=" + additionalVoidedDraftIds.size()
+ "; additionalVoidedDraftIds=" + additionalVoidedDraftIds);
AdjustmentService.DepreciationUsage created =
AdjustmentService.findDepreciationUsage(conn, code, period);
conn.commit();
return created;
} catch (Exception e) {
conn.rollback();
if (e instanceof BusinessException be) {
throw be;
}
throw new BusinessException("用量作廢更正失敗: " + e.getMessage(), e);
} finally {
conn.setAutoCommit(originAutoCommit);
}
} catch (SQLException e) {
throw new BusinessException("資料庫操作異常: " + e.getMessage(), e);
}
}

/** 查詢傳票狀態（呼叫端交易連線）；傳票不存在時回傳 null。 */
private static String linkedVoucherStatus(Connection conn, long voucherId)
throws SQLException {
try (PreparedStatement ps = conn.prepareStatement(
"SELECT status FROM vouchers WHERE id =?")) {
ps.setLong(1, voucherId);
try (ResultSet rs = ps.executeQuery()) {
return rs.next() ? rs.getString(1) : null;
}
}
}

/** 將 LIKE 萬用字元（%／_）與跳脫字元本身跳脫（ESCAPE '\'），供摘要完整標籤比對使用（N2）。 */
private static String escapeLike(String value) {
return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
}

/** 該傳票是否已被已過帳的紅字沖銷傳票沖銷（reversed_id 連結）。 */
private static boolean hasPostedReversal(Connection conn, long voucherId)
throws SQLException {
try (PreparedStatement ps = conn.prepareStatement(
"SELECT COUNT(*) FROM vouchers WHERE reversed_id =? AND status = 'POSTED'")) {
ps.setLong(1, voucherId);
try (ResultSet rs = ps.executeQuery()) {
return rs.next() && rs.getInt(1) > 0;
}
}
}

/**
 * 變更用量型資產的預估總量並按新總量追補或迴轉折舊（同一交易：
 * 更新主檔＋建立追補分錄草稿；模式比照 {@link #changeUsefulLife}）。
 *
 * <p>應有累計 {@code shouldHave} 為以新預估總量、依用量歷史逐月重算的
 * 理論累計數；已提列為已過帳累計數；差額為正建立追補分錄（借 折舊費用、
 * 貸 累計折舊），為負建立迴轉分錄（借 累計折舊、貸 折舊費用），為零
 * 僅更新總量。傳票皆為 DRAFT，過帳由另一位 CHECKER 執行（職責分離）。
 * 無用量歷史的舊資產（v10 前已提列但無歷史可重算）僅更新總量、
 * 不做 true-up，以免誤迴轉已提列數；用量歷史不完整時差額以現有歷史
 * 為準，呼叫端應先確認歷史完整。</p>
 *
 * @return 追補／迴轉分錄草稿；無須追補時回傳 {@code null}
 */
public Voucher changeEstimatedTotal(String assetCode, long newEstimatedTotal,
                                    String asOfDate, String maker) {
if (newEstimatedTotal <= 0) {
throw new BusinessException("預估總量必須大於零: " + newEstimatedTotal);
}
String date = requireDate(asOfDate, "預估總量變更日");
String code = requireAssetCode(assetCode);
try (Connection conn = DbManager.get()) {
boolean originAutoCommit = conn.getAutoCommit();
conn.setAutoCommit(false);
try {
FixedAsset asset = loadAsset(conn, code);
if (!asset.isActive()) {
throw new BusinessException("資產 " + code + " 目前狀態為 " + asset.status()
+ "，僅 ACTIVE 資產可變更預估總量");
}
if (!asset.isUsageBasedMethod()) {
throw new BusinessException("資產 " + code + " 採"
+ asset.depreciationMethodName() + "，非用量型方法無預估總量可變更");
}
Long oldTotal = asset.estimatedTotalForCurrentMethod();
if (oldTotal != null && oldTotal == newEstimatedTotal) {
throw new BusinessException("資產 " + code + " 預估總量已為 "
+ newEstimatedTotal + "，無須變更");
}
long taken = adjustmentService.accumulatedDepreciationPosted(
conn, code, asset.accumulatedDepreciationAccountCode());
boolean units = asset.depreciationMethodEnum()
== FixedAsset.DepreciationMethod.UNITS_OF_PRODUCTION;
FixedAsset newTotalAsset = new FixedAsset(asset.id(), asset.assetCode(), asset.name(),
asset.assetAccountCode(), asset.costMinor(), asset.salvageValueMinor(),
asset.usefulLifeMonths(), asset.accumulatedDepreciationAccountCode(),
asset.depreciationExpenseAccountCode(), asset.startDate(), asset.status(),
asset.disposalDate(), asset.disposalProceedsMinor(), asset.retiredDate(),
asset.disposalVoucherId(), asset.depreciationMethod(),
units ? Long.valueOf(newEstimatedTotal) : asset.estimatedTotalUnits(),
units ? asset.estimatedTotalHours() : Long.valueOf(newEstimatedTotal));
long shouldHave = theoreticalAccumulatedInTransaction(
conn, newTotalAsset, date, taken);
long catchUp = shouldHave - taken;
String unitName = units ? "產量" : "工時";
String oldLabel = oldTotal == null ? "未設定" : oldTotal.toString();
Voucher created = null;
if (catchUp > 0) {
created = adjustmentService.createDepreciationAmountDraft(conn, date, maker, code,
catchUp, asset.depreciationExpenseAccountCode(),
asset.accumulatedDepreciationAccountCode(),
"預估總" + unitName + "變更追補折舊（" + oldLabel + " → "
+ newEstimatedTotal + "）");
} else if (catchUp < 0) {
created = adjustmentService.createDepreciationAmountDraft(conn, date, maker, code,
-catchUp, asset.accumulatedDepreciationAccountCode(),
asset.depreciationExpenseAccountCode(),
"預估總" + unitName + "變更迴轉折舊（" + oldLabel + " → "
+ newEstimatedTotal + "）");
}
String column = units ? "estimated_total_units" : "estimated_total_hours";
try (PreparedStatement ps = conn.prepareStatement(
"UPDATE fixed_assets SET " + column + " =? "
+ "WHERE asset_code =? AND status = 'ACTIVE'")) {
ps.setLong(1, newEstimatedTotal);
ps.setString(2, code);
int updated = ps.executeUpdate();
if (updated != 1) {
throw new BusinessException("資產 " + code + " 預估總量更新失敗（可能已被處分／報廢）");
}
}
conn.commit();
return created;
} catch (Exception e) {
conn.rollback();
if (e instanceof BusinessException be) {
throw be;
}
throw new BusinessException("變更預估總量失敗: " + e.getMessage(), e);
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

/**
 * 計算某資產於指定日期的帳面價值（不建立傳票）。用量型資產（或曾變更
 * 方法者）另讀方法／用量歷史以理論累計數重算（v10），不再恆回累計 0；
 * 無用量歷史的用量型舊資產維持靜態試算（累計 0，以已過帳數為準）。
 */
public BookValue bookValueAt(String assetCode, String date) {
String asOf = requireDate(date, "帳面價值計算日");
FixedAsset asset = findByCode(assetCode)
.orElseThrow(() -> new BusinessException("固定資產登記簿無此資產編號: "
+ requireAssetCode(assetCode)));
BookValue bv = computeBookValue(asset, asOf);
try (Connection conn = DbManager.get()) {
List<AdjustmentService.DepreciationMethodChange> history =
AdjustmentService.loadDepreciationMethodHistory(conn, asset.assetCode());
List<AdjustmentService.DepreciationUsage> usageHistory =
AdjustmentService.loadDepreciationUsageHistory(conn, asset.assetCode());
LocalDate asOfDate = LocalDate.parse(bv.asOfDate());
if (history.isEmpty() && !asset.isUsageBasedMethod()) {
return bv;
}
if (AdjustmentService.involvesUsageMethod(asset, asOfDate, history)
&& usageHistory.isEmpty()) {
return bv;
}
long theoretical = AdjustmentService.theoreticalAccumulatedMinor(
asset, asOfDate, history, usageHistory);
return new BookValue(bv.assetCode(), bv.asOfDate(), bv.costMinor(),
bv.salvageValueMinor(), theoretical, asset.costMinor() - theoretical,
asset.isUsageBasedMethod() ? 0L : bv.monthlyMinor(), bv.elapsedMonths());
} catch (SQLException e) {
throw new BusinessException("查詢折舊歷史失敗: " + e.getMessage(), e);
}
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

/**
* 依資產主檔與指定日期計算帳面價值（純計算）。已處分／報廢者以處分／報廢日凍結。
*
* <p>理論累計數依資產折舊方法逐月模擬（定率遞減法／年數合計法含末期提足邏輯）。
* 限制：本方法為靜態純計算、無交易連線可讀變更／用量歷程，曾變更方法者
* 以現行方法全期重算（近似值）；處分／年限變更請以交易內分段重算為準（見
* {@link #theoreticalAccumulatedInTransaction}）。按量法（生產數量法／
* 工作時間法）本靜態版無用量歷史可讀，回傳累計 0、月提 0；含歷史的
* 帳面價值請用 {@link #bookValueAt}（v10 依用量歷史重算）。</p>
*/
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
long accumulated;
long monthly;
if (asset.isUsageBasedMethod()) {
accumulated = 0L;
monthly = 0L;
} else {
accumulated = AdjustmentService.theoreticalAccumulatedMinor(asset, asOf);
// monthlyMinor 為「下一月應提列額」（asOf 當月已計入 accumulated；
// 直線法為固定月提額，定率／年數合計法為下月依方法重算的金額）。
monthly = elapsed >= asset.usefulLifeMonths()
? 0L
: AdjustmentService.monthlyDepreciationMinor(asset,
asOf.plusMonths(1).toString(), accumulated, null, null);
}
return new BookValue(asset.assetCode(), asOf.toString(), asset.costMinor(),
asset.salvageValueMinor(), accumulated, asset.costMinor() - accumulated, monthly, elapsed);
}

/**
* 交易內理論累計數：依方法變更歷程分段重算（生效日前的期間以當時方法重算、
* 不以新方法覆寫已提列期間）；按量法月份依用量歷史逐月重算（v10），
* 處分／報廢／年限／預估總量變更據此做 true-up。期間含按量法月份但
* 無用量歷史（v10 前已提列的舊資產），或主檔與用量快照皆無預估總量時，
* 無從重算，回傳 {@code posted}（已過帳累計數）不做 true-up，
* 以免誤迴轉已提列數。
*/
private long theoreticalAccumulatedInTransaction(Connection conn, FixedAsset asset,
                                                String asOfDate, long posted)
throws SQLException {
List<AdjustmentService.DepreciationMethodChange> history =
AdjustmentService.loadDepreciationMethodHistory(conn, asset.assetCode());
List<AdjustmentService.DepreciationUsage> usageHistory =
AdjustmentService.loadDepreciationUsageHistory(conn, asset.assetCode());
LocalDate asOf = LocalDate.parse(asOfDate);
if (AdjustmentService.involvesUsageMethod(asset, asOf, history)) {
if (usageHistory.isEmpty()) {
return posted;
}
boolean anyTotal = asset.estimatedTotalUnits() != null
|| asset.estimatedTotalHours() != null
|| usageHistory.stream().anyMatch(r -> r.estimatedTotal() != null);
if (!anyTotal) {
return posted;
}
}
return AdjustmentService.theoreticalAccumulatedMinor(asset, asOf, history, usageHistory);
}

/** 可折舊總額＝成本 − 估計殘值（v6；殘值為 0 時等同成本）。 */
public static long depreciableBaseMinor(FixedAsset asset) {
return asset.costMinor() - asset.salvageValueMinor();
}

private static final String ASSET_COLUMNS = "id, asset_code, name, asset_account_code, "
+ "cost_minor, salvage_value_minor, useful_life_months, accumulated_depreciation_account_code, "
+ "depreciation_expense_account_code, start_date, status, "
+ "disposal_date, disposal_proceeds_minor, retired_date, disposal_voucher_id, "
+ "depreciation_method, estimated_total_units, estimated_total_hours";

private static FixedAsset mapRow(ResultSet rs) throws SQLException {
Long proceeds = rs.getLong("disposal_proceeds_minor");
if (rs.wasNull()) {
proceeds = null;
}
Long voucherId = rs.getLong("disposal_voucher_id");
if (rs.wasNull()) {
voucherId = null;
}
String method = null;
Long totalUnits = null;
Long totalHours = null;
try {
method = rs.getString("depreciation_method");
totalUnits = rs.getLong("estimated_total_units");
if (rs.wasNull()) {
totalUnits = null;
}
totalHours = rs.getLong("estimated_total_hours");
if (rs.wasNull()) {
totalHours = null;
}
} catch (SQLException e) {
// 極舊資料庫尚無此欄位時視為直線法／未設定總量（ensureFixedAssetTable 會補欄）。
method = null;
totalUnits = null;
totalHours = null;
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
voucherId,
method,
totalUnits,
totalHours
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
