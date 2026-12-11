package com.ledger.policy;

import java.time.LocalDate;
import java.util.Map;

/**
 * 保存年限政策（商業會計法第 38 條），不可變數值物件。
 *
 * <p>法源值（與舊版 {@code RetentionPolicyService} 內硬編碼／種子資料完全一致，
 * 不得任意更動）：會計憑證保存 5 年，會計帳簿、財務報表與審計日誌保存 10 年；
 * 保存年限自「年度決算程序辦理終了之日」起算（商業會計法第 38 條原文），
 * 即公司組織通常為股東常會承認財務報表之日；本系統以次年 6 月 30 日
 * （股東常會召開期限）為預設決算終了日，實務上可由使用者依實際承認日
 * 另行設定（見 {@code RetentionPolicyService#setClosingCompletionDate}）。
 * 屆滿日為起算日＋保存年數，須嚴格晚於屆滿日才合格（例如 2025 年度憑證、
 * 決算終了日 2026-06-30：2031-06-30 不合格，2031-07-01 合格）。</p>
 *
 * <p><b>P0-05 預設值政策（2026-12-11）</b>：次年 6 月 30 日預設值僅為顯示／試算用
 * fallback，保留不刪除，但不得在銷毀閘門上實質等同實際完成日。銷毀核准若以此
 * 預設值起算，須依方案 (b) 明確標示「以預設日起算」並寫入審計紀錄
 * （{@code RetentionPolicyService.DESTROY_APPROVED_WITH_DEFAULT_DATE}，見
 * {@code RetentionPolicyService} 類別說明與 docs/retention-gate-note.md）；
 * 正確做法是儘速登記實際決算完成日。本類別只做純計算，標示責任在服務層。</p>
 *
 * <p>注意：本系統會計年度為歷年制（1 月 1 日至 12 月 31 日）。商業會計法第 6 條
 * 雖允許經核准採用非歷年制會計年度，但本系統期間模型（fiscal_periods 以
 * 歷年月份為單位、年結以歷年為單位）未支援非歷年制；此為已知限制，見 README
 * 與作業手冊，非歷年制帳套請勿以本系統記帳。</p>
 *
 * <p>本類別只做純計算，不碰資料庫、不依賴任何服務；資料庫判定（未了結檢查、
 * 銷毀核准流程）仍由 {@code RetentionPolicyService} 負責，並委派本類別計算
 * 年數與日期。</p>
 */
public final class RetentionPolicy {

    /** 會計憑證保存年數：5 年（商業會計法第 38 條）。 */
    public static final int VOUCHER_YEARS = 5;
    /** 會計帳簿保存年數：10 年（商業會計法第 38 條）。 */
    public static final int BOOK_YEARS = 10;
    /** 財務報表保存年數：10 年（商業會計法第 38 條）。 */
    public static final int REPORT_YEARS = 10;
    /** 審計日誌保存年數：10 年（本系統內控要求，比照帳簿）。 */
    public static final int AUDIT_LOG_YEARS = 10;

    /** 系統現行政策：與 retention_policy 種子資料完全一致。 */
    public static final RetentionPolicy DEFAULT = new RetentionPolicy(Map.of(
            "VOUCHER", VOUCHER_YEARS,
            "BOOK", BOOK_YEARS,
            "REPORT", REPORT_YEARS,
            "AUDIT_LOG", AUDIT_LOG_YEARS));

    /** 現行已查證規則的法規版本（regulation_versions 登記為 v1）。 */
    public static final String DEFAULT_REGULATION_VERSION = "v1";

    private final Map<String, Integer> yearsByType;
    /** 本政策所依據的法規版本（不可變；預設 "v1"，見 regulation_versions）。 */
    private final String regulationVersion;

    /** 以「資料類型 → 保存年數」建立政策；傳入 map 會被防禦性複製為不可變（法規版本預設 "v1"）。 */
    public RetentionPolicy(Map<String, Integer> yearsByType) {
        this(yearsByType, DEFAULT_REGULATION_VERSION);
    }

