package com.ledger.service;

import com.ledger.exception.BusinessException;
import com.ledger.service.TaxExportService.WithholdingRow;
import com.ledger.util.MoneyUtil;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 扣繳官方分隔符號格式匯出器（T 批，2026-12-19）。
 *
 * <p><b>格式來源：</b>財政部財政資訊中心 2026-12-10 公告之
 * 《綜合所得稅資料電子申報作業要點》115 年 12 月修正版（公告與要點
 * 全文附件已實際開啟逐欄核對）：第二章第一節參作業規定（不定長
 * 分隔符號格式、Unicode UTF-8、各欄以直線 {@code |} 分隔、空值欄
 * 分隔符相連）、參三一般所得資料（32 欄位項次／31 個分隔符）、
 * 參四各類所得申報書資料（26 欄）、參五申報單位基本資料（18 欄）、
 * 參六事務所或受任申報單位基本資料（至多 1 筆、無委任免填）、
 * 各欄項內容及審核原則說明、附件 2 稽徵機關代號表、附件 3
 * 執行業務者業別／必要費用別代號表、附件 4 扣免繳所得資料種類
 * 一覽表（所得類別／格式代號／所得註記）。欄位表集中於
 * {@link #INCOME_FIELD_DEFS}／{@link #DECLARATION_FIELD_DEFS}／
 * {@link #UNIT_FIELD_DEFS}，屬性與最大字元數皆依要點、無推定欄位。</p>
 *
 * <p><b>定位（不可退化）：</b>{@value #OFFICIAL_POSITIONING}
 * 與現行自訂扣繳 CSV／固定格式並存，不取代；營所稅維持未對照。</p>
 *
 * <p><b>範圍與設計預設（文件揭露，見 docs/tax-and-regulation-note.md
 * §2.6）：</b>限一般所得資料紀錄＋各類所得申報書資料＋申報單位
 * 基本資料。事務所／受任紀錄依要點無委任免填：本匯出器預設不
 * 輸出，人工明示委任（{@code 單位.委任=Y} 或 {@code 事務所.*} 鍵）
 * 明示拒絕（委任申報不在本批範圍），不默默略過。股利（54C／54F／
 * 54R 等股利憑單紀錄）、員工分紅（50E／50H 員工分紅所得資料）、
 * 執行業務網紅（9AI 專用紀錄）、跨境電子勞務／勞務報酬（98A／98B、
 * 99A／99B）、信託紀錄明示拒絕；{@code DIVIDEND} 類別在此匯出器
 * 拒絕並指出原因，自訂格式維持可用。{@code COMMISSION}（佣金）在
 * 要點附件 4 扣免繳所得資料種類一覽表與附件 3 給付項目代號表
 * 均無對應格式代號（要點全文無「佣金」格式），對照不到、明示
 * 拒絕，不得推定歸入其他所得（92）等代號，自訂格式維持可用。</p>
 *
 * <p>白名單類別→所得格式代號逐類對照附件 4 寫死於
 * {@link #CATEGORY_VARIANTS}；一類對多碼（租賃依房屋／土地／固定
 * 資產別、利息依種類、權利金 53 與稿費 9B、競技獎金政府舉辦與否、
 * 薪資一般與大陸地區）須人工以 {@code 代號.<類別>=<格式+註記>}
 * 明示，未明示整批拒絕，不得推定。住宅轉租租賃（51Q／51R／51M，
 * 共用欄二給付月數／每月租金／分段金額語意特殊）與短期票券舊制
 * （52D）明示拒絕不支援。人工補充輸入鍵=值、解析在服務層
 * （比照 S 批）；所得人地址／TIN 等個資不存 DB、不寫 log、
 * 錯誤訊息不回顯其值。申報書件數／給付總額／扣繳稅額由逐筆
 * 推導（依所得類別／類別區分／國內國外／個人非個人分組），
 * 人工得填預期合計勾稽，不一致整批拒絕並指出差額；推導欄
 * 不得人工覆寫（未知鍵拒絕）；欄寬超限拒絕不截斷；金額非整元
 * 拒絕不四捨五入；固定空值欄依要點輸出空值。</p>
 *
 * <p>已知口徑：居住者與非居住者資料依要點分檔（非居住者以給付
 * 日期命名），同批混列拒絕；非居住者同批須同一給付日期。紀錄
 * 順序為所得資料、申報書資料、申報單位基本資料；每筆記錄以
 * CRLF 結尾（要點未明示換行字元，本系統採 CRLF 並揭露）。
 * 稽徵機關代號（附件 2）、執行業務業別代號（附件 3）、居住地國
 * 或地區代碼（附件 41）、租稅協定代碼（附件 42）僅驗格式，
 * 未逐一寫死全表，官方申報軟體檢核不在範圍。</p>
 */
public class WithholdingOfficialExportService {

    /** 官方分隔符號格式定位文字（UI 摘要與文件載明；檔案本身依官方格式無檔頭列）。 */
    public static final String OFFICIAL_POSITIONING =
            "扣繳分隔符號格式已對照財政部財政資訊中心《綜合所得稅資料電子申報作業要點》"
            + "115 年 12 月修正版（一般所得資料 32 欄＋各類所得申報書資料＋申報單位基本資料）；"
            + "仍非申報本身，官方申報軟體檢核與遞送不在本系統範圍，"
            + "僅供內部試算（INTERNAL_ESTIMATE_ONLY），正式申報須在財政部／國稅局官方申報系統辦理。"
            + "股利、員工分紅、跨境電子勞務、信託與委任申報不在本匯出器範圍；營所稅維持未對照。";

    /** 欄位來源分類。 */
    public enum FieldSource {
        DERIVED, BOOK, MANUAL, FIXED_EMPTY, COMPUTED
    }

    /** 要點逐欄定義（紀錄別、欄位項次、欄項名稱、屬性、最大字元數、來源）。 */
    public record FieldDef(String recordType, int seq, String name, String attribute,
                           int maxLength, FieldSource source) {
    }

    /**
     * 所得格式代號對照（附件 4）：{@code code} 為人工明示值
     * （格式 2 碼＋所得註記，註記空值時僅格式），{@code format}
     * 為欄位項次 5 所得格式、{@code note} 為項次 4 所得註記
     * （空字串＝空值），{@code declarationCategory}／
     * {@code categoryDivision} 為申報書所得類別／類別區分
     * （區分空字串＝固定空值）。
     */
    public record Variant(String code, String format, String note,
                          String declarationCategory, String categoryDivision, String label) {
    }

    /**
     * 人工補充輸入（匯出時輸入，不存 DB）：鍵=值對照，鍵清單見
     * {@link #parseSupplementalText(String)}。個資值不回顯於錯誤訊息。
     */
    public record SupplementalInput(Map<String, String> values) {
        public SupplementalInput {
            values = values == null ? Map.of() : Map.copyOf(values);
        }
    }

    /** 匯出結果：內容、官方檔名與勾稽摘要（金額整元）。 */
    public record ExportResult(String content, String fileName, int rowCount,
                               int declarationGroupCount, long grossYuan,
                               long withheldYuan, long netYuan) {
    }

    private static Variant v(String code, String format, String note,
                             String declCat, String division, String label) {
        return new Variant(code, format, note, declCat, division, label);
    }

    /**
     * 白名單 9 類→所得格式代號對照（附件 4 扣免繳所得資料種類
     * 一覽表逐類核對寫死）。DIVIDEND／COMMISSION 無支援代號
     * （空對照，匯出時明示拒絕並指出原因）。
     */
    public static final Map<String, Map<String, Variant>> CATEGORY_VARIANTS = buildVariants();

    private static Map<String, Map<String, Variant>> buildVariants() {
        Map<String, Map<String, Variant>> m = new LinkedHashMap<>();
        m.put("SALARY", Map.of(
                "50", v("50", "50", "", "3", "", "一般薪資所得"),
                "50C", v("50C", "50", "C", "3", "", "大陸地區薪資所得")));
        m.put("RENT", Map.of(
                "51", v("51", "51", "", "5", "1", "固定資產租賃所得-房屋租賃"),
                "51I", v("51I", "51", "I", "5", "1", "固定資產租賃所得-其他"),
                "51J", v("51J", "51", "J", "5", "1", "非固定資產租賃所得-債券租借"),
                "51K", v("51K", "51", "K", "5", "1", "非固定資產租賃所得-其他"),
                "51L", v("51L", "51", "L", "5", "1", "固定資產租賃所得-土地租賃")));
        m.put("PROFESSIONAL", Map.of(
                "9A", v("9A", "9A", "", "2", "1", "執行業務所得")));
        m.put("ROYALTY", Map.of(
                "53", v("53", "53", "", "5", "2", "權利金所得"),
                "9B", v("9B", "9B", "", "2", "2", "稿費所得（版稅、樂譜、作曲、編劇、漫畫及講演之鐘點費等）")));
        m.put("COMMISSION", Map.of());
        m.put("INTEREST", Map.of(
                "52H", v("52H", "52", "H", "4", "", "短期票券利息所得（發票日在 99/1/1 以後）"),
                "5A", v("5A", "5A", "", "4", "", "金融業利息所得（可享受儲蓄投資特別扣除）"),
                "5B", v("5B", "5B", "", "4", "", "其他利息所得（不可享受儲蓄投資特別扣除）"),
                "5C", v("5C", "5C", "D", "4", "", "公債、公司債或金融債券利息所得（分離課稅）"),
                "60", v("60", "60", "D", "4", "", "資產基礎證券受益證券分配之利息所得（分離課稅）"),
                "61", v("61", "61", "D", "4", "", "附條件交易之利息所得（分離課稅）")));
        m.put("COMPETITION_PRIZE", Map.of(
                "91", v("91", "91", "", "8", "", "競技、競賽獎金及非政府舉辦之機會中獎獎金"),
                "91D", v("91D", "91", "D", "8", "", "政府舉辦之機會中獎獎金（分離課稅）")));
        m.put("RETIREMENT_SEVERANCE", Map.of(
                "93", v("93", "93", "", "9", "", "退職所得")));
        m.put("DIVIDEND", Map.of());
        return Map.copyOf(m);
    }

    /** 明示拒絕之代號與原因（專用紀錄格式／特殊共用欄語意，不在本批範圍）。 */
    private static final Map<String, Map<String, String>> REJECTED_VARIANTS = Map.of(
            "SALARY", Map.of(
                    "50E", "員工分紅所得（不含分配現金）屬員工分紅所得資料專用紀錄格式",
                    "50H", "大陸地區員工分紅屬員工分紅所得資料專用紀錄格式"),
            "RENT", Map.of(
                    "51Q", "符合住宅法第15條規定住宅經由社會福利團體轉租者，共用欄二（給付月數／每月租金）語意特殊",
                    "51R", "符合住宅法第23條規定住宅經由主管機關租屋服務事業轉租者，共用欄二語意特殊",
                    "51M", "符合租賃住宅市場發展及管理條例第17條規定住宅經由包租業轉租者，共用欄二分段金額語意特殊"),
            "PROFESSIONAL", Map.of(
                    "9AI", "執行業務（網紅）所得屬專用紀錄格式（9AI，115 年度所得起適用）"),
            "INTEREST", Map.of(
                    "52D", "短期票券利息（發票日在 98/12/31 以前）屬舊制分離課稅"),
            "DIVIDEND", Map.of(
                    "54", "86 年度或以前年度股利或盈餘屬股利憑單紀錄",
                    "54C", "87 年度或以後年度股利憑單屬股利憑單紀錄",
                    "54F", "非居住者股利或盈餘屬股利憑單紀錄",
                    "54R", "適用產業創新條例第23條之1規定計算之營利所得屬股利憑單紀錄",
                    "54Y", "其他營利所得屬股利憑單紀錄"));

    /** 一般所得資料 32 欄（參三；序號對應審核原則說明編號 1-26）。 */
    public static final List<FieldDef> INCOME_FIELD_DEFS = List.of(
            new FieldDef("一般所得資料", 1, "稽徵機關代號", "X", 3, FieldSource.MANUAL),
            new FieldDef("一般所得資料", 2, "檔案識別碼/流水號", "X", 8, FieldSource.DERIVED),
            new FieldDef("一般所得資料", 3, "扣繳單位或營利事業統一編號", "X", 8, FieldSource.BOOK),
            new FieldDef("一般所得資料", 4, "所得註記", "X", 1, FieldSource.DERIVED),
            new FieldDef("一般所得資料", 5, "所得格式", "X", 2, FieldSource.DERIVED),
            new FieldDef("一般所得資料", 6, "所得人統一編(證)號", "X", 10, FieldSource.BOOK),
            new FieldDef("一般所得資料", 7, "證號別", "X", 1, FieldSource.MANUAL),
            new FieldDef("一般所得資料", 8, "扣繳憑單給付總額", "9", 12, FieldSource.BOOK),
            new FieldDef("一般所得資料", 9, "扣繳憑單扣繳稅額", "9", 12, FieldSource.BOOK),
            new FieldDef("一般所得資料", 10, "扣繳憑單給付淨額", "9", 12, FieldSource.COMPUTED),
            new FieldDef("一般所得資料", 11, "代號或帳號/租賃房屋稅籍編號/執行業務業別/必要費用別", "X", 12, FieldSource.MANUAL),
            new FieldDef("一般所得資料", 12, "空白", "X", 0, FieldSource.FIXED_EMPTY),
            new FieldDef("一般所得資料", 13, "空白", "X", 0, FieldSource.FIXED_EMPTY),
            new FieldDef("一般所得資料", 14, "軟體註記", "X", 1, FieldSource.FIXED_EMPTY),
            new FieldDef("一般所得資料", 15, "錯誤註記", "X", 1, FieldSource.MANUAL),
            new FieldDef("一般所得資料", 16, "所得給付年度", "X", 3, FieldSource.DERIVED),
            new FieldDef("一般所得資料", 17, "所得人姓名/名稱", "E", 50, FieldSource.BOOK),
            new FieldDef("一般所得資料", 18, "所得人地址", "E", 100, FieldSource.MANUAL),
            new FieldDef("一般所得資料", 19, "所得所屬期間", "X", 10, FieldSource.MANUAL),
            new FieldDef("一般所得資料", 20, "依勞工/軍教及政務人員退撫相關法令提撥繳納不計入薪資課稅之金額", "9", 12, FieldSource.MANUAL),
            new FieldDef("一般所得資料", 21, "空白/土地地段(51L共用欄二)", "X", 19, FieldSource.MANUAL),
            new FieldDef("一般所得資料", 22, "空白/土地地號(51L共用欄二)", "X", 9, FieldSource.MANUAL),
            new FieldDef("一般所得資料", 23, "空白", "X", 0, FieldSource.FIXED_EMPTY),
            new FieldDef("一般所得資料", 24, "空白", "X", 0, FieldSource.FIXED_EMPTY),
            new FieldDef("一般所得資料", 25, "扣抵稅額註記", "X", 1, FieldSource.FIXED_EMPTY),
            new FieldDef("一般所得資料", 26, "憑單填發方式", "X", 1, FieldSource.MANUAL),
            new FieldDef("一般所得資料", 27, "是否滿183天", "X", 1, FieldSource.MANUAL),
            new FieldDef("一般所得資料", 28, "居住地國或地區代碼", "X", 2, FieldSource.MANUAL),
            new FieldDef("一般所得資料", 29, "租稅協定代碼", "X", 2, FieldSource.MANUAL),
            new FieldDef("一般所得資料", 30, "空白", "X", 0, FieldSource.FIXED_EMPTY),
            new FieldDef("一般所得資料", 31, "檔案製作日期/非居住者給付月日", "X", 4, FieldSource.DERIVED),
            new FieldDef("一般所得資料", 32, "稅務識別碼(TIN)", "X", 30, FieldSource.MANUAL));

    /** 各類所得申報書資料 26 欄（參四）。 */
    public static final List<FieldDef> DECLARATION_FIELD_DEFS = List.of(
            new FieldDef("各類所得申報書資料", 1, "稽徵機關代號", "X", 3, FieldSource.MANUAL),
            new FieldDef("各類所得申報書資料", 2, "流水號", "X", 8, FieldSource.DERIVED),
            new FieldDef("各類所得申報書資料", 3, "申報單位統一編號", "X", 8, FieldSource.BOOK),
            new FieldDef("各類所得申報書資料", 4, "資料區分", "X", 1, FieldSource.DERIVED),
            new FieldDef("各類所得申報書資料", 5, "國內國外", "X", 1, FieldSource.DERIVED),
            new FieldDef("各類所得申報書資料", 6, "個人/非個人", "X", 1, FieldSource.DERIVED),
            new FieldDef("各類所得申報書資料", 7, "所得類別", "X", 1, FieldSource.DERIVED),
            new FieldDef("各類所得申報書資料", 8, "類別區分", "X", 1, FieldSource.DERIVED),
            new FieldDef("各類所得申報書資料", 9, "扣繳憑單張數", "9", 9, FieldSource.COMPUTED),
            new FieldDef("各類所得申報書資料", 10, "扣繳憑單給付總額", "9", 14, FieldSource.COMPUTED),
            new FieldDef("各類所得申報書資料", 11, "扣繳憑單扣繳總額", "9", 14, FieldSource.COMPUTED),
            new FieldDef("各類所得申報書資料", 12, "扣繳單位稅籍編號", "X", 9, FieldSource.MANUAL),
            new FieldDef("各類所得申報書資料", 13, "列印位置", "X", 1, FieldSource.MANUAL),
            new FieldDef("各類所得申報書資料", 14, "申報單位房屋稅籍編號", "X", 12, FieldSource.MANUAL),
            new FieldDef("各類所得申報書資料", 15, "錯誤註記", "X", 1, FieldSource.MANUAL),
            new FieldDef("各類所得申報書資料", 16, "資料年度", "X", 3, FieldSource.DERIVED),
            new FieldDef("各類所得申報書資料", 17, "檔案製作日期", "X", 7, FieldSource.MANUAL),
            new FieldDef("各類所得申報書資料", 18, "起始流水號", "X", 8, FieldSource.DERIVED),
            new FieldDef("各類所得申報書資料", 19, "結束流水號", "X", 8, FieldSource.DERIVED),
            new FieldDef("各類所得申報書資料", 20, "稅額扣抵比率", "9", 5, FieldSource.FIXED_EMPTY),
            new FieldDef("各類所得申報書資料", 21, "分配次數", "9", 2, FieldSource.FIXED_EMPTY),
            new FieldDef("各類所得申報書資料", 22, "除權息日期", "X", 7, FieldSource.FIXED_EMPTY),
            new FieldDef("各類所得申報書資料", 23, "薪資提撥不計入課稅金額合計", "9", 14, FieldSource.COMPUTED),
            new FieldDef("各類所得申報書資料", 24, "股利或盈餘抵繳稅額", "9", 14, FieldSource.FIXED_EMPTY),
            new FieldDef("各類所得申報書資料", 25, "空白", "9", 0, FieldSource.FIXED_EMPTY),
            new FieldDef("各類所得申報書資料", 26, "來源標籤", "X", 1, FieldSource.MANUAL));

    /** 申報單位基本資料 18 欄（參五；流水號固定空值、資料區分固定 1）。 */
    public static final List<FieldDef> UNIT_FIELD_DEFS = List.of(
            new FieldDef("申報單位基本資料", 1, "稽徵機關代號", "X", 3, FieldSource.MANUAL),
            new FieldDef("申報單位基本資料", 2, "流水號", "X", 0, FieldSource.FIXED_EMPTY),
            new FieldDef("申報單位基本資料", 3, "申報單位統一編號", "X", 8, FieldSource.BOOK),
            new FieldDef("申報單位基本資料", 4, "資料區分", "X", 1, FieldSource.DERIVED),
            new FieldDef("申報單位基本資料", 5, "申報單位名稱", "C", 50, FieldSource.BOOK),
            new FieldDef("申報單位基本資料", 6, "申報單位地址", "C", 26, FieldSource.MANUAL),
            new FieldDef("申報單位基本資料", 7, "扣繳義務人名稱", "C", 50, FieldSource.MANUAL),
            new FieldDef("申報單位基本資料", 8, "聯絡人姓名", "C", 20, FieldSource.MANUAL),
            new FieldDef("申報單位基本資料", 9, "聯絡電話", "X", 15, FieldSource.MANUAL),
            new FieldDef("申報單位基本資料", 10, "申報單位電子郵件信箱帳號", "X", 30, FieldSource.MANUAL),
            new FieldDef("申報單位基本資料", 11, "申報單位稅籍編號", "X", 9, FieldSource.MANUAL),
            new FieldDef("申報單位基本資料", 12, "總分支機構註記", "X", 1, FieldSource.MANUAL),
            new FieldDef("申報單位基本資料", 13, "申報次數", "9", 2, FieldSource.MANUAL),
            new FieldDef("申報單位基本資料", 14, "重複申報原因", "X", 2, FieldSource.MANUAL),
            new FieldDef("申報單位基本資料", 15, "上市櫃公司註記", "X", 1, FieldSource.MANUAL),
            new FieldDef("申報單位基本資料", 16, "金融機構註記", "X", 1, FieldSource.MANUAL),
            new FieldDef("申報單位基本資料", 17, "事務所/受任申報單位或檔案識別碼註記", "X", 1, FieldSource.DERIVED),
            new FieldDef("申報單位基本資料", 18, "負責人姓名", "C", 20, FieldSource.MANUAL));

    private static final Set<String> GLOBAL_KEYS = Set.of(
            "稽徵機關代號", "檔案識別碼", "起始流水號", "檔案製作日期", "憑單填發方式");
    private static final Set<String> UNIT_KEYS = Set.of(
            "單位.地址", "單位.扣繳義務人名稱", "單位.聯絡人姓名", "單位.聯絡電話",
            "單位.電子郵件", "單位.稅籍編號", "單位.總分支註記", "單位.申報次數",
            "單位.重複申報原因", "單位.上市櫃註記", "單位.金融機構註記",
            "單位.負責人姓名", "單位.委任");
    private static final Set<String> DECLARATION_KEYS = Set.of(
            "申報書.稅籍編號", "申報書.列印位置", "申報書.房屋稅籍編號",
            "申報書.錯誤註記", "申報書.來源標籤", "申報書.預期件數",
            "申報書.預期給付總額", "申報書.預期扣繳稅額");
    private static final Pattern ROW_KEY = Pattern.compile(
            "^列(\\d+)\\.(證號別|地址|所屬期間|憑單填發方式|錯誤註記|滿183天|"
                    + "居住地代碼|協定代碼|TIN|共用代號|提撥金額|土地地段|土地地號)$");
    private static final Pattern CODE_KEY = Pattern.compile("^代號\\.([A-Z_]+)$");
    private static final Set<String> ID_TYPES = Set.of(
            "0", "1", "3", "4", "5", "6", "7", "8", "9", "A");
    private static final Set<String> RESIDENT_ID_TYPES = Set.of("0", "1", "3", "4", "A");
    private static final Set<String> INDIVIDUAL_ID_TYPES = Set.of("0", "3", "5", "7", "9", "A");

    /**
     * 解析 UI 人工補充文字（每行 {@code 鍵=值}，空行與 {@code #}
     * 說明行略過；值可為空表示明示空值）。鍵清單：
     * 全域 {@code 稽徵機關代號／檔案識別碼（可空）／起始流水號／
     * 檔案製作日期（民國yyyMMdd）／憑單填發方式（1免填發2電子3紙本，
     * 全批預設）}；類別代號 {@code 代號.<白名單類別>=<格式+註記>}；
     * 逐筆（列號與扣繳多筆輸入順序一致，1 起算）
     * {@code 列N.證號別／地址／所屬期間（yyyMMyyyMM）／憑單填發方式／
     * 錯誤註記（可空）／滿183天（Y/N）／居住地代碼／協定代碼（可空）／
     * TIN（無填NOTIN）／共用代號（房屋稅籍編號／業別代號／必要費用別／
     * 代號或帳號）／提撥金額（元，薪資）／土地地段／土地地號（51L）}；
     * 申報書 {@code 申報書.稅籍編號／列印位置（可空）／房屋稅籍編號／
     * 錯誤註記（可空）／來源標籤（T磁帶C光碟片）／預期件數／
     * 預期給付總額（元）／預期扣繳稅額（元）}；
     * 單位 {@code 單位.地址／扣繳義務人名稱／聯絡人姓名／聯絡電話／
     * 電子郵件（可空）／稅籍編號／總分支註記（Y/N/空）／申報次數／
     * 重複申報原因（01/02/空）／上市櫃註記（Y/N）／金融機構註記（1/空）／
     * 負責人姓名／委任（Y/N，Y 明示拒絕）}。
     * 解析錯誤指出行號；個資值不回顯於錯誤訊息。
     */
    public SupplementalInput parseSupplementalText(String text) {
        if (text == null || text.isBlank()) {
            throw new BusinessException("扣繳官方格式人工補充輸入不可為空"
                    + "（身分與申報欄帳上無來源，須匯出時輸入）");
        }
        Map<String, String> values = new LinkedHashMap<>();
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
            if (!isKnownKey(key)) {
                throw new BusinessException(prefix + "鍵無效: " + key
                        + "（推導欄不得人工填寫覆寫；可用鍵見匯出說明）");
            }
            if (values.put(key, value) != null) {
                throw new BusinessException(prefix + "鍵重複填寫: " + key);
            }
        }
        return new SupplementalInput(values);
    }

    private static boolean isKnownKey(String key) {
        if (GLOBAL_KEYS.contains(key) || UNIT_KEYS.contains(key)
                || DECLARATION_KEYS.contains(key) || key.startsWith("事務所.")) {
            return true;
        }
        var code = CODE_KEY.matcher(key);
        if (code.matches()) {
            return TaxExportService.WITHHOLDING_INCOME_CATEGORIES.contains(code.group(1));
        }
        return ROW_KEY.matcher(key).matches();
    }

    private record Prep(WithholdingRow row, int index, String category, Variant variant,
                        String idType, boolean resident, String domestic, String individual,
                        String serial, long grossYuan, long withheldYuan, long netYuan,
                        String sharedCode, String address, String period, String issueMethod,
                        String errorNote, String full183, String residenceCode,
                        String treatyCode, String tin, long pensionYuan,
                        String landSection, String landNumber) {
    }

    private static final class Group {
        final String declarationCategory;
        final String division;
        final String domestic;
        final String individual;
        int count;
        long gross;
        long withheld;
        long pension;
        String firstSerial;
        String lastSerial;

        Group(Prep p) {
            this.declarationCategory = p.variant().declarationCategory();
            this.division = p.variant().categoryDivision();
            this.domestic = p.domestic();
            this.individual = p.individual();
        }
    }

    /**
     * 產生官方分隔符號格式內容（所得資料＋申報書資料＋申報單位
     * 基本資料，{@code |} 分隔、CRLF 結尾、UTF-8 無 BOM 寫檔）。
     * 任一驗證／勾稽失敗整批拒絕，不產生部分內容。
     */
    public ExportResult exportOfficial(List<WithholdingRow> rows, SupplementalInput supp) {
        new TaxExportService().validateWithholdingRows(rows);
        if (supp == null || supp.values().isEmpty()) {
            throw new BusinessException("扣繳官方格式人工補充輸入不可為空"
                    + "（身分與申報欄帳上無來源，須匯出時輸入）");
        }
        Map<String, String> val = supp.values();
        for (String key : val.keySet()) {
            if (key.startsWith("事務所.")) {
                throw new BusinessException("事務所／受任申報單位基本資料不在本匯出器範圍："
                        + "要點允許無委任免填，本匯出器預設不輸出受任紀錄，"
                        + "委任申報明示拒絕（INTERNAL_ESTIMATE_ONLY）");
            }
            if (!isKnownKey(key)) {
                throw new BusinessException("人工補充鍵無效: " + key
                        + "（推導欄不得人工填寫覆寫）");
            }
        }
        String delegated = required(val, "單位.委任", "單位.委任（Y/N）");
        if ("Y".equalsIgnoreCase(delegated)) {
            throw new BusinessException("委任事務所／受任單位申報不在本匯出器範圍："
                    + "要點允許無委任免填受任紀錄，本匯出器預設不輸出，"
                    + "人工明示委任明示拒絕（INTERNAL_ESTIMATE_ONLY）");
        }
        if (!"N".equalsIgnoreCase(delegated)) {
            throw new BusinessException("單位.委任無效（須為 Y 或 N）");
        }

        // 類別與代號對照（DIVIDEND／COMMISSION 明示拒絕）
        Map<String, Variant> selected = new LinkedHashMap<>();
        for (WithholdingRow r : rows) {
            String cat = TaxExportService.normalizeIncomeCategory(r.incomeCategory());
            if (selected.containsKey(cat)) {
                continue;
            }
            if ("DIVIDEND".equals(cat)) {
                throw new BusinessException("DIVIDEND（股利）在此匯出器拒絕：股利屬股利憑單"
                        + "專用紀錄格式（54C／54F／54R 等，可扣抵稅額／稅額扣抵比率／分配次數"
                        + "語意與一般所得資料不同），不在本批範圍；自訂 CSV／固定格式維持可用"
                        + "（INTERNAL_ESTIMATE_ONLY）");
            }
            if ("COMMISSION".equals(cat)) {
                throw new BusinessException("COMMISSION（佣金）在此匯出器拒絕：要點附件 4 "
                        + "扣免繳所得資料種類一覽表與附件 3 給付項目代號表均無佣金對應格式代號，"
                        + "對照不到、不得推定歸入其他代號；自訂 CSV／固定格式維持可用"
                        + "（INTERNAL_ESTIMATE_ONLY）");
            }
            String code = required(val, "代號." + cat,
                    "代號." + cat + "（" + cat + " 所得格式代號，一類對多碼須人工明示）")
                    .toUpperCase(Locale.ROOT);
            Variant variant = CATEGORY_VARIANTS.get(cat).get(code);
            if (variant == null) {
                String rejected = REJECTED_VARIANTS.getOrDefault(cat, Map.of()).get(code);
                if (rejected != null) {
                    throw new BusinessException(cat + " 代號 " + code + " 明示拒絕：" + rejected
                            + "，不在本批範圍（INTERNAL_ESTIMATE_ONLY）");
                }
                throw new BusinessException(cat + " 代號 " + code + " 無效（附件 4 對照可用："
                        + String.join("／", CATEGORY_VARIANTS.get(cat).keySet()) + "）");
            }
            selected.put(cat, variant);
        }
        for (String key : val.keySet()) {
            var m = CODE_KEY.matcher(key);
            if (m.matches() && !selected.containsKey(m.group(1))) {
                throw new BusinessException(key + " 已填代號但本批無 " + m.group(1)
                        + " 類別資料，整批拒絕（避免誤填）");
            }
        }

        // 同一申報單位、同一給付年度
        String payerGui = rows.get(0).payerGui().trim();
        String payerName = rows.get(0).payerName() == null ? "" : rows.get(0).payerName().trim();
        if (payerName.isEmpty()) {
            throw new BusinessException("扣繳單位名稱不可為空（申報單位基本資料名稱來源）");
        }
        requireText(payerName, "申報單位名稱", 50, true);
        int rocYear = rows.get(0).paymentDate().getYear() - 1911;
        for (int i = 0; i < rows.size(); i++) {
            WithholdingRow r = rows.get(i);
            if (!payerGui.equals(r.payerGui().trim())
                    || !payerName.equals(r.payerName() == null ? "" : r.payerName().trim())) {
                throw new BusinessException("第 " + (i + 1) + " 筆：扣繳單位統編／名稱與第 1 筆"
                        + "不一致，一個申報檔案限同一申報單位，整批拒絕");
            }
            if (r.paymentDate().getYear() - 1911 != rocYear) {
                throw new BusinessException("第 " + (i + 1) + " 筆：給付年度與第 1 筆不一致，"
                        + "一個申報檔案限同一給付年度，整批拒絕");
            }
        }
        if (rocYear < 1 || rocYear > 999) {
            throw new BusinessException("給付民國年無效: " + rocYear);
        }

        String taxOffice = required(val, "稽徵機關代號", "稽徵機關代號").toUpperCase(Locale.ROOT);
        if (!taxOffice.matches("[A-Z]\\d{2}")) {
            throw new BusinessException("稽徵機關代號格式無效（須為 1 位英文字母＋2 位數字，"
                    + "附件 2 臺閩地區稽徵機關名稱代號對照表）");
        }
        String fileDate = required(val, "檔案製作日期", "檔案製作日期（民國yyyMMdd）");
        validateRocDate(fileDate, "檔案製作日期");
        String fileId = optional(val, "檔案識別碼").toUpperCase(Locale.ROOT);
        if (!fileId.isEmpty() && !fileId.matches("[A-X]")) {
            throw new BusinessException("檔案識別碼無效（須為 1 位英文字母 A-X；"
                    + "Y 決算／Z 清算案件不在本批範圍）");
        }
        String startSerial = required(val, "起始流水號", "起始流水號").toUpperCase(Locale.ROOT);
        String globalIssue = optional(val, "憑單填發方式");
        if (!globalIssue.isEmpty()) {
            validateIssueMethod(globalIssue, "憑單填發方式（全批預設）");
        }

        UnitInput unit = validateUnit(val);
        DeclarationInput decl = validateDeclaration(val, unit.taxRegistrationNo());

        // 逐筆準備與驗證
        List<Prep> preps = new ArrayList<>();
        Boolean residentBatch = null;
        LocalDate nonresidentDate = null;
        for (int i = 0; i < rows.size(); i++) {
            Prep p = prepareRow(rows.get(i), i + 1, selected, val, globalIssue);
            if (residentBatch == null) {
                residentBatch = p.resident();
                nonresidentDate = p.row().paymentDate();
            } else if (residentBatch != p.resident()) {
                throw new BusinessException("第 " + (i + 1) + " 筆：居住者與非居住者資料"
                        + "依要點分檔申報（非居住者以給付日期命名），同批混列整批拒絕");
            } else if (!p.resident() && !nonresidentDate.equals(p.row().paymentDate())) {
                throw new BusinessException("第 " + (i + 1) + " 筆：非居住者資料同一給付日期"
                        + "產生一個申報檔案，本批給付日期不一致，整批拒絕");
            }
            preps.add(p);
        }
        boolean resident = Boolean.TRUE.equals(residentBatch);
        List<String> serials = buildSerials(startSerial, fileId, resident, preps.size());
        List<Prep> withSerials = new ArrayList<>();
        for (int i = 0; i < preps.size(); i++) {
            Prep p = preps.get(i);
            withSerials.add(new Prep(p.row(), p.index(), p.category(), p.variant(), p.idType(),
                    p.resident(), p.domestic(), p.individual(), serials.get(i), p.grossYuan(),
                    p.withheldYuan(), p.netYuan(), p.sharedCode(), p.address(), p.period(),
                    p.issueMethod(), p.errorNote(), p.full183(), p.residenceCode(),
                    p.treatyCode(), p.tin(), p.pensionYuan(), p.landSection(), p.landNumber()));
        }

        // 申報書分組與勾稽
        Map<String, Group> groups = new LinkedHashMap<>();
        long totalGross = 0;
        long totalWithheld = 0;
        for (Prep p : withSerials) {
            String key = p.variant().declarationCategory() + "|" + p.variant().categoryDivision()
                    + "|" + p.domestic() + "|" + p.individual();
            Group g = groups.computeIfAbsent(key, k -> new Group(p));
            g.count++;
            g.gross = addExact(g.gross, p.grossYuan(), "申報書給付總額合計");
            g.withheld = addExact(g.withheld, p.withheldYuan(), "申報書扣繳稅額合計");
            g.pension = addExact(g.pension, p.pensionYuan(), "申報書薪資提撥合計");
            if (g.firstSerial == null) {
                g.firstSerial = p.serial();
            }
            g.lastSerial = p.serial();
            totalGross = addExact(totalGross, p.grossYuan(), "給付總額合計");
            totalWithheld = addExact(totalWithheld, p.withheldYuan(), "扣繳稅額合計");
        }
        checkExpected(val, "申報書.預期件數", withSerials.size(), "件數");
        checkExpected(val, "申報書.預期給付總額", totalGross, "給付總額合計（元）");
        checkExpected(val, "申報書.預期扣繳稅額", totalWithheld, "扣繳稅額合計（元）");

        // 組裝紀錄
        String rocYear3 = String.format(Locale.ROOT, "%03d", rocYear);
        StringBuilder sb = new StringBuilder();
        for (Prep p : withSerials) {
            String dateField = resident ? fileDate.substring(3)
                    : String.format(Locale.ROOT, "%02d%02d",
                            p.row().paymentDate().getMonthValue(),
                            p.row().paymentDate().getDayOfMonth());
            List<String> f = List.of(
                    taxOffice, p.serial(), payerGui, p.variant().note(), p.variant().format(),
                    p.row().payeeIdNo().trim().toUpperCase(Locale.ROOT), p.idType(),
                    Long.toString(p.grossYuan()), Long.toString(p.withheldYuan()),
                    Long.toString(p.netYuan()), p.sharedCode(), "", "", "",
                    p.errorNote(), rocYear3, p.row().payeeName().trim(), p.address(),
                    p.period(),
                    "SALARY".equals(p.category()) ? Long.toString(p.pensionYuan()) : "",
                    p.landSection(), p.landNumber(), "", "", "",
                    p.issueMethod(), p.full183(), p.residenceCode(), p.treatyCode(), "",
                    dateField, p.tin());
            appendRecord(sb, f, INCOME_FIELD_DEFS);
        }
        int groupSeq = 0;
        for (Group g : groups.values()) {
            groupSeq++;
            if (groupSeq > 99999) {
                throw new BusinessException("申報書資料筆數超過流水號容量，整批拒絕");
            }
            String declSerial = String.format(Locale.ROOT, "ZZ%05d%s", groupSeq,
                    "1".equals(g.domestic) ? "0" : "1");
            List<String> f = List.of(
                    taxOffice, declSerial, payerGui, "9", g.domestic, g.individual,
                    g.declarationCategory, g.division, Integer.toString(g.count),
                    Long.toString(g.gross), Long.toString(g.withheld),
                    decl.taxRegistrationNo(), decl.printPosition(), decl.houseTaxNo(),
                    decl.errorNote(), rocYear3, fileDate, g.firstSerial, g.lastSerial,
                    "", "", "", Long.toString(g.pension), "", "", decl.sourceLabel());
            appendRecord(sb, f, DECLARATION_FIELD_DEFS);
        }
        List<String> unitFields = List.of(
                taxOffice, "", payerGui, "1", payerName, unit.address(),
                unit.withholderName(), unit.contactName(), unit.contactPhone(),
                unit.email(), unit.taxRegistrationNo(), unit.branchNote(),
                unit.filingCount(), unit.repeatReason(), unit.listedNote(),
                unit.financialNote(), fileId.isEmpty() ? "N" : "Y", unit.responsibleName());
        appendRecord(sb, unitFields, UNIT_FIELD_DEFS);

        String fileName = fileName(payerGui, rocYear, resident,
                resident ? null : nonresidentDate, fileId);
        return new ExportResult(sb.toString(), fileName, withSerials.size(), groups.size(),
                totalGross, totalWithheld, totalGross - totalWithheld);
    }

    /**
     * 官方檔名（要點參十二）：一般申報為統編.民國年度.U8；
     * 非居住者為統編.給付年月日（民國 7 碼）.U8；已申請檔案
     * 識別碼案件為統編.檔案識別碼.民國年度.U8。
     */
    public static String fileName(String gui, int rocYear, boolean resident,
                                  LocalDate paymentDate, String fileId) {
        if (gui == null || !gui.trim().matches("\\d{8}")) {
            throw new BusinessException("扣繳單位統一編號格式無效（須為 8 碼數字），無法產生檔名");
        }
        String g = gui.trim();
        if (!resident) {
            if (paymentDate == null) {
                throw new BusinessException("非居住者檔名須給付日期");
            }
            return String.format(Locale.ROOT, "%s.%03d%02d%02d.U8", g,
                    paymentDate.getYear() - 1911, paymentDate.getMonthValue(),
                    paymentDate.getDayOfMonth());
        }
        if (fileId != null && !fileId.isBlank()) {
            return String.format(Locale.ROOT, "%s.%s.%03d.U8", g,
                    fileId.trim().toUpperCase(Locale.ROOT), rocYear);
        }
        return String.format(Locale.ROOT, "%s.%03d.U8", g, rocYear);
    }

    /** 寫入指定檔案（UTF-8 無 BOM）。 */
    public void exportOfficialToFile(List<WithholdingRow> rows, SupplementalInput supp,
                                     Path targetFile) throws IOException {
        ExportResult result = exportOfficial(rows, supp);
        if (targetFile == null) {
            throw new BusinessException("匯出目標檔案路徑不可為空");
        }
        if (targetFile.getParent() != null) {
            Files.createDirectories(targetFile.getParent());
        }
        Files.write(targetFile, result.content().getBytes(StandardCharsets.UTF_8));
    }

    private record UnitInput(String address, String withholderName, String contactName,
                             String contactPhone, String email, String taxRegistrationNo,
                             String branchNote, String filingCount, String repeatReason,
                             String listedNote, String financialNote, String responsibleName) {
    }

    private record DeclarationInput(String taxRegistrationNo, String printPosition,
                                    String houseTaxNo, String errorNote, String sourceLabel) {
    }

    private UnitInput validateUnit(Map<String, String> val) {
        String address = required(val, "單位.地址", "單位.地址");
        requireText(address, "申報單位地址", 26, true);
        String withholder = required(val, "單位.扣繳義務人名稱", "單位.扣繳義務人名稱");
        requireText(withholder, "扣繳義務人名稱", 50, true);
        String contact = required(val, "單位.聯絡人姓名", "單位.聯絡人姓名");
        requireText(contact, "聯絡人姓名", 20, true);
        String phone = required(val, "單位.聯絡電話", "單位.聯絡電話");
        if (!phone.matches("[0-9\\-]{1,15}")) {
            throw new BusinessException("單位.聯絡電話格式無效（須為 1-15 位數字或連字號）");
        }
        String email = required(val, "單位.電子郵件", "單位.電子郵件（可明示為空）");
        if (!email.isEmpty() && (email.length() > 30 || !email.matches("[^@\\s|]+@[^@\\s|]+"))) {
            throw new BusinessException("單位.電子郵件格式無效（最大 30 字元，錯誤不回顯值）");
        }
        String taxReg = required(val, "單位.稅籍編號", "單位.稅籍編號");
        validateTaxRegistrationNo(taxReg, "單位.稅籍編號");
        String branch = required(val, "單位.總分支註記", "單位.總分支註記（Y/N/空）")
                .toUpperCase(Locale.ROOT);
        if (!branch.isEmpty() && !"Y".equals(branch) && !"N".equals(branch)) {
            throw new BusinessException("單位.總分支註記無效（總公司 Y／分公司 N／非總分支合併申報空值）");
        }
        String countText = required(val, "單位.申報次數", "單位.申報次數");
        int count;
        try {
            count = Integer.parseInt(countText);
        } catch (NumberFormatException e) {
            throw new BusinessException("單位.申報次數格式錯誤（須為 1-99 整數）", e);
        }
        if (count < 1 || count > 99) {
            throw new BusinessException("單位.申報次數無效（須為 1-99）");
        }
        String repeat = required(val, "單位.重複申報原因", "單位.重複申報原因（01/02/空）");
        if (!repeat.isEmpty() && !"01".equals(repeat) && !"02".equals(repeat)) {
            throw new BusinessException("單位.重複申報原因無效（01 申報單位發現錯誤主動更正／"
                    + "02 稽徵機關發現錯誤更正／無重複申報空值）");
        }
        if (count == 1 && !repeat.isEmpty()) {
            throw new BusinessException("單位.申報次數為 1 時重複申報原因須為空值，勾稽不一致整批拒絕");
        }
        if (count > 1 && repeat.isEmpty()) {
            throw new BusinessException("單位.申報次數大於 1 時須明示重複申報原因（01/02）");
        }
        String listed = required(val, "單位.上市櫃註記", "單位.上市櫃註記（Y/N）")
                .toUpperCase(Locale.ROOT);
        if (!"Y".equals(listed) && !"N".equals(listed)) {
            throw new BusinessException("單位.上市櫃註記無效（上市櫃 Y／未上市櫃 N）");
        }
        String financial = required(val, "單位.金融機構註記", "單位.金融機構註記（1/空）");
        if (!financial.isEmpty() && !"1".equals(financial)) {
            throw new BusinessException("單位.金融機構註記無效（金融機構 1／非金融機構空值）");
        }
        String responsible = required(val, "單位.負責人姓名", "單位.負責人姓名");
        requireText(responsible, "負責人姓名", 20, true);
        return new UnitInput(address, withholder, contact, phone, email, taxReg, branch,
                Integer.toString(count), repeat, listed, financial, responsible);
    }

    private DeclarationInput validateDeclaration(Map<String, String> val, String unitTaxReg) {
        String taxReg = required(val, "申報書.稅籍編號", "申報書.稅籍編號");
        validateTaxRegistrationNo(taxReg, "申報書.稅籍編號");
        if (!taxReg.equals(unitTaxReg)) {
            throw new BusinessException("申報書.稅籍編號與單位.稅籍編號不一致，勾稽不一致整批拒絕");
        }
        String printPosition = optional(val, "申報書.列印位置").toUpperCase(Locale.ROOT);
        if (!printPosition.isEmpty() && !printPosition.matches("[A-Z0-9]")) {
            throw new BusinessException("申報書.列印位置無效（須為空值或 1 位文數字）");
        }
        String houseTaxNo = required(val, "申報書.房屋稅籍編號", "申報書.房屋稅籍編號")
                .toUpperCase(Locale.ROOT);
        validateHouseTaxNo(houseTaxNo, "申報書.房屋稅籍編號");
        String errorNote = optional(val, "申報書.錯誤註記").toUpperCase(Locale.ROOT);
        if (!errorNote.isEmpty() && !"A".equals(errorNote)) {
            throw new BusinessException("申報書.錯誤註記無效（申報單位統編錯誤 A／無誤空值）");
        }
        String source = required(val, "申報書.來源標籤", "申報書.來源標籤（T/C）")
                .toUpperCase(Locale.ROOT);
        if (!"T".equals(source) && !"C".equals(source)) {
            throw new BusinessException("申報書.來源標籤無效（磁帶 T／光碟片 C）");
        }
        return new DeclarationInput(taxReg, printPosition, houseTaxNo, errorNote, source);
    }

    private Prep prepareRow(WithholdingRow row, int index, Map<String, Variant> selected,
                            Map<String, String> val, String globalIssue) {
        String prefix = "第 " + index + " 筆：";
        String cat = TaxExportService.normalizeIncomeCategory(row.incomeCategory());
        Variant variant = selected.get(cat);
        String idType = required(val, "列" + index + ".證號別", prefix + "證號別")
                .toUpperCase(Locale.ROOT);
        if (!ID_TYPES.contains(idType)) {
            throw new BusinessException(prefix + "證號別無效（須為 0/1/3/4/5/6/7/8/9/A，"
                    + "不允許空白或空值）");
        }
        validatePayeeId(row.payeeIdNo(), idType, prefix);
        requireText(row.payeeName().trim(), prefix + "所得人姓名/名稱", 50, true);
        if ("SALARY".equals(cat) && Set.of("1", "4", "6", "8").contains(idType)) {
            throw new BusinessException(prefix + "所得人為非個人（證號別 " + idType
                    + "）不得有薪資所得，整批拒絕");
        }
        if ("50C".equals(variant.code()) && !Set.of("0", "9").contains(idType)) {
            throw new BusinessException(prefix + "大陸地區薪資所得（50C）證號別須為 0 或 9");
        }
        String address = required(val, "列" + index + ".地址", prefix + "所得人地址");
        requireText(address, prefix + "所得人地址", 100, true);
        String period = required(val, "列" + index + ".所屬期間", prefix + "所得所屬期間");
        validatePeriod(period, prefix);
        String issue = optional(val, "列" + index + ".憑單填發方式");
        if (issue.isEmpty()) {
            issue = globalIssue;
        }
        if (issue.isEmpty()) {
            throw new BusinessException(prefix + "憑單填發方式未人工填寫"
                    + "（1 免填發／2 電子憑單／3 紙本憑單，不允許空白或空值；"
                    + "得以全域憑單填發方式明示全批預設）");
        }
        validateIssueMethod(issue, prefix + "憑單填發方式");
        String errorNote = required(val, "列" + index + ".錯誤註記",
                prefix + "錯誤註記（可明示為空）").toUpperCase(Locale.ROOT);
        if (!errorNote.isEmpty() && !"A".equals(errorNote) && !"B".equals(errorNote)) {
            throw new BusinessException(prefix + "錯誤註記無效（A 證號邏輯檢查不符經核對無誤／"
                    + "B 證號邏輯檢查不符且離職他去無從查對／檢查無誤空值）");
        }
        boolean need183 = Set.of("5", "6", "7", "8", "9").contains(idType);
        String full183 = conditional(val, "列" + index + ".滿183天", need183,
                prefix + "是否滿183天").toUpperCase(Locale.ROOT);
        if (need183 && !"Y".equals(full183) && !"N".equals(full183)) {
            throw new BusinessException(prefix + "是否滿183天無效（證號別 " + idType
                    + " 須填 Y 或 N）");
        }
        boolean needResidence = Set.of("3", "5", "6", "7", "8", "9", "A").contains(idType);
        String residence = conditional(val, "列" + index + ".居住地代碼", needResidence,
                prefix + "居住地國或地區代碼").toUpperCase(Locale.ROOT);
        if (needResidence && !residence.matches("[A-Z0-9]{2}")) {
            throw new BusinessException(prefix + "居住地國或地區代碼格式無效"
                    + "（須為附件 41 代碼 2 位，無法查明填 ZZ）");
        }
        boolean needTreaty = need183;
        String treaty = conditional(val, "列" + index + ".協定代碼", needTreaty,
                prefix + "租稅協定代碼（可明示為空）", true).toUpperCase(Locale.ROOT);
        if (!treaty.isEmpty() && !treaty.matches("[A-Z0-9]{2}")) {
            throw new BusinessException(prefix + "租稅協定代碼格式無效（須為附件 42 代碼 2 位或空值）");
        }
        String tin = conditional(val, "列" + index + ".TIN", needResidence,
                prefix + "稅務識別碼 TIN（無填 NOTIN）");
        if (needResidence && (tin.length() > 30 || !tin.matches("[A-Za-z0-9\\-]+"))) {
            throw new BusinessException(prefix + "稅務識別碼 TIN 格式無效"
                    + "（最大 30 字元文數字，無稅務識別碼填 NOTIN，錯誤不回顯值）");
        }
        String shared = validateSharedCode(row, index, cat, variant, val, prefix);
        long pension = 0;
        String pensionKey = "列" + index + ".提撥金額";
        if ("SALARY".equals(cat)) {
            String text = required(val, pensionKey,
                    prefix + "提撥金額（元，薪資所得須明示，含明示為零）");
            pension = parseYuan(text, prefix + "提撥不計入薪資課稅金額");
            if (pension < 0) {
                throw new BusinessException(prefix + "提撥金額不可為負");
            }
            if (Long.toString(pension).length() > 12) {
                throw new BusinessException(prefix + "提撥金額超過欄寬 9(12)，拒絕截斷匯出");
            }
        } else if (val.containsKey(pensionKey) && !val.get(pensionKey).isBlank()) {
            throw new BusinessException(prefix + "非薪資所得提撥金額欄固定為空值，不得人工填寫");
        }
        String landSection = "";
        String landNumber = "";
        if ("51L".equals(variant.code())) {
            landSection = required(val, "列" + index + ".土地地段", prefix + "土地地段");
            requireText(landSection, prefix + "土地地段", 19, true);
            landNumber = required(val, "列" + index + ".土地地號", prefix + "土地地號");
            if (!landNumber.matches("\\d{4}-\\d{4}")) {
                throw new BusinessException(prefix + "土地地號格式無效（須為 0001-0001 形式 9 位）");
            }
        } else {
            for (String suffix : List.of(".土地地段", ".土地地號")) {
                String v = optional(val, "列" + index + suffix);
                if (!v.isEmpty()) {
                    throw new BusinessException(prefix + "非土地租賃（51L）" + suffix.substring(1)
                            + "欄固定為空值，不得人工填寫");
                }
            }
        }
        long gross = wholeYuan(row.grossMinor(), prefix + "給付總額");
        long withheld = wholeYuan(row.withheldMinor(), prefix + "扣繳稅額");
        if (Long.toString(gross).length() > 12 || Long.toString(withheld).length() > 12) {
            throw new BusinessException(prefix + "金額超過欄寬 9(12)，拒絕截斷匯出");
        }
        boolean resident = RESIDENT_ID_TYPES.contains(idType);
        return new Prep(row, index, cat, variant, idType, resident,
                resident ? "1" : "2", INDIVIDUAL_ID_TYPES.contains(idType) ? "1" : "2",
                "", gross, withheld, gross - withheld, shared, address, period, issue,
                errorNote, full183, residence, treaty, tin, pension, landSection, landNumber);
    }

    private String validateSharedCode(WithholdingRow row, int index, String cat,
                                      Variant variant, Map<String, String> val, String prefix) {
        String key = "列" + index + ".共用代號";
        boolean requiredShared = "51".equals(variant.code())
                || "9A".equals(variant.code()) || "9B".equals(variant.code());
        String shared = requiredShared
                ? required(val, key, prefix + "共用代號（欄位項次 11）").toUpperCase(Locale.ROOT)
                : optional(val, key).toUpperCase(Locale.ROOT);
        if (shared.isEmpty()) {
            return "";
        }
        switch (variant.code()) {
            case "51" -> validateHouseTaxNo(shared, prefix + "租賃房屋稅籍編號");
            case "9A" -> {
                if (!shared.matches("\\d{2}") || "00".equals(shared)) {
                    throw new BusinessException(prefix + "執行業務者業別代號格式無效"
                            + "（須為附件 3 業別代號 2 位數字）");
                }
            }
            case "9B" -> {
                if (!"98".equals(shared) && !"99".equals(shared)) {
                    throw new BusinessException(prefix + "稿費必要費用別代號無效"
                            + "（98 非自行出版稿費／版稅等、99 自行出版稿費／版稅等，附件 3 之1）");
                }
            }
            default -> {
                if (!shared.matches("[A-Z0-9\\-]{1,12}")) {
                    throw new BusinessException(prefix + "代號或帳號格式無效（最大 12 位文數字）");
                }
            }
        }
        return shared;
    }

    private void validatePayeeId(String payeeIdNo, String idType, String prefix) {
        String id = payeeIdNo.trim().toUpperCase(Locale.ROOT);
        boolean ok = switch (idType) {
            case "0", "9" -> id.matches("[A-Z][12]\\d{8}");
            case "1", "4" -> id.matches("\\d{8}");
            case "3", "A" -> id.matches("[A-Z][A-D89]\\d{8}") || id.matches("\\d{8}[A-Z]{2}");
            case "5" -> id.matches("[A-Z][A-D89]\\d{8}") || id.matches("9\\d{6}");
            case "6", "8" -> id.matches("[A-Z0-9]{1,10}");
            case "7" -> id.matches("[A-Z][A-D89]\\d{8}") || id.matches("\\d{8}[A-Z]{2}");
            default -> false;
        };
        if (!ok) {
            throw new BusinessException(prefix + "所得人統一編(證)號與證號別 " + idType
                    + " 形式要件不符（最大 10 位，錯誤不回顯證號）");
        }
    }

    private List<String> buildSerials(String startSerial, String fileId,
                                      boolean resident, int count) {
        List<String> serials = new ArrayList<>();
        if (resident) {
            if (!startSerial.matches("[A-Z0-9]\\d{7}")) {
                throw new BusinessException("起始流水號格式無效（居住者第 1 位文數字、"
                        + "第 2-8 位數字，共 8 位）");
            }
            char first = startSerial.charAt(0);
            if (first == 'Y' || first == 'Z') {
                throw new BusinessException("起始流水號第 1 碼 Y（決算）／Z（清算）案件"
                        + "不在本批範圍，整批拒絕");
            }
            if (Character.isLetter(first)) {
                if (fileId.isEmpty()) {
                    throw new BusinessException("起始流水號第 1 碼為英文字母屬已申請檔案識別碼案件，"
                            + "須人工明示檔案識別碼且與流水號第 1 碼一致");
                }
                if (fileId.charAt(0) != first) {
                    throw new BusinessException("檔案識別碼與起始流水號第 1 碼不一致，勾稽不一致整批拒絕");
                }
            } else if (!fileId.isEmpty()) {
                throw new BusinessException("已明示檔案識別碼時起始流水號第 1 碼應為該英文字母，"
                        + "勾稽不一致整批拒絕");
            }
            long base = Long.parseLong(startSerial.substring(1));
            for (int i = 0; i < count; i++) {
                long n = base + i;
                if (n > 9_999_999L) {
                    throw new BusinessException("流水號序號溢位（第 " + (i + 1)
                            + " 筆超過 7 位數字容量），整批拒絕");
                }
                serials.add(String.format(Locale.ROOT, "%c%07d", first, n));
            }
        } else {
            if (!fileId.isEmpty()) {
                throw new BusinessException("非居住者資料檔案識別碼案件不在本批範圍，整批拒絕");
            }
            if (!startSerial.matches("00[A-Z0-9]\\d{5}")) {
                throw new BusinessException("起始流水號格式無效（非居住者前 2 位固定 00、"
                        + "第 3 位文數字、第 4-8 位數字，共 8 位）");
            }
            long base = Long.parseLong(startSerial.substring(3));
            for (int i = 0; i < count; i++) {
                long n = base + i;
                if (n > 99_999L) {
                    throw new BusinessException("流水號序號溢位（第 " + (i + 1)
                            + " 筆超過 5 位數字容量），整批拒絕");
                }
                serials.add(String.format(Locale.ROOT, "00%c%05d", startSerial.charAt(2), n));
            }
        }
        return serials;
    }

    private void checkExpected(Map<String, String> val, String key, long actual, String label) {
        if (!val.containsKey(key)) {
            return;
        }
        long expected = "申報書.預期件數".equals(key)
                ? parseCount(val.get(key), key) : parseYuan(val.get(key), key);
        if (expected != actual) {
            throw new BusinessException("申報書勾稽不一致：" + label + "人工預期 " + expected
                    + "、逐筆加總 " + actual + "，差額 " + (actual - expected)
                    + "，整批拒絕");
        }
    }

    private static long parseCount(String text, String label) {
        try {
            long n = Long.parseLong(text.trim());
            if (n < 0) {
                throw new NumberFormatException("negative");
            }
            return n;
        } catch (RuntimeException e) {
            throw new BusinessException(label + "格式錯誤（須為非負整數）", e);
        }
    }

    private static long parseYuan(String text, String label) {
        long minor;
        try {
            minor = MoneyUtil.toMinor(text);
        } catch (RuntimeException e) {
            throw new BusinessException(label + "金額格式錯誤（元）", e);
        }
        return wholeYuan(minor, label);
    }

    private static long wholeYuan(long minor, String label) {
        if (minor % 100 != 0) {
            throw new BusinessException(label + " 非整元（" + minor
                    + " 分）：官方格式金額以整元登錄，拒絕匯出且不四捨五入"
                    + "（INTERNAL_ESTIMATE_ONLY）");
        }
        return minor / 100;
    }

    private static long addExact(long a, long b, String label) {
        try {
            return Math.addExact(a, b);
        } catch (ArithmeticException e) {
            throw new BusinessException(label + "溢位，整批拒絕匯出", e);
        }
    }

    private static String required(Map<String, String> val, String key, String label) {
        if (!val.containsKey(key)) {
            throw new BusinessException(label + "未人工填寫（帳上無來源，未填不得默默補值）");
        }
        return val.get(key) == null ? "" : val.get(key).trim();
    }

    private static String optional(Map<String, String> val, String key) {
        String v = val.get(key);
        return v == null ? "" : v.trim();
    }

    private static String conditional(Map<String, String> val, String key, boolean applicable,
                                      String label) {
        return conditional(val, key, applicable, label, false);
    }

    private static String conditional(Map<String, String> val, String key, boolean applicable,
                                      String label, boolean emptyAllowedWhenApplicable) {
        if (applicable) {
            String v = required(val, key, label);
            if (v.isEmpty() && !emptyAllowedWhenApplicable) {
                throw new BusinessException(label + "不可為空（證號別適用時須填）");
            }
            return v;
        }
        String v = optional(val, key);
        if (!v.isEmpty()) {
            throw new BusinessException(label + "證號別不適用時固定為空值，不得人工填寫");
        }
        return "";
    }

    private static void validateIssueMethod(String issue, String label) {
        if (!"1".equals(issue) && !"2".equals(issue) && !"3".equals(issue)) {
            throw new BusinessException(label + "無效（1 免填發／2 電子憑單／3 紙本憑單）");
        }
    }

    private static void validateTaxRegistrationNo(String taxReg, String label) {
        if (!taxReg.matches("\\d{4}[0-9FGHP]\\d{4}")) {
            throw new BusinessException(label + "格式無效（須為 9 位：第 1-4 位數字、"
                    + "第 5 位數字或 F/G/H/P、第 6-9 位數字）");
        }
    }

    private static void validateHouseTaxNo(String houseTaxNo, String label) {
        if (!houseTaxNo.matches("[A-Z][A-Z0-9]{4}\\d{7}")) {
            throw new BusinessException(label + "格式無效（須為 12 位：第 1 位英文字、"
                    + "第 2-5 位英文字或數字、其餘數字）");
        }
    }

    private static void validatePeriod(String period, String prefix) {
        if (!period.matches("\\d{10}")) {
            throw new BusinessException(prefix + "所得所屬期間格式無效"
                    + "（須為起迄年月 yyyMMyyyMM 共 10 位數字）");
        }
        int startYear = Integer.parseInt(period.substring(0, 3));
        int startMonth = Integer.parseInt(period.substring(3, 5));
        int endYear = Integer.parseInt(period.substring(5, 8));
        int endMonth = Integer.parseInt(period.substring(8, 10));
        if (startMonth < 1 || startMonth > 12 || endMonth < 1 || endMonth > 12
                || startYear * 12 + startMonth > endYear * 12 + endMonth) {
            throw new BusinessException(prefix + "所得所屬期間無效（月份須為 1-12 且起年月不得晚於迄年月）");
        }
    }

    private static void validateRocDate(String yyyMMdd, String label) {
        if (!yyyMMdd.matches("\\d{7}")) {
            throw new BusinessException(label + "格式無效（須為民國年月日 yyyMMdd 共 7 位數字）");
        }
        int year = Integer.parseInt(yyyMMdd.substring(0, 3)) + 1911;
        int month = Integer.parseInt(yyyMMdd.substring(3, 5));
        int day = Integer.parseInt(yyyMMdd.substring(5, 7));
        try {
            LocalDate.of(year, month, day);
        } catch (RuntimeException e) {
            throw new BusinessException(label + "日期無效（民國年月日不存在）", e);
        }
    }

    /** 文字欄驗證：必填／長度／不得含分隔符、換行或控制字元（不回顯值）。 */
    private static void requireText(String value, String label, int maxLength, boolean required) {
        if (value == null || value.isEmpty()) {
            if (required) {
                throw new BusinessException(label + "不可為空");
            }
            return;
        }
        if (value.length() > maxLength) {
            throw new BusinessException(label + "超過最大字元數 " + maxLength + "，拒絕截斷匯出");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '|' || c == '\n' || c == '\r' || Character.isISOControl(c)) {
                throw new BusinessException(label + "不得含分隔符號、換行或控制字元");
            }
        }
        if (value.startsWith(" ") || value.endsWith(" ") || value.startsWith("　")) {
            throw new BusinessException(label + "首尾不得為空白");
        }
    }

    private static void appendRecord(StringBuilder sb, List<String> fields,
                                     List<FieldDef> defs) {
        if (fields.size() != defs.size()) {
            throw new IllegalStateException("欄位數與定義不一致: " + fields.size()
                    + " vs " + defs.size());
        }
        for (int i = 0; i < fields.size(); i++) {
            FieldDef def = defs.get(i);
            String value = fields.get(i);
            if (value.length() > def.maxLength()
                    && !(def.maxLength() == 0 && value.isEmpty())) {
                // 51L 共用欄二（項次 21/22）定義上限已含土地地段/地號長度
                throw new BusinessException(def.recordType() + "欄位項次 " + def.seq()
                        + " " + def.name() + "超過最大字元數 " + def.maxLength()
                        + "，拒絕截斷匯出");
            }
            if (i > 0) {
                sb.append('|');
            }
            sb.append(value);
        }
        sb.append("\r\n");
    }
}
