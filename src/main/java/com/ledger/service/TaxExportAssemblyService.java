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
 * 使用的資料檔（{@code INTERNAL_ESTIMATE_ONLY}），格式為本系統自訂、
 * 未對照財政部現行格式，不宣稱可直接申報。金額皆以「分」（minor units）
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
 * <p>扣繳多筆（L3）：所得人資料帳上無來源，維持人工輸入，改為多筆
 * 清單組裝（{@link #assembleWithholding(String, String, String)}：
 * 文字區逐行、{@code |} 分隔六欄），逐行解析、逐筆驗證，任一行／
 * 一筆不合法整批拒絕並指出第幾行／第幾筆；所得類別白名單（M2，
 * 系統設計、非法規列舉）由共同驗證路徑
 * {@link TaxExportService#validateWithholdingRows} 強制；匯出與總額核對見
 * {@link TaxExportService}。格式自訂、{@code INTERNAL_ESTIMATE_ONLY}，
 * 不發明財政部格式。</p>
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
     * @param gui             營業人統一編號（8 碼數字；帳上無此設定，人工輸入）
     * @param companyName     營業人名稱（UI 預填 system_meta company_name，可修改）
     * @param rocYear         申報民國年
     * @param biMonthlyPeriod 申報期別（雙月，1–6）
     */
    public Vat401Data assembleVat401(String gui, String companyName, int rocYear, int biMonthlyPeriod) {
        requireGuiAndName(gui, companyName, "營業人");
        LocalDate start = biMonthlyPeriodStart(rocYear, biMonthlyPeriod);
        LocalDate end = biMonthlyPeriodEndExclusive(rocYear, biMonthlyPeriod);
        try (Connection conn = DbManager.get()) {
            requireNoVatSettlementInPeriod(conn, start, end);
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
            return new Vat401Data(gui.trim(), companyName.trim(), rocYear, biMonthlyPeriod,
                    sales, outputVat, inputVat, priorCredit,
                    period.taxPayableMinor(), period.nextCarryforwardCreditMinor());
        } catch (SQLException e) {
            throw new BusinessException("組裝 401 資料失敗: " + e.getMessage(), e);
        }
    }

    /**
     * 組裝一年度營所稅結算資料（帳面淨利唯讀彙總，調整項人工輸入）。
     *
     * @param gui                        營利事業統一編號（8 碼數字；人工輸入）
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
     * @param payerGui   扣繳單位統一編號（8 碼數字，人工輸入）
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
     * 每張都不含完整組合者偵測不到，仍須人工核對。僅偵測期間內傳票：
     * 前期結轉（期初以前）不影響本期組裝，上期留抵公式本就涵蓋。</p>
     */
    private void requireNoVatSettlementInPeriod(Connection conn, LocalDate start, LocalDate end)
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
            netSettlement += settle - reversal;
        }
        if (netSettlement > 0) {
            throw new BusinessException("拒絕組裝 401：本期期間內已偵測到營業稅結轉分錄（傳票 "
                    + String.join("、", settlementVouchers) + "，結轉淨額 " + netSettlement
                    + " 分），結轉已反映於 2126／1142 期間淨額，組裝數字將偏低；"
                    + "請於結轉前匯出，或先紅字沖銷結轉分錄後再組裝（INTERNAL_ESTIMATE_ONLY）");
        }
    }

    /**
     * 已過帳分錄貸方淨額（credit − debit，分）；fromInclusive 為 null 表示
     * 不限起始（累計至 toExclusive 以前）。accountPredicate 為固定字串
     * （程式內常數，非使用者輸入）。
     */
    private long netCredit(Connection conn, String accountPredicate,
                           LocalDate fromInclusive, LocalDate toExclusive) throws SQLException {
        String sql = "SELECT COALESCE(SUM(e.credit_minor - e.debit_minor), 0) "
                + "FROM voucher_entries e "
                + "JOIN vouchers v ON v.id = e.voucher_id "
                + "JOIN accounts a ON a.id = e.account_id "
                + "WHERE " + POSTED_FILTER + "AND " + accountPredicate + " "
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

    private static void requireGuiAndName(String gui, String companyName, String label) {
        if (gui == null || !GUI_PATTERN.matcher(gui.trim()).matches()) {
            throw new BusinessException(label + "統一編號格式無效（須為 8 碼數字）: " + gui);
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
