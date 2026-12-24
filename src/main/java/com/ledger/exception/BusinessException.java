package com.ledger.exception;

/**
 * 業務拒絕例外。訊息文字供使用者閱讀；需要程式化判別拒絕原因的呼叫端
 * （例如批次折舊跳過分類）應看 {@link #reasonCode()} 的結構化原因碼，
 * 不得比對訊息措辭——措辭可隨文案調整，原因碼才是穩定契約（Batch I2）。
 * 未標記原因碼的拒絕 {@code reasonCode()} 為 {@code null}，呼叫端須
 * fail-closed（照舊拋出、不自行猜測分類）。
 */
public class BusinessException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * 結構化拒絕原因碼。僅登記需要程式化判別的原因（目前為每月折舊
     * 提列的可跳過拒絕，與批次折舊跳過分類對應）；一般業務拒絕不標記。
     */
    public enum ReasonCode {
        /** 該資產該月份已有已過帳折舊分錄，不得重複提列。 */
        DEPRECIATION_ALREADY_POSTED_THIS_MONTH,
        /** 已提足折舊：已過帳累計已達可折舊總額，不得再提列。 */
        DEPRECIATION_FULLY_DEPRECIATED,
        /** 月折舊額為 0 分，不得建立折舊草稿。 */
        DEPRECIATION_ZERO_MONTHLY_AMOUNT,
        /** 按量法提列未提供本期產量／工時（亦無用量歷史可解析）。 */
        DEPRECIATION_USAGE_NOT_PROVIDED,
        /** 按量法提列未提供預計總產量／總工時（主檔與用量快照亦無）。 */
        DEPRECIATION_ESTIMATED_TOTAL_NOT_PROVIDED
    }

    private final ReasonCode reasonCode;

    public BusinessException(String message) {
        this(message, null, null);
    }

    public BusinessException(String message, Throwable cause) {
        this(message, null, cause);
    }

    /** 帶結構化原因碼的業務拒絕；訊息文字與未標記時相同、照舊呈現給使用者。 */
    public BusinessException(String message, ReasonCode reasonCode) {
        this(message, reasonCode, null);
    }

    public BusinessException(String message, ReasonCode reasonCode, Throwable cause) {
        super(message, cause);
        this.reasonCode = reasonCode;
    }

    /** 結構化拒絕原因碼；未標記者為 {@code null}。 */
    public ReasonCode reasonCode() {
        return reasonCode;
    }
}
