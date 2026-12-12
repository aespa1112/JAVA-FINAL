package com.ledger.service;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AuditDao;
import com.ledger.dao.VoucherDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.OperatorRole;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;

/**
 * 期初餘額：以一張標記 [OPENING BALANCE] 的傳票寫入真實分錄。
 * 借方合計必須等於貸方合計（複式）。
 *
 * <p>職責分離流程（雙人覆核，舊版「SYSTEM 直接 POSTED」已廢除）：
 * <ol>
 *   <li>MAKER（記帳員）呼叫 {@link #importOpening(String, List, String)} 建立
 *       DRAFT 期初傳票；同一日期已存在 DRAFT 或 POSTED 期初傳票時拒絕重複匯入。</li>
 *   <li>另一位 CHECKER（會計師）呼叫 {@link #postOpeningBalance(long, String)} 審核過帳；
 *       制單人不得自行過帳（由 {@link VoucherService#post} 的 maker != checker 規則把關）。</li>
 *   <li>期初傳票過帳後與一般 POSTED 傳票相同：不可修改、不可直接作廢，
 *       更正須以紅字沖銷處理。</li>
 * </ol>
 */
public class OpeningBalanceService {

    public record OpeningLine(String accountCode, long debitMinor, long creditMinor, String memo) {}

    private final AuditDao auditDao;
    private final VoucherDao voucherDao;
    private final VoucherCommandService voucherService;

    public OpeningBalanceService() {
        this(new AuditDao(), new VoucherDao(), new VoucherService());
    }

    public OpeningBalanceService(AuditDao auditDao, VoucherDao voucherDao, VoucherCommandService voucherService) {
        this.auditDao = auditDao;
        this.voucherDao = voucherDao;
        this.voucherService = voucherService;
    }

