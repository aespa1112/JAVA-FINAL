package com.ledger.policy;

import java.time.LocalDate;
import java.util.Map;

/**
 * 保存年限政策（商業會計法第 38 條），不可變數值物件。
 *
 * <p>法源值（與舊版 {@code RetentionPolicyService} 內硬編碼／種子資料完全一致，
 * 不得任意更動）：會計憑證保存 5 年，會計帳簿、財務報表與審計日誌保存 10 年；
 * 保存年限自「年度決算程序辦理終了之日」起算，本系統以會計年度終了日
 * （該年 12 月 31 日）為起算日；屆滿日為起算日＋保存年數，須嚴格晚於屆滿日
 * 才合格（例如 2025 年度憑證：2030-12-31 不合格，2031-01-01 合格）。</p>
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

    private final Map<String, Integer> yearsByType;

    /** 以「資料類型 → 保存年數」建立政策；傳入 map 會被防禦性複製為不可變。 */
    public RetentionPolicy(Map<String, Integer> yearsByType) {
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
        this.yearsByType = Map.copyOf(yearsByType);
    }

    /** 該資料類型的法定保存年數；未知類型拋錯（fail-closed，不預設 5 年）。 */
    public int retentionYears(String dataType) {
        Integer years = yearsByType.get(dataType);
        if (years == null) {
            throw new IllegalArgumentException("未知資料類型，無法判定保存年限: " + dataType);
        }
        return years;
    }

    /** 會計年度終了日：該年 12 月 31 日（保存年限起算日，商業會計法第 38 條）。 */
    public static LocalDate fiscalYearEnd(int fiscalYear) {
        return LocalDate.of(fiscalYear, 12, 31);
    }

    /** 屆滿日（fiscalYearEnd + 保存年數）；asOf 須嚴格晚於此日才合格。 */
    public LocalDate expiryDate(String dataType, int fiscalYear) {
        return fiscalYearEnd(fiscalYear).plusYears(retentionYears(dataType));
    }

    /**
     * 是否屆滿保存年限（純時間判斷，不含未了結檢查）。
     * 合格條件：{@code asOf} 嚴格晚於 {@code expiryDate(dataType, fiscalYear)}。
     */
    public boolean isEligible(String dataType, int fiscalYear, LocalDate asOf) {
        if (asOf == null) {
            throw new IllegalArgumentException("asOf 不可為空");
        }
        return asOf.isAfter(expiryDate(dataType, fiscalYear));
    }
}
