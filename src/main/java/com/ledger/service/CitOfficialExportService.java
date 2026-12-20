package com.ledger.service;

import com.ledger.exception.BusinessException;
import com.ledger.service.CitMediaFormatEngine.CardDef;
import com.ledger.service.CitMediaFormatEngine.FieldDef;
import com.ledger.service.CitMediaFormatEngine.MediaRecord;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 營利事業所得稅結算申報媒體檔案（{@code .001}）匯出器（U 批，
 * 2026-12-20）：官方格式引擎基礎＋基本資料（表號 001）、第 1 頁
 * 損益及稅額計算表（010）、第 3 頁資產負債表（030）三張表。
 * 後續 V–AA 批逐表加入其餘表號，本批檔案僅含三表、<b>不完整</b>，
 * 不得作為完整申報檔使用。
 *
 * <p><b>格式來源：</b>財政部財政資訊中心《114 年度營利事業所得稅電子
 * 結算申報（本稅部分）檔案格式》Ver114.1（115 年 2 月 3 日，官方
 * 115-02-10 更新）逐卡核對：001 共 5 卡（32／21／13／19／5 欄）、
 * 010 共 3 卡（01 卡 107 項目、每筆 7 項目共 16 筆，獨資合夥
 * 91 項目共 13 筆；02 卡流水號 0017 共 31 欄；03 卡流水號 0018
 * 共 6 欄）、030 共 2 卡（01 卡 167 項目、每筆 12 項目共 14 筆；
 * 02 卡流水號 0015 共 6 欄）。項目代號表取自 114 年度結算申報書
 * 第 1 頁（損益項目欄號）與第 3 頁（資產負債項目編號，臺北國稅局
 * 書表，115-02-10 更新）；勾稽公式取自申報書表列公式與 112 年度
 * 電子結算申報檔案審核條件（010 錯誤代號 0101–0117、030 錯誤代號
 * 0301–0334），114 年度審核條件未取得，公式差異以 114 書表為準
 * （如第 59 欄公式含 129、不含 133）。</p>
 *
 * <p><b>定位（不可退化）：</b>{@value #OFFICIAL_POSITIONING} 與現行
 * 自訂營所稅 CSV 並存，不取代。機關團體、清算、國別報告書格式
 * 不在範圍（盤點建議排除，文件揭露）。</p>
 *
 * <p><b>資料來源與勾稽（比照 S／T 批）：</b>帳上數字由
 * {@link TaxExportAssemblyService#assembleCitOfficialBook} 組裝
 * （{@link BookData}，金額以分計）：010 帳載結算金額依科目對映
 * 帶入、030 依科目餘額對映帶入；自行依法調整後金額預設等於帳載，
 * 以補充輸入 {@code 調整.<欄號>=金額(元)} 逐欄調整，合計欄一律
 * 依公式重算（人工輸入不得覆寫合計欄）。對帳核心：010 帳載
 * 第 53 欄須等於帳面淨利、調整後第 53 欄須等於帳面淨利＋不可
 * 扣抵費用、第 57 欄等於免稅所得、第 55 欄等於虧損扣抵，與現行
 * 10 欄 CSV 同一組裝輸入；第 59／60 欄依公式與既有稅率試算
 * 衍生，人工稅額欄（93、99 等）非零時第 59 欄與 CSV 課稅所得之
 * 差額須恰等於該等人工欄之淨效果。030 資產總額須等於負債及
 * 權益總額。任一勾稽不符、缺必填補充、非整元、未對映科目有
 * 餘額，整份拒絕並指出差額／欄位，不靜默補零或四捨五入
 * （人工金額欄未填視為 0 之約定見 UI 與文件揭露；身分／基本
 * 資料欄未填直接拒絕）。帳面虧損可表達（負數），不沿用自訂
 * CSV 拒絕組裝之行為；稅額公式不發明，帳上無來源之稅務調整
 * 欄一律人工補充。補充輸入含負責人等個資，僅匯出時輸入，
 * 不存 DB、不寫 log，錯誤訊息不回顯其值。</p>
 *
 * <p>已知口徑（文件揭露，見 docs/tax-and-regulation-note.md §2.7）：
 * 科目對映為系統設計（存貨歸 1138 其他、固定資產歸 1491 其他
 * 固定資產、短期借款歸 2119 其他短期借款等）；項目在紀錄內之
 * 排列順序格式文件未明定，採申報書表列順序（010 外匯收入 1100
 * 置於第 01 欄後、退稅收入 0097 置於第 44 欄後）；獨資合夥
 * 010 筆數官方目錄（16 筆）與 01 卡附註（91 項目 13 筆）不一致，
 * 採附註算術（13 筆）；比率欄分母為零時填 0.00；第 59 欄公式
 * 結果為負時填 0（審核條件第 59 欄不得為負值）；特殊會計年度
 * 核准日期／文號官方列必要欄位，無特殊年度者以 0000000／無
 * 明示（推定口徑）；簽證別 9（非會計師簽證）時會計師欄位免填
 * 且不得有值（依審核條件 0005 推定）；格式版號固定 V114，
 * 跨年度沿用未重新核對。</p>
 */
public class CitOfficialExportService {

    public static final String OFFICIAL_POSITIONING =
            "營所稅結算申報媒體檔案（.001）格式已對照財政部財政資訊中心"
            + "《114 年度營利事業所得稅電子結算申報（本稅部分）檔案格式》"
            + "Ver114.1（115 年 2 月 3 日）；本批僅含基本資料（001）、"
            + "損益及稅額計算表（010）、資產負債表（030）三張表，整份申報書"
            + "其餘表（基本稅額、成本費用明細、限額表、投資人、盈餘分配、"
            + "未分配盈餘、關係人、房地合一、財產目錄、股東轉讓、租稅減免等）"
            + "尚未實作，本檔不完整、不可作為完整申報檔；機關團體、清算、"
            + "國別報告書不在範圍。仍非申報本身，官方審核程式檢核與遞送"
            + "不在本系統範圍，僅供內部試算（INTERNAL_ESTIMATE_ONLY），"
            + "不宣稱可直接申報。";

    /** 已實作表號序（官方目錄順序；V–AA 批逐表加入）。 */
    static final List<String> TABLE_ORDER = List.of("001", "010", "030");

    /**
     * 帳上組裝資料（金額以分計）。
     *
     * @param incomeBookMinor  010 明細欄帳載金額（欄號→分；含 122 所得稅
     *                         費用備忘，匯出時帳載欄填 0、調整欄預設此值）
     * @param balanceMinor     030 明細項目餘額（項目代號→分，抵減項目
     *                         以正數表示，3440 本期損益可為負）
     */
    public record BookData(String gui, String companyName, int taxYear,
                           long bookNetIncomeMinor, long nonDeductibleMinor,
                           long exemptMinor, long lossCarryforwardMinor,
                           long taxableIncomeMinor, long taxPayableMinor,
                           Map<Integer, Long> incomeBookMinor,
                           Map<String, Long> balanceMinor) {
        public BookData {
            incomeBookMinor = Map.copyOf(incomeBookMinor);
            balanceMinor = Map.copyOf(balanceMinor);
        }
    }

    /** 人工補充輸入（鍵=值；不存 DB/log）。 */
    public record SupplementalInput(Map<String, String> values) {
        public SupplementalInput {
            values = values == null ? Map.of() : Map.copyOf(values);
        }

        public static SupplementalInput of(Map<String, String> values) {
            return new SupplementalInput(values);
        }
    }

    public record ExportResult(String content, String fileName, int recordCount,
                               long bookNetYuan, long taxableYuan, long taxYuan,
                               long balanceTotalYuan) {}

    private final TaiwanTaxComplianceService complianceService;

    public CitOfficialExportService() {
        this(new TaiwanTaxComplianceService());
    }

    public CitOfficialExportService(TaiwanTaxComplianceService complianceService) {
        this.complianceService = complianceService;
    }

    // ------------------------------------------------------------------
    // 補充輸入解析（鍵=值逐行，比照 S/T）
    // ------------------------------------------------------------------

    private static final Set<String> FIXED_KEYS = Set.of(
            // 基本資料 01 卡
            "開業日期", "營業地址", "組織種類", "負責人姓名", "負責人地址",
            "負責人身分證", "負責人證號註記", "營業種類", "稅籍編號",
            "行業標準代號", "電話", "傳真", "縣市別", "附件註記",
            "特殊年度核准日期", "特殊年度核准文號", "股票發行狀況",
            "跨國集團成員", "外國英文名稱", "居住地代碼", "稅務識別碼",
            // 02 卡帳簿處理
            "記帳情形", "記帳人姓名", "記帳人身分證", "記帳人證號註記",
            "記帳人住址", "記帳人電話", "記帳人電子郵件", "記帳起日",
            "記帳迄日", "記帳報酬扣繳", "記帳證書別", "記帳證書年度",
            "記帳證書號碼", "記帳委任內容", "記帳其他事項", "記帳委任日期",
            "記帳公會名稱", "記帳會員證號",
            // 03 卡簽證會計師
            "簽證別", "會計師姓名", "會計師身分證", "會計師證號註記",
            "事務所統編", "會計師電話", "會計師傳真", "會計師證書年度",
            "會計師證書號碼", "會計師電子郵件",
            // 04 卡委任代辦
            "代辦情形", "代辦人姓名", "代辦人身分證", "代辦人證號註記",
            "代辦人住址", "代辦人電話", "代辦人電子郵件", "代辦報酬扣繳",
            "代辦證書別", "代辦證書年度", "代辦證書號碼", "代辦委任內容",
            "代辦其他事項", "代辦委任日期", "代辦公會名稱", "代辦會員證號",
            // 05 卡
            "電子郵件", "英文名稱",
            // 010 02 卡
            "標準89代號", "標準89小業別", "標準89率", "分類90金額",
            "標準91代號", "標準91小業別", "標準91率", "分類92金額",
            "標準94代號", "標準94小業別", "標準94率", "分類96金額",
            "標準138代號", "標準138小業別", "標準138率", "分類139金額",
            "營業稅退回折讓128", "存貨計價延用變更", "盤存制度",
            "存貨評價基礎", "存貨計價方法註記", "存貨計價方法",
            "揭露進貨成本", "揭露費用損失", "第58欄說明", "房地合一適用",
            "產創23-1適用", "商譽攤銷25",
            // 010 03 卡
            "128差異說明", "75說明", "87說明",
            // 030 02 卡
            "財產目錄方式", "商譽金額");

    private static final List<String> KEY_PREFIXES = List.of("調整.", "稅額.", "調節.");

    /** 解析補充文字區（每行 鍵=值，# 開頭與空行略過；未知鍵／重複鍵拒絕）。 */
    public SupplementalInput parseSupplementalText(String text) {
        Map<String, String> values = new LinkedHashMap<>();
        if (text == null || text.isBlank()) {
            return new SupplementalInput(values);
        }
        String[] lines = text.split("\\R", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            int eq = line.indexOf('=');
            if (eq <= 0) {
                throw new BusinessException("補充輸入第 " + (i + 1) + " 行格式錯誤（須為 鍵=值）");
            }
            String key = line.substring(0, eq).trim();
            String value = line.substring(eq + 1).trim();
            if (!FIXED_KEYS.contains(key)
                    && KEY_PREFIXES.stream().noneMatch(key::startsWith)) {
                throw new BusinessException("補充輸入第 " + (i + 1) + " 行未知鍵「" + key + "」");
            }
            if (values.putIfAbsent(key, value) != null) {
                throw new BusinessException("補充輸入鍵「" + key + "」重複");
            }
        }
        return new SupplementalInput(values);
    }

    // ------------------------------------------------------------------
    // 匯出主流程
    // ------------------------------------------------------------------

    public ExportResult exportOfficial(BookData book, SupplementalInput supp) {
        if (book == null) {
            throw new BusinessException("營所稅官方格式組裝資料不可為空");
        }
        Map<String, String> s = supp == null ? Map.of() : supp.values();
        for (String key : s.keySet()) {
            if (!FIXED_KEYS.contains(key)
                    && KEY_PREFIXES.stream().noneMatch(key::startsWith)) {
                throw new BusinessException("補充輸入未知鍵「" + key + "」");
            }
        }
        String gui = book.gui() == null ? "" : book.gui().trim();
        String fileName = CitMediaFormatEngine.fileName(gui);
        if (book.companyName() == null || book.companyName().isBlank()) {
            throw new BusinessException("營利事業名稱不可為空");
        }
        int rocYear = book.taxYear() - 1911;
        if (rocYear < 1 || rocYear > 999) {
            throw new BusinessException("課稅年度無效: " + book.taxYear());
        }

        List<MediaRecord> records = new ArrayList<>();
        String orgType = required(s, "組織種類");
        records.addAll(buildBasicData(book, s, gui, rocYear, orgType));
        IncomeResult income = buildIncome(book, s, gui, orgType);
        records.addAll(income.records());
        BalanceResult balance = buildBalance(book, s, gui, rocYear);
        records.addAll(balance.records());

        String content = CitMediaFormatEngine.assembleFile(records, TABLE_ORDER);
        return new ExportResult(content, fileName, records.size(),
                yuan(book.bookNetIncomeMinor(), "帳面淨利"),
                income.taxableYuan(), income.taxYuan(), balance.totalYuan());
    }

    public void exportOfficialToFile(BookData book, SupplementalInput supp, Path target)
            throws IOException {
        ExportResult result = exportOfficial(book, supp);
        Files.write(target, CitMediaFormatEngine.toBytes(result.content()));
    }

    // ------------------------------------------------------------------
    // 001 基本資料（5 卡，逐卡核對 Ver114.1）
    // ------------------------------------------------------------------

    private List<MediaRecord> buildBasicData(BookData book, Map<String, String> s,
                                             String gui, int rocYear, String orgType) {
        List<MediaRecord> records = new ArrayList<>();
        String periodStart = String.format("%03d0101", rocYear);
        String periodEnd = String.format("%03d1231", rocYear);

        // 01 卡營利事業基本資料（32 欄）
        List<FieldDef> card01 = List.of(
                FieldDef.v(1, "營利事業統一編號", 8, true),
                FieldDef.v(2, "表號", 3, true).fixed("001"),
                FieldDef.v(3, "流水號", 4, true).fixed("0001"),
                FieldDef.nv(4, "營利事業名稱", 30, true),
                FieldDef.d(5, "所得期間起日期", 7, true),
                FieldDef.d(6, "所得期間迄日期", 7, true),
                FieldDef.d(7, "開業日期", 7, true),
                FieldDef.n(8, "營業月數", 2, true, false),
                FieldDef.nv(9, "營業地址", 50, true),
                FieldDef.v(10, "組織種類", 1, true)
                        .allowed("1", "2", "3", "4", "5", "6", "7", "8", "L", "M", "0"),
                FieldDef.nv(11, "負責人姓名", 30, true),
                FieldDef.nv(12, "負責人地址", 50, true),
                FieldDef.v(13, "負責人身分證統一編號", 10, true),
                FieldDef.v(14, "負責人身分證號註記", 1, true)
                        .allowed("0", "1", "2", "4", "5", "6", "7", "8"),
                FieldDef.v(15, "營業種類", 1, true).allowed("1", "2", "3"),
                FieldDef.v(16, "稅籍編號", 9, true),
                FieldDef.v(17, "行業標準代號", 6, true),
                FieldDef.v(18, "營利事業電話", 20, false),
                FieldDef.v(19, "傳真", 20, false),
                FieldDef.v(20, "縣市別", 1, true),
                FieldDef.v(21, "申報書附件註記", 1, true)
                        .allowed("1", "2", "3", "4", "5", "6"),
                FieldDef.d(22, "使用特殊會計年度核准日期", 7, true),
                FieldDef.nv(23, "核准文號", 30, true),
                FieldDef.v(24, "股票發行狀況", 1, false)
                        .allowed("1", "2", "3", "4", "5"),
                FieldDef.v(25, "跨國企業集團成員註記", 1, false).allowed("Y", "N"),
                FieldDef.d(26, "解散等主管機關核准日期", 7, false),
                FieldDef.nv(27, "解散等主管機關核准文號", 30, false),
                FieldDef.v(28, "外國營利事業英文名稱", 200, false),
                FieldDef.v(29, "居住地國或地區代碼", 2, false),
                FieldDef.v(30, "稅務識別碼(TIN)", 30, false),
                FieldDef.v(31, "媒體檔案格式公告版本別", 4, true).fixed("V114"),
                FieldDef.v(32, "申報別", 1, true).fixed("1"));
        String industryCode = required(s, "行業標準代號");
        if (!industryCode.matches("\\d{6}")) {
            throw new BusinessException("行業標準代號須為 6 位數字");
        }
        String taxRegNo = required(s, "稅籍編號");
        if (!taxRegNo.matches("\\d{9}")) {
            throw new BusinessException("稅籍編號須為 9 位數字");
        }
        records.add(CitMediaFormatEngine.buildRecord(
                new CardDef("001", "0001", card01),
                List.of(gui, "001", "0001", book.companyName().trim(),
                        periodStart, periodEnd,
                        required(s, "開業日期"), "12",
                        required(s, "營業地址"), orgType,
                        required(s, "負責人姓名"), required(s, "負責人地址"),
                        required(s, "負責人身分證"), required(s, "負責人證號註記"),
                        required(s, "營業種類"), taxRegNo, industryCode,
                        optional(s, "電話"), optional(s, "傳真"),
                        required(s, "縣市別"), required(s, "附件註記"),
                        required(s, "特殊年度核准日期"), required(s, "特殊年度核准文號"),
                        optional(s, "股票發行狀況"), optional(s, "跨國集團成員"),
                        "", "", optional(s, "外國英文名稱"),
                        optional(s, "居住地代碼"), optional(s, "稅務識別碼"),
                        "V114", "1")));

        // 02 卡帳簿處理情形（21 欄；條件必填依官方 PS）
        String bookkeeping = required(s, "記帳情形");
        if (!Set.of("0", "1", "2").contains(bookkeeping)) {
            throw new BusinessException("記帳情形（委任記帳情形註記）須為 0、1 或 2");
        }
        boolean fullBookkeeping = "2".equals(bookkeeping);
        List<FieldDef> card02 = new ArrayList<>(List.of(
                FieldDef.v(1, "營利事業統一編號", 8, true),
                FieldDef.v(2, "表號", 3, true).fixed("001"),
                FieldDef.v(3, "流水號", 4, true).fixed("0002"),
                FieldDef.v(4, "委任記帳情形註記", 1, true).allowed("0", "1", "2"),
                FieldDef.nv(5, "職員或受委任人姓名", 30, true),
                FieldDef.v(6, "身分證統一編號", 10, true),
                FieldDef.v(7, "證號註記", 1, true)
                        .allowed("0", "1", "2", "4", "5", "6", "7", "8"),
                FieldDef.nv(8, "住址", 50, true),
                FieldDef.v(9, "電話", 20, false),
                FieldDef.v(10, "E-Mail", 50, false),
                FieldDef.d(11, "記帳起日", 7, true),
                FieldDef.d(12, "記帳迄日", 7, true),
                FieldDef.v(13, "報酬有無辦理扣免繳憑單申報", 1, false).allowed("Y", "N"),
                FieldDef.v(14, "證書別", 1, true).allowed("1", "2", "3"),
                FieldDef.v(15, "證書年度或國稅別", 3, true),
                FieldDef.v(16, "證書號碼", 7, true),
                FieldDef.v(17, "委任內容及權限註記", 1, true).allowed("1", "2", "3"),
                FieldDef.nv(18, "其他事項內容", 15, false),
                FieldDef.d(19, "委任日期", 7, false),
                FieldDef.nv(20, "公會名稱", 20, false),
                FieldDef.v(21, "會員證號", 11, false)));
        if (!fullBookkeeping) {
            // 情形 0：序號 5~12；情形 1：序號 5~13。其餘免填（官方 PS），
            // 有值即拒絕，避免與註記矛盾。
            int lastRequiredSeq = "0".equals(bookkeeping) ? 12 : 13;
            for (int i = 0; i < card02.size(); i++) {
                if (card02.get(i).seq() > lastRequiredSeq) {
                    card02.set(i, card02.get(i).optional());
                }
            }
            rejectIfPresent(s, "記帳證書別", "記帳證書年度", "記帳證書號碼",
                    "記帳委任內容", "記帳其他事項", "記帳委任日期",
                    "記帳公會名稱", "記帳會員證號");
            if ("0".equals(bookkeeping)) {
                rejectIfPresent(s, "記帳報酬扣繳");
            }
        }
        records.add(CitMediaFormatEngine.buildRecord(
                new CardDef("001", "0002", card02),
                List.of(gui, "001", "0002", bookkeeping,
                        required(s, "記帳人姓名"), required(s, "記帳人身分證"),
                        required(s, "記帳人證號註記"), required(s, "記帳人住址"),
                        optional(s, "記帳人電話"), optional(s, "記帳人電子郵件"),
                        required(s, "記帳起日"), required(s, "記帳迄日"),
                        "0".equals(bookkeeping) ? "" : required(s, "記帳報酬扣繳"),
                        fullBookkeeping ? required(s, "記帳證書別") : "",
                        fullBookkeeping ? required(s, "記帳證書年度") : "",
                        fullBookkeeping ? required(s, "記帳證書號碼") : "",
                        fullBookkeeping ? required(s, "記帳委任內容") : "",
                        fullBookkeeping ? optional(s, "記帳其他事項") : "",
                        fullBookkeeping ? optional(s, "記帳委任日期") : "",
                        fullBookkeeping ? optional(s, "記帳公會名稱") : "",
                        fullBookkeeping ? optional(s, "記帳會員證號") : "")));

        // 03 卡簽證會計師資料（13 欄；簽證別 9 為非會計師簽證）
        String certType = required(s, "簽證別");
        if (!Set.of("1", "2", "3", "9").contains(certType)) {
            throw new BusinessException("簽證別須為 1、2、3 或 9");
        }
        boolean certified = !"9".equals(certType);
        if (!certified) {
            rejectIfPresent(s, "會計師姓名", "會計師身分證", "會計師證號註記",
                    "事務所統編", "會計師電話", "會計師傳真", "會計師證書年度",
                    "會計師證書號碼", "會計師電子郵件");
        }
        List<FieldDef> card03 = new ArrayList<>(List.of(
                FieldDef.v(1, "營利事業統一編號", 8, true),
                FieldDef.v(2, "表號", 3, true).fixed("001"),
                FieldDef.v(3, "流水號", 4, true).fixed("0003"),
                FieldDef.v(4, "會計師簽證別", 1, true).allowed("1", "2", "3", "9"),
                FieldDef.nv(5, "簽證會計師姓名", 30, true),
                FieldDef.v(6, "簽證會計師身分證統一編號", 10, true),
                FieldDef.v(7, "證號註記", 1, true)
                        .allowed("0", "1", "2", "4", "5", "6", "7", "8"),
                FieldDef.v(8, "事務所扣繳統一編號", 8, true),
                FieldDef.v(9, "電話", 20, false),
                FieldDef.v(10, "傳真", 20, true),
                FieldDef.d(11, "稅務代理人證書年度", 3, true),
                FieldDef.v(12, "稅務代理人證書號碼", 5, true),
                FieldDef.v(13, "E-Mail", 50, false)));
        if (!certified) {
            for (int i = 4; i < card03.size(); i++) {
                card03.set(i, card03.get(i).optional());
            }
        }
        records.add(CitMediaFormatEngine.buildRecord(
                new CardDef("001", "0003", card03),
                List.of(gui, "001", "0003", certType,
                        certified ? required(s, "會計師姓名") : "",
                        certified ? required(s, "會計師身分證") : "",
                        certified ? required(s, "會計師證號註記") : "",
                        certified ? required(s, "事務所統編") : "",
                        certified ? optional(s, "會計師電話") : "",
                        certified ? required(s, "會計師傳真") : "",
                        certified ? required(s, "會計師證書年度") : "",
                        certified ? required(s, "會計師證書號碼") : "",
                        certified ? optional(s, "會計師電子郵件") : "")));

        // 04 卡委任代辦申報資料（19 欄；條件必填依官方 PS）
        String agent = required(s, "代辦情形");
        if (!Set.of("1", "2", "3", "4").contains(agent)) {
            throw new BusinessException("代辦情形（委任代辦申報情形註記）須為 1、2、3 或 4");
        }
        boolean agentBasic = "3".equals(agent) || "4".equals(agent);
        boolean agentFull = "4".equals(agent);
        if (!agentBasic) {
            rejectIfPresent(s, "代辦人姓名", "代辦人身分證", "代辦人證號註記",
                    "代辦人住址", "代辦人電話", "代辦人電子郵件", "代辦報酬扣繳",
                    "代辦證書別", "代辦證書年度", "代辦證書號碼", "代辦委任內容",
                    "代辦其他事項", "代辦委任日期", "代辦公會名稱", "代辦會員證號");
        } else if (!agentFull) {
            rejectIfPresent(s, "代辦證書別", "代辦證書年度", "代辦證書號碼",
                    "代辦委任內容", "代辦其他事項", "代辦委任日期",
                    "代辦公會名稱", "代辦會員證號");
        }
        List<FieldDef> card04 = new ArrayList<>(List.of(
                FieldDef.v(1, "營利事業統一編號", 8, true),
                FieldDef.v(2, "表號", 3, true).fixed("001"),
                FieldDef.v(3, "流水號", 4, true).fixed("0004"),
                FieldDef.v(4, "委任代辦申報情形註記", 1, true)
                        .allowed("1", "2", "3", "4"),
                FieldDef.nv(5, "受委任人姓名", 30, true),
                FieldDef.v(6, "身分證統一編號", 10, true),
                FieldDef.v(7, "證號註記", 1, true)
                        .allowed("0", "1", "2", "4", "5", "6", "7", "8"),
                FieldDef.nv(8, "住址", 50, true),
                FieldDef.v(9, "電話", 20, false),
                FieldDef.v(10, "E-Mail", 50, false),
                FieldDef.v(11, "報酬有無辦理扣免繳憑單申報", 1, false).allowed("Y", "N"),
                FieldDef.v(12, "證書別", 1, true).allowed("1", "2", "3"),
                FieldDef.v(13, "證書年度或國稅別", 3, true),
                FieldDef.v(14, "證書號碼", 7, true),
                FieldDef.v(15, "委任內容及權限註記", 1, true).allowed("1", "2"),
                FieldDef.nv(16, "其他事項內容", 15, false),
                FieldDef.d(17, "委任日期", 7, false),
                FieldDef.nv(18, "公會名稱", 20, false),
                FieldDef.v(19, "會員證號", 11, false)));
        int agentLastSeq = agentFull ? 19 : (agentBasic ? 11 : 4);
        for (int i = 0; i < card04.size(); i++) {
            if (card04.get(i).seq() > agentLastSeq) {
                card04.set(i, card04.get(i).optional());
            }
        }
        records.add(CitMediaFormatEngine.buildRecord(
                new CardDef("001", "0004", card04),
                List.of(gui, "001", "0004", agent,
                        agentBasic ? required(s, "代辦人姓名") : "",
                        agentBasic ? required(s, "代辦人身分證") : "",
                        agentBasic ? required(s, "代辦人證號註記") : "",
                        agentBasic ? required(s, "代辦人住址") : "",
                        agentBasic ? optional(s, "代辦人電話") : "",
                        agentBasic ? optional(s, "代辦人電子郵件") : "",
                        agentBasic ? optional(s, "代辦報酬扣繳") : "",
                        agentFull ? required(s, "代辦證書別") : "",
                        agentFull ? required(s, "代辦證書年度") : "",
                        agentFull ? required(s, "代辦證書號碼") : "",
                        agentFull ? required(s, "代辦委任內容") : "",
                        agentFull ? optional(s, "代辦其他事項") : "",
                        agentFull ? optional(s, "代辦委任日期") : "",
                        agentFull ? optional(s, "代辦公會名稱") : "",
                        agentFull ? optional(s, "代辦會員證號") : "")));

        // 05 卡（5 欄）
        records.add(CitMediaFormatEngine.buildRecord(
                new CardDef("001", "0005", List.of(
                        FieldDef.v(1, "營利事業統一編號", 8, true),
                        FieldDef.v(2, "表號", 3, true).fixed("001"),
                        FieldDef.v(3, "流水號", 4, true).fixed("0005"),
                        FieldDef.v(4, "E-Mail 帳號", 50, true),
                        FieldDef.v(5, "營利事業名稱(英文)", 100, true))),
                List.of(gui, "001", "0005",
                        required(s, "電子郵件"), required(s, "英文名稱"))));
        return records;
    }

    // ------------------------------------------------------------------
    // 010 損益及稅額計算表（01 卡 107 項目／02 卡／03 卡）
    // ------------------------------------------------------------------

    /** 01 卡項目排列（申報書表列順序；1100 外匯收入、97 退稅收入）。 */
    static final List<Integer> INCOME_ITEMS = buildIncomeItems();

    private static List<Integer> buildIncomeItems() {
        List<Integer> items = new ArrayList<>();
        items.add(1);
        items.add(1100);
        items.addAll(List.of(2, 3, 4, 5, 6, 7, 8, 9));
        for (int i = 10; i <= 32; i++) {
            items.add(i);
        }
        items.addAll(List.of(33, 104, 34, 35, 137, 36, 38, 39, 40, 41, 43, 44, 97,
                45, 46, 47, 48, 49, 51, 52, 53, 54,
                93, 99, 101, 134, 57, 125, 126, 129, 132, 136, 58, 55, 59, 60,
                112, 119, 95, 118, 113, 62, 63, 135, 64, 65, 116, 117,
                68, 69, 70, 71, 72, 73, 74, 75, 76, 77, 78, 86, 80, 81, 82, 83,
                84, 85, 88, 100, 98, 87, 122, 123, 127, 130));
        return List.copyOf(items);
    }

    /** 獨資合夥免填 16 欄（01 卡附註 7）。 */
    private static final Set<Integer> SOLE_PROPRIETOR_EXEMPT = Set.of(
            60, 112, 119, 95, 118, 113, 62, 63, 135, 64, 65, 116, 117, 122, 129, 132);

    /** 明細欄（帳載＋調整雙欄；其餘為單一金額，帳載填 0）。 */
    private static final Set<Integer> DETAIL_ITEMS = buildDetailItems();

    private static Set<Integer> buildDetailItems() {
        java.util.HashSet<Integer> set = new java.util.HashSet<>(
                List.of(1, 2, 3, 5, 35, 137, 36, 38, 39, 40, 41, 43, 44,
                        46, 47, 48, 49, 51, 52));
        for (int i = 10; i <= 32; i++) {
            set.add(i);
        }
        return Set.copyOf(set);
    }

    /** 人工稅額欄（未填視為 0，UI 明示約定）。 */
    private static final Set<Integer> MANUAL_TAX_ITEMS = Set.of(
            93, 99, 101, 134, 125, 126, 129, 132, 136, 58,
            112, 119, 95, 118, 113, 62, 63, 135, 116);

    /** 營業收入調節說明人工欄（68 必填，其餘未填視為 0）。 */
    private static final Set<Integer> MANUAL_ADJUST_ITEMS = Set.of(
            68, 70, 71, 72, 73, 74, 75, 76, 77, 78, 86, 80, 81, 82, 83, 84, 85,
            88, 100, 98, 87);

    private record IncomeResult(List<MediaRecord> records, long taxableYuan, long taxYuan) {}

    private IncomeResult buildIncome(BookData book, Map<String, String> s,
                                     String gui, String orgType) {
        boolean sole = "5".equals(orgType) || "6".equals(orgType);
        Map<Integer, Long> bookYuan = new LinkedHashMap<>();
        Map<Integer, Long> adjYuan = new LinkedHashMap<>();

        // 明細欄帳載（科目對映組裝）與調整（預設等於帳載）
        for (int item : DETAIL_ITEMS) {
            long minor = book.incomeBookMinor().getOrDefault(item, 0L);
            long yuanValue = yuan(minor, "損益第 " + item + " 欄帳載金額");
            if ((item <= 32) && yuanValue < 0) {
                throw new BusinessException("損益第 " + item + " 欄帳載金額為負（"
                        + yuanValue + " 元），營業收入／成本／費用欄不得為負，拒絕匯出");
            }
            bookYuan.put(item, yuanValue);
            adjYuan.put(item, manualAmount(s, "調整." + item, yuanValue));
        }
        for (String key : s.keySet()) {
            if (key.startsWith("調整.")) {
                int item = parseItemKey(key);
                if (!DETAIL_ITEMS.contains(item) && item != 122 && item != 1100 && item != 97) {
                    throw new BusinessException("補充輸入「" + key
                            + "」不是可調整明細欄（合計欄依公式重算，不得人工覆寫）");
                }
            }
            if (key.startsWith("稅額.")) {
                int item = parseItemKey(key);
                if (!MANUAL_TAX_ITEMS.contains(item) && item != 123 && item != 127 && item != 130) {
                    throw new BusinessException("補充輸入「" + key + "」不是人工稅額欄");
                }
            }
            if (key.startsWith("調節.")) {
                int item = parseItemKey(key);
                if (!MANUAL_ADJUST_ITEMS.contains(item)) {
                    throw new BusinessException("補充輸入「" + key + "」不是營業收入調節說明欄");
                }
            }
        }

        // 合計欄公式（帳載與調整雙欄；審核條件 0101–0110）
        for (Map<Integer, Long> col : List.of(bookYuan, adjYuan)) {
            col.put(4, col.get(1) - col.get(2) - col.get(3));
            col.put(6, col.get(4) - col.get(5));
            long expenseTotal = 0;
            for (int i = 10; i <= 32; i++) {
                expenseTotal += col.get(i);
            }
            col.put(8, expenseTotal);
            col.put(33, col.get(6) - col.get(8));
            col.put(34, col.get(35) + col.get(137) + col.get(36) + col.get(38)
                    + col.get(39) + col.get(40) + col.get(41) + col.get(43) + col.get(44));
            col.put(45, col.get(46) + col.get(47) + col.get(48) + col.get(49)
                    + col.get(51) + col.get(52));
            col.put(53, col.get(33) + col.get(34) - col.get(45));
        }

        // 對帳核心（與現行 10 欄 CSV 同一組裝輸入）
        long bookNetYuan = yuan(book.bookNetIncomeMinor(), "帳面淨利");
        long nonDeductibleYuan = yuan(book.nonDeductibleMinor(), "不可扣抵費用");
        long exemptYuan = yuan(book.exemptMinor(), "免稅所得");
        long lossYuan = yuan(book.lossCarryforwardMinor(), "虧損扣抵");
        if (bookYuan.get(53) != bookNetYuan) {
            throw new BusinessException("損益帳載第 53 欄全年所得額 " + bookYuan.get(53)
                    + " 元與帳面淨利 " + bookNetYuan + " 元不一致（差額 "
                    + (bookYuan.get(53) - bookNetYuan) + " 元），拒絕匯出");
        }
        if (adjYuan.get(53) != bookNetYuan + nonDeductibleYuan) {
            throw new BusinessException("損益調整後第 53 欄 " + adjYuan.get(53)
                    + " 元與帳面淨利＋不可扣抵費用 " + (bookNetYuan + nonDeductibleYuan)
                    + " 元不一致（差額 " + (adjYuan.get(53) - bookNetYuan - nonDeductibleYuan)
                    + " 元）；調整欄淨效果須等於不可扣抵費用，拒絕匯出");
        }

        // 單一金額欄（帳載 0、調整欄填值；01 卡附註 2）
        Map<Integer, Long> single = new LinkedHashMap<>();
        for (int item : MANUAL_TAX_ITEMS) {
            single.put(item, manualAmount(s, "稅額." + item, 0L));
        }
        single.put(57, exemptYuan);
        single.put(55, lossYuan);
        long manualEffect = -(single.get(93) + single.get(99) + single.get(101)
                + single.get(134) + single.get(125) - single.get(126)
                + (sole ? 0 : single.get(129) + single.get(132))
                + single.get(136) + single.get(58));
        long taxableRaw = adjYuan.get(53) + manualEffect - exemptYuan - lossYuan;
        long taxableYuan = Math.max(0L, taxableRaw);
        single.put(59, taxableYuan);
        long taxYuan = sole ? 0L : yuan(
                complianceService.calculateCorporateIncomeTax(
                        taxableYuan * 100L, book.taxYear()).taxPayableMinor(),
                "本年度應納稅額");
        single.put(60, taxYuan);
        long netPayable = taxYuan - single.get(112) - single.get(119) - single.get(95)
                + single.get(118) - single.get(113) + single.get(135)
                - single.get(62) - single.get(63);
        single.put(64, Math.max(0L, netPayable));
        single.put(65, Math.max(0L, -netPayable));
        single.put(117, single.get(65) - single.get(116));
        if (single.get(117) < 0) {
            throw new BusinessException("第 116 欄抵繳金額大於第 65 欄應退還稅額，拒絕匯出");
        }

        // 營業收入調節說明（68 必填；69 衍生；勾稽審核條件 0115–0117）
        Map<Integer, Long> adjustNote = new LinkedHashMap<>();
        for (int item : MANUAL_ADJUST_ITEMS) {
            adjustNote.put(item, manualAmount(s, "調節." + item, 0L));
        }
        if (!s.containsKey("調節.68")) {
            throw new BusinessException("補充輸入缺少「調節.68」（總分支機構申報營業稅銷售額）");
        }
        long diff = adjYuan.get(1) - adjustNote.get(68);
        long explained = adjustNote.get(70) + adjustNote.get(71) + adjustNote.get(72)
                + adjustNote.get(73) + adjustNote.get(74) + adjustNote.get(75)
                - adjustNote.get(76) - adjustNote.get(77) - adjustNote.get(78)
                - adjustNote.get(86) - adjustNote.get(80) - adjustNote.get(81)
                - adjustNote.get(82) - adjustNote.get(83) - adjustNote.get(84)
                - adjustNote.get(85) - adjustNote.get(88) - adjustNote.get(100)
                - adjustNote.get(98) - adjustNote.get(87);
        if (diff != explained) {
            throw new BusinessException("營業收入調節說明勾稽不一致：第 01 欄調整後金額"
                    + "－第 68 欄＝" + diff + " 元，調節項目淨額＝" + explained
                    + " 元（差額 " + (diff - explained) + " 元），拒絕匯出");
        }
        adjustNote.put(69, Math.abs(diff));

        // 其餘單一金額欄
        single.put(1100, manualAmount(s, "調整.1100", 0L));
        single.put(97, manualAmount(s, "調整.97", 0L));
        single.put(122, manualAmount(s, "調整.122",
                yuan(book.incomeBookMinor().getOrDefault(122, 0L), "所得稅費用")));
        single.put(123, manualAmount(s, "稅額.123", 0L));
        single.put(127, manualAmount(s, "稅額.127", 0L));
        single.put(130, manualAmount(s, "稅額.130", 0L));

        // 組裝 01 卡紀錄（每筆 7 項目；獨資合夥排除 16 欄）
        List<Integer> items = INCOME_ITEMS.stream()
                .filter(item -> !sole || !SOLE_PROPRIETOR_EXEMPT.contains(item))
                .toList();
        List<MediaRecord> records = new ArrayList<>();
        int recordCount = (items.size() + 6) / 7;
        for (int r = 0; r < recordCount; r++) {
            List<Integer> chunk = items.subList(r * 7, Math.min(items.size(), (r + 1) * 7));
            List<FieldDef> fields = new ArrayList<>();
            List<String> values = new ArrayList<>();
            fields.add(FieldDef.v(1, "營利事業統一編號", 8, true));
            fields.add(FieldDef.v(2, "表號", 3, true).fixed("010"));
            fields.add(FieldDef.v(3, "流水號", 4, true));
            values.add(gui);
            values.add("010");
            values.add(String.format("%04d", r + 1));
            int seq = 4;
            for (int i = 0; i < chunk.size(); i++) {
                int item = chunk.get(i);
                fields.add(FieldDef.v(seq++, "項目代號(" + (i + 1) + ")", 4, true));
                // 比率欄（07/09/104/54）N(14) 含小數二位（01 卡附註 5 視為 12.2）
                boolean ratio = item == 7 || item == 9 || item == 104 || item == 54;
                FieldDef bookField = FieldDef.n(seq++, "帳載結算金額(" + (i + 1) + ")", 14, true, true);
                FieldDef adjField = FieldDef.n(seq++, "自行依法調整後金額(" + (i + 1) + ")", 14, true, true);
                fields.add(ratio ? bookField.withScale(2) : bookField);
                fields.add(ratio ? adjField.withScale(2) : adjField);
                values.add(String.format("%04d", item));
                values.add(bookColumnValue(item, bookYuan, adjYuan));
                values.add(adjColumnValue(item, bookYuan, adjYuan,
                        single, adjustNote));
            }
            records.add(CitMediaFormatEngine.buildRecord(
                    new CardDef("010", String.format("%04d", r + 1), fields), values));
        }

        // 02 卡（流水號 0017，31 欄）
        records.add(buildIncomeCard02(s, gui, adjYuan.get(4)));
        // 03 卡（流水號 0018，6 欄）
        records.add(CitMediaFormatEngine.buildRecord(
                new CardDef("010", "0018", List.of(
                        FieldDef.v(1, "營利事業統一編號", 8, true),
                        FieldDef.v(2, "表號", 3, true).fixed("010"),
                        FieldDef.v(3, "流水號", 4, true).fixed("0018"),
                        FieldDef.nv(4, "營業稅銷貨退回及折讓金額差異說明", 100, false),
                        FieldDef.nv(5, "第 75 欄說明", 100, false),
                        FieldDef.nv(6, "第 87 欄說明", 100, false))),
                List.of(gui, "010", "0018",
                        optional(s, "128差異說明"), optional(s, "75說明"),
                        optional(s, "87說明"))));
        return new IncomeResult(records, taxableYuan, taxYuan);
    }

    private String bookColumnValue(int item, Map<Integer, Long> bookYuan,
                                 Map<Integer, Long> adjYuan) {
        if (item == 7) {
            return formatRatio(bookYuan.get(6), bookYuan.get(4));
        }
        if (item == 9) {
            return formatRatio(bookYuan.get(8), bookYuan.get(4));
        }
        if (item == 104) {
            return formatRatio(bookYuan.get(33), bookYuan.get(4));
        }
        if (item == 54) {
            return formatRatio(bookYuan.get(53), bookYuan.get(4) + bookYuan.get(34));
        }
        return String.valueOf(bookYuan.getOrDefault(item, 0L));
    }

    private String adjColumnValue(int item, Map<Integer, Long> bookYuan,
                                Map<Integer, Long> adjYuan,
                                Map<Integer, Long> single,
                                Map<Integer, Long> adjustNote) {
        if (item == 7) {
            return formatRatio(adjYuan.get(6), adjYuan.get(4));
        }
        if (item == 9) {
            return formatRatio(adjYuan.get(8), adjYuan.get(4));
        }
        if (item == 104) {
            return formatRatio(adjYuan.get(33), adjYuan.get(4));
        }
        if (item == 54) {
            return formatRatio(adjYuan.get(53), adjYuan.get(4) + adjYuan.get(34));
        }
        if (adjustNote.containsKey(item)) {
            return String.valueOf(adjustNote.get(item));
        }
        if (single.containsKey(item)) {
            return String.valueOf(single.get(item));
        }
        return String.valueOf(adjYuan.getOrDefault(item, 0L));
    }

    /**
     * 比率欄（毛利率 07、費用率 09、營業淨利率 104、純益率 54）：
     * 百分比小數二位（01 卡附註 5 視為 12.2），第三位以下捨去；
     * 分母為零填 0.00（推定口徑，文件揭露）。
     */
    private String formatRatio(long numerator, long denominator) {
        if (denominator == 0) {
            return "0.00";
        }
        long scaled = BigDecimal.valueOf(numerator)
                .multiply(BigDecimal.valueOf(10000L))
                .divide(BigDecimal.valueOf(denominator), 0, RoundingMode.DOWN)
                .longValueExact();
        long abs = Math.abs(scaled);
        return (scaled < 0 ? "-" : "") + (abs / 100) + "."
                + String.format("%02d", abs % 100);
    }

    private MediaRecord buildIncomeCard02(Map<String, String> s, String gui,
                                          long revenueNetAdjYuan) {
        long classified = requiredAmount(s, "分類90金額") + requiredAmount(s, "分類92金額")
                + requiredAmount(s, "分類96金額") + requiredAmount(s, "分類139金額");
        if (classified != revenueNetAdjYuan) {
            throw new BusinessException("營業收入分類表金額合計 " + classified
                    + " 元與第 04 欄營業收入淨額（調整後）" + revenueNetAdjYuan
                    + " 元不一致（差額 " + (classified - revenueNetAdjYuan)
                    + " 元），拒絕匯出");
        }
        String inventoryNote = required(s, "存貨計價方法註記");
        List<FieldDef> fields = List.of(
                FieldDef.v(1, "營利事業統一編號", 8, true),
                FieldDef.v(2, "表號", 3, true).fixed("010"),
                FieldDef.v(3, "流水號", 4, true).fixed("0017"),
                FieldDef.v(4, "第89欄標準代號", 6, true),
                FieldDef.nv(5, "第89欄小業別", 5, true),
                FieldDef.n(6, "第89欄擴大書審純益率／所得額標準", 2, true, false),
                FieldDef.n(7, "第90欄金額", 14, true, true),
                FieldDef.v(8, "第91欄標準代號", 6, true),
                FieldDef.nv(9, "第91欄小業別", 5, true),
                FieldDef.n(10, "第91欄擴大書審純益率／所得額標準", 2, true, false),
                FieldDef.n(11, "第92欄金額", 14, true, true),
                FieldDef.v(12, "第94欄標準代號", 6, true),
                FieldDef.nv(13, "第94欄小業別", 5, true),
                FieldDef.n(14, "第94欄擴大書審純益率／所得額標準", 2, true, false),
                FieldDef.n(15, "第96欄金額", 14, true, true),
                FieldDef.v(16, "第138欄標準代號", 6, true),
                FieldDef.nv(17, "第138欄小業別", 5, true),
                FieldDef.n(18, "第138欄擴大書審純益率／所得額標準", 2, true, false),
                FieldDef.n(19, "第139欄金額", 14, true, true),
                FieldDef.n(20, "128營業稅銷貨退回及折讓金額", 14, true, true),
                FieldDef.v(21, "延用或變更原存貨計價方法", 1, true).allowed("a", "b"),
                FieldDef.v(22, "盤存制度代號", 1, true).allowed("c", "d"),
                FieldDef.v(23, "存貨評價基礎", 1, true).allowed("e", "f"),
                FieldDef.v(24, "存貨計價方法註記", 1, true)
                        .allowed("g", "h", "i", "j", "k"),
                FieldDef.nv(25, "存貨計價方法", 8, "k".equals(inventoryNote)),
                FieldDef.n(26, "揭露事項進貨成本", 14, true, true),
                FieldDef.n(27, "揭露事項費用及損失", 14, true, true),
                FieldDef.nv(28, "第58欄說明", 15, false),
                FieldDef.v(29, "是否適用房地合一課稅新制者", 1, true).allowed("Y", "N"),
                FieldDef.v(30, "產創條例第23條之1有限合夥創投註記", 1, false)
                        .allowed("Y", "N"),
                FieldDef.n(31, "第25欄商譽攤銷金額", 14, false, false));
        return CitMediaFormatEngine.buildRecord(
                new CardDef("010", "0017", fields),
                List.of(gui, "010", "0017",
                        required(s, "標準89代號"), required(s, "標準89小業別"),
                        required(s, "標準89率"), String.valueOf(requiredAmount(s, "分類90金額")),
                        required(s, "標準91代號"), required(s, "標準91小業別"),
                        required(s, "標準91率"), String.valueOf(requiredAmount(s, "分類92金額")),
                        required(s, "標準94代號"), required(s, "標準94小業別"),
                        required(s, "標準94率"), String.valueOf(requiredAmount(s, "分類96金額")),
                        required(s, "標準138代號"), required(s, "標準138小業別"),
                        required(s, "標準138率"), String.valueOf(requiredAmount(s, "分類139金額")),
                        String.valueOf(requiredAmount(s, "營業稅退回折讓128")),
                        required(s, "存貨計價延用變更"), required(s, "盤存制度"),
                        required(s, "存貨評價基礎"), inventoryNote,
                        optional(s, "存貨計價方法"),
                        String.valueOf(requiredAmount(s, "揭露進貨成本")),
                        String.valueOf(requiredAmount(s, "揭露費用損失")),
                        optional(s, "第58欄說明"), required(s, "房地合一適用"),
                        optional(s, "產創23-1適用"),
                        s.containsKey("商譽攤銷25")
                                ? String.valueOf(requiredAmount(s, "商譽攤銷25")) : ""));
    }

    // ------------------------------------------------------------------
    // 030 資產負債表（01 卡 167 項目／02 卡）
    // ------------------------------------------------------------------

    /** 01 卡項目排列（申報書第 3 頁左欄資產、右欄負債及權益表列順序）。 */
    static final List<String> BALANCE_ITEMS = List.of(
            "1100", "1111", "1112", "1113", "1114", "1151", "1154", "1158", "1161",
            "1157", "1159", "1125", "1126", "1121", "1122", "1123", "1124", "1129",
            "1130", "1131", "1132", "1133", "1134", "1135", "1136", "1138", "1137",
            "1140", "1141", "1142", "1143", "1144", "1145", "1149",
            "1190", "1191", "1192", "1193", "1199", "1200", "1300", "1302",
            "1612", "1615", "1621", "1622", "1618", "1630", "1631", "1640", "1641",
            "1400", "1410", "1411", "1431", "1432", "1433", "1441", "1442", "1443",
            "1451", "1452", "1453", "1461", "1462", "1463", "1470",
            "1491", "1492", "1493", "1541", "1542", "1543", "1421", "1422", "1423",
            "1551", "1552", "1553", "1510", "1511", "1512", "1710", "1711", "1712",
            "1900", "1901", "1902", "1903", "1904", "1000",
            "2100", "2110", "2111", "2112", "2113", "2119", "2140", "2150", "2170",
            "2180", "2126", "2120", "2121", "2130", "2131", "2132", "2133", "2134",
            "2135", "2136", "2137", "2138", "2190", "2191", "2192", "2193", "2195",
            "2196", "2200", "2210", "2220", "2230", "2240", "2260", "2270", "2280",
            "2281", "2282", "2290", "2900", "2910", "2940", "2951", "2970", "2999",
            "2000", "3100", "3110", "3130", "3120", "3300", "3400", "3410", "3411",
            "3412", "3420", "3421", "3422", "3430", "3431", "3432", "3434", "3435",
            "3440", "3450", "3500", "3502", "3503", "3504", "3505", "3507", "3508",
            "3506", "3600", "3000", "9000");

    /** 明細項目可為負者（累積虧損、本期損益、其他權益等）。 */
    private static final Set<String> BALANCE_NEGATIVE_ALLOWED = Set.of(
            "3432", "3434", "3435", "3440", "3502", "3503", "3505", "3507");

    private record BalanceResult(List<MediaRecord> records, long totalYuan) {}

    private BalanceResult buildBalance(BookData book, Map<String, String> s,
                                       String gui, int rocYear) {
        Map<String, Long> v = new LinkedHashMap<>();
        for (String item : BALANCE_ITEMS) {
            v.put(item, 0L);
        }
        for (var entry : book.balanceMinor().entrySet()) {
            if (!v.containsKey(entry.getKey())) {
                throw new BusinessException("資產負債項目代號 " + entry.getKey()
                        + " 不在官方 167 項目內，拒絕匯出");
            }
            long yuanValue = yuan(entry.getValue(), "資產負債項目 " + entry.getKey());
            if (yuanValue < 0 && !BALANCE_NEGATIVE_ALLOWED.contains(entry.getKey())) {
                throw new BusinessException("資產負債項目 " + entry.getKey() + " 餘額為負（"
                        + yuanValue + " 元），拒絕匯出（請核對科目方向）");
            }
            v.put(entry.getKey(), yuanValue);
        }
        // 合計公式（審核條件 0301–0334；1543/1423 未列入 1200 公式，依原文）
        v.put("1130", v.get("1131") + v.get("1132") + v.get("1133") + v.get("1134")
                + v.get("1135") + v.get("1136") + v.get("1138") - v.get("1137"));
        v.put("1140", v.get("1141") + v.get("1142") + v.get("1143")
                + v.get("1144") + v.get("1145") + v.get("1149"));
        v.put("1190", v.get("1191") + v.get("1192") + v.get("1193") + v.get("1199"));
        v.put("1100", v.get("1111") + v.get("1112") + v.get("1113") + v.get("1114")
                + v.get("1151") + v.get("1154") + v.get("1158") + v.get("1161")
                + v.get("1157") - v.get("1159") + v.get("1125") - v.get("1126")
                + (v.get("1121") - v.get("1122")) + (v.get("1123") - v.get("1124"))
                + v.get("1129") + v.get("1130") + v.get("1140") + v.get("1190"));
        v.put("1400", (v.get("1410") - v.get("1411"))
                + (v.get("1431") - v.get("1432") - v.get("1433"))
                + (v.get("1441") - v.get("1442") - v.get("1443"))
                + (v.get("1451") - v.get("1452") - v.get("1453"))
                + (v.get("1461") - v.get("1462") - v.get("1463")) + v.get("1470")
                + (v.get("1491") - v.get("1492") - v.get("1493")));
        v.put("1900", v.get("1901") + v.get("1902") + v.get("1903") + v.get("1904"));
        v.put("1200", v.get("1300") - v.get("1302") + v.get("1612") + v.get("1615")
                + v.get("1621") + v.get("1622") + v.get("1618") + v.get("1630")
                - v.get("1631") + v.get("1640") - v.get("1641") + v.get("1400")
                + (v.get("1541") - v.get("1542")) + (v.get("1421") - v.get("1422"))
                + (v.get("1551") - v.get("1552") - v.get("1553"))
                + (v.get("1510") - v.get("1511") - v.get("1512"))
                + (v.get("1710") - v.get("1711") - v.get("1712")) + v.get("1900"));
        v.put("1000", v.get("1100") + v.get("1200"));
        v.put("2110", v.get("2111") + v.get("2112") + v.get("2113") + v.get("2119"));
        v.put("2130", v.get("2131") + v.get("2132") + v.get("2133")
                + v.get("2134") + v.get("2135"));
        v.put("2136", v.get("2137") + v.get("2138"));
        v.put("2190", v.get("2191") + v.get("2192") + v.get("2193")
                + v.get("2195") + v.get("2196"));
        v.put("2100", v.get("2110") + v.get("2120") + v.get("2121") + v.get("2130")
                + v.get("2136") + v.get("2140") + v.get("2150") + v.get("2170")
                + v.get("2180") + v.get("2126") + v.get("2190"));
        v.put("2900", v.get("2910") + v.get("2940") + v.get("2951")
                + v.get("2970") + v.get("2999"));
        v.put("2200", v.get("2210") + v.get("2220") + v.get("2230") + v.get("2240")
                + v.get("2260") + v.get("2270") + v.get("2280") + v.get("2281")
                + v.get("2282") + v.get("2290") + v.get("2900"));
        v.put("2000", v.get("2100") + v.get("2200"));
        v.put("3100", v.get("3110") + v.get("3130") - v.get("3120"));
        v.put("3410", v.get("3411") + v.get("3412"));
        v.put("3420", v.get("3421") + v.get("3422"));
        v.put("3430", v.get("3431") + v.get("3432") + v.get("3434") + v.get("3435"));
        v.put("3400", v.get("3410") + v.get("3420") + v.get("3430")
                + v.get("3440") - v.get("3450"));
        v.put("3500", v.get("3502") + v.get("3503") + v.get("3504") + v.get("3505")
                + v.get("3506") + v.get("3507") + v.get("3508"));
        v.put("3000", v.get("3100") + v.get("3300") + v.get("3400")
                + v.get("3500") - v.get("3600"));
        v.put("9000", v.get("2000") + v.get("3000"));
        if (!v.get("1000").equals(v.get("9000"))) {
            throw new BusinessException("資產負債表不平衡：資產總額 " + v.get("1000")
                    + " 元，負債及權益總額 " + v.get("9000") + " 元（差額 "
                    + (v.get("1000") - v.get("9000")) + " 元），拒絕匯出");
        }

        List<MediaRecord> records = new ArrayList<>();
        int recordCount = (BALANCE_ITEMS.size() + 11) / 12;
        for (int r = 0; r < recordCount; r++) {
            List<String> chunk = BALANCE_ITEMS.subList(
                    r * 12, Math.min(BALANCE_ITEMS.size(), (r + 1) * 12));
            List<FieldDef> fields = new ArrayList<>();
            List<String> values = new ArrayList<>();
            fields.add(FieldDef.v(1, "營利事業統一編號", 8, true));
            fields.add(FieldDef.v(2, "表號", 3, true).fixed("030"));
            fields.add(FieldDef.v(3, "流水號", 4, true));
            values.add(gui);
            values.add("030");
            values.add(String.format("%04d", r + 1));
            int seq = 4;
            for (int i = 0; i < chunk.size(); i++) {
                fields.add(FieldDef.v(seq++, "項目代號(" + (i + 1) + ")", 4, true));
                fields.add(FieldDef.n(seq++, "金額(" + (i + 1) + ")", 14, true, true));
                values.add(chunk.get(i));
                values.add(String.valueOf(v.get(chunk.get(i))));
            }
            records.add(CitMediaFormatEngine.buildRecord(
                    new CardDef("030", String.format("%04d", r + 1), fields), values));
        }
        // 02 卡明細（流水號 0015，6 欄）
        String propertyMethod = required(s, "財產目錄方式");
        records.add(CitMediaFormatEngine.buildRecord(
                new CardDef("030", "0015", List.of(
                        FieldDef.v(1, "營利事業統一編號", 8, true),
                        FieldDef.v(2, "表號", 3, true).fixed("030"),
                        FieldDef.v(3, "流水號", 4, true).fixed("0015"),
                        FieldDef.d(4, "日期", 7, true),
                        FieldDef.v(5, "財產目錄填報方式", 1, true).allowed("1", "2"),
                        FieldDef.n(6, "編號1510商譽金額", 14, false, false))),
                List.of(gui, "030", "0015", String.format("%03d1231", rocYear),
                        propertyMethod,
                        s.containsKey("商譽金額")
                                ? String.valueOf(requiredAmount(s, "商譽金額")) : "")));
        return new BalanceResult(records, v.get("1000"));
    }

    // ------------------------------------------------------------------
    // 共用小工具
    // ------------------------------------------------------------------

    /** 分→元，非整元拒絕（不四捨五入）。 */
    static long yuan(long minor, String label) {
        if (minor % 100L != 0L) {
            throw new BusinessException(label + "非整元（" + minor
                    + " 分），官方格式金額以元計，拒絕匯出（不四捨五入）");
        }
        return minor / 100L;
    }

    private static String required(Map<String, String> s, String key) {
        String value = s.get(key);
        if (value == null || value.isBlank()) {
            throw new BusinessException("補充輸入缺少「" + key + "」（必要欄位）");
        }
        return value.trim();
    }

    private static String optional(Map<String, String> s, String key) {
        String value = s.get(key);
        return value == null ? "" : value.trim();
    }

    private static void rejectIfPresent(Map<String, String> s, String... keys) {
        for (String key : keys) {
            String value = s.get(key);
            if (value != null && !value.isBlank()) {
                throw new BusinessException("補充輸入「" + key
                        + "」與所選註記矛盾（此情形應免填），拒絕匯出");
            }
        }
    }

    /** 人工金額（元，整數，可負）；未填回傳預設值。 */
    private static long manualAmount(Map<String, String> s, String key, long defaultValue) {
        String value = s.get(key);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        return parseYuan(key, value.trim());
    }

    private static long requiredAmount(Map<String, String> s, String key) {
        return parseYuan(key, required(s, key));
    }

    private static long parseYuan(String key, String value) {
        if (!value.matches("-?\\d+")) {
            throw new BusinessException("補充輸入「" + key + "」須為整數金額（元）");
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new BusinessException("補充輸入「" + key + "」金額超出範圍", e);
        }
    }

    private static int parseItemKey(String key) {
        String suffix = key.substring(key.indexOf('.') + 1);
        if (!suffix.matches("\\d+")) {
            throw new BusinessException("補充輸入「" + key + "」欄號格式錯誤");
        }
        return Integer.parseInt(suffix);
    }
}
