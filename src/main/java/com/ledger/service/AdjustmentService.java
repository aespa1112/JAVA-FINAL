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
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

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
/**
* 合約資產（1125，R 批 schema v16 新增）：商業會計處理準則第 15 條
* （2026-07-03 修正）——已移轉商品或勞務予客戶、未具無條件收取對價
* 之權利。應計收入未具無條件收款權者，借方應選本科目而非 1122
* 應收帳款（第 15 條修正後應收帳款僅指無條件收款權）；預設仍為
* 1122 不變，由制單人依收款權性質選科目（法規標籤不驅動程式邏輯）。
*/
public static final String DEFAULT_CONTRACT_ASSET_CODE = "1125";
/**
* 合約負債（2135，R 批 schema v16 新增）：處理準則第 25 條
* （2026-07-03 修正）——已收取或已可收取對價而須移轉商品或勞務予
* 客戶之義務。預收實現分錄借方屬合約負債者選本科目；2130 預收款項
* 口徑縮小為不屬於合約負債之預收部分（名稱不改）。
*/
public static final String DEFAULT_CONTRACT_LIABILITY_CODE = "2135";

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

// =========================================================================
// (a2) 多種折舊方法引擎（v9，P1-02）
// =========================================================================
//
// 共同約束（所有方法）：可折舊總額 base＝成本 − 殘值；累計折舊（含本月）
// 不可超過 base（帳面價值最低為殘值）；金額皆為分、HALF_UP。
// 公式與適用情境見 docs/depreciation-methods-note.md。
//
// 定率遞減法：定率 rate＝1−(殘值÷成本)^(1÷耐用年數)；每月＝期初帳面價值×
// 定率÷12。殘值為 0 時公式給出定率 1（每月＝期初帳面價值÷12），不另設
// 假設殘值；末年（剩餘月數 ≤ 12）改按「剩餘可折舊額÷剩餘月數」提足，
// 末月提足全部剩餘額，故不論殘值是否為 0，提足後帳面價值恰為殘值。
// 年數合計法：年數 n＝ceil(耐用月數÷12)，年數合計＝n(n+1)÷2；
// 第 k 年（k 自 0 起）年折舊＝base×(n−k)÷年數合計，每月＝年折舊÷12，
// 年度切換時重算；末月提足剩餘額（吸收每月 HALF_UP 尾差）。
// 生產數量法／工作時間法：每月＝本期產量／工時×base÷預計總產量／總工時；
// v10 起預計總量持久化於 fixed_assets 主檔、每月實際用量存
// depreciation_usage_history（見 FixedAsset 類別說明）：提列時未另傳
// usage／estimatedTotal 即用當月用量歷史／主檔現行估計，皆無時明確
// 報錯，不可靜默用直線法代替。

/** 折舊方法變更歷程一筆（depreciation_method_history）。 */
public record DepreciationMethodChange(
        String oldMethod,
        String newMethod,
        String effectiveDate,
        String operator,
        String createdAt
) {
}

/** 定率遞減法的年定率（小數，如 0.3012 表 30.12%/年），HALF_UP 取 10 位小數。
 * 全程 BigDecimal 計算（D 批，2026-12-13：移除 double/Math.pow 已知偏差）：
 * 年定率＝1−(殘值÷成本)^(12÷耐用月數)。先以牛頓法求每月保留率
 * m＝(殘值÷成本)^(1÷耐用月數)（整數次方，34 位有效數字），
 * 再取年定率＝1−m^12。金額仍為 minor units，率本身為無因次小數。 */
public static BigDecimal decliningBalanceRate(long costMinor, long salvageMinor,
                                              int usefulLifeMonths) {
if (costMinor <= 0) {
throw new BusinessException("資產成本必須大於零");
}
if (usefulLifeMonths <= 0) {
throw new BusinessException("耐用年限（月）必須大於零");
}
if (salvageMinor < 0 || salvageMinor >= costMinor) {
throw new BusinessException("估計殘值必須 >= 0 且小於成本");
}
if (salvageMinor == 0) {
return BigDecimal.ONE;
}
MathContext mc = new MathContext(34, RoundingMode.HALF_UP);
BigDecimal ratio = BigDecimal.valueOf(salvageMinor)
        .divide(BigDecimal.valueOf(costMinor), mc);
// 牛頓法求 m^usefulLifeMonths = ratio。ratio<1 故根 m<1，
// 自 m=1（根的上方）迭代單調收斂且恆為正；收斂門檻遠小於
// 最終 10 位小數的捨入單位，確保捨入結果為真值捨入。
BigDecimal m = BigDecimal.ONE;
BigDecimal months = BigDecimal.valueOf(usefulLifeMonths);
BigDecimal tolerance = new BigDecimal("1E-30");
for (int i = 0; i < 200; i++) {
    BigDecimal f = m.pow(usefulLifeMonths, mc).subtract(ratio);
    if (f.signum() == 0) {
        break;
    }
    BigDecimal derivative = months.multiply(m.pow(usefulLifeMonths - 1, mc), mc);
    BigDecimal delta = f.divide(derivative, mc);
    m = m.subtract(delta);
    if (delta.abs().compareTo(tolerance) < 0) {
        break;
    }
}
BigDecimal rate = BigDecimal.ONE.subtract(m.pow(12, mc));
return rate.setScale(10, RoundingMode.HALF_UP);
}

/**
 * 依資產折舊方法計算「指定月份」應提列的折舊額（分）。
 *
 * <p>呼叫端須先將 {@code asset} 的方法解析為該月份生效的方法（登記簿路徑
 * 由 {@link #createDepreciationForAssetDraft} 依變更歷程解析；通用路徑由
 * 呼叫端直接指定）。{@code alreadyPostedMinor} 為截至本月前已過帳累計折舊，
 * 用於期初帳面價值（定率法）與提足上限控管；理論累計試算請用
 * {@link #theoreticalAccumulatedMinor(FixedAsset, LocalDate)}。</p>
 *
 * @param voucherDate 本月折舊草稿日期（YYYY-MM-DD；定率／年數合計法據此算經過月數）
 * @param alreadyPostedMinor 截至本月前已過帳累計折舊（分）
 * @param usage 按量法本期產量／工時（非按量法時忽略，可為 null）；按量法未提供時拋錯
 * @param estimatedTotal 按量法預計總產量／總工時（非按量法時忽略，可為 null）；未提供時拋錯
 * @return 本月應提列折舊額（分）；已提足時回傳 0（由草稿建立端以「已提足折舊」拒絕）
 */
