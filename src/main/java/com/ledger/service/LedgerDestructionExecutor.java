package com.ledger.service;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;

import com.ledger.exception.BusinessException;

/**
 * 帳冊銷毀執行輔助（Batch AY，優化建議第 9 項）：自
 * DestructionExecutionService 拆出靜態 SQL／列對映輔助，
 * 行為不變，公開 API 仍在 DestructionExecutionService。
 */
final class LedgerDestructionExecutor {

    private LedgerDestructionExecutor() {
    }

    static String triggerSql(Connection conn, String trigger) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT sql FROM sqlite_master WHERE type = 'trigger' AND name = ?")) {
            ps.setString(1, trigger);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    static int executeUpdate(Connection conn, String sql, String... params)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setString(i + 1, params[i]);
            }
            return ps.executeUpdate();
        }
    }

    static void assertForeignKeyCheck(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA foreign_key_check")) {
            if (rs.next()) {
                throw new BusinessException("帳冊銷毀後 foreign_key_check 違規：table="
                        + rs.getString(1) + " rowid=" + rs.getString(2)
                        + " parent=" + rs.getString(3) + "，整筆回滾");
            }
        }
    }

    /** 帳冊銷毀同步 destruction_log（data_type=BOOK，retention_years=10）。 */

    static DestructionExecutionService.DestructionBatch mapBatch(ResultSet rs) throws SQLException {
        return new DestructionExecutionService.DestructionBatch(rs.getString("id"), rs.getString("batch_type"),
                rs.getInt("fiscal_year"),
                rs.getString("reason"), rs.getString("requested_by"),
                rs.getString("requested_at"), rs.getString("status"),
                rs.getString("approved_by"), rs.getString("approved_at"),
                rs.getString("executed_by"), rs.getString("executed_at"),
                rs.getString("backup_path"), rs.getString("backup_sha256"));
    }

    static DestructionExecutionService.DestructionItem mapItem(ResultSet rs) throws SQLException {
        long attachVal = rs.getLong("attachment_id");
        Long attachmentId = rs.wasNull() ? null : attachVal;
        long custodyVal = rs.getLong("custody_id");
        Long custodyId = rs.wasNull() ? null : custodyVal;
        long voucherVal = rs.getLong("voucher_id");
        Long voucherId = rs.wasNull() ? null : voucherVal;
        long signatureVal = rs.getLong("signature_id");
        Long signatureId = rs.wasNull() ? null : signatureVal;
        int signatureVersionVal = rs.getInt("signature_version");
        Integer signatureVersion = rs.wasNull() ? null : signatureVersionVal;
        return new DestructionExecutionService.DestructionItem(rs.getLong("id"), rs.getString("batch_id"),
                rs.getString("item_key"), rs.getString("item_type"),
                attachmentId, custodyId, voucherId, rs.getString("voucher_date"),
                rs.getString("custody_no"), rs.getString("file_name"),
                rs.getString("stored_path"), rs.getString("sha256_hex"),
                rs.getString("status"), rs.getString("error_message"),
                rs.getString("destroyed_at"), signatureId,
                rs.getString("signature_username"), signatureVersion);
    }

    static void setNullableLong(PreparedStatement ps, int index, Long value)
            throws SQLException {
        if (value != null) {
            ps.setLong(index, value);
        } else {
            ps.setNull(index, Types.INTEGER);
        }
    }

    static boolean tableExists(Connection conn, String table) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    static boolean columnExists(Connection conn, String table, String column)
            throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                if (column.equalsIgnoreCase(rs.getString("name"))) {
                    return true;
                }
            }
        }
        return false;
    }

    static int countQuery(Connection conn, String sql, String... params)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setString(i + 1, params[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }
}
