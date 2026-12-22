package com.ledger.service;

import com.ledger.exception.BusinessException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 營利事業所得稅電子結算申報媒體檔案格式引擎（U 批，2026-12-20）。
 *
 * <p><b>格式來源：</b>財政部財政資訊中心「114 年度營利事業所得稅電子
 * 結（決）算及清算申報相關檔案下載」之《114 年度營利事業所得稅電子
 * 結算申報（本稅部分）檔案格式》Ver114.1（115 年 2 月 3 日，官方
 * 115-02-10 更新）通則說明：全文字、UTF-8 無 BOM、欄位以 {@code |}
 * 分隔、紀錄間及最後一筆後 DOS 換行（CRLF）、型態 V（半形）／NV
 * （全形）／N（帶正負號數字）／D（民國日期 7 位）、長度以字元數計、
 * 檔名為統一編號＋副檔名 {@code .001}、基本資料置於檔頭且資料按
 * 表號序存放。Tab 與 LF 不得出現於資料中。</p>
 *
 * <p>本引擎只做機械格式檢核（型態、長度、必填、固定值、允許值、
 * 可為負值、紀錄組裝順序）；官方跨表審核條件不在格式文件內，本引擎
 * 不宣稱通過官方審核程式檢核。V–Z 批逐表加入時以 {@link CardDef}
 * 卡片定義擴充；AA 批加入另採媒申獨立檔（第 9 頁 .K01、租減
 * A13 .X01、A18-1 .G01、A19 .B01、A20 .C01、A30 .E01、第 C4 頁
 * .A01，格式 Ver114.00，114 年 10–11 月）：無表號欄、流水號
 * V(7)、媒體遞送單 01 卡流水號固定 {@code A000000} 且官方允許
 * 免填，組裝順序檢核以呼叫端給定之卡別序為準（同
 * {@link #assembleFile}）。</p>
 *
 * <p>錯誤訊息只指出表號／流水號／欄位序號與欄項名稱，不回顯欄位值
 * （手動補充含個資，見 {@link CitOfficialExportService}）。</p>
 */
public final class CitMediaFormatEngine {

    /** 欄位型態（官方通則第 3 點）。 */
    public enum FieldType { V, NV, N, D }

    /**
     * 欄位定義。
     *
     * @param seq           序號（官方卡片內編號）
     * @param name          欄項名稱
     * @param type          型態
     * @param length        長度（字元數；N 型小數欄位 length 為整數位數、
     *                      scale 為小數位數）
     * @param scale         小數位數（僅 N 型，0 表示整數）
     * @param required      必要欄位（官方「必要欄位」欄為 Y）
     * @param allowNegative 可為負值（官方「可為負值」欄為 V）
     * @param fixedValue    固定值（非 null 時欄位值必須等於此值）
     * @param allowedValues 允許值集合（非 null 且非空時限制之；官方備註
     *                      明列代號者才填，不推定）
     */
    public record FieldDef(int seq, String name, FieldType type, int length, int scale,
                           boolean required, boolean allowNegative,
                           String fixedValue, Set<String> allowedValues) {

        public static FieldDef v(int seq, String name, int length, boolean required) {
            return new FieldDef(seq, name, FieldType.V, length, 0, required, false, null, null);
        }

        public static FieldDef nv(int seq, String name, int length, boolean required) {
            return new FieldDef(seq, name, FieldType.NV, length, 0, required, false, null, null);
        }

        public static FieldDef n(int seq, String name, int length, boolean required,
                                 boolean allowNegative) {
            return new FieldDef(seq, name, FieldType.N, length, 0, required, allowNegative,
                    null, null);
        }

        public static FieldDef d(int seq, String name, int length, boolean required) {
            return new FieldDef(seq, name, FieldType.D, length, 0, required, false, null, null);
        }

        public FieldDef fixed(String value) {
            return new FieldDef(seq, name, type, length, scale, true, allowNegative,
                    value, allowedValues);
        }

        public FieldDef allowed(String... values) {
            return new FieldDef(seq, name, type, length, scale, required, allowNegative,
                    fixedValue, Set.of(values));
        }

        /** 小數位數變體（N 型比率欄：整數位＋小數位，總長含小數點）。 */
        public FieldDef withScale(int newScale) {
            return new FieldDef(seq, name, type, length, newScale, required,
                    allowNegative, fixedValue, allowedValues);
        }

        public FieldDef optional() {
            return new FieldDef(seq, name, type, length, scale, false, allowNegative,
                    fixedValue, allowedValues);
        }
    }

    /**
     * 卡片定義：一筆紀錄的表號、流水號與欄位定義（序號遞增）。
     * 條件必填（如依註記值決定）由呼叫端在組裝前檢核，引擎只驗
     * 定義內的必填；呼叫端可傳入 {@link FieldDef#optional()} 變體
     * 表達條件免填，惟官方必填欄位免填之依據須在呼叫端文件揭露。
     */
    public record CardDef(String tableNo, String serial, List<FieldDef> fields) {
        public CardDef {
            fields = List.copyOf(fields);
        }
    }

    /** 一筆已組裝紀錄（表號、流水號、欄位值、序列化文字）。 */
    public record MediaRecord(String tableNo, String serial, List<String> values, String line) {}

    private CitMediaFormatEngine() {}

    /** 檔名：統一編號＋{@code .001}（官方通則第 5 點）。 */
    public static String fileName(String gui) {
        return fileName(gui, ".001");
    }

    /**
     * 檔名：統一編號＋副檔名（AA 批另採媒申獨立檔副檔名依各頁
     * 格式通則第 5 點：.K01／.X01／.G01／.B01／.C01／.E01／.A01）。
     */
    public static String fileName(String gui, String extension) {
        if (gui == null || !gui.trim().matches("\\d{8}")) {
            throw new BusinessException("營利事業統一編號格式無效（須為 8 碼數字）");
        }
        if (extension == null || !extension.matches("\\.[A-Z0-9]{3}")) {
            throw new BusinessException("媒體檔案副檔名格式無效");
        }
        return gui.trim() + extension;
    }

    /**
     * 依卡片定義組裝一筆紀錄並逐欄檢核。values 數量須與欄位定義相同；
     * null 視為空白。任一欄不符整批拒絕（拋 {@link BusinessException}），
     * 訊息不回顯欄位值。
     */
    public static MediaRecord buildRecord(CardDef card, List<String> values) {
        if (values.size() != card.fields().size()) {
            throw new BusinessException("表號 " + card.tableNo() + " 流水號 " + card.serial()
                    + " 欄位數不符：定義 " + card.fields().size() + " 欄，實際 "
                    + values.size() + " 欄");
        }
        List<String> normalized = new ArrayList<>(values.size());
        for (int i = 0; i < values.size(); i++) {
            FieldDef def = card.fields().get(i);
            String value = values.get(i) == null ? "" : values.get(i);
            validateField(card, def, value);
            normalized.add(value);
        }
        return new MediaRecord(card.tableNo(), card.serial(), List.copyOf(normalized),
                String.join("|", normalized));
    }

    /**
     * 組裝整檔：紀錄須已按表號序排列（基本資料 001 置檔頭），引擎驗證
     * 順序不倒退（表號序以呼叫端給定之順序表為準）；每筆後加 CRLF，
     * 含最後一筆（官方通則第 6 點）。
     *
     * @param tableOrder 表號序（官方目錄順序；未列入之表號拒絕，避免
     *                   後續批次誤置順序）
     */
    public static String assembleFile(List<MediaRecord> records, List<String> tableOrder) {
        if (records.isEmpty()) {
            throw new BusinessException("媒體檔案無任何紀錄，拒絕匯出");
        }
        int lastIndex = -1;
        String lastSerialKey = "";
        for (MediaRecord record : records) {
            int index = tableOrder.indexOf(record.tableNo());
            if (index < 0) {
                throw new BusinessException("表號 " + record.tableNo()
                        + " 不在已實作表號序內，拒絕組裝");
            }
            if (index < lastIndex) {
                throw new BusinessException("紀錄未按表號序存放（表號 " + record.tableNo()
                        + " 出現在較後表號之後），拒絕組裝");
            }
            if (index > lastIndex) {
                lastIndex = index;
                lastSerialKey = "";
            }
            String serialKey = serialSortKey(record.tableNo(), record.serial());
            if (!lastSerialKey.isEmpty() && serialKey.compareTo(lastSerialKey) < 0) {
                throw new BusinessException("表號 " + record.tableNo()
                        + " 流水號未遞增（" + serialKey + " 在 " + lastSerialKey
                        + " 之後），拒絕組裝");
            }
            lastSerialKey = serialKey;
        }
        StringBuilder sb = new StringBuilder();
        for (MediaRecord record : records) {
            sb.append(record.line()).append("\r\n");
        }
        return sb.toString();
    }

    /**
     * 流水號排序鍵（V 批）：060 耗竭及攤提 02 卡流水號固定為
     * {@code A011}，官方順序在 {@code 0011} 之後、{@code 0012} 之前；
     * 字串序 {@code A011} 大於 {@code 0014} 會誤判倒退，故排序時
     * 正規化為 {@code 0011A}（僅排序用，紀錄內容不變）。
     */
    static String serialSortKey(String tableNo, String serial) {
        if ("A011".equals(serial)) {
            return "0011A";
        }
        // X 批：B70 合計卡流水號固定 0000，官方目錄序在明細
        // （0001–9999）之後，排序正規化為 9999A（僅排序用）。
        if ("B70".equals(tableNo) && "0000".equals(serial)) {
            return "9999A";
        }
        return serial;
    }

    /** 整檔位元組：UTF-8 無 BOM（官方通則第 1 點）。 */
    public static byte[] toBytes(String content) {
        return content.getBytes(StandardCharsets.UTF_8);
    }

    private static void validateField(CardDef card, FieldDef def, String value) {
        String where = "表號 " + card.tableNo() + " 流水號 " + card.serial()
                + " 序號 " + def.seq() + "「" + def.name() + "」";
        if (value.indexOf('|') >= 0 || value.indexOf('\t') >= 0
                || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            throw new BusinessException(where + "不得含分隔符號或換行字元");
        }
        if (value.isEmpty()) {
            if (def.required()) {
                throw new BusinessException(where + "為必要欄位，不可空白");
            }
            return;
        }
        if (def.fixedValue() != null && !def.fixedValue().equals(value)) {
            throw new BusinessException(where + "欄項值固定為 " + def.fixedValue());
        }
        if (def.allowedValues() != null && !def.allowedValues().isEmpty()
                && !def.allowedValues().contains(value)) {
            throw new BusinessException(where + "代號不在官方允許值內");
        }
        switch (def.type()) {
            case V -> {
                requireLength(where, value, def.length());
                for (int i = 0; i < value.length(); i++) {
                    char c = value.charAt(i);
                    if (c < 0x20 || c > 0x7E) {
                        throw new BusinessException(where + "須為半形文數字或特殊符號（V 型態）");
                    }
                }
            }
            case NV -> requireLength(where, value, def.length());
            case N -> validateNumber(where, def, value);
            case D -> validateDate(where, def, value);
        }
    }

    private static void requireLength(String where, String value, int maxLength) {
        if (value.codePointCount(0, value.length()) > maxLength) {
            throw new BusinessException(where + "長度超過 " + maxLength + " 字元");
        }
    }

    private static void validateNumber(String where, FieldDef def, String value) {
        String body = value;
        boolean negative = body.startsWith("-");
        if (negative) {
            if (!def.allowNegative()) {
                throw new BusinessException(where + "不可為負值");
            }
            body = body.substring(1);
        }
        if (body.isEmpty()) {
            throw new BusinessException(where + "數字格式錯誤");
        }
        String intPart = body;
        String fracPart = null;
        int dot = body.indexOf('.');
        if (dot >= 0) {
            if (def.scale() == 0) {
                throw new BusinessException(where + "須為整數，不得含小數點");
            }
            intPart = body.substring(0, dot);
            fracPart = body.substring(dot + 1);
            if (fracPart.isEmpty() || fracPart.length() > def.scale()
                    || !fracPart.chars().allMatch(Character::isDigit)) {
                throw new BusinessException(where + "小數位數須為 1~" + def.scale() + " 位數字");
            }
        }
        if (intPart.isEmpty() || !intPart.chars().allMatch(Character::isDigit)) {
            throw new BusinessException(where + "須為數字（N 型態，負數以半形 - 表示）");
        }
        if (intPart.length() > def.length()) {
            throw new BusinessException(where + "整數位數超過 " + def.length() + " 位");
        }
    }

    private static void validateDate(String where, FieldDef def, String value) {
        // D(7)：民國日期 7 位（年度 3、月份 2、日期 2）；D(3)：證書年度 3 位。
        if (value.length() != def.length()
                || !value.chars().allMatch(Character::isDigit)) {
            throw new BusinessException(where + "須為 " + def.length() + " 位數字（D 型態）");
        }
        if (def.length() == 7) {
            int month = Integer.parseInt(value.substring(3, 5));
            int day = Integer.parseInt(value.substring(5, 7));
            // 全零為呼叫端明示「無此日期」之約定（官方未明定，見匯出服務揭露）。
            if (!(month == 0 && day == 0)
                    && (month < 1 || month > 12 || day < 1 || day > 31)) {
                throw new BusinessException(where + "民國日期月份／日期無效");
            }
        }
    }
}