public static long monthlyDepreciationMinor(FixedAsset asset, String voucherDate,
                                            long alreadyPostedMinor,
                                            BigDecimal usage, BigDecimal estimatedTotal) {
long base = asset.costMinor() - asset.salvageValueMinor();
if (base <= 0) {
throw new BusinessException("資產可折舊總額必須大於零（成本 "
+ MoneyUtil.format(asset.costMinor()) + " 元，殘值 "
+ MoneyUtil.format(asset.salvageValueMinor()) + " 元）");
}
if (asset.usefulLifeMonths() <= 0) {
throw new BusinessException("耐用年限（月）必須大於零");
}
long remainingBase = base - alreadyPostedMinor;
if (remainingBase <= 0) {
return 0L;
}
LocalDate date = LocalDate.parse(requireDate(voucherDate));
int elapsed = elapsedMonths(LocalDate.parse(asset.startDate()), date);
// 剩餘月數「含本月」：草稿日當月即為第 elapsed 個折舊月，之後（含本月）
// 尚有 life − elapsed + 1 個月可提列。末月（剩 1 個月）提足全部剩餘額；
// 末年（剩 ≤ 12 個月）改按剩餘可折舊額÷剩餘月數（含本月）平均提足。
int monthsLeftIncl = asset.usefulLifeMonths() - elapsed + 1;
FixedAsset.DepreciationMethod method = asset.depreciationMethodEnum();
switch (method) {
case STRAIGHT_LINE -> {
return Math.min(monthlyStraightLineMinor(base, asset.usefulLifeMonths()), remainingBase);
}
case DECLINING_BALANCE -> {
if (monthsLeftIncl <= 1) {
return remainingBase;
}
if (monthsLeftIncl <= 12) {
return Math.min(BigDecimal.valueOf(remainingBase)
.divide(BigDecimal.valueOf(monthsLeftIncl), 0, RoundingMode.HALF_UP)
.longValueExact(), remainingBase);
}
BigDecimal rate = decliningBalanceRate(asset.costMinor(), asset.salvageValueMinor(),
asset.usefulLifeMonths());
long openingBookValue = asset.costMinor() - alreadyPostedMinor;
long monthly = BigDecimal.valueOf(openingBookValue)
.multiply(rate)
.divide(BigDecimal.valueOf(12), 0, RoundingMode.HALF_UP)
.longValueExact();
return Math.min(monthly, remainingBase);
}
case SUM_OF_YEARS_DIGITS -> {
if (monthsLeftIncl <= 1) {
return remainingBase;
}
int totalYears = (asset.usefulLifeMonths() + 11) / 12;
// 本月所屬年度：以「本月前已完成月數」(elapsed − 1) 計，
// 草稿日 2026-12-01（elapsed 11）仍為第 1 年、2027-01-01（elapsed 12）
// 的第 12 個月亦為第 1 年，年度切換發生於第 13 個月。
int yearIndex = elapsed <= 0? 0: Math.max(0, (elapsed - 1) / 12);
int remainingYears = totalYears - yearIndex;
if (remainingYears <= 0) {
return remainingBase;
}
long sumOfYears = (long) totalYears * (totalYears + 1) / 2;
long annual = BigDecimal.valueOf(base)
.multiply(BigDecimal.valueOf(remainingYears))
.divide(BigDecimal.valueOf(sumOfYears), 0, RoundingMode.HALF_UP)
.longValueExact();
long monthly = BigDecimal.valueOf(annual)
.divide(BigDecimal.valueOf(12), 0, RoundingMode.HALF_UP)
.longValueExact();
return Math.min(monthly, remainingBase);
}
case UNITS_OF_PRODUCTION, WORKING_HOURS -> {
String unitName = method == FixedAsset.DepreciationMethod.UNITS_OF_PRODUCTION
? "產量": "工時";
if (usage == null) {
throw new BusinessException("資產 " + asset.assetCode() + " 採"
+ method.chineseName() + "，提列時必須提供本期" + unitName
+ "（usage），不可靜默改用直線法",
BusinessException.ReasonCode.DEPRECIATION_USAGE_NOT_PROVIDED);
}
if (usage.compareTo(BigDecimal.ZERO) <= 0) {
throw new BusinessException("資產 " + asset.assetCode() + " 本期" + unitName
+ "必須大於零: " + usage);
}
if (estimatedTotal == null || estimatedTotal.compareTo(BigDecimal.ZERO) <= 0) {
throw new BusinessException("資產 " + asset.assetCode() + " 採"
+ method.chineseName() + "，提列時必須提供預計總"
+ unitName + "（estimatedTotal），未提供時不得提列",
BusinessException.ReasonCode.DEPRECIATION_ESTIMATED_TOTAL_NOT_PROVIDED);
}
long monthly = usage.multiply(BigDecimal.valueOf(base))
.divide(estimatedTotal, 0, RoundingMode.HALF_UP)
.longValueExact();
if (monthly <= 0) {
throw new BusinessException("資產 " + asset.assetCode() + " 本期" + unitName
+ "過小，折舊額為 0 分，不得建立折舊草稿",
BusinessException.ReasonCode.DEPRECIATION_ZERO_MONTHLY_AMOUNT);
}
return Math.min(monthly, remainingBase);
}
default -> throw new BusinessException("未支援的折舊方法: " + method);
}
}

/**
 * 理論累計折舊（分）：自啟用日起至指定日期止、依折舊方法逐月模擬的應提列累計數
 * （假設每月皆按時提列；與已過帳累計數的差額即為處分／年限變更時的 true-up 額）。
 * 單一方法全期模擬；曾變更方法者請用
 * {@link #theoreticalAccumulatedMinor(FixedAsset, LocalDate, List)} 分段重算。
 * 本靜態版無用量歷史可讀：按量法回傳 0（用量型理論數須以
 * {@link #theoreticalAccumulatedMinor(FixedAsset, LocalDate, List, List)}
 * 依 depreciation_usage_history 重算，處分／年限／預估總量變更交易內即用該版）；
 * 直線法沿用舊公式 {@code min(月折舊×經過月數, 可折舊總額)}，與模擬結果一致。
 */
public static long theoreticalAccumulatedMinor(FixedAsset asset, LocalDate asOf) {
return theoreticalAccumulatedMinor(asset, asOf, List.of());
}

/**
 * 理論累計折舊（分，分段重算版）：依變更歷程，將啟用日至指定日期切為
 * 各方法生效區間、逐月模擬累加。生效日之前已提列的期間以當時生效的方法
 * 重算（不重算＝不以新方法覆寫舊期間的應提數；漏提月份仍會在處分時
 * 以新舊方法各自的理論數與已過帳數之差額補提）。
 * 若任一月份生效的方法為按量法（生產數量法／工作時間法），本版無用量
 * 歷史可供重算而拋錯；呼叫端應改用含用量歷史的
 * {@link #theoreticalAccumulatedMinor(FixedAsset, LocalDate, List, List)}。
 *
 * @param history 該資產的方法變更歷程（依 effectiveDate 升冪；可為空表）
 */
public static long theoreticalAccumulatedMinor(FixedAsset asset, LocalDate asOf,
                                               List<DepreciationMethodChange> history) {
if (asset.isUsageBasedMethod() && (history == null || history.isEmpty())) {
return 0L;
}
LocalDate start = LocalDate.parse(asset.startDate());
int elapsed = elapsedMonths(start, asOf);
int months = Math.min(Math.max(0, elapsed), asset.usefulLifeMonths());
long base = asset.costMinor() - asset.salvageValueMinor();
long accumulated = 0L;
for (int m = 1; m <= months; m++) {
if (accumulated >= base) {
break;
}
// 第 m 張月折舊草稿的日期為啟用日後第 m 個月（與實務提列一致：
// 啟用日 2026-01-01，第 1 張草稿日為 2026-02-01）。
LocalDate monthDate = start.plusMonths(m);
FixedAsset.DepreciationMethod method = resolveMethodAt(
history, asset.depreciationMethodEnum(), monthDate.toString());
if (method.isUsageBased()) {
throw new BusinessException("資產 " + asset.assetCode() + " 於 "
+ monthDate + " 採" + method.chineseName()
+ "，須提供用量歷史（depreciation_usage_history）方可理論重算");
}
FixedAsset monthAsset = withMethod(asset, method);
long monthly = monthlyDepreciationMinor(monthAsset, monthDate.toString(),
accumulated, null, null);
accumulated += monthly;
}
return Math.min(accumulated, base);
}

/**
 * 理論累計折舊（分，含用量歷史版，v10）：非按量法月份同分段重算版逐月
 * 模擬；按量法月份依 {@code usageHistory} 中該折舊月份（YYYY-MM）的實際
 * 用量計算：該月理論額＝用量×可折舊總額÷預計總量（HALF_UP 至分，與
 * {@link #monthlyDepreciationMinor} 按量法公式相同），累計以可折舊總額
 * 為上限。預計總量取主檔現行估計（{@code estimatedTotalUnits}／
 * {@code estimatedTotalHours}，依該月方法）；主檔未設定時取該月用量
 * 歷史的預估總量快照；兩者皆無時拋錯（呼叫端改以已過帳累計數為準）。
 * 無用量歷史列的按量法月份貢獻 0（未登錄用量即無從認列，處分前須先
 * 登錄用量）；用量極小致該月理論額為 0 分時貢獻 0，不拋錯。
 *
 * @param history 該資產的方法變更歷程（依 effectiveDate 升冪；可為空表）
 * @param usageHistory 該資產的每月用量歷史（可為空表）
 */
