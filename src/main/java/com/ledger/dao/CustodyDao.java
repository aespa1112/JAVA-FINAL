package com.ledger.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 另行保管索引 DAO（v9：custody_records／custody_access_log；
 * v12 H1：作廢更正欄位 status／void_reason／voided_by／voided_at／
 * supersedes_id；v13 J 批：銷毀標記 status DESTROYED 與
 * destroyed_at／destroyed_by／destruction_batch_id，列不物理刪除）。
 *
 * <p>保管編號 custody_no 僅 ACTIVE 列唯一（partial unique index
 * idx_custody_no_active），作廢後可沿用同一編號重登；VOID 列保留備查。
 * 預設查詢（findByCustodyNo／findByVoucherId／findAll）僅回 ACTIVE 列，
 * 含歷史查詢用 *IncludingVoid／*IncludingDestroyed 版本（回 ACTIVE／
 * VOID／DESTROYED 全部）；findById 回傳任何狀態（作廢／銷毀流程與
 * 調閱需查原列狀態）。</p>
 */
public class CustodyDao {

    /** 保管紀錄一列（v12 作廢更正欄位＋v13 銷毀標記；status 為 ACTIVE／VOID／DESTROYED）。 */
    public record CustodyRecord(long id, Long voucherId, Long attachmentId,
                                String custodian, String storageLocation,
                                String custodyDate, String custodyNo,
                                String notes, String createdAt,
                                String status, String voidReason, String voidedBy,
                                String voidedAt, Long supersedesId,
                                String destroyedAt, String destroyedBy,
                                String destructionBatchId) {

        /** 相容 v12 建構（銷毀標記欄位為 null）。 */
        public CustodyRecord(long id, Long voucherId, Long attachmentId,
                             String custodian, String storageLocation,
                             String custodyDate, String custodyNo,
                             String notes, String createdAt,
                             String status, String voidReason, String voidedBy,
                             String voidedAt, Long supersedesId) {
            this(id, voucherId, attachmentId, custodian, storageLocation,
                    custodyDate, custodyNo, notes, createdAt, status,
                    voidReason, voidedBy, voidedAt, supersedesId, null, null, null);
        }

        /** 是否為有效（未作廢、未銷毀）列。 */
        public boolean isActive() {
            return "ACTIVE".equals(status);
        }

        /** 是否已銷毀（J 批標記，列保留備查）。 */
        public boolean isDestroyed() {
            return "DESTROYED".equals(status);
        }
    }

    /** 調閱紀錄一列。 */
    public record CustodyAccess(long id, long custodyId, String accessedBy,
                                String accessedAt, String purpose) {}

    private static final String RECORD_COLUMNS =
            "id, voucher_id, attachment_id, custodian, storage_location, custody_date, "
                    + "custody_no, notes, created_at, status, void_reason, voided_by, "
                    + "voided_at, supersedes_id, destroyed_at, destroyed_by, "
                    + "destruction_batch_id";

