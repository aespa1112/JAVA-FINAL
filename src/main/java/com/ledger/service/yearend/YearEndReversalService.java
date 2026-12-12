package com.ledger.service.yearend;

import com.ledger.dao.AuditDao;
import com.ledger.dao.VoucherDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.Voucher;
import com.ledger.service.VoucherCommandService;
import com.ledger.service.YearEndClosingService;
import com.ledger.service.YearEndClosingService.YearEndClosingRecord;
import java.sql.Connection;
import java.sql.SQLException;

/**
 * 年度反結帳：發起反結（建立紅字沖銷草稿）與確認反結（審核過帳沖銷傳票）。
 *
 * <p>所有方法皆接收一個已開啟的 {@link Connection}，只在門面開啟的交易內
 * 執行 SQL 與傳票操作，不管理交易（不呼叫
 * {@code setAutoCommit / commit / rollback}）；交易邊界由門面
 * {@code YearEndClosingService} 擁有，故障注入失敗時由門面 rollback。
 *
 * <p>沖銷仍透過 {@link VoucherCommandService#reverse(Connection, long, String, String, String)}，
 * 預設以原傳票日期建立沖銷傳票（本類別不更動該行為）。
 */
public class YearEndReversalService {

    private final VoucherCommandService voucherService;
    private final VoucherDao voucherDao;
    private final AuditDao auditDao;
    private final YearEndStateMachine stateMachine;
    private final YearEndValidation validation;
    private final ClosingEntryGenerator entryGenerator;

    public YearEndReversalService(VoucherCommandService voucherService, VoucherDao voucherDao, AuditDao auditDao,
                                  YearEndStateMachine stateMachine, YearEndValidation validation,
                                  ClosingEntryGenerator entryGenerator) {
        this.voucherService = voucherService;
        this.voucherDao = voucherDao;
        this.auditDao = auditDao;
        this.stateMachine = stateMachine;
        this.validation = validation;
        this.entryGenerator = entryGenerator;
    }

    /**
     * 發起反結（須在門面開啟的交易內呼叫）。
     * {@code normOp} 為已解析之發起人（CHECKER），{@code reason} 為已驗證非空的原因。
     *
     * @return 反結沖銷草稿傳票 ID（若已存在 REOPEN_DRAFT，回傳既有沖銷傳票 ID）
     */
    public long initiateReopenYear(Connection conn, int year, String normOp, String reason) throws SQLException {
        YearEndClosingRecord latest = stateMachine.findLatestClosing(conn, year);
        if (latest == null) throw new BusinessException(year + " 年度未結帳");
        String st = latest.status();

        if ("REOPEN_DRAFT".equals(st)) {
            Long existingRevId = latest.reverseVoucherId();
            if (existingRevId != null && existingRevId > 0) {
                return existingRevId;
            }
        }

        if ("REVERSED".equals(st) || "REOPENED".equals(st)) {
            throw new BusinessException(year + " 年度反結帳已完成，無需重複執行");
        }

        if (!"POSTED".equals(st) && !"REOPEN_PENDING".equals(st)) {
            throw new BusinessException("結帳狀態非 POSTED，無法反結，當前: " + st);
        }
        long closingId = latest.id();
        long voucherId = latest.voucherId() == null ? 0L : latest.voucherId();
        int closingSeq = latest.closingSequence();

        if (stateMachine.hasLaterPostedYear(conn, year)) {
            throw new BusinessException("後續年度已結帳，請先反結後續年度");
        }

        String yearEnd = String.format("%04d-12-31", year);
        boolean month12OriginallyClosed = validation.isMonth12Closed(conn, year);

        if (month12OriginallyClosed) {
            validation.setMonth12Status(conn, year, "OPEN");
        }

        Voucher revDraft = voucherService.reverse(conn, voucherId, yearEnd, "年度反結帳: " + reason.trim(), normOp);
        entryGenerator.tagVoucherAsYearEndReverse(conn, revDraft.id(), year);

        if (YearEndClosingService.simulateFailureAfterReopenDraftCreate) {
            throw new RuntimeException("測試注入：反結傳票建立後，狀態更新失敗");
        }

        stateMachine.markReopenDraft(conn, closingId, revDraft.id(), normOp, reason.trim());

        if (month12OriginallyClosed) {
            validation.setMonth12Status(conn, year, "CLOSED");
        }

        auditDao.log(conn, "YEAR_END_REOPEN_INITIATED", "year_end_closings", (long) year, normOp,
                "POSTED", "REOPEN_DRAFT; revVoucher=" + revDraft.id() + "; seq=" + closingSeq + "; reason=" + reason.trim());

        return revDraft.id();
    }

    /**
     * 確認反結（須在門面開啟的交易內呼叫）。
     * {@code normRev} 為已解析之審核人（CHECKER）。
     * {@code exceptionReason} 為登帳期限例外理由（P1-04）：沖銷傳票日期為
     * 該年度 12 月 31 日，確認反結延遲至次年逾兩個月時，CHECKER 須附理由
     * 方可過帳，理由由 {@code VoucherService.post} 寫入審計紀錄。
     *
     * @return 已過帳之反結沖銷傳票 ID
     */
    public long confirmReopenYear(Connection conn, int year, String normRev, String exceptionReason) throws SQLException {
        YearEndClosingRecord draft = stateMachine.findReopenDraft(conn, year);
        if (draft == null) {
            String latestStatus = stateMachine.findLatestStatus(conn, year);
            if (latestStatus != null) {
                if ("REVERSED".equals(latestStatus) || "REOPENED".equals(latestStatus)) {
                    throw new BusinessException(year + " 年度反結帳已完成，無需重複執行");
                }
                throw new BusinessException("年度反結帳尚未建立反結草稿，當前狀態: " + latestStatus);
            }
            throw new BusinessException(year + " 年度未結帳");
        }
        long closingId = draft.id();
        long revVoucherId = draft.reverseVoucherId() == null ? 0L : draft.reverseVoucherId();
        String initiator = draft.reopenInitiatedBy();
        int closingSeq = draft.closingSequence();

        if (initiator != null && initiator.equalsIgnoreCase(normRev)) {
            throw new BusinessException(String.format(
                    "職責分離原則：反結發起人（%s）不得自行審核結帳反結沖銷傳票，必須由第二位會計師審核！", initiator));
        }

        Voucher rv = voucherDao.findById(conn, revVoucherId)
                .orElseThrow(() -> new BusinessException("沖銷傳票不存在 ID " + revVoucherId));

        if (!rv.isPosted()) {
            voucherService.post(conn, revVoucherId, normRev, exceptionReason);
        }

        Voucher checked = voucherDao.findById(conn, revVoucherId)
                .orElseThrow(() -> new BusinessException("沖銷傳票不存在 ID " + revVoucherId));
        if (!checked.isPosted()) {
            throw new BusinessException("沖銷傳票尚未過帳，不得將年度標記為 REVERSED");
        }

        if (YearEndClosingService.simulateFailureAfterReopenVoucherPost) {
            throw new RuntimeException("測試注入：反結傳票過帳後，年度狀態更新失敗");
        }

        stateMachine.markReversed(conn, closingId, normRev);
        stateMachine.openAllPeriods(conn, year);

        auditDao.log(conn, "YEAR_END_REOPEN_COMPLETED", "year_end_closings", (long) year, normRev,
                "REOPEN_DRAFT", "REVERSED; revVoucher=" + revVoucherId + "; seq=" + closingSeq);

        return revVoucherId;
    }
}