public static long theoreticalAccumulatedMinor(FixedAsset asset, LocalDate asOf,
                                               List<DepreciationMethodChange> history,
                                               List<DepreciationUsage> usageHistory) {
Map<String, DepreciationUsage> usageByPeriod = new HashMap<>();
if (usageHistory != null) {
for (DepreciationUsage row : usageHistory) {
// v12：作廢列不計入理論重算（預設載入已僅回 ACTIVE，此為防禦）
if ("VOID".equals(row.status())) {
continue;
}
usageByPeriod.put(row.periodYearMonth(), row);
}
}
LocalDate start = LocalDate.parse(asset.startDate());
int elapsed = elapsedMonths(start, asOf);
int months = Math.min(Math.max(0, elapsed), asset.usefulLifeMonths());
long base = asset.costMinor() - asset.salvageValueMinor();
long accumulated = 0L;
for (int m = 1; m <= months; m++) {
if (accumulated >= base) {
break;
}
LocalDate monthDate = start.plusMonths(m);
FixedAsset.DepreciationMethod method = resolveMethodAt(
history, asset.depreciationMethodEnum(), monthDate.toString());
if (!method.isUsageBased()) {
FixedAsset monthAsset = withMethod(asset, method);
accumulated += monthlyDepreciationMinor(monthAsset, monthDate.toString(),
accumulated, null, null);
continue;
}
DepreciationUsage row = usageByPeriod.get(YearMonth.from(monthDate).toString());
if (row == null || row.usage() == null
|| row.usage().compareTo(BigDecimal.ZERO) <= 0) {
continue;
}
Long persistedTotal = method == FixedAsset.DepreciationMethod.UNITS_OF_PRODUCTION
? asset.estimatedTotalUnits() : asset.estimatedTotalHours();
BigDecimal total = persistedTotal != null
? BigDecimal.valueOf(persistedTotal) : row.estimatedTotal();
if (total == null || total.compareTo(BigDecimal.ZERO) <= 0) {
throw new BusinessException("資產 " + asset.assetCode() + " 採"
+ method.chineseName() + "，但主檔與用量歷史皆無預計總量，"
+ "無法理論重算");
}
long monthly = row.usage().multiply(BigDecimal.valueOf(base))
.divide(total, 0, RoundingMode.HALF_UP)
.longValueExact();
accumulated += Math.min(monthly, base - accumulated);
}
return Math.min(accumulated, base);
}

/** 啟用日至指定日期間，是否有任一月份生效的方法為按量法（理論數無法重算）。 */
public static boolean involvesUsageMethod(FixedAsset asset, LocalDate asOf,
                                          List<DepreciationMethodChange> history) {
LocalDate start = LocalDate.parse(asset.startDate());
int elapsed = elapsedMonths(start, asOf);
int months = Math.min(Math.max(0, elapsed), asset.usefulLifeMonths());
for (int m = 1; m <= months; m++) {
LocalDate monthDate = start.plusMonths(m);
if (resolveMethodAt(history, asset.depreciationMethodEnum(),
monthDate.toString()).isUsageBased()) {
return true;
}
}
return false;
}

/** 依變更歷程解析「指定日期生效」的方法（無歷程時回傳資產現行方法）。 */
public static FixedAsset.DepreciationMethod resolveMethodAt(
List<DepreciationMethodChange> history, FixedAsset.DepreciationMethod currentMethod,
String date) {
FixedAsset.DepreciationMethod method = currentMethod;
if (history != null && !history.isEmpty()) {
String firstOld = history.get(0).oldMethod();
if (firstOld != null && !firstOld.isBlank()) {
method = FixedAsset.DepreciationMethod.fromCode(firstOld);
}
for (DepreciationMethodChange change : history) {
if (change.effectiveDate() != null
&& change.effectiveDate().compareTo(date) <= 0) {
method = FixedAsset.DepreciationMethod.fromCode(change.newMethod());
} else {
break;
}
}
}
return method;
}

/** 以指定方法複製一筆資產（僅更換方法，其餘欄位不變；供逐月模擬使用）。 */
public static FixedAsset withMethod(FixedAsset asset, FixedAsset.DepreciationMethod method) {
return new FixedAsset(asset.id(), asset.assetCode(), asset.name(),
asset.assetAccountCode(), asset.costMinor(), asset.salvageValueMinor(),
asset.usefulLifeMonths(), asset.accumulatedDepreciationAccountCode(),
asset.depreciationExpenseAccountCode(), asset.startDate(), asset.status(),
asset.disposalDate(), asset.disposalProceedsMinor(), asset.retiredDate(),
asset.disposalVoucherId(), method.name(),
asset.estimatedTotalUnits(), asset.estimatedTotalHours());
}

/** 自啟用日至指定日期的整月數（未滿一個月不計；指定日期早於啟用日時為 0）。 */
private static int elapsedMonths(LocalDate startDate, LocalDate asOfDate) {
if (startDate == null || asOfDate == null) {
return 0;
}
return (int) Math.max(0L, java.time.temporal.ChronoUnit.MONTHS.between(startDate, asOfDate));
}

// =========================================================================
// 折舊方法變更歷程（depreciation_method_history，v9）
// =========================================================================

/** 建表（若不存在）：與 MIGRATION-v9-acceptance.sql／schema.sql 相同定義，冪等。 */
public static void ensureDepreciationMethodHistoryTable(Connection conn) throws SQLException {
try (PreparedStatement ps = conn.prepareStatement(
"CREATE TABLE IF NOT EXISTS depreciation_method_history ("
+ "id INTEGER PRIMARY KEY AUTOINCREMENT, "
+ "asset_code TEXT NOT NULL, "
+ "old_method TEXT, "
+ "new_method TEXT NOT NULL, "
+ "effective_date TEXT NOT NULL, "
+ "operator TEXT NOT NULL, "
+ "created_at TEXT NOT NULL"
+ ")")) {
ps.execute();
}
}

/** 寫入一筆方法變更歷程（呼叫端負責交易；與 fixed_assets 方法更新同一交易）。 */
public static void recordDepreciationMethodChange(Connection conn, String assetCode,
                                                  String oldMethod, String newMethod,
                                                  String effectiveDate, String operator)
throws SQLException {
ensureDepreciationMethodHistoryTable(conn);
try (PreparedStatement ps = conn.prepareStatement(
"INSERT INTO depreciation_method_history "
+ "(asset_code, old_method, new_method, effective_date, operator, created_at) "
+ "VALUES (?,?,?,?,?,?)")) {
ps.setString(1, assetCode);
ps.setString(2, oldMethod);
ps.setString(3, newMethod);
ps.setString(4, effectiveDate);
ps.setString(5, operator);
ps.setString(6, java.time.LocalDateTime.now().toString());
ps.executeUpdate();
}
}

/** 讀取一筆資產的方法變更歷程（依生效日、id 升冪）。 */
public static List<DepreciationMethodChange> loadDepreciationMethodHistory(
Connection conn, String assetCode) throws SQLException {
ensureDepreciationMethodHistoryTable(conn);
List<DepreciationMethodChange> list = new ArrayList<>();
try (PreparedStatement ps = conn.prepareStatement(
"SELECT old_method, new_method, effective_date, operator, created_at "
+ "FROM depreciation_method_history WHERE asset_code =? "
+ "ORDER BY effective_date ASC, id ASC")) {
ps.setString(1, assetCode);
try (ResultSet rs = ps.executeQuery()) {
while (rs.next()) {
list.add(new DepreciationMethodChange(
rs.getString("old_method"), rs.getString("new_method"),
rs.getString("effective_date"), rs.getString("operator"),
rs.getString("created_at")));
}
}
}
return list;
}

// =========================================================================
// 每月用量歷史（depreciation_usage_history，v10；v12 H3 作廢更正）
// =========================================================================

/**
 * 每月用量歷史一筆：折舊月份（YYYY-MM）、實際用量、登錄／提列當下之
 * 預估總量快照（可為 null）、連結的折舊草稿（獨立登錄時為 null，
 * 提列時補連結）、登錄者與建立時間。用量與總量以 BigDecimal 傳遞，
 * 資料庫以 TEXT 存十進位字串（不用 REAL，避免浮點誤差）。
 *
 * <p>v12（H3）作廢更正欄位：id、status（ACTIVE／VOID）、作廢理由／
 * 操作者／時間、supersedesId（指向被取代的原列）。預設載入僅回
 * ACTIVE 列，理論重算只計有效列；VOID 列保留備查。</p>
 */
