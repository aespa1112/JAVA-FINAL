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
 * 營利事業所得稅結算申報媒體檔案（{@code .001}）匯出器（U 批
 * 2026-12-20 引擎＋001／010／030；V 批 2026-12-21 加入第 4 頁
 * 營業成本明細表 040、第 5 頁其他費用 05A／製造費用 05B／研究
 * 發展費 05C、第 6–7 頁有列支限額之項目標準計算表 060（16 卡）、
 * 第 10 頁盈餘分配表或盈虧撥補表 151、第 11 頁未分配盈餘申報書
 * 160、第 C3 頁財產目錄 110；W 批 2026-12-21 加入第 2 頁所得
 * 基本稅額申報表 020、第 8 頁表一／表二扣繳調節 09A／09B
 * （表三 09C、表四 09D 未實作）、第 9 頁投資人明細及分配盈餘表
 * 130、第 13 頁直接劃撥退稅同意書 05D、第 C4 頁股東股份轉讓
 * 通報表 120 本稅內表號，另採媒申獨立檔待 AA 批）。後續 X–AA 批
 * 逐表加入其餘表號，
 * 本批檔案仍<b>不完整</b>，不得作為完整申報檔使用。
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
 * （如第 59 欄公式含 129、不含 133）。V 批逐卡核對：040 共 3 卡
 * （01 卡 39 項目 6 筆、02 卡 9 欄、03 卡加減其他名稱最多 10 筆）、
 * 05A 每筆 2 項目變動筆數、05B 19 項目 3 筆、05C 22 項目 4 筆、
 * 060 共 16 卡 225 欄（流水號 0001–0012、A011、0014–0016，無
 * 0013）、151 共 2 卡（01 卡 58 項目 9 筆、02 卡分配日 7 欄）、
 * 160 共 4 卡（01 卡 24 項目 2 筆、02 卡項目名稱最多 4 筆、03 卡
 * 分配／提列年度拆分 9 欄、04 卡特別盈餘公積變動 7 欄）、110
 * 每筆 23 欄變動筆數。項目代號與公式取自 114 年度申報書第 4、5、
 * 6、7、10、11 頁（臺北國稅局書表，115-02-10 更新）表列公式，
 * 跨表勾稽另參財政部南區國稅局《營利事業所得稅電子結（決）算及
 * 清算申報作業要點》媒申審核條件（040 錯誤代號 0401–0411、05
 * 系列 0501–0514、151 系列 1511–1524、160 系列 1601–1623、110
 * 系列 1102–1103、缺表／免填 0016、0021–0028）；060 無對應審核
 * 條件段落，超限調減依表列 (B-A) 衍生（下限 0，見文件揭露）。
 * W 批逐卡核對：020 共 5 卡（01 卡 36 欄、02 卡 16 欄、03 卡
 * 26 欄、04 卡 66 欄、05 卡 6 欄；04 卡序號原文重複 28、缺 29，
 * 本系統以連續序號 4–66 共 63 個金額欄組裝並揭露）、09A 共 2 卡
 * （01 卡 15 欄滿 9 筆、02 卡 6 欄 1 筆，合計滿 10 筆）、09B
 * 1 卡 14 欄（7 類別全列，滿足至少 5 筆）、130 共 3 卡（01 卡
 * 19 欄、02 卡 7 欄、03 卡 26 欄多筆）、05D 1 卡 8 欄（0 至
 * 1 筆）、120 共 2 卡（01 卡 10 欄、02 卡 21 欄多筆）。W 批
 * 跨表勾稽格式文件未明定者一律標推定口徑（見各 builder 註解與
 * docs §2.7），不冒充官方審核條件。</p>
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
            + "Ver114.1（115 年 2 月 3 日）；目前含基本資料（001）、"
            + "損益及稅額計算表（010）、所得基本稅額申報表（020）、"
            + "資產負債表（030）、營業成本明細表"
            + "（040）、其他費用（05A）、製造費用（05B）、研究發展費（05C）、"
            + "有列支限額之項目標準計算表（060）、扣繳調節表一／表二"
            + "（09A／09B）、投資人明細及分配盈餘表（130）、盈餘分配表或"
            + "盈虧撥補表（151）、未分配盈餘申報書（160）、直接劃撥退稅"
            + "同意書（05D）、財產目錄（110）、股東股份轉讓通報表（120），"
            + "整份申報書其餘表（外籍專業人士 09C、關係人揭露檢核 09D、"
            + "關係人 B 系列、房地合一 C1、租稅減免等）"
            + "尚未實作，本檔不完整、不可作為完整申報檔；機關團體、清算、"
            + "國別報告書不在範圍。仍非申報本身，官方審核程式檢核與遞送"
            + "不在本系統範圍，僅供內部試算（INTERNAL_ESTIMATE_ONLY），"
            + "不宣稱可直接申報。";

    /** 已實作表號序（官方目錄順序；V–AA 批逐表加入）。 */
    static final List<String> TABLE_ORDER = List.of(
            "001", "010", "020", "030", "040", "05A", "05B", "05C", "060",
            "09A", "09B", "130", "151", "160", "05D", "110", "120");

    /**
     * 帳上組裝資料（金額以分計）。
     *
     * @param incomeBookMinor  010 明細欄帳載金額（欄號→分；含 122 所得稅
     *                         費用備忘，匯出時帳載欄填 0、調整欄預設此值）
     * @param balanceMinor     030 明細項目餘額（項目代號→分，抵減項目
     *                         以正數表示，3440 本期損益可為負）
     */
    /** 05A 其他費用明細一項（帳載金額以分計；調整欄人工補充）。 */
    public record OtherExpenseItem(String name, long bookMinor) {}

    /**
     * 110 財產目錄一項（固定資產帳組裝；金額以分計）。
     * category 為官方財產分類代號（01/06/07/08/09/10/11/02/03/04/05/12），
     * method 為折舊或攤折方法註記（1 平均 2 定率 3 年數 4 產量 5 工時 6 其他，
     * 土地可空白），acquireDate 為民國日期 7 位，quantity 為數量文字
     * （N(10.2)，如 "1" 或 "2.50"）。
     */
    public record PropertyItem(String assetCode, String name, String category,
                               String address, String quantity, String unit,
                               String acquireDate, long costMinor,
                               long improvementMinor, long salvageMinor,
                               int usefulYears, long currentDepreciationMinor,
                               long accumulatedMinor, String method,
                               String remark, int priorUsedYears) {}

    public record BookData(String gui, String companyName, int taxYear,
                           long bookNetIncomeMinor, long nonDeductibleMinor,
                           long exemptMinor, long lossCarryforwardMinor,
                           long taxableIncomeMinor, long taxPayableMinor,
                           Map<Integer, Long> incomeBookMinor,
                           Map<String, Long> balanceMinor,
                           Map<String, Long> costBookMinor,
                           Map<String, Long> manufacturingBookMinor,
                           List<OtherExpenseItem> otherExpenseItems,
                           List<PropertyItem> propertyItems,
                           Long priorYearAfterTaxMinor) {
        public BookData {
            incomeBookMinor = Map.copyOf(incomeBookMinor);
            balanceMinor = Map.copyOf(balanceMinor);
            costBookMinor = costBookMinor == null ? Map.of() : Map.copyOf(costBookMinor);
            manufacturingBookMinor = manufacturingBookMinor == null
                    ? Map.of() : Map.copyOf(manufacturingBookMinor);
            otherExpenseItems = otherExpenseItems == null
                    ? List.of() : List.copyOf(otherExpenseItems);
            propertyItems = propertyItems == null ? List.of() : List.copyOf(propertyItems);
        }

        /** U 批相容建構子（V 批明細為空、前年度稅後淨利未知）。 */
        public BookData(String gui, String companyName, int taxYear,
                        long bookNetIncomeMinor, long nonDeductibleMinor,
                        long exemptMinor, long lossCarryforwardMinor,
                        long taxableIncomeMinor, long taxPayableMinor,
                        Map<Integer, Long> incomeBookMinor,
                        Map<String, Long> balanceMinor) {
            this(gui, companyName, taxYear, bookNetIncomeMinor, nonDeductibleMinor,
                    exemptMinor, lossCarryforwardMinor, taxableIncomeMinor,
                    taxPayableMinor, incomeBookMinor, balanceMinor,
                    Map.of(), Map.of(), List.of(), List.of(), null);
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
            "財產目錄方式", "商譽金額",
            // V 批：040 02 卡揭露、05A 剔除、060 卡選擇
            "成本揭露常規增加", "成本揭露常規減少", "成本揭露盤盈",
            "成本揭露盤損", "成本差異理由", "成本差異金額",
            "其他費用剔除673", "限額卡",
            // V 批：151 分配日、160 註記／拆分／特別盈餘公積
            "盈餘分配日1", "盈餘分配日2", "盈餘分配日3", "盈餘分配日4",
            "未分配註記",
            "未分配8分配前年", "未分配8分配當年",
            "未分配9提列前年", "未分配9提列當年",
            "未分配11提列前年", "未分配11提列當年",
            "特別公積期初", "特別公積提列", "特別公積撥充", "特別公積彌補",
            // W 批：020 免填註記、09A 附註、130 情形／C4、05D 退稅、120 股東
            "基本稅額免填", "表一附註一非股份", "表一附註一股份", "表一附註二",
            "投資人情形", "是否需填C4", "投資人另採方式", "無票面金額股",
            "決算未辦上年度", "擴建計畫名稱", "擴建核准日期", "擴建核准文號",
            "擴建預計完工日",
            "退稅註記", "退稅金融機構類別", "退稅金融機構代號", "退稅帳號",
            "退稅存款類別",
            "股東轉讓情形", "股東另採方式", "股東發行代號", "股東每股面額",
            "股東每股淨值", "股東已發行股數");

    private static final List<String> KEY_PREFIXES = List.of(
            "調整.", "稅額.", "調節.",
            // V 批明細鍵（金額以元計；合計／衍生欄輸入即拒絕）
            "成本.", "成本調整.", "成本名稱.",
            "其他費用.", "其他費用調整.",
            "製造.", "製造調整.", "研發.", "研發調整.",
            "限額.", "盈餘.", "未分配.", "未分配名稱.",
            "財產分類.", "財產地址.", "財產單位.", "財產數量.", "財產備註.",
            // W 批明細鍵（金額以元計；合計／衍生欄輸入即拒絕）
            "基本稅額.", "基本稅額明細.", "基本稅額證券.", "基本稅額國際.",
            "基本稅額其他.", "表一.", "表二.", "投資人資本.");

    /**
     * 補充鍵是否已知（固定鍵、前綴鍵、人工明細 財產／投資人／轉讓
     * {@code <序號>.<欄>}）。
     */
    private static boolean isKnownKey(String key) {
        return FIXED_KEYS.contains(key)
                || KEY_PREFIXES.stream().anyMatch(key::startsWith)
                || key.matches("(財產|投資人|轉讓)\\d+\\..+");
    }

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
            if (!isKnownKey(key)) {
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
            if (!isKnownKey(key)) {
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
        // W 批 020（官方表號序在 010 之後、030 之前）
        records.addAll(buildBasicTax(s, gui, income));
        BalanceResult balance = buildBalance(book, s, gui, rocYear);
        records.addAll(balance.records());
        // V 批（官方表號序：040、05A、05B、05C、060、151、160、110）
        records.addAll(buildCostAndExpenses(book, s, gui, income));
        records.addAll(buildLimitTable(book, s, gui, income));
        // W 批 09A／09B（060 之後、130 之前；09C／09D 未實作）
        records.addAll(buildWithholdingReconciliation(s, gui, income));
        boolean earningsExempt = isEarningsExempt(s, orgType, rocYear);
        Map<String, Long> earnings = Map.of();
        List<MediaRecord> earningsRecords = List.of();
        List<MediaRecord> undistributedRecords = List.of();
        if (earningsExempt) {
            rejectEarningsKeys(s);
        } else {
            EarningsResult earningsResult = buildEarnings(book, s, gui, orgType, balance);
            earningsRecords = earningsResult.records();
            earnings = earningsResult.values();
            undistributedRecords = buildUndistributed(book, s, gui, income, earnings);
        }
        // W 批 130（151 之前；分配與 151 無官方等式，見 builder 註解）
        InvestorsResult investors = buildInvestors(s, gui, orgType);
        records.addAll(investors.records());
        records.addAll(earningsRecords);
        records.addAll(undistributedRecords);
        // W 批 05D（160 之後、110 之前；0 至 1 筆）
        records.addAll(buildRefundConsent(s, gui, income));
        records.addAll(buildPropertyCatalogue(book, s, gui, rocYear,
                balance.propertyMethod()));
        // W 批 120（110 之後；是否需填 C4 與 130 01 卡序號 16 一致）
        records.addAll(buildShareTransfer(s, gui, balance, investors.needC4()));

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

    private record IncomeResult(List<MediaRecord> records, long taxableYuan, long taxYuan,
                                Map<Integer, Long> bookYuan, Map<Integer, Long> adjYuan,
                                Map<Integer, Long> single) {}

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
        return new IncomeResult(records, taxableYuan, taxYuan, bookYuan, adjYuan, single);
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

    private record BalanceResult(List<MediaRecord> records, long totalYuan,
                                 Map<String, Long> values, String propertyMethod) {}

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
        return new BalanceResult(records, v.get("1000"), v, propertyMethod);
    }

    // ------------------------------------------------------------------
    // V 批：040 營業成本／05A 其他費用／05B 製造費用／05C 研究發展費
    // ------------------------------------------------------------------

    /** 040 項目代號（申報書第 4 頁表列順序，39 項目）。 */
    static final List<String> COST_ITEMS = List.of(
            "0101", "0202", "0303", "0304", "0305", "0900",
            "1000", "1100", "1200", "1201", "1202", "1306",
            "1400", "1500", "1600", "1601", "1602", "1707",
            "1808", "1909", "2000", "2110", "2211", "2212", "2213", "3000",
            "3114", "3215", "3216", "3217", "3318", "4019", "5000",
            "6000", "7000", "8000", "8100", "8500", "9000");

    /** 040 合計欄（公式衍生，人工輸入拒絕）。 */
    private static final Set<String> COST_DERIVED = Set.of(
            "0900", "1306", "1707", "2000", "3000", "5000", "9000");

    /** 040 加／減：其他項目（03 卡存放名稱，僅此 10 代號）。 */
    private static final List<String> COST_OTHER_ITEMS = List.of(
            "0304", "0305", "1201", "1202", "1601", "1602",
            "2212", "2213", "3216", "3217");

    /** 05B 製造費用項目代號（申報書第 5 頁，19 項目；0099 合計衍生）。 */
    static final List<String> MANUFACTURING_ITEMS = List.of(
            "0001", "0002", "0003", "0004", "0005", "0006", "0007", "0008",
            "0009", "0010", "0011", "0012", "0013", "0014", "0015", "0016",
            "0090", "0091", "0099");

    /** 05C 研究發展費項目代號（申報書第 5 頁，22 項目；2900 合計衍生）。 */
    static final List<String> RESEARCH_ITEMS = List.of(
            "2901", "2902", "2903", "2904", "2905", "2906", "2907", "2908",
            "2909", "2910", "2911", "2912", "2913", "2914", "2915", "2916",
            "2917", "2918", "2919", "2920", "2991", "2900");

    /**
     * 040／05A／05B／05C 組裝與跨表勾稽（審核條件 0408、0502、0511、
     * 0513）：040 第 9000 欄＝010 第 05 欄、05B 第 0099 欄＝040 第
     * 1909 欄、05A 明細合計＝010 第 32 欄（調整欄減 67 條第 3 項
     * 剔除數）、05C 第 2900 欄＝010 第 29 欄，帳載與調整雙欄分別
     * 勾稽，不符整份拒絕。帳載明細由組裝對映帶入，人工以
     * {@code 成本.<代號>} 等鍵覆寫／重分類，調整欄預設等於帳載、
     * 以 {@code 成本調整.<代號>} 等鍵調整；合計欄一律公式衍生。
     */
    private List<MediaRecord> buildCostAndExpenses(BookData book, Map<String, String> s,
                                                   String gui, IncomeResult income) {
        // 040 帳載／調整
        Map<String, Long> costBook = detailColumn(s, "成本.", COST_ITEMS, COST_DERIVED,
                book.costBookMinor(), "營業成本");
        Map<String, Long> costAdj = adjustedColumn(s, "成本調整.", COST_ITEMS,
                COST_DERIVED, costBook, "營業成本");
        computeCostTotals(costBook);
        computeCostTotals(costAdj);
        requireEqual("營業成本明細表 040 第 9000 欄帳載金額", costBook.get("9000"),
                "損益表 010 第 05 欄營業成本帳載金額", income.bookYuan().get(5));
        requireEqual("營業成本明細表 040 第 9000 欄調整後金額", costAdj.get("9000"),
                "損益表 010 第 05 欄營業成本調整後金額", income.adjYuan().get(5));
        for (String total : List.of("0900", "1306", "1707", "2000", "3000", "5000", "9000")) {
            if (costBook.get(total) < 0 || costAdj.get(total) < 0) {
                throw new BusinessException("營業成本明細表 040 第 " + total
                        + " 欄合計為負，拒絕匯出（請核對成本明細）");
            }
        }

        // 05B 製造費用（0099＝明細合計－0091 剔除數；勾稽 040 第 1909 欄）
        Map<String, Long> mfgBook = detailColumn(s, "製造.", MANUFACTURING_ITEMS,
                Set.of("0099"), book.manufacturingBookMinor(), "製造費用");
        Map<String, Long> mfgAdj = adjustedColumn(s, "製造調整.", MANUFACTURING_ITEMS,
                Set.of("0099"), mfgBook, "製造費用");
        mfgBook.put("0099", sumExcept(mfgBook, "0099", "0091") - mfgBook.get("0091"));
        mfgAdj.put("0099", sumExcept(mfgAdj, "0099", "0091") - mfgAdj.get("0091"));
        requireEqual("製造費用明細表 05B 第 0099 欄帳載金額", mfgBook.get("0099"),
                "營業成本明細表 040 第 1909 欄製造費用帳載金額", costBook.get("1909"));
        requireEqual("製造費用明細表 05B 第 0099 欄調整後金額", mfgAdj.get("0099"),
                "營業成本明細表 040 第 1909 欄製造費用調整後金額", costAdj.get("1909"));

        // 05C 研究發展費（2900＝明細合計，調整欄減 2991；勾稽 010 第 29 欄）
        Map<String, Long> rdBook = detailColumn(s, "研發.", RESEARCH_ITEMS,
                Set.of("2900"), Map.of(), "研究發展費");
        Map<String, Long> rdAdj = adjustedColumn(s, "研發調整.", RESEARCH_ITEMS,
                Set.of("2900"), rdBook, "研究發展費");
        rdBook.put("2900", sumExcept(rdBook, "2900", "2991") - rdBook.get("2991"));
        rdAdj.put("2900", sumExcept(rdAdj, "2900", "2991") - rdAdj.get("2991"));
        requireEqual("研究發展費明細表 05C 第 2900 欄帳載金額", rdBook.get("2900"),
                "損益表 010 第 29 欄研究發展費帳載金額", income.bookYuan().get(29));
        requireEqual("研究發展費明細表 05C 第 2900 欄調整後金額", rdAdj.get("2900"),
                "損益表 010 第 29 欄研究發展費調整後金額", income.adjYuan().get(29));

        List<MediaRecord> records = new ArrayList<>();
        records.addAll(tripleRecords(gui, "040", COST_ITEMS, costBook, costAdj, 7, 4));
        // 040 02 卡揭露事項（9 欄；差異理由／金額選填）
        records.add(CitMediaFormatEngine.buildRecord(
                new CardDef("040", "0007", List.of(
                        FieldDef.v(1, "營利事業統一編號", 8, true),
                        FieldDef.v(2, "表號", 3, true).fixed("040"),
                        FieldDef.v(3, "流水號", 4, true).fixed("0007"),
                        FieldDef.n(4, "揭露一、依常規交易方法調整增加金額", 14, true, false),
                        FieldDef.n(5, "揭露一、依常規交易方法調整減少金額", 14, true, false),
                        FieldDef.n(6, "揭露二、本期商品盤盈金額", 14, true, false),
                        FieldDef.n(7, "揭露二、本期商品盤損金額", 14, true, false),
                        FieldDef.nv(8, "附註三差異理由", 100, false),
                        FieldDef.n(9, "附註三差異金額", 14, false, false))),
                List.of(gui, "040", "0007",
                        String.valueOf(manualAmount(s, "成本揭露常規增加", 0L)),
                        String.valueOf(manualAmount(s, "成本揭露常規減少", 0L)),
                        String.valueOf(manualAmount(s, "成本揭露盤盈", 0L)),
                        String.valueOf(manualAmount(s, "成本揭露盤損", 0L)),
                        optional(s, "成本差異理由"),
                        s.containsKey("成本差異金額")
                                ? String.valueOf(requiredAmount(s, "成本差異金額")) : "")));
        // 040 03 卡加／減：其他項目名稱（金額非零須填名稱，推定口徑）
        int otherSerial = 8;
        for (String code : COST_OTHER_ITEMS) {
            String name = optional(s, "成本名稱." + code);
            boolean nonzero = costBook.get(code) != 0 || costAdj.get(code) != 0;
            if (nonzero && name.isBlank()) {
                throw new BusinessException("補充輸入缺少「成本名稱." + code
                        + "」（040 加／減：其他項目金額非零須填項目名稱）");
            }
            if (!name.isBlank()) {
                String serial = String.format("%04d", otherSerial++);
                records.add(CitMediaFormatEngine.buildRecord(
                        new CardDef("040", serial, List.of(
                                FieldDef.v(1, "營利事業統一編號", 8, true),
                                FieldDef.v(2, "表號", 3, true).fixed("040"),
                                FieldDef.v(3, "流水號", 4, true),
                                FieldDef.v(4, "項目代號", 4, true).allowed(code),
                                FieldDef.nv(5, "加/減：其他項目名稱", 20, true))),
                        List.of(gui, "040", serial, code, name)));
            }
        }
        for (String key : s.keySet()) {
            if (key.startsWith("成本名稱.")
                    && !COST_OTHER_ITEMS.contains(key.substring("成本名稱.".length()))) {
                throw new BusinessException("補充輸入「" + key
                        + "」代號不在 040 加／減：其他項目內");
            }
        }
        records.addAll(buildOtherExpenses(book, s, gui, income));
        records.addAll(tripleRecords(gui, "05B", MANUFACTURING_ITEMS, mfgBook, mfgAdj, 7, 4));
        records.addAll(tripleRecords(gui, "05C", RESEARCH_ITEMS, rdBook, rdAdj, 7, 4));
        return records;
    }

    /** 040 合計公式（申報書第 4 頁表列；審核條件 0401–0407）。 */
    private static void computeCostTotals(Map<String, Long> v) {
        v.put("0900", v.get("0101") + v.get("0202") - v.get("0303")
                + v.get("0304") - v.get("0305"));
        v.put("1306", v.get("1000") + v.get("1100") - v.get("1200")
                + v.get("1201") - v.get("1202"));
        v.put("1707", v.get("1400") + v.get("1500") - v.get("1600")
                + v.get("1601") - v.get("1602"));
        v.put("2000", v.get("1306") + v.get("1707") + v.get("1808") + v.get("1909"));
        v.put("3000", v.get("2000") + v.get("2110") - v.get("2211")
                + v.get("2212") - v.get("2213"));
        v.put("5000", v.get("3000") + v.get("3114") - v.get("3215")
                + v.get("3216") - v.get("3217") - v.get("3318") - v.get("4019"));
        v.put("9000", v.get("0900") + v.get("5000") + v.get("6000") + v.get("7000")
                + v.get("8000") + v.get("8100") + v.get("8500"));
    }

    /**
     * 05A 其他費用明細表：每筆 2 項目（名稱 NV(15)＋帳載＋調整）。
     * 明細合計勾稽 010 第 32 欄（審核條件 0511）；查核準則第 67 條
     * 第 3 項小規模營利事業收據剔除數以官方特殊項目名稱
     * {@code ＊＊＊６７３} 列示（帳載 0、調整欄填剔除數，勾稽時自
     * 調整合計扣除）。第 32 欄雙欄皆 0 且無明細時不產生 05A 紀錄
     * （官方目錄：其他費用非零至少 1 筆）。
     */
    private List<MediaRecord> buildOtherExpenses(BookData book, Map<String, String> s,
                                                 String gui, IncomeResult income) {
        Map<String, Long> bookByName = new LinkedHashMap<>();
        for (OtherExpenseItem item : book.otherExpenseItems()) {
            bookByName.merge(item.name(),
                    yuan(item.bookMinor(), "其他費用明細「" + item.name() + "」帳載金額"),
                    Long::sum);
        }
        for (String key : s.keySet()) {
            if (key.startsWith("其他費用.")) {
                bookByName.put(key.substring("其他費用.".length()),
                        requiredAmount(s, key));
            }
        }
        Map<String, Long> adjByName = new LinkedHashMap<>();
        for (var entry : bookByName.entrySet()) {
            adjByName.put(entry.getKey(),
                    manualAmount(s, "其他費用調整." + entry.getKey(), entry.getValue()));
        }
        for (String key : s.keySet()) {
            if (key.startsWith("其他費用調整.")) {
                String name = key.substring("其他費用調整.".length());
                if (!adjByName.containsKey(name)) {
                    adjByName.put(name, requiredAmount(s, key));
                    bookByName.putIfAbsent(name, 0L);
                }
            }
        }
        long deduction673 = manualAmount(s, "其他費用剔除673", 0L);
        if (deduction673 < 0) {
            throw new BusinessException("補充輸入「其他費用剔除673」不得為負");
        }
        long bookTotal = bookByName.values().stream().mapToLong(Long::longValue).sum();
        long adjTotal = adjByName.values().stream().mapToLong(Long::longValue).sum();
        requireEqual("其他費用明細表 05A 帳載合計", bookTotal,
                "損益表 010 第 32 欄其他費用帳載金額", income.bookYuan().get(32));
        requireEqual("其他費用明細表 05A 調整後合計減 67 條第 3 項剔除數",
                adjTotal - deduction673,
                "損益表 010 第 32 欄其他費用調整後金額", income.adjYuan().get(32));
        List<String[]> items = new ArrayList<>();
        for (String name : bookByName.keySet()) {
            if (name.isBlank()) {
                throw new BusinessException("其他費用明細項目名稱不可為空");
            }
            items.add(new String[]{name, String.valueOf(bookByName.get(name)),
                    String.valueOf(adjByName.getOrDefault(name, 0L))});
        }
        if (deduction673 > 0) {
            items.add(new String[]{"＊＊＊６７３", "0", String.valueOf(deduction673)});
        }
        List<MediaRecord> records = new ArrayList<>();
        for (int r = 0; r * 2 < items.size(); r++) {
            List<String[]> chunk = items.subList(r * 2, Math.min(items.size(), (r + 1) * 2));
            List<FieldDef> fields = new ArrayList<>(List.of(
                    FieldDef.v(1, "營利事業統一編號", 8, true),
                    FieldDef.v(2, "表號", 3, true).fixed("05A"),
                    FieldDef.v(3, "流水號", 4, true)));
            List<String> values = new ArrayList<>(List.of(
                    gui, "05A", String.format("%04d", r + 1)));
            int seq = 4;
            for (int i = 0; i < chunk.size(); i++) {
                fields.add(FieldDef.nv(seq++, "項目名稱(" + (i + 1) + ")", 15, true));
                fields.add(FieldDef.n(seq++, "帳載結算金額(" + (i + 1) + ")", 14, true, true));
                fields.add(FieldDef.n(seq++, "自行依法調整金額(" + (i + 1) + ")", 14, true, true));
                values.add(chunk.get(i)[0]);
                values.add(chunk.get(i)[1]);
                values.add(chunk.get(i)[2]);
            }
            records.add(CitMediaFormatEngine.buildRecord(
                    new CardDef("05A", String.format("%04d", r + 1), fields), values));
        }
        return records;
    }

    // ------------------------------------------------------------------
    // V 批：060 有列支限額之項目標準計算表（16 卡，225 欄）
    // ------------------------------------------------------------------

    /** 060 卡片流水號（官方順序；無 0013，A011 為耗竭及攤提 02 卡）。 */
    static final List<String> LIMIT_SERIALS = List.of(
            "0001", "0002", "0003", "0004", "0005", "0006", "0007", "0008",
            "0009", "0010", "0011", "A011", "0012", "0014", "0015", "0016");

    /** 060 各卡欄位數（逐卡核對 Ver114.1，合計 225 欄）。 */
    private static final Map<String, Integer> LIMIT_FIELD_COUNTS = Map.ofEntries(
            Map.entry("0001", 5), Map.entry("0002", 20), Map.entry("0003", 5),
            Map.entry("0004", 28), Map.entry("0005", 16), Map.entry("0006", 16),
            Map.entry("0007", 14), Map.entry("0008", 12), Map.entry("0009", 14),
            Map.entry("0010", 17), Map.entry("0011", 17), Map.entry("A011", 13),
            Map.entry("0012", 9), Map.entry("0014", 17), Map.entry("0015", 12),
            Map.entry("0016", 10));

    /**
     * 060 組裝：官方 0–16 筆，人工以 {@code 限額卡=0001,0016} 或任一
     * {@code 限額.<流水號>.<序號>=值} 指定納入之卡，未指定之卡不產生
     * 紀錄（視為不適用）。規定限額 (A) 與計算基礎帳上無來源，一律
     * 人工輸入（未填視為 0 之約定）；帳載有合法憑證 (B) 單一欄者
     * 預設帶 010 對應費用欄帳載（旅費 13、交際費 20），多欄拆分者
     * （捐贈 21、職工福利 28、伙食費 27、利息 46）人工拆分且合計
     * 須等於 010 對應欄，不符拒絕。超限調減金額依表列 (B-A) 衍生
     * （下限 0：超限欄官方未標可為負值），人工輸入衍生序號拒絕；
     * 0016 說明一（序號 10）為各卡超限合計（(2)~(39) 合計，含
     * 0001 加班費、0003 旅費、0016 團體保險無獨立超限欄者之
     * max(0,B-A)，推定口徑），超限合計非零而未納入 0016 卡拒絕。
     * 交際費 0005（簽證、藍色）與 0006（普通）互斥（推定口徑）。
     * 限額本身之法定計算公式不發明：(A) 由申報人依第 6–7 頁限制
     * 標準人工計算填入，本系統僅衍生超限與合計。
     */
    private List<MediaRecord> buildLimitTable(BookData book, Map<String, String> s,
                                              String gui, IncomeResult income) {
        java.util.TreeSet<String> included = new java.util.TreeSet<>(
                (a, b) -> CitMediaFormatEngine.serialSortKey(a)
                        .compareTo(CitMediaFormatEngine.serialSortKey(b)));
        String cardList = optional(s, "限額卡");
        if (!cardList.isBlank()) {
            for (String serial : cardList.split(",")) {
                String trimmed = serial.trim();
                if (!LIMIT_SERIALS.contains(trimmed)) {
                    throw new BusinessException("補充輸入「限額卡」流水號不在 060 十六卡內");
                }
                included.add(trimmed);
            }
        }
        Map<String, Map<Integer, String>> manual = new LinkedHashMap<>();
        for (String key : s.keySet()) {
            if (!key.startsWith("限額.")) {
                continue;
            }
            String[] parts = key.split("\\.", -1);
            if (parts.length != 3 || !LIMIT_SERIALS.contains(parts[1])
                    || !parts[2].matches("\\d+")) {
                throw new BusinessException("補充輸入「" + key
                        + "」格式錯誤（須為 限額.<流水號>.<序號>）");
            }
            int seq = Integer.parseInt(parts[2]);
            if (seq < 4 || seq > LIMIT_FIELD_COUNTS.get(parts[1])) {
                throw new BusinessException("補充輸入「" + key + "」序號超出該卡欄位數");
            }
            if (limitDerivedSeqs(parts[1]).contains(seq)) {
                throw new BusinessException("補充輸入「" + key
                        + "」為超限調減／合計衍生欄，依公式重算，不得人工覆寫");
            }
            included.add(parts[1]);
            manual.computeIfAbsent(parts[1], k -> new LinkedHashMap<>())
                    .put(seq, s.get(key).trim());
        }
        if (included.contains("0005") && included.contains("0006")) {
            throw new BusinessException("限額表 060 交際費 0005 卡（簽證、藍色申報）"
                    + "與 0006 卡（普通申報）互斥，不得同時填列，拒絕匯出");
        }
        if (included.isEmpty()) {
            return List.of();
        }

        Map<String, long[]> amounts = new LinkedHashMap<>();
        long excessTotal = 0;
        for (String serial : included) {
            int count = LIMIT_FIELD_COUNTS.get(serial);
            long[] v = new long[count + 1];
            Map<Integer, String> cardManual = manual.getOrDefault(serial, Map.of());
            for (var entry : cardManual.entrySet()) {
                if (isLimitAmountSeq(serial, entry.getKey())) {
                    v[entry.getKey()] = parseYuan(
                            "限額." + serial + "." + entry.getKey(), entry.getValue());
                }
            }
            // (B) 預設帶 010 帳載（單一欄）／合計勾稽（多欄拆分）
            switch (serial) {
                case "0003" -> {
                    if (!cardManual.containsKey(5)) {
                        v[5] = income.bookYuan().get(13);
                    }
                }
                case "0005", "0006" -> {
                    if (!cardManual.containsKey(15)) {
                        v[15] = income.bookYuan().get(20);
                    }
                    v[14] = v[5] + v[7] + v[9] + v[11] + v[13];
                    v[16] = Math.max(0L, v[15] - v[14]);
                }
                case "0004" -> requireEqual("限額表 060 捐贈卡帳載 (B) 合計",
                        v[4] + v[6] + v[9] + v[12] + v[15] + v[24] + v[26] + v[27] + v[28],
                        "損益表 010 第 21 欄捐贈帳載金額", income.bookYuan().get(21));
                case "0007" -> requireEqual("限額表 060 職工福利卡帳載 (B) 合計",
                        v[7] + v[13],
                        "損益表 010 第 28 欄職工福利帳載金額", income.bookYuan().get(28));
                case "0008" -> requireEqual("限額表 060 伙食費卡帳載 (B) 合計",
                        v[9] + v[11],
                        "損益表 010 第 27 欄伙食費帳載金額", income.bookYuan().get(27));
                case "0012" -> requireEqual("限額表 060 利息支出卡帳載 (B) 合計",
                        v[5] + v[8],
                        "損益表 010 第 46 欄利息支出帳載金額", income.bookYuan().get(46));
                case "0016" -> {
                    if (!cardManual.containsKey(9)) {
                        v[9] = v[5] + v[7];
                    }
                }
                default -> { }
            }
            excessTotal += computeLimitExcess(serial, v);
            amounts.put(serial, v);
        }
        if (excessTotal > 0 && !included.contains("0016")) {
            throw new BusinessException("限額表 060 超限調減合計 " + excessTotal
                    + " 元非零，須納入 0016 卡填列說明一（已自本期損費項下"
                    + "減除金額），拒絕匯出");
        }
        if (included.contains("0016")) {
            amounts.get("0016")[10] = excessTotal;
        }

        List<MediaRecord> records = new ArrayList<>();
        for (String serial : included) {
            records.add(buildLimitRecord(gui, serial, amounts.get(serial),
                    manual.getOrDefault(serial, Map.of())));
        }
        return records;
    }

    /** 060 各卡超限調減／合計衍生序號（人工輸入拒絕）。 */
    private static Set<Integer> limitDerivedSeqs(String serial) {
        return switch (serial) {
            case "0002" -> Set.of(7, 11, 15, 20);
            case "0004" -> Set.of(7, 10, 13, 16, 25);
            case "0005", "0006" -> Set.of(14, 16);
            case "0007" -> Set.of(8, 14);
            case "0008" -> Set.of(12);
            case "0009" -> Set.of(14);
            case "0010" -> Set.of(6, 9, 12, 17);
            case "0011" -> Set.of(10, 17);
            case "A011" -> Set.of(10, 13);
            case "0012" -> Set.of(6, 9);
            case "0014" -> Set.of(5, 7, 9, 11, 13, 15, 17);
            case "0015" -> Set.of(5, 8, 11);
            case "0016" -> Set.of(10);
            default -> Set.of();
        };
    }

    /** 060 非金額序號（比率、統編、日期、人數、文字）以外皆為金額欄。 */
    private static boolean isLimitAmountSeq(String serial, int seq) {
        return switch (serial) {
            case "0002" -> seq != 17;
            case "0007" -> seq != 9 && seq != 11;
            case "0008" -> seq >= 8;
            case "0011" -> seq != 5 && seq != 6 && seq != 7
                    && seq != 12 && seq != 13 && seq != 14;
            case "A011" -> seq != 5 && seq != 6 && seq != 7;
            case "0015" -> seq != 12;
            case "0016" -> seq != 4 && seq != 6;
            default -> true;
        };
    }

    /**
     * 060 超限調減衍生（表列 (B-A)，下限 0）並回傳本卡超限合計。
     * 0014 不得列為損費與 0015（一）未實現費用限額為 0（申報書
     * 代號欄 0），超限即 (B) 全額。0008 伙食代金／實際供伙、
     * 0009 呆帳三組 (A)/(B)、0010（四）（五）乘人小客車各共用
     * 一超限欄，採合計 (B) 減合計 (A)（系統設計，文件揭露）。
     * 0001／0003／0016 無獨立超限欄，其 max(0,B-A) 計入說明一合計。
     */
    private static long computeLimitExcess(String serial, long[] v) {
        long total = 0;
        switch (serial) {
            case "0001", "0003" -> total = Math.max(0L, v[5] - v[4]);
            case "0002" -> {
                v[7] = Math.max(0L, v[6] - v[5]);
                v[11] = Math.max(0L, v[10] - v[9]);
                v[15] = Math.max(0L, v[14] - v[13]);
                v[20] = Math.max(0L, v[19] - v[18]);
                total = v[7] + v[11] + v[15] + v[20];
            }
            case "0004" -> {
                v[7] = Math.max(0L, v[6] - v[5]);
                v[10] = Math.max(0L, v[9] - v[8]);
                v[13] = Math.max(0L, v[12] - v[11]);
                v[16] = Math.max(0L, v[15] - v[14]);
                v[25] = Math.max(0L, v[24] - v[23]);
                total = v[7] + v[10] + v[13] + v[16] + v[25];
            }
            case "0005", "0006" -> total = v[16];
            case "0007" -> {
                v[8] = Math.max(0L, v[7] - v[6]);
                v[14] = Math.max(0L, v[13] - v[12]);
                total = v[8] + v[14];
            }
            case "0008" -> {
                v[12] = Math.max(0L, (v[9] + v[11]) - (v[8] + v[10]));
                total = v[12];
            }
            case "0009" -> {
                v[14] = Math.max(0L, (v[9] + v[11] + v[13]) - (v[8] + v[10] + v[12]));
                total = v[14];
            }
            case "0010" -> {
                v[6] = Math.max(0L, v[5] - v[4]);
                v[9] = Math.max(0L, v[8] - v[7]);
                v[12] = Math.max(0L, v[11] - v[10]);
                v[17] = Math.max(0L, (v[14] + v[16]) - (v[13] + v[15]));
                total = v[6] + v[9] + v[12] + v[17];
            }
            case "0011" -> {
                v[10] = Math.max(0L, v[9] - v[8]);
                v[17] = Math.max(0L, v[16] - v[15]);
                total = v[10] + v[17];
            }
            case "A011" -> {
                v[10] = Math.max(0L, v[9] - v[8]);
                v[13] = Math.max(0L, v[12] - v[11]);
                total = v[10] + v[13];
            }
            case "0012" -> {
                v[6] = Math.max(0L, v[5] - v[4]);
                v[9] = Math.max(0L, v[8] - v[7]);
                total = v[6] + v[9];
            }
            case "0014" -> {
                for (int seq : List.of(5, 7, 9, 11, 13, 15, 17)) {
                    v[seq] = v[seq - 1];
                    total += v[seq];
                }
            }
            case "0015" -> {
                v[5] = v[4];
                v[8] = Math.max(0L, v[7] - v[6]);
                v[11] = Math.max(0L, v[10] - v[9]);
                total = v[5] + v[8] + v[11];
            }
            case "0016" -> total = Math.max(0L, v[9] - v[8]);
            default -> { }
        }
        return total;
    }

    private MediaRecord buildLimitRecord(String gui, String serial, long[] v,
                                         Map<Integer, String> cardManual) {
        int count = LIMIT_FIELD_COUNTS.get(serial);
        List<FieldDef> fields = new ArrayList<>();
        List<String> values = new ArrayList<>();
        fields.add(FieldDef.v(1, "營利事業統一編號", 8, true));
        fields.add(FieldDef.v(2, "表號", 3, true).fixed("060"));
        fields.add(FieldDef.v(3, "流水號", 4, true).fixed(serial));
        values.add(gui);
        values.add("060");
        values.add(serial);
        for (int seq = 4; seq <= count; seq++) {
            fields.add(limitFieldDef(serial, seq));
            values.add(limitFieldValue(serial, seq, v, cardManual));
        }
        return CitMediaFormatEngine.buildRecord(new CardDef("060", serial, fields), values);
    }

    /** 060 欄位定義（金額 N(14)；可為負值僅 0004 序號 17–21 與交際費淨額欄）。 */
    private static FieldDef limitFieldDef(String serial, int seq) {
        boolean negative = ("0004".equals(serial) && seq >= 17 && seq <= 21)
                || (("0005".equals(serial) || "0006".equals(serial))
                        && (seq == 4 || seq == 6 || seq == 8 || seq == 12));
        return switch (serial + "." + seq) {
            case "0002.17" -> FieldDef.n(seq, "提繳率", 2, true, false).withScale(2);
            case "0007.9" -> FieldDef.v(seq, "職工福利委員會統一編號", 10, true);
            case "0007.11" -> FieldDef.n(seq, "百分比", 3, true, false).withScale(2);
            case "0008.4", "0008.5", "0008.6", "0008.7" ->
                    FieldDef.n(seq, "全年人數月次／天次合計", 8, true, false);
            case "0011.5", "A011.5" -> FieldDef.n(seq, "月數", 2, true, false);
            case "0011.12" -> FieldDef.n(seq, "期限年數", 2, true, false);
            case "0011.6", "0011.13", "A011.6" -> FieldDef.d(seq, "起年月", 5, true);
            case "0011.7", "0011.14", "A011.7" -> FieldDef.d(seq, "迄年月", 5, true);
            case "0015.12" -> FieldDef.nv(seq, "限制標準內容", 30, false);
            case "0016.4", "0016.6" -> FieldDef.n(seq, "全年人數月次合計", 8, true, false);
            case "0004.22" -> FieldDef.n(seq, "其他法律規定費用加成或加倍減除金額",
                    14, false, false);
            default -> FieldDef.n(seq, "限額表金額", 14, true, negative);
        };
    }

    private static String limitFieldValue(String serial, int seq, long[] v,
                                          Map<Integer, String> cardManual) {
        String manualValue = cardManual.get(seq);
        if (isLimitAmountSeq(serial, seq)) {
            if ("0004".equals(serial) && seq == 22 && manualValue == null) {
                return "";
            }
            return String.valueOf(v[seq]);
        }
        return switch (serial + "." + seq) {
            case "0002.17" -> ratioValue(manualValue, "限額.0002.17 提繳率", "6");
            case "0007.11" -> ratioValue(manualValue, "限額.0007.11 百分比", "5");
            case "0007.9" -> {
                if (manualValue == null || manualValue.isBlank()) {
                    throw new BusinessException("補充輸入缺少「限額.0007.9」"
                            + "（職工福利委員會統一編號，納入 0007 卡時必要）");
                }
                yield manualValue;
            }
            case "0015.12" -> manualValue == null ? "" : manualValue;
            case "0011.6", "0011.7", "0011.13", "0011.14", "A011.6", "A011.7" ->
                    manualValue == null ? "00000" : manualValue;
            default -> String.valueOf(parseYuan(
                    "限額." + serial + "." + seq,
                    manualValue == null ? "0" : manualValue));
        };
    }

    /** 比率欄（未填 0.00；超過官方上限拒絕）。 */
    private static String ratioValue(String manualValue, String label, String max) {
        if (manualValue == null || manualValue.isBlank()) {
            return "0.00";
        }
        BigDecimal ratio;
        try {
            ratio = new BigDecimal(manualValue);
        } catch (NumberFormatException e) {
            throw new BusinessException("補充輸入「" + label + "」須為數字比率", e);
        }
        if (ratio.signum() < 0 || ratio.compareTo(new BigDecimal(max)) > 0) {
            throw new BusinessException("補充輸入「" + label + "」須在 0 至 " + max + " 之間");
        }
        return manualValue;
    }

    // ------------------------------------------------------------------
    // V 批：151 盈餘分配表或盈虧撥補表／160 未分配盈餘申報書
    // ------------------------------------------------------------------

    /** 151 項目代號（申報書第 10 頁表列順序，58 項目）。 */
    static final List<String> EARNINGS_ITEMS = List.of(
            "01", "02", "03", "04", "05", "05b", "06", "07", "07a", "08", "09",
            "47", "48", "48b", "49", "10", "11", "11b", "12", "13",
            "15", "16", "16b", "17", "18", "19", "20", "20b", "21", "22",
            "23", "24", "24b", "25", "26", "31", "32", "33", "34",
            "35", "36", "37", "38", "38b", "39", "40", "14", "50",
            "41", "42", "42b", "42c", "43", "44", "45", "45b", "45c", "46");

    /** 151 合計／期末欄（公式衍生或自 030 帶入，人工輸入拒絕）。 */
    private static final Set<String> EARNINGS_DERIVED = Set.of(
            "03", "06", "49", "10", "11", "11b", "12", "13", "18", "22",
            "26", "34", "37", "38", "38b", "39", "40", "50", "43",
            "44", "45", "45b", "45c", "46");

    /** 160 項目代號（申報書第 11 頁；2-1→201、2-2→202、22-1→221、22-2→222）。 */
    static final List<String> UNDISTRIBUTED_ITEMS = List.of(
            "1", "201", "202", "3", "4", "5", "6", "7", "8", "9", "10", "11",
            "12", "13", "14", "15", "22", "221", "222", "23", "24", "25",
            "26", "27");

    /** 160 衍生／自動帶入項目（22、222、23、27 公式；8、9 自 151；26 自 010-116）。 */
    private static final Set<String> UNDISTRIBUTED_DERIVED = Set.of(
            "8", "9", "22", "222", "23", "26", "27");

    private record EarningsResult(List<MediaRecord> records, Map<String, Long> values) {}

    /**
     * 151／160 免填情形（申報書第 10 頁附註與審核條件 0027–0028）：
     * 獨資（6）、合夥（5）、外國分公司（7）、外國辦事處（8）、
     * 開業年度等於所得年度之新設立事業、適用產創條例第 23 條之 1
     * 有限合夥創投。免填時不產生 151／160 紀錄，人工填入盈餘／
     * 未分配鍵即拒絕（不靜默忽略）。
     */
    private static boolean isEarningsExempt(Map<String, String> s, String orgType,
                                            int rocYear) {
        if (Set.of("5", "6", "7", "8").contains(orgType)) {
            return true;
        }
        if ("Y".equalsIgnoreCase(optional(s, "產創23-1適用"))) {
            return true;
        }
        String openDate = optional(s, "開業日期");
        return openDate.matches("\\d{7}")
                && Integer.parseInt(openDate.substring(0, 3)) == rocYear;
    }

    private static void rejectEarningsKeys(Map<String, String> s) {
        for (String key : s.keySet()) {
            if (key.startsWith("盈餘.") || key.startsWith("未分配.")
                    || key.startsWith("未分配名稱.")
                    || key.startsWith("盈餘分配日")
                    || key.startsWith("未分配8") || key.startsWith("未分配9")
                    || key.startsWith("未分配11") || key.startsWith("特別公積")) {
                throw new BusinessException("本組織／年度免填盈餘分配表（151）與"
                        + "未分配盈餘申報書（160），補充輸入「" + key
                        + "」與免填情形矛盾，拒絕匯出");
            }
        }
    }

    /**
     * 151 組裝：前年度盈餘分配（114 年度申報為 113 年度分配表）。
     * 明細人工補充（未填視為 0），第 07 欄前年度稅後淨利預設帶
     * 組裝之前年度帳面淨利（人工可覆寫，須與 160 項次 1 一致）；
     * 可供分配盈餘 10–13 依表結構衍生（10＝01+04+47、11＝02+05+48、
     * 11b＝05b+48b、12＝07+07a-08-09、13 合計，推定口徑，文件
     * 揭露）；期末累積虧 44／45／45b／45c／46 自 030 項目
     * 3431／3432／3434／3435／3430 帶入（申報書表列勾稽，審核條件
     * 1518–1523），且 46 須等於 50+43（結構勾稽，推定口徑），
     * 不符拒絕。分配股息合計 26 非零時第 1 次分配日必填
     * （審核條件 1524）；無分配時分配日填 0000000（推定口徑）。
     * 項目代號以 3 字元內原樣輸出（官方範例「16b 」含尾空白且
     * 超出 V(3)，本系統輸出 16b，文件揭露）。
     */
    private EarningsResult buildEarnings(BookData book, Map<String, String> s, String gui,
                                         String orgType, BalanceResult balance) {
        Map<String, Long> v = new LinkedHashMap<>();
        for (String code : EARNINGS_ITEMS) {
            v.put(code, 0L);
        }
        long priorAfterTax = book.priorYearAfterTaxMinor() == null ? 0L
                : yuan(book.priorYearAfterTaxMinor(), "前年度稅後淨利");
        v.put("07", priorAfterTax);
        for (String key : s.keySet()) {
            if (!key.startsWith("盈餘.")) {
                continue;
            }
            String code = key.substring("盈餘.".length());
            if (!EARNINGS_ITEMS.contains(code)) {
                throw new BusinessException("補充輸入「" + key + "」代號不在 151 項目內");
            }
            if (EARNINGS_DERIVED.contains(code)) {
                throw new BusinessException("補充輸入「" + key
                        + "」為合計／期末衍生欄，依公式重算或自資產負債表帶入，"
                        + "不得人工覆寫");
            }
            v.put(code, requiredAmount(s, key));
        }
        if (Set.of("1", "2", "3", "4", "M").contains(orgType)
                && (v.get("31") != 0 || v.get("32") != 0 || v.get("33") != 0)) {
            throw new BusinessException("盈餘分配表 151 合作社酬勞金項目 31／32／33"
                    + "僅合作社適用，本組織種類應為 0，拒絕匯出");
        }
        v.put("03", v.get("01") + v.get("02"));
        v.put("06", v.get("04") + v.get("05") + v.get("05b"));
        v.put("49", v.get("47") + v.get("48") + v.get("48b"));
        v.put("10", v.get("01") + v.get("04") + v.get("47"));
        v.put("11", v.get("02") + v.get("05") + v.get("48"));
        v.put("11b", v.get("05b") + v.get("48b"));
        v.put("12", v.get("07") + v.get("07a") - v.get("08") - v.get("09"));
        v.put("13", v.get("10") + v.get("11") + v.get("11b") + v.get("12"));
        v.put("18", v.get("15") + v.get("16") + v.get("16b") + v.get("17"));
        v.put("22", v.get("19") + v.get("20") + v.get("20b") + v.get("21"));
        v.put("26", v.get("23") + v.get("24") + v.get("24b") + v.get("25"));
        v.put("34", v.get("31") + v.get("32") + v.get("33"));
        v.put("37", v.get("10") - v.get("15") - v.get("19") - v.get("23") - v.get("31"));
        v.put("38", v.get("11") - v.get("16") - v.get("20") - v.get("24") - v.get("32"));
        v.put("38b", v.get("11b") - v.get("16b") - v.get("20b") - v.get("24b"));
        v.put("39", v.get("12") - v.get("17") - v.get("21") - v.get("25")
                - v.get("33") - v.get("35") - v.get("36"));
        v.put("40", v.get("37") + v.get("38") + v.get("38b") + v.get("39"));
        v.put("50", v.get("40") + v.get("14"));
        v.put("43", v.get("41") + v.get("42") + v.get("42b") + v.get("42c"));
        v.put("44", balance.values().get("3431"));
        v.put("45", balance.values().get("3432"));
        v.put("45b", balance.values().get("3434"));
        v.put("45c", balance.values().get("3435"));
        v.put("46", balance.values().get("3430"));
        requireEqual("盈餘分配表 151 第 46 欄累積盈虧合計（自 030 第 3430 欄帶入）",
                v.get("46"),
                "盈餘分配表 151 第 50 欄加第 43 欄（分配後餘額加次年度保留盈餘調整）",
                v.get("50") + v.get("43"));

        List<MediaRecord> records = new ArrayList<>(
                pairRecords(gui, "151", EARNINGS_ITEMS, v, 7, 3, null));
        String[] dates = new String[4];
        for (int i = 0; i < 4; i++) {
            dates[i] = optional(s, "盈餘分配日" + (i + 1));
            if (dates[i].isBlank()) {
                dates[i] = "0000000";
            }
        }
        if (v.get("26") > 0 && "0000000".equals(dates[0])) {
            throw new BusinessException("盈餘分配表 151 第 26 欄分配股息及股利或盈餘合計"
                    + "非零，補充輸入「盈餘分配日1」必填（第 1 次分配日）");
        }
        records.add(CitMediaFormatEngine.buildRecord(
                new CardDef("151", "0012", List.of(
                        FieldDef.v(1, "營利事業統一編號", 8, true),
                        FieldDef.v(2, "表號", 3, true).fixed("151"),
                        FieldDef.v(3, "流水號", 4, true).fixed("0012"),
                        FieldDef.d(4, "第 1 次分配日", 7, true),
                        FieldDef.d(5, "第 2 次分配日", 7, true),
                        FieldDef.d(6, "第 3 次分配日", 7, true),
                        FieldDef.d(7, "第 4 次分配日", 7, true))),
                List.of(gui, "151", "0012", dates[0], dates[1], dates[2], dates[3])));
        return new EarningsResult(records, v);
    }

    /**
     * 160 組裝：前年度未分配盈餘（114 年度申報為 113 年度申報書）。
     * 項次 1 預設帶前年度稅後淨利（人工可覆寫，須與 151 第 07 欄
     * 一致）；項次 8＝151 第 24b+25 欄、項次 9＝151 第 16b+17+35+36
     * 欄、項次 26＝010 第 116 欄抵繳金額（審核條件 1604–1606），
     * 自動帶入不得覆寫；項次 22／222／23／27 依申報書公式衍生
     * （23 為 222 之 5%，四捨五入至元，推定口徑；27 下限 0，
     * 推定口徑）。項次 221 實質投資減除（A30 頁）與 24 投資抵減
     * （租稅減免）本批無跨表勾稽，人工輸入並揭露。02 卡項目
     * 3／4／5／15 金額非零須填中文名稱；03 卡分配／提列年度拆分
     * 合計須等於對應項次；04 卡特別盈餘公積變動人工輸入（未填
     * 視為 0）。連結稅制免填 23／26／27 之情形本系統不區分
     * （無連結稅制旗標，文件揭露）；免申報 {@code ****} 流水號
     * 情形僅組織／新設立／產創 23-1 以整表免填處理，其餘免申報
     * 類別不支援（文件揭露）。
     */
    private List<MediaRecord> buildUndistributed(BookData book, Map<String, String> s,
                                                 String gui, IncomeResult income,
                                                 Map<String, Long> earnings) {
        Map<String, Long> v = new LinkedHashMap<>();
        for (String code : UNDISTRIBUTED_ITEMS) {
            v.put(code, 0L);
        }
        long priorAfterTax = book.priorYearAfterTaxMinor() == null ? 0L
                : yuan(book.priorYearAfterTaxMinor(), "前年度稅後淨利");
        v.put("1", priorAfterTax);
        for (String key : s.keySet()) {
            if (!key.startsWith("未分配.")) {
                continue;
            }
            String code = key.substring("未分配.".length());
            if (!UNDISTRIBUTED_ITEMS.contains(code)) {
                throw new BusinessException("補充輸入「" + key + "」代號不在 160 項目內");
            }
            if (UNDISTRIBUTED_DERIVED.contains(code)) {
                throw new BusinessException("補充輸入「" + key
                        + "」為衍生／自動帶入欄，依公式重算或自 151／010 帶入，"
                        + "不得人工覆寫");
            }
            v.put(code, requiredAmount(s, key));
        }
        requireEqual("未分配盈餘申報書 160 項次 1 前年度稅後淨利", v.get("1"),
                "盈餘分配表 151 第 07 欄前年度稅後淨利", earnings.get("07"));
        v.put("8", earnings.get("24b") + earnings.get("25"));
        v.put("9", earnings.get("16b") + earnings.get("17")
                + earnings.get("35") + earnings.get("36"));
        v.put("26", income.single().getOrDefault(116, 0L));
        v.put("22", (v.get("1") + v.get("201") + v.get("202") + v.get("3")
                + v.get("4") + v.get("5"))
                - (v.get("6") + v.get("7") + v.get("8") + v.get("9") + v.get("10")
                        + v.get("11") + v.get("12") + v.get("13") + v.get("14")
                        + v.get("15")));
        v.put("222", v.get("22") - v.get("221"));
        v.put("23", v.get("222") <= 0 ? 0L
                : BigDecimal.valueOf(v.get("222")).multiply(new BigDecimal("0.05"))
                        .setScale(0, RoundingMode.HALF_UP).longValueExact());
        v.put("27", Math.max(0L, v.get("23") - v.get("24") - v.get("25") - v.get("26")));

        String note = required(s, "未分配註記");
        List<MediaRecord> records = new ArrayList<>(
                pairRecords(gui, "160", UNDISTRIBUTED_ITEMS, v, 15, 3, note));
        int nameSerial = 3;
        for (String code : List.of("3", "4", "5", "15")) {
            String name = optional(s, "未分配名稱." + code);
            if (v.get(code) != 0 && name.isBlank()) {
                throw new BusinessException("補充輸入缺少「未分配名稱." + code
                        + "」（160 項次 " + code + " 金額非零須填項目中文名稱）");
            }
            if (!name.isBlank()) {
                String serial = String.format("%04d", nameSerial++);
                records.add(CitMediaFormatEngine.buildRecord(
                        new CardDef("160", serial, List.of(
                                FieldDef.v(1, "營利事業統一編號", 8, true),
                                FieldDef.v(2, "表號", 3, true).fixed("160"),
                                FieldDef.v(3, "流水號", 4, true),
                                FieldDef.v(4, "項目代號", 2, true).allowed(code),
                                FieldDef.nv(5, "項目中文名稱", 100, true))),
                        List.of(gui, "160", serial, code, name)));
            }
        }
        for (String key : s.keySet()) {
            if (key.startsWith("未分配名稱.")
                    && !List.of("3", "4", "5", "15")
                            .contains(key.substring("未分配名稱.".length()))) {
                throw new BusinessException("補充輸入「" + key
                        + "」代號不在 160 項目名稱卡（3／4／5／15）內");
            }
        }
        // 03 卡年度拆分（合計勾稽對應項次，推定口徑）
        long split8a = manualAmount(s, "未分配8分配前年", 0L);
        long split8b = manualAmount(s, "未分配8分配當年", 0L);
        long split9a = manualAmount(s, "未分配9提列前年", 0L);
        long split9b = manualAmount(s, "未分配9提列當年", 0L);
        long split11a = manualAmount(s, "未分配11提列前年", 0L);
        long split11b = manualAmount(s, "未分配11提列當年", 0L);
        requireEqual("未分配盈餘申報書 160 項次 8 分配年度拆分合計", split8a + split8b,
                "160 項次 8（自 151 帶入）", v.get("8"));
        requireEqual("未分配盈餘申報書 160 項次 9 提列年度拆分合計", split9a + split9b,
                "160 項次 9（自 151 帶入）", v.get("9"));
        requireEqual("未分配盈餘申報書 160 項次 11 提列年度拆分合計", split11a + split11b,
                "160 項次 11", v.get("11"));
        records.add(CitMediaFormatEngine.buildRecord(
                new CardDef("160", "0007", List.of(
                        FieldDef.v(1, "營利事業統一編號", 8, true),
                        FieldDef.v(2, "表號", 3, true).fixed("160"),
                        FieldDef.v(3, "流水號", 4, true).fixed("0007"),
                        FieldDef.n(4, "項次8分配日在前年度之股利或盈餘", 14, false, false),
                        FieldDef.n(5, "項次8分配日在當年度之股利或盈餘", 14, false, false),
                        FieldDef.n(6, "項次9提列日在前年度之金額", 14, false, false),
                        FieldDef.n(7, "項次9提列日在當年度之金額", 14, false, false),
                        FieldDef.n(8, "項次11提列日在前年度之金額", 14, false, false),
                        FieldDef.n(9, "項次11提列日在當年度之金額", 14, false, false))),
                List.of(gui, "160", "0007",
                        String.valueOf(split8a), String.valueOf(split8b),
                        String.valueOf(split9a), String.valueOf(split9b),
                        String.valueOf(split11a), String.valueOf(split11b))));
        // 04 卡特別盈餘公積變動（期末餘額非媒體欄位）
        records.add(CitMediaFormatEngine.buildRecord(
                new CardDef("160", "0008", List.of(
                        FieldDef.v(1, "營利事業統一編號", 8, true),
                        FieldDef.v(2, "表號", 3, true).fixed("160"),
                        FieldDef.v(3, "流水號", 4, true).fixed("0008"),
                        FieldDef.n(4, "特別盈餘公積期初餘額", 14, true, false),
                        FieldDef.n(5, "特別盈餘公積提列金額", 14, true, false),
                        FieldDef.n(6, "特別盈餘公積撥充資本、分配現金股利或轉回盈餘金額",
                                14, true, false),
                        FieldDef.n(7, "特別盈餘公積彌補虧損金額", 14, true, false))),
                List.of(gui, "160", "0008",
                        String.valueOf(manualAmount(s, "特別公積期初", 0L)),
                        String.valueOf(manualAmount(s, "特別公積提列", 0L)),
                        String.valueOf(manualAmount(s, "特別公積撥充", 0L)),
                        String.valueOf(manualAmount(s, "特別公積彌補", 0L)))));
        return records;
    }

    // ------------------------------------------------------------------
    // V 批：110 財產目錄（第 C3 頁）
    // ------------------------------------------------------------------

    /** 110 財產分類代號（格式文件備註 2）。 */
    private static final Set<String> PROPERTY_CATEGORIES = Set.of(
            "01", "06", "07", "08", "09", "10", "11", "02", "03", "04", "05", "12");

    /**
     * 110 組裝：030 財產目錄方式 1（採附件申報）不產生紀錄，人工
     * 財產鍵與之矛盾即拒絕；方式 2（另填 C3）須至少一項財產，
     * 自固定資產帳組裝帶入（分類／地址／數量／單位／備註以
     * {@code 財產分類.<資產編號>} 等鍵覆寫），或人工以
     * {@code 財產<序號>.<欄>} 逐項輸入（欄：名稱、分類、地址、
     * 數量、單位、取得日期、原價、改良費、殘值、耐用年數、
     * 本期提列、累計、方法、備註、已使用年數）。序號 14 取得原價
     * 減預留殘值衍生為原價＋改良費－殘值、序號 20 未折減餘額
     * 衍生為原價＋改良費－累計數（推定口徑，文件揭露）；土地
     * （分類 01）折舊方法可免填（格式文件備註），其餘必填。
     * 未折減餘額合計與 030 固定資產淨額不做等額勾稽（資產帳
     * 可能未涵蓋全部固定資產，文件揭露）。
     */
    private List<MediaRecord> buildPropertyCatalogue(BookData book, Map<String, String> s,
                                                     String gui, int rocYear,
                                                     String propertyMethod) {
        boolean hasManualProperty = s.keySet().stream().anyMatch(key ->
                key.matches("財產\\d+\\..+") || key.startsWith("財產分類.")
                        || key.startsWith("財產地址.") || key.startsWith("財產單位.")
                        || key.startsWith("財產數量.") || key.startsWith("財產備註."));
        if ("1".equals(propertyMethod)) {
            if (hasManualProperty) {
                throw new BusinessException("財產目錄方式為 1（採附件申報），"
                        + "補充輸入財產明細與之矛盾，拒絕匯出");
            }
            return List.of();
        }
        List<PropertyItem> items = new ArrayList<>();
        for (PropertyItem item : book.propertyItems()) {
            String code = item.assetCode();
            items.add(new PropertyItem(code, item.name(),
                    optional(s, "財產分類." + code).isBlank()
                            ? item.category() : optional(s, "財產分類." + code),
                    optional(s, "財產地址." + code).isBlank()
                            ? item.address() : optional(s, "財產地址." + code),
                    optional(s, "財產數量." + code).isBlank()
                            ? item.quantity() : optional(s, "財產數量." + code),
                    optional(s, "財產單位." + code).isBlank()
                            ? item.unit() : optional(s, "財產單位." + code),
                    item.acquireDate(), item.costMinor(), item.improvementMinor(),
                    item.salvageMinor(), item.usefulYears(),
                    item.currentDepreciationMinor(), item.accumulatedMinor(),
                    item.method(),
                    optional(s, "財產備註." + code).isBlank()
                            ? item.remark() : optional(s, "財產備註." + code),
                    item.priorUsedYears()));
        }
        java.util.TreeSet<Integer> manualIndexes = new java.util.TreeSet<>();
        for (String key : s.keySet()) {
            if (key.matches("財產\\d+\\..+")) {
                manualIndexes.add(Integer.parseInt(
                        key.substring(2, key.indexOf('.'))));
            }
        }
        for (int index : manualIndexes) {
            String prefix = "財產" + index + ".";
            items.add(new PropertyItem(prefix,
                    required(s, prefix + "名稱"),
                    required(s, prefix + "分類"),
                    required(s, prefix + "地址"),
                    optional(s, prefix + "數量").isBlank()
                            ? "1" : optional(s, prefix + "數量"),
                    optional(s, prefix + "單位").isBlank()
                            ? "式" : optional(s, prefix + "單位"),
                    required(s, prefix + "取得日期"),
                    requiredAmount(s, prefix + "原價") * 100L,
                    manualAmount(s, prefix + "改良費", 0L) * 100L,
                    manualAmount(s, prefix + "殘值", 0L) * 100L,
                    (int) requiredAmount(s, prefix + "耐用年數"),
                    manualAmount(s, prefix + "本期提列", 0L) * 100L,
                    manualAmount(s, prefix + "累計", 0L) * 100L,
                    optional(s, prefix + "方法").isBlank()
                            ? ("01".equals(required(s, prefix + "分類")) ? "" : "1")
                            : optional(s, prefix + "方法"),
                    optional(s, prefix + "備註"),
                    (int) manualAmount(s, prefix + "已使用年數", 0L)));
        }
        if (items.isEmpty()) {
            throw new BusinessException("財產目錄方式為 2（另填第 C3 頁財產目錄），"
                    + "但固定資產帳無財產且未人工輸入財產明細，拒絕匯出");
        }
        String catalogueDate = String.format("%03d1231", rocYear);
        List<MediaRecord> records = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            PropertyItem item = items.get(i);
            if (!PROPERTY_CATEGORIES.contains(item.category())) {
                throw new BusinessException("財產目錄分類代號不在官方分類內（財產序號 "
                        + (i + 1) + "）");
            }
            boolean land = "01".equals(item.category());
            String method = item.method() == null ? "" : item.method().trim();
            if (!land && method.isBlank()) {
                throw new BusinessException("財產目錄折舊或攤折方法註記必填（財產序號 "
                        + (i + 1) + "，土地除外）");
            }
            long cost = yuan(item.costMinor(), "財產目錄取得原價");
            long improvement = yuan(item.improvementMinor(), "財產目錄改良或修理費");
            long salvage = yuan(item.salvageMinor(), "財產目錄預留殘值");
            long current = yuan(item.currentDepreciationMinor(), "財產目錄本期提列數");
            long accumulated = yuan(item.accumulatedMinor(), "財產目錄累計數");
            long net = cost + improvement - accumulated;
            if (net < 0) {
                throw new BusinessException("財產目錄未折減餘額為負（財產序號 "
                        + (i + 1) + "），拒絕匯出");
            }
            String serial = String.format("%04d", i + 1);
            List<FieldDef> fields = List.of(
                    FieldDef.v(1, "營利事業統一編號", 8, true),
                    FieldDef.v(2, "表號", 3, true).fixed("110"),
                    FieldDef.v(3, "流水號", 4, true),
                    FieldDef.d(4, "日期", 7, true),
                    FieldDef.v(5, "折舊或攤折方法註記", 1, !land)
                            .allowed("1", "2", "3", "4", "5", "6"),
                    FieldDef.nv(6, "財產名稱", 20, true),
                    FieldDef.nv(7, "所在地址", 50, true),
                    FieldDef.n(8, "數量", 10, true, false).withScale(2),
                    FieldDef.nv(9, "單位", 2, true),
                    FieldDef.d(10, "取得時間", 7, true),
                    FieldDef.n(11, "取得原價", 14, true, false),
                    FieldDef.n(12, "改良或修理／裝修費／重大檢查費", 14, true, false),
                    FieldDef.n(13, "預留殘值", 14, true, false),
                    FieldDef.n(14, "取得原價減預留殘值", 14, true, false),
                    FieldDef.n(15, "耐用或攤折年數原表", 2, true, false),
                    FieldDef.n(16, "耐用或攤折年數新表", 2, true, false),
                    FieldDef.n(17, "耐用或攤折年數換算", 2, true, false),
                    FieldDef.n(18, "本期提列數", 14, true, false),
                    FieldDef.n(19, "截至本期止累計數", 14, true, false),
                    FieldDef.n(20, "未折減餘額", 14, true, false),
                    FieldDef.nv(21, "備註", 60, false),
                    FieldDef.v(22, "財產分類", 2, true),
                    FieldDef.n(23, "取得前已使用年數", 2, true, false));
            records.add(CitMediaFormatEngine.buildRecord(
                    new CardDef("110", serial, fields),
                    List.of(gui, "110", serial, catalogueDate, method,
                            item.name(), item.address() == null ? "" : item.address(),
                            item.quantity(), item.unit(), item.acquireDate(),
                            String.valueOf(cost), String.valueOf(improvement),
                            String.valueOf(salvage),
                            String.valueOf(cost + improvement - salvage),
                            String.valueOf(item.usefulYears()),
                            String.valueOf(item.usefulYears()),
                            String.valueOf(item.usefulYears()),
                            String.valueOf(current), String.valueOf(accumulated),
                            String.valueOf(net),
                            item.remark() == null ? "" : item.remark(),
                            item.category(),
                            String.valueOf(item.priorUsedYears()))));
        }
        return records;
    }

    // ------------------------------------------------------------------
    // W 批：020 所得基本稅額申報表（第 2 頁，5 卡）
    // ------------------------------------------------------------------

    /**
     * 020 組裝：{@code 基本稅額免填} 必填（Y 免填／N 應填，01 卡
     * 序號 4 官方必填不可空白）。Y 時僅產出 01 卡一筆，序號 5–36
     * 空白（01 卡附註 2：其餘資料不需填寫，02–05 卡不需填寫），
     * 人工填入基本稅額金額鍵與之矛盾拒絕。N 時 5 卡全產出、每欄
     * 必填（附註 3）：01 卡項目 01 課稅所得額自動帶 010 第 59 欄
     * 並勾稽（附註 4 項目代號例示「課稅所得額(01)」；與 010 之
     * 等式為推定口徑，格式文件未明定跨表審核條件），人工輸入
     * {@code 基本稅額.01} 拒絕；項目 02–16 格式文件未列項目名稱，
     * 以 {@code 基本稅額.<代號>} 人工輸入、未填視為 0（揭露口徑，
     * 比照稅額欄），基本稅額法定計算公式不發明、不衍生合計欄。
     * 02 卡免稅所得明細：金額 {@code 基本稅額明細.<序號>} 未填視為
     * 0，得免予計入之條件（序號 7／10／13／16，官方代號 01–05）
     * 必填人工輸入（無零值代號，不推定預設）。03 卡證券及期貨
     * （{@code 基本稅額證券.<序號>}）、04 卡國際金融／證券／保險
     * 業務分行（{@code 基本稅額國際.<序號>}；原文序號重複 28、
     * 缺 29，本系統以連續序號 4–66 共 63 欄組裝）、05 卡其他
     * 減免（{@code 基本稅額其他.16a/16b/16c}，官方未標可為負值）
     * 金額未填視為 0。連結稅制免填項目 8–11、13、15 之情形
     * （01 卡附註 5）本系統無連結稅制旗標，不區分（已知限制）。
     */
    private List<MediaRecord> buildBasicTax(Map<String, String> s, String gui,
                                            IncomeResult income) {
        String exempt = required(s, "基本稅額免填");
        if (!Set.of("Y", "N").contains(exempt)) {
            throw new BusinessException("補充輸入「基本稅額免填」須為 Y（免填）或 N（應填）");
        }
        boolean fill = "N".equals(exempt);
        if (!fill) {
            for (String key : s.keySet()) {
                if (key.startsWith("基本稅額.") || key.startsWith("基本稅額明細.")
                        || key.startsWith("基本稅額證券.")
                        || key.startsWith("基本稅額國際.")
                        || key.startsWith("基本稅額其他.")) {
                    throw new BusinessException("基本稅額免填註記為 Y（免填第 2 頁），"
                            + "補充輸入「" + key + "」與之矛盾，拒絕匯出");
                }
            }
        }
        List<MediaRecord> records = new ArrayList<>();
        // 01 卡（36 欄：序號 4 註記＋16 項目代號／金額）
        List<FieldDef> card01 = new ArrayList<>(List.of(
                FieldDef.v(1, "營利事業統一編號", 8, true),
                FieldDef.v(2, "表號", 3, true).fixed("020"),
                FieldDef.v(3, "流水號", 4, true).fixed("0001"),
                FieldDef.v(4, "免填所得基本稅額申報表註記", 1, true).allowed("Y", "N")));
        List<String> values01 = new ArrayList<>(List.of(gui, "020", "0001", exempt));
        for (int item = 1; item <= 16; item++) {
            String code = String.format("%02d", item);
            FieldDef codeField = FieldDef.v(3 + item * 2, "項目代號(" + code + ")",
                    2, fill);
            card01.add(fill ? codeField.fixed(code) : codeField);
            card01.add(FieldDef.n(4 + item * 2, "項目金額(" + code + ")", 14, fill, true));
            if (!fill) {
                values01.add("");
                values01.add("");
            } else if (item == 1) {
                if (s.containsKey("基本稅額.01")) {
                    throw new BusinessException("補充輸入「基本稅額.01」為課稅所得額，"
                            + "自動帶損益表 010 第 59 欄，不得人工覆寫");
                }
                values01.add(code);
                values01.add(String.valueOf(income.taxableYuan()));
            } else {
                values01.add(code);
                values01.add(String.valueOf(manualAmount(s, "基本稅額." + code, 0L)));
            }
        }
        for (String key : s.keySet()) {
            if (key.startsWith("基本稅額.")
                    && !key.substring("基本稅額.".length())
                            .matches("0[2-9]|1[0-6]")) {
                throw new BusinessException("補充輸入「" + key
                        + "」代號不在 020 01 卡項目 02–16 內（01 自動帶入）");
            }
        }
        records.add(CitMediaFormatEngine.buildRecord(
                new CardDef("020", "0001", card01), values01));
        if (!fill) {
            return records;
        }
        // 02 卡免稅所得明細表（16 欄）
        List<String> exemptNames = List.of(
                "項次1合於獎勵規定之各項免稅所得", "合於獎勵規定之各項免稅所得",
                "項次2符合規定得免予計入之免稅所得", "得免予計入之條件",
                "合於獎勵規定之各項免稅所得",
                "項次3符合規定得免予計入之免稅所得", "得免予計入之條件",
                "合於獎勵規定之各項免稅所得",
                "項次4符合規定得免予計入之免稅所得", "得免予計入之條件",
                "合於獎勵規定之各項免稅所得",
                "項次5符合規定得免予計入之免稅所得", "得免予計入之條件");
        List<FieldDef> card02 = new ArrayList<>(List.of(
                FieldDef.v(1, "營利事業統一編號", 8, true),
                FieldDef.v(2, "表號", 3, true).fixed("020"),
                FieldDef.v(3, "流水號", 4, true).fixed("0002")));
        List<String> values02 = new ArrayList<>(List.of(gui, "020", "0002"));
        for (int i = 0; i < exemptNames.size(); i++) {
            int seq = 4 + i;
            boolean condition = seq == 7 || seq == 10 || seq == 13 || seq == 16;
            if (condition) {
                card02.add(FieldDef.v(seq, exemptNames.get(i), 2, true)
                        .allowed("01", "02", "03", "04", "05"));
                values02.add(required(s, "基本稅額明細." + seq));
            } else {
                card02.add(FieldDef.n(seq, exemptNames.get(i), 14, true, true));
                values02.add(String.valueOf(
                        manualAmount(s, "基本稅額明細." + seq, 0L)));
            }
        }
        validateSeqKeys(s, "基本稅額明細.", 4, 16, "020 02 卡");
        records.add(CitMediaFormatEngine.buildRecord(
                new CardDef("020", "0002", card02), values02));
        // 03 卡前 5 年證券及期貨交易淨損失減除明細（26 欄）
        records.add(basicTaxAmountCard(s, gui, "0003", "基本稅額證券.", 26,
                "證券及期貨交易明細"));
        // 04 卡前 5 年國際金融（證券、保險）業務分行淨損失減除明細（66 欄）
        records.add(basicTaxAmountCard(s, gui, "0004", "基本稅額國際.", 66,
                "國際金融業務分行明細"));
        // 05 卡其他經財政部公告之減免所得額（6 欄，官方未標可為負值）
        for (String key : s.keySet()) {
            if (key.startsWith("基本稅額其他.")
                    && !Set.of("16a", "16b", "16c")
                            .contains(key.substring("基本稅額其他.".length()))) {
                throw new BusinessException("補充輸入「" + key
                        + "」代號不在 020 05 卡項目 16a／16b／16c 內");
            }
        }
        records.add(CitMediaFormatEngine.buildRecord(
                new CardDef("020", "0005", List.of(
                        FieldDef.v(1, "營利事業統一編號", 8, true),
                        FieldDef.v(2, "表號", 3, true).fixed("020"),
                        FieldDef.v(3, "流水號", 4, true).fixed("0005"),
                        FieldDef.n(4, "產業創新條例第12條之1(16a)", 14, true, false),
                        FieldDef.n(5, "運動產業發展條例第26條之2(16b)", 14, true, false),
                        FieldDef.n(6, "中小企業發展條例第36條之2(16c)", 14, true, false))),
                List.of(gui, "020", "0005",
                        String.valueOf(manualAmount(s, "基本稅額其他.16a", 0L)),
                        String.valueOf(manualAmount(s, "基本稅額其他.16b", 0L)),
                        String.valueOf(manualAmount(s, "基本稅額其他.16c", 0L)))));
        return records;
    }

    /** 020 金額型卡（03／04 卡）：序號 4 起全 N(14) 可負，人工未填視為 0。 */
    private MediaRecord basicTaxAmountCard(Map<String, String> s, String gui,
                                           String serial, String prefix,
                                           int fieldCount, String label) {
        validateSeqKeys(s, prefix, 4, fieldCount, "020 " + serial + " 卡");
        List<FieldDef> fields = new ArrayList<>(List.of(
                FieldDef.v(1, "營利事業統一編號", 8, true),
                FieldDef.v(2, "表號", 3, true).fixed("020"),
                FieldDef.v(3, "流水號", 4, true).fixed(serial)));
        List<String> values = new ArrayList<>(List.of(gui, "020", serial));
        for (int seq = 4; seq <= fieldCount; seq++) {
            fields.add(FieldDef.n(seq, label + "序號" + seq, 14, true, true));
            values.add(String.valueOf(manualAmount(s, prefix + seq, 0L)));
        }
        return CitMediaFormatEngine.buildRecord(
                new CardDef("020", serial, fields), values);
    }

    /** 前綴序號鍵範圍檢核（未知序號拒絕，不靜默忽略）。 */
    private static void validateSeqKeys(Map<String, String> s, String prefix,
                                        int minSeq, int maxSeq, String label) {
        for (String key : s.keySet()) {
            if (!key.startsWith(prefix)) {
                continue;
            }
            String suffix = key.substring(prefix.length());
            if (!suffix.matches("\\d+")) {
                throw new BusinessException("補充輸入「" + key + "」序號格式錯誤");
            }
            int seq = Integer.parseInt(suffix);
            if (seq < minSeq || seq > maxSeq) {
                throw new BusinessException("補充輸入「" + key + "」序號不在"
                        + label + "序號 " + minSeq + "–" + maxSeq + " 內");
            }
        }
    }

    // ------------------------------------------------------------------
    // W 批：09A／09B 扣繳調節（第 8 頁表一／表二；09C／09D 未實作）
    // ------------------------------------------------------------------

    /** 09A 類別代號（01 卡流水號 0001–0009 依序）。 */
    private static final List<String> WITHHOLDING_PAYMENT_CATEGORIES = List.of(
            "10", "20", "30", "40", "50", "60", "70", "80", "90");

    /** 09B 類別代號（全 7 類列示，滿足至少 5 筆）。 */
    private static final List<String> WITHHOLDING_INCOME_CATEGORIES = List.of(
            "11", "12", "20", "30", "50", "60", "90");

    /**
     * 09A／09B 組裝：扣繳憑單金額系統無彙總來源（扣繳清單為人工
     * 輸入），全欄人工補充、未填視為 0（揭露口徑），不假裝自動
     * 帶。09A 01 卡 9 類別滿 9 筆＋02 卡附註 1 筆＝滿 10 筆
     * （官方目錄）；09B 7 類別全列 7 筆（官方至少 5 筆）。本期
     * 申報支出／收入金額（序號 11）依調節等式衍生、人工輸入
     * 拒絕：申報金額＝憑單金額＋本期應付（收）－上期應付（收）
     * －本期預付（收）＋上期預付（收）＋其他（推定口徑，格式
     * 文件未列公式）。09A 薪資（10）申報支出須等於 010 第 10 欄
     * 調整後、租賃（40）等於第 11 欄、利息（30）等於第 46 欄
     * （推定勾稽，科目對映 5201 薪資／5202 租金與 46 欄利息支出；
     * 格式文件未明定跨表審核條件）；09B 與 010 營業外收入欄之
     * 對應項目名稱未取得，不做等額勾稽（已知限制）。09A 勞工
     * 退休金提撥／自提僅薪資類別可非零（官方備註：其餘類別填
     * 零）；09B 類別「其他」中文名稱僅類別 90 可填（官方備註）。
     */
    private List<MediaRecord> buildWithholdingReconciliation(
            Map<String, String> s, String gui, IncomeResult income) {
        List<MediaRecord> records = new ArrayList<>();
        // 表一 09A 01 卡（15 欄×9 筆）
        Map<String, Long> paymentDeclared = new LinkedHashMap<>();
        for (int i = 0; i < WITHHOLDING_PAYMENT_CATEGORIES.size(); i++) {
            String category = WITHHOLDING_PAYMENT_CATEGORIES.get(i);
            String serial = String.format("%04d", i + 1);
            String prefix = "表一." + category + ".";
            long voucher = manualAmount(s, prefix + "憑單金額", 0L);
            long priorPayable = manualAmount(s, prefix + "上期應付", 0L);
            long priorPrepaid = manualAmount(s, prefix + "上期預付", 0L);
            long currentPayable = manualAmount(s, prefix + "本期應付", 0L);
            long currentPrepaid = manualAmount(s, prefix + "本期預付", 0L);
            long other = manualAmount(s, prefix + "其他", 0L);
            long declared = voucher + currentPayable - priorPayable
                    - currentPrepaid + priorPrepaid + other;
            paymentDeclared.put(category, declared);
            long pensionEmployer = manualAmount(s, prefix + "提撥", 0L);
            long pensionEmployee = manualAmount(s, prefix + "自提", 0L);
            if (!"10".equals(category) && (pensionEmployer != 0 || pensionEmployee != 0)) {
                throw new BusinessException("扣繳調節表一 09A 類別 " + category
                        + " 勞工退休金提撥／自提依官方備註應填零（僅薪資類別 10 填寫）"
                        + "，拒絕匯出");
            }
            records.add(CitMediaFormatEngine.buildRecord(
                    new CardDef("09A", serial, List.of(
                            FieldDef.v(1, "營利事業統一編號", 8, true),
                            FieldDef.v(2, "表號", 3, true).fixed("09A"),
                            FieldDef.v(3, "流水號", 4, true),
                            FieldDef.v(4, "類別代號", 2, true).fixed(category),
                            FieldDef.n(5, "本期扣繳股利申報金額", 14, true, false),
                            FieldDef.n(6, "上期應付金額", 14, true, false),
                            FieldDef.n(7, "上期預付金額", 14, true, false),
                            FieldDef.n(8, "本期應付金額", 14, true, false),
                            FieldDef.n(9, "本期預付金額", 14, true, false),
                            FieldDef.n(10, "其他", 14, true, true),
                            FieldDef.n(11, "本期申報支出金額", 14, true, true),
                            FieldDef.n(12, "扣繳稅額", 14, true, false),
                            FieldDef.n(13, "勞工退休金營利事業提撥(繳)金額", 14, true, false),
                            FieldDef.n(14, "勞工退休金員工自提金額", 14, true, false),
                            FieldDef.nv(15, "備註", 60, false))),
                    List.of(gui, "09A", serial, category,
                            String.valueOf(voucher), String.valueOf(priorPayable),
                            String.valueOf(priorPrepaid), String.valueOf(currentPayable),
                            String.valueOf(currentPrepaid), String.valueOf(other),
                            String.valueOf(declared),
                            String.valueOf(manualAmount(s, prefix + "扣繳稅額", 0L)),
                            String.valueOf(pensionEmployer),
                            String.valueOf(pensionEmployee),
                            optional(s, prefix + "備註"))));
        }
        validateReconciliationKeys(s, "表一.", WITHHOLDING_PAYMENT_CATEGORIES,
                Set.of("憑單金額", "上期應付", "上期預付", "本期應付", "本期預付",
                        "其他", "扣繳稅額", "提撥", "自提", "備註"),
                "扣繳調節表一 09A");
        // 推定勾稽 010（薪資 10／租金 11／利息支出 46，調整後欄）
        requireEqual("扣繳調節表一 09A 薪資類別本期申報支出金額",
                paymentDeclared.get("10"),
                "損益表 010 第 10 欄薪資支出調整後金額（推定勾稽）",
                income.adjYuan().get(10));
        requireEqual("扣繳調節表一 09A 租賃類別本期申報支出金額",
                paymentDeclared.get("40"),
                "損益表 010 第 11 欄租金支出調整後金額（推定勾稽）",
                income.adjYuan().get(11));
        requireEqual("扣繳調節表一 09A 利息類別本期申報支出金額",
                paymentDeclared.get("30"),
                "損益表 010 第 46 欄利息支出調整後金額（推定勾稽）",
                income.adjYuan().get(46));
        // 表一 09A 02 卡附註（6 欄，流水號 0010）
        records.add(CitMediaFormatEngine.buildRecord(
                new CardDef("09A", "0010", List.of(
                        FieldDef.v(1, "營利事業統一編號", 8, true),
                        FieldDef.v(2, "表號", 3, true).fixed("09A"),
                        FieldDef.v(3, "流水號", 4, true).fixed("0010"),
                        FieldDef.n(4, "附註一非屬股份基礎給付金額", 14, true, false),
                        FieldDef.n(5, "附註一屬股份基礎給付金額", 14, true, false),
                        FieldDef.n(6, "附註二金額", 14, true, false))),
                List.of(gui, "09A", "0010",
                        String.valueOf(manualAmount(s, "表一附註一非股份", 0L)),
                        String.valueOf(manualAmount(s, "表一附註一股份", 0L)),
                        String.valueOf(manualAmount(s, "表一附註二", 0L)))));
        // 表二 09B（14 欄×7 筆）
        for (int i = 0; i < WITHHOLDING_INCOME_CATEGORIES.size(); i++) {
            String category = WITHHOLDING_INCOME_CATEGORIES.get(i);
            String serial = String.format("%04d", i + 1);
            String prefix = "表二." + category + ".";
            long voucher = manualAmount(s, prefix + "憑單金額", 0L);
            long priorReceivable = manualAmount(s, prefix + "上期應收", 0L);
            long priorReceived = manualAmount(s, prefix + "上期預收", 0L);
            long currentReceivable = manualAmount(s, prefix + "本期應收", 0L);
            long currentReceived = manualAmount(s, prefix + "本期預收", 0L);
            long other = manualAmount(s, prefix + "其他", 0L);
            long declared = voucher + currentReceivable - priorReceivable
                    - currentReceived + priorReceived + other;
            String otherName = optional(s, prefix + "其他名稱");
            if (!"90".equals(category) && !otherName.isBlank()) {
                throw new BusinessException("扣繳調節表二 09B 類別 " + category
                        + "「其他」中文名稱依官方備註僅類別 90 可填寫，拒絕匯出");
            }
            records.add(CitMediaFormatEngine.buildRecord(
                    new CardDef("09B", serial, List.of(
                            FieldDef.v(1, "營利事業統一編號", 8, true),
                            FieldDef.v(2, "表號", 3, true).fixed("09B"),
                            FieldDef.v(3, "流水號", 4, true),
                            FieldDef.v(4, "類別代號", 2, true).fixed(category),
                            FieldDef.n(5, "扣繳憑單給付總額或股利憑單股利金額", 14, true, false),
                            FieldDef.n(6, "上期應收金額", 14, true, false),
                            FieldDef.n(7, "上期預收金額", 14, true, false),
                            FieldDef.n(8, "本期應收金額", 14, true, false),
                            FieldDef.n(9, "本期預收金額", 14, true, false),
                            FieldDef.n(10, "其他", 14, true, true),
                            FieldDef.n(11, "本期申報收入金額", 14, true, true),
                            FieldDef.n(12, "扣繳稅額", 14, true, false),
                            FieldDef.nv(13, "備註", 60, false),
                            FieldDef.nv(14, "類別其他之中文名稱", 50, false))),
                    List.of(gui, "09B", serial, category,
                            String.valueOf(voucher), String.valueOf(priorReceivable),
                            String.valueOf(priorReceived),
                            String.valueOf(currentReceivable),
                            String.valueOf(currentReceived), String.valueOf(other),
                            String.valueOf(declared),
                            String.valueOf(manualAmount(s, prefix + "扣繳稅額", 0L)),
                            optional(s, prefix + "備註"), otherName)));
        }
        validateReconciliationKeys(s, "表二.", WITHHOLDING_INCOME_CATEGORIES,
                Set.of("憑單金額", "上期應收", "上期預收", "本期應收", "本期預收",
                        "其他", "扣繳稅額", "備註", "其他名稱"),
                "扣繳調節表二 09B");
        return records;
    }

    /** 調節鍵檢核：類別／欄名未知或申報金額衍生欄人工輸入拒絕。 */
    private static void validateReconciliationKeys(
            Map<String, String> s, String prefix, List<String> categories,
            Set<String> fields, String label) {
        for (String key : s.keySet()) {
            if (!key.startsWith(prefix)) {
                continue;
            }
            String rest = key.substring(prefix.length());
            int dot = rest.indexOf('.');
            if (dot <= 0) {
                throw new BusinessException("補充輸入「" + key + "」格式錯誤（須為 "
                        + prefix + "<類別代號>.<欄名>）");
            }
            String category = rest.substring(0, dot);
            String field = rest.substring(dot + 1);
            if (!categories.contains(category)) {
                throw new BusinessException("補充輸入「" + key + "」類別代號不在"
                        + label + "官方類別內");
            }
            if (field.equals("申報支出") || field.equals("申報收入")
                    || field.equals("申報金額")) {
                throw new BusinessException("補充輸入「" + key
                        + "」為調節等式衍生欄，依公式重算，不得人工覆寫");
            }
            if (!fields.contains(field)) {
                throw new BusinessException("補充輸入「" + key + "」欄名不在"
                        + label + "欄位內");
            }
        }
    }

    // ------------------------------------------------------------------
    // W 批：130 投資人明細及分配盈餘表（第 9 頁，3 卡）
    // ------------------------------------------------------------------

    private record InvestorsResult(List<MediaRecord> records, boolean needC4) {}

    /** 證號註記允許值（格式通則第 8 點）。 */
    private static final Set<String> ID_NOTE_VALUES = Set.of(
            "0", "1", "2", "4", "5", "6", "7", "8");

    /**
     * 130 組裝：{@code 投資人情形} 必填（一般／免填／另採媒申）與
     * {@code 是否需填C4} 必填（01 卡序號 16 官方必填不可空白）。
     * 免填（流水號 {@code ****}，申報書填寫需知（二））與另採
     * 媒申（流水號 {@code A000}）僅產出 01 卡一筆，序號 4–15
     * 空白、序號 16 填是否需填 C4（01 卡附註 6），另採媒申另填
     * 序號 19 另採方式（{@code 投資人另採方式} 1 媒體／2 網路，
     * 官方備註 A000 時需填寫）；02／03 卡不產出，人工投資人明細
     * 鍵與之矛盾拒絕（另採媒申獨立檔待 AA 批，本檔不含明細）。
     * 一般（流水號 0000）：01 卡資本欄人工
     * {@code 投資人資本.<代號>}（B 上年度總額、C 現金、D 盈餘轉
     * 增資、M 員工酬勞轉增資、F2 法定／特別公積轉增資、G 資本
     * 公積轉增資、I 技術作價、K 認股權、L 可轉換證券、J 其他、
     * H 減資，未填視為 0），本年度已收資本總額 A 依
     * A＝B＋C＋D＋M＋F2＋G＋I＋K＋L＋J－H 衍生（推定口徑，格式
     * 文件未列公式）、人工輸入 A 拒絕；02 卡擴建計畫欄人工選填；
     * 03 卡投資人明細 {@code 投資人<序號>.<欄>} 至少一筆（推定
     * 口徑），姓名／統編／證號註記／出生年度必填，金額未填視為
     * 0，投資額合計（序號 11）衍生為技術非緩課＋緩課＋技術以外
     * 投資、應分配餘額（序號 26）依官方欄名公式 (5)－(22) 衍生，
     * 人工輸入衍生欄拒絕。投資額合計總和須等於 01 卡 A（推定
     * 勾稽）；分配盈餘與 151 之對應項目名稱未取得，不做等額
     * 勾稽（已知限制）。無票面金額股註記非 Y 時持有股份數填 0
     * 且人工非零拒絕（03 卡序號 24 官方備註；備註所指序號與
     * 01 卡欄位位置不一致，以欄位名稱為準）。現金股利可為負值
     * 僅獨資／合夥（官方備註）。投資人姓名／統編為個資，錯誤
     * 訊息只指序號／欄名，不回顯其值。
     */
    private InvestorsResult buildInvestors(Map<String, String> s, String gui,
                                           String orgType) {
        String situation = required(s, "投資人情形");
        if (!Set.of("一般", "免填", "另採媒申").contains(situation)) {
            throw new BusinessException("補充輸入「投資人情形」須為一般、免填或另採媒申");
        }
        String needC4Value = required(s, "是否需填C4");
        if (!Set.of("Y", "N").contains(needC4Value)) {
            throw new BusinessException("補充輸入「是否需填C4」須為 Y（應填第 C4 頁）"
                    + "或 N（免填第 C4 頁）");
        }
        boolean needC4 = "Y".equals(needC4Value);
        boolean general = "一般".equals(situation);
        if (!general) {
            for (String key : s.keySet()) {
                if (key.startsWith("投資人資本.") || key.matches("投資人\\d+\\..+")
                        || key.startsWith("擴建")) {
                    throw new BusinessException("投資人明細表 130 情形為" + situation
                            + "（01 卡附註 6 僅需統編／表號／流水號／是否需填 C4），"
                            + "補充輸入「" + key + "」與之矛盾，拒絕匯出");
                }
            }
            rejectIfPresent(s, "無票面金額股", "決算未辦上年度");
            String serial = "免填".equals(situation) ? "****" : "A000";
            String separateMethod = "";
            if ("另採媒申".equals(situation)) {
                separateMethod = required(s, "投資人另採方式");
                if (!Set.of("1", "2").contains(separateMethod)) {
                    throw new BusinessException("補充輸入「投資人另採方式」須為 1"
                            + "（另採媒體申報）或 2（另採網路申報）");
                }
            } else {
                rejectIfPresent(s, "投資人另採方式");
            }
            List<FieldDef> fields = investorCard01Fields(serial, false);
            List<String> values = new ArrayList<>(List.of(gui, "130", serial));
            for (int seq = 4; seq <= 15; seq++) {
                values.add("");
            }
            values.add(needC4Value);
            values.add("");
            values.add("");
            values.add(separateMethod);
            return new InvestorsResult(List.of(CitMediaFormatEngine.buildRecord(
                    new CardDef("130", serial, fields), values)), needC4);
        }
        rejectIfPresent(s, "投資人另採方式");
        // 資本欄（A 衍生）
        Set<String> capitalCodes = Set.of(
                "B", "C", "D", "M", "F2", "G", "I", "K", "L", "J", "H");
        for (String key : s.keySet()) {
            if (!key.startsWith("投資人資本.")) {
                continue;
            }
            String code = key.substring("投資人資本.".length());
            if ("A".equals(code)) {
                throw new BusinessException("補充輸入「投資人資本.A」為本年度已收資本"
                        + "總額衍生欄，依資本變動公式重算，不得人工覆寫");
            }
            if (!capitalCodes.contains(code)) {
                throw new BusinessException("補充輸入「" + key
                        + "」代號不在 130 01 卡資本欄內");
            }
        }
        long capitalB = manualAmount(s, "投資人資本.B", 0L);
        long capitalA = capitalB
                + manualAmount(s, "投資人資本.C", 0L)
                + manualAmount(s, "投資人資本.D", 0L)
                + manualAmount(s, "投資人資本.M", 0L)
                + manualAmount(s, "投資人資本.F2", 0L)
                + manualAmount(s, "投資人資本.G", 0L)
                + manualAmount(s, "投資人資本.I", 0L)
                + manualAmount(s, "投資人資本.K", 0L)
                + manualAmount(s, "投資人資本.L", 0L)
                + manualAmount(s, "投資人資本.J", 0L)
                - manualAmount(s, "投資人資本.H", 0L);
        if (capitalA < 0) {
            throw new BusinessException("投資人明細表 130 本年度已收資本總額 A 衍生為負（"
                    + capitalA + " 元），拒絕匯出");
        }
        String noParValue = optional(s, "無票面金額股");
        List<MediaRecord> records = new ArrayList<>();
        records.add(CitMediaFormatEngine.buildRecord(
                new CardDef("130", "0000", investorCard01Fields("0000", true)),
                List.of(gui, "130", "0000",
                        String.valueOf(capitalA), String.valueOf(capitalB),
                        String.valueOf(manualAmount(s, "投資人資本.C", 0L)),
                        String.valueOf(manualAmount(s, "投資人資本.D", 0L)),
                        String.valueOf(manualAmount(s, "投資人資本.M", 0L)),
                        String.valueOf(manualAmount(s, "投資人資本.F2", 0L)),
                        String.valueOf(manualAmount(s, "投資人資本.G", 0L)),
                        String.valueOf(manualAmount(s, "投資人資本.I", 0L)),
                        String.valueOf(manualAmount(s, "投資人資本.K", 0L)),
                        String.valueOf(manualAmount(s, "投資人資本.L", 0L)),
                        String.valueOf(manualAmount(s, "投資人資本.J", 0L)),
                        String.valueOf(manualAmount(s, "投資人資本.H", 0L)),
                        needC4Value, noParValue,
                        optional(s, "決算未辦上年度"), "")));
        // 02 卡擴建計畫（7 欄，人工選填）
        records.add(CitMediaFormatEngine.buildRecord(
                new CardDef("130", "0001", List.of(
                        FieldDef.v(1, "營利事業統一編號", 8, true),
                        FieldDef.v(2, "表號", 3, true).fixed("130"),
                        FieldDef.v(3, "流水號", 4, true).fixed("0001"),
                        FieldDef.nv(4, "擴建計畫名稱", 20, false),
                        FieldDef.d(5, "核准或認定日期", 7, false),
                        FieldDef.nv(6, "核准或認定文號", 30, false),
                        FieldDef.d(7, "預計完工日", 7, false))),
                List.of(gui, "130", "0001",
                        optional(s, "擴建計畫名稱"), optional(s, "擴建核准日期"),
                        optional(s, "擴建核准文號"), optional(s, "擴建預計完工日"))));
        // 03 卡投資人明細（26 欄多筆，流水號 0002 起）
        java.util.TreeSet<Integer> indexes = detailIndexes(s, "投資人");
        if (indexes.isEmpty()) {
            throw new BusinessException("投資人明細表 130 情形為一般，須至少一筆"
                    + "投資人明細（投資人1.姓名 等），拒絕匯出");
        }
        boolean soleOrPartnership = Set.of("5", "6").contains(orgType);
        long investmentTotal = 0L;
        int order = 0;
        for (int index : indexes) {
            String prefix = "投資人" + index + ".";
            validateDetailFields(s, prefix, Set.of(
                    "姓名", "統編", "證號註記", "出生年度", "技術非緩課", "技術緩課",
                    "其他投資", "現金股利", "股票非緩課", "股票緩課", "公積現金",
                    "公積股票", "資本公積配股", "扣繳稅額", "分配86以前",
                    "資本公積現金不具", "資本公積現金具", "居住地", "稅務識別碼",
                    "持有股份", "房地所得"),
                    Set.of("合計", "應分配餘額"), "投資人明細表 130");
            long techNonDeferred = manualAmount(s, prefix + "技術非緩課", 0L);
            long techDeferred = manualAmount(s, prefix + "技術緩課", 0L);
            long otherInvestment = manualAmount(s, prefix + "其他投資", 0L);
            long investmentSum = techNonDeferred + techDeferred + otherInvestment;
            investmentTotal += investmentSum;
            long cashDividend = manualAmount(s, prefix + "現金股利", 0L);
            long propertyIncome = manualAmount(s, prefix + "房地所得", 0L);
            long shares = manualAmount(s, prefix + "持有股份", 0L);
            if (!"Y".equals(noParValue) && shares != 0) {
                throw new BusinessException("投資人明細表 130 投資人序號 " + index
                        + " 持有股份數依官方備註於無票面金額股註記非 Y 時應填 0"
                        + "，拒絕匯出");
            }
            String serial = String.format("%04d", 2 + order++);
            records.add(CitMediaFormatEngine.buildRecord(
                    new CardDef("130", serial, List.of(
                            FieldDef.v(1, "營利事業統一編號", 8, true),
                            FieldDef.v(2, "表號", 3, true).fixed("130"),
                            FieldDef.v(3, "流水號", 4, true),
                            FieldDef.nv(4, "投資人姓名(1)", 30, true),
                            FieldDef.v(5, "統一編號(2)", 10, true),
                            FieldDef.v(6, "證號註記", 1, true)
                                    .allowed(ID_NOTE_VALUES.toArray(new String[0])),
                            FieldDef.d(7, "出生年度", 3, true),
                            FieldDef.n(8, "技術或智慧財產權作價非緩課(13)", 14, true, true),
                            FieldDef.n(9, "技術或智慧財產權作價緩課(14)", 14, true, true),
                            FieldDef.n(10, "投資額技術作價以外投資金額(15)", 14, true, true),
                            FieldDef.n(11, "投資額合計", 14, true, true),
                            FieldDef.n(12, "本年度分配現金股利(5)", 14, true,
                                    soleOrPartnership),
                            FieldDef.n(13, "股票股利非緩課(6)", 14, true, false),
                            FieldDef.n(14, "股票股利緩課(7)", 14, true, false),
                            FieldDef.n(15, "法定（特別）盈餘公積分配現金(8)", 14, true, false),
                            FieldDef.n(16, "法定（特別）盈餘公積分配股票(9)", 14, true, false),
                            FieldDef.n(17, "資本公積配股金額(10)", 14, true, false),
                            FieldDef.n(18, "獨資合夥組織之扣繳稅額(16)", 14, true, false),
                            FieldDef.n(19, "分配86年以前股利給付總額(12)", 14, true, false),
                            FieldDef.n(20, "資本公積發給現金不具出資額性質(17)", 14, true, false),
                            FieldDef.n(21, "資本公積發給現金具出資額性質(18)", 14, true, false),
                            FieldDef.v(22, "居住地國或地區代碼(19)", 2, false),
                            FieldDef.v(23, "稅務識別碼(TIN)(20)", 30, false),
                            FieldDef.n(24, "持有股份數(21)", 14, true, false),
                            FieldDef.n(25, "獨資合夥組織之房屋土地交易所得額(22)",
                                    14, true, true),
                            FieldDef.n(26, "應分配盈餘減除房地交易所得後餘額(23)",
                                    14, true, true))),
                    List.of(gui, "130", serial,
                            required(s, prefix + "姓名"),
                            required(s, prefix + "統編"),
                            required(s, prefix + "證號註記"),
                            required(s, prefix + "出生年度"),
                            String.valueOf(techNonDeferred),
                            String.valueOf(techDeferred),
                            String.valueOf(otherInvestment),
                            String.valueOf(investmentSum),
                            String.valueOf(cashDividend),
                            String.valueOf(manualAmount(s, prefix + "股票非緩課", 0L)),
                            String.valueOf(manualAmount(s, prefix + "股票緩課", 0L)),
                            String.valueOf(manualAmount(s, prefix + "公積現金", 0L)),
                            String.valueOf(manualAmount(s, prefix + "公積股票", 0L)),
                            String.valueOf(manualAmount(s, prefix + "資本公積配股", 0L)),
                            String.valueOf(manualAmount(s, prefix + "扣繳稅額", 0L)),
                            String.valueOf(manualAmount(s, prefix + "分配86以前", 0L)),
                            String.valueOf(manualAmount(s, prefix + "資本公積現金不具", 0L)),
                            String.valueOf(manualAmount(s, prefix + "資本公積現金具", 0L)),
                            optional(s, prefix + "居住地"),
                            optional(s, prefix + "稅務識別碼"),
                            String.valueOf("Y".equals(noParValue) ? shares : 0L),
                            String.valueOf(propertyIncome),
                            String.valueOf(cashDividend - propertyIncome))));
        }
        requireEqual("投資人明細表 130 03 卡投資額合計總和", investmentTotal,
                "130 01 卡本年度已收資本總額 A（推定勾稽）", capitalA);
        return new InvestorsResult(records, needC4);
    }

    /** 130 01 卡欄位定義（19 欄；一般情形資本欄必填，免填／另採空白）。 */
    private static List<FieldDef> investorCard01Fields(String serial, boolean general) {
        List<FieldDef> fields = new ArrayList<>(List.of(
                FieldDef.v(1, "營利事業統一編號", 8, true),
                FieldDef.v(2, "表號", 3, true).fixed("130"),
                FieldDef.v(3, "流水號", 4, true).fixed(serial)));
        String[] capitalNames = {
                "本年度已收資本總額A", "上年度已收資本總額B", "現金C",
                "盈餘轉增資D", "員工酬勞轉增資M", "法定（特別）盈餘公積轉增資F2",
                "資本公積轉增資G", "技術或智慧財產權作價I", "行使認股權K",
                "由可轉換有價證券轉換L", "其他(含預收股款)J", "本年減資金額H"};
        for (int i = 0; i < capitalNames.length; i++) {
            fields.add(FieldDef.n(4 + i, capitalNames[i], 14, general, false));
        }
        fields.add(FieldDef.v(16, "是否需填C4", 1, true).allowed("Y", "N"));
        fields.add(FieldDef.v(17, "股份有限公司採行無票面金額股", 1, false)
                .allowed("Y", "N"));
        fields.add(FieldDef.v(18, "辦理決算申報尚未辦理上年度結算應填報本表",
                1, false).allowed("Y", "N"));
        fields.add(FieldDef.v(19, "另採媒體或網路申報", 1, false).allowed("1", "2"));
        return fields;
    }

    // ------------------------------------------------------------------
    // W 批：05D 直接劃撥退稅同意書（第 13 頁，0 至 1 筆）
    // ------------------------------------------------------------------

    /**
     * 05D 組裝：退稅鍵任一填入才產出 1 筆（官方 0 至 1 筆），
     * 全未填不產出。金融機構類別（B 銀行／C 信用合作社／F 農漁
     * 會／P 郵局）與帳號必填，新申請或變更註記（1／2）與金融
     * 機構代號選填；存款帳戶類別官方備註僅郵局時填列（H 存簿
     * 儲金／J 劃撥儲金），非郵局填入拒絕（推定口徑，序號 8
     * 官方列必要欄位與備註不一致，以備註為準並揭露）。郵局
     * 存簿代號固定 700、帳號 14 位數，劃撥代號固定 7011616、
     * 帳號 8 位數（官方附註 2／3），代號自動帶入、人工矛盾
     * 拒絕。產出 05D 時 010 第 117 欄應退稅額須為正（推定
     * 勾稽，格式文件未明定）；有退稅而未填 05D 允許（0 筆）。
     * 銀行帳號為個資，錯誤訊息不回顯其值。
     */
    private List<MediaRecord> buildRefundConsent(Map<String, String> s, String gui,
                                                 IncomeResult income) {
        List<String> refundKeys = List.of("退稅註記", "退稅金融機構類別",
                "退稅金融機構代號", "退稅帳號", "退稅存款類別");
        boolean present = refundKeys.stream().anyMatch(key ->
                s.get(key) != null && !s.get(key).isBlank());
        if (!present) {
            return List.of();
        }
        long refundYuan = income.single().getOrDefault(117, 0L);
        if (refundYuan <= 0) {
            throw new BusinessException("直接劃撥退稅同意書 05D 已填寫，但損益表 010"
                    + " 第 117 欄應退稅額非正數（推定勾稽），拒絕匯出");
        }
        String institutionType = required(s, "退稅金融機構類別");
        if (!Set.of("B", "C", "F", "P").contains(institutionType)) {
            throw new BusinessException("補充輸入「退稅金融機構類別」須為 B（銀行）、"
                    + "C（信用合作社）、F（農漁會）或 P（郵局）");
        }
        String account = required(s, "退稅帳號");
        String institutionCode = optional(s, "退稅金融機構代號");
        String depositType = optional(s, "退稅存款類別");
        if ("P".equals(institutionType)) {
            if (!Set.of("H", "J").contains(depositType)) {
                throw new BusinessException("補充輸入「退稅存款類別」於金融機構類別為"
                        + "郵局時必填，須為 H（存簿儲金）或 J（劃撥儲金）");
            }
            String fixedCode = "H".equals(depositType) ? "700" : "7011616";
            if (!institutionCode.isBlank() && !fixedCode.equals(institutionCode)) {
                throw new BusinessException("直接劃撥退稅同意書 05D 郵局金融機構代號"
                        + "依官方附註固定為 " + fixedCode + "，與補充輸入矛盾，拒絕匯出");
            }
            institutionCode = fixedCode;
            int accountLength = "H".equals(depositType) ? 14 : 8;
            if (!account.matches("\\d{" + accountLength + "}")) {
                throw new BusinessException("直接劃撥退稅同意書 05D 郵局帳號須為 "
                        + accountLength + " 位數字");
            }
        } else if (!depositType.isBlank()) {
            throw new BusinessException("補充輸入「退稅存款類別」依官方備註僅金融機構"
                    + "類別為郵局時填列，拒絕匯出");
        }
        return List.of(CitMediaFormatEngine.buildRecord(
                new CardDef("05D", "0001", List.of(
                        FieldDef.v(1, "營利事業統一編號", 8, true),
                        FieldDef.v(2, "表號", 3, true).fixed("05D"),
                        FieldDef.v(3, "流水號", 4, true).fixed("0001"),
                        FieldDef.v(4, "新申請或變更註記", 1, false).allowed("1", "2"),
                        FieldDef.v(5, "金融機構類別", 1, true)
                                .allowed("B", "C", "F", "P"),
                        FieldDef.v(6, "金融機構代號", 7, false),
                        FieldDef.v(7, "帳號", 14, true),
                        FieldDef.v(8, "存款帳戶類別", 1, false).allowed("H", "J"))),
                List.of(gui, "05D", "0001",
                        optional(s, "退稅註記"), institutionType, institutionCode,
                        account, depositType)));
    }

    // ------------------------------------------------------------------
    // W 批：120 股東股份轉讓通報表（第 C4 頁本稅內表號，2 卡）
    // ------------------------------------------------------------------

    /**
     * 120 組裝：與 130 01 卡序號 16 是否需填 C4 一致——N（免填
     * C4）不產出紀錄，人工股東／轉讓鍵與之矛盾拒絕；Y 時
     * {@code 股東轉讓情形} 必填（一般／另採媒申）。另採媒申
     * （流水號 {@code A000}）僅產出 01 卡一筆，序號 4–9 空白、
     * 序號 10 另採方式必填（官方備註 A000 時需填寫；01 卡附註 2
     * 稱僅需統編／表號／流水號，與備註不一致，以備註為準並
     * 揭露），02 卡不產出，人工轉讓明細鍵矛盾拒絕（另採媒申
     * 獨立檔待 AA 批）。一般（流水號 {@code ####}）：發行代號、
     * 每股資產淨值（N(10.5) 小數人工輸入）、已發行股數人工
     * 必填，每股面額（N(9.5)）選填；資產總額自動帶 030 項目
     * 1000、負債總額自動帶 030 項目 2000（推定勾稽，格式文件
     * 未明定）；02 卡轉讓明細 {@code 轉讓<序號>.<欄>} 至少一筆
     * （推定口徑），出讓／受讓人姓名／統編／證號註記、轉讓
     * 日期、成交單價（N(10.6) 小數）、轉讓股數、成交總金額、
     * 轉讓原因（1 買賣／2 贈與／3 遺產分配／4 信託／5 異議股東
     * 買回／6 其他）、未發行股票屬財產交易註記必填，證券交易
     * 稅未填視為 0，其他原因僅原因 6 填列且必填。成交總金額與
     * 單價×股數之等式格式文件未明定，不做勾稽（已知限制）。
     * 出讓／受讓人姓名／統編為個資，錯誤訊息不回顯其值。
     */
    private List<MediaRecord> buildShareTransfer(Map<String, String> s, String gui,
                                                 BalanceResult balance,
                                                 boolean needC4) {
        if (!needC4) {
            for (String key : s.keySet()) {
                if (key.startsWith("股東") || key.matches("轉讓\\d+\\..+")) {
                    throw new BusinessException("是否需填 C4 為 N（免填第 C4 頁），"
                            + "補充輸入「" + key + "」與之矛盾，拒絕匯出");
                }
            }
            return List.of();
        }
        String situation = required(s, "股東轉讓情形");
        if (!Set.of("一般", "另採媒申").contains(situation)) {
            throw new BusinessException("補充輸入「股東轉讓情形」須為一般或另採媒申");
        }
        if ("另採媒申".equals(situation)) {
            for (String key : s.keySet()) {
                if (key.matches("轉讓\\d+\\..+")) {
                    throw new BusinessException("股東轉讓通報表 120 情形為另採媒申"
                            + "（01 卡附註 2 明細不需要），補充輸入「" + key
                            + "」與之矛盾，拒絕匯出");
                }
            }
            rejectIfPresent(s, "股東發行代號", "股東每股面額", "股東每股淨值",
                    "股東已發行股數");
            String separateMethod = required(s, "股東另採方式");
            if (!Set.of("1", "2").contains(separateMethod)) {
                throw new BusinessException("補充輸入「股東另採方式」須為 1"
                        + "（另採媒體申報）或 2（另採網路申報）");
            }
            return List.of(CitMediaFormatEngine.buildRecord(
                    new CardDef("120", "A000", shareTransferCard01Fields("A000", false)),
                    List.of(gui, "120", "A000", "", "", "", "", "", "",
                            separateMethod)));
        }
        rejectIfPresent(s, "股東另採方式");
        String issued = required(s, "股東發行代號");
        if (!Set.of("Y", "N").contains(issued)) {
            throw new BusinessException("補充輸入「股東發行代號」須為 Y（有發行股票）"
                    + "或 N（未發行股票）");
        }
        List<MediaRecord> records = new ArrayList<>();
        records.add(CitMediaFormatEngine.buildRecord(
                new CardDef("120", "####", shareTransferCard01Fields("####", true)),
                List.of(gui, "120", "####", issued,
                        optionalDecimal(s, "股東每股面額"),
                        requiredDecimal(s, "股東每股淨值"),
                        String.valueOf(balance.values().get("1000")),
                        String.valueOf(balance.values().get("2000")),
                        String.valueOf(requiredAmount(s, "股東已發行股數")),
                        "")));
        java.util.TreeSet<Integer> indexes = detailIndexes(s, "轉讓");
        if (indexes.isEmpty()) {
            throw new BusinessException("股東轉讓通報表 120 情形為一般，須至少一筆"
                    + "轉讓明細（轉讓1.出讓人姓名 等），拒絕匯出");
        }
        int order = 0;
        for (int index : indexes) {
            String prefix = "轉讓" + index + ".";
            validateDetailFields(s, prefix, Set.of(
                    "出讓人姓名", "出讓人統編", "出讓人註記", "出讓人居住地",
                    "出讓人稅務識別碼", "受讓人姓名", "受讓人統編", "受讓人註記",
                    "受讓人居住地", "受讓人稅務識別碼", "轉讓日期", "成交單價",
                    "轉讓股數", "成交總金額", "轉讓原因", "其他原因",
                    "證券交易稅", "財產交易"),
                    Set.of(), "股東轉讓通報表 120");
            String reason = required(s, prefix + "轉讓原因");
            String otherReason = optional(s, prefix + "其他原因");
            if ("6".equals(reason) && otherReason.isBlank()) {
                throw new BusinessException("股東轉讓通報表 120 轉讓序號 " + index
                        + " 轉讓原因為 6（其他），其他原因必填");
            }
            if (!"6".equals(reason) && !otherReason.isBlank()) {
                throw new BusinessException("股東轉讓通報表 120 轉讓序號 " + index
                        + " 其他原因依官方備註僅轉讓原因為 6 時填列，拒絕匯出");
            }
            String serial = String.format("%04d", 1 + order++);
            records.add(CitMediaFormatEngine.buildRecord(
                    new CardDef("120", serial, List.of(
                            FieldDef.v(1, "營利事業統一編號", 8, true),
                            FieldDef.v(2, "表號", 3, true).fixed("120"),
                            FieldDef.v(3, "流水號", 4, true),
                            FieldDef.nv(4, "出讓人姓名", 30, true),
                            FieldDef.v(5, "出讓人統一編號", 10, true),
                            FieldDef.v(6, "出讓人證號註記", 1, true)
                                    .allowed(ID_NOTE_VALUES.toArray(new String[0])),
                            FieldDef.v(7, "出讓人居住地國或地區代碼", 2, false),
                            FieldDef.v(8, "出讓人稅務識別碼(TIN)", 30, false),
                            FieldDef.nv(9, "受讓人姓名", 30, true),
                            FieldDef.v(10, "受讓人統一編號", 10, true),
                            FieldDef.v(11, "受讓人證號註記", 1, true)
                                    .allowed(ID_NOTE_VALUES.toArray(new String[0])),
                            FieldDef.v(12, "受讓人居住地國或地區代碼", 2, false),
                            FieldDef.v(13, "受讓人稅務識別碼(TIN)", 30, false),
                            FieldDef.d(14, "轉讓日期", 7, true),
                            FieldDef.n(15, "成交單價", 10, true, false).withScale(6),
                            FieldDef.n(16, "轉讓股數", 10, true, false),
                            FieldDef.n(17, "成交總金額", 12, true, false),
                            FieldDef.v(18, "轉讓原因代號", 1, true)
                                    .allowed("1", "2", "3", "4", "5", "6"),
                            FieldDef.nv(19, "轉讓原因6-其他", 20, false),
                            FieldDef.n(20, "證券交易稅", 10, true, false),
                            FieldDef.v(21, "未發行股票屬財產交易", 1, true)
                                    .allowed("Y", "N"))),
                    List.of(gui, "120", serial,
                            required(s, prefix + "出讓人姓名"),
                            required(s, prefix + "出讓人統編"),
                            required(s, prefix + "出讓人註記"),
                            optional(s, prefix + "出讓人居住地"),
                            optional(s, prefix + "出讓人稅務識別碼"),
                            required(s, prefix + "受讓人姓名"),
                            required(s, prefix + "受讓人統編"),
                            required(s, prefix + "受讓人註記"),
                            optional(s, prefix + "受讓人居住地"),
                            optional(s, prefix + "受讓人稅務識別碼"),
                            required(s, prefix + "轉讓日期"),
                            requiredDecimal(s, prefix + "成交單價"),
                            String.valueOf(requiredAmount(s, prefix + "轉讓股數")),
                            String.valueOf(requiredAmount(s, prefix + "成交總金額")),
                            reason, otherReason,
                            String.valueOf(manualAmount(s, prefix + "證券交易稅", 0L)),
                            required(s, prefix + "財產交易"))));
        }
        return records;
    }

    /** 120 01 卡欄位定義（10 欄；一般情形必填，另採媒申序號 4–9 空白）。 */
    private static List<FieldDef> shareTransferCard01Fields(String serial,
                                                            boolean general) {
        return List.of(
                FieldDef.v(1, "營利事業統一編號", 8, true),
                FieldDef.v(2, "表號", 3, true).fixed("120"),
                FieldDef.v(3, "流水號", 4, true).fixed(serial),
                FieldDef.v(4, "發行代號", 1, general).allowed("Y", "N"),
                FieldDef.n(5, "每股面額", 9, false, false).withScale(5),
                FieldDef.n(6, "本年底每股資產淨值", 10, general, true).withScale(5),
                FieldDef.n(7, "資產總額", 14, general, false),
                FieldDef.n(8, "負債總額", 14, general, false),
                FieldDef.n(9, "已發行股數", 14, general, false),
                FieldDef.v(10, "另採媒體或網路申報", 1, false).allowed("1", "2"));
    }

    /** 明細序號集合（{@code <名稱><序號>.<欄>}，序號須為正整數）。 */
    private static java.util.TreeSet<Integer> detailIndexes(
            Map<String, String> s, String name) {
        java.util.TreeSet<Integer> indexes = new java.util.TreeSet<>();
        for (String key : s.keySet()) {
            if (key.matches(name + "\\d+\\..+")) {
                int index = Integer.parseInt(
                        key.substring(name.length(), key.indexOf('.')));
                if (index < 1) {
                    throw new BusinessException("補充輸入「" + key + "」序號須自 1 起");
                }
                indexes.add(index);
            }
        }
        return indexes;
    }

    /** 明細欄名檢核：未知欄拒絕、衍生欄人工輸入拒絕（訊息不回顯值）。 */
    private static void validateDetailFields(Map<String, String> s, String prefix,
                                             Set<String> fields,
                                             Set<String> derived, String label) {
        for (String key : s.keySet()) {
            if (!key.startsWith(prefix)) {
                continue;
            }
            String field = key.substring(prefix.length());
            if (derived.contains(field)) {
                throw new BusinessException("補充輸入「" + key + "」為" + label
                        + "合計／衍生欄，依公式重算，不得人工覆寫");
            }
            if (!fields.contains(field)) {
                throw new BusinessException("補充輸入「" + key + "」欄名不在"
                        + label + "明細欄位內");
            }
        }
    }

    /** 人工小數欄（股價／面額／淨值；整數位與小數位由引擎依型態檢核）。 */
    private static String requiredDecimal(Map<String, String> s, String key) {
        String value = required(s, key);
        if (!value.matches("-?\\d+(\\.\\d+)?")) {
            throw new BusinessException("補充輸入「" + key + "」須為數字（可含小數）");
        }
        return value;
    }

    private static String optionalDecimal(Map<String, String> s, String key) {
        String value = optional(s, key);
        if (!value.isBlank() && !value.matches("-?\\d+(\\.\\d+)?")) {
            throw new BusinessException("補充輸入「" + key + "」須為數字（可含小數）");
        }
        return value;
    }

    // ------------------------------------------------------------------
    // V 批共用小工具
    // ------------------------------------------------------------------

    /** 明細帳載欄：組裝帶入（分→元）＋人工覆寫；衍生欄人工輸入拒絕。 */
    private static Map<String, Long> detailColumn(Map<String, String> s, String prefix,
                                                  List<String> items, Set<String> derived,
                                                  Map<String, Long> bookMinor,
                                                  String label) {
        Map<String, Long> v = new LinkedHashMap<>();
        for (String code : items) {
            v.put(code, yuan(bookMinor.getOrDefault(code, 0L),
                    label + "明細第 " + code + " 欄帳載金額"));
        }
        for (String key : s.keySet()) {
            if (!key.startsWith(prefix)) {
                continue;
            }
            String code = key.substring(prefix.length());
            if (!items.contains(code)) {
                throw new BusinessException("補充輸入「" + key + "」代號不在"
                        + label + "明細項目內");
            }
            if (derived.contains(code)) {
                throw new BusinessException("補充輸入「" + key
                        + "」為合計衍生欄，依公式重算，不得人工覆寫");
            }
            v.put(code, requiredAmount(s, key));
        }
        return v;
    }

    /** 明細調整欄：預設等於帳載，人工逐欄調整；衍生欄人工輸入拒絕。 */
    private static Map<String, Long> adjustedColumn(Map<String, String> s, String prefix,
                                                    List<String> items,
                                                    Set<String> derived,
                                                    Map<String, Long> bookColumn,
                                                    String label) {
        Map<String, Long> v = new LinkedHashMap<>(bookColumn);
        for (String key : s.keySet()) {
            if (!key.startsWith(prefix)) {
                continue;
            }
            String code = key.substring(prefix.length());
            if (!items.contains(code)) {
                throw new BusinessException("補充輸入「" + key + "」代號不在"
                        + label + "明細項目內");
            }
            if (derived.contains(code)) {
                throw new BusinessException("補充輸入「" + key
                        + "」為合計衍生欄，依公式重算，不得人工覆寫");
            }
            v.put(code, requiredAmount(s, key));
        }
        return v;
    }

    private static long sumExcept(Map<String, Long> v, String... excluded) {
        Set<String> skip = Set.of(excluded);
        long total = 0;
        for (var entry : v.entrySet()) {
            if (!skip.contains(entry.getKey())) {
                total += entry.getValue();
            }
        }
        return total;
    }

    /** 跨表勾稽：不一致整份拒絕並指出差額。 */
    private static void requireEqual(String leftLabel, long left,
                                     String rightLabel, long right) {
        if (left != right) {
            throw new BusinessException("跨表勾稽不一致：" + leftLabel + " " + left
                    + " 元與" + rightLabel + " " + right + " 元不一致（差額 "
                    + (left - right) + " 元），拒絕匯出");
        }
    }

    /**
     * 代號／帳載／調整三欄重複紀錄（040／05B／05C 01 卡型）：每筆
     * perRecord 項目，末筆僅含剩餘項目（比照 U 批 010／030 口徑）。
     */
    private static List<MediaRecord> tripleRecords(String gui, String table,
                                                   List<String> items,
                                                   Map<String, Long> bookColumn,
                                                   Map<String, Long> adjColumn,
                                                   int perRecord, int codeLength) {
        List<MediaRecord> records = new ArrayList<>();
        for (int r = 0; r * perRecord < items.size(); r++) {
            List<String> chunk = items.subList(r * perRecord,
                    Math.min(items.size(), (r + 1) * perRecord));
            List<FieldDef> fields = new ArrayList<>(List.of(
                    FieldDef.v(1, "營利事業統一編號", 8, true),
                    FieldDef.v(2, "表號", 3, true).fixed(table),
                    FieldDef.v(3, "流水號", 4, true)));
            List<String> values = new ArrayList<>(List.of(
                    gui, table, String.format("%04d", r + 1)));
            int seq = 4;
            for (int i = 0; i < chunk.size(); i++) {
                fields.add(FieldDef.v(seq++, "項目代號(" + (i + 1) + ")", codeLength, true));
                fields.add(FieldDef.n(seq++, "帳載結算金額(" + (i + 1) + ")", 14, true, true));
                fields.add(FieldDef.n(seq++, "自行依法調整後金額(" + (i + 1) + ")",
                        14, true, true));
                values.add(chunk.get(i));
                values.add(String.valueOf(bookColumn.get(chunk.get(i))));
                values.add(String.valueOf(adjColumn.get(chunk.get(i))));
            }
            records.add(CitMediaFormatEngine.buildRecord(
                    new CardDef(table, String.format("%04d", r + 1), fields), values));
        }
        return records;
    }

    /**
     * 代號／金額兩欄重複紀錄（151／160 01 卡型）；note 非 null 時
     * 序號 4 為項次註記（160），每筆 perRecord 項目。
     */
    private static List<MediaRecord> pairRecords(String gui, String table,
                                                 List<String> items,
                                                 Map<String, Long> valuesByCode,
                                                 int perRecord, int codeLength,
                                                 String note) {
        List<MediaRecord> records = new ArrayList<>();
        for (int r = 0; r * perRecord < items.size(); r++) {
            List<String> chunk = items.subList(r * perRecord,
                    Math.min(items.size(), (r + 1) * perRecord));
            List<FieldDef> fields = new ArrayList<>(List.of(
                    FieldDef.v(1, "營利事業統一編號", 8, true),
                    FieldDef.v(2, "表號", 3, true).fixed(table),
                    FieldDef.v(3, "流水號", 4, true)));
            List<String> values = new ArrayList<>(List.of(
                    gui, table, String.format("%04d", r + 1)));
            int seq = 4;
            if (note != null) {
                fields.add(FieldDef.v(seq++, "項次註記", 1, true).allowed("1", "2"));
                values.add(note);
            }
            for (int i = 0; i < chunk.size(); i++) {
                fields.add(FieldDef.v(seq++, "項目代號(" + (i + 1) + ")", codeLength, true));
                fields.add(FieldDef.n(seq++, "金額(" + (i + 1) + ")", 14, true, true));
                values.add(chunk.get(i));
                values.add(String.valueOf(valuesByCode.get(chunk.get(i))));
            }
            records.add(CitMediaFormatEngine.buildRecord(
                    new CardDef(table, String.format("%04d", r + 1), fields), values));
        }
        return records;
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
