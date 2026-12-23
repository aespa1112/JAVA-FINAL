package com.ledger.net;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Payload 鍵值結構編碼（Batch AK，設計 §3.3）：欄位編號＋型別標籤＋值，
 * 手寫編解碼、零依賴。未知欄位編號跳過（向前相容）；同一編號可重複
 * （清單型結果以重複欄位表達）。金額一律 long minor units，禁止浮點。
 *
 * <p>欄位格式：{@code [fieldNo:varint][type:byte][value]}；
 * STRING/BYTES 為 {@code [len:varint][bytes]}，LONG 為 zigzag varint，
 * BOOL 為單 byte。每欄位長度上限 256 KiB，超限視為結構錯誤。</p>
 */
public final class Payload {

    private static final int T_STRING = 1;
    private static final int T_LONG = 2;
    private static final int T_BOOL = 3;
    private static final int T_BYTES = 4;
    private static final int MAX_FIELD_BYTES = 256 * 1024;

    private final Map<Integer, List<Object>> fields = new LinkedHashMap<>();

    private Payload() {
    }

    public static Payload create() {
        return new Payload();
    }

    public Payload putString(int field, String value) {
        if (value != null) add(field, value);
        return this;
    }

    public Payload putLong(int field, long value) {
        add(field, value);
        return this;
    }

    public Payload putBool(int field, boolean value) {
        add(field, value);
        return this;
    }

    public Payload putBytes(int field, byte[] value) {
        if (value != null) add(field, value);
        return this;
    }

    private void add(int field, Object value) {
        if (field <= 0) throw new IllegalArgumentException("fieldNo 必須為正: " + field);
        fields.computeIfAbsent(field, k -> new ArrayList<>()).add(value);
    }

    public boolean has(int field) {
        return fields.containsKey(field);
    }

    public String getString(int field) {
        Object v = first(field);
        return v instanceof String s ? s : null;
    }

    public Long getLong(int field) {
        Object v = first(field);
        return v instanceof Long l ? l : null;
    }

    public long getLongOr(int field, long fallback) {
        Long v = getLong(field);
        return v != null ? v : fallback;
    }

    public Boolean getBool(int field) {
        Object v = first(field);
        return v instanceof Boolean b ? b : null;
    }

    public byte[] getBytes(int field) {
        Object v = first(field);
        return v instanceof byte[] b ? b : null;
    }

    public List<String> getStrings(int field) {
        List<String> out = new ArrayList<>();
        for (Object v : fields.getOrDefault(field, List.of())) {
            if (v instanceof String s) out.add(s);
        }
        return out;
    }

    private Object first(int field) {
        List<Object> list = fields.get(field);
        return list == null || list.isEmpty() ? null : list.get(0);
    }

    public Payload copy() {
        Payload copy = new Payload();
        for (Map.Entry<Integer, List<Object>> e : fields.entrySet()) {
            copy.fields.put(e.getKey(), new ArrayList<>(e.getValue()));
        }
        return copy;
    }

    /** 編碼但排除指定欄位（警告確認重送時比對首次請求內容用）。 */
    public byte[] encodeExcluding(int excludeField) {
        Payload copy = new Payload();
        for (Map.Entry<Integer, List<Object>> e : fields.entrySet()) {
            if (e.getKey() == excludeField) continue;
            copy.fields.put(e.getKey(), new ArrayList<>(e.getValue()));
        }
        return copy.encode();
    }

    public byte[] encode() {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(bos);
        try {
            for (Map.Entry<Integer, List<Object>> e : fields.entrySet()) {
                for (Object v : e.getValue()) {
                    writeVarint(dos, e.getKey());
                    if (v instanceof String s) {
                        byte[] b = s.getBytes(StandardCharsets.UTF_8);
                        if (b.length > MAX_FIELD_BYTES) {
                            throw new IllegalArgumentException("欄位過長: " + e.getKey());
                        }
                        dos.writeByte(T_STRING);
                        writeVarint(dos, b.length);
                        dos.write(b);
                    } else if (v instanceof Long l) {
                        dos.writeByte(T_LONG);
                        writeVarint(dos, (l << 1) ^ (l >> 63));
                    } else if (v instanceof Boolean b) {
                        dos.writeByte(T_BOOL);
                        dos.writeByte(b ? 1 : 0);
                    } else if (v instanceof byte[] b) {
                        if (b.length > MAX_FIELD_BYTES) {
                            throw new IllegalArgumentException("欄位過長: " + e.getKey());
                        }
                        dos.writeByte(T_BYTES);
                        writeVarint(dos, b.length);
                        dos.write(b);
                    }
                }
            }
            dos.flush();
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
        return bos.toByteArray();
    }

    /** 解碼；結構錯誤拋 ProtocolException（呼叫端斷線或回 ERR_MALFORMED_PAYLOAD）。 */
    public static Payload decode(byte[] data) throws Protocol.ProtocolException {
        Payload p = new Payload();
        if (data == null || data.length == 0) return p;
        ByteBuffer buf = ByteBuffer.wrap(data);
        while (buf.hasRemaining()) {
            long fieldNo = readVarint(buf);
            if (fieldNo <= 0 || fieldNo > Integer.MAX_VALUE) {
                throw new Protocol.ProtocolException("fieldNo 不合法: " + fieldNo);
            }
            if (!buf.hasRemaining()) throw new Protocol.ProtocolException("欄位截斷");
            int type = buf.get() & 0xFF;
            switch (type) {
                case T_STRING -> {
                    byte[] b = readBytes(buf);
                    p.add((int) fieldNo, new String(b, StandardCharsets.UTF_8));
                }
                case T_LONG -> {
                    long raw = readVarint(buf);
                    p.add((int) fieldNo, (raw >>> 1) ^ -(raw & 1));
                }
                case T_BOOL -> {
                    if (!buf.hasRemaining()) throw new Protocol.ProtocolException("bool 截斷");
                    p.add((int) fieldNo, buf.get() != 0);
                }
                case T_BYTES -> p.add((int) fieldNo, readBytes(buf));
                default -> throw new Protocol.ProtocolException("未知型別標籤: " + type);
            }
        }
        return p;
    }

    private static byte[] readBytes(ByteBuffer buf) throws Protocol.ProtocolException {
        long len = readVarint(buf);
        if (len < 0 || len > MAX_FIELD_BYTES || len > buf.remaining()) {
            throw new Protocol.ProtocolException("欄位長度不合法: " + len);
        }
        byte[] b = new byte[(int) len];
        buf.get(b);
        return b;
    }

    private static void writeVarint(DataOutputStream dos, long value) throws IOException {
        long v = value;
        while ((v & ~0x7FL) != 0) {
            dos.writeByte((int) ((v & 0x7F) | 0x80));
            v >>>= 7;
        }
        dos.writeByte((int) v);
    }

    private static long readVarint(ByteBuffer buf) throws Protocol.ProtocolException {
        long result = 0;
        int shift = 0;
        while (true) {
            if (!buf.hasRemaining()) throw new Protocol.ProtocolException("varint 截斷");
            int b = buf.get() & 0xFF;
            result |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return result;
            shift += 7;
            if (shift >= 64) throw new Protocol.ProtocolException("varint 過長");
        }
    }
}
