package com.ledger;

import com.ledger.exception.BusinessException;
import com.ledger.service.TaxExportService.Vat401Data;
import com.ledger.service.Vat401TetUExportService;
import com.ledger.service.Vat401TetUExportService.SupplementalInput;
import com.ledger.service.Vat401TetUExportService.ZeroGroup;
import com.ledger.util.MoneyUtil;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * S 批：401 官方 TET_U 格式匯出測試（附件六 112 欄、overpunch、勾稽拒絕）。
 * 帳上合計：銷售額 1,000,000 元、銷項 50,000、進項 30,000、上期留抵 5,000、
 * 應納 15,000、留抵 0。
 */
public class Vat401TetUExportTest {

    private final Vat401TetUExportService exporter = new Vat401TetUExportService();

    private Vat401Data book() {
        return new Vat401Data("22099131", "測試商行", 115, 2,
                MoneyUtil.toMinor("1000000"), MoneyUtil.toMinor("50000"),
                MoneyUtil.toMinor("30000"), MoneyUtil.toMinor("5000"),
                MoneyUtil.toMinor("15000"), 0L);
    }

    private SupplementalInput baseSupp(Map<Integer, Long> amounts,
                                       Set<ZeroGroup> zeroGroups,
                                       Integer assignSales, Integer assignOutput,
                                       Integer assignInput) {
        return new SupplementalInput("1", "123456789", "0", 25L, amounts, zeroGroups,
                assignSales, assignOutput, assignInput,
                "1", "A", "1", "A123456789", "王小明", "02", "23456789", "", "");
    }

    private Map<Integer, Long> baseAmounts() {
        Map<Integer, Long> m = new LinkedHashMap<>();
        // 進項金額 50-57 逐欄明示；70/71 進項總金額；93/94 退稅明示為零
        m.put(50, MoneyUtil.toMinor("600000"));
        for (int seq = 51; seq <= 57; seq++) {
            m.put(seq, 0L);
        }
        m.put(70, MoneyUtil.toMinor("600000"));
        m.put(71, 0L);
        m.put(93, 0L);
        m.put(94, 0L);
        return m;
    }

    private SupplementalInput okSupp() {
        return baseSupp(baseAmounts(), EnumSet.allOf(ZeroGroup.class), 9, 15, 60);
    }

    private String[] fields(String content) {
        assertTrue(content.endsWith("\r\n"), "記錄須以 CRLF 結尾");
        String record = content.substring(0, content.length() - 2);
        assertFalse(record.contains("\n"), "不得含 lone LF");
        assertFalse(record.contains("\r"), "不得含 lone CR");
        return record.split("\\|", -1);
    }