    /** 以「資料類型 → 保存年數」與法規版本建立政策；傳入 map 會被防禦性複製為不可變。 */
    public RetentionPolicy(Map<String, Integer> yearsByType, String regulationVersion) {
        if (yearsByType == null || yearsByType.isEmpty()) {
            throw new IllegalArgumentException("保存年限政策不可為空");
        }
        for (Map.Entry<String, Integer> e : yearsByType.entrySet()) {
            if (e.getKey() == null || e.getKey().isBlank()) {
                throw new IllegalArgumentException("資料類型不可為空");
            }
            if (e.getValue() == null || e.getValue() <= 0) {
                throw new IllegalArgumentException("保存年數必須大於零: " + e.getKey());
            }
        }
        if (regulationVersion == null || regulationVersion.isBlank()) {
            throw new IllegalArgumentException("法規版本不可為空");
        }
        this.yearsByType = Map.copyOf(yearsByType);
        this.regulationVersion = regulationVersion.trim();
    }

    /** 本政策所依據的法規版本（預設 "v1"）。 */
    public String regulationVersion() {
        return regulationVersion;
    }

    /** 該資料類型的法定保存年數；未知類型拋錯（fail-closed，不預設 5 年）。 */
    public int retentionYears(String dataType) {
        Integer years = yearsByType.get(dataType);
        if (years == null) {
            throw new IllegalArgumentException("未知資料類型，無法判定保存年限: " + dataType);
        }
        return years;
    }

    /** 會計年度終了日：該年 12 月 31 日（會計年度終了，非保存年限起算日）。 */
    public static LocalDate fiscalYearEnd(int fiscalYear) {
        return LocalDate.of(fiscalYear, 12, 31);
    }

    /**
     * 預設決算程序終了日：次年 6 月 30 日（商業會計法第 38 條「年度決算程序
     * 辦理終了之日」；公司組織股東常會承認財務報表之期限為次年 6 月 30 日前）。
     * 實際承認日較早或較晚時，應由使用者依實際日期另行設定。
     *
     * <p>P0-05：本預設值僅為顯示／試算用 fallback；銷毀核准以此起算時，
     * 服務層必須以 {@code DESTROY_APPROVED_WITH_DEFAULT_DATE} 明確標示，
     * 不得將其視為實際完成日。</p>
     */
    public static LocalDate closingCompletionDateDefault(int fiscalYear) {
        return LocalDate.of(fiscalYear + 1, 6, 30);
    }

    /** 屆滿日（決算終了日＋保存年數）；asOf 須嚴格晚於此日才合格。 */
    public LocalDate expiryDate(String dataType, int fiscalYear, LocalDate closingCompletedDate) {
        if (closingCompletedDate == null) {
            throw new IllegalArgumentException("決算程序終了日不可為空");
        }
        return closingCompletedDate.plusYears(retentionYears(dataType));
    }

    /** 屆滿日（以預設決算終了日次年 6 月 30 日起算）；asOf 須嚴格晚於此日才合格。 */
    public LocalDate expiryDate(String dataType, int fiscalYear) {
        return expiryDate(dataType, fiscalYear, closingCompletionDateDefault(fiscalYear));
    }

    /**
     * 是否屆滿保存年限（純時間判斷，不含未了結檢查）。
     * 合格條件：{@code asOf} 嚴格晚於 {@code expiryDate(dataType, fiscalYear, closingCompletedDate)}。
     */
    public boolean isEligible(String dataType, int fiscalYear, LocalDate closingCompletedDate, LocalDate asOf) {
        if (asOf == null) {
            throw new IllegalArgumentException("asOf 不可為空");
        }
        return asOf.isAfter(expiryDate(dataType, fiscalYear, closingCompletedDate));
    }

    /**
     * 是否屆滿保存年限（純時間判斷，不含未了結檢查；以預設決算終了日起算）。
     * 合格條件：{@code asOf} 嚴格晚於 {@code expiryDate(dataType, fiscalYear)}。
     */
    public boolean isEligible(String dataType, int fiscalYear, LocalDate asOf) {
        if (asOf == null) {
            throw new IllegalArgumentException("asOf 不可為空");
        }
        return asOf.isAfter(expiryDate(dataType, fiscalYear));
    }
}