public record DepreciationUsage(
        long id,
        String assetCode,
        String periodYearMonth,
        BigDecimal usage,
        BigDecimal estimatedTotal,
        Long voucherId,
        String operator,
        String createdAt,
        String status,
        String voidReason,
        String voidedBy,
        String voidedAt,
        Long supersedesId
) {
    /** 是否為有效（未作廢）列。 */
    public boolean isActive() {
        return "ACTIVE".equals(status);
    }
}

/** 驗證並正規化折舊月份（YYYY-MM）；格式無效時拋錯。 */
public static String requirePeriodYearMonth(String periodYearMonth) {
if (periodYearMonth == null || periodYearMonth.isBlank()) {
throw new BusinessException("折舊月份不可為空（格式 YYYY-MM）");
}
try {
return YearMonth.parse(periodYearMonth.trim()).toString();
} catch (Exception e) {
throw new BusinessException("折舊月份格式無效，請使用 YYYY-MM 格式: " + periodYearMonth);
}
}

/**
 * 建表（若不存在）：與 MIGRATION-v12-custody-usage-correction.sql／
 * schema.sql §7c v12 定義相同，冪等。既有舊表（v10／v11）不因
 * CREATE TABLE IF NOT EXISTS 而改變結構，正常開庫路徑由
 * DbManager.migrateToV12 重建升級；本方法另以 safeAddColumn 補齊作廢
 * 欄位並補建 partial unique index，使未經遷移的舊庫至少可讀寫新欄位
 * （舊 UNIQUE(asset_code, period_year_month) 仍在，作廢同月份重登須待
 * v12 遷移重建後才可行）。
 *
 * <p>觸發器：CREATE TRIGGER IF NOT EXISTS 不會更新既有舊定義，故偵測
 * sqlite_master 中 trg_dep_usage_immutable_update 定義是否含作廢標記
 * 例外（VOID），缺失或為舊定義時 DROP＋CREATE 新定義；刪除觸發器
 * 定義不變，IF NOT EXISTS 補建即可。</p>
 */
public static void ensureDepreciationUsageHistoryTable(Connection conn) throws SQLException {
try (PreparedStatement ps = conn.prepareStatement(
"CREATE TABLE IF NOT EXISTS depreciation_usage_history ("
+ "id INTEGER PRIMARY KEY AUTOINCREMENT, "
+ "asset_code TEXT NOT NULL, "
+ "period_year_month TEXT NOT NULL, "
+ "usage_amount TEXT NOT NULL, "
+ "estimated_total TEXT, "
+ "voucher_id INTEGER REFERENCES vouchers(id), "
+ "operator TEXT NOT NULL, "
+ "created_at TEXT NOT NULL, "
+ "status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'VOID')), "
+ "void_reason TEXT, "
+ "voided_by TEXT, "
+ "voided_at TEXT, "
+ "supersedes_id INTEGER REFERENCES depreciation_usage_history(id)"
+ ")")) {
ps.execute();
}
safeAddColumn(conn, "depreciation_usage_history", "status",
"TEXT NOT NULL DEFAULT 'ACTIVE'");
safeAddColumn(conn, "depreciation_usage_history", "void_reason", "TEXT");
safeAddColumn(conn, "depreciation_usage_history", "voided_by", "TEXT");
safeAddColumn(conn, "depreciation_usage_history", "voided_at", "TEXT");
safeAddColumn(conn, "depreciation_usage_history", "supersedes_id",
"INTEGER REFERENCES depreciation_usage_history(id)");
try (PreparedStatement ps = conn.prepareStatement(
"CREATE INDEX IF NOT EXISTS idx_dep_usage_asset_period "
+ "ON depreciation_usage_history(asset_code, period_year_month)")) {
ps.execute();
}
try (PreparedStatement ps = conn.prepareStatement(
"CREATE UNIQUE INDEX IF NOT EXISTS idx_dep_usage_asset_period_active "
+ "ON depreciation_usage_history(asset_code, period_year_month) "
+ "WHERE status = 'ACTIVE'")) {
ps.execute();
}
String triggerSql = null;
try (PreparedStatement ps = conn.prepareStatement(
"SELECT sql FROM sqlite_master WHERE type = 'trigger' "
+ "AND name = 'trg_dep_usage_immutable_update'");
ResultSet rs = ps.executeQuery()) {
if (rs.next()) {
triggerSql = rs.getString(1);
}
}
if (triggerSql == null || !triggerSql.contains("VOID")) {
try (PreparedStatement ps = conn.prepareStatement(
"DROP TRIGGER IF EXISTS trg_dep_usage_immutable_update")) {
ps.execute();
}
try (PreparedStatement ps = conn.prepareStatement(
"CREATE TRIGGER trg_dep_usage_immutable_update "
+ "BEFORE UPDATE ON depreciation_usage_history "
+ "WHEN NOT ("
+ "(OLD.voucher_id IS NULL AND NEW.voucher_id IS NOT NULL "
+ "AND NEW.asset_code = OLD.asset_code "
+ "AND NEW.period_year_month = OLD.period_year_month "
+ "AND NEW.usage_amount = OLD.usage_amount "
+ "AND NEW.estimated_total IS OLD.estimated_total "
+ "AND NEW.operator = OLD.operator "
+ "AND NEW.created_at = OLD.created_at "
+ "AND NEW.status = OLD.status "
+ "AND NEW.void_reason IS OLD.void_reason "
+ "AND NEW.voided_by IS OLD.voided_by "
+ "AND NEW.voided_at IS OLD.voided_at "
+ "AND NEW.supersedes_id IS OLD.supersedes_id) "
+ "OR "
+ "(OLD.status = 'ACTIVE' AND NEW.status = 'VOID' "
+ "AND OLD.void_reason IS NULL AND NEW.void_reason IS NOT NULL "
+ "AND OLD.voided_by IS NULL AND NEW.voided_by IS NOT NULL "
+ "AND OLD.voided_at IS NULL AND NEW.voided_at IS NOT NULL "
+ "AND NEW.asset_code = OLD.asset_code "
+ "AND NEW.period_year_month = OLD.period_year_month "
+ "AND NEW.usage_amount = OLD.usage_amount "
+ "AND NEW.estimated_total IS OLD.estimated_total "
+ "AND NEW.voucher_id IS OLD.voucher_id "
+ "AND NEW.operator = OLD.operator "
+ "AND NEW.created_at = OLD.created_at "
+ "AND NEW.supersedes_id IS OLD.supersedes_id)) "
+ "BEGIN SELECT RAISE(ABORT, '折舊用量歷史為唯讀，禁止修改'); END")) {
ps.execute();
}
}
try (PreparedStatement ps = conn.prepareStatement(
"CREATE TRIGGER IF NOT EXISTS trg_dep_usage_immutable_delete "
+ "BEFORE DELETE ON depreciation_usage_history "
+ "BEGIN SELECT RAISE(ABORT, '折舊用量歷史為唯讀，禁止刪除'); END")) {
ps.execute();
}
}

/** 讀取一筆資產的每月用量歷史有效列（僅 ACTIVE，依折舊月份升冪；理論重算口徑）。 */
public static List<DepreciationUsage> loadDepreciationUsageHistory(
Connection conn, String assetCode) throws SQLException {
return loadDepreciationUsageHistory(conn, assetCode, false);
}

/** 讀取一筆資產的每月用量歷史含作廢歷史（ACTIVE 與 VOID 皆回傳，供 UI／查詢）。 */
public static List<DepreciationUsage> loadDepreciationUsageHistoryIncludingVoid(
Connection conn, String assetCode) throws SQLException {
return loadDepreciationUsageHistory(conn, assetCode, true);
}