    @Test
    @DisplayName("S: TET_U 112 欄／111 分隔、推導欄、帳上合計帶入、補零與 overpunch")
    void tetUBasicFormat() {
        String content = exporter.exportTetU(book(), okSupp());
        assertEquals(111, content.chars().filter(c -> c == '|').count());
        String[] f = fields(content);
        assertEquals(112, f.length);
        assertEquals("1", f[0]);                    // 序號1 資料別 401
        assertEquals("00000000", f[1]);             // 序號2 檔案編號全零
        assertEquals("22099131", f[2]);             // 序號3 統編
        assertEquals("11504", f[3]);                // 序號4 所屬年月（迄月：115 年第2期=4月）
        assertEquals("1", f[4]);
        assertEquals("123456789", f[5]);            // 稅籍編號 9 位
        assertEquals("0", f[6]);
        assertEquals("0000000025", f[7]);           // 使用發票份數 9(010) 左補零
        // 歸類確認：銷售全歸序號9、合計序號14；1,000,000 元 S9(012) overpunch 正數尾 0→{
        assertEquals("00000100000{", f[8]);
        assertEquals("00000100000{", f[13]);
        assertEquals("00000000000{", f[9]);         // 歸類確認其餘欄為零（正零 overpunch {）
        // 銷項稅 50,000 元 S9(010)
        assertEquals("000005000{", f[14]);
        assertEquals("000005000{", f[19]);
        // 進項金額／稅額
        assertEquals("00000060000{", f[49]);
        assertEquals("00000060000{", f[57]);        // 序號58 合計進貨及費用
        assertEquals("000003000{", f[59]);          // 序號60
        assertEquals("000003000{", f[67]);          // 序號68
        assertEquals("00000060000{", f[69]);        // 序號70
        assertEquals("000", f[71]);                 // 序號72 不得扣抵比例 9(003)
        // 稅額計算 82/86/87/88/90/91/92/95
        assertEquals("000005000{", f[81]);          // 82 本期銷項合計
        assertEquals("000005000{", f[85]);          // 86 小計
        assertEquals("000003000{", f[86]);          // 87 得扣抵進項合計
        assertEquals("000000500{", f[87]);          // 88 上期留抵
        assertEquals("000003500{", f[89]);          // 90 小計
        assertEquals("000001500{", f[90]);          // 91 應實繳
        assertEquals("000000000{", f[91]);          // 92 申報留抵
        assertEquals("000000000{", f[94]);          // 95 累積留抵＝92（93/94 明示為零）
        // 身分欄 96-104
        assertEquals("1", f[95]);
        assertEquals("A", f[96]);                   // 縣市別附件七
        assertEquals("1", f[97]);
        assertEquals("A123456789", f[98]);
        assertEquals("王小明", f[99]);
        assertEquals("02", f[100]);
        assertEquals("23456789", f[101]);
        assertEquals("", f[102]);
        assertEquals("", f[103]);
        // 特種／國外勞務明示為零
        assertEquals("00000000000{", f[31]);
        assertEquals("000000000{", f[111]);
        // 欄位表集中定義
        assertEquals(112, Vat401TetUExportService.FIELD_DEFS.size());
        assertEquals("S9", Vat401TetUExportService.FIELD_DEFS.get(13).attribute());
        assertEquals(12, Vat401TetUExportService.FIELD_DEFS.get(13).length());
        assertEquals(10, Vat401TetUExportService.FIELD_DEFS.get(19).length());
        assertEquals("X", Vat401TetUExportService.FIELD_DEFS.get(5).attribute());
        assertEquals(9, Vat401TetUExportService.FIELD_DEFS.get(5).length());
        assertEquals(50, Vat401TetUExportService.FIELD_DEFS.get(103).length());
    }