    /**
     * 建立期初餘額草稿（MAKER 專用）。回傳草稿傳票 ID；傳票狀態為 DRAFT，
     * 須再由另一位 CHECKER 以 {@link #postOpeningBalance(long, String)} 過帳才生效。
     * 舊版行為（CHECKER 單人呼叫即以 SYSTEM 身分直接 POSTED）已廢除。
     */
    public long importOpening(String openingDate, List<OpeningLine> lines, String operator) {
        String norm = SessionContext.resolveOperator(operator);
        // 職責分離白名單：僅 MAKER 可建立期初草稿；CHECKER、ADMIN、AUDITOR 一律拒絕。
        SessionContext.requireOperatorRole(norm, OperatorRole.MAKER);
        if (lines == null || lines.isEmpty()) {
            throw new BusinessException("請至少提供一筆期初分錄");
        }
        long dr = 0, cr = 0;
        for (OpeningLine l : lines) {
            if (l.debitMinor() < 0 || l.creditMinor() < 0) {
                throw new BusinessException("金額不可為負");
            }
            if (l.debitMinor() > 0 && l.creditMinor() > 0) {
                throw new BusinessException("同一列不可同時有借貸: " + l.accountCode());
            }
            dr += l.debitMinor();
            cr += l.creditMinor();
        }
        if (dr != cr) {
            throw new BusinessException(String.format("期初借貸不平衡：借 %d 分 / 貸 %d 分", dr, cr));
        }

        try (Connection conn = DbManager.get()) {
            boolean ac = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                // 同一日已存在 DRAFT 或 POSTED 期初傳票即拒絕重複匯入
                //（舊版僅檢查 POSTED；草稿階段重複匯入亦須擋下，否則可繞過重複檢查）。
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT COUNT(*) FROM vouchers WHERE status IN ('DRAFT','POSTED') AND summary LIKE '%[OPENING BALANCE]%' AND voucher_date=?")) {
                    ps.setString(1, openingDate);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next() && rs.getInt(1) > 0) {
                            throw new BusinessException("該日已存在期初餘額傳票，禁止重複匯入");
                        }
                    }
                }

                List<VoucherEntry> entries = new ArrayList<>();
                int lineNo = 1;
                for (OpeningLine l : lines) {
                    long accId = findAccount(conn, l.accountCode());
                    if (accId <= 0) throw new BusinessException("找不到科目: " + l.accountCode());
                    entries.add(new VoucherEntry(lineNo++, accId,
                            l.memo() != null ? l.memo() : "期初", l.debitMinor(), l.creditMinor()));
                }

                // 經 VoucherService 建立 DRAFT：共用期間建立、借貸平衡、
                // 科目可用性（末級／啟用）與 MAKER 角色檢查，狀態保持 DRAFT，不直接過帳。
                Voucher draft = voucherService.createDraft(conn, openingDate,
                        "[OPENING BALANCE] 期初餘額匯入", norm, entries);
                auditDao.log(conn, "OPENING_BALANCE_DRAFT", "vouchers", draft.id(), norm, null, openingDate);
                conn.commit();
                return draft.id();
            } catch (Exception e) {
                conn.rollback();
                if (e instanceof BusinessException be) throw be;
                throw new BusinessException("期初匯入失敗: " + e.getMessage(), e);
            } finally {
                conn.setAutoCommit(ac);
            }
        } catch (SQLException e) {
            throw new BusinessException(e.getMessage(), e);
        }
    }

    /**
     * 審核過帳期初餘額草稿（CHECKER 專用，且不得為制單人）。
     * 僅接受標記 [OPENING BALANCE] 的 DRAFT 傳票；過帳規則（CHECKER 白名單、
     * maker != checker、借貸平衡）由 {@link VoucherService#post} 執行。
     *
     * <p>登帳期限（P1-04）：期初傳票日期逾兩個月期限時，本方法不再以固定
     * 字串理由默默滿足例外；CHECKER 須改用
     * {@link #postOpeningBalance(long, String, String)} 明確提供例外理由，
     * 理由寫入審計紀錄後方可過帳。</p>
     */
    public void postOpeningBalance(long voucherId, String reviewer) {
        postOpeningBalance(voucherId, reviewer, null);
    }

    /**
     * 審核過帳期初餘額草稿，附例外理由（P1-04 登帳期限／P0-02 附件規則）。
     * 期初傳票日期逾兩個月登帳期限時（例如年初建置、年中才審核過帳），
     * CHECKER 須提供例外理由，理由寫入審計紀錄（與
     * {@code VoucherService.post} 例外行為一致）；無理由時逾期期初傳票
     * 將被拒絕，不再以固定理由自動放行。
     */
    public void postOpeningBalance(long voucherId, String reviewer, String exceptionReason) {
        String norm = SessionContext.resolveOperator(reviewer);
        SessionContext.requireOperatorRole(norm, OperatorRole.CHECKER);
        try (Connection conn = DbManager.get()) {
            boolean ac = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                Voucher voucher = voucherDao.findById(conn, voucherId)
                        .orElseThrow(() -> new BusinessException("傳票不存在: ID " + voucherId));
                if (!voucher.summary().contains("[OPENING BALANCE]")) {
                    throw new BusinessException("傳票 " + voucher.voucherNo() + " 非期初餘額傳票，不得以期初流程過帳");
                }
                // 登帳期限例外理由由 CHECKER 明確提供並留審計紀錄；
                // 不再以固定字串「期初餘額匯入」默默滿足例外而無審查（P1-04）。
                voucherService.post(conn, voucherId, norm, exceptionReason);
                auditDao.log(conn, "OPENING_BALANCE_POSTED", "vouchers", voucherId, norm, "DRAFT", "POSTED");
                conn.commit();
            } catch (Exception e) {
                conn.rollback();
                if (e instanceof BusinessException be) throw be;
                throw new BusinessException("期初過帳失敗: " + e.getMessage(), e);
            } finally {
                conn.setAutoCommit(ac);
            }
        } catch (SQLException e) {
            throw new BusinessException(e.getMessage(), e);
        }
    }

    private long findAccount(Connection conn, String code) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM accounts WHERE code=?")) {
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        }
    }
}
