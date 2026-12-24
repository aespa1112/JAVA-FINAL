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
 * （表三 09C、表四 09D 於 X 批補齊）、第 9 頁投資人明細及分配盈餘表
 * 130、第 13 頁直接劃撥退稅同意書 05D、第 C4 頁股東股份轉讓
 * 通報表 120 本稅內表號（另採媒申獨立檔於 AA 批補齊）；X 批
 * 2026-12-21 加入第 8 頁表三外籍專業人士 09C、表四關係人
 * 揭露檢核 09D、B1–B7 關係人／移轉訂價／跨國揭露／CFC
 * （B10／B20／B30／B40／B50／B51／B60／B61／B70–B73）、
 * C1 房地合一（C10／C11／C12／C20））；Y 批 2026-12-21 加入
 * 租稅減免前段第 A1–A13 頁（A11／A12、A20、A31／A33、
 * A41–A44／A61／A62／A64、AP1–AP9、通報單 A81／A82／A84／
 * A85／A91–A94／AA1–AA3、AB1、AC1、AD1／AD2；A1–A16 欄位量
 * 明顯超過 X 批 518 欄，依計畫在 A13／A14 切分）；Z 批
 * 2026-12-21 加入租稅減免後段第 A14 頁起全部剩餘頁次
 * （AW1–AW6、AF1–AF9／AFA／AFB、AG1、AH1／AH2、
 * AO1–AO4、AU1、AQ1／AQ2、AR1／AR2、AS1–AS6／AS97／
 * ASA8、AT1、AT3／AT4、AV1、AX1／AX2、AY1–AY3，共
 * 52 卡 897 欄），租稅減免全表完成；AA 批 2026-12-22 加入
 * 另採媒申獨立檔七檔（第 9 頁 .K01、租減 A13 .X01、A18-1
 * .G01、A19 .B01、A20 .C01、A30 .E01、第 C4 頁 .A01，逐卡
 * 核對共 359 欄含媒體遞送單），本稅＋租稅減免＋另採媒申
 * 全表完成；仍非申報本身，不得作為可直接申報之檔案使用
 * （見定位）。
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
 * docs §2.7），不冒充官方審核條件。X 批逐卡核對：09C 16 欄、
 * 09D 18 欄、B10 兩卡 17／48 欄、B20 三卡 26／10／11 欄、B30
 * 43 欄、B40 兩卡 27／5 欄（01 卡序號 10–21 官方以省略號
 * 表示，依每筆 4 種交易類型重複結構組裝）、B50 57 欄、B51
 * 7 欄、B60 兩卡 10／7 欄、B61 兩卡 26／7 欄、B70 兩卡
 * 37／4 欄、B71 10 欄、B72 6 欄、B73 16 欄、C10 9 欄、C11
 * 47 欄、C12 20 欄、C20 30 欄，合計 518 欄。X 批幾乎全欄
 * 人工補充（序號鍵），是否須填由使用者宣告、系統不做門檻／
 * 適用性判斷，宣告與明細鍵矛盾整份拒絕（見 X 批 builder
 * 註解）。Y 批逐卡核對租稅減免格式 Ver114.1（115 年 2 月 3 日）：
 * A11 23 欄、A12 21 欄、A20 42 欄、A31 17 欄、A33 5 欄、
 * A41 9 欄、A42 33 欄、A43 16 欄、A44 14 欄、A61 8 欄、
 * A62 12 欄、A64 14 欄、AP1 8 欄、AP2 16 欄、AP3 7 欄、
 * AP4 12 欄、AP5 9 欄、AP6 11 欄、AP7 12 欄、AP8 5 欄、
 * AP9 12 欄、通報單 11 表（A81／A82／A84／A85／A91–A94／
 * AA1–AA3）各 42 欄共用 builder、AB1 兩卡 21／27 欄、
 * AC1 25 欄、AD1 23 欄、AD2 28 欄；不重複計通報單共用規格
 * 之相異欄位定義合計 430 欄，逐表計（含通報單 12 表）為
 * 892 欄。租減通則第 5、7 點：所有表號同存一個檔、檔名
 * 統編.001、基本資料置檔頭、按表號序存放，故租減表續接於
 * 同一 .001 檔；本稅表號與租減 A 表號相對順序文件未明示
 * 交錯方式，採本稅全部在前、租減依目錄序在後（推定口徑）。
 * Y 批全手動補充（序號鍵），是否須填逐頁／逐表由使用者宣告、
 * 系統不做減免適用性／核准判斷（見 Y 批 builder 註解）。
 * Z 批逐卡核對租減 Ver114.1 第 A14 頁起：52 卡 897 欄
 * （AW1 兩卡 8／8 欄、AW2 17 欄、AW3 兩卡 9／11 欄、AW4
 * 12 欄、AW5 13 欄、AW6 11 欄、AF1 37 欄、AF2 10 欄、
 * AF3 29 欄、AF4 45 欄、AF5 17 欄、AF6 16 欄、AF7 39 欄、
 * AFA 8 欄、AF8 32 欄、AFB 8 欄、AF9 33 欄、AG1 19 欄、
 * AH1 11 欄、AH2 22 欄、AO1 三卡 13／29／27 欄、AO2
 * 12 欄、AO3 兩卡 9／51 欄、AO4 13 欄、AU1 20 欄、AQ1
 * 8 欄、AQ2 18 欄、AR1 8 欄、AR2 21 欄、AS1 21 欄、AS2
 * 14 欄、AS3 10 欄、AS4 13 欄、AS5 13 欄、AS6 12 欄、
 * AS97 17 欄、ASA8 14 欄、AT1 44 欄、AT3 10 欄、AT4
 * 9 欄、AV1 兩卡 10／16 欄、AX1 13 欄、AX2 8 欄、AY1
 * 10 欄、AY2 9 欄、AY3 10 欄）。官方不一致處語意解讀
 * 揭露：目錄表號 AS7／AS8 與卡片固定值 AS97／ASA8 不一致，
 * 以卡片固定值為準（ASA8 四字元與 V(3) 長度不一致，表號欄
 * 放寬至四字元）；AO1／AO3／AV1 同表號多卡以流水號區分
 * （AV1 01 卡流水號固定 0000）；已刪除欄位殘列（無序號，
 * 如 AW1／AW3／AW5「減：政府補助款」）不產出；A26、A31
 * 頁目錄無此頁次。Z 批全手動補充、逐頁宣告（21 鍵），
 * 系統不做減免適用性／核准判斷（見 Z 批 builder 註解）。</p>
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
            + "與《114 年度營利事業所得稅電子結算申報（租稅減免部分）"
            + "檔案格式》"
            + "Ver114.1（115 年 2 月 3 日）及《單獨頁次另採媒申檔案"
            + "格式》Ver114.00（114 年 10–11 月）；目前含基本資料（001）、"
            + "損益及稅額計算表（010）、所得基本稅額申報表（020）、"
            + "資產負債表（030）、營業成本明細表"
            + "（040）、其他費用（05A）、製造費用（05B）、研究發展費（05C）、"
            + "有列支限額之項目標準計算表（060）、扣繳調節表一／表二"
            + "（09A／09B）、外籍專業人士費用明細（09C）、關係人揭露檢核"
            + "（09D）、投資人明細及分配盈餘表（130）、盈餘分配表或"
            + "盈虧撥補表（151）、未分配盈餘申報書（160）、直接劃撥退稅"
            + "同意書（05D）、關係人負債及業主權益明細表（B10）、關係人"
            + "基本資料及結構圖（B20）、關係人明細表（B30）、關係人交易"
            + "彙總表（B40）、關係人交易明細表（B50／B51）、跨國企業集團"
            + "揭露（B60／B61）、受控外國企業所得明細表（B70–B73）、"
            + "房地合一明細表（C10／C11／C12／C20）、財產目錄（110）、"
            + "股東股份轉讓通報表（120），以及租稅減免前段第 A1–A13 頁"
            + "（都更投資抵減 A11／A12、廢止前促產通報 A20、各年度"
            + "投資抵減 A31／A33、合併分割收購抵減及虧損扣抵"
            + "A41／A42／A43／A44／A61／A62／A64、讓與分割免稅"
            + "AP1／AP2／AP3／AP4／AP5／AP6／AP7／AP8／AP9、"
            + "減免稅額通報單 A81／A82／A84／A85／A91／A92／A93／"
            + "A94／AA1／AA2／AA3、"
            + "觀光投資抵減 AB1、縮短耐用年數 AC1、設備技術投資抵減"
            + "AD1／AD2），以及租稅減免後段第 A14 頁起全部頁次"
            + "（產創 10-1 AW1／AW2、生技醫藥設備 AW3／AW4、"
            + "先進製程 AW5／AW6、研發人才培訓 AF1／AF2／AF3、"
            + "生技研發人才培訓 AF4／AF5／AF6、產創研發 AF7／AFA、"
            + "中小研發 AF8／AFB、前瞻研發 AF9、股東投資抵減 AG1、"
            + "特定地區投資抵減 AH1／AH2、增僱員工 AO1／AO2、"
            + "員工加薪 AO3／AO4、緩課 AU1、技術作價緩課 AQ1／AQ2、"
            + "技術作價認股權 AR1／AR2、新投資免稅 AS1／AS2／AS3／"
            + "AS4／AS5／AS6／AS97／ASA8、自由貿易港區 AT1／AT3／AT4、"
            + "有限合夥創投 AV1、未分配盈餘實質投資 AX1／AX2、"
            + "捐贈後備軍人加成 AY1／AY2／AY3），租稅減免全表完成；"
            + "另採媒申七頁（第 9 頁投資人明細、租減 A13 設備技術抵減、"
            + "A18-1 員工加薪、A19 股票緩課、A20 技術作價緩課、A30 "
            + "未分配盈餘實質投資、第 C4 頁股東股份轉讓）宣告另採時，"
            + "主檔僅留 A000 宣告卡、明細另產獨立檔（.K01／.X01／"
            + ".G01／.B01／.C01／.E01／.A01），本稅＋租稅減免＋另採"
            + "媒申全表完成；機關團體、清算、"
            + "國別報告書不在範圍。仍非申報本身，官方審核程式檢核與遞送"
            + "不在本系統範圍，僅供內部試算（INTERNAL_ESTIMATE_ONLY），"
            + "不宣稱可直接申報。";

    /** 已實作表號序（官方目錄順序；V–AA 批逐表加入）。 */
    static final List<String> TABLE_ORDER = List.of(
            "001", "010", "020", "030", "040", "05A", "05B", "05C", "060",
            "09A", "09B", "09C", "09D", "130", "151", "160", "05D",
            "B10", "B20", "B30", "B40", "B50", "B51", "B60", "B61",
            "B70", "B71", "B72", "B73", "C10", "C11", "C12", "C20",
            "110", "120",
            // Y 批租稅減免前段（本稅之後、租減目錄序；推定口徑）
            "A11", "A12", "A20", "A31", "A33",
            "A41", "A42", "A43", "A44", "A61", "A62", "A64",
            "AP1", "AP2", "AP3", "AP4", "AP5", "AP6", "AP7", "AP8", "AP9",
            "A81", "A82", "A84", "A85", "A91", "A92", "A93", "A94",
            "AA1", "AA2", "AA3", "AB1", "AC1", "AD1", "AD2",
            // Z 批租稅減免後段 A14 起（租減目錄序）
            "AW1", "AW2", "AW3", "AW4", "AW5", "AW6",
            "AF1", "AF2", "AF3", "AF4", "AF5", "AF6", "AF7", "AFA",
            "AF8", "AFB", "AF9", "AG1", "AH1", "AH2",
            "AO1", "AO2", "AO3", "AO4", "AU1", "AQ1", "AQ2",
            "AR1", "AR2", "AS1", "AS2", "AS3", "AS4", "AS5", "AS6",
            "AS97", "ASA8", "AT1", "AT3", "AT4", "AV1",
            "AX1", "AX2", "AY1", "AY2", "AY3");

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

    /** 另採媒申獨立檔一檔（AA 批；檔名為統編＋官方副檔名）。 */
    public record SeparateFile(String content, String fileName, int recordCount,
                               String label) {}

    /**
     * 多檔匯出結果（AA 批）：主檔 .001＋另採媒申獨立檔（0–7 檔）。
     * 另採頁宣告另採時主檔僅留 A000 宣告卡，明細在此列出之
     * 獨立檔；無另採頁時 separateFiles 為空。
     */
    public record MultiExportResult(ExportResult main,
                                    List<SeparateFile> separateFiles) {
        public MultiExportResult {
            separateFiles = List.copyOf(separateFiles);
        }
    }

    /** 另採頁組裝中間結果（卡別序供引擎組裝順序檢核）。 */
    private record SeparatePage(String extension, String label,
                                List<String> cardOrder,
                                List<MediaRecord> records) {}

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
            "股東每股淨值", "股東已發行股數",
            // X 批宣告鍵（是否須填由使用者宣告，不判斷門檻）
            "表三填寫", "關係人明細填寫", "關係人彙總填寫",
            "關係人交易明細填寫", "跨國揭露填寫", "房地44填寫", "房地245填寫",
            // Y 批租減宣告鍵（逐頁／逐表，必填 Y/N，不判斷適用性）
            "租減A1填寫", "租減A20填寫", "租減A3填寫", "租減A4填寫",
            "租減A7填寫", "租減A81填寫", "租減A82填寫", "租減A84填寫",
            "租減A85填寫", "租減A91填寫", "租減A92填寫", "租減A93填寫",
            "租減A94填寫", "租減AA1填寫", "租減AA2填寫", "租減AA3填寫",
            "租減AB1填寫", "租減AC1填寫", "租減AD填寫",
            // Z 批租減後段宣告鍵（逐頁，必填 Y/N；A20 頁與 Y 批
            // 通報單租減A20填寫區分，作租減A20頁填寫）
            "租減A14填寫", "租減A141填寫", "租減A142填寫",
            "租減A15填寫", "租減A151填寫", "租減A152填寫",
            "租減A153填寫", "租減A154填寫", "租減A16填寫",
            "租減A17填寫", "租減A18填寫", "租減A181填寫",
            "租減A19填寫", "租減A20頁填寫", "租減A21填寫",
            "租減A22填寫", "租減A27填寫", "租減A28填寫",
            "租減A29填寫", "租減A30填寫", "租減A32填寫",
            // AA 批媒體遞送單（另採檔 01 卡，官方允許免填；
            // 填遞送機關代號才產出，縣市別共用 001 補充鍵）
            "遞送機關代號", "遞送資料區分", "遞送媒體外標籤",
            "遞送組室", "遞送姓名", "遞送資訊室操作人",
            "遞送電話", "遞送地址", "遞送傳真");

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
            "基本稅額其他.", "表一.", "表二.", "投資人資本.",
            // X 批序號鍵（<前綴>.<官方序號>）
            "表四.", "關係人負債.", "關係人基本.", "關係人彙總調整.",
            "交易表頭.", "集團主檔.", "國別揭露.", "CFC合計.", "房地合計.");

    /**
     * 補充鍵是否已知（固定鍵、前綴鍵、人工明細 財產／投資人／轉讓
     * {@code <序號>.<欄>}）。
     */
    private static boolean isKnownKey(String key) {
        return FIXED_KEYS.contains(key)
                || KEY_PREFIXES.stream().anyMatch(key::startsWith)
                || key.matches("(財產|投資人|轉讓)\\d+\\..+")
                || key.matches("(外籍|關係人負債明細|關係人基本細項|一次性調整"
                        + "|關係人|關係人彙總|關係人交易|集團成員|國別成員"
                        + "|CFC|CFC虧損|CFC獲配|CFC收益|房地44|房地表五"
                        + "|房地245)\\d+\\..+")
                // Y 批租減序號鍵（明細 租減<表號>明細<序>.<官方序號>；
                // 單筆 租減<表號>.<官方序號>；AB1 兩卡 租減AB1卡1/卡2.）
                || key.matches("租減(A11|A20|A31|A41|A42|A61|A62|A64"
                        + "|AP1|AP3|AP5|AP6|AP7|AP8|AP9|A81|A82|A84|A85"
                        + "|A91|A92|A93|A94|AA1|AA2|AA3|AC1|AD1|AD2)"
                        + "明細\\d+\\..+")
                || key.matches("租減(A12|A33|A43|A44|AP2|AP4)\\..+")
                || key.matches("租減AB1卡[12]\\..+")
                // Z 批租減後段序號鍵（租減<表號>卡<卡序>[明細<序>].<序號>）
                || key.matches("租減(AW[1-6]|AF[1-9]|AFA|AFB|AG1|AH[12]"
                        + "|AO[1-4]|AU1|AQ[12]|AR[12]|AS[1-6]|AS97|ASA8"
                        + "|AT[134]|AV1|AX[12]|AY[1-3])卡\\d+(明細\\d+)?\\..+");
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

    /**
     * 單檔匯出（主檔 .001）：含另採媒申獨立檔時拒絕，避免明細
     * 靜默遺失，請改用 {@link #exportOfficialMulti}。
     */
    public ExportResult exportOfficial(BookData book, SupplementalInput supp) {
        MultiExportResult multi = exportOfficialMulti(book, supp);
        if (!multi.separateFiles().isEmpty()) {
            throw new BusinessException("本次匯出含另採媒申獨立檔（"
                    + multi.separateFiles().stream()
                            .map(SeparateFile::fileName)
                            .collect(java.util.stream.Collectors.joining("、"))
                    + "），單檔匯出將遺失另採明細，拒絕匯出；"
                    + "請改用多檔匯出（選目錄一次寫入）");
        }
        return multi.main();
    }

    /**
     * 多檔匯出（AA 批）：主檔 .001＋另採媒申獨立檔。另採七頁
     * （第 9 頁、租減 A13／A18-1／A19／A20／A30、第 C4 頁）
     * 宣告另採時主檔僅留 A000 宣告卡、明細產出獨立檔；
     * 媒體遞送單填 {@code 遞送機關代號} 才產出（官方允許免填）。
     */
    public MultiExportResult exportOfficialMulti(BookData book,
                                                 SupplementalInput supp) {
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
        // W 批 09A／09B＋X 批 09C／09D（060 之後、130 之前）
        records.addAll(buildWithholdingReconciliation(s, gui, income));
        records.addAll(buildForeignAndDisclosure(s, gui));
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
        List<SeparatePage> separatePages = new ArrayList<>();
        // W 批 130（151 之前；分配與 151 無官方等式，見 builder 註解）
        InvestorsResult investors = buildInvestors(s, gui, orgType, rocYear);
        records.addAll(investors.records());
        if (investors.separatePage() != null) {
            separatePages.add(investors.separatePage());
        }
        records.addAll(earningsRecords);
        records.addAll(undistributedRecords);
        // W 批 05D（160 之後；0 至 1 筆）
        records.addAll(buildRefundConsent(s, gui, income));
        // X 批 B1–B7／C1（05D 之後、110 之前；全手動宣告制）
        records.addAll(buildRelatedParty(s, gui));
        records.addAll(buildMultinationalAndCfc(s, gui, rocYear));
        records.addAll(buildRealEstate(s, gui));
        records.addAll(buildPropertyCatalogue(book, s, gui, rocYear,
                balance.propertyMethod()));
        // W 批 120（110 之後；是否需填 C4 與 130 01 卡序號 16 一致）
        ShareTransferResult shareTransfer = buildShareTransfer(
                s, gui, balance, investors.needC4(), rocYear);
        records.addAll(shareTransfer.records());
        if (shareTransfer.separatePage() != null) {
            separatePages.add(shareTransfer.separatePage());
        }
        // Y 批租稅減免前段 A1–A13（本稅表之後同一 .001 檔，推定序）
        ReliefResult relief = buildTaxRelief(s, gui, rocYear, income,
                earningsExempt);
        records.addAll(relief.records());
        separatePages.addAll(relief.separatePages());

        String content = CitMediaFormatEngine.assembleFile(records, TABLE_ORDER);
        ExportResult main = new ExportResult(content, fileName, records.size(),
                yuan(book.bookNetIncomeMinor(), "帳面淨利"),
                income.taxableYuan(), income.taxYuan(), balance.totalYuan());
        List<SeparateFile> separateFiles = buildSeparateFiles(
                book, s, gui, separatePages);
        return new MultiExportResult(main, separateFiles);
    }

    public void exportOfficialToFile(BookData book, SupplementalInput supp, Path target)
            throws IOException {
        ExportResult result = exportOfficial(book, supp);
        Files.write(target, CitMediaFormatEngine.toBytes(result.content()));
    }

    /**
     * 多檔一次寫入目錄（AA 批設計預設）：主檔與各另採檔以官方
     * 檔名（統編＋副檔名）寫入同一目錄，回傳寫入路徑清單。
     * 目錄不存在或非目錄拒絕；同名檔案覆寫（比照單檔存檔）。
     */
    public List<Path> exportOfficialMultiToDirectory(BookData book,
                                                     SupplementalInput supp,
                                                     Path directory)
            throws IOException {
        MultiExportResult result = exportOfficialMulti(book, supp);
        return writeMultiToDirectory(result, directory);
    }

    /** 已組裝多檔結果寫入目錄（UI 先驗證組裝、再選目錄時用）。 */
    public List<Path> writeMultiToDirectory(MultiExportResult result,
                                            Path directory) throws IOException {
        if (directory == null || !Files.isDirectory(directory)) {
            throw new BusinessException("匯出目錄不存在或非目錄，拒絕寫入");
        }
        List<Path> written = new ArrayList<>();
        Path mainTarget = directory.resolve(result.main().fileName());
        Files.write(mainTarget,
                CitMediaFormatEngine.toBytes(result.main().content()));
        written.add(mainTarget);
        for (SeparateFile file : result.separateFiles()) {
            Path target = directory.resolve(file.fileName());
            Files.write(target, CitMediaFormatEngine.toBytes(file.content()));
            written.add(target);
        }
        return List.copyOf(written);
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
                (a, b) -> CitMediaFormatEngine.serialSortKey("060", a)
                        .compareTo(CitMediaFormatEngine.serialSortKey("060", b)));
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
    // W 批：09A／09B 扣繳調節（第 8 頁表一／表二；09C／09D 見 X 批）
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
    // X 批：09C／09D、B 系列、C1 房地合一（全手動補充、宣告制）
    // ------------------------------------------------------------------

    /**
     * X 批共用口徑：帳上無關係人／跨國／CFC／房地交易資料來源，
     * 幾乎全欄人工補充，鍵為 {@code <前綴>.<官方序號>}（明細為
     * {@code <前綴><序號>.<官方序號>}），序號對照 Ver114.1 格式
     * 文件各卡欄項序號。是否須填各表由使用者宣告（表三填寫／
     * 關係人明細填寫／關係人彙總填寫／關係人交易明細填寫／
     * 跨國揭露填寫／房地44填寫／房地245填寫，及 09D 表四序號
     * 15／16／18），系統<b>不做門檻／適用性判斷</b>；宣告與
     * 明細鍵矛盾、缺官方必填欄、非整元金額、合計／衍生欄人工
     * 輸入，整份拒絕。X 批人工金額必填欄未填不視為 0（與 W 批
     * 未填視為 0 口徑不同，因本批為逐卡宣告填寫，缺欄即缺
     * 必填）。關係人名稱／稅務識別碼、外籍人士姓名／統一證號、
     * 房地坐落等識別資料僅匯出時輸入，不存 DB、不寫 log，錯誤
     * 訊息只指表號／序號／欄名／補充鍵，不回顯其值。官方未明定
     * 之勾稽一律標推定口徑，不冒充官方審核條件。
     */

    /** 人工卡欄位規格解析：{@code 序號,欄名,型態,長度[.小數位],必填Y/N[可負V][+允許值...]}，以 {@code ;} 分隔。 */
    private static List<FieldDef> parseSpec(String spec) {
        List<FieldDef> fields = new ArrayList<>();
        for (String entry : spec.split(";")) {
            if (entry.isBlank()) {
                continue;
            }
            String[] p = entry.split(",", -1);
            int seq = Integer.parseInt(p[0]);
            CitMediaFormatEngine.FieldType type =
                    CitMediaFormatEngine.FieldType.valueOf(p[2]);
            int length = Integer.parseInt(p[3].split("\\.")[0]);
            int scale = p[3].contains(".")
                    ? Integer.parseInt(p[3].split("\\.")[1]) : 0;
            String req = p[4];
            boolean required = req.startsWith("Y");
            boolean negative = req.length() > 1 && req.charAt(1) == 'V';
            Set<String> allowed = null;
            int plus = req.indexOf('+');
            if (plus >= 0) {
                allowed = Set.of(req.substring(plus + 1).split("\\+"));
            }
            fields.add(new FieldDef(seq, p[1], type, length, scale,
                    required, negative, null, allowed));
        }
        return fields;
    }

    /** 人工卡欄位定義（序號 1–3 統編／表號／流水號自動帶入）。 */
    private static List<FieldDef> manualCardFields(String table, String serial,
                                                   boolean fixedSerial,
                                                   List<FieldDef> body) {
        List<FieldDef> fields = new ArrayList<>(List.of(
                FieldDef.v(1, "營利事業統一編號", 8, true),
                // ASA8 表號四字元與官方 V(3) 不一致，長度放寬（Z 批揭露）
                FieldDef.v(2, "表號", Math.max(3, table.length()), true)
                        .fixed(table),
                fixedSerial
                        ? FieldDef.v(3, "流水號", 4, true).fixed(serial)
                        : FieldDef.v(3, "流水號", 4, true)));
        fields.addAll(body);
        return fields;
    }

    private static List<FieldDef> manualCardFields(String table, String serial,
                                                   boolean fixedSerial, String spec) {
        return manualCardFields(table, serial, fixedSerial, parseSpec(spec));
    }

    /** 與本營利事業之關係 25 種勾選欄（B10 序號 9–33／B30 序號 17–41，官方共 25 種可複選）。 */
    private static List<FieldDef> relationFields(int startSeq) {
        String[] labels = {"1a", "1b", "2", "3a", "3b", "4", "5", "6", "7a", "7b",
                "8", "9", "10", "11", "12", "13", "14a", "14b", "15", "16", "17",
                "18", "19", "20", "21"};
        List<FieldDef> fields = new ArrayList<>();
        for (int i = 0; i < labels.length; i++) {
            fields.add(FieldDef.v(startSeq + i, "與本營利事業之關係" + labels[i],
                    1, true).allowed("Y", "N"));
        }
        return fields;
    }

    @SafeVarargs
    private static List<FieldDef> concatFields(List<FieldDef>... parts) {
        List<FieldDef> fields = new ArrayList<>();
        for (List<FieldDef> part : parts) {
            fields.addAll(part);
        }
        return fields;
    }

    /**
     * 人工卡組裝：補充鍵 {@code <prefix><官方序號>}；序號 1–3 自動
     * 帶入、derived 衍生欄人工輸入拒絕、未知序號拒絕、必填缺欄
     * 拒絕（optionalSeqs 為條件免填、requiredSeqs 為條件必填，
     * 依據見各 builder 註解）。金額 N 型整數欄須整元並正規化。
     */
    private static MediaRecord manualRecord(Map<String, String> s, String gui,
                                            String table, String serial,
                                            String prefix, List<FieldDef> fields,
                                            Map<Integer, String> derived,
                                            Set<Integer> optionalSeqs,
                                            Set<Integer> requiredSeqs) {
        return manualRecord(s, gui, table, serial, prefix, fields, derived,
                optionalSeqs, requiredSeqs, Set.of());
    }

    /**
     * 同上，preserveSeqs 為 N 型編號欄（Y 批次數別／項號，官方
     * 備註自「01」編起）：保留人工輸入之前導零並驗兩位數字，
     * 不經整數正規化（金額欄仍整元正規化）。
     */
    /** 已組裝紀錄連同欄位定義與值（AA 批另採轉換層用）。 */
    private record AssembledRecord(List<FieldDef> fields, List<String> values,
                                   MediaRecord record) {}

    private static MediaRecord manualRecord(Map<String, String> s, String gui,
                                            String table, String serial,
                                            String prefix, List<FieldDef> fields,
                                            Map<Integer, String> derived,
                                            Set<Integer> optionalSeqs,
                                            Set<Integer> requiredSeqs,
                                            Set<Integer> preserveSeqs) {
        return manualRecordAssembled(s, gui, table, serial, prefix, fields,
                derived, optionalSeqs, requiredSeqs, preserveSeqs).record();
    }

    private static AssembledRecord manualRecordAssembled(
            Map<String, String> s, String gui,
            String table, String serial,
            String prefix, List<FieldDef> fields,
            Map<Integer, String> derived,
            Set<Integer> optionalSeqs,
            Set<Integer> requiredSeqs,
            Set<Integer> preserveSeqs) {
        Set<Integer> seqs = new java.util.HashSet<>();
        for (FieldDef field : fields) {
            seqs.add(field.seq());
        }
        for (String key : s.keySet()) {
            if (!key.startsWith(prefix)) {
                continue;
            }
            String suffix = key.substring(prefix.length());
            if (!suffix.matches("\\d+")) {
                throw new BusinessException("補充輸入「" + key
                        + "」序號格式錯誤（須為 " + prefix + "<官方序號>）");
            }
            int seq = Integer.parseInt(suffix);
            if (seq <= 3 || !seqs.contains(seq)) {
                throw new BusinessException("補充輸入「" + key + "」序號不在表號 "
                        + table + " 官方欄位內（序號 1–3 自動帶入）");
            }
            if (derived.containsKey(seq)) {
                throw new BusinessException("補充輸入「" + key + "」為表號 " + table
                        + " 合計／衍生欄，依公式重算，不得人工覆寫");
            }
        }
        List<String> values = new ArrayList<>();
        for (FieldDef field : fields) {
            int seq = field.seq();
            if (seq == 1) {
                values.add(gui);
                continue;
            }
            if (seq == 2) {
                values.add(table);
                continue;
            }
            if (seq == 3) {
                values.add(serial);
                continue;
            }
            if (derived.containsKey(seq)) {
                values.add(derived.get(seq));
                continue;
            }
            String key = prefix + seq;
            String value = optional(s, key);
            boolean required = requiredSeqs.contains(seq)
                    || (field.required() && !optionalSeqs.contains(seq));
            if (value.isBlank()) {
                if (required) {
                    throw new BusinessException("補充輸入缺少「" + key + "」（表號 "
                            + table + " 序號 " + seq + "「" + field.name()
                            + "」必要欄位）");
                }
                values.add("");
                continue;
            }
            if (field.type() == CitMediaFormatEngine.FieldType.N) {
                if (preserveSeqs.contains(seq)) {
                    if (!value.matches("\\d{" + field.length() + "}")
                            || Integer.parseInt(value) < 1) {
                        throw new BusinessException("補充輸入「" + key
                                + "」須為 " + field.length()
                                + " 位數字編號（自 01 編起）");
                    }
                } else if (field.scale() == 0) {
                    value = String.valueOf(parseYuan(key, value));
                } else if (!value.matches("-?\\d+(\\.\\d+)?")) {
                    throw new BusinessException("補充輸入「" + key
                            + "」須為數字（可含小數）");
                }
            }
            values.add(value);
        }
        // 條件免填欄以 optional 變體送引擎（官方必填欄免填依據
        // 見各 builder 註解）；條件必填已由上方缺欄檢核強制。
        List<FieldDef> effectiveFields = fields.stream()
                .map(field -> optionalSeqs.contains(field.seq())
                        ? field.optional() : field)
                .toList();
        return new AssembledRecord(effectiveFields, List.copyOf(values),
                CitMediaFormatEngine.buildRecord(
                        new CardDef(table, serial, effectiveFields), values));
    }

    private static MediaRecord manualRecord(Map<String, String> s, String gui,
                                            String table, String serial,
                                            String prefix, List<FieldDef> fields) {
        return manualRecord(s, gui, table, serial, prefix, fields,
                Map.of(), Set.of(), Set.of());
    }

    /** 宣告鍵（必填 Y／N；是否須填由使用者宣告，系統不判斷門檻）。 */
    private static boolean declaration(Map<String, String> s, String key) {
        String value = required(s, key);
        if (!Set.of("Y", "N").contains(value)) {
            throw new BusinessException("補充輸入「" + key
                    + "」須為 Y（應填）或 N（免填）");
        }
        return "Y".equals(value);
    }

    /**
     * 三態宣告鍵（AA 批，僅另採七頁中之租減五頁）：Y 主檔內含、
     * S 另採媒申（主檔留 A000 宣告卡、明細產出獨立檔）、N 免填。
     * 其餘頁次宣告鍵維持 Y／N，填 S 由 {@link #declaration} 拒絕。
     */
    private static char declaration3(Map<String, String> s, String key) {
        String value = required(s, key);
        if (!Set.of("Y", "S", "N").contains(value)) {
            throw new BusinessException("補充輸入「" + key
                    + "」須為 Y（主檔內含）、S（另採媒申）或 N（免填）");
        }
        return value.charAt(0);
    }

    // ------------------------------------------------------------------
    // AA 批：另採媒申獨立檔轉換層（七檔逐卡核對 Ver114.00，共 359 欄）
    // ------------------------------------------------------------------

    /**
     * 另採轉換：主檔格式紀錄（序號 1 統編、2 表號、3 流水號
     * V(4)、4 起本體）轉為另採檔格式（1 統編、2 流水號 V(7)、
     * A13／A20 序號 3 資料別、本體序號前移 1 或對齊）。系統性
     * 差異依 AA 漂移查證逐卡核對：刪表號欄、流水號改 7 碼、
     * 第一張資料卡末尾加年度欄 D(3)（由課稅年度衍生民國年度，
     * 不寫死 114）、第 9 頁／C4 刪「另採媒體或網路申報」末欄、
     * 三處必填差異以 requiredOverrides 表達（130 是否需填 C4
     * 另採必要 N、C4 每股面額另採必要 Y；C4 其他原因條件必填
     * 已由 builder 檢核）。本體欄名／型態／長度／可負標記與
     * 主檔逐欄相同，共用既有定義不重寫。
     *
     * @param cardLabel      卡別標籤（組裝順序檢核與錯誤訊息用）
     * @param serial7        另採流水號（7 碼，依各頁官方起始值）
     * @param dataType       資料別固定值（A13／A20 為 1／2，其餘 null）
     * @param yearFieldName  年度欄名（第一張資料卡才非 null）
     * @param dropLastField  刪本體末欄（第 9 頁／C4 另採方式欄）
     * @param requiredOverrides 主檔序號→另採必填與否
     */
    private static MediaRecord toSeparateRecord(
            String cardLabel, AssembledRecord assembled, String serial7,
            String dataType, String yearFieldName, int rocYear,
            boolean dropLastField, Map<Integer, Boolean> requiredOverrides) {
        List<FieldDef> mainFields = assembled.fields();
        List<String> mainValues = assembled.values();
        List<FieldDef> fields = new ArrayList<>();
        List<String> values = new ArrayList<>();
        fields.add(FieldDef.v(1, "營利事業統一編號", 8, true));
        values.add(mainValues.get(0));
        fields.add(FieldDef.v(2, "流水號", 7, true).fixed(serial7));
        values.add(serial7);
        int seqShift = 1;
        if (dataType != null) {
            fields.add(FieldDef.v(3, "資料別", 1, true).fixed(dataType));
            values.add(dataType);
            seqShift = 0;
        }
        int bodyEnd = mainFields.size() - (dropLastField ? 1 : 0);
        for (int i = 3; i < bodyEnd; i++) {
            FieldDef f = mainFields.get(i);
            boolean required = requiredOverrides.getOrDefault(f.seq(),
                    f.required());
            fields.add(new FieldDef(f.seq() - seqShift, f.name(), f.type(),
                    f.length(), f.scale(), required, f.allowNegative(),
                    f.fixedValue(), f.allowedValues()));
            values.add(mainValues.get(i));
        }
        if (yearFieldName != null) {
            int yearSeq = fields.get(fields.size() - 1).seq() + 1;
            fields.add(FieldDef.d(yearSeq, yearFieldName, 3, true));
            values.add(String.format("%03d", rocYear));
        }
        return CitMediaFormatEngine.buildRecord(
                new CardDef(cardLabel, serial7, fields), values);
    }

    /**
     * 主檔 A000 宣告卡：官方 PS 明定本表單獨另採媒申者只需
     * 統編／表號／流水號，其餘欄位空白（AD1／AO3／AU1／AQ1／
     * AX1 皆同）。bodyFields 為該卡主檔本體定義（序號 4 起）。
     */
    private static MediaRecord declarationCard(String table,
                                               List<FieldDef> bodyFields,
                                               String gui) {
        List<FieldDef> fields = new ArrayList<>(List.of(
                FieldDef.v(1, "營利事業統一編號", 8, true),
                FieldDef.v(2, "表號", 3, true).fixed(table),
                FieldDef.v(3, "流水號", 4, true).fixed("A000")));
        List<String> values = new ArrayList<>(List.of(gui, table, "A000"));
        for (FieldDef f : bodyFields) {
            fields.add(f.optional());
            values.add("");
        }
        return CitMediaFormatEngine.buildRecord(
                new CardDef(table, "A000", fields), values);
    }

    /** 媒體遞送單補充鍵（AA 批；機關代號為產出觸發鍵）。 */
    private static final List<String> DELIVERY_KEYS = List.of(
            "遞送機關代號", "遞送資料區分", "遞送媒體外標籤",
            "遞送組室", "遞送姓名", "遞送資訊室操作人",
            "遞送電話", "遞送地址", "遞送傳真");

    /**
     * 另採獨立檔組裝（AA 批）：各頁明細紀錄前視需要加媒體
     * 遞送單 01 卡（13 欄，七檔相同，流水號固定 A000000；
     * 官方附註「若無自動帶入媒體遞送單需要可免填此紀錄」，
     * 設計預設為填 {@code 遞送機關代號} 才產出、未填不產出；
     * 縣市代號共用 001 補充鍵 {@code 縣市別}、名稱／統編自動
     * 帶，其餘人工補充不存 DB／log、錯誤不回顯）。遞送鍵
     * 部分填寫（缺機關代號）或無另採檔卻填遞送鍵，矛盾拒絕。
     * 組裝順序以卡別序檢核（遞送單在檔頭、A30 卡序對調）。
     */
    private List<SeparateFile> buildSeparateFiles(BookData book,
                                                  Map<String, String> s,
                                                  String gui,
                                                  List<SeparatePage> pages) {
        boolean anyDeliveryKey = DELIVERY_KEYS.stream().anyMatch(key ->
                s.get(key) != null && !s.get(key).isBlank());
        boolean produceDelivery = s.get("遞送機關代號") != null
                && !s.get("遞送機關代號").isBlank();
        if (anyDeliveryKey && !produceDelivery) {
            throw new BusinessException("媒體遞送單補充鍵已填寫但缺「遞送機關代號」"
                    + "（遞送單產出觸發鍵），拒絕匯出");
        }
        if (anyDeliveryKey && pages.isEmpty()) {
            throw new BusinessException("媒體遞送單補充鍵已填寫，但本次匯出無另採媒申"
                    + "獨立檔可附遞送單，拒絕匯出");
        }
        List<SeparateFile> files = new ArrayList<>();
        for (SeparatePage page : pages) {
            List<MediaRecord> records = new ArrayList<>();
            List<String> order = new ArrayList<>();
            if (produceDelivery) {
                records.add(buildDeliveryRecord(book, s, gui));
                order.add("遞送單");
            }
            records.addAll(page.records());
            order.addAll(page.cardOrder());
            String content = CitMediaFormatEngine.assembleFile(records, order);
            files.add(new SeparateFile(content,
                    CitMediaFormatEngine.fileName(gui, page.extension()),
                    records.size(), page.label()));
        }
        return files;
    }

    /** 媒體遞送單 01 卡（13 欄，七檔逐欄相同，Ver114.00）。 */
    private MediaRecord buildDeliveryRecord(BookData book,
                                            Map<String, String> s, String gui) {
        List<FieldDef> fields = List.of(
                FieldDef.v(1, "營利事業統一編號", 8, true),
                FieldDef.v(2, "流水號", 7, true).fixed("A000000"),
                FieldDef.nv(3, "營利事業名稱", 30, false),
                FieldDef.v(4, "縣市代號", 1, true),
                FieldDef.v(5, "機關代號", 2, true),
                FieldDef.v(6, "資料區分", 1, false).allowed("1", "2"),
                FieldDef.v(7, "媒體外標籤", 1, false).allowed("1", "2"),
                FieldDef.nv(8, "組室", 30, false),
                FieldDef.nv(9, "姓名", 30, false),
                FieldDef.nv(10, "資訊室操作人", 30, false),
                FieldDef.v(11, "電話", 20, false),
                FieldDef.nv(12, "地址", 50, false),
                FieldDef.v(13, "傳真電話", 20, false));
        return CitMediaFormatEngine.buildRecord(
                new CardDef("遞送單", "A000000", fields),
                List.of(gui, "A000000", book.companyName().trim(),
                        required(s, "縣市別"), required(s, "遞送機關代號"),
                        optional(s, "遞送資料區分"), optional(s, "遞送媒體外標籤"),
                        optional(s, "遞送組室"), optional(s, "遞送姓名"),
                        optional(s, "遞送資訊室操作人"), optional(s, "遞送電話"),
                        optional(s, "遞送地址"), optional(s, "遞送傳真")));
    }

    private static String seqValue(Map<String, String> s, String prefix, int seq) {
        return optional(s, prefix + seq);
    }

    private static void requireSeq(Map<String, String> s, String prefix, int seq,
                                   String label) {
        if (seqValue(s, prefix, seq).isBlank()) {
            throw new BusinessException("補充輸入缺少「" + prefix + seq + "」（"
                    + label + "）");
        }
    }

    private static void rejectSeq(Map<String, String> s, String prefix, int seq,
                                  String label) {
        if (!seqValue(s, prefix, seq).isBlank()) {
            throw new BusinessException("補充輸入「" + prefix + seq + "」與"
                    + label + "矛盾（此情形應免填），拒絕匯出");
        }
    }

    /** 宣告免填時明細鍵矛盾拒絕（訊息只指鍵名，不回顯值）。 */
    private static void rejectDetailKeys(Map<String, String> s, String regex,
                                         String label) {
        for (String key : s.keySet()) {
            if (key.matches(regex)) {
                throw new BusinessException(label + "，補充輸入「" + key
                        + "」與之矛盾，拒絕匯出");
            }
        }
    }

    private static void rejectPrefixKeys(Map<String, String> s, String prefix,
                                         String label) {
        for (String key : s.keySet()) {
            if (key.startsWith(prefix)) {
                throw new BusinessException(label + "，補充輸入「" + key
                        + "」與之矛盾，拒絕匯出");
            }
        }
    }

    /** 百分比欄上限檢核（推定口徑：比率 % 不得超過 100）。 */
    private static void checkPercent(Map<String, String> s, String prefix, int seq,
                                     String label) {
        String value = seqValue(s, prefix, seq);
        if (!value.isBlank() && !value.matches("-?\\d+(\\.\\d+)?")) {
            throw new BusinessException("補充輸入「" + prefix + seq
                    + "」須為數字（可含小數）");
        }
        if (!value.isBlank()
                && new BigDecimal(value).compareTo(new BigDecimal("100")) > 0) {
            throw new BusinessException(label + "序號 " + seq
                    + " 比率（%）超過 100（推定口徑），拒絕匯出");
        }
    }

    /**
     * 09C 表三外籍專業人士費用明細（16 欄多筆，官方目錄 0001–9999）
     * ＋09D 表四關係人揭露檢核（18 欄單筆，流水號固定 0001，
     * 恆產出）。09C 是否須填由 {@code 表三填寫} 宣告；09D 序號
     * 15（無關係人負債免填 B1）、16（無關係人及交易免填二／三）、
     * 18（低稅負關係企業持股達 50% 或控制）官方必填，為 B 系列
     * 宣告核心；其餘勾選官方可免填。外籍人士姓名／統一證號為
     * 個資，錯誤不回顯。
     */
    private List<MediaRecord> buildForeignAndDisclosure(Map<String, String> s,
                                                        String gui) {
        List<MediaRecord> records = new ArrayList<>();
        boolean fill09C = declaration(s, "表三填寫");
        if (!fill09C) {
            rejectDetailKeys(s, "外籍\\d+\\..+",
                    "表三外籍專業人士費用明細 09C 宣告免填（表三填寫=N）");
        } else {
            java.util.TreeSet<Integer> indexes = detailIndexes(s, "外籍");
            if (indexes.isEmpty()) {
                throw new BusinessException("表三外籍專業人士費用明細 09C 宣告應填"
                        + "（表三填寫=Y），須至少一筆明細（外籍1.4 等），拒絕匯出");
            }
            int order = 0;
            for (int index : indexes) {
                String serial = String.format("%04d", ++order);
                records.add(manualRecord(s, gui, "09C", serial, "外籍" + index + ".",
                        manualCardFields("09C", serial, false,
                                "4,外籍人士姓名,NV,40,Y;5,統一證號,V,10,Y;"
                                + "6,身分證號註記,V,1,Y+2+8;"
                                + "7,本人眷屬來回旅費,N,14,YV;8,返國渡假旅費,N,14,YV;"
                                + "9,搬家費,N,14,YV;10,水電瓦斯費,N,14,YV;"
                                + "11,清潔費,N,14,YV;12,電話費,N,14,YV;"
                                + "13,租金,N,14,YV;14,租賃物修繕費,N,14,YV;"
                                + "15,子女獎學金,N,14,YV;16,備註,NV,50,N")));
            }
        }
        records.add(manualRecord(s, gui, "09D", "0001", "表四.",
                manualCardFields("09D", "0001", true,
                        "4,一第1題銀行信用合作社等,V,1,N+Y+N;"
                        + "5,一第2題結算申報符合規定,V,1,N+Y+N;"
                        + "6,一2-1營業收入及非營業收入合計3千萬元以下,V,1,N+Y+N;"
                        + "7,一2-2利息支出及關係人利息支出4百萬元以下,V,1,N+Y+N;"
                        + "8,一2-2本年度列報利息支出合計數,N,14,N;"
                        + "9,一2-3未減除利息支出前課稅所得為負數,V,1,N+Y+N;"
                        + "10,二收入總額3千萬元以上且符合下列情形之一,V,1,N+Y+N;"
                        + "11,二第1題境外有關係人,V,1,N+Y+N;"
                        + "12,二第2題租稅優惠抵減合計超過50萬元,V,1,N+Y+N;"
                        + "13,二第3題扣除前10年虧損超過2百萬元,V,1,N+Y+N;"
                        + "14,二第4題收入總額3億元以上,V,1,N+Y+N;"
                        + "15,無直接或間接對關係人之負債免填一及B1頁,V,1,Y+Y+N;"
                        + "16,無關係人及關係人交易免填二三,V,1,Y+Y+N;"
                        + "17,三會計年度結算前一次性移轉訂價調整,V,1,N+Y+N;"
                        + "18,四低稅負關係企業持股合計達50%或具控制能力,V,1,Y+Y+N")));
        if ("Y".equals(seqValue(s, "表四.", 16))
                && "Y".equals(seqValue(s, "表四.", 18))) {
            throw new BusinessException("表四序號 16=Y（無關係人及關係人交易）"
                    + "與序號 18=Y（持有低稅負關係企業達 50% 或控制）矛盾"
                    + "（推定口徑），拒絕匯出");
        }
        return records;
    }

    /**
     * B1–B5 關係人／移轉訂價（B10 兩卡 17／48 欄、B20 三卡
     * 26／10／11 欄、B30 一卡 43 欄、B40 兩卡 27／5 欄、B50
     * 一卡 57 欄、B51 一卡 7 欄）。產出由 09D 序號 15／16 與
     * 使用者宣告決定：15=Y 免填 B10、15=N 產出 B10（01 卡＋
     * 02 卡至少一筆，推定口徑）；16=Y 免填 B20／B30／B40／
     * B50／B51 且三宣告須為 N、16=N 產出 B20（01 卡恆產出，
     * 02 卡依第 9 題、03 卡依表四序號 17）並依宣告產出 B30／
     * B40／B50＋B51。B20 條件必填依官方附註：表四第二點
     * （序號 10=Y）第 1–7 題須勾選、第 7 題（序號 19=Y）續填
     * 第 8／9 題、表四第三點（序號 17=Y）填第 10 題組及 03 卡、
     * 表四第四點（序號 18=Y）填第 2 題；第 10 題（序號 22=Y）
     * 續填 10-1–10-3。B30 關係人項號（序號 4）依明細序號自動
     * 帶入不得覆寫；B40 24 種交易類型（含合計）排列依官方
     * 備註代號推定（1:a/b/c/d、2–5:a/b、6:a–h、7:a/b、9:a/b），
     * 合計（9）金額依關係企業／以外分組加總衍生（推定口徑，
     * 格式文件未列公式）、人工輸入拒絕，02 卡調整所得額／稅額
     * 有鍵才產出（官方 0 至 1 筆）。B50 關係人項號須對應 B30
     * 明細序號或 YY／ZZ 加總彙列（官方附註；B30 未宣告時不
     * 驗證對應，推定口徑）；B50 金額合計與 B40 之勾稽格式文件
     * 未明定，不做等額勾稽（已知限制）。B51 序號 5 官方列必填
     * 與備註（序號 4=N 才填依據）不一致，以備註為準；序號 6=N
     * 須填未備妥理由（官方備註）。關係人名稱／稅務識別碼為
     * 識別資料，錯誤不回顯。
     */
    private List<MediaRecord> buildRelatedParty(Map<String, String> s, String gui) {
        List<MediaRecord> records = new ArrayList<>();
        boolean noDebt = "Y".equals(seqValue(s, "表四.", 15));
        boolean noRelated = "Y".equals(seqValue(s, "表四.", 16));
        boolean fillB30 = declaration(s, "關係人明細填寫");
        boolean fillB40 = declaration(s, "關係人彙總填寫");
        boolean fillB50 = declaration(s, "關係人交易明細填寫");
        // B1 關係人負債及業主權益明細表 B10
        if (noDebt) {
            rejectPrefixKeys(s, "關係人負債.",
                    "表四序號 15=Y（無關係人負債，免填 B1 頁）");
            rejectDetailKeys(s, "關係人負債明細\\d+\\..+",
                    "表四序號 15=Y（無關係人負債，免填 B1 頁）");
        } else {
            List<FieldDef> equity = new ArrayList<>(parseSpec(
                    "4,第1題關係人負債佔業主權益比率超過3比1,V,1,Y+Y+N"));
            String[] months = {"1月初", "1月底", "2月底", "3月底", "4月底", "5月底",
                    "6月底", "7月底", "8月底", "9月底", "10月底", "11月底", "12月底"};
            for (int i = 0; i < months.length; i++) {
                equity.add(FieldDef.n(5 + i, "每月平均業主權益" + months[i],
                        14, true, false));
            }
            records.add(manualRecord(s, gui, "B10", "0001", "關係人負債.",
                    manualCardFields("B10", "0001", true, equity)));
            java.util.TreeSet<Integer> indexes = detailIndexes(s, "關係人負債明細");
            if (indexes.isEmpty()) {
                throw new BusinessException("關係人負債明細表 B10 02 卡須至少一筆"
                        + "（表四序號 15=N 應填 B1 頁，推定口徑），拒絕匯出");
            }
            List<FieldDef> debtBody = concatFields(
                    parseSpec("4,關係人中文名稱,NV,30,Y;5,關係人英文名稱,V,200,Y;"
                            + "6,稅務識別碼或其他識別碼,V,30,Y;"
                            + "7,國家或地區,NV,30,Y;8,國家代碼,V,2,Y"),
                    relationFields(9));
            for (int i = 0; i < months.length; i++) {
                debtBody.add(FieldDef.n(34 + i, "每月平均之負債" + months[i],
                        14, true, false));
            }
            debtBody.addAll(parseSpec(
                    "47,本年度各關係人之利息支出,N,14,Y;"
                    + "48,免列入計算公式之關係人負債,N,14,Y"));
            int order = 1;
            for (int index : indexes) {
                String serial = String.format("%04d", ++order);
                records.add(manualRecord(s, gui, "B10", serial,
                        "關係人負債明細" + index + ".",
                        manualCardFields("B10", serial, false, debtBody)));
            }
        }
        if (noRelated) {
            if (fillB30 || fillB40 || fillB50) {
                throw new BusinessException("表四序號 16=Y（無關係人及關係人交易，"
                        + "免填二／三），關係人明細／彙總／交易明細宣告須為 N，"
                        + "拒絕匯出");
            }
            rejectPrefixKeys(s, "關係人基本.",
                    "表四序號 16=Y（無關係人及關係人交易）");
            rejectDetailKeys(s, "關係人基本細項\\d+\\..+",
                    "表四序號 16=Y（無關係人及關係人交易）");
            rejectDetailKeys(s, "一次性調整\\d+\\..+",
                    "表四序號 16=Y（無關係人及關係人交易）");
            rejectDetailKeys(s, "關係人\\d+\\..+",
                    "表四序號 16=Y（無關係人及關係人交易）");
            rejectDetailKeys(s, "關係人彙總\\d+\\..+",
                    "表四序號 16=Y（無關係人及關係人交易）");
            rejectPrefixKeys(s, "關係人彙總調整.",
                    "表四序號 16=Y（無關係人及關係人交易）");
            rejectDetailKeys(s, "關係人交易\\d+\\..+",
                    "表四序號 16=Y（無關係人及關係人交易）");
            rejectPrefixKeys(s, "交易表頭.",
                    "表四序號 16=Y（無關係人及關係人交易）");
            return records;
        }
        // B2 關係人基本資料及結構圖 B20
        String prefixB20 = "關係人基本.";
        Set<Integer> requiredB20 = new java.util.HashSet<>();
        if ("Y".equals(seqValue(s, "表四.", 10))) {
            requiredB20.addAll(List.of(4, 5, 6, 7, 8, 9, 11, 12, 13, 14, 19));
        }
        if ("Y".equals(seqValue(s, "表四.", 17))) {
            requiredB20.addAll(List.of(22, 23, 24, 25));
        }
        if ("Y".equals(seqValue(s, "表四.", 18))) {
            requiredB20.add(9);
        }
        if ("Y".equals(seqValue(s, prefixB20, 19))) {
            requiredB20.addAll(List.of(20, 21));
        }
        if ("Y".equals(seqValue(s, prefixB20, 22))) {
            requiredB20.addAll(List.of(23, 24, 25));
        }
        boolean apaDetail = List.of(15, 16, 17, 18).stream()
                .anyMatch(seq -> !seqValue(s, prefixB20, seq).isBlank());
        if (apaDetail || "Y".equals(seqValue(s, prefixB20, 14))) {
            requiredB20.addAll(List.of(15, 16, 17, 18));
        }
        if ("N".equals(seqValue(s, prefixB20, 14))) {
            for (int seq = 15; seq <= 18; seq++) {
                rejectSeq(s, prefixB20, seq,
                        "未於我國以外簽訂預先定價協議（序號 14=N）");
            }
        }
        records.add(manualRecord(s, gui, "B20", "0001", prefixB20,
                manualCardFields("B20", "0001", true,
                        "4,1是否符合揭露標準第二點規定,V,1,N+Y+N;"
                        + "5,1-1與同一關係企業全年交易總額1千2百萬元以上,V,1,N+Y+N;"
                        + "6,1-2與所有關係企業全年交易總額5千萬元以上,V,1,N+Y+N;"
                        + "7,1-3與同一關係企業以外關係人全年交易總額6百萬元以上,V,1,N+Y+N;"
                        + "8,1-4與所有關係企業以外關係人全年交易總額2千5百萬元以上,V,1,N+Y+N;"
                        + "9,2持有受控外國企業,V,1,N+Y+N;"
                        + "10,依所得稅法43條之3認列CFC投資收益金額,N,14,N;"
                        + "11,3境外有關係人,V,1,N+Y+N;"
                        + "12,4金融控股公司法公司或其子公司,V,1,N+Y+N;"
                        + "13,5企業併購法公司或其子公司,V,1,N+Y+N;"
                        + "14,6我國以外國家或地區簽訂預先定價協議,V,1,N+Y+N;"
                        + "15,6a簽署國家代碼,V,2,N;16,6b簽署年度,D,3,N;"
                        + "17,6c適用期間起年,D,3,N;18,6c適用期間迄年,D,3,N;"
                        + "19,7相互間交易符合規定情形,V,1,N+Y+N;"
                        + "20,8符合免備妥文據規定,V,1,N+Y+N;"
                        + "21,9申請確認無實質控制或從屬關係,V,1,N+Y+N;"
                        + "22,10符合台財稅字第10804629000號令規定,V,1,N+Y+N;"
                        + "23,10-1參與人協議調整價款已計入帳載數,V,1,N+Y+N;"
                        + "24,10-2其他參與人同時相對應調整,V,1,N+Y+N;"
                        + "25,10-3已繳納相關稅捐費,V,1,N+Y+N;"
                        + "26,第二部分採附件申報,V,1,N+Y+N"),
                Map.of(), Set.of(), requiredB20));
        java.util.TreeSet<Integer> detail02 = detailIndexes(s, "關係人基本細項");
        if ("Y".equals(seqValue(s, prefixB20, 21))) {
            if (detail02.isEmpty() || detail02.size() > 3) {
                throw new BusinessException("關係人基本資料 B20 02 卡（第 9 題細項）"
                        + "須 1 至 3 筆（官方附註），拒絕匯出");
            }
        } else if (!detail02.isEmpty()) {
            throw new BusinessException("關係人基本資料 B20 第 9 題（序號 21）非 Y，"
                    + "02 卡細項鍵與之矛盾，拒絕匯出");
        }
        int order02 = 1;
        for (int index : detail02) {
            String serial = String.format("%04d", ++order02);
            records.add(manualRecord(s, gui, "B20", serial,
                    "關係人基本細項" + index + ".",
                    manualCardFields("B20", serial, false,
                            "4,第9題勾選項目,V,2,Y+01+02+03;"
                            + "5,交易對象名稱,NV,50,Y;6,統一編號,V,10,Y;"
                            + "7,申請日期,D,7,Y;8,申請文號,NV,30,Y;"
                            + "9,核准日期,D,7,Y;10,核准文號,NV,30,Y")));
        }
        java.util.TreeSet<Integer> detail03 = detailIndexes(s, "一次性調整");
        if ("Y".equals(seqValue(s, "表四.", 17)) && detail03.isEmpty()) {
            throw new BusinessException("表四序號 17=Y（一次性移轉訂價調整），"
                    + "關係人基本資料 B20 03 卡明細須至少一筆（官方附註），"
                    + "拒絕匯出");
        }
        if ("N".equals(seqValue(s, "表四.", 17)) && !detail03.isEmpty()) {
            throw new BusinessException("表四序號 17=N（未進行一次性移轉訂價調整），"
                    + "B20 03 卡明細鍵與之矛盾，拒絕匯出");
        }
        int order03 = 4;
        for (int index : detail03) {
            String serial = String.format("%04d", ++order03);
            records.add(manualRecord(s, gui, "B20", serial,
                    "一次性調整" + index + ".",
                    manualCardFields("B20", serial, false,
                            "4,受控交易參與人中文名稱,NV,30,N;"
                            + "5,受控交易參與人英文名稱,V,200,N;"
                            + "6,交易類型,NV,30,Y;7,調整前交易價格,N,14,Y;"
                            + "8,調整後交易價格,N,14,Y;9,調整總額,N,14,Y;"
                            + "10,調整之會計項目,NV,50,Y;"
                            + "11,交易價格變動理由,NV,300,N")));
        }
        // B3 關係人明細表 B30
        java.util.TreeSet<Integer> relatedIndexes = new java.util.TreeSet<>();
        if (!fillB30) {
            rejectDetailKeys(s, "關係人\\d+\\..+",
                    "關係人明細表 B30 宣告免填（關係人明細填寫=N）");
        } else {
            relatedIndexes = detailIndexes(s, "關係人");
            if (relatedIndexes.isEmpty()) {
                throw new BusinessException("關係人明細表 B30 宣告應填"
                        + "（關係人明細填寫=Y），須至少一筆明細（關係人1.5 等），"
                        + "拒絕匯出");
            }
            List<FieldDef> body = concatFields(
                    parseSpec("4,關係人項號,V,4,Y;"
                            + "5,關係人中文名稱,NV,30,Y;6,關係人英文名稱,V,200,Y;"
                            + "7,稅務識別碼或其他識別碼,V,30,Y;"
                            + "8,國家或地區,NV,30,Y;9,國家代碼,V,2,Y;"
                            + "10,主要營業項目,NV,30,Y;"
                            + "11,直接最高持股股數,N,14,Y;"
                            + "12,直接最高出資額,N,14,Y;"
                            + "13,直接或間接最高持股或出資額比率,N,3.2,Y;"
                            + "14,期末原始投資成本,N,14,Y;"
                            + "15,期末帳面金額,N,14,YV;"
                            + "16,低稅負區直接或間接持有比率,N,3.2,N"),
                    relationFields(17),
                    parseSpec("42,屬受控外國企業,V,1,Y+Y+N;"
                            + "43,屬跨國企業集團成員,V,1,Y+Y+N"));
            int order = 0;
            for (int index : relatedIndexes) {
                String serial = String.format("%04d", ++order);
                String prefix = "關係人" + index + ".";
                checkPercent(s, prefix, 13, "關係人明細表 B30 ");
                checkPercent(s, prefix, 16, "關係人明細表 B30 ");
                records.add(manualRecord(s, gui, "B30", serial, prefix,
                        manualCardFields("B30", serial, false, body),
                        Map.of(4, String.format("%04d", index)),
                        Set.of(), Set.of()));
            }
        }
        // B4 關係人交易彙總表 B40
        if (!fillB40) {
            rejectDetailKeys(s, "關係人彙總\\d+\\..+",
                    "關係人交易彙總表 B40 宣告免填（關係人彙總填寫=N）");
            rejectPrefixKeys(s, "關係人彙總調整.",
                    "關係人交易彙總表 B40 宣告免填（關係人彙總填寫=N）");
        } else {
            records.addAll(buildRelatedSummary(s, gui));
        }
        // B5 關係人交易明細表 B50／B51
        if (!fillB50) {
            rejectDetailKeys(s, "關係人交易\\d+\\..+",
                    "關係人交易明細表 B50 宣告免填（關係人交易明細填寫=N）");
            rejectPrefixKeys(s, "交易表頭.",
                    "關係人交易明細表 B50 宣告免填（關係人交易明細填寫=N）");
        } else {
            java.util.TreeSet<Integer> indexes = detailIndexes(s, "關係人交易");
            if (indexes.isEmpty()) {
                throw new BusinessException("關係人交易明細表 B50 宣告應填"
                        + "（關係人交易明細填寫=Y），須至少一筆明細"
                        + "（關係人交易1.4 等），拒絕匯出");
            }
            int order = 0;
            for (int index : indexes) {
                String serial = String.format("%04d", ++order);
                String prefix = "關係人交易" + index + ".";
                String item = seqValue(s, prefix, 4);
                if (!item.matches("\\d{4}|YY|ZZ") || "0000".equals(item)) {
                    throw new BusinessException("補充輸入「" + prefix
                            + "4」關係人項號須為 0001–9999 或 YY／ZZ（官方備註）");
                }
                if (fillB30 && item.matches("\\d{4}")
                        && !relatedIndexes.contains(Integer.parseInt(item))) {
                    throw new BusinessException("關係人交易明細表 B50 明細序號 "
                            + index + " 關係人項號未對應 B30 明細，拒絕匯出");
                }
                records.add(manualRecord(s, gui, "B50", serial, prefix,
                        manualCardFields("B50", serial, false, relatedDetailSpec())));
            }
            String headerPrefix = "交易表頭.";
            Set<Integer> optional = new java.util.HashSet<>();
            Set<Integer> requiredSeqs = new java.util.HashSet<>();
            if ("Y".equals(seqValue(s, headerPrefix, 4))) {
                optional.add(5);
                rejectSeq(s, headerPrefix, 5,
                        "應備妥移轉訂價報告（序號 4=Y）");
            }
            if ("N".equals(seqValue(s, headerPrefix, 6))) {
                requiredSeqs.add(7);
            } else if ("Y".equals(seqValue(s, headerPrefix, 6))) {
                rejectSeq(s, headerPrefix, 7,
                        "已備妥移轉訂價報告（序號 6=Y）");
            }
            records.add(manualRecord(s, gui, "B51", "0001", headerPrefix,
                    manualCardFields("B51", "0001", true,
                            "4,是否屬應備妥移轉訂價報告之營利事業,V,1,Y+Y+N;"
                            + "5,不需移轉訂價報告之依據,V,1,Y+1+2+3;"
                            + "6,屬應備妥者是否已備妥移轉訂價報告,V,1,Y+Y+N;"
                            + "7,未備妥之理由,NV,30,N"),
                    Map.of(), optional, requiredSeqs));
        }
        return records;
    }

    /** B50 01 卡欄位規格（57 欄；文據代號 A–D 官方備註）。 */
    private static String relatedDetailSpec() {
        StringBuilder spec = new StringBuilder(
                "4,關係人項號,V,4,Y;5,未能取得關係人損益資料,V,1,Y+Y+N;"
                + "6,會計年度起日,D,7,Y;7,會計年度迄日,D,7,Y;"
                + "8,營業收入淨額,N,14,YV;9,營業毛利,N,14,YV;"
                + "10,營業淨利,N,14,YV;11,非營業收益,N,14,YV;"
                + "12,非營業損失,N,14,YV;13,稅前淨利,N,14,YV;"
                + "14,所得稅費用,N,14,YV;");
        String[] groups = {"有形資產移轉銷貨收入", "有形資產移轉其他收入",
                "有形資產移轉進貨支出", "有形資產移轉其他支出"};
        int seq = 15;
        for (String group : groups) {
            spec.append(seq++).append(',').append(group)
                    .append("實際交易金額,N,14,YV;");
            spec.append(seq++).append(',').append(group)
                    .append("結算申報交易金額,N,14,YV;");
        }
        spec.append("23,是否已備妥移轉訂價文據有形資產移轉,V,1,Y+A+B+C+D;");
        String[] pairs = {"有形資產使用收入", "有形資產使用支出",
                "無形資產移轉收入", "無形資產移轉支出",
                "無形資產使用收入", "無形資產使用支出",
                "服務提供收入", "服務提供支出"};
        seq = 24;
        String[] docLabels = {"有形資產使用", "無形資產移轉", "無形資產使用", "服務提供"};
        for (int g = 0; g < 4; g++) {
            for (int p = 0; p < 2; p++) {
                String group = pairs[g * 2 + p];
                spec.append(seq++).append(',').append(group)
                        .append("實際交易金額,N,14,YV;");
                spec.append(seq++).append(',').append(group)
                        .append("結算申報交易金額,N,14,YV;");
            }
            spec.append(seq++).append(",是否已備妥移轉訂價文據")
                    .append(docLabels[g]).append(",V,1,Y+A+B+C+D;");
        }
        String[] funds = {"資金提供金額", "利息收入", "資金使用金額", "利息支出"};
        for (String group : funds) {
            spec.append(seq++).append(',').append(group)
                    .append("實際交易金額,N,14,YV;");
            spec.append(seq++).append(',').append(group)
                    .append("結算申報交易金額,N,14,YV;");
        }
        spec.append(seq++).append(",是否已備妥移轉訂價文據資金使用,V,1,Y+A+B+C+D;");
        spec.append("53,其他收入實際交易金額,N,14,YV;"
                + "54,其他收入結算申報交易金額,N,14,YV;"
                + "55,其他支出實際交易金額,N,14,YV;"
                + "56,其他支出結算申報交易金額,N,14,YV;"
                + "57,是否已備妥移轉訂價文據其他,V,1,Y+A+B+C+D");
        return spec.toString();
    }

    /** B40 01 卡 6 筆（24 種交易類型）＋02 卡調整（有鍵才產出）。 */
    private List<MediaRecord> buildRelatedSummary(Map<String, String> s, String gui) {
        // 交易類型／對象註記／屬關係企業（官方備註代號；排列推定）
        String[][] entries = {
                {"1", "a", "Y"}, {"1", "b", "N"}, {"1", "c", "Y"}, {"1", "d", "N"},
                {"2", "a", "Y"}, {"2", "b", "N"}, {"3", "a", "Y"}, {"3", "b", "N"},
                {"4", "a", "Y"}, {"4", "b", "N"}, {"5", "a", "Y"}, {"5", "b", "N"},
                {"6", "a", "Y"}, {"6", "b", "Y"}, {"6", "c", "Y"}, {"6", "d", "Y"},
                {"6", "e", "N"}, {"6", "f", "N"}, {"6", "g", "N"}, {"6", "h", "N"},
                {"7", "a", "Y"}, {"7", "b", "N"}, {"9", "a", "Y"}, {"9", "b", "N"}};
        long[][] totals = new long[2][4];
        for (int e = 0; e < 22; e++) {
            int record = e / 4 + 1;
            int base = 4 + (e % 4) * 6;
            String prefix = "關係人彙總" + record + ".";
            int group = "Y".equals(entries[e][2]) ? 0 : 1;
            for (int c = 0; c < 4; c++) {
                requireSeq(s, prefix, base + 2 + c,
                        "關係人交易彙總表 B40 實際／結算申報交易金額必要欄位");
                totals[group][c] += requiredAmount(s, prefix + (base + 2 + c));
            }
        }
        List<MediaRecord> records = new ArrayList<>();
        for (int record = 1; record <= 6; record++) {
            String serial = String.format("%04d", record);
            StringBuilder spec = new StringBuilder();
            Map<Integer, String> derived = new LinkedHashMap<>();
            for (int slot = 0; slot < 4; slot++) {
                int e = (record - 1) * 4 + slot;
                int base = 4 + slot * 6;
                spec.append(base).append(",交易類型代號,V,1,Y;")
                        .append(base + 1).append(",交易對象註記,V,1,Y;")
                        .append(base + 2).append(",實際交易收入,N,14,YV;")
                        .append(base + 3).append(",實際交易支出,N,14,YV;")
                        .append(base + 4).append(",結算申報收入,N,14,YV;")
                        .append(base + 5).append(",結算申報支出,N,14,YV;");
                derived.put(base, entries[e][0]);
                derived.put(base + 1, entries[e][1]);
                if (e >= 22) {
                    int group = e - 22;
                    for (int c = 0; c < 4; c++) {
                        derived.put(base + 2 + c, String.valueOf(totals[group][c]));
                    }
                }
            }
            records.add(manualRecord(s, gui, "B40", serial,
                    "關係人彙總" + record + ".",
                    manualCardFields("B40", serial, false, spec.toString()),
                    derived, Set.of(), Set.of()));
        }
        for (int record : detailIndexes(s, "關係人彙總")) {
            if (record < 1 || record > 6) {
                throw new BusinessException("補充輸入關係人彙總明細序號 " + record
                        + " 不在 B40 01 卡 1–6 筆內，拒絕匯出");
            }
        }
        boolean adjustment = s.keySet().stream()
                .anyMatch(key -> key.startsWith("關係人彙總調整."));
        if (adjustment) {
            records.add(manualRecord(s, gui, "B40", "0007", "關係人彙總調整.",
                    manualCardFields("B40", "0007", true,
                            "4,調整所得額,N,14,Y;5,調整稅額,N,14,Y")));
        }
        return records;
    }

    /**
     * B6 跨國企業集團揭露（B60 兩卡 10／7 欄、B61 兩卡 26／7 欄）
     * ＋B7 受控外國企業 CFC（B70 兩卡 37／4 欄、B71 一卡 10 欄、
     * B72 一卡 6 欄、B73 一卡 16 欄）。B6 是否須填由
     * {@code 跨國揭露填寫} 宣告（不判斷集團主檔／國別報告門檻；
     * 國別報告書本身不在範圍，B61 僅本稅檔內揭露卡）；宣告應填
     * 時 B60 0000 與 B61 0000 各產出一筆，成員明細依官方附註
     * 條件（B60 序號 10=Y、B61 序號 22=Y）產出。B60 序號 5／6
     * 官方列必填與備註條件不一致，以備註為準。001 跨國企業集團
     * 成員註記為 N 而宣告應填 B6 者矛盾拒絕（推定口徑）。B7 由
     * 09D 序號 18 決定：N 免填且明細鍵矛盾拒絕、Y 產出 B70
     * 明細至少一筆＋0000 合計卡（官方目錄序在明細之後），
     * B71／B72／B73 有明細才產出（是否須填由使用者以明細鍵
     * 宣告，不判斷實質營運／虧損扣除適用性）。B70 條件必填依
     * 官方備註語意（備註所指序號與欄位位置差一，以欄位名稱
     * 為準並揭露：固定營業場所地址依序號 6、僱用人數依序號 8、
     * 所得占比依序號 10、申請狀態依序號 14、FVPL 欄依序號 29）。
     * B70 合計卡 B11 合計數之 B11 欄公式不在格式文件內，人工
     * 輸入不衍生、不與明細勾稽（已知限制）；CFC 歸課所得與
     * 010／B20 序號 10 之勾稽格式文件未明定，不做等額勾稽
     * （已知限制）。B71 申報／核定盈餘與虧損擇一（官方備註）；
     * 年度不可填欄依官方備註以課稅年度判斷。成員名稱／稅務
     * 識別碼為識別資料，錯誤不回顯。
     */
    private List<MediaRecord> buildMultinationalAndCfc(Map<String, String> s,
                                                       String gui, int rocYear) {
        List<MediaRecord> records = new ArrayList<>();
        boolean fillB6 = declaration(s, "跨國揭露填寫");
        if (!fillB6) {
            rejectPrefixKeys(s, "集團主檔.",
                    "跨國企業集團揭露 B6 宣告免填（跨國揭露填寫=N）");
            rejectDetailKeys(s, "集團成員\\d+\\..+",
                    "跨國企業集團揭露 B6 宣告免填（跨國揭露填寫=N）");
            rejectPrefixKeys(s, "國別揭露.",
                    "跨國企業集團揭露 B6 宣告免填（跨國揭露填寫=N）");
            rejectDetailKeys(s, "國別成員\\d+\\..+",
                    "跨國企業集團揭露 B6 宣告免填（跨國揭露填寫=N）");
        } else {
            if ("N".equals(optional(s, "跨國集團成員"))) {
                throw new BusinessException("基本資料跨國企業集團成員註記為 N，"
                        + "與跨國揭露填寫=Y 矛盾（推定口徑），拒絕匯出");
            }
            String master = "集團主檔.";
            Set<Integer> optional60 = new java.util.HashSet<>();
            Set<Integer> required60 = new java.util.HashSet<>();
            if ("Y".equals(seqValue(s, master, 4))) {
                required60.add(5);
                if ("1".equals(seqValue(s, master, 5))) {
                    required60.add(6);
                    rejectSeq(s, master, 7, "符合1-1（序號 5=1）");
                    rejectSeq(s, master, 8, "符合1-1（序號 5=1）");
                    if ("2".equals(seqValue(s, master, 6))) {
                        required60.add(9);
                    } else {
                        rejectSeq(s, master, 9, "符合1-1-1（序號 6 非 2）");
                    }
                } else if ("2".equals(seqValue(s, master, 5))) {
                    required60.addAll(List.of(7, 8));
                    rejectSeq(s, master, 6, "符合1-2（序號 5=2）");
                    rejectSeq(s, master, 9, "符合1-2（序號 5=2）");
                }
            } else if ("N".equals(seqValue(s, master, 4))) {
                for (int seq = 5; seq <= 9; seq++) {
                    rejectSeq(s, master, seq, "非應送交集團主檔報告者（序號 4=N）");
                }
            }
            optional60.addAll(List.of(5, 6));
            records.add(manualRecord(s, gui, "B60", "0000", master,
                    manualCardFields("B60", "0000", true,
                            "4,是否屬應送交集團主檔報告者,V,1,Y+Y+N;"
                            + "5,符合1-1或1-2,V,1,Y+1+2;"
                            + "6,符合1-1-1或1-1-2,V,1,Y+1+2;"
                            + "7,1-2成員名稱,NV,30,N;8,1-2統一編號,V,8,N;"
                            + "9,1-1-2理由,NV,30,N;"
                            + "10,其他成員依居住地規定是否應備妥或送交集團主檔報告,"
                            + "V,1,N+Y+N"),
                    Map.of(), optional60, required60));
            java.util.TreeSet<Integer> masterMembers = detailIndexes(s, "集團成員");
            if ("Y".equals(seqValue(s, master, 10)) && masterMembers.isEmpty()) {
                throw new BusinessException("集團主檔報告 B60 序號 10=Y，02 卡成員"
                        + "明細須至少一筆（官方附註），拒絕匯出");
            }
            if (!"Y".equals(seqValue(s, master, 10)) && !masterMembers.isEmpty()) {
                throw new BusinessException("集團主檔報告 B60 序號 10 非 Y，02 卡"
                        + "成員明細鍵與之矛盾，拒絕匯出");
            }
            int order = 0;
            for (int index : masterMembers) {
                String serial = String.format("%04d", ++order);
                records.add(manualRecord(s, gui, "B60", serial,
                        "集團成員" + index + ".",
                        manualCardFields("B60", serial, false,
                                "4,成員名稱,NV,30,N;5,居住地國或地區名稱,NV,13,N;"
                                + "6,國家代碼,V,2,N;7,稅務識別碼或其他識別碼,V,30,N")));
            }
            String country = "國別揭露.";
            Set<Integer> required61 = new java.util.HashSet<>();
            if ("Y".equals(seqValue(s, country, 18))) {
                required61.addAll(List.of(19, 22));
                for (int seq = 23; seq <= 26; seq++) {
                    rejectSeq(s, country, seq, "免送交國別報告（序號 18=Y）");
                }
                if (Set.of("2", "3").contains(seqValue(s, country, 19))) {
                    required61.addAll(List.of(20, 21));
                } else {
                    rejectSeq(s, country, 20, "序號 19 非 2／3");
                    rejectSeq(s, country, 21, "序號 19 非 2／3");
                }
            } else if ("N".equals(seqValue(s, country, 18))) {
                required61.addAll(List.of(23, 24));
                for (int seq = 19; seq <= 22; seq++) {
                    rejectSeq(s, country, seq, "非免送交國別報告（序號 18=N）");
                }
                if ("1".equals(seqValue(s, country, 23))
                        && !Set.of("1", "2", "3")
                                .contains(seqValue(s, country, 24))) {
                    throw new BusinessException("國別報告揭露 B61 序號 23=1 時序號 24"
                            + " 須為 1／2／3（官方備註）");
                }
                if ("2".equals(seqValue(s, country, 23))
                        && "4".equals(seqValue(s, country, 24))) {
                    required61.addAll(List.of(25, 26));
                } else {
                    rejectSeq(s, country, 25, "非2-2-4（序號 23／24）");
                    rejectSeq(s, country, 26, "非2-2-4（序號 23／24）");
                }
            }
            records.add(manualRecord(s, gui, "B61", "0000", country,
                    manualCardFields("B61", "0000", true,
                            "4,前一年度合併收入幣別,V,3,N;"
                            + "5,前一年度合併收入總額,N,16,N;"
                            + "6,最終母公司名稱,NV,30,N;"
                            + "7,最終母公司稅務識別碼或其他識別碼,V,30,N;"
                            + "8,最終母公司居住地國或地區,NV,13,N;"
                            + "9,最終母公司國家代碼,V,2,N;"
                            + "10,最終母公司會計年度期間起,D,7,N;"
                            + "11,最終母公司會計年度期間迄,D,7,N;"
                            + "12,代理母公司送交成員名稱,NV,30,N;"
                            + "13,代理母公司稅務識別碼或其他識別碼,V,30,N;"
                            + "14,代理母公司居住地國或地區,NV,13,N;"
                            + "15,代理母公司國家代碼,V,2,N;"
                            + "16,代理母公司會計年度期間起,D,7,N;"
                            + "17,代理母公司會計年度期間迄,D,7,N;"
                            + "18,是否符合免送交國別報告規定,V,1,Y+Y+N;"
                            + "19,符合1-1或1-2-1或1-2-2-1或1-2-2-2或1-2-3,"
                            + "V,1,N+1+2+3+4+5;"
                            + "20,前一年度合併收入總額幣別,V,3,N;"
                            + "21,前一年度合併收入總額,N,16,N;"
                            + "22,集團依其他成員居住地規定是否應送交國別報告,"
                            + "V,1,N+Y+N;"
                            + "23,符合2-1或2-2,V,1,N+1+2;"
                            + "24,符合2-1細項或2-2細項,V,1,N+1+2+3+4;"
                            + "25,2-2-4成員名稱,NV,30,N;26,2-2-4統一編號,V,8,N"),
                    Map.of(), Set.of(), required61));
            java.util.TreeSet<Integer> countryMembers = detailIndexes(s, "國別成員");
            if ("Y".equals(seqValue(s, country, 22)) && countryMembers.isEmpty()) {
                throw new BusinessException("國別報告揭露 B61 序號 22=Y，04 卡成員"
                        + "明細須至少一筆（官方附註），拒絕匯出");
            }
            if (!"Y".equals(seqValue(s, country, 22)) && !countryMembers.isEmpty()) {
                throw new BusinessException("國別報告揭露 B61 序號 22 非 Y，04 卡"
                        + "成員明細鍵與之矛盾，拒絕匯出");
            }
            order = 0;
            for (int index : countryMembers) {
                String serial = String.format("%04d", ++order);
                records.add(manualRecord(s, gui, "B61", serial,
                        "國別成員" + index + ".",
                        manualCardFields("B61", serial, false,
                                "4,成員名稱,NV,30,N;5,居住地國或地區名稱,NV,13,N;"
                                + "6,國家代碼,V,2,N;7,稅務識別碼或其他識別碼,V,30,N")));
            }
        }
        // B7 受控外國企業 CFC B70–B73
        boolean fillCfc = "Y".equals(seqValue(s, "表四.", 18));
        if (!fillCfc) {
            rejectDetailKeys(s, "CFC\\d+\\..+",
                    "表四序號 18=N（未持有低稅負關係企業達 50% 或控制）");
            rejectPrefixKeys(s, "CFC合計.",
                    "表四序號 18=N（未持有低稅負關係企業達 50% 或控制）");
            rejectDetailKeys(s, "CFC虧損\\d+\\..+",
                    "表四序號 18=N（未持有低稅負關係企業達 50% 或控制）");
            rejectDetailKeys(s, "CFC獲配\\d+\\..+",
                    "表四序號 18=N（未持有低稅負關係企業達 50% 或控制）");
            rejectDetailKeys(s, "CFC收益\\d+\\..+",
                    "表四序號 18=N（未持有低稅負關係企業達 50% 或控制）");
            return records;
        }
        java.util.TreeSet<Integer> cfcIndexes = detailIndexes(s, "CFC");
        if (cfcIndexes.isEmpty()) {
            throw new BusinessException("受控外國企業 CFC 明細表 B70 須至少一筆"
                    + "（表四序號 18=Y，CFC1.4 等），拒絕匯出");
        }
        Set<String> cfcItems = new java.util.HashSet<>();
        int order = 0;
        for (int index : cfcIndexes) {
            String serial = String.format("%04d", ++order);
            String prefix = "CFC" + index + ".";
            String item = seqValue(s, prefix, 4);
            if (!item.matches("\\d{4}") || "0000".equals(item)) {
                throw new BusinessException("補充輸入「" + prefix
                        + "4」關係人項號須為 0001–9999（對應 B3 頁序號 4）");
            }
            if ("Y".equals(optional(s, "關係人明細填寫"))
                    && !detailIndexes(s, "關係人")
                            .contains(Integer.parseInt(item))) {
                throw new BusinessException("受控外國企業 CFC 明細表 B70 明細序號 "
                        + index + " 關係人項號未對應 B30 明細，拒絕匯出");
            }
            cfcItems.add(item);
            Set<Integer> requiredSeqs = new java.util.HashSet<>();
            conditionalPair(s, prefix, 6, 7, requiredSeqs);
            conditionalPair(s, prefix, 8, 9, requiredSeqs);
            conditionalPair(s, prefix, 10, 11, requiredSeqs);
            if ("Y".equals(seqValue(s, prefix, 14))) {
                requiredSeqs.add(15);
                if ("1".equals(seqValue(s, prefix, 15))) {
                    requiredSeqs.addAll(List.of(16, 17, 18, 19));
                    rejectSeq(s, prefix, 20, "申請狀態為已申請（序號 15=1）");
                } else if ("2".equals(seqValue(s, prefix, 15))) {
                    requiredSeqs.add(20);
                    for (int seq = 16; seq <= 19; seq++) {
                        rejectSeq(s, prefix, seq, "併同申報申請延期（序號 15=2）");
                    }
                }
            } else if ("N".equals(seqValue(s, prefix, 14))) {
                for (int seq = 15; seq <= 20; seq++) {
                    rejectSeq(s, prefix, seq, "未申請延期提示文據（序號 14=N）");
                }
            }
            if ("Y".equals(seqValue(s, prefix, 29))) {
                requiredSeqs.addAll(List.of(30, 31, 32));
            } else {
                for (int seq = 30; seq <= 32; seq++) {
                    rejectSeq(s, prefix, seq, "未選擇 FVPL 評價損益遞延（序號 29 非 Y）");
                }
            }
            checkPercent(s, prefix, 11, "受控外國企業 CFC 明細表 B70 ");
            checkPercent(s, prefix, 37, "受控外國企業 CFC 明細表 B70 ");
            boolean allYes = "Y".equals(seqValue(s, prefix, 6))
                    && "Y".equals(seqValue(s, prefix, 8))
                    && "Y".equals(seqValue(s, prefix, 10));
            if (!seqValue(s, prefix, 21).equals(allYes ? "2" : "1")) {
                throw new BusinessException("受控外國企業 CFC 明細表 B70 明細"
                        + "序號 " + index + " 第 A5–A7 欄勾選狀態（序號 21）"
                        + "與序號 6／8／10 不一致（官方備註），拒絕匯出");
            }
            records.add(manualRecord(s, gui, "B70", serial, prefix,
                    manualCardFields("B70", serial, false, cfcSpec()),
                    Map.of(), Set.of(), requiredSeqs));
        }
        records.add(manualRecord(s, gui, "B70", "0000", "CFC合計.",
                manualCardFields("B70", "0000", true,
                        "4,不符合實質營運活動要件各CFC第B11欄合計數,N,14,YV")));
        // B71 前十年虧損扣除表
        order = 0;
        for (int index : detailIndexes(s, "CFC虧損")) {
            String serial = String.format("%04d", ++order);
            String prefix = "CFC虧損" + index + ".";
            requireCfcItem(s, prefix, cfcItems, "B71");
            boolean hasProfit = !seqValue(s, prefix, 6).isBlank();
            boolean hasLoss = !seqValue(s, prefix, 7).isBlank();
            if (hasProfit == hasLoss) {
                throw new BusinessException("CFC 前十年虧損扣除表 B71 明細序號 "
                        + index + " 申報／核定盈餘（序號 6）與虧損（序號 7）"
                        + "須擇一填寫（官方備註），拒絕匯出");
            }
            int year = cfcYear(s, prefix, rocYear, "B71");
            if (year >= rocYear - 1) {
                rejectSeq(s, prefix, 8, "本年度與前一年度（序號 8 官方備註不可填寫）");
            }
            if (year == rocYear) {
                rejectSeq(s, prefix, 10, "本年度（序號 10 官方備註不可填寫）");
            }
            records.add(manualRecord(s, gui, "B71", serial, prefix,
                    manualCardFields("B71", serial, false,
                            "4,關係人項號,V,4,Y;5,年度,D,3,Y;"
                            + "6,申報或核定盈餘,N,14,N;7,申報或核定虧損,N,14,N;"
                            + "8,截至上年度已扣除金額,N,14,N;"
                            + "9,本年度減資彌補虧損,N,14,N;"
                            + "10,本年度扣除金額,N,14,N")));
        }
        // B72 認列 CFC 投資收益及境外可扣抵稅額（獲配）
        order = 0;
        for (int index : detailIndexes(s, "CFC獲配")) {
            String serial = String.format("%04d", ++order);
            String prefix = "CFC獲配" + index + ".";
            requireCfcItem(s, prefix, cfcItems, "B72");
            records.add(manualRecord(s, gui, "B72", serial, prefix,
                    manualCardFields("B72", serial, false,
                            "4,關係人項號,V,4,Y;"
                            + "5,本年度實際獲配股利或盈餘,N,14,Y;"
                            + "6,獲配股利或盈餘已繳納所得稅,N,14,Y")));
        }
        // B73 認列 CFC 投資收益及境外可扣抵稅額（收益明細）
        order = 0;
        for (int index : detailIndexes(s, "CFC收益")) {
            String serial = String.format("%04d", ++order);
            String prefix = "CFC收益" + index + ".";
            requireCfcItem(s, prefix, cfcItems, "B73");
            int year = cfcYear(s, prefix, rocYear, "B73");
            if (year == rocYear) {
                rejectSeq(s, prefix, 7, "本年度（序號 7 官方備註不可填寫）");
            }
            records.add(manualRecord(s, gui, "B73", serial, prefix,
                    manualCardFields("B73", serial, false,
                            "4,關係人項號,V,4,Y;5,CFC盈餘所屬年度,D,3,Y;"
                            + "6,已認列CFC投資收益,N,14,N;"
                            + "7,截至上年度累積已實際獲配或處分金額,N,14,N;"
                            + "8,本年度實際獲配非源自大陸地區,N,14,N;"
                            + "9,本年度實際獲配源自大陸地區,N,14,N;"
                            + "10,處分日已認列餘額按處分比率計算金額,N,14,N;"
                            + "11,未曾計入所得額非源自大陸地區,N,14,N;"
                            + "12,未曾計入所得額源自大陸地區,N,14,N;"
                            + "13,已認列非源自大陸地區已繳納所得稅,N,14,N;"
                            + "14,已認列源自大陸地區已繳納所得稅,N,14,N;"
                            + "15,未曾計入非源自大陸地區已繳納所得稅,N,14,N;"
                            + "16,未曾計入源自大陸地區已繳納所得稅,N,14,N")));
        }
        return records;
    }

    /** 條件欄對：註記 Y 須填細項、N 不得填細項（官方備註語意）。 */
    private static void conditionalPair(Map<String, String> s, String prefix,
                                        int noteSeq, int detailSeq,
                                        Set<Integer> requiredSeqs) {
        if ("Y".equals(seqValue(s, prefix, noteSeq))) {
            requiredSeqs.add(detailSeq);
        } else if ("N".equals(seqValue(s, prefix, noteSeq))) {
            rejectSeq(s, prefix, detailSeq, "序號 " + noteSeq + "=N");
        }
    }

    private static void requireCfcItem(Map<String, String> s, String prefix,
                                       Set<String> cfcItems, String table) {
        String item = seqValue(s, prefix, 4);
        if (!cfcItems.contains(item)) {
            throw new BusinessException("受控外國企業 CFC 明細表 " + table
                    + " 關係人項號未對應 B70 明細（補充鍵「" + prefix
                    + "4」），拒絕匯出");
        }
    }

    private static int cfcYear(Map<String, String> s, String prefix,
                               int rocYear, String table) {
        String value = seqValue(s, prefix, 5);
        if (!value.matches("\\d{3}")) {
            throw new BusinessException("補充輸入「" + prefix
                    + "5」年度須為民國年度 3 位（表號 " + table + "）");
        }
        int year = Integer.parseInt(value);
        if (year > rocYear) {
            throw new BusinessException("受控外國企業 CFC 明細表 " + table
                    + " 年度超過課稅年度（推定口徑），拒絕匯出");
        }
        return year;
    }

    /** B70 01 卡欄位規格（37 欄）。 */
    private static String cfcSpec() {
        return "4,關係人項號,V,4,Y;5,其他,NV,20,N;"
                + "6,設立登記地是否有固定營業場所,V,1,Y+Y+N;"
                + "7,設立登記地固定營業場所地址,NV,50,N;"
                + "8,設立登記地是否有僱用員工實際經營業務,V,1,Y+Y+N;"
                + "9,僱用員工實際經營業務人數,N,14,N;"
                + "10,所得占比小於10%,V,1,Y+Y+N;11,所得占比,N,3.2,N;"
                + "12,財務報表是否經會計師查核簽證,V,1,Y+Y+N;"
                + "13,提供其他文據,NV,50,N;"
                + "14,是否申請延期提示查核簽證財務報表或其他文據,V,1,Y+Y+N;"
                + "15,申請狀態,V,1,N+1+2;16,申請日期,D,7,N;"
                + "17,申請文號,NV,30,N;18,核准日期,D,7,N;"
                + "19,核准文號,NV,30,N;20,理由,NV,30,N;"
                + "21,第A5欄至第A7欄勾選狀態,V,1,Y+1+2;"
                + "22,當年度稅後淨利或淨損,N,14,NV;"
                + "23,稅後淨利以外純益項目計入未分配盈餘數額,N,14,NV;"
                + "24,源自非低稅負區投資損益,N,14,NV;"
                + "25,決議盈餘分配數源自大陸地區以外,N,14,N;"
                + "26,決議盈餘分配數源自大陸地區,N,14,N;"
                + "27,投資損失已實現數,N,14,N;"
                + "28,處分股權之調整數,N,14,NV;"
                + "29,選擇評價損益遞延至實現時計入,V,1,N+Y+N;"
                + "30,FVPL公允價值變動數,N,14,NV;"
                + "31,處分FVPL調整數,N,14,NV;"
                + "32,重分類FVPL調整數,N,14,NV;"
                + "33,以前年度已遞延FVPL評價損益計入本年度盈餘數,N,14,N;"
                + "34,營業月數,N,2,N;"
                + "35,符合免填第四部分表格情形,V,1,N+1+2;"
                + "36,法定盈餘公積或限制分配項目,N,14,N;"
                + "37,直接持有比率按持有期間加權平均計算,N,3.2,N";
    }

    /**
     * C1 房地合一（C1-1：C10 合計 9 欄、C11 表一～表三 47 欄、
     * C12 表五 20 欄；C1-2：C20 30 欄）。是否須填由 010 房地
     * 合一適用註記與 {@code 房地44填寫}／{@code 房地245填寫}
     * 宣告決定（不判斷交易是否符合所得稅法 4 條之 4／24 條之 5
     * 適用性）；適用註記 N 而宣告應填、或 Y 而兩宣告皆 N，矛盾
     * 拒絕（推定口徑）。C11 交易所得或損失（序號 44）依成交
     * 價額－取得成本－必要費用衍生（推定口徑，格式文件僅列
     * (a1)/(a2)/(a3) 欄名未列公式）、人工輸入拒絕；C20 交易
     * 所得額（序號 26）依成交價額－取得成本－相關費用衍生
     * （推定口徑）。C10 合計項目（表四 B1–B3／C1–C3）與 C11
     * 明細之勾稽公式不在格式文件內，人工輸入不勾稽（已知
     * 限制）；房地交易所得與 010 稅額欄之勾稽同樣未明定，不做
     * 等額勾稽（已知限制）。C11 條件必填依官方備註（交易項目
     * 代號決定取得日期／預售屋／股份欄組，股份被投資事業中／
     * 英文名稱擇一）；不適用欄組人工填入矛盾拒絕（推定口徑）。
     * C12 股份或出資額序號須對應 C11 序號 29（官方備註所指
     * 02 卡序號 26 與欄位位置不一致，以欄位名稱為準並揭露），
     * 且每筆股份交易至少一筆表五（推定口徑）。C20 官方全欄
     * 必填（含土地與房屋欄組），不依交易項目放寬。土地坐落／
     * 房屋地址／被投資事業識別資料錯誤不回顯。
     */
    private List<MediaRecord> buildRealEstate(Map<String, String> s, String gui) {
        List<MediaRecord> records = new ArrayList<>();
        String applicable = required(s, "房地合一適用");
        boolean fill44 = declaration(s, "房地44填寫");
        boolean fill245 = declaration(s, "房地245填寫");
        if ("N".equals(applicable)) {
            if (fill44 || fill245) {
                throw new BusinessException("房地合一適用註記為 N，與房地44／"
                        + "房地245 填寫宣告矛盾，拒絕匯出");
            }
            rejectPrefixKeys(s, "房地合計.", "房地合一適用註記為 N");
            rejectDetailKeys(s, "房地44\\d+\\..+", "房地合一適用註記為 N");
            rejectDetailKeys(s, "房地表五\\d+\\..+", "房地合一適用註記為 N");
            rejectDetailKeys(s, "房地245\\d+\\..+", "房地合一適用註記為 N");
            return records;
        }
        if (!fill44 && !fill245) {
            throw new BusinessException("房地合一適用註記為 Y，房地44／房地245"
                    + " 至少一項須宣告應填（推定口徑），拒絕匯出");
        }
        if (!fill44) {
            rejectPrefixKeys(s, "房地合計.",
                    "房地合一 4 條之 4 明細宣告免填（房地44填寫=N）");
            rejectDetailKeys(s, "房地44\\d+\\..+",
                    "房地合一 4 條之 4 明細宣告免填（房地44填寫=N）");
            rejectDetailKeys(s, "房地表五\\d+\\..+",
                    "房地合一 4 條之 4 明細宣告免填（房地44填寫=N）");
        } else {
            records.add(manualRecord(s, gui, "C10", "0001", "房地合計.",
                    manualCardFields("C10", "0001", true,
                            "4,抵減除當年度其他不同稅率交易所得B1,N,14,Y;"
                            + "5,抵減除當年度其他不同稅率交易所得B2,N,14,Y;"
                            + "6,抵減除當年度其他不同稅率交易所得B3,N,14,Y;"
                            + "7,前十年核定交易損失本年度減除額C1,N,14,Y;"
                            + "8,前十年核定交易損失本年度減除額C2,N,14,Y;"
                            + "9,前十年核定交易損失本年度減除額C3,N,14,Y")));
            java.util.TreeSet<Integer> indexes = detailIndexes(s, "房地44");
            if (indexes.isEmpty()) {
                throw new BusinessException("房地合一明細表 C11 宣告應填"
                        + "（房地44填寫=Y），須至少一筆明細（房地441.4 等），"
                        + "拒絕匯出");
            }
            Set<String> shareIndexes = new java.util.HashSet<>();
            int order = 0;
            for (int index : indexes) {
                String serial = String.format("%04d", ++order);
                String prefix = "房地44" + index + ".";
                records.add(buildRealEstate44(s, gui, serial, prefix, shareIndexes));
            }
            java.util.TreeSet<Integer> table5 = detailIndexes(s, "房地表五");
            Set<String> covered = new java.util.HashSet<>();
            order = 0;
            for (int index : table5) {
                String serial = String.format("%04d", ++order);
                String prefix = "房地表五" + index + ".";
                String shareIndex = seqValue(s, prefix, 4);
                if (!shareIndexes.contains(shareIndex)) {
                    throw new BusinessException("房地合一表五 C12 明細序號 " + index
                            + " 股份或出資額序號未對應 C11 股份交易，拒絕匯出");
                }
                covered.add(shareIndex);
                Set<Integer> requiredSeqs = new java.util.HashSet<>();
                if ("3".equals(seqValue(s, prefix, 5))) {
                    requiredSeqs.addAll(List.of(17, 18, 19, 20));
                } else {
                    for (int seq = 17; seq <= 20; seq++) {
                        rejectSeq(s, prefix, seq, "非預售屋（序號 5 非 3）");
                    }
                }
                records.add(manualRecord(s, gui, "C12", serial, prefix,
                        manualCardFields("C12", serial, false,
                                "4,股份或出資額序號,V,4,Y;"
                                + "5,被投資事業所有境內房地代號,V,1,Y+0+1+2+3;"
                                + "6,土地坐落縣市代碼,V,1,N;"
                                + "7,土地坐落鄉鎮市區名稱,NV,7,N;"
                                + "8,土地坐落段,NV,6,N;9,土地坐落小段,NV,6,N;"
                                + "10,土地坐落母地號,V,4,N;"
                                + "11,土地坐落子地號,V,4,N;"
                                + "12,房屋稅籍編號,V,20,N;13,房屋段,NV,6,N;"
                                + "14,房屋小段,NV,6,N;15,房屋建號,V,8,N;"
                                + "16,房屋地址,NV,50,N;"
                                + "17,預售屋建案名稱,NV,52,N;"
                                + "18,預售屋建照字號,NV,52,N;"
                                + "19,預售屋建照核發日,D,7,N;"
                                + "20,預售屋交易棟樓戶,NV,52,N"),
                        Map.of(), Set.of(), requiredSeqs));
            }
            if (!covered.containsAll(shareIndexes)) {
                throw new BusinessException("房地合一 C11 股份或出資額交易須至少"
                        + "一筆表五 C12 明細（推定口徑），拒絕匯出");
            }
        }
        if (!fill245) {
            rejectDetailKeys(s, "房地245\\d+\\..+",
                    "房地合一 24 條之 5 明細宣告免填（房地245填寫=N）");
        } else {
            java.util.TreeSet<Integer> indexes = detailIndexes(s, "房地245");
            if (indexes.isEmpty()) {
                throw new BusinessException("房地合一明細表 C20 宣告應填"
                        + "（房地245填寫=Y），須至少一筆明細（房地2451.4 等），"
                        + "拒絕匯出");
            }
            int order = 0;
            for (int index : indexes) {
                String serial = String.format("%04d", ++order);
                String prefix = "房地245" + index + ".";
                for (int seq : List.of(23, 24, 25)) {
                    requireSeq(s, prefix, seq,
                            "房地合一明細表 C20 成交價額／取得成本／相關費用必要欄位");
                }
                long income = requiredAmount(s, prefix + 23)
                        - requiredAmount(s, prefix + 24)
                        - requiredAmount(s, prefix + 25);
                records.add(manualRecord(s, gui, "C20", serial, prefix,
                        manualCardFields("C20", serial, false,
                                "4,交易項目,V,1,Y+1+2+3;"
                                + "5,土地坐落縣市代碼,V,1,Y;"
                                + "6,土地坐落鄉鎮市區名稱,NV,7,Y;"
                                + "7,土地坐落段,NV,6,Y;8,土地坐落小段,NV,6,Y;"
                                + "9,土地坐落母地號,V,4,Y;"
                                + "10,土地坐落子地號,V,4,Y;"
                                + "11,土地移轉比率分子,N,15,Y;"
                                + "12,土地移轉比率分母,N,15,Y;"
                                + "13,房屋稅籍編號,V,20,Y;14,房屋段,NV,6,Y;"
                                + "15,房屋小段,NV,6,Y;16,房屋建號,V,8,Y;"
                                + "17,房屋地址,NV,50,Y;"
                                + "18,房屋移轉比率分子,N,15,Y;"
                                + "19,房屋移轉比率分母,N,15,Y;"
                                + "20,交易日期,D,7,Y;21,土地取得日期,D,7,Y;"
                                + "22,房屋取得日期,D,7,Y;23,成交價額,N,14,Y;"
                                + "24,取得成本,N,14,Y;25,相關費用或損失,N,14,Y;"
                                + "26,交易所得額,N,14,YV;"
                                + "27,土地漲價總數額,N,14,Y;"
                                + "28,得減除之土地漲價總數額,N,14,Y;"
                                + "29,土地擇一代表註記,V,1,N+Y+N;"
                                + "30,房屋擇一代表註記,V,1,N+Y+N"),
                        Map.of(26, String.valueOf(income)),
                        Set.of(), Set.of()));
            }
        }
        return records;
    }

    /** C11 一筆（條件欄組依交易項目代號；序號 44 衍生）。 */
    private MediaRecord buildRealEstate44(Map<String, String> s, String gui,
                                          String serial, String prefix,
                                          Set<String> shareIndexes) {
        String table = seqValue(s, prefix, 4);
        String item = seqValue(s, prefix, 6);
        if ("1".equals(table)) {
            requireSeq(s, prefix, 5,
                    "房地合一明細表 C11 適用表一交易原因代號必要欄位");
        } else {
            rejectSeq(s, prefix, 5, "非適用表一（序號 4 非 1）");
        }
        Set<Integer> optional = new java.util.HashSet<>();
        Set<Integer> requiredSeqs = new java.util.HashSet<>();
        // 官方必填但僅特定交易項目填寫之欄：15 土地取得日、23 房屋
        // 取得日、28 預售屋取得日、32–36／39 股份欄組
        optional.addAll(List.of(15, 23, 28, 32, 33, 34, 35, 36, 39));
        switch (item) {
            case "0" -> {
                requiredSeqs.addAll(List.of(15, 23));
                rejectRange(s, prefix, 24, 39, "房屋及其坐落基地（序號 6=0）");
            }
            case "1" -> {
                requiredSeqs.add(15);
                rejectSeq(s, prefix, 23, "土地（序號 6=1）");
                rejectRange(s, prefix, 24, 39, "土地（序號 6=1）");
            }
            case "2" -> {
                requiredSeqs.add(23);
                rejectSeq(s, prefix, 15, "房屋使用權（序號 6=2）");
                rejectRange(s, prefix, 24, 39, "房屋使用權（序號 6=2）");
            }
            case "3" -> {
                requiredSeqs.addAll(List.of(24, 25, 26, 27, 28));
                rejectSeq(s, prefix, 15, "預售屋（序號 6=3）");
                rejectSeq(s, prefix, 23, "預售屋（序號 6=3）");
                rejectRange(s, prefix, 29, 39, "預售屋（序號 6=3）");
            }
            case "4" -> {
                requiredSeqs.addAll(List.of(29, 32, 33, 34, 35, 36, 39));
                rejectSeq(s, prefix, 15, "股份或出資額（序號 6=4）");
                rejectSeq(s, prefix, 23, "股份或出資額（序號 6=4）");
                rejectRange(s, prefix, 24, 28, "股份或出資額（序號 6=4）");
                if (seqValue(s, prefix, 30).isBlank()
                        && seqValue(s, prefix, 31).isBlank()) {
                    throw new BusinessException("補充輸入缺少「" + prefix
                            + "30」或「" + prefix + "31」（被投資事業中／英文"
                            + "名稱擇一填寫，官方備註）");
                }
                String shareIndex = seqValue(s, prefix, 29);
                if (!shareIndex.matches("\\d{4}") || "0000".equals(shareIndex)) {
                    throw new BusinessException("補充輸入「" + prefix
                            + "29」股份或出資額序號須為 0001–9999（官方備註）");
                }
                shareIndexes.add(shareIndex);
                checkPercent(s, prefix, 34, "房地合一明細表 C11 ");
            }
            default -> {
                // 序號 6 缺欄／代號錯誤由引擎必填／允許值檢核拒絕
            }
        }
        for (int seq : List.of(41, 42, 43)) {
            requireSeq(s, prefix, seq,
                    "房地合一明細表 C11 成交價額／取得成本／必要費用必要欄位");
        }
        long income = requiredAmount(s, prefix + 41)
                - requiredAmount(s, prefix + 42)
                - requiredAmount(s, prefix + 43);
        return manualRecord(s, gui, "C11", serial, prefix,
                manualCardFields("C11", serial, false,
                        "4,適用表號,V,1,Y+1+2+3;5,交易原因代號,V,1,N+1+2+3+4;"
                        + "6,交易項目代號,V,1,Y+0+1+2+3+4;"
                        + "7,土地坐落縣市代碼,V,1,N;"
                        + "8,土地坐落鄉鎮市區名稱,NV,7,N;"
                        + "9,土地坐落段,NV,6,N;10,土地坐落小段,NV,6,N;"
                        + "11,土地坐落母地號,V,4,N;12,土地坐落子地號,V,4,N;"
                        + "13,土地移轉比率分子,N,15,N;"
                        + "14,土地移轉比率分母,N,15,N;"
                        + "15,土地取得日期,D,7,Y;16,房屋稅籍編號,V,20,N;"
                        + "17,房屋段,NV,6,N;18,房屋小段,NV,6,N;"
                        + "19,房屋建號,V,8,N;20,房屋地址,NV,50,N;"
                        + "21,房屋移轉比率分子,N,15,N;"
                        + "22,房屋移轉比率分母,N,15,N;"
                        + "23,房屋取得日期,D,7,Y;"
                        + "24,預售屋建案名稱,NV,52,N;"
                        + "25,預售屋建照字號,NV,52,N;"
                        + "26,預售屋建照核發日,D,7,N;"
                        + "27,預售屋交易棟樓戶,NV,52,N;"
                        + "28,預售屋取得日期,D,7,Y;"
                        + "29,股份或出資額序號,V,4,N;"
                        + "30,被投資事業中文名稱,NV,30,N;"
                        + "31,被投資事業英文名稱,V,200,N;"
                        + "32,國家代碼,V,2,Y;33,統一編號或稅務識別碼,V,30,Y;"
                        + "34,交易日前一年內最高持股或出資額比例,N,3.2,Y;"
                        + "35,交易時境內房地時價,N,14,Y;"
                        + "36,交易時被投資事業全部股權或資本額時價,N,14,Y;"
                        + "37,股份移轉比率分子,N,15,N;"
                        + "38,股份移轉比率分母,N,15,N;"
                        + "39,股份或出資額取得日期,D,7,Y;"
                        + "40,交易日期,D,7,Y;41,成交價額,N,14,Y;"
                        + "42,取得成本,N,14,Y;43,必要費用,N,14,Y;"
                        + "44,交易所得或損失,N,14,YV;"
                        + "45,土地漲價總數額,N,14,Y;"
                        + "46,土地擇一代表註記,V,1,N+Y+N;"
                        + "47,房屋擇一代表註記,V,1,N+Y+N"),
                Map.of(44, String.valueOf(income)), optional, requiredSeqs);
    }

    private static void rejectRange(Map<String, String> s, String prefix,
                                    int from, int to, String label) {
        for (int seq = from; seq <= to; seq++) {
            rejectSeq(s, prefix, seq, label);
        }
    }

    // ------------------------------------------------------------------
    // W 批：130 投資人明細及分配盈餘表（第 9 頁，3 卡）
    // ------------------------------------------------------------------

    // ------------------------------------------------------------------
    // Y 批：租稅減免前段 A1–A13（全手動補充、宣告制）
    // ------------------------------------------------------------------

    /**
     * Y 批共用口徑：帳上無租稅減免核准／抵減資料來源，全欄人工
     * 補充，鍵為 {@code 租減<表號>明細<序>.<官方序號>}（多筆）或
     * {@code 租減<表號>.<官方序號>}（單筆；AB1 兩卡為
     * {@code 租減AB1卡1.}／{@code 租減AB1卡2.}），序號對照租減
     * Ver114.1 格式文件各卡欄項序號。是否須填逐頁／逐表由使用者
     * 宣告（19 個 {@code 租減…填寫} 鍵，必填 Y／N），系統<b>不做
     * 減免適用性／核准判斷</b>；宣告免填但有明細鍵、宣告應填但
     * 缺明細、缺官方必填、非整元、未知鍵／序號、合計／衍生欄
     * 人工輸入，整份拒絕。必填金額未填不視為 0（比照 X 批）。
     * 投資人（股東）姓名／統一編號／地址等識別資料僅匯出時輸入，
     * 不存 DB、不寫 log，錯誤訊息只指表號／序號／欄名／補充鍵，
     * 不回顯其值。官方備註／欄名明示之公式衍生（不得覆寫）；
     * 抵減率乘算等格式文件未明定之抵減公式不發明、不衍生；
     * 官方未明定之勾稽一律標推定口徑。切分：A1–A16 相異欄位
     * 定義逾 X 批 518 欄甚多，Y 批至第 A13 頁（相異 430 欄、
     * 逐表 892 欄），第 A14 頁起待 Z 批。
     */
    private record ReliefResult(List<MediaRecord> records,
                                List<SeparatePage> separatePages) {}

    private ReliefResult buildTaxRelief(Map<String, String> s, String gui,
                                        int rocYear, IncomeResult income,
                                        boolean earningsExempt) {
        List<MediaRecord> records = new ArrayList<>();
        List<SeparatePage> separatePages = new ArrayList<>();
        records.addAll(buildReliefUrbanRenewal(s, gui));
        records.addAll(buildReliefNotice(s, gui, "A20", "租減A20填寫",
                "依廢止前促進產業升級條例申報減免稅額通報單 A20",
                Set.of("0711", "0921", "1511", "1512", "1611", "1711"),
                List.of("A", "B", "C", "D")));
        records.addAll(buildReliefAnnualCredit(s, gui, income, earningsExempt));
        records.addAll(buildReliefMerger(s, gui, rocYear));
        records.addAll(buildReliefTransfer(s, gui));
        // 通報單 11 表（A8–A10-2 頁；共用 builder，條文代號官方
        // 未列全表者不限制代號值，僅驗 4 位文數字，推定口徑）
        records.addAll(buildReliefNotice(s, gui, "A81", "租減A81填寫",
                "依促進民間參與公共建設法申報減免稅額通報單 A81",
                null, List.of("A", "B", "C", "D")));
        records.addAll(buildReliefNotice(s, gui, "A82", "租減A82填寫",
                "依都市更新條例申報減免稅額通報單 A82",
                null, List.of("A", "B", "C", "D")));
        records.addAll(buildReliefNotice(s, gui, "A84", "租減A84填寫",
                "依新市鎮開發條例申報減免稅額通報單 A84",
                null, List.of("A", "B", "C", "D")));
        records.addAll(buildReliefNotice(s, gui, "A85", "租減A85填寫",
                "依電影法及文化創意產業發展法申報減免稅額通報單 A85",
                null, List.of("A", "B", "C", "D")));
        records.addAll(buildReliefNotice(s, gui, "A91", "租減A91填寫",
                "依廢止前獎勵投資條例申報減免稅額通報單 A91",
                null, List.of("A", "B", "C", "D")));
        records.addAll(buildReliefNotice(s, gui, "A92", "租減A92填寫",
                "依科學工業園區設置管理條例申報減免稅額通報單 A92",
                null, List.of("A", "B", "C", "D")));
        records.addAll(buildReliefNotice(s, gui, "A93", "租減A93填寫",
                "依獎勵民間參與交通建設條例申報減免稅額通報單 A93",
                null, List.of("A", "B", "C", "D")));
        records.addAll(buildReliefNotice(s, gui, "A94", "租減A94填寫",
                "依企業併購法申報減免稅額通報單 A94",
                null, List.of("A", "B", "C", "D")));
        records.addAll(buildReliefNotice(s, gui, "AA1", "租減AA1填寫",
                "依金融機構合併法、所得稅法、中小企業發展條例、發展"
                        + "觀光條例、生技醫藥產業發展條例、資源回收再利用法"
                        + "申報減免稅額通報單 AA1",
                null, List.of("A", "B", "C", "D")));
        // AA2 金額類別另有 E（官方備註：申報上一年度未分配盈餘減除金額）
        records.addAll(buildReliefNotice(s, gui, "AA2", "租減AA2填寫",
                "依產業創新條例、自由貿易港區設置管理條例、國際機場"
                        + "園區發展條例申報減免稅額通報單 AA2",
                null, List.of("A", "B", "C", "D", "E")));
        records.addAll(buildReliefNotice(s, gui, "AA3", "租減AA3填寫",
                "依運動產業發展條例、後備軍人召集優待條例申報減免"
                        + "稅額通報單 AA3",
                null, List.of("A", "B", "C", "D")));
        records.addAll(buildReliefTourism(s, gui));
        records.addAll(buildReliefAcceleratedDepreciation(s, gui));
        ReliefResult equipment = buildReliefEquipment(s, gui, rocYear);
        records.addAll(equipment.records());
        separatePages.addAll(equipment.separatePages());
        // Z 批租稅減免後段 A14 起（同檔續接，目錄序）
        buildTaxReliefZ(s, gui, rocYear, records, separatePages);
        return new ReliefResult(records, separatePages);
    }

    /** 租減明細序號集合（鍵 {@code 租減<表號>明細<序>.<序號>}）。 */
    private static java.util.TreeSet<Integer> reliefIndexes(
            Map<String, String> s, String table) {
        return detailIndexes(s, "租減" + table + "明細");
    }

    private static boolean hasReliefPrefix(Map<String, String> s, String prefix) {
        return s.keySet().stream().anyMatch(key -> key.startsWith(prefix));
    }

    /** 宣告免填時該頁／表全部明細鍵矛盾拒絕。 */
    private static void rejectReliefKeys(Map<String, String> s, String label,
                                         String... prefixes) {
        for (String prefix : prefixes) {
            rejectPrefixKeys(s, prefix, label);
        }
    }

    /** 衍生計算用人工金額（缺欄即拒絕，訊息只指鍵名）。 */
    private static long reliefAmount(Map<String, String> s, String prefix,
                                     int seq) {
        String value = seqValue(s, prefix, seq);
        if (value.isBlank()) {
            throw new BusinessException("補充輸入缺少「" + prefix + seq
                    + "」（必要欄位）");
        }
        return parseYuan(prefix + seq, value);
    }

    /** 項號（V2，自 01 至 99）格式檢核；回傳原值供對應勾稽。 */
    private static String reliefItemNo(Map<String, String> s, String prefix,
                                       int seq, String label) {
        String value = seqValue(s, prefix, seq);
        if (!value.matches("\\d{2}") || "00".equals(value)) {
            throw new BusinessException("補充輸入「" + prefix + seq + "」"
                    + label + "須為 01–99（官方備註）");
        }
        return value;
    }

    /**
     * 減免稅額通報單共用 builder（A20、A81／A82／A84／A85、
     * A91–A94、AA1–AA3，各 42 欄）：序號 4–42 為 13 組
     * （條文代號 V4／金額類別 V1／金額 N14）循環（官方 PS）。
     * 官方 13 組全列必要欄位與實際項目數不一致，本系統語意解讀：
     * 每筆至少一組、組別自第 1 組連續填寫、未用尾組空白
     * （推定口徑，不以虛構代號補齊）；同筆（條文代號，金額類別）
     * 不得重複（官方「循序置放各不同代號之資料」，推定口徑）。
     * allowedCodes 非 null 時條文代號限官方列示代號（A20 六碼）；
     * 其餘表官方未列全表，僅驗 4 位文數字（推定口徑），不發明
     * 代碼表。金額類別 A–D（AA2 另有 E）依官方備註。
     */
    private List<MediaRecord> buildReliefNotice(Map<String, String> s,
                                                String gui, String table,
                                                String declarationKey,
                                                String label,
                                                Set<String> allowedCodes,
                                                List<String> categories) {
        boolean fill = declaration(s, declarationKey);
        String detailName = "租減" + table + "明細";
        if (!fill) {
            rejectDetailKeys(s, detailName + "\\d+\\..+",
                    label + "宣告免填（" + declarationKey + "=N）");
            return List.of();
        }
        java.util.TreeSet<Integer> indexes = reliefIndexes(s, table);
        if (indexes.isEmpty()) {
            throw new BusinessException(label + "宣告應填（" + declarationKey
                    + "=Y），須至少一筆明細（" + detailName + "1.4 等），拒絕匯出");
        }
        List<FieldDef> body = new ArrayList<>();
        for (int group = 1; group <= 13; group++) {
            int seq = 4 + (group - 1) * 3;
            FieldDef code = FieldDef.v(seq, "減免項目(" + group + ")條文代號",
                    4, true);
            if (allowedCodes != null) {
                code = code.allowed(allowedCodes.toArray(new String[0]));
            }
            body.add(code);
            body.add(FieldDef.v(seq + 1, "減免項目(" + group + ")金額類別",
                    1, true).allowed(categories.toArray(new String[0])));
            body.add(FieldDef.n(seq + 2, "減免項目(" + group + ")金額",
                    14, true, false));
        }
        List<FieldDef> fields = manualCardFields(table, "0001", false, body);
        List<MediaRecord> records = new ArrayList<>();
        int order = 0;
        for (int index : indexes) {
            String serial = String.format("%04d", ++order);
            String prefix = detailName + index + ".";
            int usedGroups = 0;
            Set<String> pairs = new java.util.HashSet<>();
            for (int group = 1; group <= 13; group++) {
                int seq = 4 + (group - 1) * 3;
                boolean present = !seqValue(s, prefix, seq).isBlank()
                        || !seqValue(s, prefix, seq + 1).isBlank()
                        || !seqValue(s, prefix, seq + 2).isBlank();
                if (!present) {
                    continue;
                }
                if (group != usedGroups + 1) {
                    throw new BusinessException(label + "明細 " + index
                            + " 減免項目組別須自第 1 組連續填寫（推定口徑），"
                            + "拒絕匯出");
                }
                usedGroups = group;
                String code = seqValue(s, prefix, seq);
                if (allowedCodes == null && !code.matches("[0-9A-Za-z]{4}")) {
                    throw new BusinessException("補充輸入「" + prefix + seq
                            + "」條文代號須為 4 位文數字（推定口徑）");
                }
                if (!pairs.add(code + "|" + seqValue(s, prefix, seq + 1))) {
                    throw new BusinessException(label + "明細 " + index
                            + " 條文代號與金額類別組合重複（推定口徑），"
                            + "拒絕匯出");
                }
            }
            if (usedGroups == 0) {
                throw new BusinessException(label + "明細 " + index
                        + " 須至少填一組減免項目（推定口徑），拒絕匯出");
            }
            Set<Integer> optional = new java.util.HashSet<>();
            for (int group = usedGroups + 1; group <= 13; group++) {
                int seq = 4 + (group - 1) * 3;
                optional.addAll(List.of(seq, seq + 1, seq + 2));
            }
            records.add(manualRecord(s, gui, table, serial, prefix, fields,
                    Map.of(), optional, Set.of()));
        }
        return records;
    }

    /**
     * 租減第 A1 頁都市更新投資抵減（A11 23 欄多筆＋A12 21 欄
     * 單筆彙總）。A11 序號 4 序號依明細序號衍生（001 起，官方
     * 備註）不得覆寫；抵減率上限 100%（推定口徑）；可抵減稅額
     * (M) 之抵減公式格式文件未明定，不衍生、不勾稽（已知限制）。
     * A12 項次別三組依位置衍生 1／2／3（官方備註編碼；序號
     * 18–21 欄名原文作「(2)」，語意應為「(3)」，以語意解讀並
     * 揭露）。宣告應填時兩卡皆須產出（推定口徑）。
     */
    private List<MediaRecord> buildReliefUrbanRenewal(Map<String, String> s,
                                                      String gui) {
        if (!declaration(s, "租減A1填寫")) {
            rejectReliefKeys(s, "租減第 A1 頁都更投資抵減宣告免填（租減A1填寫=N）",
                    "租減A11明細", "租減A12.");
            return List.of();
        }
        java.util.TreeSet<Integer> indexes = reliefIndexes(s, "A11");
        if (indexes.isEmpty()) {
            throw new BusinessException("租減第 A1 頁都更投資抵減宣告應填"
                    + "（租減A1填寫=Y），須至少一筆明細（租減A11明細1.5 等），"
                    + "拒絕匯出");
        }
        List<MediaRecord> records = new ArrayList<>();
        int order = 0;
        for (int index : indexes) {
            String serial = String.format("%04d", ++order);
            String prefix = "租減A11明細" + index + ".";
            checkPercent(s, prefix, 19, "都更投資抵減明細表 A11 ");
            records.add(manualRecord(s, gui, "A11", serial, prefix,
                    manualCardFields("A11", serial, false,
                            "4,序號,V,3,Y;"
                            + "5,都市更新地區名稱,NV,50,Y;"
                            + "6,事業概要開始規劃日期,D,7,Y;"
                            + "7,主管機關審議通過都市更新事業計畫或權利變換計畫核定日期,D,7,Y;"
                            + "8,預定完成日期,D,7,Y;9,實際完成日期,D,7,Y;"
                            + "10,主管機關核發投資抵減證明日期,D,7,Y;"
                            + "11,主管機關核發投資抵減證明文號,NV,30,Y;"
                            + "12,擬定事業概要都市更新事業計畫書及權利變換計畫書製作費用,N,14,Y;"
                            + "13,政府規費,N,14,Y;14,不動產估價費,N,14,Y;"
                            + "15,建築設計費,N,14,Y;"
                            + "16,更新作業其他專業技師報告費及簽證費,N,14,Y;"
                            + "17,都市更新整合說明會協調會及公聽會費用,N,14,Y;"
                            + "18,減政府補助款,N,14,Y;19,抵減率百分比,N,3.2,Y;"
                            + "20,可抵減稅額M,N,14,Y;"
                            + "21,以前年度累計已抵減稅額N,N,14,Y;"
                            + "22,本年度抵減稅額O,N,14,Y;"
                            + "23,屬最後年度不得留抵下年度稅額R,N,14,Y"),
                    Map.of(4, String.format("%03d", index)),
                    Set.of(), Set.of()));
        }
        records.add(manualRecord(s, gui, "A12", "0001", "租減A12.",
                manualCardFields("A12", "0001", true,
                        annualCreditSpec(4, 3, false)),
                Map.of(4, "1", 10, "2", 16, "3"), Set.of(), Set.of()));
        return records;
    }

    /**
     * 各年度投資抵減項次組規格（項次別＋當年度／Y-1～Y-4 金額，
     * 每組 6 欄）：A12 三組、A31 兩組（前置適用表號／法條）、
     * A42 四組、AB1 02 卡四組、AD2 四組（前置適用法條）共用。
     * amountOnly 為 true 時僅產生金額欄（項次別由呼叫端另列）。
     */
    private static String annualCreditSpec(int startSeq, int groups,
                                           boolean amountOnly) {
        StringBuilder spec = new StringBuilder();
        String[] years = {"申報當年度Y", "Y-1年度", "Y-2年度", "Y-3年度",
                "Y-4年度"};
        for (int group = 1; group <= groups; group++) {
            int seq = startSeq + (group - 1) * 6;
            if (!amountOnly) {
                spec.append(seq).append(",項次別(").append(group)
                        .append("),V,1,Y+1+2+3+4;");
            }
            for (int y = 0; y < years.length; y++) {
                spec.append(seq + 1 + y).append(',').append(years[y])
                        .append("抵減稅額(").append(group).append("),N,14,Y;");
            }
        }
        return spec.toString();
    }

    /**
     * 租減第 A3 頁各年度適用各項投資抵減稅額計算明細表
     * （A31 17 欄多筆＋A33 5 欄單筆）。適用法條依適用表號限
     * 官方列示代號（表一 11 碼、表二 4 碼、表三 6 碼）；項次別
     * 兩組人工擇填 1–4 且不得相同（推定口徑）。官方 PS：表一
     * 發展觀光條例第 50 條（5000）不需產出對應 02 卡（A33）；
     * 本系統語意解讀：全數明細皆屬該情形時 A33 可免填，其餘
     * 情形 A33 必填（推定口徑）。A33 序號 4 備註「計入第 1 頁
     * 第 95 欄」、序號 5「計入第 11 頁第 24 欄」，本系統作等額
     * 勾稽（推定口徑）：序號 4 須等於 010 第 95 欄、序號 5 須
     * 等於 160 項次 24（151／160 免填時須為 0）。
     */
    private List<MediaRecord> buildReliefAnnualCredit(Map<String, String> s,
                                                      String gui,
                                                      IncomeResult income,
                                                      boolean earningsExempt) {
        if (!declaration(s, "租減A3填寫")) {
            rejectReliefKeys(s, "租減第 A3 頁各年度投資抵減宣告免填（租減A3填寫=N）",
                    "租減A31明細", "租減A33.");
            return List.of();
        }
        java.util.TreeSet<Integer> indexes = reliefIndexes(s, "A31");
        if (indexes.isEmpty()) {
            throw new BusinessException("租減第 A3 頁各年度投資抵減宣告應填"
                    + "（租減A3填寫=Y），須至少一筆明細（租減A31明細1.4 等），"
                    + "拒絕匯出");
        }
        Map<String, Set<String>> laws = Map.of(
                "1", Set.of("1000", "1021", "3502", "3700", "2900", "5000",
                        "2300", "0530", "0632", "1022", "1023"),
                "2", Set.of("0700", "7000", "1400", "2400"),
                "3", Set.of("4000", "3300", "0730", "0631", "0731", "2711"));
        List<MediaRecord> records = new ArrayList<>();
        boolean needSummary = false;
        int order = 0;
        for (int index : indexes) {
            String serial = String.format("%04d", ++order);
            String prefix = "租減A31明細" + index + ".";
            String tableKind = seqValue(s, prefix, 4);
            String law = seqValue(s, prefix, 5);
            if (laws.containsKey(tableKind) && !laws.get(tableKind).contains(law)) {
                throw new BusinessException("補充輸入「" + prefix + "5」適用法條"
                        + "不在官方表" + tableKind + "列示代號內，拒絕匯出");
            }
            if (!("1".equals(tableKind) && "5000".equals(law))) {
                needSummary = true;
            }
            String item1 = seqValue(s, prefix, 6);
            String item2 = seqValue(s, prefix, 12);
            if (!item1.isBlank() && item1.equals(item2)) {
                throw new BusinessException("各年度投資抵減明細表 A31 明細 "
                        + index + " 項次別兩組不得相同（推定口徑），拒絕匯出");
            }
            records.add(manualRecord(s, gui, "A31", serial, prefix,
                    manualCardFields("A31", serial, false,
                            "4,適用表號,V,1,Y+1+2+3;5,適用法條,V,4,Y;"
                            + annualCreditSpec(6, 2, false))));
        }
        if (needSummary || hasReliefPrefix(s, "租減A33.")) {
            long h = reliefAmount(s, "租減A33.", 4);
            long i = reliefAmount(s, "租減A33.", 5);
            requireEqual("各年度投資抵減 A33 序號 4 抵減當年度營所稅",
                    h, "損益及稅額計算表 010 第 95 欄",
                    income.single().getOrDefault(95, 0L));
            requireEqual("各年度投資抵減 A33 序號 5 抵減未分配盈餘加徵稅額",
                    i, "未分配盈餘申報書 160 項次 24",
                    earningsExempt ? 0L : manualAmount(s, "未分配.24", 0L));
            records.add(manualRecord(s, gui, "A33", "0001", "租減A33.",
                    manualCardFields("A33", "0001", true,
                            "4,抵減當年度營利事業所得稅h,N,14,Y;"
                            + "5,抵減上一年度未分配盈餘加徵稅額i,N,14,Y")));
        }
        return records;
    }

    /**
     * 租減第 A4–A6-1 頁合併、分割、收購投資抵減及虧損扣抵
     * （A41 9 欄、A42 33 欄、A43 16 欄、A44 14 欄、A61 8 欄、
     * A62 12 欄、A64 14 欄）。宣告應填時 A41 至少一筆（項號
     * 01–99 不得重複，推定口徑）；A42 有鍵才產出，項號須對應
     * A41（官方備註），合併分割收購適用法令依適用表號限官方
     * 列示代號、原取得適用法律官方另許「其他：參考法律條文
     * 代號表」故不限制值（僅驗 4 位文數字，推定口徑），項次別
     * 四組依位置衍生 1–4，序號 33 官方備註適用表號為 1 時填列
     * （非 1 時填入拒絕，語意解讀）。A43／A44 須成對產出
     * （推定口徑）；A43 序號 9／15 依欄名公式 (1)-(2) 衍生，
     * 序號 16 欄名原文作「(h-2)」語意應為「(i-2)」（揭露）；
     * A44 與 A43 同符號欄（h-1／i-1／h／i）等額勾稽（推定
     * 口徑）。A61／A62／A64 虧損扣抵三卡須成套產出（推定
     * 口徑）；A62／A64 項號 00 為本申報公司、其餘須對應 A41
     * （官方備註）；比率公式（C=(B)/(A) 等）捨入方式未明定，
     * 不衍生僅驗上限 100%（推定口徑，已知限制）。A64 每家
     * 參與公司 11 筆（申報年度至前 10 年，官方 PS 以 114–104
     * 年度表述，本系統依課稅年度推定），年度須連續遞減；
     * 序號 13 H2=F2+G2、序號 14 I2=E2-H2 依官方備註衍生，
     * 惟申報年度列官方備註 F2／G2／H2／I2 填 0（與 I2 公式
     * 不一致，以備註為準）、前一年度列 F2 填 0，人工填入
     * 非零拒絕。次數別 N(2) 保留前導零。
     */
    private List<MediaRecord> buildReliefMerger(Map<String, String> s,
                                                String gui, int rocYear) {
        if (!declaration(s, "租減A4填寫")) {
            rejectReliefKeys(s,
                    "租減第 A4–A6-1 頁合併分割收購抵減宣告免填（租減A4填寫=N）",
                    "租減A41明細", "租減A42明細", "租減A43.", "租減A44.",
                    "租減A61明細", "租減A62明細", "租減A64明細");
            return List.of();
        }
        java.util.TreeSet<Integer> companyIndexes = reliefIndexes(s, "A41");
        if (companyIndexes.isEmpty()) {
            throw new BusinessException("租減第 A4–A6-1 頁宣告應填"
                    + "（租減A4填寫=Y），須至少一筆參與公司明細"
                    + "（租減A41明細1.4 等），拒絕匯出");
        }
        List<MediaRecord> records = new ArrayList<>();
        Set<String> companyItems = new java.util.HashSet<>();
        int order = 0;
        for (int index : companyIndexes) {
            String serial = String.format("%04d", ++order);
            String prefix = "租減A41明細" + index + ".";
            String item = reliefItemNo(s, prefix, 4, "消滅被分割或被收購公司項號");
            if (!companyItems.add(item)) {
                throw new BusinessException("合併分割收購明細表 A41 項號重複"
                        + "（推定口徑），拒絕匯出");
            }
            records.add(manualRecord(s, gui, "A41", serial, prefix,
                    manualCardFields("A41", serial, false,
                            "4,消滅被分割或被收購公司項號,V,2,Y;"
                            + "5,資料別,V,1,Y;"
                            + "6,消滅被分割或被收購公司名稱,NV,30,Y;"
                            + "7,消滅被分割或被收購公司統一編號,V,8,Y;"
                            + "8,合併分割或收購基準日期,D,7,Y;"
                            + "9,該公司參與註記,V,1,Y+1+2+3"),
                    Map.of(5, "1"), Set.of(), Set.of()));
        }
        // A42 各年度投資抵減（有鍵才產出）
        Map<String, Set<String>> mergerLaws = Map.of(
                "1", Set.of("4222", "2100"),
                "2", Set.of("4222", "1512", "2100"),
                "3", Set.of("4222", "2100"));
        order = 0;
        for (int index : reliefIndexes(s, "A42")) {
            String serial = String.format("%04d", ++order);
            String prefix = "租減A42明細" + index + ".";
            String item = reliefItemNo(s, prefix, 4, "消滅被分割或被收購公司項號");
            if (!companyItems.contains(item)) {
                throw new BusinessException("合併分割收購明細表 A42 明細 "
                        + index + " 項號未對應 A41（官方備註），拒絕匯出");
            }
            String tableKind = seqValue(s, prefix, 6);
            String law = seqValue(s, prefix, 7);
            if (mergerLaws.containsKey(tableKind)
                    && !mergerLaws.get(tableKind).contains(law)) {
                throw new BusinessException("補充輸入「" + prefix + "7」"
                        + "合併分割或收購適用法令不在官方列示代號內，拒絕匯出");
            }
            if (!seqValue(s, prefix, 8).matches("[0-9A-Za-z]{4}")) {
                throw new BusinessException("補充輸入「" + prefix + "8」"
                        + "原取得投資抵減適用法律須為 4 位文數字（推定口徑）");
            }
            Set<Integer> optional = Set.of();
            if ("1".equals(tableKind)) {
                requireSeq(s, prefix, 33,
                        "合併分割收購明細表 A42 適用表號為 1 時序號 33 必要欄位");
            } else {
                optional = Set.of(33);
                rejectSeq(s, prefix, 33, "適用表號非 1（序號 33 僅表號 1 填列）");
            }
            records.add(manualRecord(s, gui, "A42", serial, prefix,
                    manualCardFields("A42", serial, false,
                            "4,消滅被分割或被收購公司項號,V,2,Y;"
                            + "5,資料別,V,1,Y;6,適用表號,V,1,Y+1+2+3;"
                            + "7,合併分割或收購適用法令,V,4,Y;"
                            + "8,原取得投資抵減適用法律,V,4,Y;"
                            + annualCreditSpec(9, 4, false)
                            + "33,投資於各項設備技術研究與發展人才培訓支出,N,14,Y"),
                    Map.of(5, "2", 9, "1", 15, "2", 21, "3", 27, "4"),
                    optional, Set.of()));
        }
        // A43／A44 當年度抵減計算（成對）
        boolean hasA43 = hasReliefPrefix(s, "租減A43.");
        boolean hasA44 = hasReliefPrefix(s, "租減A44.");
        if (hasA43 != hasA44) {
            throw new BusinessException("合併分割收購明細表 A43 與 A44 須成對"
                    + "填寫（推定口徑），拒絕匯出");
        }
        if (hasA43) {
            long seq9 = reliefAmount(s, "租減A43.", 5)
                    - reliefAmount(s, "租減A43.", 7);
            long seq15 = reliefAmount(s, "租減A43.", 11)
                    - reliefAmount(s, "租減A43.", 13);
            records.add(manualRecord(s, gui, "A43", "0001", "租減A43.",
                    manualCardFields("A43", "0001", true,
                            "4,資料別,V,1,Y;"
                            + "5,合併後新設或存續公司應納稅額1,N,14,Y;"
                            + "6,本年度實際抵減之稅額h,N,14,Y;"
                            + "7,獨立計算應納稅額合計數2A,N,14,Y;"
                            + "8,屬各消滅公司本年度實際已抵減投資抵減稅額合計數3h1,N,14,Y;"
                            + "9,屬新設或存續公司應納稅額5,N,14,Y;"
                            + "10,屬新設或存續公司本年度實際已抵減投資抵減稅額6h2,N,14,Y;"
                            + "11,未分配盈餘加徵合併後新設或存續公司應納稅額1,N,14,Y;"
                            + "12,未分配盈餘加徵本年度實際抵減之稅額i,N,14,Y;"
                            + "13,未分配盈餘加徵獨立計算應納稅額合計數2B,N,14,Y;"
                            + "14,未分配盈餘加徵屬各消滅公司已抵減稅額合計數3i1,N,14,Y;"
                            + "15,未分配盈餘加徵屬新設或存續公司應納稅額5,N,14,Y;"
                            + "16,未分配盈餘加徵屬新設或存續公司已抵減稅額6i2,N,14,Y"),
                    Map.of(4, "3", 9, String.valueOf(seq9),
                            15, String.valueOf(seq15)),
                    Set.of(), Set.of()));
            requireEqual("合併分割收購 A44 序號 5 h-1",
                    reliefAmount(s, "租減A44.", 5),
                    "合併分割收購 A43 序號 8 h-1",
                    reliefAmount(s, "租減A43.", 8));
            requireEqual("合併分割收購 A44 序號 6 i-1",
                    reliefAmount(s, "租減A44.", 6),
                    "合併分割收購 A43 序號 14 i-1",
                    reliefAmount(s, "租減A43.", 14));
            requireEqual("合併分割收購 A44 序號 10 h",
                    reliefAmount(s, "租減A44.", 10),
                    "合併分割收購 A43 序號 6 h",
                    reliefAmount(s, "租減A43.", 6));
            requireEqual("合併分割收購 A44 序號 11 i",
                    reliefAmount(s, "租減A44.", 11),
                    "合併分割收購 A43 序號 12 i",
                    reliefAmount(s, "租減A43.", 12));
            records.add(manualRecord(s, gui, "A44", "0001", "租減A44.",
                    manualCardFields("A44", "0001", true,
                            "4,資料別,V,1,Y;5,h減1,N,14,Y;6,i減1,N,14,Y;"
                            + "7,e減1,N,14,Y;8,f減1,N,14,Y;9,g減1,N,14,Y;"
                            + "10,h,N,14,Y;11,i,N,14,Y;12,e,N,14,Y;"
                            + "13,f,N,14,Y;14,g,N,14,Y"),
                    Map.of(4, "4"), Set.of(), Set.of()));
        }
        // A61／A62／A64 虧損扣抵（成套）
        boolean hasA61 = !reliefIndexes(s, "A61").isEmpty();
        boolean hasA62 = !reliefIndexes(s, "A62").isEmpty();
        boolean hasA64 = !reliefIndexes(s, "A64").isEmpty();
        if (hasA61 || hasA62 || hasA64) {
            if (!(hasA61 && hasA62 && hasA64)) {
                throw new BusinessException("合併分割虧損扣抵 A61／A62／A64"
                        + " 須成套填寫（推定口徑），拒絕匯出");
            }
            order = 0;
            for (int index : reliefIndexes(s, "A61")) {
                String serial = String.format("%04d", ++order);
                records.add(manualRecord(s, gui, "A61", serial,
                        "租減A61明細" + index + ".",
                        manualCardFields("A61", serial, false,
                                "4,合併或分割註記,V,1,Y+1+2;"
                                + "5,合併或分割次數別,N,2,Y;"
                                + "6,法令依據,V,1,Y+1+2;"
                                + "7,合併或分割後總股權A,N,14,Y;"
                                + "8,合併或分割基準日,D,7,Y"),
                        Map.of(), Set.of(), Set.of(), Set.of(5)));
            }
            order = 0;
            for (int index : reliefIndexes(s, "A62")) {
                String serial = String.format("%04d", ++order);
                String prefix = "租減A62明細" + index + ".";
                String item = seqValue(s, prefix, 7);
                if (!item.matches("\\d{2}")
                        || (!"00".equals(item) && !companyItems.contains(item))) {
                    throw new BusinessException("合併分割虧損扣抵 A62 明細 "
                            + index + " 項號須為 00（本申報公司）或對應 A41"
                            + "（官方備註），拒絕匯出");
                }
                checkPercent(s, prefix, 9, "合併分割虧損扣抵 A62 ");
                checkPercent(s, prefix, 10, "合併分割虧損扣抵 A62 ");
                checkPercent(s, prefix, 11, "合併分割虧損扣抵 A62 ");
                records.add(manualRecord(s, gui, "A62", serial, prefix,
                        manualCardFields("A62", serial, false,
                                "4,合併或分割註記,V,1,Y+1+2;"
                                + "5,合併或分割次數別,N,2,Y;"
                                + "6,法令依據,V,1,Y+1+2;"
                                + "7,各參與合併或分割公司項號,V,2,Y;"
                                + "8,合併分割後持有股權B,N,14,Y;"
                                + "9,合併分割後持有股權比例C百分比,N,3.2,Y;"
                                + "10,被分割公司股權分割比例B撇百分比,N,3.2,Y;"
                                + "11,比例C撇百分比,N,3.2,Y;"
                                + "12,合併或分割基準日,D,7,Y"),
                        Map.of(), Set.of(), Set.of(), Set.of(5)));
            }
            // A64 每家 11 筆年度列（申報年度至前 10 年遞減）
            java.util.TreeSet<Integer> lossIndexes = reliefIndexes(s, "A64");
            Map<String, List<Integer>> groups = new LinkedHashMap<>();
            for (int index : lossIndexes) {
                String prefix = "租減A64明細" + index + ".";
                String item = seqValue(s, prefix, 7);
                if (!item.matches("\\d{2}")
                        || (!"00".equals(item) && !companyItems.contains(item))) {
                    throw new BusinessException("合併分割虧損扣抵 A64 明細 "
                            + index + " 項號須為 00（本申報公司）或對應 A41"
                            + "（官方備註），拒絕匯出");
                }
                String key = seqValue(s, prefix, 4) + "|"
                        + seqValue(s, prefix, 5) + "|"
                        + seqValue(s, prefix, 6) + "|" + item;
                groups.computeIfAbsent(key, k -> new ArrayList<>()).add(index);
            }
            order = 0;
            for (var entry : groups.entrySet()) {
                List<Integer> group = entry.getValue();
                if (group.size() != 11) {
                    throw new BusinessException("合併分割虧損扣抵 A64 每家參與"
                            + "公司須填滿 11 筆年度紀錄（官方 PS），拒絕匯出");
                }
                for (int row = 0; row < group.size(); row++) {
                    int index = group.get(row);
                    String prefix = "租減A64明細" + index + ".";
                    int expectedYear = rocYear - row;
                    String year = seqValue(s, prefix, 8);
                    if (!year.equals(String.format("%03d", expectedYear))) {
                        throw new BusinessException("合併分割虧損扣抵 A64 明細 "
                                + index + " 年度須依申報年度至前 10 年連續"
                                + "遞減（官方 PS，推定口徑），拒絕匯出");
                    }
                    long e2 = reliefAmount(s, prefix, 10);
                    long f2 = reliefAmount(s, prefix, 11);
                    long g2 = reliefAmount(s, prefix, 12);
                    if (row == 0 && (f2 != 0 || g2 != 0)) {
                        throw new BusinessException("合併分割虧損扣抵 A64 明細 "
                                + index + " 申報年度列 F2／G2 須填 0"
                                + "（官方備註），拒絕匯出");
                    }
                    if (row == 1 && f2 != 0) {
                        throw new BusinessException("合併分割虧損扣抵 A64 明細 "
                                + index + " 前一年度列 F2 須填 0"
                                + "（官方備註），拒絕匯出");
                    }
                    long h2 = f2 + g2;
                    long i2 = row == 0 ? 0L : e2 - h2;
                    String serial = String.format("%04d", ++order);
                    records.add(manualRecord(s, gui, "A64", serial, prefix,
                            manualCardFields("A64", serial, false,
                                    "4,合併或分割註記,V,1,Y+1+2;"
                                    + "5,合併或分割次數別,N,2,Y;"
                                    + "6,法令依據,V,1,Y+1+2;"
                                    + "7,消滅被分割或被收購公司項號,V,2,Y;"
                                    + "8,年度,D,3,Y;"
                                    + "9,核定尚未扣除虧損金額D2,N,14,Y;"
                                    + "10,按比例可扣除金額E2,N,14,Y;"
                                    + "11,截至前年度止累計已扣除餘額F2,N,14,Y;"
                                    + "12,本年度扣除金額G2,N,14,Y;"
                                    + "13,截至本年度止累計扣除金額H2,N,14,Y;"
                                    + "14,截至本年度止未扣除餘額I2,N,14,Y"),
                            Map.of(13, String.valueOf(h2),
                                    14, String.valueOf(i2)),
                            Set.of(), Set.of(), Set.of(5)));
                }
            }
        }
        return records;
    }

    /**
     * 租減第 A7 頁讓與／分割免稅（AP1 8 欄、AP2 16 欄、AP3
     * 7 欄、AP4 12 欄、AP5 9 欄、AP6 11 欄、AP7 12 欄、AP8
     * 5 欄、AP9 12 欄）。宣告應填時 AP1 至少一筆（項號 01–99
     * 不得重複，推定口徑），其餘卡有鍵才產出（讓與／分割分支
     * 由使用者擇填，系統不判斷適用性）。公式衍生：AP2 序號 16
     * (F)=(D)-(E)、AP3 序號 7 帳面價值 (K)=(G)-(H)（AP4 備註
     * 公式推定）、AP4 序號 6 (K)=(G)-(H)／序號 10 (P)=(N)-(K)、
     * AP7 序號 8 (X)=(W)-(V)；AP6 序號 4 固定 1、AP9 序號 5
     * 固定 2 衍生不得覆寫。AP2 收入比例官方備註須大於 50、
     * 上限 100（推定口徑），比率捨入未明定不衍生。AP4 合計與
     * AP3 明細加總等額勾稽（推定口徑，兩卡皆產出時）；AP5 項號
     * 須對應 AP1（推定口徑）；AP7 每部門須有合計列（官方 PS：
     * 合計數存放於該部門最後一筆之下一筆；PS 原文稱序號 6 填
     * 「合計」，惟序號 5 為項目名稱、序號 6 為價值，以語意
     * 解讀序號 5 填「合計」並揭露），合計列 (V)／(W)／(X) 須
     * 等於該部門明細加總（推定口徑）；AP8／AP9 部門項號須
     * 對應 AP7（推定口徑，AP7 產出時）。證號註記依通則第 8 點
     * 代碼。股東姓名／統一編號／地址為識別資料，錯誤不回顯。
     */
    private List<MediaRecord> buildReliefTransfer(Map<String, String> s,
                                                  String gui) {
        if (!declaration(s, "租減A7填寫")) {
            rejectReliefKeys(s, "租減第 A7 頁讓與分割免稅宣告免填（租減A7填寫=N）",
                    "租減AP1明細", "租減AP2.", "租減AP3明細", "租減AP4.",
                    "租減AP5明細", "租減AP6明細", "租減AP7明細",
                    "租減AP8明細", "租減AP9明細");
            return List.of();
        }
        java.util.TreeSet<Integer> companyIndexes = reliefIndexes(s, "AP1");
        if (companyIndexes.isEmpty()) {
            throw new BusinessException("租減第 A7 頁宣告應填（租減A7填寫=Y），"
                    + "須至少一筆受讓公司明細（租減AP1明細1.4 等），拒絕匯出");
        }
        List<MediaRecord> records = new ArrayList<>();
        Set<String> companyItems = new java.util.HashSet<>();
        int order = 0;
        for (int index : companyIndexes) {
            String serial = String.format("%04d", ++order);
            String prefix = "租減AP1明細" + index + ".";
            String item = reliefItemNo(s, prefix, 4, "受讓公司項號");
            if (!companyItems.add(item)) {
                throw new BusinessException("讓與分割免稅明細表 AP1 項號重複"
                        + "（推定口徑），拒絕匯出");
            }
            records.add(manualRecord(s, gui, "AP1", serial, prefix,
                    manualCardFields("AP1", serial, false,
                            "4,受讓或分割後既存或新設公司項號,V,2,Y;"
                            + "5,讓與或分割註記,V,1,Y+1+2;"
                            + "6,公司名稱,NV,30,Y;7,統一編號,V,8,Y;"
                            + "8,基準日期,D,7,Y")));
        }
        if (hasReliefPrefix(s, "租減AP2.")) {
            for (int seq = 11; seq <= 13; seq++) {
                String value = seqValue(s, "租減AP2.", seq);
                checkPercent(s, "租減AP2.", seq, "讓與分割免稅明細表 AP2 ");
                if (!value.isBlank()
                        && new BigDecimal(value).compareTo(
                                new BigDecimal("50")) <= 0) {
                    throw new BusinessException("讓與分割免稅明細表 AP2 序號 "
                            + seq + " 讓與營業項目收入比例須大於 50"
                            + "（官方備註），拒絕匯出");
                }
            }
            long f = reliefAmount(s, "租減AP2.", 14)
                    - reliefAmount(s, "租減AP2.", 15);
            records.add(manualRecord(s, gui, "AP2", "0001", "租減AP2.",
                    manualCardFields("AP2", "0001", true,
                            "4,讓與營業項目名稱,NV,25,Y;"
                            + "5,讓與營業項目收入A前一年度,N,14,Y;"
                            + "6,讓與營業項目收入A前二年度,N,14,Y;"
                            + "7,讓與營業項目收入A前三年度,N,14,Y;"
                            + "8,全部營業收入B前一年度,N,14,Y;"
                            + "9,全部營業收入B前二年度,N,14,Y;"
                            + "10,全部營業收入B前三年度,N,14,Y;"
                            + "11,讓與營業項目收入比例C前一年度百分比,N,3.2,Y;"
                            + "12,讓與營業項目收入比例C前二年度百分比,N,3.2,Y;"
                            + "13,讓與營業項目收入比例C前三年度百分比,N,3.2,Y;"
                            + "14,讓與營業項目價格D,N,14,Y;"
                            + "15,讓與營業項目成本及費用E,N,14,Y;"
                            + "16,讓與營業項目損益F,N,14,YV"),
                    Map.of(16, String.valueOf(f)), Set.of(), Set.of()));
        }
        long sumG = 0;
        long sumH = 0;
        order = 0;
        for (int index : reliefIndexes(s, "AP3")) {
            String serial = String.format("%04d", ++order);
            String prefix = "租減AP3明細" + index + ".";
            long g = reliefAmount(s, prefix, 5);
            long h = reliefAmount(s, prefix, 6);
            sumG += g;
            sumH += h;
            records.add(manualRecord(s, gui, "AP3", serial, prefix,
                    manualCardFields("AP3", serial, false,
                            "4,讓與財產名稱,NV,25,Y;"
                            + "5,讓與財產成本G,N,14,Y;"
                            + "6,截至讓與日止累計折舊攤折數H,N,14,Y;"
                            + "7,截至讓與日之帳面價值K,N,14,Y"),
                    Map.of(7, String.valueOf(g - h)), Set.of(), Set.of()));
        }
        if (hasReliefPrefix(s, "租減AP4.")) {
            if (order > 0) {
                requireEqual("讓與分割免稅 AP4 序號 4 合計讓與財產成本",
                        reliefAmount(s, "租減AP4.", 4),
                        "讓與分割免稅 AP3 明細成本加總", sumG);
                requireEqual("讓與分割免稅 AP4 序號 5 合計累計折舊",
                        reliefAmount(s, "租減AP4.", 5),
                        "讓與分割免稅 AP3 明細累計折舊加總", sumH);
            }
            checkPercent(s, "租減AP4.", 8, "讓與分割免稅明細表 AP4 ");
            long k = reliefAmount(s, "租減AP4.", 4)
                    - reliefAmount(s, "租減AP4.", 5);
            long p = reliefAmount(s, "租減AP4.", 9) - k;
            records.add(manualRecord(s, gui, "AP4", "0001", "租減AP4.",
                    manualCardFields("AP4", "0001", true,
                            "4,合計讓與財產成本G,N,14,Y;"
                            + "5,合計截至讓與日止累計折舊攤折數H,N,14,Y;"
                            + "6,合計截至讓與日之帳面價值K,N,14,Y;"
                            + "7,截至讓與日止資產負債表資產總額L,N,14,Y;"
                            + "8,讓與財產比例M百分比,N,3.2,Y;"
                            + "9,讓與財產價格N,N,14,Y;"
                            + "10,讓與財產損益P,N,14,YV;"
                            + "11,讓與營業或財產所得免徵營所稅合計數T,N,14,YV;"
                            + "12,已辦理減資金額,N,14,Y"),
                    Map.of(6, String.valueOf(k), 10, String.valueOf(p)),
                    Set.of(), Set.of()));
        }
        order = 0;
        for (int index : reliefIndexes(s, "AP5")) {
            String serial = String.format("%04d", ++order);
            String prefix = "租減AP5明細" + index + ".";
            String item = seqValue(s, prefix, 4);
            if (!companyItems.contains(item)) {
                throw new BusinessException("讓與分割免稅明細表 AP5 明細 "
                        + index + " 項號未對應 AP1（推定口徑），拒絕匯出");
            }
            checkPercent(s, prefix, 8, "讓與分割免稅明細表 AP5 ");
            records.add(manualRecord(s, gui, "AP5", serial, prefix,
                    manualCardFields("AP5", serial, false,
                            "4,受讓或分割後既存或新設公司項號,N,2,Y;"
                            + "5,取得受讓公司具表決權股數Y,N,14,Y;"
                            + "6,取得受讓公司具表決權總金額R,N,14,Y;"
                            + "7,本次讓與營業及財產價格合計Q,N,14,Y;"
                            + "8,具表決權股份佔全部讓與價格比例S百分比,N,3.2,Y;"
                            + "9,免徵營利事業所得額T,N,14,YV"),
                    Map.of(), Set.of(), Set.of(), Set.of(4)));
        }
        order = 0;
        for (int index : reliefIndexes(s, "AP6")) {
            String serial = String.format("%04d", ++order);
            records.add(manualRecord(s, gui, "AP6", serial,
                    "租減AP6明細" + index + ".",
                    manualCardFields("AP6", serial, false,
                            "4,讓與或分割註記,V,1,Y;"
                            + "5,投資人股東名稱,NV,30,Y;"
                            + "6,身分證營利事業統一編號,V,10,Y;"
                            + "7,證號註記,V,1,Y+0+1+2+4+5+6+7+8;"
                            + "8,出生設立日期,D,7,Y;"
                            + "9,戶籍營業地址,NV,50,Y;"
                            + "10,分配股份數Y,N,14,Y;"
                            + "11,每股價值,N,12.1,Y"),
                    Map.of(4, "1"), Set.of(), Set.of()));
        }
        // AP7 分割部門損益（含合計列）
        java.util.TreeSet<Integer> divisionIndexes = reliefIndexes(s, "AP7");
        Set<String> divisionItems = new java.util.HashSet<>();
        Map<String, long[]> divisionSums = new LinkedHashMap<>();
        Map<String, Integer> divisionLast = new LinkedHashMap<>();
        for (int index : divisionIndexes) {
            String prefix = "租減AP7明細" + index + ".";
            String item = seqValue(s, prefix, 4);
            divisionItems.add(item);
            divisionLast.put(item, index);
            if (!"合計".equals(seqValue(s, prefix, 5))) {
                long[] sums = divisionSums.computeIfAbsent(item,
                        k -> new long[3]);
                sums[0] += reliefAmount(s, prefix, 6);
                sums[1] += reliefAmount(s, prefix, 7);
                sums[2] += reliefAmount(s, prefix, 7)
                        - reliefAmount(s, prefix, 6);
            }
        }
        order = 0;
        for (int index : divisionIndexes) {
            String serial = String.format("%04d", ++order);
            String prefix = "租減AP7明細" + index + ".";
            String item = seqValue(s, prefix, 4);
            boolean totalRow = "合計".equals(seqValue(s, prefix, 5));
            if (divisionLast.get(item) == index && !totalRow) {
                throw new BusinessException("讓與分割免稅明細表 AP7 部門項號 "
                        + item + " 缺合計列（官方 PS），拒絕匯出");
            }
            if (totalRow) {
                long[] sums = divisionSums.getOrDefault(item, new long[3]);
                requireEqual("讓與分割免稅 AP7 合計列序號 6 帳面價值",
                        reliefAmount(s, prefix, 6),
                        "讓與分割免稅 AP7 部門明細帳面價值加總", sums[0]);
                requireEqual("讓與分割免稅 AP7 合計列序號 7 出讓價格",
                        reliefAmount(s, prefix, 7),
                        "讓與分割免稅 AP7 部門明細出讓價格加總", sums[1]);
            }
            checkPercent(s, prefix, 12, "讓與分割免稅明細表 AP7 ");
            long x = reliefAmount(s, prefix, 7) - reliefAmount(s, prefix, 6);
            records.add(manualRecord(s, gui, "AP7", serial, prefix,
                    manualCardFields("AP7", serial, false,
                            "4,被分割之獨立營運部門項號,N,2,Y;"
                            + "5,獨立營運部門資產負債項目,NV,10,Y;"
                            + "6,截至分割基準日止帳面價值V,N,14,YV;"
                            + "7,獨立營運部門資產負債出讓價格W,N,14,YV;"
                            + "8,分割損益X,N,14,YV;"
                            + "9,備註,NV,80,N;"
                            + "10,取得受讓公司具表決權股數Y,N,14,Y;"
                            + "11,取得受讓公司具表決權總金額R,N,14,Y;"
                            + "12,具表決權股份總金額占全部出讓價格比例S百分比,N,3.2,Y"),
                    Map.of(8, String.valueOf(x)), Set.of(), Set.of(),
                    Set.of(4)));
        }
        order = 0;
        for (int index : reliefIndexes(s, "AP8")) {
            String serial = String.format("%04d", ++order);
            String prefix = "租減AP8明細" + index + ".";
            if (!divisionIndexes.isEmpty()
                    && !divisionItems.contains(seqValue(s, prefix, 4))) {
                throw new BusinessException("讓與分割免稅明細表 AP8 明細 "
                        + index + " 部門項號未對應 AP7（推定口徑），拒絕匯出");
            }
            records.add(manualRecord(s, gui, "AP8", serial, prefix,
                    manualCardFields("AP8", serial, false,
                            "4,被分割之獨立營運部門項號,N,2,Y;"
                            + "5,分割產生之所得X,N,14,Y"),
                    Map.of(), Set.of(), Set.of(), Set.of(4)));
        }
        order = 0;
        for (int index : reliefIndexes(s, "AP9")) {
            String serial = String.format("%04d", ++order);
            String prefix = "租減AP9明細" + index + ".";
            if (!divisionIndexes.isEmpty()
                    && !divisionItems.contains(seqValue(s, prefix, 4))) {
                throw new BusinessException("讓與分割免稅明細表 AP9 明細 "
                        + index + " 部門項號未對應 AP7（推定口徑），拒絕匯出");
            }
            records.add(manualRecord(s, gui, "AP9", serial, prefix,
                    manualCardFields("AP9", serial, false,
                            "4,被分割之獨立營運部門項號,N,2,Y;"
                            + "5,讓與或分割註記,V,1,Y;"
                            + "6,投資人股東名稱,NV,30,Y;"
                            + "7,身分證營利事業統一編號,V,10,Y;"
                            + "8,證號註記,V,1,Y+0+1+2+4+5+6+7+8;"
                            + "9,出生設立日期,D,7,Y;"
                            + "10,戶籍營業地址,NV,50,Y;"
                            + "11,分配股份數Y,N,14,Y;"
                            + "12,每股價值,N,12.1,Y"),
                    Map.of(5, "2"), Set.of(), Set.of(), Set.of(4)));
        }
        return records;
    }

    /**
     * 租減第 A11 頁觀光投資抵減（AB1 01 卡 21 欄流水號 0001＋
     * 02 卡 27 欄流水號 0002，同表號兩筆）。01 卡 (A)／(B)／(C)
     * 細項金額全手動，抵減公式格式文件未明定，不衍生合計
     * （已知限制）；02 卡項次別四組依位置衍生 1–4。宣告應填
     * 時兩卡皆須產出（推定口徑）。
     */
    private List<MediaRecord> buildReliefTourism(Map<String, String> s,
                                                String gui) {
        if (!declaration(s, "租減AB1填寫")) {
            rejectReliefKeys(s, "租減第 A11 頁觀光投資抵減宣告免填（租減AB1填寫=N）",
                    "租減AB1卡1.", "租減AB1卡2.");
            return List.of();
        }
        StringBuilder spec = new StringBuilder();
        String[] items = {"A配合政府參與國際觀光宣傳推廣1",
                "A配合政府參與國際觀光宣傳推廣2",
                "A配合政府參與國際觀光宣傳推廣3",
                "A配合政府參與國際觀光宣傳推廣4",
                "A配合政府參與國際觀光宣傳推廣5",
                "B配合政府參加國際觀光組織及旅遊展覽1",
                "B配合政府參加國際觀光組織及旅遊展覽2",
                "B配合政府參加國際觀光組織及旅遊展覽3",
                "B配合政府參加國際觀光組織及旅遊展覽4",
                "B配合政府參加國際觀光組織及旅遊展覽5",
                "B配合政府參加國際觀光組織及旅遊展覽6",
                "C配合政府推廣國際會議及會議旅遊1",
                "C配合政府推廣國際會議及會議旅遊2",
                "C配合政府推廣國際會議及會議旅遊3",
                "C配合政府推廣國際會議及會議旅遊4",
                "C配合政府推廣國際會議及會議旅遊5",
                "C配合政府推廣國際會議及會議旅遊6",
                "C配合政府推廣國際會議及會議旅遊7"};
        for (int i = 0; i < items.length; i++) {
            spec.append(4 + i).append(',').append(items[i]).append(",N,14,Y;");
        }
        return List.of(
                manualRecord(s, gui, "AB1", "0001", "租減AB1卡1.",
                        manualCardFields("AB1", "0001", true, spec.toString())),
                manualRecord(s, gui, "AB1", "0002", "租減AB1卡2.",
                        manualCardFields("AB1", "0002", true,
                                annualCreditSpec(4, 4, false)),
                        Map.of(4, "1", 10, "2", 16, "3", 22, "4"),
                        Set.of(), Set.of()));
    }

    /**
     * 租減第 A12 頁申請縮短耐用年數加速折舊清單（AC1 25 欄
     * 多筆，每一設備一筆）。依據條例註記官方列 1／3／4／5／6
     * （無 2）、加速折舊註記 1–6、折舊方法 1–3。公式衍生：
     * 序號 15 (A-B)、20 (D)-(C)、22 F=E+D、23 H=A-E、
     * 24 G=A-F（欄名／備註明示），不得覆寫。
     */
    private List<MediaRecord> buildReliefAcceleratedDepreciation(
            Map<String, String> s, String gui) {
        if (!declaration(s, "租減AC1填寫")) {
            rejectDetailKeys(s, "租減AC1明細\\d+\\..+",
                    "租減第 A12 頁縮短耐用年數宣告免填（租減AC1填寫=N）");
            return List.of();
        }
        java.util.TreeSet<Integer> indexes = reliefIndexes(s, "AC1");
        if (indexes.isEmpty()) {
            throw new BusinessException("租減第 A12 頁宣告應填（租減AC1填寫=Y），"
                    + "須至少一筆明細（租減AC1明細1.4 等），拒絕匯出");
        }
        List<MediaRecord> records = new ArrayList<>();
        int order = 0;
        for (int index : indexes) {
            String serial = String.format("%04d", ++order);
            String prefix = "租減AC1明細" + index + ".";
            long a = reliefAmount(s, prefix, 13);
            long b = reliefAmount(s, prefix, 14);
            long c = reliefAmount(s, prefix, 17);
            long d = reliefAmount(s, prefix, 19);
            long e = reliefAmount(s, prefix, 21);
            long f = e + d;
            records.add(manualRecord(s, gui, "AC1", serial, prefix,
                    manualCardFields("AC1", serial, false,
                            "4,依據條例註記,V,1,Y+1+3+4+5+6;"
                            + "5,加速折舊註記,V,1,Y+1+2+3+4+5+6;"
                            + "6,折舊方法,V,1,Y+1+2+3;"
                            + "7,資產名稱,NV,15,Y;8,核准日期,D,7,Y;"
                            + "9,核准文號,NV,30,Y;10,單位,NV,2,Y;"
                            + "11,數量,N,10,Y;12,取得日期,D,7,Y;"
                            + "13,取得價格A,N,14,Y;14,預留殘值B,N,14,Y;"
                            + "15,取得價格減預留殘值,N,14,Y;"
                            + "16,一般折舊耐用年數,N,2,Y;"
                            + "17,一般折舊法折舊數C,N,14,Y;"
                            + "18,加速折舊耐用年數,N,2,Y;"
                            + "19,加速折舊法折舊數D,N,14,Y;"
                            + "20,減免所得額,N,14,YV;"
                            + "21,截至上期止累計加速折舊金額E,N,14,Y;"
                            + "22,截至本期止累計加速折舊額F,N,14,Y;"
                            + "23,上期未折減餘額H,N,14,Y;"
                            + "24,本期未折減餘額G,N,14,Y;"
                            + "25,備註,NV,75,N"),
                    Map.of(15, String.valueOf(a - b),
                            20, String.valueOf(d - c),
                            22, String.valueOf(f),
                            23, String.valueOf(a - e),
                            24, String.valueOf(a - f)),
                    Set.of(), Set.of()));
        }
        return records;
    }

    /**
     * 租減第 A13 頁設備或技術投資抵減（AD1 23 欄多筆，每一
     * 設備一筆＋AD2 28 欄多筆各年度計算）。適用法條限官方
     * 3700／2900；AD2 法條須對應 AD1 明細法條（推定口徑），
     * 項次別四組依位置衍生 1–4。AD1 序號 21 (Q)=(M)-(N)-(O)-(R)
     * 依官方備註衍生；抵減率上限 100%、抵減年限起年不得大於
     * 迄年（推定口徑）；可抵減稅額 (M) 公式未明定不衍生。
     * AA 批三態宣告（租減AD填寫 Y／S／N）：Y 主檔內含（流水號
     * 0001 起）、S 另採媒申（主檔僅 AD1 A000 宣告卡，明細產出
     * .X01 獨立檔，資料別 1／2 區分兩卡）、N 免填。宣告應填
     * （Y／S）時兩卡皆須至少一筆（推定口徑）。
     */
    private ReliefResult buildReliefEquipment(Map<String, String> s,
                                              String gui, int rocYear) {
        char mode = declaration3(s, "租減AD填寫");
        if (mode == 'N') {
            rejectReliefKeys(s, "租減第 A13 頁設備技術抵減宣告免填（租減AD填寫=N）",
                    "租減AD1明細", "租減AD2明細");
            return new ReliefResult(List.of(), List.of());
        }
        java.util.TreeSet<Integer> indexes = reliefIndexes(s, "AD1");
        java.util.TreeSet<Integer> annualIndexes = reliefIndexes(s, "AD2");
        if (indexes.isEmpty() || annualIndexes.isEmpty()) {
            throw new BusinessException("租減第 A13 頁宣告應填（租減AD填寫="
                    + mode + "），AD1 與 AD2 皆須至少一筆明細（推定口徑），拒絕匯出");
        }
        String ad1Spec = "4,適用法條,V,4,Y+3700+2900;"
                + "5,投資類別,V,1,Y+1+2;"
                + "6,機器設備或技術名稱,NV,30,Y;"
                + "7,數量,N,10,Y;8,單位,NV,2,Y;"
                + "9,訂購日期,D,7,Y;10,交貨日期,D,7,Y;"
                + "11,預訂安裝日期,D,7,Y;"
                + "12,目的事業主管機關核發證明日期,D,7,Y;"
                + "13,目的事業主管機關核發證明文號,NV,30,Y;"
                + "14,購置來源,V,1,Y+1+2+3;"
                + "15,實際成本,N,14,Y;16,抵減率百分比,N,3.2,Y;"
                + "17,可抵減稅額M,N,14,Y;"
                + "18,以前年度累計已抵減稅額N,N,14,Y;"
                + "19,本年度抵減稅額O,N,14,Y;"
                + "20,屬最後年度不得留抵下年度稅額R,N,14,Y;"
                + "21,尚未抵減稅額Q,N,14,Y;"
                + "22,抵減年限起年,D,3,Y;23,抵減年限迄年,D,3,Y";
        List<AssembledRecord> ad1 = new ArrayList<>();
        Set<String> laws = new java.util.HashSet<>();
        int order = 0;
        for (int index : indexes) {
            String serial = String.format("%04d", ++order);
            String prefix = "租減AD1明細" + index + ".";
            laws.add(seqValue(s, prefix, 4));
            checkPercent(s, prefix, 16, "設備技術投資抵減明細表 AD1 ");
            String startYear = seqValue(s, prefix, 22);
            String endYear = seqValue(s, prefix, 23);
            if (startYear.matches("\\d{3}") && endYear.matches("\\d{3}")
                    && Integer.parseInt(startYear) > Integer.parseInt(endYear)) {
                throw new BusinessException("設備技術投資抵減明細表 AD1 明細 "
                        + index + " 抵減年限起年大於迄年（推定口徑），拒絕匯出");
            }
            long q = reliefAmount(s, prefix, 17) - reliefAmount(s, prefix, 18)
                    - reliefAmount(s, prefix, 19) - reliefAmount(s, prefix, 20);
            ad1.add(manualRecordAssembled(s, gui, "AD1", serial, prefix,
                    manualCardFields("AD1", serial, false, ad1Spec),
                    Map.of(21, String.valueOf(q)), Set.of(), Set.of(),
                    Set.of()));
        }
        List<AssembledRecord> ad2 = new ArrayList<>();
        order = 0;
        for (int index : annualIndexes) {
            String serial = String.format("%04d", ++order);
            String prefix = "租減AD2明細" + index + ".";
            if (!laws.contains(seqValue(s, prefix, 4))) {
                throw new BusinessException("設備技術投資抵減明細表 AD2 明細 "
                        + index + " 適用法條未對應 AD1 明細（推定口徑），"
                        + "拒絕匯出");
            }
            ad2.add(manualRecordAssembled(s, gui, "AD2", serial, prefix,
                    manualCardFields("AD2", serial, false,
                            "4,適用法條,V,4,Y+3700+2900;"
                                    + annualCreditSpec(5, 4, false)),
                    Map.of(5, "1", 11, "2", 17, "3", 23, "4"),
                    Set.of(), Set.of(), Set.of()));
        }
        if (mode == 'Y') {
            List<MediaRecord> records = new ArrayList<>();
            ad1.forEach(a -> records.add(a.record()));
            ad2.forEach(a -> records.add(a.record()));
            return new ReliefResult(records, List.of());
        }
        // AA 批另採（S）：主檔僅 AD1 A000 宣告卡（官方 PS：01 卡
        // 只需統編／表號／流水號，02 卡明細不需要），明細產出
        // .X01 獨立檔（02 卡資料別 1、24 欄含年度欄；03 卡
        // 資料別 2、28 欄；流水號各自 0000001 起）。
        List<MediaRecord> separateRecords = new ArrayList<>();
        for (int i = 0; i < ad1.size(); i++) {
            separateRecords.add(toSeparateRecord("AD1另採02卡", ad1.get(i),
                    String.format("%07d", i + 1), "1",
                    "申報投資設備或技術適用投資抵減稅額明細表年度", rocYear,
                    false, Map.of()));
        }
        for (int i = 0; i < ad2.size(); i++) {
            separateRecords.add(toSeparateRecord("AD2另採03卡", ad2.get(i),
                    String.format("%07d", i + 1), "2", null, rocYear,
                    false, Map.of()));
        }
        return new ReliefResult(
                List.of(declarationCard("AD1", parseSpec(ad1Spec), gui)),
                List.of(new SeparatePage(".X01",
                        "租減第 A13 頁設備或技術投資抵減另採媒申",
                        List.of("AD1另採02卡", "AD2另採03卡"),
                        separateRecords)));
    }

    private record InvestorsResult(List<MediaRecord> records, boolean needC4,
                                   SeparatePage separatePage) {}

    /** 證號註記允許值（格式通則第 8 點）。 */
    private static final Set<String> ID_NOTE_VALUES = Set.of(
            "0", "1", "2", "4", "5", "6", "7", "8");

    /**
     * 130 組裝：{@code 投資人情形} 必填（一般／免填／另採媒申）與
     * {@code 是否需填C4} 必填（01 卡序號 16 官方必填不可空白）。
     * 免填（流水號 {@code ****}，申報書填寫需知（二））主檔僅
     * 產出 01 卡一筆，序號 4–15 空白、序號 16 填是否需填 C4
     * （01 卡附註 6），明細鍵矛盾拒絕。另採媒申（AA 批）主檔
     * 僅 A000 宣告卡（序號 16、序號 19 另採方式
     * {@code 投資人另採方式} 1 媒體／2 網路必填），明細同一般
     * 情形組裝後產出 .K01 獨立檔（02／03／04 卡，流水號
     * 0000000 起，刪另採方式欄、加年度欄）。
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
                                           String orgType, int rocYear) {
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
        if ("免填".equals(situation)) {
            for (String key : s.keySet()) {
                if (key.startsWith("投資人資本.") || key.matches("投資人\\d+\\..+")
                        || key.startsWith("擴建")) {
                    throw new BusinessException("投資人明細表 130 情形為免填"
                            + "（01 卡附註 6 僅需統編／表號／流水號／是否需填 C4），"
                            + "補充輸入「" + key + "」與之矛盾，拒絕匯出");
                }
            }
            rejectIfPresent(s, "無票面金額股", "決算未辦上年度", "投資人另採方式");
            List<FieldDef> fields = investorCard01Fields("****", false);
            List<String> values = new ArrayList<>(List.of(gui, "130", "****"));
            for (int seq = 4; seq <= 15; seq++) {
                values.add("");
            }
            values.add(needC4Value);
            values.add("");
            values.add("");
            values.add("");
            return new InvestorsResult(List.of(CitMediaFormatEngine.buildRecord(
                    new CardDef("130", "****", fields), values)), needC4, null);
        }
        boolean separate = "另採媒申".equals(situation);
        String separateMethod = "";
        if (separate) {
            separateMethod = required(s, "投資人另採方式");
            if (!Set.of("1", "2").contains(separateMethod)) {
                throw new BusinessException("補充輸入「投資人另採方式」須為 1"
                        + "（另採媒體申報）或 2（另採網路申報）");
            }
        } else {
            rejectIfPresent(s, "投資人另採方式");
        }
        List<AssembledRecord> assembled = buildInvestorDetail(s, gui, orgType,
                needC4Value);
        if (!separate) {
            return new InvestorsResult(
                    assembled.stream().map(AssembledRecord::record).toList(),
                    needC4, null);
        }
        // AA 批另採：主檔僅 A000 宣告卡（序號 16 是否需填 C4、
        // 序號 19 另採方式必填，01 卡附註 6），明細產出 .K01
        // 獨立檔（02 卡 18 欄刪另採欄加年度欄、03 卡 6 欄、
        // 04 卡 25 欄；流水號 0000000／0000001／0000002 起；
        // 是否需填 C4 另採必要 N，仍以補充鍵值填列）。
        List<FieldDef> fields = investorCard01Fields("A000", false);
        List<String> values = new ArrayList<>(List.of(gui, "130", "A000"));
        for (int seq = 4; seq <= 15; seq++) {
            values.add("");
        }
        values.add(needC4Value);
        values.add("");
        values.add("");
        values.add(separateMethod);
        MediaRecord declaration = CitMediaFormatEngine.buildRecord(
                new CardDef("130", "A000", fields), values);
        List<MediaRecord> separateRecords = new ArrayList<>();
        separateRecords.add(toSeparateRecord("130另採02卡", assembled.get(0),
                "0000000", null, "營所稅申報書表年度", rocYear, true,
                Map.of(16, false)));
        separateRecords.add(toSeparateRecord("130另採03卡", assembled.get(1),
                "0000001", null, null, rocYear, false, Map.of()));
        for (int i = 2; i < assembled.size(); i++) {
            String serial7 = String.format("%07d", i);
            separateRecords.add(toSeparateRecord("130另採04卡",
                    assembled.get(i), serial7, null, null, rocYear, false,
                    Map.of()));
        }
        return new InvestorsResult(List.of(declaration), needC4,
                new SeparatePage(".K01", "第 9 頁投資人明細及分配盈餘表另採媒申",
                        List.of("130另採02卡", "130另採03卡", "130另採04卡"),
                        separateRecords));
    }

    /** 130 明細三卡組裝（一般與另採共用值組裝／衍生／勾稽）。 */
    private List<AssembledRecord> buildInvestorDetail(Map<String, String> s,
                                                      String gui,
                                                      String orgType,
                                                      String needC4Value) {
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
        List<AssembledRecord> assembled = new ArrayList<>();
        List<FieldDef> card01Fields = investorCard01Fields("0000", true);
        List<String> card01Values = List.of(gui, "130", "0000",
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
                optional(s, "決算未辦上年度"), "");
        assembled.add(new AssembledRecord(card01Fields, card01Values,
                CitMediaFormatEngine.buildRecord(
                        new CardDef("130", "0000", card01Fields), card01Values)));
        // 02 卡擴建計畫（7 欄，人工選填）
        List<FieldDef> card02Fields = List.of(
                FieldDef.v(1, "營利事業統一編號", 8, true),
                FieldDef.v(2, "表號", 3, true).fixed("130"),
                FieldDef.v(3, "流水號", 4, true).fixed("0001"),
                FieldDef.nv(4, "擴建計畫名稱", 20, false),
                FieldDef.d(5, "核准或認定日期", 7, false),
                FieldDef.nv(6, "核准或認定文號", 30, false),
                FieldDef.d(7, "預計完工日", 7, false));
        List<String> card02Values = List.of(gui, "130", "0001",
                optional(s, "擴建計畫名稱"), optional(s, "擴建核准日期"),
                optional(s, "擴建核准文號"), optional(s, "擴建預計完工日"));
        assembled.add(new AssembledRecord(card02Fields, card02Values,
                CitMediaFormatEngine.buildRecord(
                        new CardDef("130", "0001", card02Fields), card02Values)));
        // 03 卡投資人明細（26 欄多筆，流水號 0002 起）
        java.util.TreeSet<Integer> indexes = detailIndexes(s, "投資人");
        if (indexes.isEmpty()) {
            throw new BusinessException("投資人明細表 130 須至少一筆"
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
            List<FieldDef> detailFields = List.of(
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
                            14, true, true));
            List<String> detailValues = List.of(gui, "130", serial,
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
                    String.valueOf(cashDividend - propertyIncome));
            assembled.add(new AssembledRecord(detailFields, detailValues,
                    CitMediaFormatEngine.buildRecord(
                            new CardDef("130", serial, detailFields),
                            detailValues)));
        }
        requireEqual("投資人明細表 130 03 卡投資額合計總和", investmentTotal,
                "130 01 卡本年度已收資本總額 A（推定勾稽）", capitalA);
        return assembled;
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
     * （AA 批）主檔僅 A000 宣告卡一筆，序號 4–9 空白、序號 10
     * 另採方式必填（官方備註 A000 時需填寫；01 卡附註 2 稱僅需
     * 統編／表號／流水號，與備註不一致，以備註為準並揭露），
     * 明細同一般情形組裝後產出 .A01 獨立檔（02／03 卡，流水號
     * 0000000 起，刪另採方式欄、加年度欄；每股面額另採必要 Y，
     * 其他原因官方另採列必要 Y 與備註矛盾以條件必填處理）。
     * 一般（流水號 {@code ####}）：發行代號、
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
    private record ShareTransferResult(List<MediaRecord> records,
                                       SeparatePage separatePage) {}

    private ShareTransferResult buildShareTransfer(Map<String, String> s,
                                                   String gui,
                                                   BalanceResult balance,
                                                   boolean needC4,
                                                   int rocYear) {
        if (!needC4) {
            for (String key : s.keySet()) {
                if (key.startsWith("股東") || key.matches("轉讓\\d+\\..+")) {
                    throw new BusinessException("是否需填 C4 為 N（免填第 C4 頁），"
                            + "補充輸入「" + key + "」與之矛盾，拒絕匯出");
                }
            }
            return new ShareTransferResult(List.of(), null);
        }
        String situation = required(s, "股東轉讓情形");
        if (!Set.of("一般", "另採媒申").contains(situation)) {
            throw new BusinessException("補充輸入「股東轉讓情形」須為一般或另採媒申");
        }
        boolean separate = "另採媒申".equals(situation);
        String separateMethod = "";
        if (separate) {
            separateMethod = required(s, "股東另採方式");
            if (!Set.of("1", "2").contains(separateMethod)) {
                throw new BusinessException("補充輸入「股東另採方式」須為 1"
                        + "（另採媒體申報）或 2（另採網路申報）");
            }
            // AA 批另採必填差異：每股面額主檔必要 N、另採必要 Y
            if (optional(s, "股東每股面額").isBlank()) {
                throw new BusinessException("補充輸入缺少「股東每股面額」"
                        + "（第 C4 頁另採媒申 02 卡序號 4 必要欄位）");
            }
        } else {
            rejectIfPresent(s, "股東另採方式");
        }
        List<AssembledRecord> assembled = buildShareTransferDetail(s, gui,
                balance);
        if (!separate) {
            return new ShareTransferResult(
                    assembled.stream().map(AssembledRecord::record).toList(),
                    null);
        }
        // AA 批另採：主檔僅 A000 宣告卡（序號 10 另採方式必填），
        // 明細產出 .A01 獨立檔（02 卡 9 欄刪另採欄加年度欄、
        // 03 卡 20 欄；流水號 0000000／0000001 起；其他原因
        // 官方另採列必要 Y 與備註矛盾，以條件必填處理揭露）。
        MediaRecord declaration = CitMediaFormatEngine.buildRecord(
                new CardDef("120", "A000", shareTransferCard01Fields("A000", false)),
                List.of(gui, "120", "A000", "", "", "", "", "", "",
                        separateMethod));
        List<MediaRecord> separateRecords = new ArrayList<>();
        separateRecords.add(toSeparateRecord("120另採02卡", assembled.get(0),
                "0000000", null, "申報股東股份股票轉讓通報表年度", rocYear,
                true, Map.of(5, true)));
        for (int i = 1; i < assembled.size(); i++) {
            separateRecords.add(toSeparateRecord("120另採03卡",
                    assembled.get(i), String.format("%07d", i), null, null,
                    rocYear, false, Map.of()));
        }
        return new ShareTransferResult(List.of(declaration),
                new SeparatePage(".A01", "第 C4 頁股東股份轉讓通報表另採媒申",
                        List.of("120另採02卡", "120另採03卡"),
                        separateRecords));
    }

    /** 120 明細兩卡組裝（一般與另採共用值組裝／勾稽）。 */
    private List<AssembledRecord> buildShareTransferDetail(
            Map<String, String> s, String gui, BalanceResult balance) {
        String issued = required(s, "股東發行代號");
        if (!Set.of("Y", "N").contains(issued)) {
            throw new BusinessException("補充輸入「股東發行代號」須為 Y（有發行股票）"
                    + "或 N（未發行股票）");
        }
        List<AssembledRecord> assembled = new ArrayList<>();
        List<FieldDef> card01Fields = shareTransferCard01Fields("####", true);
        List<String> card01Values = List.of(gui, "120", "####", issued,
                optionalDecimal(s, "股東每股面額"),
                requiredDecimal(s, "股東每股淨值"),
                String.valueOf(balance.values().get("1000")),
                String.valueOf(balance.values().get("2000")),
                String.valueOf(requiredAmount(s, "股東已發行股數")),
                "");
        assembled.add(new AssembledRecord(card01Fields, card01Values,
                CitMediaFormatEngine.buildRecord(
                        new CardDef("120", "####", card01Fields),
                        card01Values)));
        java.util.TreeSet<Integer> indexes = detailIndexes(s, "轉讓");
        if (indexes.isEmpty()) {
            throw new BusinessException("股東轉讓通報表 120 須至少一筆"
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
            List<FieldDef> detailFields = List.of(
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
                            .allowed("Y", "N"));
            List<String> detailValues = List.of(gui, "120", serial,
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
                    required(s, prefix + "財產交易"));
            assembled.add(new AssembledRecord(detailFields, detailValues,
                    CitMediaFormatEngine.buildRecord(
                            new CardDef("120", serial, detailFields),
                            detailValues)));
        }
        return assembled;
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

    // ------------------------------------------------------------------
    // Z 批：租稅減免後段 A14 起全部剩餘頁次（全手動補充、宣告制）
    // ------------------------------------------------------------------

    /**
     * Z 批共用口徑（比照 Y 批）：帳上無租稅減免核准／抵減資料
     * 來源，全欄人工補充，鍵為
     * {@code 租減<表號>卡<卡序>.<官方序號>}（單筆卡）或
     * {@code 租減<表號>卡<卡序>明細<序>.<官方序號>}（多筆卡），
     * 卡序為該頁內卡片順序（同表號多卡 AO1／AO3／AV1 以此
     * 區分），序號對照租減 Ver114.1 各卡欄項序號。是否須填
     * 逐頁由使用者宣告（21 個 {@code 租減…填寫} 鍵，必填
     * Y／N；第 A20 頁鍵為 {@code 租減A20頁填寫}，與 Y 批
     * 通報單 {@code 租減A20填寫} 區分），系統<b>不做減免
     * 適用性／核准判斷</b>；宣告應填時該頁每卡皆須產出
     * （多筆卡至少一筆；AT4 官方應有 25 筆、AS97 官方共需
     * 填滿 7 筆，筆數不符拒絕；推定口徑），宣告免填但有
     * 明細鍵、缺官方必填、非整元、未知鍵／序號整份拒絕；
     * 必填金額未填不視為 0。員工／合夥人／股東姓名、統一
     * 編號、地址等識別資料僅匯出時輸入，不存 DB、不寫 log，
     * 錯誤只指表號／序號／欄名／補充鍵，不回顯其值。
     * 官方備註明列代號者（V(1) 勾選／類別）限官方代號；
     * 抵減率乘算、比率、合計等公式欄人工填寫、本系統不衍生
     * 不勾稽（格式文件公式多在申報書表列、未逐欄明定於格式
     * 文件，已知限制，比照 Y 批抵減公式不發明）。AA 批起
     * A18-1／A19／A20／A30 四頁宣告鍵三態（Y／S／N）：S 另採
     * 時主檔僅 A000 宣告卡（AO3／AU1／AQ1／AX1）、明細產出
     * 獨立檔（.G01／.B01／.C01／.E01，A30 卡序對調）；AO3
     * 01 卡主檔正常流水號修正為 0001（Z 批誤寫 A000，AA 批
     * 依官方格式修正）。
     * 已刪除欄位無序號殘列不產出；目錄 AS7／AS8 與卡片
     * 固定值 AS97／ASA8 不一致以卡片為準。
     */
    private record ReliefCard(String table, int cardIndex, String fixedSerial,
                              boolean multi, int serialStart, int exactCount,
                              String spec, String separateFixedSerial,
                              int separateSerialStart) {
        ReliefCard(String table, int cardIndex, String fixedSerial,
                   boolean multi, int serialStart, int exactCount,
                   String spec) {
            this(table, cardIndex, fixedSerial, multi, serialStart,
                    exactCount, spec, null, 1);
        }
    }

    /**
     * 另採頁設定（AA 批，僅 A18-1／A19／A20／A30 四頁）：
     * declarationCardIndex 為主檔 A000 宣告卡之卡序索引、
     * yearCardIndex 為加年度欄之卡索引、cardOrderIndexes 為
     * 另採檔內卡序（A30 對調）、dataType 為 A20 資料別模式。
     */
    private record SeparatePageConfig(String extension, String label,
                                      int declarationCardIndex,
                                      int yearCardIndex, String yearFieldName,
                                      boolean dataType,
                                      List<Integer> cardOrderIndexes) {}

    private void reliefPage(Map<String, String> s, String gui, int rocYear,
                            List<MediaRecord> records,
                            List<SeparatePage> separatePages,
                            String declarationKey, String label,
                            SeparatePageConfig separateConfig,
                            ReliefCard... cards) {
        char mode = separateConfig == null
                ? (declaration(s, declarationKey) ? 'Y' : 'N')
                : declaration3(s, declarationKey);
        List<List<AssembledRecord>> assembledByCard = new ArrayList<>();
        for (ReliefCard card : cards) {
            String base = "租減" + card.table() + "卡" + card.cardIndex();
            if (mode == 'N') {
                rejectPrefixKeys(s, base + ".",
                        label + "宣告免填（" + declarationKey + "=N）");
                rejectPrefixKeys(s, base + "明細",
                        label + "宣告免填（" + declarationKey + "=N）");
                assembledByCard.add(List.of());
                continue;
            }
            List<AssembledRecord> assembled = new ArrayList<>();
            if (!card.multi()) {
                String serial = card.fixedSerial() == null
                        ? "0001" : card.fixedSerial();
                assembled.add(manualRecordAssembled(s, gui, card.table(),
                        serial, base + ".",
                        manualCardFields(card.table(), serial, true,
                                card.spec()),
                        Map.of(), Set.of(), Set.of(), Set.of()));
            } else {
                java.util.TreeSet<Integer> indexes =
                        detailIndexes(s, base + "明細");
                if (indexes.isEmpty()) {
                    throw new BusinessException(label + "宣告應填（"
                            + declarationKey + "=" + mode + "），表號 "
                            + card.table() + " 卡" + card.cardIndex()
                            + "須至少一筆明細（" + base + "明細1.4 等），拒絕匯出");
                }
                if (card.exactCount() > 0
                        && indexes.size() != card.exactCount()) {
                    throw new BusinessException(label + "表號 " + card.table()
                            + " 官方應有 " + card.exactCount()
                            + " 筆紀錄，實際 " + indexes.size() + " 筆，拒絕匯出");
                }
                int order = card.serialStart() - 1;
                for (int index : indexes) {
                    String serial = String.format("%04d", ++order);
                    assembled.add(manualRecordAssembled(s, gui, card.table(),
                            serial, base + "明細" + index + ".",
                            manualCardFields(card.table(), serial, false,
                                    card.spec()),
                            Map.of(), Set.of(), Set.of(), Set.of()));
                }
            }
            assembledByCard.add(assembled);
        }
        if (mode == 'N') {
            return;
        }
        if (mode == 'Y') {
            assembledByCard.forEach(list -> list.forEach(
                    a -> records.add(a.record())));
            return;
        }
        // AA 批另採（S）：主檔僅宣告卡（官方 PS 只需統編／表號／
        // 流水號），明細依另採卡序產出獨立檔。
        ReliefCard declarationCardDef =
                cards[separateConfig.declarationCardIndex()];
        records.add(declarationCard(declarationCardDef.table(),
                parseSpec(declarationCardDef.spec()), gui));
        List<MediaRecord> separateRecords = new ArrayList<>();
        List<String> cardOrder = new ArrayList<>();
        for (int cardIdx : separateConfig.cardOrderIndexes()) {
            ReliefCard card = cards[cardIdx];
            String cardLabel = card.table() + "另採卡" + card.cardIndex();
            cardOrder.add(cardLabel);
            String dataType = separateConfig.dataType()
                    ? String.valueOf(card.cardIndex()) : null;
            String yearField = cardIdx == separateConfig.yearCardIndex()
                    ? separateConfig.yearFieldName() : null;
            List<AssembledRecord> assembled = assembledByCard.get(cardIdx);
            for (int i = 0; i < assembled.size(); i++) {
                String serial7 = card.multi()
                        ? String.format("%07d",
                                card.separateSerialStart() + i)
                        : card.separateFixedSerial();
                separateRecords.add(toSeparateRecord(cardLabel,
                        assembled.get(i), serial7, dataType, yearField,
                        rocYear, false, Map.of()));
            }
        }
        separatePages.add(new SeparatePage(separateConfig.extension(),
                separateConfig.label(), cardOrder, separateRecords));
    }

    private void buildTaxReliefZ(Map<String, String> s, String gui,
                                 int rocYear, List<MediaRecord> records,
                                 List<SeparatePage> separatePages) {
        reliefPage(s, gui, rocYear, records, separatePages, "租減A14填寫", "租減第 A14 頁", null,
                new ReliefCard("AW1", 1, "0001", false, 1, 0,
                        "4,中央目的事業主管機關,V,1,Y+1+0;5,主管機關之其他,NV,20,Y;6,本年度擇定抵減方式,N,1,Y;7,投資計畫份數,N,4,N;8,其他適用投資抵減之支出項目有關證明文件份數,N,4,N"),
                new ReliefCard("AW1", 2, null, true, 2, 0,
                        "4,年度,D,3,Y;5,擇定抵減率,V,1,Y;6,各年度核准（申報）可抵減稅額(Ⅰ),N,14,Y;7,以前年度累計已抵減稅額（Ⅱ）,N,14,Y;8,各年度尚未抵減而於本年度抵減之稅額（Ⅲ）,N,14,Y"),
                new ReliefCard("AW2", 3, null, true, 1, 0,
                        "4,投資項目名稱,NV,80,Y;5,投資範圍,V,1,Y+1+2+3+4+5;6,購置項目：硬體,V,1,N+Y+N;7,購置項目：軟體,V,1,N+Y+N;8,購置項目：技術,V,1,N+Y+N;9,購置項目：技術服" + "務,V,1,N+Y+N;10,購置形式,V,1,Y+1+2+3+4+5;11,交貨(技術服務完成)或付款日期,D,7,Y;12,數量,N,10,Y;13,單價,N,14,Y;14,安裝地點,NV,50,Y;15,實際成本" + ",N,16,Y;16,訂購日,D,7,Y;17,減：政府補助款,N,14,Y"));
        reliefPage(s, gui, rocYear, records, separatePages, "租減A141填寫", "租減第 A14-1 頁", null,
                new ReliefCard("AW3", 1, "0001", false, 1, 0,
                        "4,經濟部審定函核發日期,D,7,Y;5,經濟部審定函文號,NV,30,Y;6,本年度生技醫藥研究與發展費用及專職研究發展人員，符合「生技醫藥公司審定辦法」第2條第1項第1款第2目、第3目所定之比率及人數,V,1,Y+Y" + "+N;7,本年度開發製造製程之自有機器設備金額與專職研究發展人員及專職製造人員，符合「生技醫藥公司審定辦法」第2條第1項第2款第2目、第3目所定之比率及人數,V,1,Y+Y+N;8,投資計畫份數,N,4,N;9,適用投資" + "抵減之支出項目有關證明文件份數,N,4,N"),
                new ReliefCard("AW3", 2, null, true, 2, 0,
                        "4,投資年度,D,3,Y;5,支出金額(b),N,14,Y;6,擇定抵減率之年度,D,3,Y;7,擇定抵減率(c),V,1,Y;8,抵減年限,D,3,Y;9,各年度核准（申報）可抵減稅額,N,14,Y;10,以前年度累計" + "已抵減稅額（Ⅱ）,N,14,Y;11,各年度尚未抵減而於本年度抵減之稅額（Ⅲ）,N,14,Y"),
                new ReliefCard("AW4", 3, null, true, 1, 0,
                        "4,機械、設備或系統名稱,NV,50,Y;5,購置項目,V,1,Y+1+2;6,購置形式,V,1,Y+1+2+3+4;7,交貨日期,D,7,Y;8,數量,N,10,Y;9,單價,N,14,Y;10,安裝地點,NV,50," + "Y;11,實際成本,N,16,Y;12,減：政府補助款,N,14,Y"));
        reliefPage(s, gui, rocYear, records, separatePages, "租減A142填寫", "租減第 A14-2 頁", null,
                new ReliefCard("AW5", 1, "0001", false, 1, 0,
                        "4,中央目的事業主管機關,V,1,Y+1+0;5,主管機關之其他,NV,20,Y;6,聲明事項,V,1,Y+Y+N;7,經會計師查核簽證個體綜合損益表之研究發展費用達60億元,V,1,Y+Y+N;8,經會計師查核簽證個體" + "綜合損益表之研究發展費用占營業收入淨額比率達6％,V,1,Y+Y+N;9,有效稅率未低於15％,V,1,Y+Y+N;10,購置自行使用於先進製程之全新機器或設備之支出總金額達100億元,V,1,Y+Y+N;11,本年度抵" + "減之稅額（Ⅱ）,N,14,Y;12,投資計畫份數,N,4,N;13,適用投資抵減之支出項目有關證明文件份數,N,4,N"),
                new ReliefCard("AW6", 2, null, true, 1, 0,
                        "4,先進製程之全新機器或設備名稱,NV,50,Y;5,購置形式,V,1,Y+1+2+3+4;6,交貨日期,D,7,Y;7,數量,N,10,Y;8,單價,N,14,Y;9,安裝地點,NV,50,Y;10,實際成本,N,16" + ",Y;11,減：政府補助款,N,14,Y"));
        reliefPage(s, gui, rocYear, records, separatePages, "租減A15填寫", "租減第 A15 頁", null,
                new ReliefCard("AF1", 1, null, true, 1, 0,
                        "4,適用法條,V,4,Y;5,(A)研究與發展支出 A1,N,14,Y;6,(A)研究與發展支出 A2,N,14,Y;7,(A)研究與發展支出 A3,N,14,Y;8,(A)研究與發展支出 A4,N,14,Y;9,(A)" + "研究與發展支出 A5,N,14,Y;10,(A)研究與發展支出 A6,N,14,Y;11,(A)研究與發展支出 A7,N,14,Y;12,(A)研究與發展支出 A8,N,14,Y;13,(A)研究與發展支出 A9,N,1" + "4,Y;14,(A)研究與發展支出 A10,N,14,Y;15,(B)人才培訓支出 B1,N,14,Y;16,(B)人才培訓支出 B2,N,14,Y;17,(B)人才培訓支出 B3,N,14,Y;18,(B)人才培訓支出" + " B4,N,14,Y;19,(B)人才培訓支出 B5,N,14,Y;20,(B)人才培訓支出 B6,N,14,Y;21,(B)人才培訓支出 B7,N,14,Y;22,組織圖,N,4,N;23,1.研究人員名冊,N,4,N" + ";24,研究計劃紀錄報告,N,4,N;25,2.進、領料紀錄,N,4,N;26,3.建築物面積比例說明,N,4,N;27,4.購置文件攤折計算,N,4,N;28,5.設備清冊,N,4,N;29,人才培訓計劃,N,4,N;" + "30,6.人員名冊執行情形,N,4,N;31,員工出國進修辦法,N,4,N;32,7.智慧財產局註冊文件,N,4,N;33,文件名稱(1),NV,20,N;34,文件份數(1),N,4,N;35,文件名稱(2),NV,2" + "0,N;36,文件份數(2),N,4,N;37,附註：「研究發展單位專門從事研究發展工作之全職人員之薪資」中列報屬於員工酬勞及以公司權益商品價格基礎給付之薪資支出,N,14,Y"),
                new ReliefCard("AF2", 2, null, true, 1, 0,
                        "4,適用法條,V,4,Y;5,(一)研究與發展支出 (A),N,14,Y;6,(一)研究與發展支出 (D),N,14,Y;7,(一)研究與發展支出 計算式,V,40,Y;8,(二)人才培訓支出 (B),N,14,Y;9," + "(二)人才培訓支出 (E),N,14,Y;10,(二)人才培訓支出 計算式,V,40,Y"),
                new ReliefCard("AF3", 3, null, true, 1, 0,
                        "4,適用表號,V,1,Y+1+2;5,適用法條,V,4,Y;6,項次別(1),V,1,Y+1+2+3+4;7,申報當年度(Y)抵減稅額(1),N,14,Y;8,Y-1年度抵減稅額(1),N,14,Y;9,Y-2年度抵減稅" + "額(1),N,14,Y;10,Y-3年度抵減稅額(1),N,14,Y;11,Y-4年度抵減稅額(1),N,14,Y;12,項次別(2),V,1,Y;13,申報當年度(Y)抵減稅額(2),N,14,Y;14,Y-1年度抵減" + "稅額(2),N,14,Y;15,Y-2年度抵減稅額(2),N,14,Y;16,Y-3年度抵減稅額(2),N,14,Y;17,Y-4年度抵減稅額(2),N,14,Y;18,項次別(3),V,1,Y;19,申報當年度(Y)抵" + "減稅額(3),N,14,Y;20,Y-1年度抵減稅額(3),N,14,Y;21,Y-2年度抵減稅額(3),N,14,Y;22,Y-3年度抵減稅額(3),N,14,Y;23,Y-4年度抵減稅額(3),N,14,Y;24,項" + "次別(4),V,1,Y;25,申報當年度(Y)抵減稅額(4),N,14,Y;26,Y-1年度抵減稅額(4),N,14,Y;27,Y-2年度抵減稅額(4),N,14,Y;28,Y-3年度抵減稅額(4),N,14,Y;29," + "Y-4年度抵減稅額(4),N,14,Y"));
        reliefPage(s, gui, rocYear, records, separatePages, "租減A151填寫", "租減第 A15-1 頁", null,
                new ReliefCard("AF4", 1, null, true, 1, 0,
                        "4,經濟部審定函序號,N,4,Y;5,經濟部審定函 核發日期,D,7,Y;6,經濟部審定函 文號,NV,30,Y;7,本年度是否為取得審定函首年度,V,1,Y;8,申請當年度或上一年度生技醫藥研發費用占同一年度總營業收入" + "淨額5%以上,V,1,Y;9,申請當年度或及上一年度生技醫藥研發費用占同一年度實收資本額10%以上,V,1,Y;10,(A)研究與發展支出 A1,N,14,Y;11,(A)研究與發展支出 A2,N,14,Y;12,(A)" + "研究與發展支出 A3,N,14,Y;13,(A)研究與發展支出 A4,N,14,Y;14,(A)研究與發展支出 A5,N,14,Y;15,(A)研究與發展支出 A6,N,14,Y;16,(A)研究與發展支出 A7,N,1" + "4,Y;17,(A)研究與發展支出 A8,N,14,Y;18,(A)研究與發展支出 A9,N,14,Y;19,(A)研究與發展支出 A10,N,14,Y;20,(A)研究與發展支出 A11,N,14,Y;21,附註：「研" + "究發展單位專門從事研究發展工作之專職人員之薪資」中列報屬於員工分紅及以公司權益商品價格基礎給付之薪資支出,N,14,Y;22,組織圖,N,4,N;23,1.研究人員名冊,N,4,N;24,研究計劃紀錄報告,N,4,N;2" + "5,2.進、領料紀錄,N,4,N;26,教育訓練項目明細表,N,4,N;27,3.參訓人員名冊,N,4,N;28,執行情形之相關文件,N,4,N;29,4.購置文件攤折計算,N,4,N;30,文件名稱(1),NV,20," + "N;31,文件份數(1),N,4,N;32,文件名稱(2),NV,20,N;33,文件份數(2),N,4,N;34,經濟部核發審定函審定標準 核准項目一,NV,20,Y;35,經濟部核發審定函審定標準 核准項目二,NV," + "20,Y;36,經濟部核發審定函審定標準 核准項目三,NV,20,Y;37,適用生技醫藥公司審定標準 年度一,D,3,Y;38,適用生技醫藥公司審定標準 研發費用一,N,14,Y;39,適用生技醫藥公司審定標準 營業收入" + "淨額一,N,14,Y;40,適用生技醫藥公司審定標準 實收資本額一,N,14,Y;41,適用生技醫藥公司審定標準 年度二,D,3,Y;42,適用生技醫藥公司審定標準 研發費用二,N,14,Y;43,適用生技醫藥公司審定標" + "準 營業收入淨額二,N,14,Y;44,適用生技醫藥公司審定標準 實收資本額二,N,14,Y;45,本年度生技醫藥研究與發展費用及專職研究發展人員，是否符合「生技醫藥公司審定辦法」第2條第1項第1款第2目、第3目所定之比" + "率及人數,V,1,Y"),
                new ReliefCard("AF5", 2, null, true, 1, 0,
                        "4,經濟部審定函序號,N,4,Y;5,適用表號,V,1,Y+1+2;6,項次別,V,1,Y+1+2+3+4;7,年度(1) 年度,D,3,Y;8,年度(1) 抵減稅額,N,14,Y;9,年度(2) 年度,D,3,Y;10" + ",年度(2) 抵減稅額,N,14,Y;11,年度(3) 年度,D,3,Y;12,年度(3) 抵減稅額,N,14,Y;13,年度(4) 年度,D,3,Y;14,年度(4) 抵減稅額,N,14,Y;15,年度(5) 年度,D" + ",3,Y;16,年度(5) ~年度,D,3,Y;17,年度(5) 抵減稅額,N,14,Y"),
                new ReliefCard("AF6", 3, null, true, 1, 0,
                        "4,經濟部審定函序號,N,4,Y;5,適用表號,V,1,Y+1+2;6,項次別,V,1,Y+1+2+3+4;7,年度(1) 年度,D,3,Y;8,年度(1) 抵減稅額,N,14,Y;9,年度(2) 年度,D,3,Y;10" + ",年度(2) 抵減稅額,N,14,Y;11,年度(3) 年度,D,3,Y;12,年度(3) 抵減稅額,N,14,Y;13,年度(4) 年度,D,3,Y;14,年度(4) 抵減稅額,N,14,Y;15,年度(5) 年度,D" + ",3,Y;16,年度(5) 抵減稅額,N,14,Y"));
        reliefPage(s, gui, rocYear, records, separatePages, "租減A152填寫", "租減第 A15-2 頁", null,
                new ReliefCard("AF7", 1, "0001", false, 1, 0,
                        "4,中央目的事業主管機關,V,1,Y+1+0;5,主管機關之其他,NV,20,N;6,A1 專門研發全職人員之薪資,N,14,Y;7,A2 消耗性器材、原料、材料、樣品之費用,N,14,Y;8,A3 當年度攤折或支付費用" + ",N,14,Y;9,A4 資料庫、軟體程式及系統之費用,N,14,Y;10,A5 教育訓練費用,N,14,Y;11,A6 國內教師或研究人員之費用,N,14,Y;12,A7 國外教師或研究人員之費用,N,14,Y;13," + "A8 國內醫藥研發之費用,N,14,Y;14,A9 國內外業者共同研發分攤之支出,N,14,Y;15,A10 減：政府補助款或研發單位之收入,N,14,Y;16,附註：「專門從事研究發展工作全職人員之薪資」項下屬於本年度" + "實際發放(執行)員工酬勞及以公司權益商品價格基礎給付之金額,N,14,Y;17,組織系統圖,N,4,N;18,1.研究人員名冊,N,4,N;19,研究計劃紀錄報告,N,4,N;20,2.進、領料紀錄,N,4,N;21,3" + ".支付費用計算表,N,4,N;22,4.契約或證明文件,N,4,N;23,教育訓練項目明細表,N,4,N;24,5.參訓人員名冊,N,4,N;25,執行情形之相關文件,N,4,N;26,6.全職人員之證明文件,N,4,N" + ";27,7.專為研究發展用途之證明文件,N,4,N;28,文件名稱(1),NV,20,N;29,文件份數(1),N,4,N;30,8.文件名稱(2),NV,20,N;31,文件份數(2),N,4,N;32,適用法律,V," + "1,Y+1+2;33,本年度擇定抵減方式,V,1,Y+1+2;34,讓與或授權智慧財產權取得之收益(f),N,14,N;35,得減除金額,N,14,N;36,實際減除金額,N,14,N;37,1.智慧財產權認定函影本,V" + ",1,N;38,2.讓與或授權契約書,V,1,N;39,3.智慧財產權證明影本或相關證明文件,V,1,N"),
                new ReliefCard("AFA", 2, null, true, 1, 0,
                        "4,年度,D,3,Y;5,擇定抵減率,V,1,Y+1+2;6,各年度核准（申報）可抵減稅額(Ⅰ),N,14,Y;7,以前年度累計已抵減稅額（Ⅱ）,N,14,Y;8,各年度尚未抵減而於本年度抵減之稅額（Ⅲ）,N,14,Y"));
        reliefPage(s, gui, rocYear, records, separatePages, "租減A153填寫", "租減第 A15-3 頁", null,
                new ReliefCard("AF8", 1, "0001", false, 1, 0,
                        "4,中央目的事業主管機關,V,1,Y+1+0;5,主管機關之其他,NV,20,Y;6,A1 專門研發全職人員之薪資,N,14,Y;7,A2 消耗性器材、原料、材料、樣品之費用,N,14,Y;8,A3 當年度攤折或支付費用" + ",N,14,Y;9,A4 資料庫、軟體程式及系統之費用,N,14,Y;10,A5 研究發展專業知識之教育訓練費用,N,14,Y;11,A6 國內教師或研究人員之費用,N,14,Y;12,A7 國外教師或研究人員之費用,N" + ",14,Y;13,A8 國內醫藥研發之費用,N,14,Y;14,A9 國內外業者共同研發分攤之支出,N,14,Y;15,A10 減：政府補助款或研發單位之收入,N,14,Y;16,本年度擇定抵減方式,N,1,Y;17,附" + "註：「專門從事研究發展工作全職人員之薪資」項下屬於本年度實際發放(執行)員工酬勞及以公司權益商品價格基礎給付之金額,N,14,Y;18,組織系統圖,N,4,N;19,1.研究人員名冊,N,4,N;20,研究計劃紀錄報告," + "N,4,N;21,2.進、領料紀錄,N,4,N;22,3.支付費用計算表,N,4,N;23,4.契約或證明文件,N,4,N;24,5.教育訓練項目明細表,N,4,N;25,5.參訓人員名冊,N,4,N;26,5.執行情形" + "之相關文件,N,4,N;27,6.全職人員之證明文件,N,4,N;28,7.專為研究發展用途之證明文件,N,4,N;29,8.文件名稱(1),NV,20,N;30,8.文件份數(1),N,4,N;31,8.文件名稱(2)" + ",NV,20,N;32,8.文件份數(2),N,4,N"),
                new ReliefCard("AFB", 2, null, true, 1, 0,
                        "4,年度,D,3,Y;5,擇定抵減率,V,1,Y+1+2;6,各年度核准（申報）可抵減稅額(Ⅰ),N,14,Y;7,以前年度累計已抵減稅額（Ⅱ）,N,14,Y;8,各年度尚未抵減而於本年度抵減之稅額（Ⅲ）,N,14,Y"));
        reliefPage(s, gui, rocYear, records, separatePages, "租減A154填寫", "租減第 A15-4 頁", null,
                new ReliefCard("AF9", 1, "0001", false, 1, 0,
                        "4,中央目的事業主管機關,V,1,Y+1+0;5,主管機關之其他,NV,20,Y;6,聲明事項,V,1,Y+Y+N;7,經會計師查核簽證個體綜合損益表之研究發展費用達60億元,V,1,Y+Y+N;8,經會計師查核簽證個體" + "綜合損益表之研究發展費用占營業收入淨額比率達6％,V,1,Y+Y+N;9,有效稅率未低於15％,V,1,Y+Y+N;10,(A)前瞻創新研究發展支出 A1,N,14,Y;11,(A)前瞻創新研究發展支出 A2,N,14," + "Y;12,(A)前瞻創新研究發展支出 A3,N,14,Y;13,(A)前瞻創新研究發展支出 A4,N,14,Y;14,(A)前瞻創新研究發展支出 A5,N,14,Y;15,(A)前瞻創新研究發展支出 A6,N,14,Y;" + "16,(A)前瞻創新研究發展支出 A7,N,14,Y;17,(A)前瞻創新研究發展支出 A8,N,14,Y;18,(A)前瞻創新研究發展支出 A9,N,14,Y;19,本年度核准（申報）抵減稅額（Ⅱ）,N,14,Y;20" + ",附註一、「專門從事研究發展工作全職人員之薪資」項下屬於本年度實際發放（執行）員工酬勞及以公司權益商品價格基礎給付之金額,N,14,Y;21,1.會計師查核簽證之當年度個體財務報告影本,V,1,N+Y+N;22,組織系統" + "圖,N,4,N;23,2.研究人員名冊,N,4,N;24,研究計劃紀錄報告,N,4,N;25,3.進、領料紀錄,N,4,N;26,4.支付費用計算表,N,4,N;27,教育訓練項目明細表,N,4,N;28,5.參訓人員名" + "冊,N,4,N;29,執行情形之相關文件,N,4,N;30,文件名稱(1),NV,20,N;31,文件份數(1),N,4,N;32,文件名稱(2),NV,20,N;33,文件份數(2),N,4,N"));
        reliefPage(s, gui, rocYear, records, separatePages, "租減A16填寫", "租減第 A16 頁", null,
                new ReliefCard("AG1", 1, null, true, 1, 0,
                        "4,適用法條,V,4,Y;5,發行股票事業或專案發起人 統一編號,V,8,Y;6,發行股票事業或專案發起人 事業名稱,NV,30,Y;7,稽徵機關核准 日期,D,7,Y;8,稽徵機關核准 核准文號,NV,30,Y;9,適" + "用投資抵減項目註記,V,1,Y+2+3;10,可抵減稅額(A),N,14,Y;11,以前年度累計已抵減稅額(B) N-1年度,N,14,Y;12,以前年度累計已抵減稅額(B) N-2年度,N,14,Y;13,以前年度累計" + "已抵減稅額(B) N-3年度,N,14,Y;14,以前年度累計已抵減稅額(B) N-4年度,N,14,Y;15,本年度抵減稅額(O),N,14,Y;16,屬最後年度不得留抵下年度稅額(R),N,14,Y;17,尚未抵減稅" + "額(Q)=(A)-(B)-(O)-(R),N,14,Y;18,抵減年限起年,D,3,Y;19,抵減年限迄年,D,3,Y"));
        reliefPage(s, gui, rocYear, records, separatePages, "租減A17填寫", "租減第 A17 頁", null,
                new ReliefCard("AH1", 1, null, true, 1, 0,
                        "4,適用法律別,V,4,Y;5,總(分)公司統一編號,V,8,Y;6,總(分)公司所在地址,NV,50,Y;7,員工人數投資計畫完成日前12個月(A),N,14,Y;8,員工人數投資計畫完成後查核年度(B),N,14,Y" + ";9,增雇員工人數(B-A),N,14,Y;10,投資計畫之完成日期,D,7,Y;11,購置全新機器及設備及建築物總價,N,14,Y"),
                new ReliefCard("AH2", 2, null, true, 1, 0,
                        "4,適用法律別,V,4,Y;5,統一編號,V,8,Y;6,機器、設備或建築物名稱,NV,20,Y;7,數量,N,10,Y;8,單位,NV,2,Y;9,地方政府核發證明日期,D,7,Y;10,地方政府核發證明文號,NV,3" + "0,Y;11,購置項目註記,V,1,Y+1+2+3;12,實際成本,N,14,Y;13,抵減率%,N,3.2,Y;14,可抵減稅額(M),N,14,Y;15,以前年度累計已抵減稅額(N)N-1年,N,14,Y;16,以前" + "年度累計已抵減稅額(N)N-2年,N,14,Y;17,以前年度累計已抵減稅額(N)N-3年,N,14,Y;18,以前年度累計已抵減稅額(N)N-4年,N,14,Y;19,本年度抵減稅額(O),N,14,Y;20,屬最後年" + "度不得留抵下年度稅額(R),N,14,Y;21,尚未抵減稅額(Q),N,14,Y;22,投資計畫之完成日期,D,7,Y"));
        reliefPage(s, gui, rocYear, records, separatePages, "租減A18填寫", "租減第 A18 頁", null,
                new ReliefCard("AO1", 1, "0001", false, 1, 0,
                        "4,一、(一)依法辦理公司或有限合夥登記，且符合中小企業認定標準第2條所定下列條件之一,V,1,Y;5,一、(一)金額或人數,N,14,Y;6,一、(二)是否符合本年度增僱2人以上之24歲(含)以下或65歲(含)以上本國" + "籍基層員工,V,1,Y;7,一、(三)是否符合本年度新設立中小企業,V,1,Y;8,一、(四)是否符合增僱符合第(二)點規定員工後之月平均本國籍基層員工數(B)－前一年度月平均本國籍基層員工數(C)≧2人,V,1,N;9" + ",一、(五)是否符合本年度不包括適用第(二)點規定之員工薪資金額之整體薪資給付總額(F)＞前一年度整體薪資給付總額(G),V,1,N;10,一、(六)是否增僱本國籍基層員工之薪資相當或高於本年度中央勞動主管機關公告之最低" + "工資,V,1,Y;11,一、(七)是否無本辦法第5條第1項規定不得申請之情形，並依同條第2項規定以切結書聲明之,V,1,Y;12,二、政府補助款,N,14,Y;13,二、增僱員工薪資支出實際可加成減除金額(Z),N,14" + ",Y"),
                new ReliefCard("AO1", 2, "0002", false, 1, 0,
                        "4,一、月平均本國籍基層員工數(不含定期契約員工)本年度本國籍基層員工數1月,N,4,Y;5,一、月平均本國籍基層員工數(不含定期契約員工)本年度本國籍基層員工數2月,N,4,Y;6,一、月平均本國籍基層員工數(不含定期" + "契約員工)本年度本國籍基層員工數3月,N,4,Y;7,一、月平均本國籍基層員工數(不含定期契約員工)本年度本國籍基層員工數4月,N,4,Y;8,一、月平均本國籍基層員工數(不含定期契約員工)本年度本國籍基層員工數5月,N" + ",4,Y;9,一、月平均本國籍基層員工數(不含定期契約員工)本年度本國籍基層員工數6月,N,4,Y;10,一、月平均本國籍基層員工數(不含定期契約員工)本年度本國籍基層員工數7月,N,4,Y;11,一、月平均本國籍基層員" + "工數(不含定期契約員工)本年度本國籍基層員工數8月,N,4,Y;12,一、月平均本國籍基層員工數(不含定期契約員工)本年度本國籍基層員工數9月,N,4,Y;13,一、月平均本國籍基層員工數(不含定期契約員工)本年度本國籍" + "基層員工數10月,N,4,Y;14,一、月平均本國籍基層員工數(不含定期契約員工)本年度本國籍基層員工數11月,N,4,Y;15,一、月平均本國籍基層員工數(不含定期契約員工)本年度本國籍基層員工數12月,N,4,Y;1" + "6,一、月平均本國籍基層員工數(不含定期契約員工)前一年度本國籍基層員工數1月,N,4,Y;17,一、月平均本國籍基層員工數(不含定期契約員工)前一年度本國籍基層員工數2月,N,4,Y;18,一、月平均本國籍基層員工數(" + "不含定期契約員工)前一年度本國籍基層員工數3月,N,4,Y;19,一、月平均本國籍基層員工數(不含定期契約員工)前一年度本國籍基層員工數4月,N,4,Y;20,一、月平均本國籍基層員工數(不含定期契約員工)前一年度本國籍" + "基層員工數5月,N,4,Y;21,一、月平均本國籍基層員工數(不含定期契約員工)前一年度本國籍基層員工數6月,N,4,Y;22,一、月平均本國籍基層員工數(不含定期契約員工)前一年度本國籍基層員工數7月,N,4,Y;23" + ",一、月平均本國籍基層員工數(不含定期契約員工)前一年度本國籍基層員工數8月,N,4,Y;24,一、月平均本國籍基層員工數(不含定期契約員工)前一年度本國籍基層員工數9月,N,4,Y;25,一、月平均本國籍基層員工數(不" + "含定期契約員工)前一年度本國籍基層員工數10月,N,4,Y;26,一、月平均本國籍基層員工數(不含定期契約員工)前一年度本國籍基層員工數11月,N,4,Y;27,一、月平均本國籍基層員工數(不含定期契約員工)前一年度本國" + "籍基層員工數12月,N,4,Y;28,本年度符合增僱員工規定之起月,N,2,Y;29,前一年度營業月數,N,2,Y"),
                new ReliefCard("AO1", 3, "0003", false, 1, 0,
                        "4,一、整體薪資給付總額本年度整體薪資給付總額1月,N,14,Y;5,一、整體薪資給付總額本年度整體薪資給付總額2月,N,14,Y;6,一、整體薪資給付總額本年度整體薪資給付總額3月,N,14,Y;7,一、整體薪資給付總" + "額本年度整體薪資給付總額4月,N,14,Y;8,一、整體薪資給付總額本年度整體薪資給付總額5月,N,14,Y;9,一、整體薪資給付總額本年度整體薪資給付總額6月,N,14,Y;10,一、整體薪資給付總額本年度整體薪資給付" + "總額7月,N,14,Y;11,一、整體薪資給付總額本年度整體薪資給付總額8月,N,14,Y;12,一、整體薪資給付總額本年度整體薪資給付總額9月,N,14,Y;13,一、整體薪資給付總額本年度整體薪資給付總額10月,N," + "14,Y;14,一、整體薪資給付總額本年度整體薪資給付總額11月,N,14,Y;15,一、整體薪資給付總額本年度整體薪資給付總額12月,N,14,Y;16,一、整體薪資給付總額前一年度整體薪資給付總額1月,N,14,Y;" + "17,一、整體薪資給付總額前一年度整體薪資給付總額2月,N,14,Y;18,一、整體薪資給付總額前一年度整體薪資給付總額3月,N,14,Y;19,一、整體薪資給付總額前一年度整體薪資給付總額4月,N,14,Y;20,一、" + "整體薪資給付總額前一年度整體薪資給付總額5月,N,14,Y;21,一、整體薪資給付總額前一年度整體薪資給付總額6月,N,14,Y;22,一、整體薪資給付總額前一年度整體薪資給付總額7月,N,14,Y;23,一、整體薪資給" + "付總額前一年度整體薪資給付總額8月,N,14,Y;24,一、整體薪資給付總額前一年度整體薪資給付總額9月,N,14,Y;25,一、整體薪資給付總額前一年度整體薪資給付總額10月,N,14,Y;26,一、整體薪資給付總額前" + "一年度整體薪資給付總額11月,N,14,Y;27,一、整體薪資給付總額前一年度整體薪資給付總額12月,N,14,Y"),
                new ReliefCard("AO2", 4, null, true, 1, 0,
                        "4,二、本年度符合增僱本國籍員工24歲(含)以下及65歲(含)以上之員工名冊本年度增僱本國籍員工年齡,V,1,Y;5,姓名,NV,30,Y;6,身分證統一編號,V,10,Y;7,證號註記,V,1,Y;8,到職日,D,7," + "Y;9,離職日,D,7,N;10,可享增僱租稅優惠之薪資支出金額,N,14,Y;11,經常性薪資種類,V,1,Y;12,經常性薪資,N,14,Y"));
        reliefPage(s, gui, rocYear, records, separatePages, "租減A181填寫", "租減第 A18-1 頁",
                new SeparatePageConfig(".G01", "租減第 A18-1 頁員工加薪另採媒申",
                        0, 0, "結算申報書本稅年度", false, List.of(0, 1, 2)),
                new ReliefCard("AO3", 1, "0001", false, 1, 0,
                        "4,一、(一)依法辦理公司或有限合夥登記，且符合中小企業認定標準第2條所定下列條件之一,V,1,Y;5,一、(一)金額或人數,N,14,Y;6,一、(二)是否符合本年度平均薪資給付水準(E)-前一年度平均薪資給付水準(F" + ")>0,V,1,Y;7,一、(三)是否無本辦法第5條第1項規定不得申請之情形，並依同條第2項規定以切結書聲明之,V,1,Y;8,二、政府補助款,N,14,Y;9,二、加薪薪資支出實際可加成減除金額(Z),N,14,Y", "0000000", 1),
                new ReliefCard("AO3", 2, "0002", false, 1, 0,
                        "4,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準本年度本國籍基層員工數1月,N,4,Y;5,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準本年度本國籍基層員工數2月,N,4,Y;6,一、本國籍基層員" + "工(不含定期契約員工)及平均薪資給付水準本年度本國籍基層員工數3月,N,4,Y;7,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準本年度本國籍基層員工數4月,N,4,Y;8,一、本國籍基層員工(不含定期契約員工" + ")及平均薪資給付水準本年度本國籍基層員工數5月,N,4,Y;9,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準本年度本國籍基層員工數6月,N,4,Y;10,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水" + "準本年度本國籍基層員工數7月,N,4,Y;11,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準本年度本國籍基層員工數8月,N,4,Y;12,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準本年度本國籍基" + "層員工數9月,N,4,Y;13,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準本年度本國籍基層員工數10月,N,4,Y;14,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準本年度本國籍基層員工數11月" + ",N,4,Y;15,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準本年度本國籍基層員工數12月,N,4,Y;16,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準本年度經常性薪資及按日(時)給付薪資總額" + "1月,N,14,Y;17,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準本年度經常性薪資及按日(時)給付薪資總額2月,N,14,Y;18,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準本年度經常性薪資" + "及按日(時)給付薪資總額3月,N,14,Y;19,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準本年度經常性薪資及按日(時)給付薪資總額4月,N,14,Y;20,一、本國籍基層員工(不含定期契約員工)及平均薪資" + "給付水準本年度經常性薪資及按日(時)給付薪資總額5月,N,14,Y;21,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準本年度經常性薪資及按日(時)給付薪資總額6月,N,14,Y;22,一、本國籍基層員工(不含" + "定期契約員工)及平均薪資給付水準本年度經常性薪資及按日(時)給付薪資總額7月,N,14,Y;23,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準本年度經常性薪資及按日(時)給付薪資總額8月,N,14,Y;24," + "一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準本年度經常性薪資及按日(時)給付薪資總額9月,N,14,Y;25,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準本年度經常性薪資及按日(時)給付薪資總額1" + "0月,N,14,Y;26,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準本年度經常性薪資及按日(時)給付薪資總額11月,N,14,Y;27,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準本年度經常性薪" + "資及按日(時)給付薪資總額12月,N,14,Y;28,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準前一年度本國籍基層員工數1月,N,4,Y;29,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準前一年" + "度本國籍基層員工數2月,N,4,Y;30,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準前一年度本國籍基層員工數3月,N,4,Y;31,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準前一年度本國籍基層" + "員工數4月,N,4,Y;32,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準前一年度本國籍基層員工數5月,N,4,Y;33,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準前一年度本國籍基層員工數6月," + "N,4,Y;34,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準前一年度本國籍基層員工數7月,N,4,Y;35,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準前一年度本國籍基層員工數8月,N,4,Y;" + "36,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準前一年度本國籍基層員工數9月,N,4,Y;37,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準前一年度本國籍基層員工數10月,N,4,Y;38,一、" + "本國籍基層員工(不含定期契約員工)及平均薪資給付水準前一年度本國籍基層員工數11月,N,4,Y;39,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準前一年度本國籍基層員工數12月,N,4,Y;40,一、本國籍基" + "層員工(不含定期契約員工)及平均薪資給付水準前一年度經常性薪資及按日(時)給付薪資總額1月,N,14,Y;41,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準前一年度經常性薪資及按日(時)給付薪資總額2月,N," + "14,Y;42,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準前一年度經常性薪資及按日(時)給付薪資總額3月,N,14,Y;43,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準前一年度經常性薪資及按日" + "(時)給付薪資總額4月,N,14,Y;44,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準前一年度經常性薪資及按日(時)給付薪資總額5月,N,14,Y;45,一、本國籍基層員工(不含定期契約員工)及平均薪資給付" + "水準前一年度經常性薪資及按日(時)給付薪資總額6月,N,14,Y;46,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準前一年度經常性薪資及按日(時)給付薪資總額7月,N,14,Y;47,一、本國籍基層員工(不含" + "定期契約員工)及平均薪資給付水準前一年度經常性薪資及按日(時)給付薪資總額8月,N,14,Y;48,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準前一年度經常性薪資及按日(時)給付薪資總額9月,N,14,Y;4" + "9,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準前一年度經常性薪資及按日(時)給付薪資總額10月,N,14,Y;50,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準前一年度經常性薪資及按日(時)給付" + "薪資總額11月,N,14,Y;51,一、本國籍基層員工(不含定期契約員工)及平均薪資給付水準前一年度經常性薪資及按日(時)給付薪資總額12月,N,14,Y", "0000001", 1),
                new ReliefCard("AO4", 3, null, true, 1, 0,
                        "4,二、本國籍基層員工加薪名冊姓名,NV,30,Y;5,身分證統一編號,V,10,Y;6,證號註記,V,1,Y;7,到職日,D,7,Y;8,離職日,D,7,N;9,加薪日期,D,7,Y;10,加薪前經常性薪資或按日(時)" + "計酬薪資,N,14,Y;11,加薪後經常性薪資或按日(時)計酬薪資,N,14,Y;12,累計加薪調增薪資金額(G),N,14,Y;13,累計因法定基本工資調整增加薪資金額(H),N,14,Y", null, 2));
        reliefPage(s, gui, rocYear, records, separatePages, "租減A19填寫", "租減第 A19 頁",
                new SeparatePageConfig(".B01", "租減第 A19 頁股票緩課另採媒申",
                        0, 0, "公司員工取得獎酬員工股份基礎給付選擇延緩繳稅申報明細表年度",
                        false, List.of(0)),
                new ReliefCard("AU1", 1, null, true, 1, 0,
                        "4,中央目的事業主管機關備查函或主管機關認定函文號(A1),V,32,Y;5,發行日期/基準日(A2),D,7,Y;6,股東姓名(或納稅代理人姓名)(C),NV,30,Y;7,身分證字號或統一證號(D),V,10,Y;8" + ",獎酬種類,V,1,Y;9,每股認購(發行)價格(E1),N,10.4,Y;10,股票取得(交付)日(F),D,7,Y;11,股票可處分日(G),D,7,Y;12,取得(交付)股票日/可處分日之每股時價(E2),N,10" + ".4,Y;13,股票訂有轉讓期限者之可處分日(H),D,7,Y;14,符合緩課之股數(I),N,10,Y;15,截至上年度止尚未轉讓及本年度新取得之緩課股數(K，無上年度股數者，K=I),N,10,Y;16,本年度轉讓或" + "撥轉至往來證券商保管劃撥帳戶股數（L）,N,10,Y;17,股東戶號(B),V,8,Y;18,原股東戶號(O1),V,8,Y;19,原公司統一編號(O2),V,8,Y;20,適用法律,V,1,Y"));
        reliefPage(s, gui, rocYear, records, separatePages, "租減A20頁填寫", "租減第 A20 頁",
                new SeparatePageConfig(".C01", "租減第 A20 頁技術作價入股緩課另採媒申",
                        0, 0, "以技術或享有所有權之智慧財產權作價入股選擇延緩繳稅或緩課申報明細表年度",
                        true, List.of(0, 1)),
                new ReliefCard("AQ1", 1, null, true, 1, 0,
                        "4,技術或智慧財產權入股之專利權或專門技術項號,N,2,Y;5,技術或智慧財產權入股之專利權或專門技術名稱,NV,50,Y;6,中央目的事業主管機關、公司所在地國稅局或主管機關核發認定證明文號,V,32,Y;7,認股年度" + "(A),D,3,Y;8,符合條例註記,V,1,Y+1+2+3+4+5+6"),
                new ReliefCard("AQ2", 2, null, true, 1, 0,
                        "4,技術或智慧財產權入股之專利權或專門技術項號,N,2,Y;5,股東(納稅代理人)姓名(C),NV,30,Y;6,統一編號或身分證字號(D),V,10,Y;7,證號註記,V,1,Y;8,本次技術或智慧財產權入股作價認股資" + "料每股發行(認購)價格(E),N,10.4,Y;9,本次技術或智慧財產權入股作價認股資料作價認股之股數(F),N,10,Y;10,本次技術或智慧財產權入股作價認股資料認股金額(G),N,14,Y;11,本次技術或智慧財產" + "權入股作價認股資料技術作價方式(H),V,1,Y+1+2;12,截至上年度止尚未轉讓及本年度新取得之緩課股數(K，無上年度股數者，K=F),N,10,Y;13,本年度轉讓或撥轉至往來證券商保管劃撥帳戶之緩課股數(L),N" + ",10,Y;14,符合條例註記,V,1,Y+1+2+3+4+5+6;15,股東戶號(B1),V,8,Y;16,原股東戶號(O1),V,8,Y;17,原公司統一編號(O2),V,8,Y;18,我國學術或研究機構統一編號(O" + "3),V,8,Y"));
        reliefPage(s, gui, rocYear, records, separatePages, "租減A21填寫", "租減第 A21 頁", null,
                new ReliefCard("AR1", 1, null, true, 1, 0,
                        "4,技術入股之專利權或專門技術項號,V,2,Y;5,技術入股之專利權或專門技術名稱,NV,50,Y;6,經濟部核發新興產業及專利權或專門技術認定證明或核准發行認股權憑證文號,NV,30,Y;7,讓與或授權年度(A),D," + "3,Y;8,符合條例註記,V,1,Y+1+2"),
                new ReliefCard("AR2", 2, null, true, 1, 0,
                        "4,技術入股之專利權或專門技術項號,V,2,Y;5,股東(納稅代理人)姓名(B),NV,30,Y;6,統一編號或身分證字號(C),V,10,Y;7,證號註記,V,1,Y;8,取得對價之種類及方式現金(D),N,14,Y;" + "9,取得對價之種類及方式公司股份股數(E),N,10,Y;10,取得對價之種類及方式公司股份發行價格(F),N,10.2,Y;11,取得對價之種類及方式發行認股權證每股認購價格(H),N,10.2,Y;12,取得對價之種" + "類及方式發行認股權證得認購股數(I),N,10,Y;13,取得對價之種類及方式發行認股權證認股權期限(K),D,7,Y;14,技術作價方式(L),V,1,Y+1+2;15,截至上年度止尚未執行及本年度新取得之得認股股數(" + "M，無上年度認股權者，M=I),N,10,Y;16,本年度執行認股權利執行認股股數(N),N,10,Y;17,本年度執行認股權利標的股票之時價(P),N,10.2,Y;18,股東戶號(A1),V,8,Y;19,原股東戶號" + "(O1),V,8,Y;20,原公司統一編號(O2),V,8,Y;21,符合條例註記,V,1,Y+1+2"));
        reliefPage(s, gui, rocYear, records, separatePages, "租減A22填寫", "租減第 A22~A25 頁", null,
                new ReliefCard("AS1", 1, "0001", false, 1, 0,
                        "4,新投資創立或增資擴展別 資料別,V,1,Y+1+2;5,新投資創立或增資擴展別 增資擴展次數別,N,2,Y;6,目的事業主管機關核准 日期,D,7,Y;7,目的事業主管機關核准 文號,NV,30,Y;8,本次新投資(" + "增資)資本額,N,14,Y;9,適用98.1.23修正後促產條例第9條之2之投資總金額(M),N,12,Y;10,股東會決議增資日期,D,7,Y;11,財政部核准 核准別,V,1,Y+1+2;12,財政部核准 日期,D," + "7,Y;13,財政部核准 文號,NV,30,Y;14,完成證明核准 日期,D,7,Y;15,完成證明核准 文號,NV,30,Y;16,投資計畫完成日期(Y),D,7,Y;17,符合投資計畫產品(勞務)名稱,NV,15,Y" + ";18,核准免稅期間 起日,D,7,Y;19,核准免稅期間 迄日,D,7,Y;20,適用免稅所得之計算方式 計算方式,V,1,Y+1+2+3;21,適用免稅所得之計算方式 基準年度,D,3,Y"),
                new ReliefCard("AS2", 2, null, true, 1, 0,
                        "4,主管機關核發完成證明 日期,D,7,Y;5,主管機關核發完成證明 文號,NV,30,Y;6,計畫執行期間 執行起日,D,7,Y;7,計畫執行期間 完成日,D,7,Y;8,經核准金額(1),N,14,Y;9,資本化支出" + "(2),N,14,Y;10,利息資本化金額(3),N,14,Y;11,其他必要安裝費用(4),N,14,Y;12,機器設備技術等金額(5),N,14,Y;13,出售、報廢(6) 日期,D,7,Y;14,出售、報廢(6) " + "金額,N,14,Y"),
                new ReliefCard("AS3", 3, null, true, 1, 0,
                        "4,投資計畫項號,V,2,Y;5,投資計畫核發完成證明日期,D,7,Y;6,投資計畫核發完成證明文號,NV,30,Y;7,基準年度,D,3,Y;8,申請核備基準年度註記,V,1,Y+Y+N;9,稅捐稽徵機關核備函日期,D" + ",7,Y;10,稅捐稽徵機關核備函文號,NV,30,Y"),
                new ReliefCard("AS4", 4, null, true, 1, 0,
                        "4,投資計畫項號,V,2,Y;5,產品(勞務)名稱,NV,25,Y;6,產品(勞務)註記,V,1,Y+1+2;7,生產量,N,14,Y;8,非投資計畫銷貨(勞務)收入淨額(S1),N,14,Y;9,投資計畫銷貨(勞務)收" + "入淨額(S2),N,14,Y;10,銷售量(Q),N,14,Y;11,平均單位售價(P),N,14,Y;12,銷貨成本C,N,14,Y;13,平均單位成本AC,N,14,Y"),
                new ReliefCard("AS5", 5, null, true, 1, 0,
                        "4,產品(勞務)基本資料 產品(勞務)項號,V,2,Y;5,產品(勞務)基本資料 名稱(基準年度相近產品名稱),NV,50,Y;6,產品(勞務)基本資料 產品(勞務)註記,V,1,Y+1+2;7,生產量,N,14,Y;8" + ",非投資計畫銷貨(勞務)收入淨額(S3),N,14,Y;9,投資計畫銷貨(勞務)收入淨額(S4),N,14,Y;10,銷售量(QQ),N,14,Y;11,平均單位售價(P),N,14,Y;12,銷貨成本CC,N,14,Y" + ";13,平均單位成本AC,N,14,Y"),
                new ReliefCard("AS6", 6, null, true, 1, 0,
                        "4,產品(勞務)項號,V,2,Y;5,委外加工比率計算基礎,V,1,Y+1+2;6,以製造成本(設計勞務)為計算基礎 委託加工(設計勞務)成本(A),N,14,Y;7,以製造成本(設計勞務)為計算基礎 總製造(設計勞務)" + "成本(B),N,14,Y;8,以製造成本(設計勞務)為計算基礎 委外加工比率%(C),N,3.2,Y;9,以直接人工及間接人工為計算基礎 委託加工成本(D),N,14,Y;10,以直接人工及間接人工為計算基礎 自行製造(" + "設計)成本(E),N,14,Y;11,以直接人工及間接人工為計算基礎 總人工成本(F),N,14,Y;12,以直接人工及間接人工為計算基礎 委外加工比率%(G),N,3.2,Y"),
                new ReliefCard("AS97", 7, null, true, 1, 7,
                        "4,項目(1) 項目代號,V,2,Y;5,項目(1) 自行依法調整後申報數,N,14,YV;6,項目(1) 轉列營業收入(營業成本及營業費用)金額,N,14,YV;7,項目(1) 可直接合理明確歸屬於非投資計畫產品(勞務" + ")之非營業收入(損失),N,14,YV;8,項目(1) 可直接合理明確歸屬於投資計畫產品(勞務)之非營業收入(損失),N,14,YV;9,項目(1) 無法直接合理明確歸屬之非營業收入(損失),N,14,YV;10,項目(" + "1) 與投資計畫產品無關之非營業收入(損失),N,14,YV;11,項目(2) 項目代號,V,2,Y;12,項目(2) 自行依法調整後申報數,N,14,YV;13,項目(2) 轉列營業收入(營業成本及營業費用)金額,N," + "14,YV;14,項目(2) 可直接合理明確歸屬於非投資計畫產品(勞務)之非營業收入(損失),N,14,YV;15,項目(2) 可直接合理明確歸屬於投資計畫產品(勞務)之非營業收入(損失),N,14,YV;16,項目(2" + ") 無法直接合理明確歸屬之非營業收入(損失),N,14,YV;17,項目(2) 與投資計畫產品無關之非營業收入(損失),N,14,YV"),
                new ReliefCard("ASA8", 8, "0001", false, 1, 0,
                        "4,(1)分攤比例 投資計畫產品(勞務)銷貨收入淨額,N,14,Y;5,(1)分攤比例 非投資計畫產品(勞務)銷貨收入淨額,N,14,Y;6,(1)分攤比例 分攤比例%,N,3.2,Y;7,(2)投資計畫產品(勞務)應分" + "攤之非營業收入 應分攤之非營業收入(f),N,14,Y;8,(2)投資計畫產品(勞務)應分攤之非營業收入 無法直接合理明確歸屬之非營業收入(d),N,14,Y;9,(3)投資計畫產品(勞務)應分攤之非營業損失 應分攤之非" + "營業損失(l),N,14,Y;10,(3)投資計畫產品(勞務)應分攤之非營業損失 無法直接合理明確歸屬之非營業損失(j),N,14,Y;11,(4)與投資計畫產品(勞務)有關之非營業收入 (I),N,14,Y;12,(4" + ")與投資計畫產品(勞務)有關之非營業收入 (c),N,14,Y;13,(5)與投資計畫產品(勞務)有關之非營業損失 (II),N,14,Y;14,(5)與投資計畫產品(勞務)有關之非營業損失 (i),N,14,Y"));
        reliefPage(s, gui, rocYear, records, separatePages, "租減A27填寫", "租減第 A27 頁", null,
                new ReliefCard("AT1", 1, null, true, 1, 0,
                        "4,自由港區管理機關,NV,20,Y;5,核准日期,D,7,Y;6,核准文號,NV,30,Y;7,資格審核表適用法律,V,1,Y+1+2;8,一、適用主體 符合免稅辦法規定要件,V,1,Y+1+2;9,一、適用主體 營利" + "事業申報欄 申報結果,V,1,Y+1+2+3;10,一、適用主體 營利事業申報欄 國別代碼,V,2,N;11,一、適用主體 簽證會計師複核欄 複核結果,V,1,N+1+2;12,二、活動範圍 1 營利事業申報欄 申報結果" + ",V,1,Y+1+2;13,二、活動範圍 1 簽證會計師複核欄 複核結果,V,1,N+1+2;14,二、活動範圍 2 營利事業申報欄 申報結果,V,1,Y+1+2;15,二、活動範圍 2 簽證會計師複核欄 複核結果,V," + "1,N+1+2;16,二、活動範圍 3 營利事業,V,1,Y+1+2;17,二、活動範圍 3 營利事業申報欄 申報結果,V,1,Y+1+2;18,二、活動範圍 3 簽證會計師複核欄 複核結果,V,1,N+1+2;19,二" + "、活動範圍 4 營運模式1 境內採購之貨物儲存於自由港區後，銷售予境外客戶之收入,V,1,N+1+2;20,二、活動範圍 4 營運模式1 營利事業申報欄 申報結果,V,1,N+1+2;21,二、活動範圍 4 營運模式1 " + "營利事業申報欄 免稅收入,N,14,N;22,二、活動範圍 4 營運模式1 簽證會計師複核欄 複核結果,V,1,N+1+2;23,二、活動範圍 4 營運模式2 境內採購之貨物儲存於自由港區後，銷售予境內客戶之收入，以境內" + "採購源自其他營利事業(在境內僅從事準備或輔助性質活動)輸入並儲存於自由港區且未改變性質之貨物為限,V,1,N+1+2;24,二、活動範圍 4 營運模式2 營利事業申報欄 申報結果,V,1,N+1+2;25,二、活動範圍 " + "4 營運模式2 營利事業申報欄 免稅收入,N,14,N;26,二、活動範圍 4 營運模式2 簽證會計師複核欄 複核結果,V,1,N+1+2;27,二、活動範圍 4 營運模式3 境內採購其他營利事業境內產製之貨物，銷售予自" + "由港區事業且約定加工後買回並出口，該銷售予自由港區事業之收入,V,1,N+1+2;28,二、活動範圍 4 營運模式3 營利事業申報欄 申報結果,V,1,N+1+2;29,二、活動範圍 4 營運模式3 營利事業申報欄 免稅" + "收入,N,14,N;30,二、活動範圍 4 營運模式3 簽證會計師複核欄 複核結果,V,1,N+1+2;31,二、活動範圍 4 營運模式4 境外自行產製或採購之貨物輸入及儲存於自由港區後，銷售予境內、外客戶之收入,V,1" + ",N+1+2;32,二、活動範圍 4 營運模式4 營利事業申報欄 申報結果,V,1,N+1+2;33,二、活動範圍 4 營運模式4 營利事業申報欄 免稅收入,N,14,N;34,二、活動範圍 4 營運模式4 簽證會計師複" + "核欄 複核結果,V,1,N+1+2;35,三、免徵營利事業所得稅之貨物銷售總額 簽證會計師複核欄 複核結果,V,1,N+1+2;36,三、免徵營利事業所得稅之貨物銷售總額 經查免稅收入,N,14,N;37,會計師複核結論" + " 公司名稱,NV,30,N;38,會計師複核結論 適用法律,V,1,N+1+2;39,會計師複核結論 年度,D,3,N;40,資料與委託合約相符,V,1,N+1+2;41,與核發之證明函資料相符,V,1,N+1+2;42" + ",受委託營利事業名稱,NV,30,N;43,受委託營利事業統一編號,V,8,N;44,受委託營利事業營業地址,NV,50,N"));
        reliefPage(s, gui, rocYear, records, separatePages, "租減A28填寫", "租減第 A28 頁", null,
                new ReliefCard("AT3", 1, "0001", false, 1, 0,
                        "4,免稅收入,N,14,Y;5,應稅收入,N,14,Y;6,可明確歸屬免稅收入之成本、費用及損失-合計,N,14,Y;7,無法明確歸屬免稅收入之成本、費用及損失-合計,N,14,Y;8,免稅所得,N,14,Y;9,(外國" + ")營利事業名稱,NV,15,Y;10,(外國)營利事業統編,V,8,Y"),
                new ReliefCard("AT4", 2, null, true, 1, 25,
                        "4,項目(01) 項目代號,V,4,Y;5,項目(01) 自行調整後申報數,N,14,Y;6,項目(01) 可明確歸屬之費用及損失 屬應稅收入,N,14,Y;7,項目(01) 可明確歸屬之費用及損失 屬免稅收入,N,14" + ",Y;8,項目(01) 無法明確歸屬之費用及損失 屬應稅收入,N,14,Y;9,項目(01) 無法明確歸屬之費用及損失 屬免稅收入,N,14,Y"));
        reliefPage(s, gui, rocYear, records, separatePages, "租減A29填寫", "租減第 A29 頁", null,
                new ReliefCard("AV1", 1, "0000", false, 1, 0,
                        "4,核定日期,D,7,Y;5,核定文號,V,30,Y;6,全年所得額,N,14,YV;7,屬源自交易未上市、未上櫃且未登錄興櫃公司(不包括設立未滿5年國內高風險新創事業公司)股票之證券交易所得(1),N,14,Y;8,其" + "餘屬源自所得稅法第4條之1所定證券交易所得(2),N,14,Y;9,非屬源自所得稅法第4條之1所定證券交易所得(3),N,14,Y;10,當年度所得之扣繳稅額(4),N,14,Y"),
                new ReliefCard("AV1", 2, null, true, 1, 0,
                        "4,合夥人(5),NV,30,Y;5,統一編號(6),V,10,Y;6,證號註記,V,1,Y;7,出生年度,D,3,Y;8,身分別(7),V,1,Y;9,盈餘分配比率(8),N,3.2,Y;10,合夥人營利所得部分 屬所" + "得稅法第4條之1所定證券交易所得 屬源自交易未上市、未上櫃且未登錄興櫃公司(不包括設立未滿5年國內高風險新創事業公司)股票之證券交易所得(9)=(1)×(8),N,14,Y;11,合夥人營利所得部分 屬所得稅法第4條之1" + "所定證券交易所得 其餘屬源自所得稅法第4條之1所定證券交易所得(13)=(2)×(8),N,14,Y;12,合夥人營利所得部分 非屬源自所得稅法第4條之1所定證券交易所得(10)=(3)×(8),N,14,Y;13,合夥" + "人應申報之營利所得(11),N,14,Y;14,合夥人扣繳稅額(12)=(4)×(8),N,14,Y;15,居住地國或地區代碼(14),V,2,N;16,稅務識別碼(TIN)(15),V,30,N"));
        reliefPage(s, gui, rocYear, records, separatePages, "租減A30填寫", "租減第 A30 頁",
                new SeparatePageConfig(".E01", "租減第 A30 頁未分配盈餘實質投資另採媒申",
                        0, 1, "結算申報書本稅年度", false, List.of(1, 0)),
                new ReliefCard("AX1", 1, null, true, 1, 0,
                        "4,興建或購置項目,V,1,Y+1+2+3;5,建築物、軟硬體設備或技術名稱,NV,50,Y;6,數量,N,10,Y;7,單位,NV,2,Y;8,投資日,D,7,Y;9,實際支出金額(已減除政府補助款後之餘額),N,14" + ",Y;10,(114年度開始日起至113年度未分配盈餘申報日)實際支出金額,N,14,Y;11,(113年度未分配盈餘申報日後至116年度終了日)實際支出金額,N,14,N;12,(114年度開始日起至115年度終了日止" + ")實際支出金額,N,14,N;13,(114年度開始日起至114年度終了日止)實際支出金額,N,14,N"),
                new ReliefCard("AX2", 2, "0001", false, 1, 0,
                        "4,聲明事項,V,1,Y+Y+N;5,表二或表三註記,V,1,Y+1+2;6,依所得稅法第66條之9規定計算之113年度未分配盈餘(第11頁第22欄金額)(D),N,14,Y;7,(114年度開始日起至113年度未分配盈" + "餘申報日)實際支出金額,N,14,Y;8,(113年度未分配盈餘申報日後至116年度終了日)實際支出金額(G),N,14,N", "0000000", 1));
        reliefPage(s, gui, rocYear, records, separatePages, "租減A32填寫", "租減第 A32 頁", null,
                new ReliefCard("AY1", 1, "0001", false, 1, 0,
                        "4,捐贈費用加成減除實際可減除金額(W1),N,14,N;5,後備軍人召集優待條例-政府補助款,N,14,N;6,薪資費用加成減除實際可減除金額(W2),N,14,N;7,職業或業餘運動業之捐贈(非具有關係人身分) (1" + ")捐贈收據開立日於114年7月24日以前之捐贈金額,N,14,N;8,職業或業餘運動業之捐贈(非具有關係人身分) (2)捐贈收據開立日於114年7月25日以後之捐贈金額,N,14,N;9,重點運動賽事主辦單位之捐贈 (1" + ")捐贈收據開立日於114年7月24日以前之捐贈金額,N,14,N;10,重點運動賽事主辦單位之捐贈 (2)捐贈收據開立日於114年7月25日以後之捐贈金額,N,14,N"),
                new ReliefCard("AY2", 2, null, true, 1, 0,
                        "4,捐贈對象,NV,30,Y;5,是否為關係人,V,1,Y+Y+N;6,捐贈對象之統一編號,V,8,Y;7,捐贈事由代號,V,1,Y+1+2+3;8,捐贈金額,N,14,Y;9,捐贈收據日期,D,7,Y"),
                new ReliefCard("AY3", 3, null, true, 1, 0,
                        "4,員工姓名,NV,30,Y;5,統一編號,V,10,Y;6,證號註記,V,1,Y;7,召集期間得請假起日,D,7,Y;8,召集期間得請假迄日,D,7,Y;9,公假日數,N,3.3,Y;10,召集期間請公假日數之給付薪資" + "金額,N,14,Y"));
    }

}
