package com.ledger.service;

import com.ledger.exception.BusinessException;
import com.ledger.util.MoneyUtil;
import java.io.BufferedWriter;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 官方申報資料檔匯出服務（新增，P1-05）。
 *
 * <p><b>定位（必讀）：</b>本服務產生的檔案是「供外部官方申報系統使用的
 * 資料檔，非申報本身」。正式申報須在財政部／國稅局官方申報系統辦理；
 * 本系統不串接任何官方申報 API，也絕對不宣稱可直接申報。所有檔案檔頭
 * 與 {@link TaiwanTaxComplianceService#SYSTEM_POSITIONING_NOTICE} 皆載明
 * 此定位；每筆計算結果仍帶 {@code INTERNAL_ESTIMATE_ONLY} 狀態。</p>
 *
 * <p>檔案格式與欄位來源：</p>
 * <ul>
 *   <li>401 營業稅申報書檔（TET_U，S 批）：見 {@link Vat401TetUExportService}
 *       （附件六 112 欄官方格式，與下述自訂 CSV 並存）。</li>
 *   <li>401 營業稅申報資料檔（自訂 CSV）：欄位對照財政部營業稅申報書（401）
 *       常見欄位——營業人統一編號、申報期別（民國年＋雙月期別）、銷售額、
 *       銷項稅額、可扣抵進項稅額、上期留抵稅額、本期應納稅額、留抵稅額。
 *       金額以「元」計（帳上以分儲存，匯出時除以 100）。</li>
 *   <li>扣繳憑單媒體申報資料檔（CSV）：欄位對照財政部各類所得扣繳憑單
 *       媒體申報常見欄位——扣繳單位統一編號、所得人姓名、所得人身分證字號
 *       ／統一編號、所得類別、給付日期、給付總額、扣繳稅額、給付淨額。
 *       另提供固定格式文字檔（fixed-width）版本，欄位位置見
 *       {@link #exportWithholdingFixedWidth(List)} 說明；該固定格式為本系統
 *       自訂對照欄位，實際媒體申報前須依當期財政部公布格式核對。</li>
 * </ul>
 *
 * <p>扣繳多筆（L3）：CSV 與固定格式皆接受多筆清單，逐筆驗證
 * （{@link #validateWithholdingRows(List)}：必填、統編格式與檢查碼、金額
 * minor units 不可為負且扣繳稅額不得大於給付總額、給付日期、所得
 * 類別白名單），任一筆不合法整批拒絕並指出第幾筆。所得類別白名單
 * （M2，{@link #WITHHOLDING_INCOME_CATEGORIES}）為本系統設計、非法規
 * 列舉；驗證在匯出組裝共同路徑（validateWithholdingRows），CSV 與
 * 固定格式皆受保護。總額核對：CSV 末列
 * 「合計（N 筆）」、固定格式末列 {@code # 合計} 說明列，皆含給付總額／
 * 扣繳稅額／給付淨額合計（{@link #summarizeWithholding(List)}，溢位
 * 拒絕）；固定格式欄寬不足（姓名／身分證字號／所得類別／金額超寬）
 * 亦逐筆拒絕，不靜默截斷。多筆輸入組裝見
 * {@code TaxExportAssemblyService.assembleWithholding}。</p>
 *
 * <p>CSV 安全：欄位值沿用 {@code ReportService#escapeCsv} 規則（去除前導
 * 空白後若以 =、+、-、@ 開頭，加 tab 前綴中和公式注入），並以雙引號包覆；
 * 檔案以 UTF-8（含 BOM，Excel 可直接開啟中文）寫出。</p>
 */
public class TaxExportService {

    /**
     * 自訂格式匯出檔定位文字：每份自訂 CSV／固定格式檔案檔頭皆載明
     * （S 批起 401 申報書檔 TET_U 另見
     * {@link Vat401TetUExportService#TET_U_POSITIONING}，其格式已對照
     * 財政部作業要點附件六；本常數涵蓋之自訂 CSV／固定格式與扣繳／
     * 營所稅維持未對照）。
     */
    public static final String EXPORT_POSITIONING =
            "供外部官方申報系統使用的資料檔，非申報本身；正式申報須在財政部／國稅局官方申報系統辦理。"
            + "本檔格式為本系統自訂、未對照財政部現行格式，僅供內部試算（INTERNAL_ESTIMATE_ONLY）；"
            + "401 申報書檔 TET_U 格式另已對照財政部作業要點附件六（2024-04-12 版），"
            + "扣繳官方分隔符號格式另已對照《綜合所得稅資料電子申報作業要點》115 年 12 月修正版"
            + "（一般所得資料＋申報書資料＋申報單位基本資料），"
            + "仍非申報本身，BAN.TXT、官方申報軟體檢核與遞送不在本系統範圍；營所稅維持未對照。";

    /**
     * 扣繳匯出所得類別白名單（M2，退職類別經核准納入）：SALARY／
     * RENT／PROFESSIONAL／ROYALTY／COMMISSION／INTEREST／
     * COMPETITION_PRIZE／RETIREMENT_SEVERANCE／DIVIDEND，共 9 類，
     * 與 L4 種子類別（WH_*_RES／_NONRES）完全一致，扣繳試算與匯出
     * 支援類別相同。此白名單為本系統設計，<b>非法規列舉</b>，不宣稱
     * 為財政部所得類別代碼；實際申報前須依當期財政部公布格式核對。
     */
    public static final List<String> WITHHOLDING_INCOME_CATEGORIES = List.of(
            "SALARY", "RENT", "PROFESSIONAL", "ROYALTY",
            "COMMISSION", "INTEREST", "COMPETITION_PRIZE",
            "RETIREMENT_SEVERANCE", "DIVIDEND");

    private static final Set<String> WITHHOLDING_CATEGORY_SET =
            Set.copyOf(WITHHOLDING_INCOME_CATEGORIES);

    /**
     * 所得類別正規化（M2）：去除前後空白並轉大寫，比照既有慣例
     * （TaxExportAssemblyService 組裝時轉大寫、
     * TaxRateVersionService.withholdingRate trim＋轉大寫）。
     * null 回傳空字串。匯出輸出正規化後類別。
     */
    public static String normalizeIncomeCategory(String incomeCategory) {
        return incomeCategory == null ? ""
                : incomeCategory.trim().toUpperCase(Locale.ROOT);
    }

    private static final Pattern GUI_PATTERN = Pattern.compile("^\\d{8}$");
    private static final DateTimeFormatter DATE_BASIC = DateTimeFormatter.BASIC_ISO_DATE;

    /**
     * 401 營業稅申報資料（一期，金額皆以「分」計，匯出時轉為元）。
     * {@code warnings} 為組裝時附帶的警告（N4：期間彙總偵測疑似結轉
     * 拆分登打，提示人工核對，不阻擋組裝／匯出）；無警告時為空清單。
     */
    public record Vat401Data(String gui, String companyName, int rocYear, int biMonthlyPeriod,
                             long salesMinor, long outputVatMinor, long deductibleInputVatMinor,
                             long priorCreditMinor, long taxPayableMinor, long carryforwardMinor,
                             List<String> warnings) {
        public Vat401Data {
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
        }

        /** 無警告的相容建構子（既有呼叫端不變）。 */
        public Vat401Data(String gui, String companyName, int rocYear, int biMonthlyPeriod,
                          long salesMinor, long outputVatMinor, long deductibleInputVatMinor,
                          long priorCreditMinor, long taxPayableMinor, long carryforwardMinor) {
            this(gui, companyName, rocYear, biMonthlyPeriod, salesMinor, outputVatMinor,
                    deductibleInputVatMinor, priorCreditMinor, taxPayableMinor, carryforwardMinor,
                    List.of());
        }
    }

    /** 扣繳憑單媒體申報資料（一筆給付）。金額皆以「分」計，匯出時轉為元。 */
    public record WithholdingRow(String payerGui, String payerName,
                                 String payeeName, String payeeIdNo, String incomeCategory,
                                 LocalDate paymentDate, long grossMinor, long withheldMinor) {
        /** 給付淨額（分）＝ 給付總額 − 扣繳稅額。 */
        public long netMinor() {
            return grossMinor - withheldMinor;
        }
    }

    /** 扣繳多筆合計（總額核對用，金額皆以「分」計）。 */
    public record WithholdingTotals(int rowCount, long grossMinor, long withheldMinor, long netMinor) {
    }

    /** 營所稅結算申報資料（一年度，金額皆以「分」計，匯出時轉為元）。 */
    public record CitExportData(String gui, String companyName, int taxYear,
                                long bookNetIncomeMinor, long nonDeductibleExpenseMinor,
                                long taxExemptIncomeMinor, long lossCarryforwardAppliedMinor,
                                long taxableIncomeMinor, java.math.BigDecimal taxRate,
                                long taxPayableMinor) {
    }

    /** 產生 401 營業稅申報資料檔（CSV 字串；檔頭第一列為定位文字）。 */
    public String exportVat401Csv(Vat401Data data) {
        requireVat401(data);
        StringBuilder sb = new StringBuilder();
        sb.append(escapeCsv("資料檔定位：" + EXPORT_POSITIONING)).append("\n");
        // N4：組裝警告（如疑似結轉拆分）同步寫入檔案定位文字之後，
        // 提示人工核對；無警告時檔案格式與既有完全相同。
        for (String warning : data.warnings()) {
            sb.append(escapeCsv("警告：" + warning)).append("\n");
        }
        sb.append(String.join(",", "統一編號", "營業人名稱", "申報民國年", "申報期別（雙月）",
                "銷售額（元）", "銷項稅額（元）", "可扣抵進項稅額（元）", "上期留抵稅額（元）",
                "本期應納稅額（元）", "留抵稅額（元）")).append("\n");
        sb.append(String.join(",", escapeCsv(data.gui()), escapeCsv(data.companyName()),
                String.valueOf(data.rocYear()), String.valueOf(data.biMonthlyPeriod()),
                formatMoney(data.salesMinor()), formatMoney(data.outputVatMinor()),
                formatMoney(data.deductibleInputVatMinor()), formatMoney(data.priorCreditMinor()),
                formatMoney(data.taxPayableMinor()), formatMoney(data.carryforwardMinor()))).append("\n");
        return sb.toString();
    }

    /**
     * 產生營所稅結算申報資料檔（CSV 字串；檔頭第一列為定位文字）。
     *
     * <p>欄位為本系統自訂對照（帳面淨利、加：不可扣抵費用、減：免稅所得、
     * 減：虧損扣抵、課稅所得額、適用稅率、應納稅額），實際申報前須依當期
     * 財政部公布格式核對；本檔僅供外部官方申報系統使用，非申報本身。</p>
     */
    public String exportCitCsv(CitExportData data) {
        requireCit(data);
        String rateLabel = data.taxRate().multiply(new java.math.BigDecimal("100"))
                .stripTrailingZeros().toPlainString() + "%";
        StringBuilder sb = new StringBuilder();
        sb.append(escapeCsv("資料檔定位：" + EXPORT_POSITIONING)).append("\n");
        sb.append(String.join(",", "統一編號", "營利事業名稱", "課稅年度",
                "帳面淨利（元）", "加：不可扣抵費用（元）", "減：免稅所得（元）",
                "減：虧損扣抵（元）", "課稅所得額（元）", "適用稅率", "應納稅額（元）")).append("\n");
        sb.append(String.join(",", escapeCsv(data.gui()), escapeCsv(data.companyName()),
                String.valueOf(data.taxYear()),
                formatMoney(data.bookNetIncomeMinor()), formatMoney(data.nonDeductibleExpenseMinor()),
                formatMoney(data.taxExemptIncomeMinor()), formatMoney(data.lossCarryforwardAppliedMinor()),
                formatMoney(data.taxableIncomeMinor()), rateLabel,
                formatMoney(data.taxPayableMinor()))).append("\n");
        return sb.toString();
    }

    /** 將營所稅結算申報資料檔寫入指定檔案（UTF-8 含 BOM）。 */
    public void exportCitCsvToFile(CitExportData data, Path targetFile) throws IOException {
        writeText(exportCitCsv(data), targetFile);
    }

    /** 產生扣繳憑單媒體申報資料檔（CSV 字串；檔頭第一列為定位文字，末列為合計）。 */
    public String exportWithholdingCsv(List<WithholdingRow> rows) {
        requireWithholding(rows);
        StringBuilder sb = new StringBuilder();
        sb.append(escapeCsv("資料檔定位：" + EXPORT_POSITIONING)).append("\n");
        sb.append(String.join(",", "扣繳單位統一編號", "扣繳單位名稱", "所得人姓名",
                "所得人身分證字號／統一編號", "所得類別", "給付日期",
                "給付總額（元）", "扣繳稅額（元）", "給付淨額（元）")).append("\n");
        for (WithholdingRow r : rows) {
            sb.append(String.join(",", escapeCsv(r.payerGui()), escapeCsv(r.payerName()),
                    escapeCsv(r.payeeName()), escapeCsv(r.payeeIdNo()), escapeCsv(normalizeIncomeCategory(r.incomeCategory())),
                    r.paymentDate().toString(),
                    formatMoney(r.grossMinor()), formatMoney(r.withheldMinor()),
                    formatMoney(r.netMinor()))).append("\n");
        }
        WithholdingTotals totals = summarizeWithholding(rows);
        sb.append(String.join(",", escapeCsv("合計（" + totals.rowCount() + " 筆）"), "", "", "", "", "",
                formatMoney(totals.grossMinor()), formatMoney(totals.withheldMinor()),
                formatMoney(totals.netMinor()))).append("\n");
        return sb.toString();
    }

    /**
     * 產生扣繳憑單媒體申報資料檔（固定格式文字檔，每列一個給付，UTF-8）。
     *
     * <p>欄位位置（1 起算，本系統自訂對照欄位，實際媒體申報前須依當期
     * 財政部公布格式核對）：</p>
     * <pre>
     *   1–8    扣繳單位統一編號（8 碼）
     *   9–28   所得人姓名（中文靠左補空白至 20 字元）
     *  29–38   所得人身分證字號／統一編號（靠左補空白至 10 字元）
     *  39–58   所得類別（靠左補空白至 20 字元，如 SALARY／RENT／DIVIDEND）
     *  59–66   給付日期（yyyyMMdd）
     *  67–78   給付總額（元，靠右補空白至 12 字元）
     *  79–90   扣繳稅額（元，靠右補空白至 12 字元）
     *  91–102  給付淨額（元，靠右補空白至 12 字元）
     * </pre>
     * 首列為定位文字（以 # 開頭之說明列，不計入資料列）；末列為
     * {@code # 合計} 說明列（筆數與給付總額／扣繳稅額／給付淨額合計，
     * 元），供總額核對，亦不計入資料列。欄寬不足者（姓名逾 20 字元、
     * 身分證字號／統編逾 10 字元、所得類別逾 20 字元、金額逾 12 字元）
     * 逐筆拒絕並指出第幾筆，不靜默截斷。
     */
    public String exportWithholdingFixedWidth(List<WithholdingRow> rows) {
        requireWithholding(rows);
        for (int i = 0; i < rows.size(); i++) {
            WithholdingRow r = rows.get(i);
            String prefix = "第 " + (i + 1) + " 筆：";
            if (r.payeeName().length() > 20) {
                throw new BusinessException(prefix + "所得人姓名逾固定格式欄寬（20 字元），拒絕截斷匯出");
            }
            if (r.payeeIdNo().length() > 10) {
                throw new BusinessException(prefix + "所得人身分證字號／統一編號逾固定格式欄寬（10 字元），拒絕截斷匯出");
            }
            if (normalizeIncomeCategory(r.incomeCategory()).length() > 20) {
                throw new BusinessException(prefix + "所得類別逾固定格式欄寬（20 字元），拒絕截斷匯出");
            }
            if (formatMoney(r.grossMinor()).length() > 12
                    || formatMoney(r.withheldMinor()).length() > 12
                    || formatMoney(r.netMinor()).length() > 12) {
                throw new BusinessException(prefix + "金額逾固定格式欄寬（12 字元），拒絕截斷匯出");
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("# 資料檔定位：").append(EXPORT_POSITIONING).append("\n");
        for (WithholdingRow r : rows) {
            sb.append(padRight(r.payerGui(), 8))
                    .append(padRight(r.payeeName(), 20))
                    .append(padRight(r.payeeIdNo(), 10))
                    .append(padRight(normalizeIncomeCategory(r.incomeCategory()), 20))
                    .append(r.paymentDate().format(DATE_BASIC))
                    .append(padLeft(formatMoney(r.grossMinor()), 12))
                    .append(padLeft(formatMoney(r.withheldMinor()), 12))
                    .append(padLeft(formatMoney(r.netMinor()), 12))
                    .append("\n");
        }
        WithholdingTotals totals = summarizeWithholding(rows);
        sb.append("# 合計：筆數=").append(totals.rowCount())
                .append(" 給付總額=").append(formatMoney(totals.grossMinor()))
                .append(" 扣繳稅額=").append(formatMoney(totals.withheldMinor()))
                .append(" 給付淨額=").append(formatMoney(totals.netMinor()))
                .append("（元，INTERNAL_ESTIMATE_ONLY）\n");
        return sb.toString();
    }

    /** 將 401 資料檔寫入指定檔案（UTF-8 含 BOM）。 */
    public void exportVat401CsvToFile(Vat401Data data, Path targetFile) throws IOException {
        writeText(exportVat401Csv(data), targetFile);
    }

    /** 將扣繳憑單 CSV 資料檔寫入指定檔案（UTF-8 含 BOM）。 */
    public void exportWithholdingCsvToFile(List<WithholdingRow> rows, Path targetFile) throws IOException {
        writeText(exportWithholdingCsv(rows), targetFile);
    }

    /** 將扣繳憑單固定格式文字資料檔寫入指定檔案（UTF-8 含 BOM）。 */
    public void exportWithholdingFixedWidthToFile(List<WithholdingRow> rows, Path targetFile) throws IOException {
        writeText(exportWithholdingFixedWidth(rows), targetFile);
    }

    private void writeText(String content, Path targetFile) throws IOException {
        if (targetFile == null) {
            throw new BusinessException("匯出目標檔案路徑不可為空");
        }
        if (targetFile.getParent() != null) {
            Files.createDirectories(targetFile.getParent());
        }
        try (BufferedWriter writer = Files.newBufferedWriter(targetFile, StandardCharsets.UTF_8)) {
            writer.write('\uFEFF');
            writer.write(content);
        }
    }

    private void requireVat401(Vat401Data data) {
        if (data == null) {
            throw new BusinessException("401 申報資料不可為空");
        }
        requireGui(data.gui(), "營業人統一編號");
        if (data.companyName() == null || data.companyName().isBlank()) {
            throw new BusinessException("營業人名稱不可為空");
        }
        if (data.rocYear() < 100 || data.rocYear() > 200) {
            throw new BusinessException("申報民國年無效: " + data.rocYear());
        }
        if (data.biMonthlyPeriod() < 1 || data.biMonthlyPeriod() > 6) {
            throw new BusinessException("申報期別無效（須為 1~6 期）: " + data.biMonthlyPeriod());
        }
        if (data.salesMinor() < 0 || data.outputVatMinor() < 0 || data.deductibleInputVatMinor() < 0
                || data.priorCreditMinor() < 0 || data.taxPayableMinor() < 0 || data.carryforwardMinor() < 0) {
            throw new BusinessException("401 申報資料金額不可為負");
        }
    }

    private void requireCit(CitExportData data) {
        if (data == null) {
            throw new BusinessException("營所稅申報資料不可為空");
        }
        requireGui(data.gui(), "營利事業統一編號");
        if (data.companyName() == null || data.companyName().isBlank()) {
            throw new BusinessException("營利事業名稱不可為空");
        }
        if (data.taxYear() < 1980 || data.taxYear() > 2100) {
            throw new BusinessException("課稅年度無效: " + data.taxYear());
        }
        if (data.bookNetIncomeMinor() < 0 || data.nonDeductibleExpenseMinor() < 0
                || data.taxExemptIncomeMinor() < 0 || data.lossCarryforwardAppliedMinor() < 0
                || data.taxableIncomeMinor() < 0 || data.taxPayableMinor() < 0) {
            throw new BusinessException("營所稅申報資料金額不可為負");
        }
        if (data.taxRate() == null || data.taxRate().compareTo(java.math.BigDecimal.ZERO) <= 0
                || data.taxRate().compareTo(java.math.BigDecimal.ONE) > 0) {
            throw new BusinessException("營所稅適用稅率無效（須大於 0、不大於 100%）");
        }
        if (data.taxPayableMinor() > data.taxableIncomeMinor()) {
            throw new BusinessException("營所稅應納稅額不得大於課稅所得額");
        }
    }

    private void requireWithholding(List<WithholdingRow> rows) {
        validateWithholdingRows(rows);
    }

    /**
     * 扣繳多筆逐筆驗證（L3，M2 白名單）：清單不可為空；每筆必填
     * （所得人姓名、身分證字號／統編、所得類別、給付日期）、扣繳單位
     * 統編 8 碼、金額（minor units）不可為負且扣繳稅額不得大於給付
     * 總額。任一筆不合法整批拒絕，訊息指出第幾筆。所得類別須在
     * 白名單 {@link #WITHHOLDING_INCOME_CATEGORIES} 內（系統設計、
     * 非法規列舉）；正規化為去除前後空白＋轉大寫（比照既有組裝／
     * 試算慣例），未知類別逐筆拒絕並指出筆號與允許類別。本方法為
     * CSV 與固定格式匯出及多筆組裝的共同驗證路徑。
     */
    public void validateWithholdingRows(List<WithholdingRow> rows) {
        if (rows == null || rows.isEmpty()) {
            throw new BusinessException("扣繳憑單申報資料不可為空");
        }
        for (int i = 0; i < rows.size(); i++) {
            WithholdingRow r = rows.get(i);
            String prefix = "第 " + (i + 1) + " 筆：";
            if (r == null) {
                throw new BusinessException(prefix + "扣繳憑單申報資料列不可為空");
            }
            if (r.payerGui() == null || !GUI_PATTERN.matcher(r.payerGui().trim()).matches()) {
                throw new BusinessException(prefix + "扣繳單位統一編號格式無效（須為 8 碼數字）: " + r.payerGui());
            }
            if (!new TaiwanTaxComplianceService().isValidGuiNumber(r.payerGui().trim())) {
                throw new BusinessException(prefix + "扣繳單位統一編號未通過檢查碼驗證: " + r.payerGui().trim());
            }
            if (r.payeeName() == null || r.payeeName().isBlank()) {
                throw new BusinessException(prefix + "所得人姓名不可為空");
            }
            if (r.payeeIdNo() == null || r.payeeIdNo().isBlank()) {
                throw new BusinessException(prefix + "所得人身分證字號／統一編號不可為空");
            }
            // N1：所得人欄位為 8 碼數字者視為統一編號，逐筆驗檢查碼；
            // 身分證字號等非 8 碼數字格式不套用統編檢查碼。
            if (GUI_PATTERN.matcher(r.payeeIdNo().trim()).matches()
                    && !new TaiwanTaxComplianceService().isValidGuiNumber(r.payeeIdNo().trim())) {
                throw new BusinessException(prefix + "所得人統一編號未通過檢查碼驗證: " + r.payeeIdNo().trim());
            }
            if (r.incomeCategory() == null || r.incomeCategory().isBlank()) {
                throw new BusinessException(prefix + "所得類別不可為空");
            }
            if (!WITHHOLDING_CATEGORY_SET.contains(normalizeIncomeCategory(r.incomeCategory()))) {
                throw new BusinessException(prefix + "所得類別不在允許白名單內: "
                        + r.incomeCategory().trim()
                        + "（允許類別：" + String.join("／", WITHHOLDING_INCOME_CATEGORIES)
                        + "；白名單為系統設計、非法規列舉）");
            }
            if (r.paymentDate() == null) {
                throw new BusinessException(prefix + "給付日期不可為空");
            }
            if (r.grossMinor() < 0 || r.withheldMinor() < 0 || r.withheldMinor() > r.grossMinor()) {
                throw new BusinessException(prefix
                        + "扣繳憑單金額無效（給付總額／扣繳稅額不可為負，扣繳稅額不得大於給付總額）");
            }
        }
    }

    /**
     * 扣繳多筆合計（總額核對）：先逐筆驗證，再以 minor units 加總
     * 給付總額／扣繳稅額／給付淨額；合計溢位整批拒絕。
     */
    public WithholdingTotals summarizeWithholding(List<WithholdingRow> rows) {
        validateWithholdingRows(rows);
        long gross = 0L;
        long withheld = 0L;
        long net = 0L;
        try {
            for (WithholdingRow r : rows) {
                gross = Math.addExact(gross, r.grossMinor());
                withheld = Math.addExact(withheld, r.withheldMinor());
                net = Math.addExact(net, r.netMinor());
            }
        } catch (ArithmeticException e) {
            throw new BusinessException("扣繳多筆合計金額溢位，整批拒絕匯出", e);
        }
        return new WithholdingTotals(rows.size(), gross, withheld, net);
    }

    private void requireGui(String gui, String label) {
        if (gui == null || !GUI_PATTERN.matcher(gui.trim()).matches()) {
            throw new BusinessException(label + "格式無效（須為 8 碼數字）: " + gui);
        }
        if (!new TaiwanTaxComplianceService().isValidGuiNumber(gui.trim())) {
            throw new BusinessException(label + "未通過檢查碼驗證: " + gui.trim());
        }
    }

    /** 金額（分）轉元字串（去尾零，如 30000 而非 30000.00）。 */
    private String formatMoney(long minor) {
        return MoneyUtil.toMajor(minor).stripTrailingZeros().toPlainString();
    }

    /** 與 ReportService#escapeCsv 相同規則：防公式注入（=、+、-、@ 開頭加 tab 前綴），雙引號包覆。 */
    private String escapeCsv(Object val) {
        if (val == null) {
            return "\"\"";
        }
        String s = String.valueOf(val);
        String lead = s.stripLeading();
        if (!lead.isEmpty()) {
            char first = lead.charAt(0);
            if (first == '=' || first == '+' || first == '-' || first == '@') {
                s = "\t" + s;
            }
        }
        return "\"" + s.replace("\"", "\"\"") + "\"";
    }

    private static String padRight(String s, int width) {
        String v = s == null ? "" : s;
        if (v.length() >= width) {
            return v.substring(0, width);
        }
        return String.format("%-" + width + "s", v);
    }

    private static String padLeft(String s, int width) {
        String v = s == null ? "" : s;
        if (v.length() >= width) {
            return v.substring(v.length() - width);
        }
        return String.format("%" + width + "s", v);
    }
}
