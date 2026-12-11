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
 * 另行保管索引 DAO（v9：custody_records／custody_access_log）。
 * 保管編號 custody_no 具 UNIQUE 約束，重複登記由資料庫層擋下。
 */
public class CustodyDao {

    /** 保管紀錄一列。 */
    public record CustodyRecord(long id, Long voucherId, Long attachmentId,
                                String custodian, String storageLocation,
                                String custodyDate, String custodyNo,
                                String notes, String createdAt) {}

    /** 調閱紀錄一列。 */
    public record CustodyAccess(long id, long custodyId, String accessedBy,
                                String accessedAt, String purpose) {}

    public void ensureTables(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS custody_records (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "voucher_id INTEGER REFERENCES vouchers(id), " +
                    "attachment_id INTEGER REFERENCES voucher_attachments(id), " +
                    "custodian TEXT NOT NULL, " +
                    "storage_location TEXT NOT NULL, " +
                    "custody_date TEXT NOT NULL, " +
                    "custody_no TEXT NOT NULL UNIQUE, " +
                    "notes TEXT, " +
                    "created_at TEXT NOT NULL)");
            st.execute("CREATE TABLE IF NOT EXISTS custody_access_log (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "custody_id INTEGER NOT NULL REFERENCES custody_records(id), " +
                    "accessed_by TEXT NOT NULL, " +
                    "accessed_at TEXT NOT NULL, " +
                    "purpose TEXT)");
        }
    }

    public CustodyRecord insert(Connection conn, CustodyRecord rec) throws SQLException {
        ensureTables(conn);
        String sql = "INSERT INTO custody_records " +
                "(voucher_id, attachment_id, custodian, storage_location, custody_date, custody_no, notes, created_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            if (rec.voucherId() != null) {
                ps.setLong(1, rec.voucherId());
            } else {
                ps.setNull(1, Types.INTEGER);
            }
            if (rec.attachmentId() != null) {
                ps.setLong(2, rec.attachmentId());
            } else {
                ps.setNull(2, Types.INTEGER);
            }
            ps.setString(3, rec.custodian());
            ps.setString(4, rec.storageLocation());
            ps.setString(5, rec.custodyDate());
            ps.setString(6, rec.custodyNo());
            ps.setString(7, rec.notes());
            ps.setString(8, rec.createdAt());
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                long id = keys.next() ? keys.getLong(1) : 0;
                return findById(conn, id).orElseThrow();
            }
        }
    }

    public Optional<CustodyRecord> findById(Connection conn, long id) throws SQLException {
        ensureTables(conn);
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, voucher_id, attachment_id, custodian, storage_location, custody_date, custody_no, notes, created_at " +
                "FROM custody_records WHERE id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRecord(rs)) : Optional.empty();
            }
        }
    }

    public Optional<CustodyRecord> findByCustodyNo(Connection conn, String custodyNo) throws SQLException {
        ensureTables(conn);
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, voucher_id, attachment_id, custodian, storage_location, custody_date, custody_no, notes, created_at " +
                "FROM custody_records WHERE custody_no = ?")) {
            ps.setString(1, custodyNo);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRecord(rs)) : Optional.empty();
            }
        }
    }

    public List<CustodyRecord> findByVoucherId(Connection conn, long voucherId) throws SQLException {
        ensureTables(conn);
        List<CustodyRecord> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, voucher_id, attachment_id, custodian, storage_location, custody_date, custody_no, notes, created_at " +
                "FROM custody_records WHERE voucher_id = ? ORDER BY custody_date, id")) {
            ps.setLong(1, voucherId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(mapRecord(rs));
                }
            }
        }
        return list;
    }

    public List<CustodyRecord> findAll(Connection conn) throws SQLException {
        ensureTables(conn);
        List<CustodyRecord> list = new ArrayList<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT id, voucher_id, attachment_id, custodian, storage_location, custody_date, custody_no, notes, created_at " +
                     "FROM custody_records ORDER BY custody_date DESC, id DESC")) {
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

    private CustodyRecord mapRecord(ResultSet rs) throws SQLException {
        long voucherVal = rs.getLong("voucher_id");
        Long voucherId = rs.wasNull() ? null : voucherVal;
        long attachVal = rs.getLong("attachment_id");
        Long attachmentId = rs.wasNull() ? null : attachVal;
        return new CustodyRecord(
                rs.getLong("id"), voucherId, attachmentId,
                rs.getString("custodian"), rs.getString("storage_location"),
                rs.getString("custody_date"), rs.getString("custody_no"),
                rs.getString("notes"), rs.getString("created_at"));
    }
}