private static List<DepreciationUsage> loadDepreciationUsageHistory(
Connection conn, String assetCode, boolean includingVoid) throws SQLException {
ensureDepreciationUsageHistoryTable(conn);
List<DepreciationUsage> list = new ArrayList<>();
try (PreparedStatement ps = conn.prepareStatement(
"SELECT id, asset_code, period_year_month, usage_amount, estimated_total, "
+ "voucher_id, operator, created_at, status, void_reason, voided_by, "
+ "voided_at, supersedes_id "
+ "FROM depreciation_usage_history WHERE asset_code =? "
+ (includingVoid ? "" : "AND status = 'ACTIVE' ")
+ "ORDER BY period_year_month ASC, id ASC")) {
ps.setString(1, assetCode);
try (ResultSet rs = ps.executeQuery()) {
while (rs.next()) {
Long voucherId = rs.getLong("voucher_id");
if (rs.wasNull()) {
voucherId = null;
}
Long supersedesId = rs.getLong("supersedes_id");
if (rs.wasNull()) {
supersedesId = null;
}
String total = rs.getString("estimated_total");
list.add(new DepreciationUsage(
rs.getLong("id"),
rs.getString("asset_code"), rs.getString("period_year_month"),
new BigDecimal(rs.getString("usage_amount")),
total == null ? null : new BigDecimal(total),
voucherId, rs.getString("operator"), rs.getString("created_at"),
rs.getString("status"), rs.getString("void_reason"),
rs.getString("voided_by"), rs.getString("voided_at"),
supersedesId));
}
}
}
return list;
}

/** 查詢某資產某折舊月份的有效用量歷史（僅 ACTIVE）；無紀錄時回傳 null。 */
public static DepreciationUsage findDepreciationUsage(
Connection conn, String assetCode, String periodYearMonth) throws SQLException {
for (DepreciationUsage row : loadDepreciationUsageHistory(conn, assetCode)) {
if (row.periodYearMonth().equals(periodYearMonth)) {
return row;
}
}
return null;
}

/**
 * 寫入一筆每月用量歷史（呼叫端負責交易）。同一資產同一月份僅一筆
 * 有效列（partial unique）：已有 ACTIVE 列時重複登錄拋錯並提示作廢
 * 更正；用量歷史數值不可改寫（觸發器保護），更正須作廢重登。
 */
public static void recordDepreciationUsage(Connection conn, String assetCode,
                                           String periodYearMonth, BigDecimal usage,
                                           BigDecimal estimatedTotal, Long voucherId,
                                           String operator) throws SQLException {
recordDepreciationUsage(conn, assetCode, periodYearMonth, usage,
estimatedTotal, voucherId, operator, null);
}

/**
 * 寫入一筆每月用量歷史並回傳新列 id（作廢更正重登用，supersedesId
 * 指向被作廢的原列；一般登錄傳 null）。
 */
public static long recordDepreciationUsage(Connection conn, String assetCode,
                                           String periodYearMonth, BigDecimal usage,
                                           BigDecimal estimatedTotal, Long voucherId,
                                           String operator, Long supersedesId)
throws SQLException {
String period = requirePeriodYearMonth(periodYearMonth);
if (usage == null || usage.compareTo(BigDecimal.ZERO) <= 0) {
throw new BusinessException("資產 " + assetCode + " 本期用量必須大於零: " + usage);
}
if (operator == null || operator.isBlank()) {
throw new BusinessException("用量登錄者不可為空");
}
ensureDepreciationUsageHistoryTable(conn);
try (PreparedStatement ps = conn.prepareStatement(
"INSERT INTO depreciation_usage_history "
+ "(asset_code, period_year_month, usage_amount, estimated_total, "
+ "voucher_id, operator, created_at, status, supersedes_id) "
+ "VALUES (?,?,?,?,?,?,?,'ACTIVE',?)",
java.sql.Statement.RETURN_GENERATED_KEYS)) {
ps.setString(1, assetCode);
ps.setString(2, period);
ps.setString(3, usage.stripTrailingZeros().toPlainString());
ps.setString(4, estimatedTotal == null ? null
: estimatedTotal.stripTrailingZeros().toPlainString());
if (voucherId == null) {
ps.setNull(5, java.sql.Types.INTEGER);
} else {
ps.setLong(5, voucherId);
}
ps.setString(6, operator.trim());
ps.setString(7, java.time.LocalDateTime.now().toString());
if (supersedesId == null) {
ps.setNull(8, java.sql.Types.INTEGER);
} else {
ps.setLong(8, supersedesId);
}
ps.executeUpdate();
try (ResultSet keys = ps.getGeneratedKeys()) {
return keys.next() ? keys.getLong(1) : 0L;
}
} catch (SQLException e) {
if (e.getMessage() != null && e.getMessage().contains("UNIQUE")) {
throw new BusinessException("資產 " + assetCode + " 在 " + period
+ " 已登錄用量，不得重複登錄；如需更正請由 CHECKER 以用量作廢更正"
+ "（作廢重登）處理，不得直接改寫歷史");
}
throw e;
}
}

/**
 * 將一列 ACTIVE 用量歷史標記作廢（status ACTIVE → VOID，填作廢理由／
 * 操作者／時間；呼叫端負責交易，觸發器僅允許此種作廢標記 UPDATE）。
 * 回傳受影響列數：原列不存在或已作廢時為 0。
 */
public static int markDepreciationUsageVoid(Connection conn, long id,
                                            String voidReason, String voidedBy,
                                            String voidedAt) throws SQLException {
ensureDepreciationUsageHistoryTable(conn);
try (PreparedStatement ps = conn.prepareStatement(
"UPDATE depreciation_usage_history SET status = 'VOID', void_reason = ?, "
+ "voided_by = ?, voided_at = ? WHERE id = ? AND status = 'ACTIVE'")) {
ps.setString(1, voidReason);
ps.setString(2, voidedBy);
ps.setString(3, voidedAt);
ps.setLong(4, id);
return ps.executeUpdate();
}
}

/** 將已獨立登錄的有效用量歷史補連結至折舊草稿（僅 ACTIVE 列、voucher_id 由 NULL 填入，觸發器允許）。 */
public static void linkDepreciationUsageVoucher(Connection conn, String assetCode,
                                                String periodYearMonth, long voucherId)
throws SQLException {
ensureDepreciationUsageHistoryTable(conn);
try (PreparedStatement ps = conn.prepareStatement(
"UPDATE depreciation_usage_history SET voucher_id =? "
+ "WHERE asset_code =? AND period_year_month =? AND voucher_id IS NULL "
+ "AND status = 'ACTIVE'")) {
ps.setLong(1, voucherId);
ps.setString(2, assetCode);
ps.setString(3, periodYearMonth);
ps.executeUpdate();
}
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
return createTwoLineDraft(null, voucherDate, maker, debitCode, creditCode,
amountMinor, summary);
}

/**
 * {@link #createTwoLineDraft(String, String, String, String, long, String)}
 * 的共用 Connection 版本：conn 非 null 時科目查詢與草稿建立皆用同一條
 * 交易連線（供用量型提列將草稿與用量歷史寫入同一交易）；conn 為 null
 * 時行為與原版相同（自行租用連線）。
 */
private Voucher createTwoLineDraft(Connection conn, String voucherDate, String maker,
String debitCode, String creditCode,
long amountMinor, String summary) {
requirePositiveAmount(amountMinor);
Account debit = conn == null ? requireAccount(debitCode, "借方科目")
: requireAccount(conn, debitCode, "借方科目");
Account credit = conn == null ? requireAccount(creditCode, "貸方科目")
: requireAccount(conn, creditCode, "貸方科目");
List<VoucherEntry> entries = List.of(
new VoucherEntry(1, debit.id(), "調整：借 " + debit.code(), amountMinor, 0),
new VoucherEntry(2, credit.id(), "調整：貸 " + credit.code(), 0, amountMinor)
);
// VoucherService.validateBalance 會再驗證借貸平衡；此處借貸同額，必平衡。
return conn == null
? voucherService.createDraft(requireDate(voucherDate), summary, maker, entries)
: voucherService.createDraft(conn, requireDate(voucherDate), summary, maker, entries);
}

/** 由 CHECKER 過帳一張調整分錄草稿（職責分離：制單人不得自行過帳）。 */
public void postAdjustment(long voucherId, String checker) {
postAdjustment(voucherId, checker, null);
}

