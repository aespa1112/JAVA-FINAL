package com.ledger.service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 備份 bundle manifest 編解碼（Batch AY，優化建議第 9 項）：
 * 自 BackupService 拆出 JSON 字串跳脫與最小 JSON 解析器，
 * 行為不變，公開 API 仍在 BackupService。
 */
final class BackupBundleCodec {

    private BackupBundleCodec() {
    }

    static String jsonEscape(String value) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }

    /** 最小 JSON 解析器（僅供 manifest.json；物件／陣列／字串／數字／布林／null）。 */
    static final class MiniJsonParser {
        private final String text;
        private int pos;

        MiniJsonParser(String text) {
            this.text = text == null ? "" : text;
        }

        Object parse() throws IOException {
            Object value = parseValue();
            skipWs();
            if (pos != text.length()) {
                throw new IOException("manifest JSON 尾端有多餘內容");
            }
            return value;
        }

        private void skipWs() {
            while (pos < text.length() && Character.isWhitespace(text.charAt(pos))) {
                pos++;
            }
        }

        private Object parseValue() throws IOException {
            skipWs();
            if (pos >= text.length()) {
                throw new IOException("manifest JSON 不完整");
            }
            char c = text.charAt(pos);
            return switch (c) {
                case '{' -> parseObject();
                case '[' -> parseArray();
                case '"' -> parseString();
                case 't' -> parseLiteral("true", Boolean.TRUE);
                case 'f' -> parseLiteral("false", Boolean.FALSE);
                case 'n' -> parseLiteral("null", null);
                default -> parseNumber();
            };
        }

        private Object parseLiteral(String literal, Object value) throws IOException {
            if (!text.startsWith(literal, pos)) {
                throw new IOException("manifest JSON 字面值無效");
            }
            pos += literal.length();
            return value;
        }

        private Map<String, Object> parseObject() throws IOException {
            Map<String, Object> map = new java.util.LinkedHashMap<>();
            pos++;
            skipWs();
            if (pos < text.length() && text.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (true) {
                skipWs();
                String key = parseString();
                skipWs();
                if (pos >= text.length() || text.charAt(pos) != ':') {
                    throw new IOException("manifest JSON 物件缺少冒號");
                }
                pos++;
                map.put(key, parseValue());
                skipWs();
                if (pos < text.length() && text.charAt(pos) == ',') {
                    pos++;
                    continue;
                }
                if (pos < text.length() && text.charAt(pos) == '}') {
                    pos++;
                    return map;
                }
                throw new IOException("manifest JSON 物件格式無效");
            }
        }

        private List<Object> parseArray() throws IOException {
            List<Object> list = new ArrayList<>();
            pos++;
            skipWs();
            if (pos < text.length() && text.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (true) {
                list.add(parseValue());
                skipWs();
                if (pos < text.length() && text.charAt(pos) == ',') {
                    pos++;
                    continue;
                }
                if (pos < text.length() && text.charAt(pos) == ']') {
                    pos++;
                    return list;
                }
                throw new IOException("manifest JSON 陣列格式無效");
            }
        }

        private String parseString() throws IOException {
            if (pos >= text.length() || text.charAt(pos) != '"') {
                throw new IOException("manifest JSON 字串格式無效");
            }
            pos++;
            StringBuilder sb = new StringBuilder();
            while (pos < text.length()) {
                char c = text.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    if (pos >= text.length()) {
                        break;
                    }
                    char esc = text.charAt(pos++);
                    switch (esc) {
                        case '"' -> sb.append('"');
                        case '\\' -> sb.append('\\');
                        case '/' -> sb.append('/');
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (pos + 4 > text.length()) {
                                throw new IOException("manifest JSON unicode 跳脫不完整");
                            }
                            sb.append((char) Integer.parseInt(
                                    text.substring(pos, pos + 4), 16));
                            pos += 4;
                        }
                        default -> throw new IOException("manifest JSON 跳脫字元無效: " + esc);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IOException("manifest JSON 字串未結束");
        }

        private Number parseNumber() throws IOException {
            int start = pos;
            while (pos < text.length()
                    && "-+0123456789.eE".indexOf(text.charAt(pos)) >= 0) {
                pos++;
            }
            if (start == pos) {
                throw new IOException("manifest JSON 數字格式無效");
            }
            String raw = text.substring(start, pos);
            try {
                return Long.parseLong(raw);
            } catch (NumberFormatException e) {
                try {
                    return Double.parseDouble(raw);
                } catch (NumberFormatException e2) {
                    throw new IOException("manifest JSON 數字格式無效: " + raw);
                }
            }
        }
    }

    // ---------- 加密／解密 ----------

}
