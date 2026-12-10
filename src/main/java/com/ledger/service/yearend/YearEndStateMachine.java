package com.ledger.service.yearend;

import com.ledger.dao.AuditDao;
import com.ledger.exception.BusinessException;
import com.ledger.service.YearEndClosingService.YearEndClosingRecord;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 年結狀態機：結帳紀錄的狀態轉換與持久化、復原意圖紀錄、啟動時崩潰復原。
 *
 * <p>所有方法皆接收一個已開啟的 {@link Connection}，只執行 SQL，不管理交易
 *（不呼叫 {@code setAutoCommit / commit / rollback}）；交易邊界由門面
 * {@code YearEndClosingService} 擁有。
 */
public class YearEndStateMachine {

    private static final String RECORD_COLUMNS =
            "id, fiscal_year, closing_sequence, closing_version, voucher_id, reverse_voucher_id, "
            + "status, idempotency_key, created_by, reviewed_by, created_at, reviewed_at, closed_at, "
            + "fail_reason, reopen_initiated_by, reopen_initiated_at, reopen_reviewed_by, reopen_reviewed_at, reopen_reason";

    private final AuditDao auditDao;

    public YearEndStateMachine(AuditDao auditDao) {
        this.auditDao = auditDao;
    }

    public static boolean isRetryable(String status) {
        if (status == null) return true;
        return "FAILED".equalsIgnoreCase(status)
                || "PENDING_DRAFT".equalsIgnoreCase(status)
                || "REOPEN_DRAFT".equalsIgnoreCase(status)
                || "REOPEN_PENDING".equalsIgnoreCase(status);
    }