/**
* 由 CHECKER 過帳一張調整分錄草稿，附例外理由（P1-04 登帳期限／P0-02 附件規則）。
* 調整分錄日期逾兩個月登帳期限時，CHECKER 須提供例外理由方可過帳，
* 理由寫入審計紀錄（與 {@code VoucherService.post} 例外行為一致）；
* 無理由時逾期調整分錄將被拒絕，不再硬擋而無例外通道。
*/
public void postAdjustment(long voucherId, String checker, String exceptionReason) {
voucherService.post(voucherId, checker, exceptionReason);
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
+ MoneyUtil.format(already) + " 元），不得再提列",
BusinessException.ReasonCode.DEPRECIATION_FULLY_DEPRECIATED);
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

/**
 * 建立每月折舊調整分錄草稿（依指定折舊方法，v9）。
 *
 * <p>直線法時 {@code startDate} 可為 null（不影響金額）；定率遞減法／年數合計法
 * 須提供 {@code startDate} 以算經過月數。按量法須提供 {@code usage}（本期產量／
 * 工時）與 {@code estimatedTotal}（預計總產量／總工時；登記簿路徑可由
 * 用量歷史／主檔預估總量補齊），未提供時明確報錯、
 * 不靜默用直線法代替。摘要標明方法中文名稱（不再寫死「直線法」），但保留
 * 「（資產編號：&lt;code&gt;） 每月 」格式，故
 * {@link #accumulatedDepreciationPosted} 與
 * {@link #hasPostedMonthlyDepreciation} 的分隔標籤比對不受影響。</p>
 */
public Voucher createDepreciationDraft(String voucherDate, String maker,
                                       String assetCode, long costMinor, long salvageMinor,
                                       int usefulLifeMonths,
                                       String accumulatedDepreciationCode,
                                       String depreciationExpenseCode,
                                       String startDate,
                                       FixedAsset.DepreciationMethod method,
                                       BigDecimal usage, BigDecimal estimatedTotal) {
return createDepreciationDraft(null, voucherDate, maker, assetCode, costMinor,
salvageMinor, usefulLifeMonths, accumulatedDepreciationCode,
depreciationExpenseCode, startDate, method, usage, estimatedTotal);
}

