package com.ledger.model;

import com.ledger.exception.BusinessException;

/**
 * 固定資產登記簿一筆資產（fixed_assets 主檔）。
 *
 * <p>金額皆為「分」（minor）；日期皆為 YYYY-MM-DD 字串，與資料庫 TEXT 欄位一致。
 * {@code salvageValueMinor} 為估計殘值（v6，預設 0）：可折舊總額＝成本 − 殘值，
 * 殘值部分永不折舊，帳面價值最低為殘值。
 * 處分／報廢欄位僅於狀態變更時填寫：處分時填 disposalDate／
 * disposalProceedsMinor／disposalVoucherId；報廢時填 retiredDate／
 * disposalVoucherId，disposalProceedsMinor 記 0（無價金）。</p>
 *
 * <p>v9：折舊方法（{@link DepreciationMethod}，資料庫欄位
 * {@code fixed_assets.depreciation_method}，預設 {@code STRAIGHT_LINE} 直線法；
 * 舊資產由遷移補預設值，程式面亦預設）。方法變更歷程見
 * {@code depreciation_method_history}（由
 * {@code FixedAssetService.changeDepreciationMethod} 寫入，僅 CHECKER 可執行；
 * 生效日後的新提列用新方法，之前已提列的不重算）。</p>
 *
 * <p>v10：預計總產量／總工時（{@code estimatedTotalUnits}／
 * {@code estimatedTotalHours}，資料庫欄位 {@code estimated_total_units}／
 * {@code estimated_total_hours}）持久化於主檔——登記資產／變更方法時可設定，
 * 提列時未另傳預計總量即用主檔現行估計；每月實際用量另存
 * {@code depreciation_usage_history}。v9 以前資產升級後兩欄為 {@code null}
 * （不臆測總量），首次提列時由呼叫端提供並寫入主檔。未提供本期用量且
 * 無當月用量歷史時明確報錯，不以直線法代替。</p>
 */
