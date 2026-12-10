package com.ledger.dao;

import com.ledger.config.DbManager;
import com.ledger.model.AuditLog;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * 審計日誌 DAO（含雜湊鏈，schema v4）。
 *
 * <p>雜湊鏈（hash chain）設計 — 僅供「偵測竄改」，並非防竄改證明：</p>
 * <ul>
 *   <li>每一筆 audit_log 都存 {@code prev_hash}（前一筆的 hash；首筆為 {@code "GENESIS"}）
 *       與 {@code hash}（本筆的 SHA-256）。</li>
 *   <li>標準（canonical）字串格式（固定、不可更動；null 一律視為空字串）：
 *       <pre>prev_hash + "|" + action + "|" + target + "|" + record_id + "|" + operator
 *       + "|" + old_data + "|" + new_data + "|" + created_at</pre>
 *       其中 {@code record_id} 為 null 時為空字串；{@code created_at} 格式為
 *       {@code yyyy-MM-dd HH:mm:ss}（本地時間，由 Java 在寫入當下產生並明確寫入欄位，
 *       而非依賴 SQLite 預設值，否則雜湊無法在寫入前計算、驗證時也無法重現）。</li>
 *   <li>{@code hash = hex(SHA-256(UTF-8(canonical)))}，小寫十六進位。</li>
 * </ul>
 * <p>誠實聲明：此鏈只能「偵測」事後竄改（任一欄位被改，重新計算即不符）。
 * 它不能使資料庫檔案本身防竄改：持有檔案的本機管理員可刪除整個檔案、
 * 或重算整條鏈偽造一致的日誌。真正的防竄改需要異地備份／WORM 儲存／
 * 外部時間戳記等控制，本系統未提供，見 {@link #verifyAuditChain()} 說明。</p>
 * <p>舊版（v3 以前）資料列的 {@code hash} 為 NULL，驗證時會被列為
 * {@code LEGACY_NO_HASH}（無法驗證），而非誤判為通過。</p>
 */
public class AuditDao {

    /** 首筆日誌的 prev_hash。 */
    public static final String GENESIS_PREV_HASH = "GENESIS";

    private static final DateTimeFormatter CREATED_AT_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 雜湊鏈驗證結果。 */
    public record ChainVerification(boolean valid, List<Long> brokenIds, List<String> problems) {}

    public void log(Connection conn, String action, String target, Long recordId, String operator) throws SQLException {
        log(conn, action, target, recordId, operator, null, null);
    }

    public void log(Connection conn, String action, String target, Long recordId, String operator, String oldData, String newData) throws SQLException {
        ensureHashColumns(conn);
        String createdAt = LocalDateTime.now().format(CREATED_AT_FMT);
        String prevHash = lastHash(conn);
        String hash = computeHash(prevHash, action, target, recordId, operator, oldData, newData, createdAt);
        String sql = "INSERT INTO audit_log (action, target, record_id, operator, old_data, new_data, created_at, prev_hash, hash) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, action);
            ps.setString(2, target);
            if (recordId != null) {
                ps.setLong(3, recordId);
            } else {
                ps.setNull(3, Types.INTEGER);
            }
            ps.setString(4, operator);
            ps.setString(5, oldData);
            ps.setString(6, newData);
            ps.setString(7, createdAt);
            ps.setString(8, prevHash);
            ps.setString(9, hash);
            ps.executeUpdate();
        }
    }

    /**
     * 重新計算整條雜湊鏈並比對。任一列的 prev_hash 不等於前一列的 hash、
     * 或依標準格式重算的 hash 與儲存值不符、或 hash 為 NULL（舊版列），
     * 該列即列入 brokenIds，valid 為 false。
     * 空日誌視為有效（valid=true、無損壞列）。
     */
    public ChainVerification verifyAuditChain() throws SQLException {
        try (Connection conn = DbManager.get()) {
            return verifyAuditChain(conn);
        }
    }

    public ChainVerification verifyAuditChain(Connection conn) throws SQLException {
        ensureHashColumns(conn);
        String sql = "SELECT id, action, target, record_id, operator, old_data, new_data, created_at, prev_hash, hash "
                + "FROM audit_log ORDER BY id ASC";
        List<Long> broken = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        String expectedPrev = GENESIS_PREV_HASH;
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                long id = rs.getLong("id");
                Long recVal = rs.getLong("record_id");
                Long recId = rs.wasNull() ? null : recVal;
                String storedPrev = rs.getString("prev_hash");
                String storedHash = rs.getString("hash");
                String createdAt = rs.getString("created_at");
                boolean bad = false;
                if (storedHash == null || storedHash.isBlank()) {
                    problems.add("id=" + id + ": LEGACY_NO_HASH（舊版資料列，無雜湊可驗證）");
                    bad = true;
                } else {
                    if (!expectedPrev.equals(storedPrev)) {
                        problems.add("id=" + id + ": PREV_HASH_MISMATCH（prev_hash=" + storedPrev
                                + "，預期=" + expectedPrev + "）");
                        bad = true;
                    }
                    String recomputed = computeHash(
                            storedPrev == null ? "" : storedPrev,
                            rs.getString("action"), rs.getString("target"), recId,
                            rs.getString("operator"), rs.getString("old_data"),
                            rs.getString("new_data"), createdAt);
                    if (!storedHash.equals(recomputed)) {
                        problems.add("id=" + id + ": HASH_MISMATCH（儲存值與依標準格式重算不符，內容疑似遭竄改）");
                        bad = true;
                    }
                }
                if (bad) {
                    broken.add(id);
                }
                // 下一列預期的 prev_hash：以前一列「儲存的」hash 為準（空白/NULL 視為 GENESIS，
                // 與 log() 取 lastHash 的規則一致）。
                expectedPrev = (storedHash == null || storedHash.isBlank()) ? GENESIS_PREV_HASH : storedHash;
            }
        }
        return new ChainVerification(broken.isEmpty(), List.copyOf(broken), List.copyOf(problems));
    }

    /** 標準字串格式（見類別說明；null 一律視為空字串）。 */
    public static String canonicalString(String prevHash, String action, String target, Long recordId,
                                         String operator, String oldData, String newData, String createdAt) {
        return nullToEmpty(prevHash) + "|"
                + nullToEmpty(action) + "|"
                + nullToEmpty(target) + "|"
                + (recordId == null ? "" : recordId.toString()) + "|"
                + nullToEmpty(operator) + "|"
                + nullToEmpty(oldData) + "|"
                + nullToEmpty(newData) + "|"
                + nullToEmpty(createdAt);
    }

    /** hash = hex(SHA-256(UTF-8(canonicalString(...))))，小寫十六進位。 */
    public static String computeHash(String prevHash, String action, String target, Long recordId,
                                     String operator, String oldData, String newData, String createdAt) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(canonicalString(
                    prevHash, action, target, recordId, operator, oldData, newData, createdAt)
                    .getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 雜湊計算失敗", e);
        }
    }

    /** 最新一筆的 hash；無日誌或最後一筆為舊版列（hash 為 NULL）時回傳 GENESIS。 */
    private String lastHash(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT hash FROM audit_log ORDER BY id DESC LIMIT 1")) {
            if (rs.next()) {
                String h = rs.getString(1);
                if (h != null && !h.isBlank()) {
                    return h;
                }
            }
        }
        return GENESIS_PREV_HASH;
    }

    /**
     * 冪等補欄：舊版資料庫若缺少 prev_hash/hash 欄位，在此補上（與 DbManager
     * 的 v4 遷移相同語意；新鮮資料庫由 schema.sql 直接建出，不會走到 ALTER）。
     */
    public static void ensureHashColumns(Connection conn) throws SQLException {
        java.util.Set<String> cols = new java.util.HashSet<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(audit_log)")) {
            while (rs.next()) {
                cols.add(rs.getString("name").toLowerCase());
            }
        }
        try (Statement st = conn.createStatement()) {
            if (!cols.contains("prev_hash")) {
                st.execute("ALTER TABLE audit_log ADD COLUMN prev_hash TEXT NOT NULL DEFAULT 'GENESIS'");
            }
            if (!cols.contains("hash")) {
                st.execute("ALTER TABLE audit_log ADD COLUMN hash TEXT NOT NULL DEFAULT ''");
            }
        }
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    public List<AuditLog> findAll(int limit) throws SQLException {
        try (Connection conn = DbManager.get()) {
            return findAll(conn, limit);
        }
    }

    public List<AuditLog> findAll(Connection conn, int limit) throws SQLException {
        ensureHashColumns(conn);
        String sql = "SELECT id, action, target, record_id, operator, old_data, new_data, created_at, prev_hash, hash "
                + "FROM audit_log ORDER BY id DESC LIMIT ?";
        List<AuditLog> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, limit <= 0 ? 100 : limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long recVal = rs.getLong("record_id");
                    Long recId = rs.wasNull() ? null : recVal;
                    list.add(new AuditLog(
                            rs.getLong("id"),
                            rs.getString("action"),
                            rs.getString("target"),
                            recId,
                            rs.getString("operator"),
                            rs.getString("old_data"),
                            rs.getString("new_data"),
                            rs.getString("created_at"),
                            rs.getString("prev_hash"),
                            rs.getString("hash")
                    ));
                }
            }
        }
        return list;
    }
}