    public boolean isRetryable(Connection conn, int year) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT status FROM year_end_closings WHERE fiscal_year=? ORDER BY closing_sequence DESC, id DESC LIMIT 1")) {
            ps.setInt(1, year);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return true;
                return isRetryable(rs.getString("status"));
            }
        }
    }

    public void assertNoActiveClosing(Connection conn, int year) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, status, closing_sequence FROM year_end_closings "
                + "WHERE fiscal_year=? AND status IN ('PENDING_DRAFT','DRAFT','POSTED','REOPEN_PENDING','REOPEN_DRAFT') "
                + "ORDER BY closing_sequence DESC, id DESC LIMIT 1")) {
            ps.setInt(1, year);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String st = rs.getString("status");
                    if ("POSTED".equals(st)) {
                        throw new BusinessException(year + " 年度已存在結帳紀錄（已完成結帳），禁止重複結帳");
                    } else if ("DRAFT".equals(st)) {
                        throw new BusinessException(year + " 年度已有結帳草稿待審核，請審核結帳或取消重試");
                    } else {
                        throw new BusinessException(year + " 年度已有進行中之結帳/反結流程（狀態: " + st + "），請先完成或重試");
                    }
                }
            }
        }
    }

    public int getNextClosingSequence(Connection conn, int year) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COALESCE(MAX(closing_sequence), 0) + 1 FROM year_end_closings WHERE fiscal_year = ?")) {
            ps.setInt(1, year);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 1;
            }
        }
    }

    /** 寫入一筆 DRAFT 結帳紀錄（呼叫端須在同一交易內先建立結帳傳票）。 */
    public void insertDraftClosing(Connection conn, int year, int nextSeq, long voucherId,
                                   String idempotencyKey, String createdBy) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO year_end_closings (fiscal_year, closing_sequence, closing_version, voucher_id, status, idempotency_key, created_by, created_at) "
                + "VALUES (?, ?, ?, ?, 'DRAFT', ?, ?, datetime('now','localtime'))")) {
            ps.setInt(1, year);
            ps.setInt(2, nextSeq);
            ps.setInt(3, nextSeq);
            ps.setLong(4, voucherId);
            ps.setString(5, idempotencyKey);
            ps.setString(6, createdBy);
            ps.executeUpdate();
        }
    }

    /** 找最新一筆 DRAFT 結帳紀錄；無則回傳 null。 */
    public YearEndClosingRecord findDraftClosing(Connection conn, int year) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT " + RECORD_COLUMNS + " FROM year_end_closings WHERE fiscal_year=? AND status='DRAFT' "
                + "ORDER BY closing_sequence DESC, id DESC LIMIT 1")) {
            ps.setInt(1, year);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? mapRecord(rs) : null;
            }
        }
    }

    /** 找最新一筆 REOPEN_DRAFT 結帳紀錄；無則回傳 null。 */
    public YearEndClosingRecord findReopenDraft(Connection conn, int year) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT " + RECORD_COLUMNS + " FROM year_end_closings WHERE fiscal_year=? AND status='REOPEN_DRAFT' "
                + "ORDER BY closing_sequence DESC, id DESC LIMIT 1")) {
            ps.setInt(1, year);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? mapRecord(rs) : null;
            }
        }
    }

    /** 最新一筆結帳紀錄的狀態；無紀錄則回傳 null。 */
    public String findLatestStatus(Connection conn, int year) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT status FROM year_end_closings WHERE fiscal_year=? ORDER BY closing_sequence DESC, id DESC LIMIT 1")) {
            ps.setInt(1, year);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    /** 最新一筆結帳紀錄；無則回傳 null。 */
    public YearEndClosingRecord findLatestClosing(Connection conn, int year) throws SQLException {
        return getLatestClosing(conn, year);
    }

    /** 該年度之後是否存在已結帳（POSTED）的年度。 */
    public boolean hasLaterPostedYear(Connection conn, int year) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT fiscal_year FROM year_end_closings WHERE fiscal_year > ? AND status='POSTED' LIMIT 1")) {
            ps.setInt(1, year);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** DRAFT → POSTED（須恰好更新 1 筆，否則視為狀態競爭失敗）。 */
    public void markPosted(Connection conn, long closingId, String reviewer) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE year_end_closings SET status='POSTED', reviewed_by=?, "
                + "reviewed_at=datetime('now','localtime'), closed_at=datetime('now','localtime') "
                + "WHERE id=? AND status='DRAFT'")) {
            ps.setString(1, reviewer);
            ps.setLong(2, closingId);
            if (ps.executeUpdate() != 1) {
                throw new BusinessException("結帳狀態更新為 POSTED 失敗");
            }
        }
    }

    /** POSTED/REOPEN_PENDING/REOPEN_DRAFT → REOPEN_DRAFT（須恰好更新 1 筆）。 */
    public void markReopenDraft(Connection conn, long closingId, long revVoucherId,
                                String initiator, String reason) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE year_end_closings SET status='REOPEN_DRAFT', reverse_voucher_id=?, reopen_initiated_by=?, "
                + "reopen_initiated_at=datetime('now','localtime'), reopen_reason=? WHERE id=? AND status IN ('POSTED','REOPEN_PENDING','REOPEN_DRAFT')")) {
            ps.setLong(1, revVoucherId);
            ps.setString(2, initiator);
            ps.setString(3, reason);
            ps.setLong(4, closingId);
            if (ps.executeUpdate() != 1) {
                throw new BusinessException("反結狀態更新為 REOPEN_DRAFT 失敗");
            }
        }
    }

    /** REOPEN_DRAFT → REVERSED（須恰好更新 1 筆）。 */
    public void markReversed(Connection conn, long closingId, String reviewer) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE year_end_closings SET status='REVERSED', reopen_reviewed_by=?, "
                + "reopen_reviewed_at=datetime('now','localtime') WHERE id=? AND status='REOPEN_DRAFT'")) {
            ps.setString(1, reviewer);
            ps.setLong(2, closingId);
            if (ps.executeUpdate() != 1) {
                throw new BusinessException("反結狀態更新為 REVERSED 失敗");
            }
        }
    }

    /** 將該年度全部期間鎖定為 CLOSED。 */
    public void closeAllPeriods(Connection conn, int year) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE fiscal_periods SET status='CLOSED' WHERE year=?")) {
            ps.setInt(1, year);
            ps.executeUpdate();
        }
    }

    /** 將該年度全部期間解鎖為 OPEN。 */
    public void openAllPeriods(Connection conn, int year) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE fiscal_periods SET status='OPEN' WHERE year=?")) {
            ps.setInt(1, year);
            ps.executeUpdate();
        }
    }

    public List<YearEndClosingRecord> getClosingHistory(Connection conn, int year) throws SQLException {
        List<YearEndClosingRecord> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT " + RECORD_COLUMNS + " FROM year_end_closings WHERE fiscal_year=? ORDER BY closing_sequence ASC, id ASC")) {
            ps.setInt(1, year);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(mapRecord(rs));
                }
            }
        }
        return list;
    }

    public YearEndClosingRecord getLatestClosing(Connection conn, int year) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT " + RECORD_COLUMNS + " FROM year_end_closings WHERE fiscal_year=? ORDER BY closing_sequence DESC, id DESC LIMIT 1")) {
            ps.setInt(1, year);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? mapRecord(rs) : null;
            }
        }
    }

    public YearEndClosingRecord mapRecord(ResultSet rs) throws SQLException {
        long vId = rs.getLong("voucher_id");
        Long voucherId = rs.wasNull() ? null : vId;
        long rvId = rs.getLong("reverse_voucher_id");
        Long reverseVoucherId = rs.wasNull() ? null : rvId;
        return new YearEndClosingRecord(
                rs.getLong("id"),
                rs.getInt("fiscal_year"),
                rs.getInt("closing_sequence"),
                rs.getInt("closing_version"),
                voucherId,
                reverseVoucherId,
                rs.getString("status"),
                rs.getString("idempotency_key"),
                rs.getString("created_by"),
                rs.getString("reviewed_by"),
                rs.getString("created_at"),
                rs.getString("reviewed_at"),
                rs.getString("closed_at"),
                rs.getString("fail_reason"),
                rs.getString("reopen_initiated_by"),
                rs.getString("reopen_initiated_at"),
                rs.getString("reopen_reviewed_by"),
                rs.getString("reopen_reviewed_at"),
                rs.getString("reopen_reason")
        );
    }

    public void recordRecoveryIntent(Connection conn, String operationId, int year, int month,
                                     String originalStatus, String actionType) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO closing_recovery (operation_id, fiscal_year, month, original_status, action_type, recovery_status, created_at) "
                + "VALUES (?, ?, ?, ?, ?, 'IN_PROGRESS', datetime('now','localtime'))")) {
            ps.setString(1, operationId);
            ps.setInt(2, year);
            ps.setInt(3, month);
            ps.setString(4, originalStatus);
            ps.setString(5, actionType);
            ps.executeUpdate();
        }
    }

    public void recordRecoveryIntent(Connection conn, int year, int month,
                                     String originalStatus, String actionType) throws SQLException {
        String opId = "REC-" + year + "-" + UUID.randomUUID().toString().substring(0, 8);
        recordRecoveryIntent(conn, opId, year, month, originalStatus, actionType);
    }

    public void completeRecoveryIntent(Connection conn, String operationId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE closing_recovery SET recovery_status='COMPLETED', recovered_at=datetime('now','localtime') "
                + "WHERE operation_id=? AND recovery_status='IN_PROGRESS'")) {
            ps.setString(1, operationId);
            ps.executeUpdate();
        }
    }

    public void completeRecoveryIntent(Connection conn, int year, int month) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE closing_recovery SET recovery_status='COMPLETED', recovered_at=datetime('now','localtime') "
                + "WHERE fiscal_year=? AND month=? AND recovery_status='IN_PROGRESS'")) {
            ps.setInt(1, year);
            ps.setInt(2, month);
            ps.executeUpdate();
        }
    }

    /**
     * 依據持久化復原意圖（closing_recovery IN_PROGRESS）復原未完成的結帳：
     * 已完成年結者只標記 COMPLETED；未完成年結者把月份恢復為原狀態並標記 RECOVERED。
     * 不管理交易；呼叫端負責 commit/rollback。
     *
     * @return 恢復的期間筆數
     */
    public int recoverUnfinishedClosing(Connection conn) throws SQLException {
        int repaired = 0;
        // 依據明確的持久化操作識別紀錄 (closing_recovery) 進行受控復原，移除僅依月份狀態推定崩潰的猜測式邏輯
        String sql = "SELECT id, operation_id, fiscal_year, month, original_status, action_type "
                     + "FROM closing_recovery WHERE recovery_status = 'IN_PROGRESS' ORDER BY id ASC";
        List<RecoveryItem> inProgressList = new ArrayList<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                inProgressList.add(new RecoveryItem(
                        rs.getLong("id"),
                        rs.getString("operation_id"),
                        rs.getInt("fiscal_year"),
                        rs.getInt("month"),
                        rs.getString("original_status"),
                        rs.getString("action_type")
                ));
            }
        }

        for (RecoveryItem item : inProgressList) {
            // 已完成年結不得被復原程式解除鎖定
            boolean yearCompleted = false;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT 1 FROM year_end_closings WHERE fiscal_year=? AND status='POSTED'")) {
                ps.setInt(1, item.year);
                try (ResultSet rs = ps.executeQuery()) {
                    yearCompleted = rs.next();
                }
            }

            if (yearCompleted) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE closing_recovery SET recovery_status='COMPLETED', recovered_at=datetime('now','localtime') WHERE id=?")) {
                    ps.setLong(1, item.id);
                    ps.executeUpdate();
                }
            } else {
                // 只能復原確定屬於未完成年結的操作
                if ("YEAR_END_DRAFT".equals(item.actionType) || "YEAR_END_CLOSE".equals(item.actionType)) {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "UPDATE fiscal_periods SET status=? WHERE year=? AND month=?")) {
                        ps.setString(1, item.originalStatus);
                        ps.setInt(2, item.year);
                        ps.setInt(3, item.month);
                        repaired += ps.executeUpdate();
                    }

                    try (PreparedStatement ps = conn.prepareStatement(
                            "UPDATE closing_recovery SET recovery_status='RECOVERED', recovered_at=datetime('now','localtime') WHERE id=?")) {
                        ps.setLong(1, item.id);
                        ps.executeUpdate();
                    }

                    auditDao.log(conn, "STARTUP_RECOVERY", "fiscal_periods", (long) item.year, "SYSTEM",
                            "OPEN", "Restored month " + item.month + " to " + item.originalStatus + " for unfinished op " + item.operationId);
                }
            }
        }
        return repaired;
    }

    private record RecoveryItem(long id, String operationId, int year, int month,
                                String originalStatus, String actionType) {}
}
