package com.ledger.policy;

/**
 * 年度結帳政策（年結前置規則），不可變數值物件。
 *
 * <p>規則值（與舊版 {@code YearEndValidation} 內硬編碼完全一致，不得任意更動）：
 * 年度結帳前須具備完整 12 個月期間；其中 1–11 月必須已結帳鎖定（CLOSED），
 * 12 月只需存在（結帳流程會在建立年結草稿時短暫解鎖 12 月，草稿建立後隨即
 * 重新鎖定，故不要求事前已結帳）；年度內不得有未過帳草稿傳票（DRAFT），
 * 亦不得有未完成之紅字沖銷（已過帳原傳票尚有 DRAFT 沖銷傳票）。</p>
 *
 * <p>本類別只描述規則本身（月數、狀態字串、純判定），不碰資料庫；
 * 實際 SQL 檢查仍由 {@code YearEndValidation} 負責，並委派本類別取得規則值。</p>
 */
public final class ClosingPolicy {

    /** 年度完整月數：12 個月。 */
    public static final int REQUIRED_MONTHS = 12;
    /** 結帳前須已結帳鎖定的月數：1–11 月（12 月由結帳流程自行處理）。 */
    public static final int MONTHS_REQUIRING_PRIOR_CLOSE = 11;
    /** 已結帳鎖定狀態。 */
    public static final String CLOSED_STATUS = "CLOSED";
    /** 草稿狀態。 */
    public static final String DRAFT_STATUS = "DRAFT";
    /** 已過帳狀態。 */
    public static final String POSTED_STATUS = "POSTED";

    /** 系統現行政策。 */
    public static final ClosingPolicy DEFAULT = new ClosingPolicy(
            REQUIRED_MONTHS, MONTHS_REQUIRING_PRIOR_CLOSE,
            CLOSED_STATUS, DRAFT_STATUS, POSTED_STATUS);

    /** 現行已查證規則的法規版本（regulation_versions 登記為 v1）。 */
    public static final String DEFAULT_REGULATION_VERSION = "v1";

    private final int requiredMonths;
    private final int monthsRequiringPriorClose;
    private final String closedStatus;
    private final String draftStatus;
    private final String postedStatus;
    /** 本政策所依據的法規版本（不可變；預設 "v1"，見 regulation_versions）。 */
    private final String regulationVersion;

    /**
     * 以「年度月數／須事前結帳月數／狀態字串」建立政策（法規版本預設 "v1"）。
     *
     * @param requiredMonths             年度完整月數（須 &gt; 0）
     * @param monthsRequiringPriorClose  結帳前須已結帳的月數（0..requiredMonths - 1；
     *                                   最後一個月由結帳流程自行處理，故不計入）
     */
    public ClosingPolicy(int requiredMonths, int monthsRequiringPriorClose,
                         String closedStatus, String draftStatus, String postedStatus) {
        this(requiredMonths, monthsRequiringPriorClose, closedStatus, draftStatus, postedStatus,
                DEFAULT_REGULATION_VERSION);
    }

    /**
     * 以「年度月數／須事前結帳月數／狀態字串／法規版本」建立政策。
     *
     * @param requiredMonths             年度完整月數（須 &gt; 0）
     * @param monthsRequiringPriorClose  結帳前須已結帳的月數（0..requiredMonths - 1；
     *                                   最後一個月由結帳流程自行處理，故不計入）
     */
    public ClosingPolicy(int requiredMonths, int monthsRequiringPriorClose,
                         String closedStatus, String draftStatus, String postedStatus,
                         String regulationVersion) {
        if (requiredMonths <= 0) {
            throw new IllegalArgumentException("年度完整月數必須大於零");
        }
        if (monthsRequiringPriorClose < 0 || monthsRequiringPriorClose >= requiredMonths) {
            throw new IllegalArgumentException("須事前結帳月數必須介於 0 與年度月數之間");
        }
        if (closedStatus == null || closedStatus.isBlank()
                || draftStatus == null || draftStatus.isBlank()
                || postedStatus == null || postedStatus.isBlank()) {
            throw new IllegalArgumentException("狀態字串不可為空");
        }
        if (regulationVersion == null || regulationVersion.isBlank()) {
            throw new IllegalArgumentException("法規版本不可為空");
        }
        this.requiredMonths = requiredMonths;
        this.monthsRequiringPriorClose = monthsRequiringPriorClose;
        this.closedStatus = closedStatus;
        this.draftStatus = draftStatus;
        this.postedStatus = postedStatus;
        this.regulationVersion = regulationVersion.trim();
    }

    /** 本政策所依據的法規版本（預設 "v1"）。 */
    public String regulationVersion() {
        return regulationVersion;
    }

    /** 年度完整月數（12）。 */
    public int requiredMonths() {
        return requiredMonths;
    }

    /** 結帳前須已結帳鎖定的月數（11，即 1–11 月）。 */
    public int monthsRequiringPriorClose() {
        return monthsRequiringPriorClose;
    }

    /** 已結帳鎖定狀態字串（"CLOSED"）。 */
    public String closedStatus() {
        return closedStatus;
    }

    /** 草稿狀態字串（"DRAFT"）。 */
    public String draftStatus() {
        return draftStatus;
    }

    /** 已過帳狀態字串（"POSTED"）。 */
    public String postedStatus() {
        return postedStatus;
    }

    /**
     * 該月份是否須在年結前已結帳鎖定：1–11 月為 true，12 月為 false
     * （12 月由結帳流程在建立草稿時短暫解鎖、建完隨即重新鎖定）。
     */
    public boolean monthRequiresPriorClose(int month) {
        return month >= 1 && month <= monthsRequiringPriorClose;
    }
}
