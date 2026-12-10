package com.ledger.model;

/**
 * 固定資產登記簿一筆資產（fixed_assets 主檔）。
 *
 * <p>金額皆為「分」（minor）；日期皆為 YYYY-MM-DD 字串，與資料庫 TEXT 欄位一致。
 * {@code salvageValueMinor} 為估計殘值（v6，預設 0）：可折舊總額＝成本 − 殘值，
 * 殘值部分永不折舊，帳面價值最低為殘值。
 * 處分／報廢欄位僅於狀態變更時填寫：處分時填 disposalDate／
 * disposalProceedsMinor／disposalVoucherId；報廢時填 retiredDate／
 * disposalVoucherId，disposalProceedsMinor 記 0（無價金）。</p>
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
        Long disposalVoucherId
) {
    public boolean isActive() {
        return "ACTIVE".equalsIgnoreCase(status);
    }

    public boolean isDisposed() {
        return "DISPOSED".equalsIgnoreCase(status);
    }

    public boolean isRetired() {
        return "RETIRED".equalsIgnoreCase(status);
    }
}
