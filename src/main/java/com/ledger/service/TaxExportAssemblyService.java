package com.ledger.service;

import com.ledger.config.DbManager;
import com.ledger.exception.BusinessException;
import com.ledger.service.TaxExportService.CitExportData;
import com.ledger.service.TaxExportService.Vat401Data;
import com.ledger.service.TaxExportService.WithholdingRow;
import com.ledger.util.MoneyUtil;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 稅務匯出資料自動組裝（C1）：由已過帳傳票唯讀彙總，組裝
 * {@link TaxExportService} 的 401／營所稅結算資料。
 *
 * <p><b>定位不可退化：</b>組裝結果僅供內部試算與產生供外部官方申報系統
 * 使用的資料檔（{@code INTERNAL_ESTIMATE_ONLY}）；自訂 CSV／固定格式
 * 未對照財政部現行格式，401 申報書檔 TET_U（S 批，
 * {@link Vat401TetUExportService}）格式已對照作業要點附件六
 * （2024-04-12 版），仍非申報本身、不宣稱可直接申報。金額皆以「分」（minor units）
 * 計，彙總只計 {@code POSTED} 傳票，草稿／作廢不計；年結結轉傳票
 * （YEAR_END_CLOSE／YEAR_END_REVERSE）排除，避免結轉分錄沖銷損益彙總。</p>
 *
 * <p>401 欄位對應（雙月期：期別 1＝1–2 月 … 6＝11–12 月）：</p>
 * <ul>
 *   <li>銷售額：期間內營業收入科目（代碼 41／42 開頭，如 4101 銷貨收入、
 *       4102 勞務收入、4201 其他營業收入）貸方淨額；處分資產利益等
 *       非營業收入（72 開頭）不計入銷售額。</li>
 *   <li>銷項稅額：期間內 2126 銷項稅額貸方淨額。</li>
 *   <li>可扣抵進項稅額：期間內 1142 進項稅額借方淨額。不可扣抵進項
 *       依既有規則併入成本／費用、不得入 1142（見
 *       docs/tax-and-regulation-note.md §1.3），故 1142 全額視為可扣抵。</li>
 *   <li>上期留抵稅額：期初以前累計（1142＋1143 借方淨額 − 2126 貸方
 *       淨額）之正數部分。未做結轉時即前期進項超過銷項之累計留抵；
 *       已結轉至 1143 或已結轉應付營業稅（2127）者，結轉分錄使累計
 *       自然歸零／轉入 1143，公式仍成立。</li>
 *   <li>本期應納／留抵：銷項 − 可扣抵進項 − 上期留抵，經
 *       {@link TaiwanTaxComplianceService#calculatePeriodVatPayable} 試算。</li>
 * </ul>
 *
 * <p>結轉偵測（G2）：期間內已做營業稅結轉分錄（借 2126／貸 1142、
 * 借 1143／貸 1142、借 2126／貸 2127 等結轉型傳票，淨額扣除紅字沖銷後
 * 仍大於 0）時，結轉已反映於期間淨額、組裝數字將偏低，故拒絕組裝並
 * 明確提示（應於結轉前匯出或先沖銷結轉），不靜默給偏低數字。
 * 期間淨額為負（沖銷大於原額等）時亦拒絕組裝並提示核對，不靜默截斷為 0。</p>
 *
 * <p>結轉拆分彙總偵測（N4）：結轉拆成多張、每張都不含完整組合時逐張
 * 偵測不到，故另以期間彙總判斷——期間內已過帳分錄中結轉方向變動
 * （2126 借方、1142 貸方、2127 貸方；正常銷貨／進貨／繳納應付營業稅
 * 為反方向：2126 貸方、1142 借方、2127 借方）出現兩項以上，且逐張
 * 偵測未觸發拒絕、亦非逐張偵測到結轉但已被紅字沖銷淨額歸零者，
 * 視為疑似已結轉拆分登打，組裝結果附警告（{@code Vat401Data.warnings}，
 * 含三科目結轉方向變動與期間淨額）提示人工核對，<b>不直接拒絕</b>
 * （避免正常分錄誤判阻擋）；UI 匯出摘要與匯出檔定位文字同步提示。
 * 誤判面：同期間同時有銷貨退回（借 2126）與進貨退回（貸 1142）、或
 * 更正分錄與應付營業稅提列並存者會附警告，人工核對確認非結轉即可
 * 照常使用組裝數字。漏判面：結轉僅一腿落在期間內（其餘腿在期間外
 * 或經其他科目且方向不屬上述三項）、或結轉方向變動僅一項者偵測
 * 不到，仍須人工核對；1143 留抵結轉腿不在彙總三科目內，僅靠
 * 2126／1142 兩腿判斷。</p>
 *
 * <p>扣繳多筆（L3）：所得人資料帳上無來源，維持人工輸入，改為多筆
 * 清單組裝（{@link #assembleWithholding(String, String, String)}：
 * 文字區逐行、{@code |} 分隔六欄），逐行解析、逐筆驗證，任一行／
 * 一筆不合法整批拒絕並指出第幾行／第幾筆；所得類別白名單（M2，
 * 系統設計、非法規列舉）由共同驗證路徑
 * {@link TaxExportService#validateWithholdingRows} 強制；匯出與總額核對見
 * {@link TaxExportService}。格式自訂、{@code INTERNAL_ESTIMATE_ONLY}，
 * 不發明財政部格式。</p>
 *
 * <p>統一編號（N1）：帳上設定存 system_meta {@code company_tax_id}
 * （CHECKER 於系統設定維護並寫審計，見 VoucherService），UI 預填至
 * 稅務匯出欄位且可修改；未設定維持人工輸入，不發明統編值。組裝共同
 * 路徑（401／營所稅／扣繳表頭）驗 8 碼格式＋檢查碼，未通過逐項拒絕
 * 並指出是哪一個統編。</p>
 *
 * <p>營所稅結算欄位對應：帳面淨利＝課稅年度內 REVENUE 貸方淨額 −
 * EXPENSE 借方淨額（排除年結結轉）；不可扣抵費用／免稅所得／虧損扣抵
 * 為帳外調整項，帳上無來源，由呼叫端（UI）人工輸入。課稅所得額＝
 * max(0, 帳面淨利＋不可扣抵 − 免稅 − 虧損扣抵)，應納稅額與適用稅率
 * 經 {@link TaiwanTaxComplianceService}／{@link TaxRateVersionService}
 * 依課稅年度試算（含起徵額與半數上限）。帳面虧損時現行自訂格式
 * （金額不可為負）無法表達，拒絕組裝並提示。</p>
 */
public class TaxExportAssemblyService {

    private static final Pattern GUI_PATTERN = Pattern.compile("^\\d{8}$");
    private static final String POSTED_FILTER =
            "v.status = 'POSTED' "
            + "AND (v.voucher_type IS NULL OR v.voucher_type NOT IN ('YEAR_END_CLOSE', 'YEAR_END_REVERSE')) ";

    private final TaiwanTaxComplianceService complianceService;
    private final TaxRateVersionService rateVersionService;

    public TaxExportAssemblyService() {
        this(new TaiwanTaxComplianceService(), new TaxRateVersionService());
    }

    public TaxExportAssemblyService(TaiwanTaxComplianceService complianceService,
                                    TaxRateVersionService rateVersionService) {
        this.complianceService = complianceService;
        this.rateVersionService = rateVersionService;
    }

    /** 雙月期起始日（含）：期別 1＝1/1、2＝3/1 … 6＝11/1。 */
    public static LocalDate biMonthlyPeriodStart(int rocYear, int biMonthlyPeriod) {
        requireRocYearPeriod(rocYear, biMonthlyPeriod);
        return LocalDate.of(rocYear + 1911, (biMonthlyPeriod - 1) * 2 + 1, 1);
    }

    /** 雙月期結束日（不含）：次一雙月期起始日。 */
    public static LocalDate biMonthlyPeriodEndExclusive(int rocYear, int biMonthlyPeriod) {
        return biMonthlyPeriodStart(rocYear, biMonthlyPeriod).plusMonths(2);
    }

    /**
     * 組裝一期 401 資料（唯讀彙總已過帳傳票）。
     *
     * @param gui             營業人統一編號（8 碼數字且檢查碼須通過；UI 預填 system_meta company_tax_id，可修改，未設定時人工輸入）
     * @param companyName     營業人名稱（UI 預填 system_meta company_name，可修改）
     * @param rocYear         申報民國年
     * @param biMonthlyPeriod 申報期別（雙月，1–6）
     */
    public Vat401Data assembleVat401(String gui, String companyName, int rocYear, int biMonthlyPeriod) {
        requireGuiAndName(gui, companyName, "營業人");
        LocalDate start = biMonthlyPeriodStart(rocYear, biMonthlyPeriod);
        LocalDate end = biMonthlyPeriodEndExclusive(rocYear, biMonthlyPeriod);
        try (Connection conn = DbManager.get()) {
            SettlementCheck settlement = checkVatSettlementInPeriod(conn, start, end);
            long sales = netCredit(conn,
                    "a.type = 'REVENUE' AND (a.code LIKE '41%' OR a.code LIKE '42%')", start, end);
            long outputVat = netCredit(conn, "a.code = '2126'", start, end);
            long inputVat = -netCredit(conn, "a.code = '1142'", start, end);
            // 上期留抵：期初以前累計 (1142+1143 借方淨額 − 2126 貸方淨額) 正數部分
            long priorInputCredit = -netCredit(conn, "a.code IN ('1142', '1143')", null, start);
            long priorOutput = netCredit(conn, "a.code = '2126'", null, start);
            long priorCredit = Math.max(0L, priorInputCredit - priorOutput);

            requireNonNegative(sales, "銷售額（41／42 營業收入貸方淨額）");
            requireNonNegative(outputVat, "銷項稅額（2126 貸方淨額）");
            requireNonNegative(inputVat, "可扣抵進項稅額（1142 借方淨額）");

            var period = complianceService.calculatePeriodVatPayable(outputVat, inputVat, priorCredit);
            // N4：逐張偵測未拒絕時，再做期間彙總拆分偵測，疑似者附警告不拒絕
            List<String> warnings = splitSettlementWarning(conn, start, end, settlement)
                    .map(List::of).orElse(List.of());
            return new Vat401Data(gui.trim(), companyName.trim(), rocYear, biMonthlyPeriod,
                    sales, outputVat, inputVat, priorCredit,
                    period.taxPayableMinor(), period.nextCarryforwardCreditMinor(), warnings);
        } catch (SQLException e) {
            throw new BusinessException("組裝 401 資料失敗: " + e.getMessage(), e);
        }
    }

    /**
     * 組裝一年度營所稅結算資料（帳面淨利唯讀彙總，調整項人工輸入）。
     *
     * @param gui                        營利事業統一編號（8 碼數字且檢查碼須通過；UI 預填 company_tax_id，可修改）
     * @param companyName                營利事業名稱
     * @param taxYear                    課稅年度（西元）
     * @param nonDeductibleExpenseMinor  加：不可扣抵費用（分，人工輸入，≥0）
     * @param taxExemptIncomeMinor       減：免稅所得（分，人工輸入，≥0）
     * @param lossCarryforwardAppliedMinor 減：虧損扣抵（分，人工輸入，≥0）
     */
    public CitExportData assembleCit(String gui, String companyName, int taxYear,
                                     long nonDeductibleExpenseMinor, long taxExemptIncomeMinor,
                                     long lossCarryforwardAppliedMinor) {
        requireGuiAndName(gui, companyName, "營利事業");
        if (taxYear < 1980 || taxYear > 2100) {
            throw new BusinessException("課稅年度無效: " + taxYear);
        }
        if (nonDeductibleExpenseMinor < 0 || taxExemptIncomeMinor < 0
                || lossCarryforwardAppliedMinor < 0) {
            throw new BusinessException("營所稅調整項金額不可為負（不可扣抵費用／免稅所得／虧損扣抵）");
        }
        LocalDate start = LocalDate.of(taxYear, 1, 1);
        LocalDate end = start.plusYears(1);
        try (Connection conn = DbManager.get()) {
            long revenue = netCredit(conn, "a.type = 'REVENUE'", start, end);
            long expense = -netCredit(conn, "a.type = 'EXPENSE'", start, end);
            long bookNetIncome = revenue - expense;
            if (bookNetIncome < 0) {
                throw new BusinessException("課稅年度 " + taxYear + " 帳面淨利為負（虧損 "
                        + (-bookNetIncome) + " 分），現行自訂匯出格式金額不可為負，無法組裝；"
                        + "請人工核對（INTERNAL_ESTIMATE_ONLY）");
            }
            long adjusted = bookNetIncome + nonDeductibleExpenseMinor - taxExemptIncomeMinor;
            long taxable = adjusted > 0
                    ? Math.max(0L, adjusted - lossCarryforwardAppliedMinor) : 0L;
            var cit = complianceService.calculateCorporateIncomeTax(taxable, taxYear);
            BigDecimal rate = rateVersionService.citRate(taxYear);
            return new CitExportData(gui.trim(), companyName.trim(), taxYear,
                    bookNetIncome, nonDeductibleExpenseMinor, taxExemptIncomeMinor,
                    lossCarryforwardAppliedMinor, taxable, rate, cit.taxPayableMinor());
        } catch (SQLException e) {
            throw new BusinessException("組裝營所稅結算資料失敗: " + e.getMessage(), e);
        }
    }

    /**
     * 組裝營所稅官方媒體檔案（.001）帳上資料（U 批 010／030；
     * V 批加入 040 成本明細、05B 製造費用、05A 其他費用明細、
     * 110 財產目錄與前年度稅後淨利），科目對映為系統設計
     * （文件揭露，見 docs/tax-and-regulation-note.md §2.7）。
     *
     * <p>V 批對映：5101 銷貨成本＋5102 存貨跌價損失＋6101 直接材料
     * →040 第 8500 欄其他營業成本（存貨進銷拆分帳上無來源，人工以
     * {@code 成本.<代號>} 重分類）、6102 直接人工→040 第 1808 欄、
     * 6103 製造費用→040 第 1909 欄且→05B 第 0090 欄其他製造費用、
     * 6201 勞務成本→040 第 6000 欄；5301 雜項支出、5209 所得稅
     * 費用→05A 明細（合計＝010 第 32 欄）。05C 研究發展費帳上無
     * 專屬科目，帳載為 0（調整欄人工明細，勾稽 010 第 29 欄）。
     * 前年度稅後淨利＝前年度收入－費用（5209 所得稅費用已含於
     * 費用），供 151 第 07 欄／160 項次 1 預設。前年度無任何
     * 已過帳損益傳票時回傳 null（未知，人工填列）。110 財產目錄
     * 自 fixed_assets 登記簿組裝（年度末仍持有者；累計折舊為理論
     * 試算 {@link FixedAssetService#computeBookValue}，本期提列＝
     * 年度末累計－前年度末累計；分類預設 10 其他固定資產、數量
     * 1、單位「式」、地址空白待人工補充鍵覆寫，耐用年數為
     * 耐用月數無條件進位至年）。</p>
     *
     * <p>與 {@link #assembleCit} 同一組裝輸入（統編／名稱／年度／三項
     * 調整），帳面淨利、課稅所得、應納稅額口徑一致，惟官方格式可
     * 表達負數，帳面虧損不拒絕組裝。010 彙總年度內已過帳傳票
     * （排除年結結轉）；030 彙總至年度末累計已過帳傳票（含年結
     * 結轉，3440 本期損益＝3302 餘額＋累計損益淨額，未結轉年度
     * 亦平衡）。未對映科目（使用者自建科目等）有非零金額／餘額時
     * 整批拒絕並列出科目代碼，不靜默歸入其他欄。</p>
     */
    public CitOfficialExportService.BookData assembleCitOfficialBook(
            String gui, String companyName, int taxYear,
            long nonDeductibleExpenseMinor, long taxExemptIncomeMinor,
            long lossCarryforwardAppliedMinor) {
        requireGuiAndName(gui, companyName, "營利事業");
        if (taxYear < 1980 || taxYear > 2100) {
            throw new BusinessException("課稅年度無效: " + taxYear);
        }
        if (nonDeductibleExpenseMinor < 0 || taxExemptIncomeMinor < 0
                || lossCarryforwardAppliedMinor < 0) {
            throw new BusinessException("營所稅調整項金額不可為負（不可扣抵費用／免稅所得／虧損扣抵）");
        }
        LocalDate start = LocalDate.of(taxYear, 1, 1);
        LocalDate end = start.plusYears(1);
        try (Connection conn = DbManager.get()) {
            long revenue = netCredit(conn, "a.type = 'REVENUE'", start, end);
            long expense = -netCredit(conn, "a.type = 'EXPENSE'", start, end);
            long bookNetIncome = revenue - expense;
            long taxable = Math.max(0L, bookNetIncome + nonDeductibleExpenseMinor
                    - taxExemptIncomeMinor - lossCarryforwardAppliedMinor);
            var cit = complianceService.calculateCorporateIncomeTax(taxable, taxYear);

            // 010 明細欄：科目代碼 → 損益欄號（系統設計對映）
            java.util.Map<String, Integer> incomeMap = java.util.Map.ofEntries(
                    java.util.Map.entry("4101", 1), java.util.Map.entry("4102", 1),
                    java.util.Map.entry("4201", 1),
                    java.util.Map.entry("5101", 5), java.util.Map.entry("5102", 5),
                    java.util.Map.entry("6101", 5), java.util.Map.entry("6102", 5),
                    java.util.Map.entry("6103", 5), java.util.Map.entry("6201", 5),
                    java.util.Map.entry("5201", 10), java.util.Map.entry("5202", 11),
                    java.util.Map.entry("5206", 12), java.util.Map.entry("5205", 13),
                    java.util.Map.entry("5204", 15), java.util.Map.entry("5203", 18),
                    java.util.Map.entry("5207", 22), java.util.Map.entry("5210", 23),
                    java.util.Map.entry("5208", 24), java.util.Map.entry("5211", 25),
                    java.util.Map.entry("5301", 32), java.util.Map.entry("5209", 32),
                    java.util.Map.entry("7201", 40), java.util.Map.entry("7202", 48));
            java.util.Map<Integer, Long> incomeBook = new java.util.LinkedHashMap<>();
            java.util.Map<String, Long> costBook = new java.util.LinkedHashMap<>();
            java.util.Map<String, Long> manufacturingBook = new java.util.LinkedHashMap<>();
            List<CitOfficialExportService.OtherExpenseItem> otherExpenses =
                    new ArrayList<>();
            List<String> unmappedIncome = new ArrayList<>();
            for (var row : accountNetCredit(conn,
                    "a.type IN ('REVENUE', 'EXPENSE')", start, end, true)) {
                Integer item = incomeMap.get(row.code());
                if (item == null) {
                    if (row.netCreditMinor() != 0) {
                        unmappedIncome.add(row.code());
                    }
                    continue;
                }
                // 收入欄貸方淨額為正、費用欄借方淨額為正
                long amount = item == 1 || item == 40
                        ? row.netCreditMinor() : -row.netCreditMinor();
                incomeBook.merge(item, amount, Long::sum);
                // V 批明細對映（040／05B／05A；合計勾稽 010 第 05／32 欄）
                switch (row.code()) {
                    case "5101", "5102", "6101" -> costBook.merge("8500", amount, Long::sum);
                    case "6102" -> costBook.merge("1808", amount, Long::sum);
                    case "6103" -> {
                        costBook.merge("1909", amount, Long::sum);
                        manufacturingBook.merge("0090", amount, Long::sum);
                    }
                    case "6201" -> costBook.merge("6000", amount, Long::sum);
                    case "5301" -> otherExpenses.add(
                            new CitOfficialExportService.OtherExpenseItem("雜項支出", amount));
                    case "5209" -> otherExpenses.add(
                            new CitOfficialExportService.OtherExpenseItem("所得稅費用", amount));
                    default -> { }
                }
                if ("5209".equals(row.code())) {
                    // 所得稅費用另記第 122 欄備忘（單一金額欄）
                    incomeBook.merge(122, amount, Long::sum);
                }
            }
            if (!unmappedIncome.isEmpty()) {
                throw new BusinessException("損益科目 " + String.join("、", unmappedIncome)
                        + " 未對映官方損益欄號且年度金額非零，拒絕組裝營所稅官方格式"
                        + "（INTERNAL_ESTIMATE_ONLY）");
            }

            // 030 明細項目：科目代碼 → 資產負債項目代號（系統設計對映）
            java.util.Map<String, String> balanceMap = java.util.Map.ofEntries(
                    java.util.Map.entry("1101", "1111"), java.util.Map.entry("1103", "1111"),
                    java.util.Map.entry("1102", "1112"), java.util.Map.entry("1104", "1113"),
                    java.util.Map.entry("1125", "1125"), java.util.Map.entry("1122", "1123"),
                    java.util.Map.entry("1123", "1124"), java.util.Map.entry("1141", "1141"),
                    java.util.Map.entry("1144", "1141"), java.util.Map.entry("1145", "1141"),
                    java.util.Map.entry("1142", "1144"), java.util.Map.entry("1143", "1145"),
                    java.util.Map.entry("1146", "1191"), java.util.Map.entry("1201", "1138"),
                    java.util.Map.entry("1202", "1137"), java.util.Map.entry("1401", "1491"),
                    java.util.Map.entry("1511", "1492"), java.util.Map.entry("1512", "1492"),
                    java.util.Map.entry("1701", "1510"), java.util.Map.entry("1711", "1511"),
                    java.util.Map.entry("2101", "2119"), java.util.Map.entry("2121", "2120"),
                    java.util.Map.entry("2122", "2121"), java.util.Map.entry("2123", "2135"),
                    java.util.Map.entry("2124", "2131"), java.util.Map.entry("2129", "2131"),
                    java.util.Map.entry("2125", "2132"), java.util.Map.entry("2127", "2132"),
                    java.util.Map.entry("2128", "2132"), java.util.Map.entry("2126", "2134"),
                    java.util.Map.entry("2130", "2138"), java.util.Map.entry("2135", "2126"),
                    java.util.Map.entry("2201", "2220"), java.util.Map.entry("3101", "3110"),
                    java.util.Map.entry("3201", "3300"), java.util.Map.entry("3301", "3432"),
                    java.util.Map.entry("3401", "3507"), java.util.Map.entry("3402", "3503"),
                    java.util.Map.entry("3403", "3505"));
            java.util.Map<String, Long> balance = new java.util.LinkedHashMap<>();
            List<String> unmappedBalance = new ArrayList<>();
            long currentProfitMinor = 0L;
            for (var row : accountNetCredit(conn,
                    "a.type IN ('ASSET', 'LIABILITY', 'EQUITY')", null, end, false)) {
                if ("3302".equals(row.code())) {
                    currentProfitMinor += row.netCreditMinor();
                    continue;
                }
                String item = balanceMap.get(row.code());
                if (item == null) {
                    // 統制科目（is_leaf=0）不得記帳，餘額應為零；非零者拒絕
                    if (row.netCreditMinor() != 0) {
                        unmappedBalance.add(row.code());
                    }
                    continue;
                }
                // 呈現方向：資產借方為正、抵減／負債／權益貸方為正。
                // 以科目正常方向判斷：ASSET 且非抵減科目（1123/1202/1511/
                // 1512/1711 為貸方正常）借方為正，其餘貸方為正。
                boolean debitPresented = "ASSET".equals(row.type())
                        && !java.util.Set.of("1123", "1202", "1511", "1512", "1711")
                                .contains(row.code());
                long amount = debitPresented ? -row.netCreditMinor() : row.netCreditMinor();
                balance.merge(item, amount, Long::sum);
            }
            if (!unmappedBalance.isEmpty()) {
                throw new BusinessException("資產負債科目 "
                        + String.join("、", unmappedBalance)
                        + " 未對映官方資產負債項目且年度末餘額非零，拒絕組裝營所稅官方格式"
                        + "（INTERNAL_ESTIMATE_ONLY）");
            }
            // 3440 本期損益（稅後）＝3302 餘額＋累計損益淨額（含年結結轉
            // 後歸零之已結轉年度；未結轉年度損益科目餘額在此呈現）
            long cumulativeProfitMinor = netCredit(conn,
                    "a.type IN ('REVENUE', 'EXPENSE')", null, end, false);
            balance.put("3440", currentProfitMinor + cumulativeProfitMinor);

            // 前年度稅後淨利（151 第 07 欄／160 項次 1 預設）
            LocalDate priorStart = start.minusYears(1);
            long priorRevenue = netCredit(conn, "a.type = 'REVENUE'", priorStart, start);
            long priorExpense = -netCredit(conn, "a.type = 'EXPENSE'", priorStart, start);
            Long priorYearAfterTax = (priorRevenue == 0 && priorExpense == 0)
                    ? null : priorRevenue - priorExpense;

            return new CitOfficialExportService.BookData(gui.trim(), companyName.trim(),
                    taxYear, bookNetIncome, nonDeductibleExpenseMinor,
                    taxExemptIncomeMinor, lossCarryforwardAppliedMinor,
                    taxable, cit.taxPayableMinor(), incomeBook, balance,
                    costBook, manufacturingBook, otherExpenses,
                    assemblePropertyItems(conn, taxYear), priorYearAfterTax);
        } catch (SQLException e) {
            throw new BusinessException("組裝營所稅官方格式帳上資料失敗: " + e.getMessage(), e);
        }
    }

    /**
     * 110 財產目錄組裝（V 批）：fixed_assets 登記簿中年度末仍持有
     * 之資產（取得日不晚於年度末、處分／報廢日在年度末之後或未
     * 處分）。累計折舊採理論試算（靜態 computeBookValue，不讀
     * 方法變更／用量歷程，產量／工時法累計為 0，文件揭露）；
     * 本期提列＝年度末累計－前年度末累計（下限 0）。地址登記簿
     * 無此欄，留空白由人工補充鍵 {@code 財產地址.<資產編號>} 填列
     * （方式 2 時引擎必填檢查拒絕空白）。
     */
    private List<CitOfficialExportService.PropertyItem> assemblePropertyItems(
            Connection conn, int taxYear) throws SQLException {
        LocalDate yearEnd = LocalDate.of(taxYear, 12, 31);
        LocalDate priorYearEnd = yearEnd.minusYears(1);
        List<CitOfficialExportService.PropertyItem> items = new ArrayList<>();
        String sql = "SELECT asset_code, name, cost_minor, salvage_value_minor, "
                + "useful_life_months, start_date, status, disposal_date, "
                + "retired_date, depreciation_method FROM fixed_assets "
                + "ORDER BY asset_code";
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String startDate = rs.getString("start_date");
                if (startDate == null || LocalDate.parse(startDate).isAfter(yearEnd)) {
                    continue;
                }
                String disposalDate = rs.getString("disposal_date");
                String retiredDate = rs.getString("retired_date");
                if (disposalDate != null
                        && !LocalDate.parse(disposalDate).isAfter(yearEnd)) {
                    continue;
                }
                if (retiredDate != null
                        && !LocalDate.parse(retiredDate).isAfter(yearEnd)) {
                    continue;
                }
                var asset = new com.ledger.model.FixedAsset(null,
                        rs.getString("asset_code"), rs.getString("name"), null,
                        rs.getLong("cost_minor"), rs.getLong("salvage_value_minor"),
                        rs.getInt("useful_life_months"), null, null, startDate,
                        rs.getString("status"), disposalDate, null, retiredDate,
                        null, rs.getString("depreciation_method"), null, null);
                long accumulated = FixedAssetService
                        .computeBookValue(asset, yearEnd.toString())
                        .accumulatedDepreciationMinor();
                long priorAccumulated = FixedAssetService
                        .computeBookValue(asset, priorYearEnd.toString())
                        .accumulatedDepreciationMinor();
                String method = switch (asset.depreciationMethod() == null
                        ? "STRAIGHT_LINE" : asset.depreciationMethod()) {
                    case "DECLINING_BALANCE" -> "2";
                    case "SUM_OF_YEARS_DIGITS" -> "3";
                    case "UNITS_OF_PRODUCTION" -> "4";
                    case "WORKING_HOURS" -> "5";
                    default -> "1";
                };
                LocalDate acquired = LocalDate.parse(startDate);
                String acquireRoc = String.format("%03d%02d%02d",
                        acquired.getYear() - 1911, acquired.getMonthValue(),
                        acquired.getDayOfMonth());
                int usefulYears = Math.max(1,
                        (asset.usefulLifeMonths() + 11) / 12);
                items.add(new CitOfficialExportService.PropertyItem(
                        asset.assetCode(), asset.name(), "10", "", "1", "式",
                        acquireRoc, asset.costMinor(), 0L,
                        asset.salvageValueMinor(), usefulYears,
                        Math.max(0L, accumulated - priorAccumulated),
                        accumulated, method, "", 0));
            }
        }
        return items;
    }

    /** 科目彙總列（代碼、類型、貸方淨額分）。 */
    private record AccountNet(String code, String type, long netCreditMinor) {}

    /**
     * 逐科目已過帳貸方淨額彙總。excludeYearEnd 為 true 時排除年結
     * 結轉傳票（010 口徑）；false 時全計（030 累計口徑）。
     * accountPredicate 為固定字串（程式內常數）。
     */
    private List<AccountNet> accountNetCredit(Connection conn, String accountPredicate,
                                              LocalDate fromInclusive, LocalDate toExclusive,
                                              boolean excludeYearEnd) throws SQLException {
        String filter = excludeYearEnd ? POSTED_FILTER : "v.status = 'POSTED' ";
        String sql = "SELECT a.code, a.type, COALESCE(SUM(e.credit_minor - e.debit_minor), 0) "
                + "FROM voucher_entries e "
                + "JOIN vouchers v ON v.id = e.voucher_id "
                + "JOIN accounts a ON a.id = e.account_id "
                + "WHERE " + filter + "AND " + accountPredicate + " "
                + (fromInclusive != null ? "AND v.voucher_date >= ? " : "")
                + "AND v.voucher_date < ? GROUP BY a.code, a.type ORDER BY a.code";
        List<AccountNet> rows = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            int idx = 1;
            if (fromInclusive != null) {
                ps.setString(idx++, fromInclusive.toString());
            }
            ps.setString(idx, toExclusive.toString());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(new AccountNet(rs.getString(1), rs.getString(2), rs.getLong(3)));
                }
            }
        }
        return rows;
    }

    /**
     * 組裝扣繳多筆清單（L3，人工輸入逐行解析；單行即單筆，相容既有
     * 單筆輸入方式）。
     *
     * <p>每行一筆，{@code |} 分隔六欄（欄位前後空白忽略）：
     * {@code 所得人姓名|身分證字號／統編|所得類別|給付日期(yyyy-MM-dd)|給付總額(元)|扣繳稅額(元)}，
     * 例 {@code 王小明|A123456789|RENT|2026-03-01|30000|3000}。空行與
     * {@code #} 開頭說明行略過。金額經 {@link MoneyUtil#toMinor(String)}
     * 轉 minor units（分）；所得類別去除空白並轉大寫（如 rent → RENT，
     * 須在 M2 白名單內，未知類別逐筆拒絕指出筆號），其餘
     * 欄位原樣保留。扣繳單位統編／名稱為整批共用（表頭欄位）。</p>
     *
     * <p>逐行解析錯誤（欄數不符、日期／金額格式錯誤、金額空白）指出
     * 第幾行；組裝後經 {@link TaxExportService#validateWithholdingRows}
     * 逐筆驗證（必填、金額不可為負、扣繳稅額不得大於給付總額等），
     * 指出第幾筆。任一錯誤整批拒絕，不產生部分清單。</p>
     *
     * @param payerGui   扣繳單位統一編號（8 碼數字且檢查碼須通過；UI 預填 company_tax_id，可修改）
     * @param payerName  扣繳單位名稱
     * @param multiLineInput 多行文字（每行一筆，格式如上）
     */
    public List<WithholdingRow> assembleWithholding(String payerGui, String payerName,
                                                    String multiLineInput) {
        requireGuiAndName(payerGui, payerName, "扣繳單位");
        if (multiLineInput == null || multiLineInput.isBlank()) {
            throw new BusinessException("扣繳多筆輸入不可為空（每行一筆："
                    + "所得人姓名|身分證字號／統編|所得類別|給付日期(yyyy-MM-dd)|給付總額(元)|扣繳稅額(元)）");
        }
        List<WithholdingRow> rows = new ArrayList<>();
        String[] lines = multiLineInput.split("\\R", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            String prefix = "第 " + (i + 1) + " 行：";
            String[] f = line.split("\\|", -1);
            if (f.length != 6) {
                throw new BusinessException(prefix + "欄位數須為 6（所得人姓名|身分證字號／統編|所得類別|"
                        + "給付日期|給付總額|扣繳稅額），實際 " + f.length + " 欄");
            }
            for (int j = 0; j < f.length; j++) {
                f[j] = f[j].trim();
            }
            LocalDate paymentDate;
            try {
                paymentDate = LocalDate.parse(f[3]);
            } catch (DateTimeParseException e) {
                throw new BusinessException(prefix + "給付日期格式錯誤（須為 yyyy-MM-dd）: " + f[3], e);
            }
            long grossMinor = parseWithholdingMoney(f[4], prefix, "給付總額");
            long withheldMinor = parseWithholdingMoney(f[5], prefix, "扣繳稅額");
            rows.add(new WithholdingRow(payerGui.trim(), payerName.trim(),
                    f[0], f[1], f[2].toUpperCase(), paymentDate, grossMinor, withheldMinor));
        }
        if (rows.isEmpty()) {
            throw new BusinessException("扣繳多筆輸入無有效資料列（每行一筆，空行與 # 說明行不計）");
        }
        new TaxExportService().validateWithholdingRows(rows);
        return List.copyOf(rows);
    }

    /** 扣繳金額欄位解析（元 → minor units）；空白不視為 0，格式錯誤指出行號。 */
    private static long parseWithholdingMoney(String text, String prefix, String label) {
        if (text == null || text.isBlank()) {
            throw new BusinessException(prefix + label + "不可為空（元）");
        }
        try {
            return MoneyUtil.toMinor(text);
        } catch (RuntimeException e) {
            throw new BusinessException(prefix + label + "金額格式錯誤（元）: " + text, e);
        }
    }

    /**
     * 偵測期間內營業稅結轉分錄（G2）：逐張已過帳傳票檢查結轉型科目組合
     * （借 2126＋貸 1142、借 1143＋貸 1142、借 2126＋貸 2127），
     * 金額取各組合較小邊之最大值；紅字沖銷型組合（貸 2126＋借 1142 等）
     * 對沖扣減。淨結轉額大於 0 時拒絕組裝。
     *
     * <p>誤判面：同一張傳票同時含結轉型組合但實際為互不相關分錄合併登打者，
     * 會被誤判為結轉而拒絕（fail-closed，拆分傳票即可）；結轉拆成多張、
     * 每張都不含完整組合者逐張偵測不到，另由 N4 期間彙總偵測附警告
     * 提示人工核對（不拒絕）。僅偵測期間內傳票：
     * 前期結轉（期初以前）不影響本期組裝，上期留抵公式本就涵蓋。</p>
     */
    /** 逐張結轉偵測結果（淨結轉額、結轉／沖銷總額、結轉傳票編號）。 */
    private record SettlementCheck(long netSettlement, long settleGross, long reversalGross,
                                   List<String> settlementVouchers) {}

    private SettlementCheck checkVatSettlementInPeriod(Connection conn, LocalDate start, LocalDate end)
            throws SQLException {
        String sql = "SELECT v.voucher_no, a.code, "
                + "SUM(e.debit_minor) AS dr, SUM(e.credit_minor) AS cr "
                + "FROM voucher_entries e "
                + "JOIN vouchers v ON v.id = e.voucher_id "
                + "JOIN accounts a ON a.id = e.account_id "
                + "WHERE " + POSTED_FILTER
                + "AND a.code IN ('1142', '1143', '2126', '2127') "
                + "AND v.voucher_date >= ? AND v.voucher_date < ? "
                + "GROUP BY v.id, v.voucher_no, a.code ORDER BY v.id";
        java.util.Map<String, long[]> byVoucher = new java.util.LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, start.toString());
            ps.setString(2, end.toString());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long[] sums = byVoucher.computeIfAbsent(rs.getString(1), k -> new long[8]);
                    int base = switch (rs.getString(2)) {
                        case "1142" -> 0;
                        case "1143" -> 2;
                        case "2126" -> 4;
                        default -> 6; // 2127
                    };
                    sums[base] += rs.getLong("dr");
                    sums[base + 1] += rs.getLong("cr");
                }
            }
        }
        long netSettlement = 0;
        long settleGross = 0;
        long reversalGross = 0;
        java.util.List<String> settlementVouchers = new java.util.ArrayList<>();
        for (var entry : byVoucher.entrySet()) {
            long[] x = entry.getValue();
            long dr1142 = x[0], cr1142 = x[1], dr1143 = x[2], cr1143 = x[3];
            long dr2126 = x[4], cr2126 = x[5], dr2127 = x[6], cr2127 = x[7];
            long settle = Math.max(Math.min(dr2126, cr1142),
                    Math.max(Math.min(dr1143, cr1142), Math.min(dr2126, cr2127)));
            long reversal = Math.max(Math.min(cr2126, dr1142),
                    Math.max(Math.min(cr1143, dr1142), Math.min(cr2126, dr2127)));
            if (settle > 0) {
                settlementVouchers.add(entry.getKey());
            }
            settleGross += settle;
            reversalGross += reversal;
            netSettlement += settle - reversal;
        }
        if (netSettlement > 0) {
            throw new BusinessException("拒絕組裝 401：本期期間內已偵測到營業稅結轉分錄（傳票 "
                    + String.join("、", settlementVouchers) + "，結轉淨額 " + netSettlement
                    + " 分），結轉已反映於 2126／1142 期間淨額，組裝數字將偏低；"
                    + "請於結轉前匯出，或先紅字沖銷結轉分錄後再組裝（INTERNAL_ESTIMATE_ONLY）");
        }
        return new SettlementCheck(netSettlement, settleGross, reversalGross,
                List.copyOf(settlementVouchers));
    }

    /**
     * 結轉拆分期間彙總偵測（N4）：逐張偵測未觸發拒絕時，以期間內
     * 2126／1142／2127 已過帳分錄的借貸總額與淨變動判斷疑似已結轉。
     *
     * <p>判定口徑：結轉方向變動三項——2126 借方總額、1142 貸方總額、
     * 2127 貸方總額（正常銷貨為 2126 貸方、進貨為 1142 借方、繳納
     * 應付營業稅為 2127 借方，皆為反方向）——出現兩項以上（金額
     * 大於 0）即視為彙總型態成立，附警告提示人工核對，不拒絕組裝。
     * 逐張偵測已發現結轉但紅字沖銷後淨額歸零（settleGross 大於 0 且
     * netSettlement 不大於 0）者為已知結轉已沖銷，不再附警告，避免
     * 沖銷後正常組裝被噪音警告干擾。警告訊息含三科目結轉方向變動與
     * 期間淨額（2126 貸方淨額、1142 借方淨額、2127 貸方淨額，分），
     * 供人工核對。誤判／漏判面見類別說明。</p>
     */
    private java.util.Optional<String> splitSettlementWarning(
            Connection conn, LocalDate start, LocalDate end, SettlementCheck settlement)
            throws SQLException {
        if (settlement.settleGross() > 0 && settlement.netSettlement() <= 0) {
            return java.util.Optional.empty();
        }
        String sql = "SELECT a.code, SUM(e.debit_minor) AS dr, SUM(e.credit_minor) AS cr "
                + "FROM voucher_entries e "
                + "JOIN vouchers v ON v.id = e.voucher_id "
                + "JOIN accounts a ON a.id = e.account_id "
                + "WHERE " + POSTED_FILTER
                + "AND a.code IN ('1142', '2126', '2127') "
                + "AND v.voucher_date >= ? AND v.voucher_date < ? "
                + "GROUP BY a.code";
        long dr1142 = 0, cr1142 = 0, dr2126 = 0, cr2126 = 0, dr2127 = 0, cr2127 = 0;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, start.toString());
            ps.setString(2, end.toString());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    switch (rs.getString(1)) {
                        case "1142" -> { dr1142 = rs.getLong("dr"); cr1142 = rs.getLong("cr"); }
                        case "2126" -> { dr2126 = rs.getLong("dr"); cr2126 = rs.getLong("cr"); }
                        default -> { dr2127 = rs.getLong("dr"); cr2127 = rs.getLong("cr"); }
                    }
                }
            }
        }
        int legs = (dr2126 > 0 ? 1 : 0) + (cr1142 > 0 ? 1 : 0) + (cr2127 > 0 ? 1 : 0);
        if (legs < 2) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(
                "期間彙總偵測疑似營業稅結轉已拆分登打（逐張偵測未觸發）：期間內結轉方向變動 "
                + "2126 借方 " + dr2126 + " 分、1142 貸方 " + cr1142 + " 分、2127 貸方 "
                + cr2127 + " 分；期間淨額 2126 貸方淨額 " + (cr2126 - dr2126)
                + " 分、1142 借方淨額 " + (dr1142 - cr1142) + " 分、2127 貸方淨額 "
                + (cr2127 - dr2127) + " 分。組裝數字可能因已結轉而偏低，請人工核對"
                + "是否已做營業稅結轉；如已結轉請於結轉前匯出，或先紅字沖銷結轉分錄後"
                + "再組裝；確認非結轉（如銷貨／進貨退回）者可照常使用"
                + "（INTERNAL_ESTIMATE_ONLY）");
    }

    /**
     * 已過帳分錄貸方淨額（credit − debit，分）；fromInclusive 為 null 表示
     * 不限起始（累計至 toExclusive 以前）。accountPredicate 為固定字串
     * （程式內常數，非使用者輸入）。
     */
    private long netCredit(Connection conn, String accountPredicate,
                           LocalDate fromInclusive, LocalDate toExclusive) throws SQLException {
        return netCredit(conn, accountPredicate, fromInclusive, toExclusive, true);
    }

    private long netCredit(Connection conn, String accountPredicate,
                           LocalDate fromInclusive, LocalDate toExclusive,
                           boolean excludeYearEnd) throws SQLException {
        String filter = excludeYearEnd ? POSTED_FILTER : "v.status = 'POSTED' ";
        String sql = "SELECT COALESCE(SUM(e.credit_minor - e.debit_minor), 0) "
                + "FROM voucher_entries e "
                + "JOIN vouchers v ON v.id = e.voucher_id "
                + "JOIN accounts a ON a.id = e.account_id "
                + "WHERE " + filter + "AND " + accountPredicate + " "
                + (fromInclusive != null ? "AND v.voucher_date >= ? " : "")
                + "AND v.voucher_date < ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            int idx = 1;
            if (fromInclusive != null) {
                ps.setString(idx++, fromInclusive.toString());
            }
            ps.setString(idx, toExclusive.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    private static void requireRocYearPeriod(int rocYear, int biMonthlyPeriod) {
        if (rocYear < 100 || rocYear > 200) {
            throw new BusinessException("申報民國年無效: " + rocYear);
        }
        if (biMonthlyPeriod < 1 || biMonthlyPeriod > 6) {
            throw new BusinessException("申報期別無效（須為 1~6 期）: " + biMonthlyPeriod);
        }
    }

    /**
     * 組裝共同路徑的統編／名稱驗證（N1）：401／營所稅／扣繳表頭共用。
     * 統編除 8 碼數字格式外，另以
     * {@link TaiwanTaxComplianceService#isValidGuiNumber} 驗檢查碼；
     * 未通過逐項拒絕，訊息指出是哪一個統編（label＋原值）。扣繳所得人
     * 統編（8 碼數字者）另於 {@link TaxExportService#validateWithholdingRows}
     * 逐筆驗檢查碼。
     */
    private void requireGuiAndName(String gui, String companyName, String label) {
        if (gui == null || !GUI_PATTERN.matcher(gui.trim()).matches()) {
            throw new BusinessException(label + "統一編號格式無效（須為 8 碼數字）: " + gui);
        }
        if (!complianceService.isValidGuiNumber(gui.trim())) {
            throw new BusinessException(label + "統一編號未通過檢查碼驗證: " + gui.trim());
        }
        if (companyName == null || companyName.isBlank()) {
            throw new BusinessException(label + "名稱不可為空（請先於系統設定填寫商業名稱，或於匯出欄位輸入）");
        }
    }

    private static void requireNonNegative(long minor, String label) {
        if (minor < 0) {
            throw new BusinessException("期間" + label + "淨額為負（" + minor
                    + " 分），無法組裝 401 資料；請核對沖銷／結轉分錄（INTERNAL_ESTIMATE_ONLY）");
        }
    }
}