    @Test
    @DisplayName("S: 寫檔 UTF-8 無 BOM、CRLF、檔名 統編.TET_U")
    void tetUFileNoBomCrlfName(@TempDir Path dir) throws Exception {
        assertEquals("22099131.TET_U", Vat401TetUExportService.fileName("22099131"));
        Path target = exporter.exportTetUToDirectory(book(), okSupp(), dir);
        assertEquals("22099131.TET_U", target.getFileName().toString());
        byte[] bytes = Files.readAllBytes(target);
        assertFalse(bytes.length >= 3
                && bytes[0] == (byte) 0xEF && bytes[1] == (byte) 0xBB && bytes[2] == (byte) 0xBF,
                "UTF-8 無 BOM");
        assertEquals((byte) '1', bytes[0]);
        assertEquals((byte) '\r', bytes[bytes.length - 2]);
        assertEquals((byte) '\n', bytes[bytes.length - 1]);
        assertEquals(exporter.exportTetU(book(), okSupp()),
                Files.readString(target, StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("S: overpunch 正負與零（退回折讓負數、逐欄分列勾稽通過）")
    void tetUOverpunchNegativeAndBreakdown() {
        Map<Integer, Long> m = baseAmounts();
        // 應稅銷售額分列：三聯式 1,010,000、退回折讓 -10,000，合計 1,000,000
        m.put(9, MoneyUtil.toMinor("1010000"));
        m.put(10, 0L); m.put(11, 0L); m.put(12, 0L);
        m.put(13, MoneyUtil.toMinor("-10000"));
        // 應稅稅額分列：50,500 與 -500
        m.put(15, MoneyUtil.toMinor("50500"));
        m.put(16, 0L); m.put(17, 0L); m.put(18, 0L);
        m.put(19, MoneyUtil.toMinor("-500"));
        // 進項稅額分列逐欄：60=30,000 其餘零（含退出折讓明示零）
        m.put(60, MoneyUtil.toMinor("30000"));
        for (int seq = 61; seq <= 67; seq++) {
            m.put(seq, 0L);
        }
        String[] f = fields(exporter.exportTetU(book(),
                baseSupp(m, EnumSet.allOf(ZeroGroup.class), null, null, null)));
        assertEquals("00000101000{", f[8]);
        assertEquals("00000001000}", f[12]);        // -10,000 負數尾 0→}
        assertEquals("000005050{", f[14]);
        assertEquals("000000050}", f[18]);          // -500
        // 非整十尾數：以歸類銷售額 1,234,567 元情境驗尾數對應（另組帳上合計）
        Vat401Data odd = new Vat401Data("22099131", "測試商行", 115, 1,
                MoneyUtil.toMinor("1234567"), MoneyUtil.toMinor("61728"),
                MoneyUtil.toMinor("61728"), 0L, 0L, 0L);
        Map<Integer, Long> m2 = baseAmounts();
        m2.put(50, MoneyUtil.toMinor("1234567"));
        m2.put(70, MoneyUtil.toMinor("1234567"));
        String[] f2 = fields(exporter.exportTetU(odd,
                baseSupp(m2, EnumSet.allOf(ZeroGroup.class), 9, 15, 60)));
        assertEquals("00000123456G", f2[8]);        // 正數尾 7→G
        assertEquals("000006172H", f2[14]);         // 正數尾 8→H
        assertEquals("11502", f2[3]);               // 第1期迄月 2 月
    }

    @Test
    @DisplayName("S: 分列合計與帳上合計勾稽不一致拒絕並指出組別與差額")
    void tetUReconciliationMismatch() {
        Map<Integer, Long> m = baseAmounts();
        m.put(9, MoneyUtil.toMinor("900000"));
        m.put(10, 0L); m.put(11, 0L); m.put(12, 0L); m.put(13, 0L);
        BusinessException ex = assertThrows(BusinessException.class, () -> exporter.exportTetU(book(),
                baseSupp(m, EnumSet.allOf(ZeroGroup.class), null, 15, 60)));
        assertTrue(ex.getMessage().contains("應稅銷售額分列"), ex.getMessage());
        assertTrue(ex.getMessage().contains("差額 -100000"), ex.getMessage());

        Map<Integer, Long> m2 = baseAmounts();
        m2.put(60, MoneyUtil.toMinor("31000"));
        for (int seq = 61; seq <= 67; seq++) {
            m2.put(seq, 0L);
        }
        ex = assertThrows(BusinessException.class, () -> exporter.exportTetU(book(),
                baseSupp(m2, EnumSet.allOf(ZeroGroup.class), 9, 15, null)));
        assertTrue(ex.getMessage().contains("進項稅額分列"), ex.getMessage());
        assertTrue(ex.getMessage().contains("差額 1000"), ex.getMessage());
    }

    @Test
    @DisplayName("S: 未填分列拒絕（不得默默補零）；歸類確認通過；部分填寫與零組未確認拒絕")
    void tetUMissingBreakdownRejected() {
        // 全未填且未歸類
        BusinessException ex = assertThrows(BusinessException.class, () -> exporter.exportTetU(book(),
                baseSupp(baseAmounts(), EnumSet.allOf(ZeroGroup.class), null, 15, 60)));
        assertTrue(ex.getMessage().contains("不得默默補零"), ex.getMessage());
        assertTrue(ex.getMessage().contains("歸入"), ex.getMessage());
        // 歸類確認通過（okSupp）且歸類序號無效拒絕
        assertEquals(112, fields(exporter.exportTetU(book(), okSupp())).length);
        ex = assertThrows(BusinessException.class, () -> exporter.exportTetU(book(),
                baseSupp(baseAmounts(), EnumSet.allOf(ZeroGroup.class), 13, 15, 60)));
        assertTrue(ex.getMessage().contains("歸類序號無效"), ex.getMessage());
        // 部分填寫拒絕並指出缺欄
        Map<Integer, Long> partial = baseAmounts();
        partial.put(9, MoneyUtil.toMinor("1000000"));
        ex = assertThrows(BusinessException.class, () -> exporter.exportTetU(book(),
                baseSupp(partial, EnumSet.allOf(ZeroGroup.class), null, 15, 60)));
        assertTrue(ex.getMessage().contains("分列未填完整"), ex.getMessage());
        // 零組未確認拒絕（特種稅額須明示確認為零）
        EnumSet<ZeroGroup> missingSpecial = EnumSet.allOf(ZeroGroup.class);
        missingSpecial.remove(ZeroGroup.SPECIAL);
        ex = assertThrows(BusinessException.class, () -> exporter.exportTetU(book(),
                baseSupp(baseAmounts(), missingSpecial, 9, 15, 60)));
        assertTrue(ex.getMessage().contains("特種稅額"), ex.getMessage());
        assertTrue(ex.getMessage().contains("明示確認為零"), ex.getMessage());
        // 特種填非零拒絕（403/404 範圍）
        Map<Integer, Long> specialNonZero = baseAmounts();
        specialNonZero.put(32, MoneyUtil.toMinor("1000"));
        ex = assertThrows(BusinessException.class, () -> exporter.exportTetU(book(),
                baseSupp(specialNonZero, EnumSet.allOf(ZeroGroup.class), 9, 15, 60)));
        assertTrue(ex.getMessage().contains("403"), ex.getMessage());
        // 進項金額未逐欄填拒絕
        Map<Integer, Long> noInputAmount = baseAmounts();
        noInputAmount.remove(51);
        ex = assertThrows(BusinessException.class, () -> exporter.exportTetU(book(),
                baseSupp(noInputAmount, EnumSet.allOf(ZeroGroup.class), 9, 15, 60)));
        assertTrue(ex.getMessage().contains("序號51"), ex.getMessage());
        // 93/94 未明示拒絕
        Map<Integer, Long> noRefund = baseAmounts();
        noRefund.remove(93);
        ex = assertThrows(BusinessException.class, () -> exporter.exportTetU(book(),
                baseSupp(noRefund, EnumSet.allOf(ZeroGroup.class), 9, 15, 60)));
        assertTrue(ex.getMessage().contains("序號93"), ex.getMessage());
    }

    @Test
    @DisplayName("S: 非整元拒絕不四捨五入（帳上與人工金額皆然）；計算欄不得人工覆寫")
    void tetUNonWholeYuanRejected() {
        Vat401Data fractional = new Vat401Data("22099131", "測試商行", 115, 2,
                MoneyUtil.toMinor("1000000") + 50, MoneyUtil.toMinor("50000"),
                MoneyUtil.toMinor("30000"), MoneyUtil.toMinor("5000"),
                MoneyUtil.toMinor("15000"), 0L);
        BusinessException ex = assertThrows(BusinessException.class,
                () -> exporter.exportTetU(fractional, okSupp()));
        assertTrue(ex.getMessage().contains("非整元"), ex.getMessage());
        assertTrue(ex.getMessage().contains("不四捨五入"), ex.getMessage());

        Map<Integer, Long> m = baseAmounts();
        m.put(50, MoneyUtil.toMinor("600000") + 1);
        ex = assertThrows(BusinessException.class, () -> exporter.exportTetU(book(),
                baseSupp(m, EnumSet.allOf(ZeroGroup.class), 9, 15, 60)));
        assertTrue(ex.getMessage().contains("序號50"), ex.getMessage());
        assertTrue(ex.getMessage().contains("非整元"), ex.getMessage());

        Map<Integer, Long> override = baseAmounts();
        override.put(14, MoneyUtil.toMinor("1000000"));
        ex = assertThrows(BusinessException.class, () -> exporter.exportTetU(book(),
                baseSupp(override, EnumSet.allOf(ZeroGroup.class), 9, 15, 60)));
        assertTrue(ex.getMessage().contains("不得人工填寫覆寫"), ex.getMessage());
    }

    @Test
    @DisplayName("S: 人工身分欄驗證（稅籍編號長度、縣市別代號、申報/總繳代號、申報人）")
    void tetUIdentityValidation() {
        SupplementalInput ok = okSupp();
        // 稅籍編號 8 位拒絕
        BusinessException ex = assertThrows(BusinessException.class, () -> exporter.exportTetU(book(),
                new SupplementalInput("1", "12345678", "0", 25L, ok.manualAmountsMinor(),
                        ok.zeroConfirmedGroups(), 9, 15, 60, "1", "A", "1",
                        "A123456789", "王小明", "02", "23456789", "", "")));
        assertTrue(ex.getMessage().contains("稅籍編號"), ex.getMessage());
        assertTrue(ex.getMessage().contains("9 位"), ex.getMessage());
        // 縣市別舊代號 L（臺中縣已合併）與無效代號拒絕；小寫正規化通過
        ex = assertThrows(BusinessException.class, () -> exporter.exportTetU(book(),
                new SupplementalInput("1", "123456789", "0", 25L, ok.manualAmountsMinor(),
                        ok.zeroConfirmedGroups(), 9, 15, 60, "1", "L", "1",
                        "A123456789", "王小明", "02", "23456789", "", "")));
        assertTrue(ex.getMessage().contains("縣市別"), ex.getMessage());
        assertTrue(ex.getMessage().contains("附件七"), ex.getMessage());
        String[] f = fields(exporter.exportTetU(book(),
                new SupplementalInput("1", "123456789", "0", 25L, ok.manualAmountsMinor(),
                        ok.zeroConfirmedGroups(), 9, 15, 60, "1", "f", "1",
                        "A123456789", "王小明", "02", "23456789", "", "")));
        assertEquals("F", f[96]);
        // 申報代號與總繳代號不一致、總繳 2、按月申報拒絕
        assertThrows(BusinessException.class, () -> exporter.exportTetU(book(),
                new SupplementalInput("5", "123456789", "0", 25L, ok.manualAmountsMinor(),
                        ok.zeroConfirmedGroups(), 9, 15, 60, "1", "A", "1",
                        "A123456789", "王小明", "02", "23456789", "", "")));
        ex = assertThrows(BusinessException.class, () -> exporter.exportTetU(book(),
                new SupplementalInput("1", "123456789", "2", 25L, ok.manualAmountsMinor(),
                        ok.zeroConfirmedGroups(), 9, 15, 60, "1", "A", "1",
                        "A123456789", "王小明", "02", "23456789", "", "")));
        assertTrue(ex.getMessage().contains("總繳代號 2"), ex.getMessage());
        ex = assertThrows(BusinessException.class, () -> exporter.exportTetU(book(),
                new SupplementalInput("1", "123456789", "0", 25L, ok.manualAmountsMinor(),
                        ok.zeroConfirmedGroups(), 9, 15, 60, "2", "A", "1",
                        "A123456789", "王小明", "02", "23456789", "", "")));
        assertTrue(ex.getMessage().contains("按月"), ex.getMessage());
        // 使用發票份數未填拒絕
        ex = assertThrows(BusinessException.class, () -> exporter.exportTetU(book(),
                new SupplementalInput("1", "123456789", "0", null, ok.manualAmountsMinor(),
                        ok.zeroConfirmedGroups(), 9, 15, 60, "1", "A", "1",
                        "A123456789", "王小明", "02", "23456789", "", "")));
        assertTrue(ex.getMessage().contains("使用發票份數"), ex.getMessage());
        // 申報人證號格式錯誤且訊息不回顯個資；委任須填登錄字號、自行須空白
        ex = assertThrows(BusinessException.class, () -> exporter.exportTetU(book(),
                new SupplementalInput("1", "123456789", "0", 25L, ok.manualAmountsMinor(),
                        ok.zeroConfirmedGroups(), 9, 15, 60, "1", "A", "1",
                        "SECRET123", "王小明", "02", "23456789", "", "")));
        assertTrue(ex.getMessage().contains("序號99"), ex.getMessage());
        assertFalse(ex.getMessage().contains("SECRET123"), "錯誤訊息不得回顯申報人個資");
        assertThrows(BusinessException.class, () -> exporter.exportTetU(book(),
                new SupplementalInput("1", "123456789", "0", 25L, ok.manualAmountsMinor(),
                        ok.zeroConfirmedGroups(), 9, 15, 60, "1", "A", "2",
                        "A123456789", "王小明", "02", "23456789", "", "")));
        assertThrows(BusinessException.class, () -> exporter.exportTetU(book(),
                new SupplementalInput("1", "123456789", "0", 25L, ok.manualAmountsMinor(),
                        ok.zeroConfirmedGroups(), 9, 15, 60, "1", "A", "1",
                        "A123456789", "王小明", "02", "23456789", "", "台財稅登字第1號")));
        String[] agent = fields(exporter.exportTetU(book(),
                new SupplementalInput("1", "123456789", "0", 25L, ok.manualAmountsMinor(),
                        ok.zeroConfirmedGroups(), 9, 15, 60, "1", "A", "2",
                        "A123456789", "王小明", "02", "23456789", "123", "台財稅登字第1號")));
        assertEquals("2", agent[97]);
        assertEquals("123", agent[102]);
        assertEquals("台財稅登字第1號", agent[103]);
    }

    @Test
    @DisplayName("S: 留抵與退稅勾稽（92=95 預設；94 退稅後 95=92-94；超限拒絕）")
    void tetUCarryforwardAndRefund() {
        Vat401Data carry = new Vat401Data("22099131", "測試商行", 115, 2,
                MoneyUtil.toMinor("100000"), MoneyUtil.toMinor("5000"),
                MoneyUtil.toMinor("20000"), 0L, 0L, MoneyUtil.toMinor("15000"));
        Map<Integer, Long> m = baseAmounts();
        m.put(50, MoneyUtil.toMinor("400000"));
        m.put(70, MoneyUtil.toMinor("400000"));
        String[] f = fields(exporter.exportTetU(carry,
                baseSupp(m, EnumSet.allOf(ZeroGroup.class), 9, 15, 60)));
        assertEquals("000000000{", f[90]);          // 91 應實繳 0
        assertEquals("000001500{", f[91]);          // 92 申報留抵
        assertEquals("000001500{", f[94]);          // 95 累積留抵＝92
        // 退稅 5,000（限額 8,000）：95＝10,000
        m.put(93, MoneyUtil.toMinor("8000"));
        m.put(94, MoneyUtil.toMinor("5000"));
        f = fields(exporter.exportTetU(carry,
                baseSupp(m, EnumSet.allOf(ZeroGroup.class), 9, 15, 60)));
        assertEquals("000000800{", f[92]);
        assertEquals("000000500{", f[93]);
        assertEquals("000001000{", f[94]);
        // 應退稅額大於限額拒絕
        m.put(94, MoneyUtil.toMinor("9000"));
        BusinessException ex = assertThrows(BusinessException.class, () -> exporter.exportTetU(carry,
                baseSupp(m, EnumSet.allOf(ZeroGroup.class), 9, 15, 60)));
        assertTrue(ex.getMessage().contains("退稅勾稽"), ex.getMessage());
    }

    @Test
    @DisplayName("S: UI 補充文字解析（鍵=值、歸類、確認零）與定位文字")
    void tetUParseSupplementalText() {
        String text = """
                # 身分欄
                5=1
                6=123456789
                7=0
                8=25
                96=1
                97=A
                98=1
                99=A123456789
                100=王小明
                101=02
                102=23456789
                歸類銷售=9
                歸類銷項稅=15
                歸類進項稅=60
                確認零=ZERO_RATE_EXEMPT,SPECIAL,SALES_ANALYSIS
                確認零=MIXED_USE_CUSTOMS_FOREIGN,TAX_ADJUSTMENTS,FOREIGN_LABOR_BANK
                50=600000
                51=0
                52=0
                53=0
                54=0
                55=0
                56=0
                57=0
                70=600000
                71=0
                93=0
                94=0
                """;
        SupplementalInput parsed = exporter.parseSupplementalText(text);
        assertEquals(exporter.exportTetU(book(), okSupp()), exporter.exportTetU(book(), parsed));
        BusinessException ex = assertThrows(BusinessException.class,
                () -> exporter.parseSupplementalText("確認零=NOPE"));
        assertTrue(ex.getMessage().contains("確認零組別無效"), ex.getMessage());
        assertTrue(Vat401TetUExportService.TET_U_POSITIONING.contains("附件六"));
        assertTrue(Vat401TetUExportService.TET_U_POSITIONING.contains("1130001073"));
        assertTrue(Vat401TetUExportService.TET_U_POSITIONING.contains("BAN.TXT"));
        assertTrue(Vat401TetUExportService.TET_U_POSITIONING.contains("INTERNAL_ESTIMATE_ONLY"));
        assertTrue(Vat401TetUExportService.TET_U_POSITIONING.contains("非申報本身"));
    }
}