    /**
     * 建表（若不存在）：與 schema.sql §7b v13 定義相同，冪等。
     * 既有舊表不因 CREATE TABLE IF NOT EXISTS 而改變結構，由
     * DbManager.migrateToV12／migrateToV13 重建升級；本方法另以
     * safeAddColumn 補齊作廢／銷毀欄位，使未經遷移的舊庫至少可讀寫
     * 新欄位（舊 status CHECK 未含 DESTROYED 時標記銷毀仍須待 v13
     * 遷移重建，正常開庫路徑 migrateSchema 會先完成遷移）。
     */
    public void ensureTables(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS custody_records (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "voucher_id INTEGER REFERENCES vouchers(id), " +
                    "attachment_id INTEGER REFERENCES voucher_attachments(id), " +
                    "custodian TEXT NOT NULL, " +
                    "storage_location TEXT NOT NULL, " +
                    "custody_date TEXT NOT NULL, " +
                    "custody_no TEXT NOT NULL, " +
                    "notes TEXT, " +
                    "created_at TEXT NOT NULL, " +
                    "status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'VOID', 'DESTROYED')), " +
                    "void_reason TEXT, " +
                    "voided_by TEXT, " +
                    "voided_at TEXT, " +
                    "supersedes_id INTEGER REFERENCES custody_records(id), " +
                    "destroyed_at TEXT, " +
                    "destroyed_by TEXT, " +
                    "destruction_batch_id TEXT)");
            st.execute("CREATE TABLE IF NOT EXISTS custody_access_log (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "custody_id INTEGER NOT NULL REFERENCES custody_records(id), " +
                    "accessed_by TEXT NOT NULL, " +
                    "accessed_at TEXT NOT NULL, " +
                    "purpose TEXT)");
        }
        safeAddColumn(conn, "custody_records", "status",
                "TEXT NOT NULL DEFAULT 'ACTIVE'");
        safeAddColumn(conn, "custody_records", "void_reason", "TEXT");
        safeAddColumn(conn, "custody_records", "voided_by", "TEXT");
        safeAddColumn(conn, "custody_records", "voided_at", "TEXT");
        safeAddColumn(conn, "custody_records", "supersedes_id",
                "INTEGER REFERENCES custody_records(id)");
        safeAddColumn(conn, "custody_records", "destroyed_at", "TEXT");
        safeAddColumn(conn, "custody_records", "destroyed_by", "TEXT");
        safeAddColumn(conn, "custody_records", "destruction_batch_id", "TEXT");
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_custody_no_active " +
                    "ON custody_records(custody_no) WHERE status = 'ACTIVE'");
        }
    }

    /** 與 AdjustmentService.safeAddColumn 相同模式：欄位不存在時才 ALTER TABLE 補欄。 */
    private static void safeAddColumn(Connection conn, String table, String column,
                                      String definition) throws SQLException {
        java.util.Set<String> cols = new java.util.HashSet<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                cols.add(rs.getString("name").toLowerCase());
            }
        }
        if (!cols.contains(column.toLowerCase())) {
            try (Statement st = conn.createStatement()) {
                st.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
            } catch (SQLException e) {
                java.util.Set<String> recheck = new java.util.HashSet<>();
                try (Statement st = conn.createStatement();
                     ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
                    while (rs.next()) {
                        recheck.add(rs.getString("name").toLowerCase());
                    }
                }
                if (!recheck.contains(column.toLowerCase())) {
                    throw new SQLException("資料表 [" + table + "] 結構升級失敗，無法新增欄位 ["
                            + column + "]: " + e.getMessage(), e);
                }
            }
        }
    }

    public CustodyRecord insert(Connection conn, CustodyRecord rec) throws SQLException {
        ensureTables(conn);
        String sql = "INSERT INTO custody_records " +
                "(voucher_id, attachment_id, custodian, storage_location, custody_date, custody_no, "
                + "notes, created_at, status, void_reason, voided_by, voided_at, supersedes_id, "
                + "destroyed_at, destroyed_by, destruction_batch_id) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            setNullableLong(ps, 1, rec.voucherId());
            setNullableLong(ps, 2, rec.attachmentId());
            ps.setString(3, rec.custodian());
            ps.setString(4, rec.storageLocation());
            ps.setString(5, rec.custodyDate());
            ps.setString(6, rec.custodyNo());
            ps.setString(7, rec.notes());
            ps.setString(8, rec.createdAt());
            ps.setString(9, rec.status() == null ? "ACTIVE" : rec.status());
            ps.setString(10, rec.voidReason());
            ps.setString(11, rec.voidedBy());
            ps.setString(12, rec.voidedAt());
            setNullableLong(ps, 13, rec.supersedesId());
            ps.setString(14, rec.destroyedAt());
            ps.setString(15, rec.destroyedBy());
            ps.setString(16, rec.destructionBatchId());
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                long id = keys.next() ? keys.getLong(1) : 0;
                return findById(conn, id).orElseThrow();
            }
        }
    }

    /**
     * 將一列 ACTIVE 保管紀錄標記作廢（status ACTIVE → VOID，填作廢理由／
     * 操作者／時間；呼叫端負責交易）。回傳受影響列數：原列不存在或已
     * 作廢時為 0，呼叫端據此拒絕重複作廢。
     */
    public int markVoid(Connection conn, long id, String voidReason,
                        String voidedBy, String voidedAt) throws SQLException {
        ensureTables(conn);
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE custody_records SET status = 'VOID', void_reason = ?, "
                        + "voided_by = ?, voided_at = ? WHERE id = ? AND status = 'ACTIVE'")) {
            ps.setString(1, voidReason);
            ps.setString(2, voidedBy);
            ps.setString(3, voidedAt);
            ps.setLong(4, id);
            return ps.executeUpdate();
        }
    }

    /**
     * 將一列 ACTIVE 保管紀錄標記銷毀（J 批：status ACTIVE → DESTROYED，
     * 填銷毀時間／執行人／批次；列保留備查，呼叫端負責交易）。
     * 回傳受影響列數：原列不存在或非 ACTIVE 時為 0。
     */
    public int markDestroyed(Connection conn, long id, String destroyedAt,
                             String destroyedBy, String batchId) throws SQLException {
        ensureTables(conn);
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE custody_records SET status = 'DESTROYED', destroyed_at = ?, "
                        + "destroyed_by = ?, destruction_batch_id = ? "
                        + "WHERE id = ? AND status = 'ACTIVE'")) {
            ps.setString(1, destroyedAt);
            ps.setString(2, destroyedBy);
            ps.setString(3, batchId);
            ps.setLong(4, id);
            return ps.executeUpdate();
        }
    }

    /** 依 id 查詢（任何狀態皆回傳，作廢／銷毀流程與調閱需查原列狀態）。 */
    public Optional<CustodyRecord> findById(Connection conn, long id) throws SQLException {
        ensureTables(conn);
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT " + RECORD_COLUMNS + " FROM custody_records WHERE id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRecord(rs)) : Optional.empty();
            }
        }
    }

    /** 依保管編號查詢有效列（僅 ACTIVE；作廢列不回傳）。 */
    public Optional<CustodyRecord> findByCustodyNo(Connection conn, String custodyNo) throws SQLException {
        ensureTables(conn);
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT " + RECORD_COLUMNS + " FROM custody_records "
                        + "WHERE custody_no = ? AND status = 'ACTIVE'")) {
            ps.setString(1, custodyNo);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRecord(rs)) : Optional.empty();
            }
        }
    }

    /** 一張傳票的有效保管紀錄（僅 ACTIVE）。 */
    public List<CustodyRecord> findByVoucherId(Connection conn, long voucherId) throws SQLException {
        return findByVoucherId(conn, voucherId, false);
    }

    /** 一張傳票的保管紀錄含作廢／銷毀歷史（ACTIVE、VOID、DESTROYED 皆回傳）。 */
    public List<CustodyRecord> findByVoucherIdIncludingVoid(Connection conn, long voucherId)
            throws SQLException {
        return findByVoucherId(conn, voucherId, true);
    }

    /** 同 {@link #findByVoucherIdIncludingVoid}（v13 命名，含銷毀歷史）。 */
    public List<CustodyRecord> findByVoucherIdIncludingDestroyed(Connection conn, long voucherId)
            throws SQLException {
        return findByVoucherId(conn, voucherId, true);
    }

    private List<CustodyRecord> findByVoucherId(Connection conn, long voucherId,
                                                boolean includingVoid) throws SQLException {
        ensureTables(conn);
        List<CustodyRecord> list = new ArrayList<>();
        String sql = "SELECT " + RECORD_COLUMNS + " FROM custody_records WHERE voucher_id = ?"
                + (includingVoid ? "" : " AND status = 'ACTIVE'")
                + " ORDER BY custody_date, id";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, voucherId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(mapRecord(rs));
                }
            }
        }
        return list;
    }

    /** 全部有效保管紀錄（僅 ACTIVE，依保管日期倒序）。 */
    public List<CustodyRecord> findAll(Connection conn) throws SQLException {
        return findAll(conn, false);
    }

    /** 全部保管紀錄含作廢／銷毀歷史（ACTIVE、VOID、DESTROYED 皆回傳，依保管日期倒序）。 */
    public List<CustodyRecord> findAllIncludingVoid(Connection conn) throws SQLException {
        return findAll(conn, true);
    }

    /** 同 {@link #findAllIncludingVoid}（v13 命名，含銷毀歷史）。 */
    public List<CustodyRecord> findAllIncludingDestroyed(Connection conn) throws SQLException {
        return findAll(conn, true);
    }

    private List<CustodyRecord> findAll(Connection conn, boolean includingVoid) throws SQLException {
        ensureTables(conn);
        List<CustodyRecord> list = new ArrayList<>();
        String sql = "SELECT " + RECORD_COLUMNS + " FROM custody_records"
                + (includingVoid ? "" : " WHERE status = 'ACTIVE'")
                + " ORDER BY custody_date DESC, id DESC";
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                list.add(mapRecord(rs));
            }
        }
        return list;
    }

    public CustodyAccess insertAccess(Connection conn, CustodyAccess access) throws SQLException {
        ensureTables(conn);
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO custody_access_log (custody_id, accessed_by, accessed_at, purpose) VALUES (?, ?, ?, ?)",
                Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, access.custodyId());
            ps.setString(2, access.accessedBy());
            ps.setString(3, access.accessedAt());
            ps.setString(4, access.purpose());
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                long id = keys.next() ? keys.getLong(1) : 0;
                return new CustodyAccess(id, access.custodyId(), access.accessedBy(),
                        access.accessedAt(), access.purpose());
            }
        }
    }

    public List<CustodyAccess> findAccessByCustodyId(Connection conn, long custodyId) throws SQLException {
        ensureTables(conn);
        List<CustodyAccess> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, custody_id, accessed_by, accessed_at, purpose FROM custody_access_log " +
                "WHERE custody_id = ? ORDER BY accessed_at DESC, id DESC")) {
            ps.setLong(1, custodyId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(new CustodyAccess(
                            rs.getLong("id"), rs.getLong("custody_id"),
                            rs.getString("accessed_by"), rs.getString("accessed_at"),
                            rs.getString("purpose")));
                }
            }
        }
        return list;
    }

    private static void setNullableLong(PreparedStatement ps, int index, Long value)
            throws SQLException {
        if (value != null) {
            ps.setLong(index, value);
        } else {
            ps.setNull(index, Types.INTEGER);
        }
    }

    private CustodyRecord mapRecord(ResultSet rs) throws SQLException {
        long voucherVal = rs.getLong("voucher_id");
        Long voucherId = rs.wasNull() ? null : voucherVal;
        long attachVal = rs.getLong("attachment_id");
        Long attachmentId = rs.wasNull() ? null : attachVal;
        long supersedesVal = rs.getLong("supersedes_id");
        Long supersedesId = rs.wasNull() ? null : supersedesVal;
        return new CustodyRecord(
                rs.getLong("id"), voucherId, attachmentId,
                rs.getString("custodian"), rs.getString("storage_location"),
                rs.getString("custody_date"), rs.getString("custody_no"),
                rs.getString("notes"), rs.getString("created_at"),
                rs.getString("status"), rs.getString("void_reason"),
                rs.getString("voided_by"), rs.getString("voided_at"),
                supersedesId, rs.getString("destroyed_at"),
                rs.getString("destroyed_by"), rs.getString("destruction_batch_id"));
    }
}
