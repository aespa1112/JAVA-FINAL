package com.ledger.service;

import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import java.sql.Connection;
import java.util.List;

/**
 * 傳票命令面（command side）：建立／修改／過帳／沖銷／刪除／作廢草稿。
 *
 * <p>由 {@link VoucherService} 實作。只依賴傳票命令的服務
 * （{@link TaxService}、{@link AdjustmentService}、
 * {@link OpeningBalanceService}、年結門面與反結帳）改為依賴本介面，
 * 不再直接依賴具體的 {@code VoucherService}，以利替換與測試替身。
 * 查詢面（findById 等）仍留在 {@code VoucherDao}，不在本介面範圍內。</p>
 *
 * <p>含 {@link Connection} 的 overload 供年結等需在同一交易內操作傳票的
 * 流程使用；不含 Connection 的版本自行開啟交易。行為與
 * {@code VoucherService} 完全相同（含職責分離角色檢查與沖銷日期規則）。</p>
 */
public interface VoucherCommandService {

    Voucher createDraft(String voucherDate, String summary, String preparer, List<VoucherEntry> entries);

    Voucher createDraft(String voucherDate, String summary, Long reversedId, String preparer,
                        List<VoucherEntry> entries);

    Voucher createDraft(Connection conn, String voucherDate, String summary, String preparer,
                        List<VoucherEntry> entries);

    Voucher createDraft(Connection conn, String voucherDate, String summary, Long reversedId,
                        String preparer, List<VoucherEntry> entries);

    void post(long voucherId, String reviewer);

    void post(Connection conn, long voucherId, String reviewer);

    /**
     * 例外核准過帳（P1-04 登帳期限、P0-02 附件規則）：傳票日期逾登帳期限或
     * 未達附件規則時，CHECKER 須附理由方可過帳，理由寫入審計紀錄。
     */
    void post(long voucherId, String reviewer, String exceptionReason);

    void post(Connection conn, long voucherId, String reviewer, String exceptionReason);

    Voucher reverse(long originId, String reason, String operator);

    Voucher reverse(long originId, String targetDate, String reason, String operator);

    Voucher reverse(Connection conn, long originId, String reason, String operator);

    Voucher reverse(Connection conn, long originId, String targetDate, String reason, String operator);

    void updateDraft(long voucherId, String voucherDate, String summary, String operator,
                     List<VoucherEntry> entries);

    void deleteDraft(long voucherId, String operator);

    void voidDraft(long voucherId, String reason, String operator);

    void voidDraft(Connection conn, long voucherId, String reason, String operator);
}
