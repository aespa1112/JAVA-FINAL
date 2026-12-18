package com.ledger.service;

import com.ledger.exception.BusinessException;
import com.ledger.service.TaxExportService.Vat401Data;
import com.ledger.util.MoneyUtil;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 401 營業稅申報書檔 {@code TET_U} 匯出器（S 批，2026-12-18）。
 *
 * <p><b>格式來源：</b>財政部《營業稅電子資料申報繳稅作業要點》第 18、21 點
 * 與附件六（112 欄逐欄屬性及長度）、附件七（縣市別代號），2024-04-12
 * 台財資字第 1130001073 號令版（行政院公報第 30 卷第 67 期附件六／七
 * 逐欄表已實際開啟核對，欄位表集中於 {@link #FIELD_DEFS}，無推定長度）。
 * 112 欄以 {@code |} 分隔（111 個）、記錄以 CRLF 結尾、UTF-8 無 BOM、
 * 數字欄左補零、{@code S9} 正負號以 COBOL overpunch 表示於最後一位
 * （正 0–9 → {@code {ABCDEFGHI}、負 0–9 → {@code }JKLMNOPQR}），
 * 金額 {@code S9(012)}／稅額 {@code S9(010)}、整元；檔名為
 * 統一編號 + {@code .TET_U}（{@link #fileName(String)}）。</p>
 *
 * <p><b>定位（不可退化）：</b>{@value #TET_U_POSITIONING} 本檔本身依官方
 * 格式只有一筆 112 欄記錄、無檔頭定位列，定位文字由 UI 摘要與文件載明。
 * 與現行自訂 401 CSV 並存，不取代；扣繳／營所稅格式維持未對照。</p>
 *
 * <p><b>資料來源與勾稽：</b>帳上合計（{@link Vat401Data}，金額以分計）
 * 自動帶入序號 14 應稅銷售額合計、20 應稅稅額合計、82 本期銷項稅額
 * 合計、87 得扣抵進項稅額合計、88 上期累積留抵、91 本期應實繳、
 * 92 本期申報留抵；95 本期累積留抵＝92−94 本期應退稅額（93 得退稅
 * 限額／94 應退稅額人工填，預設人工明示為零時 92＝95＝帳上留抵；
 * 94 不得大於 93 與 92）。分列欄與身分欄帳上無來源，匯出時人工補充
 * （{@link SupplementalInput}），逐欄驗證；分列合計與帳上合計不一致
 * 整批拒絕並指出組別與差額；未填分列不得默默補零——須以歸類確認
 * （全數歸入某一類）或逐欄明示（含明示為零）；401 為專營應稅，
 * 零稅率／免稅／特種／國外勞務／銀行保險本業等應為零欄位須人工明示
 * 確認為零（{@link ZeroGroup} 或逐欄填零），填非零整批拒絕（屬
 * 403／404 或其他申報範圍，本批不支援）。金額非整元（分不為零）
 * 拒絕並提示，不四捨五入。申報人個資僅匯出時輸入，不存 DB、
 * 不寫 log、不入稽核明細，錯誤訊息亦不回顯其值。</p>
 *
 * <p>已知口徑（文件揭露，見 docs/tax-and-regulation-note.md §2.5）：
 * 序號 47 銷售額總計＝14＋21＋25＋31＋45；58／59、68／69 為進項
 * 分列合計（退出及折讓以負數登錄）；87＝68＋69（72／73 兼營比例、
 * 74–81 海關代徵／國外勞務皆明示為零）；86＝82＋83＋84＋85、
 * 90＝87＋88＋89（83–85、89 明示為零）；91＝max(86−90,0)、
 * 92＝max(90−86,0)，並與帳上應納／留抵勾稽。總繳代號 2（各單位
 * 分別申報，稅額計算欄全零）與申報種類 2（按月）與本系統雙月期
 * 帳上合計帶入不符，拒絕並明示。</p>
 */
public class Vat401TetUExportService {

    /** TET_U 定位文字（UI 摘要與文件載明；檔案本身依官方格式無檔頭列）。 */
    public static final String TET_U_POSITIONING =
            "401 申報書檔格式已對照財政部《營業稅電子資料申報繳稅作業要點》附件六"
            + "（2024-04-12 版，台財資字第1130001073號令）；仍非申報本身，"
            + "進銷項資料檔 BAN.TXT 與檢核程式前端審核不在本系統範圍，"
            + "僅供內部試算（INTERNAL_ESTIMATE_ONLY），正式申報須在財政部／國稅局官方申報系統辦理。";

    /** 欄位來源分類。 */
    public enum FieldSource {
        /** 固定推導（資料別、檔案編號、統編、所屬年月）。 */
        DERIVED,
        /** 帳上合計自動帶入（Vat401Data）。 */
        BOOK,
        /** 匯出時人工補充輸入。 */
        MANUAL,
        /** 人工明示確認為零（401 專營應稅範圍外欄位）。 */
        MANUAL_ZERO_CONFIRM,
        /** 由分列／合計計算（合計、小計、累積留抵）。 */
        COMPUTED
    }

    /** 附件六逐欄定義（序號、欄項名稱、屬性、長度、來源）。 */
    public record FieldDef(int seq, String name, String attribute, int length, FieldSource source) {
    }

    /**
     * 應為零欄位組（401 專營應稅）：匯出時須以組別確認為零，或逐欄
     * 明示填零；未確認拒絕，填非零拒絕（非本批申報範圍）。
     */
    public enum ZeroGroup {
        ZERO_RATE_EXEMPT("零稅率／免稅銷售額（序號21-24、26-30）",
                List.of(21, 22, 23, 24, 26, 27, 28, 29, 30)),
        SPECIAL("特種稅額各業別（序號32-44）",
                List.of(32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 42, 43, 44)),
        SALES_ANALYSIS("銷售額分析土地／其他固定資產（序號48-49）", List.of(48, 49)),
        MIXED_USE_CUSTOMS_FOREIGN("兼營比例／海關代徵／進口免稅／購買國外勞務計算（序號72-81）",
                List.of(72, 73, 74, 75, 76, 77, 78, 79, 80, 81)),
        TAX_ADJUSTMENTS("國外勞務／特種／中途歇業調整（序號83-85、89）",
                List.of(83, 84, 85, 89)),
        FOREIGN_LABOR_BANK("購買國外勞務項目／銀行保險本業收入（序號105-112）",
                List.of(105, 106, 107, 108, 109, 110, 111, 112));

        private final String label;
        private final List<Integer> fields;

        ZeroGroup(String label, List<Integer> fields) {
            this.label = label;
            this.fields = fields;
        }

        public String label() {
            return label;
        }

        public List<Integer> fields() {
            return fields;
        }
    }

    /**
     * 人工補充輸入（匯出時輸入，不存 DB）。
     *
     * @param declarationCode    序號 5 申報代號（1＝總繳代號 0 或 2；5＝總繳代號 1）
     * @param taxRegistrationNo  序號 6 稅籍編號（9 位數字）
     * @param consolidatedCode   序號 7 總繳代號（0／1；2 各單位分別申報本批拒絕）
     * @param invoiceCount       序號 8 使用發票份數（必填，≥0）
     * @param manualAmountsMinor 人工分列金額（序號→分；有鍵即明示，含明示為零；
     *                           退回及折讓／退出及折讓以負數登錄）
     * @param zeroConfirmedGroups 明示確認為零之欄位組
     * @param assignAllSalesToField      未逐欄填應稅銷售額分列（9-13）時，
     *                                   人工確認帳上銷售額全數歸入之序號（9-12），null＝未確認
     * @param assignAllOutputTaxToField  未逐欄填應稅稅額分列（15-19）時之歸類序號（15-18）
     * @param assignAllInputTaxToField   未逐欄填進項稅額分列（60-67）時之歸類序號（60-65）
     * @param filingType         序號 96 申報種類（1＝按期；2 按月本批拒絕）
     * @param countyCode         序號 97 縣市別（附件七字母代號）
     * @param selfOrAgentCode    序號 98 自行／委任註記（1 自行、2 委任）
     * @param declarantId        序號 99 申報人身分證統一編號（X(010)，個資不存 DB）
     * @param declarantName      序號 100 申報人姓名（C(012)）
     * @param declarantPhoneArea 序號 101 申報人電話區域碼（X(004)，數字）
     * @param declarantPhone     序號 102 申報人電話（X(011)，數字）
     * @param declarantPhoneExt  序號 103 申報人電話分機（X(005)，數字，可空白）
     * @param agentRegistrationNo 序號 104 代理申報人登錄（文）字號（C(050)；
     *                           自行申報須空白、委任申報必填）
     */
    public record SupplementalInput(
            String declarationCode, String taxRegistrationNo, String consolidatedCode,
            Long invoiceCount, Map<Integer, Long> manualAmountsMinor,
            Set<ZeroGroup> zeroConfirmedGroups,
            Integer assignAllSalesToField, Integer assignAllOutputTaxToField,
            Integer assignAllInputTaxToField,
            String filingType, String countyCode, String selfOrAgentCode,
            String declarantId, String declarantName, String declarantPhoneArea,
            String declarantPhone, String declarantPhoneExt, String agentRegistrationNo) {

        public SupplementalInput {
            manualAmountsMinor = manualAmountsMinor == null
                    ? Map.of() : Map.copyOf(manualAmountsMinor);
            zeroConfirmedGroups = zeroConfirmedGroups == null
                    ? Set.of() : Set.copyOf(zeroConfirmedGroups);
        }
    }

    /** 附件七縣市別字母代號（2024-04-12 版；L／R／S／Y 為已合併縣市舊代號，不在現行表）。 */
    public static final Set<String> COUNTY_CODES = Set.of(
            "A", "B", "C", "D", "E", "F", "G", "H", "I", "J", "K",
            "M", "N", "O", "P", "Q", "T", "U", "V", "W", "X", "Z");

    private static final String[] FIELD_NAMES = {
            "資料別", "檔案編號", "統一編號", "所屬年月", "申報代號", "稅籍編號", "總繳代號",
            "使用發票份數",
            "應稅銷售額-三聯式發票", "應稅銷售額-收銀機發票(三聯式)及電子發票",
            "應稅銷售額-二聯式收銀機(二聯式)發票", "應稅銷售額-免用發票",
            "應稅銷售額-退回及折讓", "應稅銷售額-合計",
            "應稅稅額-三聯式發票", "應稅稅額-收銀機發票(三聯式)及電子發票",
            "應稅稅額-二聯式收銀機(二聯式)發票", "應稅稅額-免用發票",
            "應稅稅額-退回及折讓", "應稅稅額-合計",
            "免稅出口區等免開立統一發票銷售額",
            "零稅率銷售額-非經海關出口應附證明文件者", "零稅率銷售額-經海關出口免附證明文件者",
            "零稅率銷售額-退回及折讓", "零稅率銷售額-合計",
            "免稅銷售額-三聯式發票", "免稅銷售額-收銀機發票(三聯式)及電子發票",
            "免稅銷售額-二聯式收銀機(二聯式)發票", "免稅銷售額-免用發票",
            "免稅銷售額-退回及折讓", "免稅銷售額-合計",
            "特種稅額-特種飲食25%銷售額", "特種稅額-特種飲食25%稅額",
            "特種稅額-特種飲食15%銷售額", "特種稅額-特種飲食15%稅額",
            "特種稅額-銀行保險信託其他專屬本業收入2%銷售額",
            "特種稅額-銀行保險信託其他專屬本業收入2%稅額",
            "特種稅額-銀行保險信託非專屬本業收入5%銷售額",
            "特種稅額-銀行保險信託非專屬本業收入5%稅額",
            "特種稅額-再保收入1%銷售額", "特種稅額-再保收入1%稅額",
            "特種稅額-免稅收入銷售額", "特種稅額-退回及折讓銷售額", "特種稅額-退回及折讓稅額",
            "特種稅額-合計銷售額", "特種稅額-合計稅額",
            "銷售額總計", "銷售額分析-土地", "銷售額分析-其他固定資產",
            "進項金額-統一發票扣抵聯進貨及費用", "進項金額-統一發票扣抵聯固定資產",
            "進項金額-三聯式收銀機及電子發票扣抵聯進貨及費用",
            "進項金額-三聯式收銀機及電子發票扣抵聯固定資產",
            "進項金額-載有稅額之其他憑證進貨及費用", "進項金額-載有稅額之其他憑證固定資產",
            "進項金額-退出及折讓進貨及費用", "進項金額-退出及折讓固定資產",
            "進項金額-合計進貨及費用", "進項金額-合計固定資產",
            "進項稅額-統一發票扣抵聯進貨及費用", "進項稅額-統一發票扣抵聯固定資產",
            "進項稅額-三聯式收銀機及電子發票扣抵聯進貨及費用",
            "進項稅額-三聯式收銀機及電子發票扣抵聯固定資產",
            "進項稅額-載有稅額之其他憑證進貨及費用", "進項稅額-載有稅額之其他憑證固定資產",
            "進項稅額-退出及折讓進貨及費用", "進項稅額-退出及折讓固定資產",
            "進項稅額-合計進貨及費用", "進項稅額-合計固定資產",
            "進項總金額-進貨及費用", "進項總金額-固定資產",
            "兼營營業人不得扣抵比例", "兼營營業人得扣抵之進項稅額",
            "海關代徵營業稅繳納證扣抵聯進貨及費用金額",
            "海關代徵營業稅繳納證扣抵聯固定資產金額",
            "進口免稅貨物", "購買國外勞務給付額",
            "海關代徵營業稅繳納證扣抵聯進貨及費用稅額",
            "海關代徵營業稅繳納證扣抵聯固定資產稅額",
            "購買國外勞務營業稅額", "購買國外勞務應納稅額",
            "本期銷項稅額合計", "購買國外勞務應納稅額(稅額計算)", "特種稅額計算應納稅額",
            "中途歇業年底調整補徵應繳稅額", "稅額計算小計(1+3+4+5)",
            "得扣抵進項稅額合計", "上期累積留抵稅額", "中途歇業或年底調整應退稅額",
            "稅額計算小計(7+8+9)", "本期應實繳稅額", "本期申報留抵稅額",
            "得退稅限額合計", "本期應退稅額", "本期累積留抵稅額",
            "申報種類", "縣市別", "自行或委託辦理申報註記",
            "申報人身分證統一編號", "申報人姓名", "申報人電話區域碼", "申報人電話",
            "申報人電話分機", "代理申報人登錄(文)字號",
            "購買國外勞務-外國保險業再保費收入給付金額",
            "購買國外勞務-第11條各業專屬本業勞務給付金額",
            "購買國外勞務-其他給付金額",
            "購買國外勞務-外國保險業再保費收入稅額",
            "購買國外勞務-第11條各業專屬本業勞務稅額",
            "購買國外勞務-其他稅額",
            "銀行業保險業經營銀行保險本業收入5%銷售額",
            "銀行業保險業經營銀行保險本業收入5%稅額"
    };

    private static final Set<Integer> X_FIELDS = Set.of(
            1, 2, 3, 4, 5, 6, 7, 96, 97, 98, 99, 101, 102, 103);
    private static final Set<Integer> C_FIELDS = Set.of(100, 104);
    private static final Map<Integer, Integer> X_LENGTHS = Map.ofEntries(
            Map.entry(1, 1), Map.entry(2, 8), Map.entry(3, 8), Map.entry(4, 5),
            Map.entry(5, 1), Map.entry(6, 9), Map.entry(7, 1),
            Map.entry(96, 1), Map.entry(97, 1), Map.entry(98, 1),
            Map.entry(99, 10), Map.entry(101, 4), Map.entry(102, 11), Map.entry(103, 5));
    private static final Set<Integer> TAX_WIDTH_FIELDS = Set.of(
            15, 16, 17, 18, 19, 20, 33, 35, 37, 39, 41, 44, 46,
            60, 61, 62, 63, 64, 65, 66, 67, 68, 69, 73, 78, 79, 80, 81,
            82, 83, 84, 85, 86, 87, 88, 89, 90, 91, 92, 93, 94, 95,
            108, 109, 110, 112);
    /** 退回及折讓／退出及折讓欄（以負數登錄）；其餘人工金額不得為負。 */
    private static final Set<Integer> NEGATIVE_ALLOWED_FIELDS = Set.of(
            13, 19, 24, 30, 43, 44, 56, 57, 66, 67);
    private static final Set<Integer> BOOK_FIELDS = Set.of(14, 20, 82, 87, 88, 91, 92);
    private static final Set<Integer> COMPUTED_FIELDS = Set.of(
            25, 31, 45, 46, 47, 58, 59, 68, 69, 86, 90, 95);
    private static final Set<Integer> MANUAL_FIELDS = buildManualFields();

    private static Set<Integer> buildManualFields() {
        java.util.HashSet<Integer> s = new java.util.HashSet<>();
        for (int i = 9; i <= 13; i++) s.add(i);
        for (int i = 15; i <= 19; i++) s.add(i);
        for (int i = 50; i <= 57; i++) s.add(i);
        for (int i = 60; i <= 67; i++) s.add(i);
        s.add(70); s.add(71); s.add(93); s.add(94);
        return Set.copyOf(s);
    }

    /** 附件六 112 欄欄位表（集中定義供查核；長度皆依官方逐欄表，無推定）。 */
    public static final List<FieldDef> FIELD_DEFS = buildFieldDefs();

    private static List<FieldDef> buildFieldDefs() {
        if (FIELD_NAMES.length != 112) {
            throw new IllegalStateException("欄位名稱須為 112，實際 " + FIELD_NAMES.length);
        }
        List<FieldDef> defs = new ArrayList<>();
        Set<Integer> zeroFields = new java.util.HashSet<>();
        for (ZeroGroup g : ZeroGroup.values()) {
            zeroFields.addAll(g.fields());
        }
        for (int seq = 1; seq <= 112; seq++) {
            String attribute;
            int length;
            if (X_FIELDS.contains(seq)) {
                attribute = "X";
                length = X_LENGTHS.get(seq);
            } else if (C_FIELDS.contains(seq)) {
                attribute = "C";
                length = seq == 100 ? 12 : 50;
            } else if (seq == 8) {
                attribute = "9";
                length = 10;
            } else if (seq == 72) {
                attribute = "9";
                length = 3;
            } else {
                attribute = "S9";
                length = TAX_WIDTH_FIELDS.contains(seq) ? 10 : 12;
            }
            FieldSource source;
            if (seq <= 4) {
                source = FieldSource.DERIVED;
            } else if (BOOK_FIELDS.contains(seq)) {
                source = FieldSource.BOOK;
            } else if (COMPUTED_FIELDS.contains(seq)) {
                source = FieldSource.COMPUTED;
            } else if (zeroFields.contains(seq)) {
                source = FieldSource.MANUAL_ZERO_CONFIRM;
            } else {
                source = FieldSource.MANUAL;
            }
            defs.add(new FieldDef(seq, FIELD_NAMES[seq - 1], attribute, length, source));
        }
        return List.copyOf(defs);
    }

    /** 官方檔名：統一編號 + {@code .TET_U}。 */
    public static String fileName(String gui) {
        if (gui == null || !gui.trim().matches("\\d{8}")) {
            throw new BusinessException("營業人統一編號格式無效（須為 8 碼數字），無法產生 TET_U 檔名");
        }
        return gui.trim() + ".TET_U";
    }

    /**
     * 產生 TET_U 內容（一筆 112 欄記錄，{@code |} 分隔、CRLF 結尾）。
     * 任一驗證／勾稽失敗整批拒絕，不產生部分內容。
     */
    public String exportTetU(Vat401Data data, SupplementalInput supp) {
        if (data == null) {
            throw new BusinessException("401 申報資料不可為空");
        }
        if (supp == null) {
            throw new BusinessException("TET_U 人工補充輸入不可為空（分列與身分欄帳上無來源，須匯出時輸入）");
        }
        requireGui(data.gui());
        if (data.rocYear() < 100 || data.rocYear() > 200) {
            throw new BusinessException("申報民國年無效: " + data.rocYear());
        }
        if (data.biMonthlyPeriod() < 1 || data.biMonthlyPeriod() > 6) {
            throw new BusinessException("申報期別無效（須為 1~6 期）: " + data.biMonthlyPeriod());
        }
        // 帳上合計：非負、整元（分不為零拒絕，不四捨五入）
        long salesYuan = bookYuan(data.salesMinor(), "序號14 應稅銷售額合計（帳上銷售額）");
        long outputTaxYuan = bookYuan(data.outputVatMinor(), "序號20 應稅稅額合計（帳上銷項稅額）");
        long inputTaxYuan = bookYuan(data.deductibleInputVatMinor(),
                "序號87 得扣抵進項稅額合計（帳上可扣抵進項稅額）");
        long priorCreditYuan = bookYuan(data.priorCreditMinor(), "序號88 上期累積留抵稅額");
        long payableYuan = bookYuan(data.taxPayableMinor(), "序號91 本期應實繳稅額");
        long carryYuan = bookYuan(data.carryforwardMinor(), "序號92 本期申報留抵稅額");

        Identity id = validateIdentity(supp);
        Map<Integer, Long> manual = supp.manualAmountsMinor();
        for (Integer seq : manual.keySet()) {
            if (seq == null || seq < 1 || seq > 112) {
                throw new BusinessException("人工補充欄位序號無效: " + seq + "（須為 1-112）");
            }
            if (!MANUAL_FIELDS.contains(seq) && !isZeroField(seq)) {
                throw new BusinessException("序號" + seq + " " + FIELD_NAMES[seq - 1]
                        + " 為推導／帳上合計／計算欄，不得人工填寫覆寫");
            }
        }

        long[] yuan = new long[113]; // 1-based，金額／稅額整元

        // 應稅銷售額分列 9-13 勾稽 14；未填須歸類確認
        fillBreakdown(yuan, manual, List.of(9, 10, 11, 12, 13), supp.assignAllSalesToField(),
                List.of(9, 10, 11, 12), salesYuan, "應稅銷售額分列（序號9-13）", "序號14 應稅銷售額合計");
        // 應稅稅額分列 15-19 勾稽 20
        fillBreakdown(yuan, manual, List.of(15, 16, 17, 18, 19), supp.assignAllOutputTaxToField(),
                List.of(15, 16, 17, 18), outputTaxYuan, "應稅稅額分列（序號15-19）", "序號20 應稅稅額合計");
        yuan[14] = salesYuan;
        yuan[20] = outputTaxYuan;

        // 應為零欄位組：明示確認或逐欄填零；非零拒絕
        for (ZeroGroup group : ZeroGroup.values()) {
            boolean confirmed = supp.zeroConfirmedGroups().contains(group);
            for (int seq : group.fields()) {
                if (manual.containsKey(seq)) {
                    long v = manualYuan(manual, seq);
                    if (v != 0) {
                        throw new BusinessException("序號" + seq + " " + FIELD_NAMES[seq - 1]
                                + " 非零（" + v + " 元）：401 為專營應稅申報書，本系統 TET_U "
                                + "僅支援應為零之「" + group.label() + "」，非零屬 403／404 "
                                + "或其他申報範圍，整批拒絕（INTERNAL_ESTIMATE_ONLY）");
                    }
                    yuan[seq] = 0;
                } else if (confirmed) {
                    yuan[seq] = 0;
                } else {
                    throw new BusinessException("「" + group.label() + "」未人工明示確認為零"
                            + "（序號" + seq + " 未填）：未填分列不得默默補零，"
                            + "請確認為零後匯出（INTERNAL_ESTIMATE_ONLY）");
                }
            }
        }
        yuan[25] = yuan[22] + yuan[23] + yuan[24];
        yuan[31] = yuan[26] + yuan[27] + yuan[28] + yuan[29] + yuan[30];
        yuan[45] = yuan[32] + yuan[34] + yuan[36] + yuan[38] + yuan[40] + yuan[42] + yuan[43];
        yuan[46] = yuan[33] + yuan[35] + yuan[37] + yuan[39] + yuan[41] + yuan[44];
        yuan[47] = yuan[14] + yuan[21] + yuan[25] + yuan[31] + yuan[45];

        // 進項金額分列 50-57：帳上無合計來源，逐欄明示（含零）
        for (int seq = 50; seq <= 57; seq++) {
            if (!manual.containsKey(seq)) {
                throw new BusinessException("序號" + seq + " " + FIELD_NAMES[seq - 1]
                        + " 未人工填寫：進項金額帳上無來源，未填不得默默補零，"
                        + "請逐欄填寫（含明示為零）");
            }
            yuan[seq] = manualYuan(manual, seq);
        }
        yuan[58] = yuan[50] + yuan[52] + yuan[54] + yuan[56];
        yuan[59] = yuan[51] + yuan[53] + yuan[55] + yuan[57];

        // 進項稅額分列 60-67 勾稽 87（68+69；72-81 明示為零）
        fillBreakdown(yuan, manual, List.of(60, 61, 62, 63, 64, 65, 66, 67),
                supp.assignAllInputTaxToField(), List.of(60, 61, 62, 63, 64, 65),
                inputTaxYuan, "進項稅額分列（序號60-67）", "序號87 得扣抵進項稅額合計");
        yuan[68] = yuan[60] + yuan[62] + yuan[64] + yuan[66];
        yuan[69] = yuan[61] + yuan[63] + yuan[65] + yuan[67];
        if (yuan[68] + yuan[69] != inputTaxYuan) {
            throw new BusinessException("進項稅額分列合計（序號68+69）與序號87 得扣抵進項稅額合計"
                    + "勾稽不一致：分列合計 " + (yuan[68] + yuan[69]) + " 元、帳上合計 "
                    + inputTaxYuan + " 元，差額 " + ((yuan[68] + yuan[69]) - inputTaxYuan)
                    + " 元，整批拒絕");
        }

        // 進項總金額 70/71：逐欄明示，且不得小於得扣抵進項金額合計（推定勾稽，文件揭露）
        for (int seq : List.of(70, 71)) {
            if (!manual.containsKey(seq)) {
                throw new BusinessException("序號" + seq + " " + FIELD_NAMES[seq - 1]
                        + " 未人工填寫：進項總金額帳上無來源，未填不得默默補零，請明示填寫");
            }
            yuan[seq] = manualYuan(manual, seq);
        }
        if (yuan[70] < Math.max(yuan[58], 0) || yuan[71] < Math.max(yuan[59], 0)) {
            throw new BusinessException("進項總金額（序號70/71）小於得扣抵進項金額合計（序號58/59）："
                    + "序號70 " + yuan[70] + " 元對序號58 " + yuan[58] + " 元、序號71 "
                    + yuan[71] + " 元對序號59 " + yuan[59] + " 元，勾稽不一致，整批拒絕");
        }

        // 稅額計算 82-95
        yuan[82] = outputTaxYuan;
        yuan[86] = yuan[82] + yuan[83] + yuan[84] + yuan[85];
        yuan[87] = inputTaxYuan;
        yuan[88] = priorCreditYuan;
        yuan[90] = yuan[87] + yuan[88] + yuan[89];
        long computedPayable = Math.max(yuan[86] - yuan[90], 0);
        long computedCarry = Math.max(yuan[90] - yuan[86], 0);
        if (computedPayable != payableYuan || computedCarry != carryYuan) {
            throw new BusinessException("稅額計算勾稽不一致：序號86 小計 " + yuan[86]
                    + " 元、序號90 小計 " + yuan[90] + " 元推得應實繳 " + computedPayable
                    + " 元／申報留抵 " + computedCarry + " 元，與帳上應納 " + payableYuan
                    + " 元／留抵 " + carryYuan + " 元不符（差額 應納 "
                    + (computedPayable - payableYuan) + " 元、留抵 "
                    + (computedCarry - carryYuan) + " 元），整批拒絕");
        }
        yuan[91] = payableYuan;
        yuan[92] = carryYuan;
        // 93/94 退稅人工填（明示，含零）；95＝92−94
        for (int seq : List.of(93, 94)) {
            if (!manual.containsKey(seq)) {
                throw new BusinessException("序號" + seq + " " + FIELD_NAMES[seq - 1]
                        + " 未人工填寫：退稅欄未填不得默默補零，請明示填寫（含明示為零，"
                        + "此時序號92＝序號95＝本期留抵）");
            }
            yuan[seq] = manualYuan(manual, seq);
        }
        if (yuan[94] > yuan[93] || yuan[94] > yuan[92]) {
            throw new BusinessException("退稅勾稽不一致：序號94 本期應退稅額 " + yuan[94]
                    + " 元不得大於序號93 得退稅限額合計 " + yuan[93]
                    + " 元與序號92 本期申報留抵稅額 " + yuan[92] + " 元，整批拒絕");
        }
        yuan[95] = yuan[92] - yuan[94];

        // 組裝 112 欄
        String[] fields = new String[113];
        fields[1] = "1";
        fields[2] = "00000000";
        fields[3] = data.gui().trim();
        fields[4] = String.format(Locale.ROOT, "%03d%02d", data.rocYear(), data.biMonthlyPeriod() * 2);
        fields[5] = id.declarationCode();
        fields[6] = id.taxRegistrationNo();
        fields[7] = id.consolidatedCode();
        fields[8] = unsigned(id.invoiceCount(), 10, 8);
        for (int seq = 9; seq <= 95; seq++) {
            if (seq == 72) {
                fields[seq] = "000"; // 9(003) 不得扣抵比例，明示為零
            } else {
                fields[seq] = signed(yuan[seq], FIELD_DEFS.get(seq - 1).length(), seq);
            }
        }
        fields[96] = id.filingType();
        fields[97] = id.countyCode();
        fields[98] = id.selfOrAgentCode();
        fields[99] = id.declarantId();
        fields[100] = id.declarantName();
        fields[101] = id.phoneArea();
        fields[102] = id.phone();
        fields[103] = id.phoneExt();
        fields[104] = id.agentRegistrationNo();
        for (int seq = 105; seq <= 112; seq++) {
            fields[seq] = signed(yuan[seq], FIELD_DEFS.get(seq - 1).length(), seq);
        }

        StringBuilder sb = new StringBuilder();
        for (int seq = 1; seq <= 112; seq++) {
            if (seq > 1) {
                sb.append('|');
            }
            sb.append(fields[seq]);
        }
        sb.append("\r\n");
        return sb.toString();
    }

    /** 寫入指定檔案（UTF-8 無 BOM）。 */
    public void exportTetUToFile(Vat401Data data, SupplementalInput supp, Path targetFile)
            throws IOException {
        String content = exportTetU(data, supp);
        if (targetFile == null) {
            throw new BusinessException("匯出目標檔案路徑不可為空");
        }
        if (targetFile.getParent() != null) {
            Files.createDirectories(targetFile.getParent());
        }
        Files.write(targetFile, content.getBytes(StandardCharsets.UTF_8));
    }

    /** 寫入目錄，檔名為統編 + {@code .TET_U}，回傳實際路徑。 */
    public Path exportTetUToDirectory(Vat401Data data, SupplementalInput supp, Path directory)
            throws IOException {
        if (directory == null) {
            throw new BusinessException("匯出目錄不可為空");
        }
        Path target = directory.resolve(fileName(data == null ? null : data.gui()));
        exportTetUToFile(data, supp, target);
        return target;
    }

    /**
     * 解析 UI 人工補充文字（每行 {@code 鍵=值}，空行與 {@code #} 說明行略過）：
     * 身分欄鍵為序號 5、6、7、8、96、97、98、99、100、101、102、103、104；
     * 分列金額鍵為序號（元，退回／退出折讓以負數登錄）；歸類確認鍵
     * {@code 歸類銷售}／{@code 歸類銷項稅}／{@code 歸類進項稅}＝歸入序號；
     * 零確認鍵 {@code 確認零}＝{@link ZeroGroup} 名稱（逗號分隔，可多行）。
     * 解析錯誤指出行號；申報人個資不回顯於錯誤訊息。
     */
    public SupplementalInput parseSupplementalText(String text) {
        if (text == null || text.isBlank()) {
            throw new BusinessException("TET_U 人工補充輸入不可為空（分列與身分欄帳上無來源，須匯出時輸入）");
        }
        Map<String, String> identity = new LinkedHashMap<>();
        Map<Integer, Long> amounts = new LinkedHashMap<>();
        EnumSet<ZeroGroup> zeroGroups = EnumSet.noneOf(ZeroGroup.class);
        Integer assignSales = null;
        Integer assignOutput = null;
        Integer assignInput = null;
        String[] lines = text.split("\\R", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            String prefix = "第 " + (i + 1) + " 行：";
            int eq = line.indexOf('=');
            if (eq <= 0) {
                throw new BusinessException(prefix + "格式須為 鍵=值");
            }
            String key = line.substring(0, eq).trim();
            String value = line.substring(eq + 1).trim();
            switch (key) {
                case "5", "6", "7", "8", "96", "97", "98", "99", "100", "101", "102", "103", "104" -> {
                    if (identity.put(key, value) != null) {
                        throw new BusinessException(prefix + "序號" + key + " 重複填寫");
                    }
                }
                case "歸類銷售" -> assignSales = parseAssignField(value, prefix, key);
                case "歸類銷項稅" -> assignOutput = parseAssignField(value, prefix, key);
                case "歸類進項稅" -> assignInput = parseAssignField(value, prefix, key);
                case "確認零" -> {
                    for (String name : value.split("[,，]")) {
                        String n = name.trim().toUpperCase(Locale.ROOT);
                        if (n.isEmpty()) {
                            continue;
                        }
                        try {
                            zeroGroups.add(ZeroGroup.valueOf(n));
                        } catch (IllegalArgumentException e) {
                            throw new BusinessException(prefix + "確認零組別無效: " + name.trim()
                                    + "（可用：" + zeroGroupNames() + "）", e);
                        }
                    }
                }
                default -> {
                    int seq;
                    try {
                        seq = Integer.parseInt(key);
                    } catch (NumberFormatException e) {
                        throw new BusinessException(prefix + "鍵無效: " + key
                                + "（須為欄位序號、歸類銷售／歸類銷項稅／歸類進項稅或確認零）", e);
                    }
                    if (value.isEmpty()) {
                        throw new BusinessException(prefix + "序號" + seq + " 金額不可為空（元；明示為零請填 0）");
                    }
                    long minor;
                    try {
                        minor = MoneyUtil.toMinor(value);
                    } catch (RuntimeException e) {
                        throw new BusinessException(prefix + "序號" + seq + " 金額格式錯誤（元）", e);
                    }
                    if (amounts.put(seq, minor) != null) {
                        throw new BusinessException(prefix + "序號" + seq + " 重複填寫");
                    }
                }
            }
        }
        Long invoiceCount = null;
        if (identity.containsKey("8")) {
            try {
                invoiceCount = Long.parseLong(identity.get("8"));
            } catch (NumberFormatException e) {
                throw new BusinessException("序號8 使用發票份數格式錯誤（須為非負整數）", e);
            }
        }
        return new SupplementalInput(
                identity.get("5"), identity.get("6"), identity.get("7"), invoiceCount,
                amounts, zeroGroups, assignSales, assignOutput, assignInput,
                identity.get("96"), identity.get("97"), identity.get("98"),
                identity.get("99"), identity.get("100"), identity.get("101"),
                identity.get("102"), identity.get("103"), identity.get("104"));
    }

    private static String zeroGroupNames() {
        List<String> names = new ArrayList<>();
        for (ZeroGroup g : ZeroGroup.values()) {
            names.add(g.name());
        }
        return String.join("／", names);
    }

    private static Integer parseAssignField(String value, String prefix, String key) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new BusinessException(prefix + key + " 須為歸入欄位序號（整數）", e);
        }
    }

    private record Identity(String declarationCode, String taxRegistrationNo,
                            String consolidatedCode, long invoiceCount,
                            String filingType, String countyCode, String selfOrAgentCode,
                            String declarantId, String declarantName, String phoneArea,
                            String phone, String phoneExt, String agentRegistrationNo) {
    }

    private Identity validateIdentity(SupplementalInput supp) {
        String declaration = trim(supp.declarationCode());
        if (!"1".equals(declaration) && !"5".equals(declaration)) {
            throw new BusinessException("序號5 申報代號無效（須為 1 或 5）");
        }
        String taxReg = trim(supp.taxRegistrationNo());
        if (!taxReg.matches("\\d{9}")) {
            throw new BusinessException("序號6 稅籍編號格式無效（須為 9 位數字）");
        }
        String consolidated = trim(supp.consolidatedCode());
        if (!"0".equals(consolidated) && !"1".equals(consolidated) && !"2".equals(consolidated)) {
            throw new BusinessException("序號7 總繳代號無效（須為 0、1 或 2）");
        }
        if ("2".equals(consolidated)) {
            throw new BusinessException("序號7 總繳代號 2（各單位分別申報，稅額計算欄全零）"
                    + "與本系統帳上合計帶入不符，本批不支援，整批拒絕");
        }
        if (("1".equals(consolidated) && !"5".equals(declaration))
                || ("0".equals(consolidated) && !"1".equals(declaration))) {
            throw new BusinessException("序號5 申報代號與序號7 總繳代號不一致"
                    + "（總繳代號 0 申報代號須為 1；總繳代號 1 申報代號須為 5）");
        }
        if (supp.invoiceCount() == null) {
            throw new BusinessException("序號8 使用發票份數未人工填寫（必填，未填不得默默補零）");
        }
        if (supp.invoiceCount() < 0) {
            throw new BusinessException("序號8 使用發票份數不可為負");
        }
        String filingType = trim(supp.filingType());
        if ("2".equals(filingType)) {
            throw new BusinessException("序號96 申報種類 2（按月申報）與本系統雙月期組裝不符，"
                    + "本批僅支援 1（按期申報），整批拒絕");
        }
        if (!"1".equals(filingType)) {
            throw new BusinessException("序號96 申報種類無效（須為 1 按期申報）");
        }
        String county = trim(supp.countyCode()).toUpperCase(Locale.ROOT);
        if (!COUNTY_CODES.contains(county)) {
            throw new BusinessException("序號97 縣市別代號無效（須為附件七字母代號："
                    + "A臺北 B臺中 C基隆 D臺南 E高雄 F新北 G宜蘭 H桃園 I嘉義市 J新竹縣 "
                    + "K苗栗 M南投 N彰化 O新竹市 P雲林 Q嘉義縣 T屏東 U花蓮 V臺東 "
                    + "W金門 X澎湖 Z連江）");
        }
        String selfOrAgent = trim(supp.selfOrAgentCode());
        if (!"1".equals(selfOrAgent) && !"2".equals(selfOrAgent)) {
            throw new BusinessException("序號98 自行或委託辦理申報註記無效（須為 1 自行或 2 委任）");
        }
        // 申報人個資：僅驗格式，錯誤訊息不回顯值
        String declarantId = trim(supp.declarantId()).toUpperCase(Locale.ROOT);
        if (!declarantId.matches("[A-Z0-9]{10}")) {
            throw new BusinessException("序號99 申報人身分證統一編號格式無效（須為 10 位文數字）");
        }
        String declarantName = trim(supp.declarantName());
        requireText(declarantName, 100, 12, true);
        String phoneArea = trim(supp.declarantPhoneArea());
        if (!phoneArea.matches("\\d{1,4}")) {
            throw new BusinessException("序號101 申報人電話區域碼格式無效（須為 1-4 位數字）");
        }
        String phone = trim(supp.declarantPhone());
        if (!phone.matches("\\d{1,11}")) {
            throw new BusinessException("序號102 申報人電話格式無效（須為 1-11 位數字）");
        }
        String phoneExt = trim(supp.declarantPhoneExt());
        if (!phoneExt.isEmpty() && !phoneExt.matches("\\d{1,5}")) {
            throw new BusinessException("序號103 申報人電話分機格式無效（須為 1-5 位數字或空白）");
        }
        String agentNo = trim(supp.agentRegistrationNo());
        if ("1".equals(selfOrAgent) && !agentNo.isEmpty()) {
            throw new BusinessException("序號98 為自行申報（1）時，序號104 代理申報人登錄（文）字號須留空白");
        }
        if ("2".equals(selfOrAgent)) {
            requireText(agentNo, 104, 50, true);
        } else if (!agentNo.isEmpty()) {
            requireText(agentNo, 104, 50, false);
        }
        return new Identity(declaration, taxReg, consolidated, supp.invoiceCount(),
                filingType, county, selfOrAgent, declarantId, declarantName,
                phoneArea, phone, phoneExt, agentNo);
    }

    /** C 欄文字驗證：必填／長度／不得含分隔符與換行（不回顯值）。 */
    private static void requireText(String value, int seq, int maxLength, boolean required) {
        if (value.isEmpty()) {
            if (required) {
                throw new BusinessException("序號" + seq + " " + FIELD_NAMES[seq - 1] + " 不可為空");
            }
            return;
        }
        if (value.length() > maxLength) {
            throw new BusinessException("序號" + seq + " " + FIELD_NAMES[seq - 1]
                    + " 超過最大長度 " + maxLength + "，拒絕截斷匯出");
        }
        if (value.indexOf('|') >= 0 || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            throw new BusinessException("序號" + seq + " " + FIELD_NAMES[seq - 1]
                    + " 不得含分隔符號或換行");
        }
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    private static boolean isZeroField(int seq) {
        for (ZeroGroup g : ZeroGroup.values()) {
            if (g.fields().contains(seq)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 分列填寫與勾稽：逐欄明示時合計須等於帳上合計；全未填時須歸類確認
     * 全數歸入某一類（其餘欄位依確認為零）；部分填寫拒絕（不得默默補零）。
     */
    private void fillBreakdown(long[] yuan, Map<Integer, Long> manual, List<Integer> fields,
                               Integer assignTo, List<Integer> assignable, long bookYuan,
                               String groupLabel, String totalLabel) {
        long filled = fields.stream().filter(manual::containsKey).count();
        if (filled == 0) {
            if (assignTo == null) {
                throw new BusinessException(groupLabel + "未人工填寫分列：未填分列不得默默補零，"
                        + "請逐欄填寫，或人工確認全數歸入某一類（歸類序號 "
                        + assignable + "）後匯出");
            }
            if (!assignable.contains(assignTo)) {
                throw new BusinessException(groupLabel + "歸類序號無效: " + assignTo
                        + "（須為 " + assignable + " 之一）");
            }
            for (int seq : fields) {
                yuan[seq] = seq == assignTo ? bookYuan : 0;
            }
            return;
        }
        if (filled < fields.size()) {
            List<Integer> missing = fields.stream().filter(s -> !manual.containsKey(s)).toList();
            throw new BusinessException(groupLabel + "分列未填完整（缺序號 " + missing
                    + "）：未填欄位不得默默補零，請逐欄明示（含明示為零）");
        }
        if (assignTo != null) {
            throw new BusinessException(groupLabel + "已逐欄填寫分列，不得同時指定歸類確認");
        }
        long sum = 0;
        for (int seq : fields) {
            yuan[seq] = manualYuan(manual, seq);
            sum += yuan[seq];
        }
        if (sum != bookYuan) {
            throw new BusinessException(groupLabel + "合計與" + totalLabel + "勾稽不一致："
                    + "分列合計 " + sum + " 元、帳上合計 " + bookYuan
                    + " 元，差額 " + (sum - bookYuan) + " 元，整批拒絕");
        }
    }

    /** 帳上合計（分→整元）：負數或非整元拒絕。 */
    private static long bookYuan(long minor, String label) {
        if (minor < 0) {
            throw new BusinessException(label + "不可為負（" + minor + " 分）");
        }
        return wholeYuan(minor, label);
    }

    /** 人工金額（分→整元）：非整元拒絕；非退回／退出欄不得為負。 */
    private static long manualYuan(Map<Integer, Long> manual, int seq) {
        Long minor = manual.get(seq);
        if (minor == null) {
            throw new BusinessException("序號" + seq + " " + FIELD_NAMES[seq - 1] + " 未人工填寫");
        }
        String label = "序號" + seq + " " + FIELD_NAMES[seq - 1];
        long yuan = wholeYuan(minor, label);
        if (yuan < 0 && !NEGATIVE_ALLOWED_FIELDS.contains(seq)) {
            throw new BusinessException(label + " 不可為負（" + yuan
                    + " 元；僅退回及折讓／退出及折讓欄以負數登錄）");
        }
        return yuan;
    }

    private static long wholeYuan(long minor, String label) {
        if (minor % 100 != 0) {
            throw new BusinessException(label + " 非整元（" + minor
                    + " 分）：TET_U 金額以整元登錄，拒絕匯出且不四捨五入，"
                    + "請先核對帳上金額（INTERNAL_ESTIMATE_ONLY）");
        }
        return minor / 100;
    }

    private static void requireGui(String gui) {
        if (gui == null || !gui.trim().matches("\\d{8}")) {
            throw new BusinessException("營業人統一編號格式無效（須為 8 碼數字）: " + gui);
        }
        if (!new TaiwanTaxComplianceService().isValidGuiNumber(gui.trim())) {
            throw new BusinessException("營業人統一編號未通過檢查碼驗證: " + gui.trim());
        }
    }

    /** S9 overpunch：左補零至欄寬，最後一位以正負號字元表示。 */
    static String signed(long yuan, int width, int seq) {
        String digits = Long.toString(Math.abs(yuan));
        if (digits.length() > width) {
            throw new BusinessException("序號" + seq + " " + FIELD_NAMES[seq - 1]
                    + " 金額 " + yuan + " 元超過欄寬 S9(" + width + ")，拒絕截斷匯出");
        }
        String padded = "0".repeat(width - digits.length()) + digits;
        int last = padded.charAt(width - 1) - '0';
        char overpunch = yuan < 0 ? "}JKLMNOPQR".charAt(last) : "{ABCDEFGHI".charAt(last);
        return padded.substring(0, width - 1) + overpunch;
    }

    /** 9 屬性數字欄：左補零。 */
    private static String unsigned(long value, int width, int seq) {
        String digits = Long.toString(value);
        if (digits.length() > width) {
            throw new BusinessException("序號" + seq + " " + FIELD_NAMES[seq - 1]
                    + " 超過欄寬 9(" + width + ")，拒絕截斷匯出");
        }
        return "0".repeat(width - digits.length()) + digits;
    }
}