public record FixedAsset(
        Long id,
        String assetCode,
        String name,
        String assetAccountCode,
        long costMinor,
        long salvageValueMinor,
        int usefulLifeMonths,
        String accumulatedDepreciationAccountCode,
        String depreciationExpenseAccountCode,
        String startDate,
        String status, // ACTIVE / DISPOSED / RETIRED
        String disposalDate,
        Long disposalProceedsMinor,
        String retiredDate,
        Long disposalVoucherId,
        String depreciationMethod,
        Long estimatedTotalUnits,
        Long estimatedTotalHours
) {
    /**
     * 折舊方法（v9）。計算公式與適用情境見 {@code docs/depreciation-methods-note.md}：
     * <ul>
     * <li>{@code STRAIGHT_LINE} 直線法（即平均法／平均年限法）——每月 (成本−殘值)÷耐用月數，HALF_UP。</li>
     * <li>{@code DECLINING_BALANCE} 定率遞減法——定率＝1−(殘值÷成本)^(1÷耐用年數)，
     * 每月＝期初帳面價值×定率÷12；末年改按剩餘可折舊額÷剩餘月數提足至殘值。</li>
     * <li>{@code SUM_OF_YEARS_DIGITS} 年數合計法——年折舊＝(成本−殘值)×剩餘年數÷年數合計，
     * 每月＝年折舊÷12，年度切換時重算；末月提足剩餘額。</li>
     * <li>{@code UNITS_OF_PRODUCTION} 生產數量法——每月＝本期產量×(成本−殘值)÷預計總產量。</li>
     * <li>{@code WORKING_HOURS} 工作時間法——每月＝本期工時×(成本−殘值)÷預計總工時。</li>
     * </ul>
     * 所有方法皆受同一上限約束：累計折舊不可超過可折舊總額（成本 − 殘值）。
     */
    public enum DepreciationMethod {
        STRAIGHT_LINE("直線法"),
        DECLINING_BALANCE("定率遞減法"),
        SUM_OF_YEARS_DIGITS("年數合計法"),
        UNITS_OF_PRODUCTION("生產數量法"),
        WORKING_HOURS("工作時間法");

        private final String chineseName;

        DepreciationMethod(String chineseName) {
            this.chineseName = chineseName;
        }

        /** 中文方法名稱（寫入折舊草稿摘要）。 */
        public String chineseName() {
            return chineseName;
        }

        /** 是否為按量法（生產數量法／工作時間法）：提列時必須提供本期產量／工時。 */
        public boolean isUsageBased() {
            return this == UNITS_OF_PRODUCTION || this == WORKING_HOURS;
        }

        /**
         * 解析資料庫／呼叫端傳入的方法代號。{@code null}／空白視為舊資產、
         * 預設直線法；未知代號拋錯（不靜默 fallback，避免方法被誤認）。
         * 「平均法」（平均年限法）即直線法，代號 {@code AVERAGE} 亦接受並對應直線法。
         */
        public static DepreciationMethod fromCode(String code) {
            if (code == null || code.isBlank()) {
                return STRAIGHT_LINE;
            }
            String norm = code.trim().toUpperCase();
            if ("AVERAGE".equals(norm)) {
                return STRAIGHT_LINE;
            }
            for (DepreciationMethod m : values()) {
                if (m.name().equals(norm)) {
                    return m;
                }
            }
            throw new BusinessException("未知的折舊方法代號: " + code.trim()
                    + "（可接受：STRAIGHT_LINE（平均法 AVERAGE）／DECLINING_BALANCE／SUM_OF_YEARS_DIGITS／"
                    + "UNITS_OF_PRODUCTION／WORKING_HOURS）");
        }
    }

    /**
     * 相容舊版 15 參數建構（v9 之前）：折舊方法預設直線法，
     * 預計總產量／總工時為 null（未設定，見類別說明）。
     */
    public FixedAsset(Long id, String assetCode, String name, String assetAccountCode,
                      long costMinor, long salvageValueMinor, int usefulLifeMonths,
                      String accumulatedDepreciationAccountCode,
                      String depreciationExpenseAccountCode, String startDate, String status,
                      String disposalDate, Long disposalProceedsMinor, String retiredDate,
                      Long disposalVoucherId) {
        this(id, assetCode, name, assetAccountCode, costMinor, salvageValueMinor,
                usefulLifeMonths, accumulatedDepreciationAccountCode,
                depreciationExpenseAccountCode, startDate, status, disposalDate,
                disposalProceedsMinor, retiredDate, disposalVoucherId,
                DepreciationMethod.STRAIGHT_LINE.name(), null, null);
    }

    public boolean isActive() {
        return "ACTIVE".equalsIgnoreCase(status);
    }

    public boolean isDisposed() {
        return "DISPOSED".equalsIgnoreCase(status);
    }

    public boolean isRetired() {
        return "RETIRED".equalsIgnoreCase(status);
    }

    /** 本資產的折舊方法（資料庫值為 null／空白時視為舊資產，預設直線法）。 */
    public DepreciationMethod depreciationMethodEnum() {
        return DepreciationMethod.fromCode(depreciationMethod);
    }

    /** 本資產折舊方法的中文名稱（寫入折舊草稿摘要）。 */
    public String depreciationMethodName() {
        return depreciationMethodEnum().chineseName();
    }

    /** 是否為按量法（生產數量法／工作時間法）。 */
    public boolean isUsageBasedMethod() {
        return depreciationMethodEnum().isUsageBased();
    }

    /**
     * 現行方法對應的預估總量（v10 主檔持久化值）：生產數量法回傳
     * {@code estimatedTotalUnits}、工作時間法回傳 {@code estimatedTotalHours}，
     * 非按量法或尚未設定時回傳 {@code null}。
     */
    public Long estimatedTotalForCurrentMethod() {
        return switch (depreciationMethodEnum()) {
            case UNITS_OF_PRODUCTION -> estimatedTotalUnits;
            case WORKING_HOURS -> estimatedTotalHours;
            default -> null;
        };
    }
}
