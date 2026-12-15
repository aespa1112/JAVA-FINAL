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
 * 保管編號 custody_no 僅有效列（ACTIVE）唯一，重複登記即報錯。</p>
 *
 * <p>v12（H1）作廢更正：登記錯誤不改寫歷史——原列標記 VOID（理由／
 * 操作者／時間）保留備查，新列 supersedes_id 指向原列，僅 CHECKER
 * 可執行（{@link #correctCustody}）；作廢後可沿用同一保管編號重登。
 * 預設查詢僅回 ACTIVE 列，歷史查詢用 *IncludingVoid／
 * *IncludingDestroyed 版本；已作廢列不可再登記調閱（請用更正後紀錄）。
 * v13（J 批）保存屆滿銷毀後保管列標記 DESTROYED 保留備查（不物理
 * 刪除），已銷毀列不可作廢更正、不可登記調閱。</p>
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
        String normNo = validateCustodyFields(custodian, storageLocation, custodyDate, custodyNo);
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
                        LocalDateTime.now().format(TS_FMT),
                        "ACTIVE", null, null, null, null);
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
     * 作廢更正一筆保管紀錄（v12 H1）：原列標記 VOID 保留備查（作廢理由／
     * 操作者／時間），同交易插入新列（supersedes_id 指向原列），不改寫
     * 歷史。僅 CHECKER 可執行；作廢理由必填；原列已作廢時拒絕。
     *
     * <p>新保管資料（保管人、處所、日期、編號、備註）由呼叫端傳入，
     * 對應傳票／附件沿用原列（更正的是保管索引內容而非對應關係；
     * 對應關係錯誤時應作廢後以 registerCustody 重新登記至正確傳票）。
     * 新編號可沿用原編號（原列作廢後 partial unique 不再擋），但與其他
     * ACTIVE 列重複時拒絕。審計寫入 CUSTODY_VOID_CORRECT 一筆（新列 id，
     * old_data 記原列、new_data 記新列與理由）。</p>
     *
     * @return 更正後的新保管紀錄（ACTIVE）
     */
    public CustodyRecord correctCustody(long custodyId, String voidReason,
                                        String custodian, String storageLocation,
                                        String custodyDate, String custodyNo,
                                        String notes, String operator) {
        String normOp = SessionContext.resolveOperator(operator);
        SessionContext.requireOperatorRole(normOp, OperatorRole.CHECKER);
        if (voidReason == null || voidReason.isBlank()) {
            throw new BusinessException("保管作廢更正理由不可為空");
        }
        String normNo = validateCustodyFields(custodian, storageLocation, custodyDate, custodyNo);
        String now = LocalDateTime.now().format(TS_FMT);
        try (Connection conn = DbManager.get()) {
            boolean originAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                CustodyRecord original = custodyDao.findById(conn, custodyId)
                        .orElseThrow(() -> new BusinessException("找不到保管紀錄 ID: " + custodyId));
                if (!original.isActive()) {
                    throw new BusinessException("保管紀錄 ID " + custodyId + "（編號 "
                            + original.custodyNo() + "）"
                            + (original.isDestroyed() ? "已銷毀，不可作廢更正"
                                    : "已作廢，不可重複作廢更正"));
                }
                // 新編號與其他 ACTIVE 列衝突時拒絕（沿用原編號不在此列，
                // 原列將於同交易作廢；partial unique 為最後防線）。
                var conflict = custodyDao.findByCustodyNo(conn, normNo);
                if (conflict.isPresent() && conflict.get().id() != custodyId) {
                    throw new BusinessException("保管編號已存在，不可重複登記: " + normNo);
                }
                int voided = custodyDao.markVoid(conn, custodyId,
                        voidReason.trim(), normOp, now);
                if (voided != 1) {
                    throw new BusinessException("保管紀錄 ID " + custodyId
                            + " 已作廢，不可重複作廢更正");
                }
                CustodyRecord replacement = new CustodyRecord(0,
                        original.voucherId(), original.attachmentId(),
                        custodian.trim(), storageLocation.trim(), custodyDate.trim(),
                        normNo, notes == null ? null : notes.trim(), now,
                        "ACTIVE", null, null, null, custodyId);
                CustodyRecord created;
                try {
                    created = custodyDao.insert(conn, replacement);
                } catch (SQLException e) {
                    if (e.getMessage() != null && e.getMessage().contains("UNIQUE")) {
                        throw new BusinessException("保管編號已存在，不可重複登記: " + normNo);
                    }
                    throw e;
                }
                auditDao.log(conn, "CUSTODY_VOID_CORRECT", "custody_records", created.id(), normOp,
                        "custodyId=" + custodyId + "; custodyNo=" + original.custodyNo()
                                + "; custodian=" + original.custodian()
                                + "; location=" + original.storageLocation(),
                        "supersedesId=" + custodyId + "; custodyNo=" + normNo
                                + "; custodian=" + custodian.trim()
                                + "; location=" + storageLocation.trim()
                                + "; reason=" + voidReason.trim());
                conn.commit();
                return created;
            } catch (Exception e) {
                conn.rollback();
                if (e instanceof BusinessException be) {
                    throw be;
                }
                throw new BusinessException("保管作廢更正失敗: " + e.getMessage(), e);
            } finally {
                conn.setAutoCommit(originAutoCommit);
            }
        } catch (SQLException e) {
            throw new BusinessException("資料庫操作異常: " + e.getMessage(), e);
        }
    }

    /** 保管欄位必填／格式驗證（登記與作廢更正共用）；回傳正規化保管編號。 */
    private static String validateCustodyFields(String custodian, String storageLocation,
                                                String custodyDate, String custodyNo) {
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
        return custodyNo.trim();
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
                CustodyRecord target = custodyDao.findById(conn, custodyId)
                        .orElseThrow(() -> new BusinessException("找不到保管紀錄 ID: " + custodyId));
                if (!target.isActive()) {
                    throw new BusinessException("保管紀錄 ID " + custodyId + "（編號 "
                            + target.custodyNo() + "）"
                            + (target.isDestroyed() ? "已銷毀，不可登記調閱"
                                    : "已作廢，不可登記調閱，請用更正後紀錄"));
                }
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

    /** 查詢一張傳票的有效保管紀錄（僅 ACTIVE）。 */
    public List<CustodyRecord> listByVoucher(long voucherId) {
        try (Connection conn = DbManager.get()) {
            return custodyDao.findByVoucherId(conn, voucherId);
        } catch (SQLException e) {
            throw new BusinessException("查詢保管紀錄失敗: " + e.getMessage(), e);
        }
    }

    /** 查詢一張傳票的保管紀錄含作廢／銷毀歷史（ACTIVE、VOID、DESTROYED 皆回傳）。 */
    public List<CustodyRecord> listByVoucherIncludingVoid(long voucherId) {
        try (Connection conn = DbManager.get()) {
            return custodyDao.findByVoucherIdIncludingVoid(conn, voucherId);
        } catch (SQLException e) {
            throw new BusinessException("查詢保管紀錄失敗: " + e.getMessage(), e);
        }
    }

    /** 查詢全部有效保管紀錄（僅 ACTIVE，依保管日期倒序）。 */
    public List<CustodyRecord> listAll() {
        try (Connection conn = DbManager.get()) {
            return custodyDao.findAll(conn);
        } catch (SQLException e) {
            throw new BusinessException("查詢保管紀錄失敗: " + e.getMessage(), e);
        }
    }

    /** 查詢全部保管紀錄含作廢／銷毀歷史（ACTIVE、VOID、DESTROYED 皆回傳，依保管日期倒序）。 */
    public List<CustodyRecord> listAllIncludingVoid() {
        try (Connection conn = DbManager.get()) {
            return custodyDao.findAllIncludingVoid(conn);
        } catch (SQLException e) {
            throw new BusinessException("查詢保管紀錄失敗: " + e.getMessage(), e);
        }
    }

    /** 查詢一張傳票的保管紀錄含銷毀歷史（同 listByVoucherIncludingVoid）。 */
    public List<CustodyRecord> listByVoucherIncludingDestroyed(long voucherId) {
        try (Connection conn = DbManager.get()) {
            return custodyDao.findByVoucherIdIncludingDestroyed(conn, voucherId);
        } catch (SQLException e) {
            throw new BusinessException("查詢保管紀錄失敗: " + e.getMessage(), e);
        }
    }

    /** 查詢全部保管紀錄含銷毀歷史（同 listAllIncludingVoid）。 */
    public List<CustodyRecord> listAllIncludingDestroyed() {
        try (Connection conn = DbManager.get()) {
            return custodyDao.findAllIncludingDestroyed(conn);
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