/** 共用 Connection 版核心：conn 非 null 時已提列查詢與草稿建立皆在呼叫端交易內。 */
private Voucher createDepreciationDraft(Connection conn, String voucherDate, String maker,
                                       String assetCode, long costMinor, long salvageMinor,
                                       int usefulLifeMonths,
                                       String accumulatedDepreciationCode,
                                       String depreciationExpenseCode,
                                       String startDate,
                                       FixedAsset.DepreciationMethod method,
                                       BigDecimal usage, BigDecimal estimatedTotal) {
if (salvageMinor < 0 || salvageMinor >= costMinor) {
throw new BusinessException("估計殘值必須 >= 0 且小於成本: 殘值 "
+ MoneyUtil.format(salvageMinor) + " 元，成本 " + MoneyUtil.format(costMinor) + " 元");
}
FixedAsset.DepreciationMethod effectiveMethod =
(method == null? FixedAsset.DepreciationMethod.STRAIGHT_LINE: method);
if (effectiveMethod != FixedAsset.DepreciationMethod.STRAIGHT_LINE
&& (startDate == null || startDate.isBlank())) {
throw new BusinessException("採" + effectiveMethod.chineseName()
+ "時必須提供資產啟用日（startDate），以計算經過月數／年度");
}
String start = (startDate == null || startDate.isBlank())
? requireDate(voucherDate): requireDate(startDate);
FixedAsset synthetic = new FixedAsset(null,
assetCode == null? null: assetCode.trim(), assetCode == null? null: assetCode.trim(),
"", costMinor, salvageMinor, usefulLifeMonths,
accumulatedDepreciationCode, depreciationExpenseCode, start, "ACTIVE",
null, null, null, null, effectiveMethod.name(), null, null);
long baseMinor = costMinor - salvageMinor;
long already = 0L;
if (assetCode != null && !assetCode.isBlank()) {
already = conn == null
? accumulatedDepreciationPosted(assetCode.trim(), accumulatedDepreciationCode)
: accumulatedDepreciationPosted(conn, assetCode.trim(), accumulatedDepreciationCode);
long remaining = baseMinor - already;
if (remaining <= 0) {
throw new BusinessException("資產 " + assetCode.trim() + " 已提足折舊（累計 "
+ MoneyUtil.format(already) + " 元），不得再提列",
BusinessException.ReasonCode.DEPRECIATION_FULLY_DEPRECIATED);
}
}
long monthly = monthlyDepreciationMinor(synthetic, requireDate(voucherDate),
already, usage, estimatedTotal);
if (monthly <= 0) {
throw new BusinessException("資產 " + (assetCode == null? "": assetCode.trim())
+ " 本月折舊額為 0 分，不得建立折舊草稿",
BusinessException.ReasonCode.DEPRECIATION_ZERO_MONTHLY_AMOUNT);
}
monthly = Math.min(monthly, baseMinor - already);
String assetLabel = (assetCode == null || assetCode.isBlank())? "": "（資產編號：" + assetCode.trim() + "）";
String salvageLabel = salvageMinor > 0
? "（殘值 " + MoneyUtil.format(salvageMinor) + " 元）": "";
String usageLabel = "";
if (effectiveMethod.isUsageBased()) {
String unitName = effectiveMethod == FixedAsset.DepreciationMethod.UNITS_OF_PRODUCTION
? "產量": "工時";
usageLabel = "，本期" + unitName + " " + usage.stripTrailingZeros().toPlainString()
+ "，預計總" + unitName + " "
+ estimatedTotal.stripTrailingZeros().toPlainString();
}
String summary = ADJUSTMENT_SUMMARY_PREFIX + "折舊費用" + assetLabel
+ " 每月 " + MoneyUtil.format(monthly) + " 元（成本 "
+ MoneyUtil.format(costMinor) + " 元" + salvageLabel + "／" + usefulLifeMonths + " 個月，"
+ effectiveMethod.chineseName() + usageLabel + "）";
return createTwoLineDraft(conn, voucherDate, maker,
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
throw new BusinessException(duplicateMonthlyDepreciationMessage(assetCode, yearMonth),
BusinessException.ReasonCode.DEPRECIATION_ALREADY_POSTED_THIS_MONTH);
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

/**
* 應計收入：借 應收項目、貸 收入。借方科目由呼叫端傳入：已具無條件
* 收取對價之權利者借 {@link #DEFAULT_RECEIVABLE_CODE}（1122 應收帳款，
* 預設慣例不變）；已移轉商品或勞務、未具無條件收款權者借
* {@link #DEFAULT_CONTRACT_ASSET_CODE}（1125 合約資產，處理準則第 15 條
* 2026-07-03 修正）。本方法不自動判別收款權性質，由制單人選科目。
*/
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
* 預收收入實現（遞延收入實現）：借 預收項目、貸 收入。借方科目由
* 呼叫端傳入：屬合約負債者借 {@link #DEFAULT_CONTRACT_LIABILITY_CODE}
*（2135，處理準則第 25 條 2026-07-03 修正）；非合約負債之預收借
* 2130 預收款項（口徑已縮小為非合約負債部分，名稱不改）。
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
long amount = allowanceByRateMinor(receivableBalanceMinor, allowanceRate);
return createBadDebtAllowanceDraft(voucherDate, maker, amount, badDebtExpenseCode, allowanceCode);
}

/**
* 依應收帳款＋合約資產合計餘額 × 呆帳率提列備抵呆帳（金額 HALF_UP
* 至分，R 批）。依據：商業會計處理準則第 15 條（2026-07-03 修正）
* 合約資產應評估無法收回金額並提列備抵呆帳，故提列基礎涵蓋
* 1122 應收帳款（無條件收款權）與 1125 合約資產（未具無條件
* 收款權）兩者。餘額由呼叫端傳入（本方法不查帳上餘額，與既有
* 單一餘額版相同）；兩餘額皆須 &gt;= 0 且合計 &gt; 0。舊單一餘額版
* 簽名保留不變。
*
* @param receivableBalanceMinor 應收帳款餘額（分），須 &gt;= 0
* @param contractAssetBalanceMinor 合約資產餘額（分），須 &gt;= 0
* @param allowanceRate 呆帳率（例如 0.02 表 2%），須 &gt; 0 且 &lt;= 1
*/
public Voucher createBadDebtAllowanceByRateDraft(String voucherDate, String maker,
long receivableBalanceMinor, long contractAssetBalanceMinor,
BigDecimal allowanceRate,
String badDebtExpenseCode, String allowanceCode) {
if (receivableBalanceMinor < 0 || contractAssetBalanceMinor < 0) {
throw new BusinessException("應收帳款與合約資產餘額不得為負數");
}
long baseMinor;
try {
baseMinor = Math.addExact(receivableBalanceMinor, contractAssetBalanceMinor);
} catch (ArithmeticException e) {
throw new BusinessException("應收帳款與合約資產合計餘額溢位");
}
if (baseMinor <= 0) {
throw new BusinessException("應收帳款與合約資產合計餘額必須大於零");
}
long amount = allowanceByRateMinor(baseMinor, allowanceRate);
return createBadDebtAllowanceDraft(voucherDate, maker, amount, badDebtExpenseCode, allowanceCode);
}

/** 提列基礎（分）× 呆帳率，HALF_UP 至分；呆帳率須介於 0 與 1 之間。 */
private static long allowanceByRateMinor(long baseMinor, BigDecimal allowanceRate) {
if (allowanceRate == null || allowanceRate.compareTo(BigDecimal.ZERO) <= 0
|| allowanceRate.compareTo(BigDecimal.ONE) > 0) {
throw new BusinessException("呆帳率必須介於 0 與 1 之間");
}
return BigDecimal.valueOf(baseMinor)
.multiply(allowanceRate)
.setScale(0, RoundingMode.HALF_UP)
.longValueExact();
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
 * 登記一筆固定資產（含折舊方法，v9；舊 overload 預設直線法）。
 *
 * @param depreciationMethod 折舊方法代號（可為 null／空白，視為直線法；未知代號拒絕）
 */
public void registerAsset(String assetCode, String name, String assetAccountCode,
long costMinor, long salvageMinor, int usefulLifeMonths,
String accumulatedDepreciationCode, String depreciationExpenseCode,
String startDate, String depreciationMethod) {
registerAsset(assetCode, name, assetAccountCode, costMinor, salvageMinor,
usefulLifeMonths, accumulatedDepreciationCode, depreciationExpenseCode,
startDate, depreciationMethod, null);
}

/**
 * 登記一筆固定資產（含折舊方法與用量型預估總量，v10）。
 *
 * @param estimatedTotal 用量型方法預估總產量／總工時（持久化至主檔
 *                       estimated_total_units／estimated_total_hours）；
 *                       非用量型方法不得設定（傳入非 null 時拒絕），
 *                       用量型可為 null（尚未設定，提列前須補齊）
 */
public void registerAsset(String assetCode, String name, String assetAccountCode,
long costMinor, long salvageMinor, int usefulLifeMonths,
String accumulatedDepreciationCode, String depreciationExpenseCode,
String startDate, String depreciationMethod, Long estimatedTotal) {
try (Connection conn = DbManager.get()) {
registerAsset(conn, assetCode, name, assetAccountCode, costMinor, salvageMinor,
usefulLifeMonths, accumulatedDepreciationCode, depreciationExpenseCode,
startDate, depreciationMethod, estimatedTotal);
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
registerAsset(conn, assetCode, name, assetAccountCode, costMinor, salvageMinor,
usefulLifeMonths, accumulatedDepreciationCode, depreciationExpenseCode,
startDate, FixedAsset.DepreciationMethod.STRAIGHT_LINE.name());
}

/**
 * {@link #registerAsset(String, String, String, long, long, int, String, String, String, String)}
 * 的共用 Connection 版本（含折舊方法，v9）。
 */
public void registerAsset(Connection conn, String assetCode, String name, String assetAccountCode,
long costMinor, long salvageMinor, int usefulLifeMonths,
String accumulatedDepreciationCode, String depreciationExpenseCode,
String startDate, String depreciationMethod) {
registerAsset(conn, assetCode, name, assetAccountCode, costMinor, salvageMinor,
usefulLifeMonths, accumulatedDepreciationCode, depreciationExpenseCode,
startDate, depreciationMethod, null);
}

/**
 * 共用 Connection 版本（含折舊方法與用量型預估總量，v10）：預估總量依
 * 方法寫入 estimated_total_units（生產數量法）或 estimated_total_hours
 * （工作時間法）；非用量型傳入預估總量時拒絕。
 */
public void registerAsset(Connection conn, String assetCode, String name, String assetAccountCode,
long costMinor, long salvageMinor, int usefulLifeMonths,
String accumulatedDepreciationCode, String depreciationExpenseCode,
String startDate, String depreciationMethod, Long estimatedTotal) {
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
FixedAsset.DepreciationMethod method =
FixedAsset.DepreciationMethod.fromCode(depreciationMethod);
if (estimatedTotal != null) {
if (estimatedTotal <= 0) {
throw new BusinessException("預估總量必須大於零: " + estimatedTotal);
}
if (!method.isUsageBased()) {
throw new BusinessException("資產採" + method.chineseName()
+ "，非用量型方法不得設定預估總量");
}
}
requireAccount(conn, assetAccountCode, "資產科目");
requireAccount(conn, accumulatedDepreciationCode, "累計折舊科目");
requireAccount(conn, depreciationExpenseCode, "折舊費用科目");
try {
ensureFixedAssetTable(conn);
try (PreparedStatement ps = conn.prepareStatement(
"INSERT INTO fixed_assets (asset_code, name, asset_account_code, cost_minor, "
+ "salvage_value_minor, useful_life_months, accumulated_depreciation_account_code, "
+ "depreciation_expense_account_code, start_date, status, depreciation_method, "
+ "estimated_total_units, estimated_total_hours) "
+ "VALUES (?,?,?,?,?,?,?,?,?, 'ACTIVE', ?, ?, ?)")) {
ps.setString(1, assetCode.trim());
ps.setString(2, name == null? assetCode.trim(): name.trim());
ps.setString(3, assetAccountCode.trim());
ps.setLong(4, costMinor);
ps.setLong(5, salvageMinor);
ps.setInt(6, usefulLifeMonths);
ps.setString(7, accumulatedDepreciationCode.trim());
ps.setString(8, depreciationExpenseCode.trim());
ps.setString(9, requireDate(startDate));
ps.setString(10, method.name());
Long totalUnits = method == FixedAsset.DepreciationMethod.UNITS_OF_PRODUCTION
? estimatedTotal : null;
Long totalHours = method == FixedAsset.DepreciationMethod.WORKING_HOURS
? estimatedTotal : null;
if (totalUnits == null) {
ps.setNull(11, java.sql.Types.INTEGER);
} else {
ps.setLong(11, totalUnits);
}
if (totalHours == null) {
ps.setNull(12, java.sql.Types.INTEGER);
} else {
ps.setLong(12, totalHours);
}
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
return createDepreciationForAssetDraft(voucherDate, maker, assetCode, null, null);
}

/**
 * 依資產登記簿提列該資產當月折舊草稿（依登記方法，v9；用量型 v10 補完）。
 *
 * <p>方法解析：以草稿日期當日生效的方法為準（依 depreciation_method_history；
 * 未變更過者為登記方法）。按量法（生產數量法／工作時間法）的本期用量與
 * 預計總量解析順序：呼叫端參數優先，其次當月用量歷史
 * （depreciation_usage_history）／主檔預估總量
 * （estimated_total_units／estimated_total_hours）；皆無時明確報錯，
 * 不靜默用直線法代替。參數用量與已登錄用量不一致、或參數預計總量與
 * 主檔現行估計不一致時拒絕（總量變更須經
 * {@code FixedAssetService.changeEstimatedTotal} 做 true-up，不得於提列時
 * 默默改估計）；主檔尚無預估總量而參數提供整數總量時寫入主檔
 * （v9 以前資產首次提列即補齊）。提列成功時於同一交易寫入／補連結
 * 當月用量歷史（登錄者為制單人），草稿建立失敗則整體回滾、不留用量列。
 * 摘要標明方法中文名稱，但保留「（資產編號：&lt;code&gt;） 每月 」格式，
 * 故已提列累計查詢與重複提列防護的分隔標籤比對不受影響。
 * 重複提列防護以（資產，月份）為鍵、與方法無關。</p>
 */
public Voucher createDepreciationForAssetDraft(String voucherDate, String maker, String assetCode,
                                              BigDecimal usage, BigDecimal estimatedTotal) {
if (assetCode == null || assetCode.isBlank()) {
throw new BusinessException("資產編號不可為空");
}
String date = requireDate(voucherDate);
String code = assetCode.trim();
try (Connection conn = DbManager.get()) {
boolean originAutoCommit = conn.getAutoCommit();
conn.setAutoCommit(false);
try {
ensureFixedAssetTable(conn);
long costMinor;
long salvageMinor;
int usefulLifeMonths;
String accDepCode;
String depExpCode;
String methodCode;
String startDate;
Long totalUnits;
Long totalHours;
try (PreparedStatement ps = conn.prepareStatement(
"SELECT cost_minor, salvage_value_minor, useful_life_months, "
+ "accumulated_depreciation_account_code, "
+ "depreciation_expense_account_code, depreciation_method, start_date, "
+ "estimated_total_units, estimated_total_hours "
+ "FROM fixed_assets "
+ "WHERE asset_code =? AND status = 'ACTIVE'")) {
ps.setString(1, code);
try (ResultSet rs = ps.executeQuery()) {
if (!rs.next()) {
throw new BusinessException("固定資產登記簿無此資產編號（或已停用）: " + code);
}
costMinor = rs.getLong("cost_minor");
salvageMinor = rs.getLong("salvage_value_minor");
usefulLifeMonths = rs.getInt("useful_life_months");
accDepCode = rs.getString("accumulated_depreciation_account_code");
depExpCode = rs.getString("depreciation_expense_account_code");
methodCode = rs.getString("depreciation_method");
startDate = rs.getString("start_date");
totalUnits = rs.getLong("estimated_total_units");
if (rs.wasNull()) {
totalUnits = null;
}
totalHours = rs.getLong("estimated_total_hours");
if (rs.wasNull()) {
totalHours = null;
}
}
}
// 重複提列防線（草稿建立時點；過帳時點另由 VoucherService.post 委派
// assertNoDuplicateMonthlyDepreciation 把關，補上「先建兩張草稿再逐張過帳」的缺口）。
// 僅登記簿路徑受限：通用調整路徑 createDepreciationDraft（未登記資產，
// 例如測試 B02 的 FA-CAP）不在此攔截，其上限仍由提足檢查控管。
String month = date.substring(0, 7);
if (hasPostedMonthlyDepreciation(conn, code, month)) {
throw new BusinessException(duplicateMonthlyDepreciationMessage(code, month),
BusinessException.ReasonCode.DEPRECIATION_ALREADY_POSTED_THIS_MONTH);
}
FixedAsset.DepreciationMethod registered =
FixedAsset.DepreciationMethod.fromCode(methodCode);
List<DepreciationMethodChange> history =
loadDepreciationMethodHistory(conn, code);
FixedAsset.DepreciationMethod effective = resolveMethodAt(history, registered, date);

BigDecimal effectiveUsage = usage;
BigDecimal effectiveTotal = estimatedTotal;
DepreciationUsage existingUsage = null;
Long persistedTotal = null;
if (effective.isUsageBased()) {
existingUsage = findDepreciationUsage(conn, code, month);
persistedTotal = effective == FixedAsset.DepreciationMethod.UNITS_OF_PRODUCTION
? totalUnits : totalHours;
String unitName = effective == FixedAsset.DepreciationMethod.UNITS_OF_PRODUCTION
? "產量" : "工時";
if (usage != null && existingUsage != null
&& usage.compareTo(existingUsage.usage()) != 0) {
throw new BusinessException("資產 " + code + " 在 " + month + " 已登錄本期"
+ unitName + " " + existingUsage.usage().stripTrailingZeros().toPlainString()
+ "，與提列參數 " + usage.stripTrailingZeros().toPlainString()
+ " 不一致；如需更正已登錄用量，請由 CHECKER 以用量作廢更正（作廢重登）處理");
}
if (effectiveUsage == null && existingUsage != null) {
effectiveUsage = existingUsage.usage();
}
if (estimatedTotal != null && persistedTotal != null
&& estimatedTotal.compareTo(BigDecimal.valueOf(persistedTotal)) != 0) {
throw new BusinessException("資產 " + code + " 主檔預計總" + unitName + "為 "
+ persistedTotal + "，與提列參數 "
+ estimatedTotal.stripTrailingZeros().toPlainString()
+ " 不一致；變更預估總量須先經預估總量變更（true-up），不得於提列時默默改估計");
}
if (effectiveTotal == null && persistedTotal != null) {
effectiveTotal = BigDecimal.valueOf(persistedTotal);
}
if (effectiveTotal == null && existingUsage != null) {
effectiveTotal = existingUsage.estimatedTotal();
}
}
Voucher draft = createDepreciationDraft(conn, date, maker, code,
costMinor, salvageMinor, usefulLifeMonths, accDepCode, depExpCode,
startDate, effective, effectiveUsage, effectiveTotal);
if (effective.isUsageBased()) {
// 主檔尚無預估總量而本次提供整數總量：寫入主檔持久化（小數總量僅存
// 用量歷史快照，主檔欄位為整數，見類別／文件說明）。
if (persistedTotal == null && effectiveTotal != null
&& effectiveTotal.stripTrailingZeros().scale() <= 0) {
String column = effective == FixedAsset.DepreciationMethod.UNITS_OF_PRODUCTION
? "estimated_total_units" : "estimated_total_hours";
try (PreparedStatement ps = conn.prepareStatement(
"UPDATE fixed_assets SET " + column + " =? WHERE asset_code =?")) {
ps.setLong(1, effectiveTotal.longValueExact());
ps.setString(2, code);
ps.executeUpdate();
}
}
if (existingUsage == null) {
recordDepreciationUsage(conn, code, month, effectiveUsage,
effectiveTotal, draft.id(), maker);
} else if (existingUsage.voucherId() == null) {
linkDepreciationUsageVoucher(conn, code, month, draft.id());
}
}
conn.commit();
return draft;
} catch (Exception e) {
conn.rollback();
if (e instanceof BusinessException be) {
throw be;
}
throw new BusinessException("建立折舊草稿失敗: " + e.getMessage(), e);
} finally {
conn.setAutoCommit(originAutoCommit);
}
} catch (SQLException e) {
throw new BusinessException("查詢固定資產登記簿失敗: " + e.getMessage(), e);
}
}

/** 建表（若不存在）：與 MIGRATION-v6-optimization.sql／schema.sql 相同定義，冪等。
* 既有表不因 CREATE TABLE IF NOT EXISTS 而改變，故再以 safeAddColumn
* 逐一補上 v5／v6／v9／v10 新增欄位（disposal_date／disposal_proceeds_minor／
* retired_date／disposal_voucher_id／salvage_value_minor／depreciation_method／
* estimated_total_units／estimated_total_hours），並確保 v10 用量歷史表存在。注意：status CHECK 擴充與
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
+ "depreciation_method TEXT NOT NULL DEFAULT 'STRAIGHT_LINE', "
+ "estimated_total_units INTEGER CHECK (estimated_total_units IS NULL OR estimated_total_units > 0), "
+ "estimated_total_hours INTEGER CHECK (estimated_total_hours IS NULL OR estimated_total_hours > 0), "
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
safeAddColumn(conn, "fixed_assets", "depreciation_method", "TEXT NOT NULL DEFAULT 'STRAIGHT_LINE'");
safeAddColumn(conn, "fixed_assets", "estimated_total_units",
"INTEGER CHECK (estimated_total_units IS NULL OR estimated_total_units > 0)");
safeAddColumn(conn, "fixed_assets", "estimated_total_hours",
"INTEGER CHECK (estimated_total_hours IS NULL OR estimated_total_hours > 0)");
ensureDepreciationUsageHistoryTable(conn);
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
