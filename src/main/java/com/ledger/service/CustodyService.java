package com.ledger.service;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AuditDao;
import com.ledger.dao.CustodyDao;
import com.ledger.dao.CustodyDao.CustodyAccess;
import com.ledger.dao.CustodyDao.CustodyRecord;
import com.ledger.exception.BusinessException;
import com.ledger.model.OperatorRole;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 另行保管索引（商業會計處理準則第 7 條：原始憑證未能隨傳票裝訂時，
 * 應另行保管並編製索引備查）。
 *
 * <p>登記保管：保管人、保管處所、日期、編號、對應傳票／附件；
 * 調閱登記：調閱人、時間、事由寫入 custody_access_log。
 * 保管編號 custody_no 全庫唯一，重複登記即報錯。</p>
 */
public class CustodyService {

    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final CustodyDao custodyDao;
    private final AuditDao auditDao;

    public CustodyService() {
        this(new CustodyDao(), new AuditDao());
    }

    public CustodyService(CustodyDao custodyDao, AuditDao auditDao) {
        this.custodyDao = custodyDao;
        this.auditDao = auditDao;
    }

    /**
     * 登記一筆另行保管。至少須對應一張傳票或一個附件；
     * 保管人、保管處所、保管日期、保管編號皆必填；編號重複即報錯。
     * 僅 MAKER／CHECKER（會計作業人員）可登記；ADMIN 與 AUDITOR 拒絕。
     */
    public CustodyRecord registerCustody(Long voucherId, Long attachmentId,
                                         String custodian, String storageLocation,
                                         String custodyDate, String custodyNo,
                                         String notes, String operator) {
        String normOp = SessionContext.resolveOperator(operator);
        SessionContext.requireOperatorRole(normOp, OperatorRole.MAKER, OperatorRole.CHECKER);
        if (voucherId == null && attachmentId == null) {
            throw new BusinessException("另行保管須對應一張傳票或一個附件");
        }
        if (custodian == null || custodian.isBlank()) {
            throw new BusinessException("保管人不可為空");
        }
        if (storageLocation == null || storageLocation.isBlank()) {
            throw new BusinessException("保管處所不可為空");
        }
        if (custodyDate == null || custodyDate.isBlank()) {
            throw new BusinessException("保管日期不可為空");
        }
        try {
            LocalDate.parse(custodyDate.trim());
        } catch (Exception e) {
            throw new BusinessException("保管日期格式無效（需為 YYYY-MM-DD）: " + custodyDate);
        }
        if (custodyNo == null || custodyNo.isBlank()) {
            throw new BusinessException("保管編號不可為空");
        }
        String normNo = custodyNo.trim();
        try (Connection conn = DbManager.get()) {
            boolean originAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                if (custodyDao.findByCustodyNo(conn, normNo).isPresent()) {
                    throw new BusinessException("保管編號已存在，不可重複登記: " + normNo);
                }
                CustodyRecord rec = new CustodyRecord(0, voucherId, attachmentId,
                        custodian.trim(), storageLocation.trim(), custodyDate.trim(),
                        normNo, notes == null ? null : notes.trim(),
                        LocalDateTime.now().format(TS_FMT));
                CustodyRecord created;
                try {
                    created = custodyDao.insert(conn, rec);
                } catch (SQLException e) {
                    if (e.getMessage() != null && e.getMessage().contains("UNIQUE")) {
                        throw new BusinessException("保管編號已存在，不可重複登記: " + normNo);
                    }
                    throw e;
                }
                auditDao.log(conn, "CUSTODY_REGISTER", "custody_records", created.id(), normOp,
                        null, "custodyNo=" + normNo + "; voucherId=" + voucherId
                                + "; attachmentId=" + attachmentId
                                + "; custodian=" + custodian.trim()
                                + "; location=" + storageLocation.trim());
                conn.commit();
                return created;
            } catch (Exception e) {
                conn.rollback();
                if (e instanceof BusinessException be) {
                    throw be;
                }
                throw new BusinessException("登記另行保管失敗: " + e.getMessage(), e);
            } finally {
                conn.setAutoCommit(originAutoCommit);
            }
        } catch (SQLException e) {
            throw new BusinessException("資料庫操作異常: " + e.getMessage(), e);
        }
    }

    /**
     * 調閱登記：調閱人、調閱時間（系統時間）、事由寫入 custody_access_log。
     * 調閱為查核行為，MAKER／CHECKER／AUDITOR 皆可登記；ADMIN 拒絕。
     */
    public CustodyAccess recordAccess(long custodyId, String accessedBy, String purpose, String operator) {
        String normOp = SessionContext.resolveOperator(operator);
        SessionContext.requireOperatorRole(normOp, OperatorRole.MAKER, OperatorRole.CHECKER, OperatorRole.AUDITOR);
        if (accessedBy == null || accessedBy.isBlank()) {
            throw new BusinessException("調閱人不可為空");
        }
        if (purpose == null || purpose.isBlank()) {
            throw new BusinessException("調閱事由不可為空");
        }
        try (Connection conn = DbManager.get()) {
            boolean originAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                custodyDao.findById(conn, custodyId)
                        .orElseThrow(() -> new BusinessException("找不到保管紀錄 ID: " + custodyId));
                CustodyAccess access = new CustodyAccess(0, custodyId, accessedBy.trim(),
                        LocalDateTime.now().format(TS_FMT), purpose.trim());
                CustodyAccess created = custodyDao.insertAccess(conn, access);
                auditDao.log(conn, "CUSTODY_ACCESS", "custody_access_log", created.id(), normOp,
                        null, "custodyId=" + custodyId + "; accessedBy=" + accessedBy.trim()
                                + "; purpose=" + purpose.trim());
                conn.commit();
                return created;
            } catch (Exception e) {
                conn.rollback();
                if (e instanceof BusinessException be) {
                    throw be;
                }
                throw new BusinessException("調閱登記失敗: " + e.getMessage(), e);
            } finally {
                conn.setAutoCommit(originAutoCommit);
            }
        } catch (SQLException e) {
            throw new BusinessException("資料庫操作異常: " + e.getMessage(), e);
        }
    }

    /** 查詢一張傳票的全部保管紀錄。 */
    public List<CustodyRecord> listByVoucher(long voucherId) {
        try (Connection conn = DbManager.get()) {
            return custodyDao.findByVoucherId(conn, voucherId);
        } catch (SQLException e) {
            throw new BusinessException("查詢保管紀錄失敗: " + e.getMessage(), e);
        }
    }

    /** 查詢全部保管紀錄（依保管日期倒序）。 */
    public List<CustodyRecord> listAll() {
        try (Connection conn = DbManager.get()) {
            return custodyDao.findAll(conn);
        } catch (SQLException e) {
            throw new BusinessException("查詢保管紀錄失敗: " + e.getMessage(), e);
        }
    }

    /** 查詢一筆保管紀錄的調閱歷程。 */
    public List<CustodyAccess> listAccess(long custodyId) {
        try (Connection conn = DbManager.get()) {
            return custodyDao.findAccessByCustodyId(conn, custodyId);
        } catch (SQLException e) {
            throw new BusinessException("查詢調閱紀錄失敗: " + e.getMessage(), e);
        }
    }
}
