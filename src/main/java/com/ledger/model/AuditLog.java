package com.ledger.model;

/**
 * 審計日誌一列。{@code prevHash}/{@code hash} 為 schema v4 雜湊鏈欄位；
 * 舊版資料列兩者皆為 null（無法驗證，見 AuditDao 說明）。
 */
public record AuditLog(
        Long id,
        String action,
        String target,
        Long recordId,
        String operator,
        String oldData,
        String newData,
        String createdAt,
        String prevHash,
        String hash
) {
    /** 相容舊版 8 欄位建構（雜湊欄位為 null）。 */
    public AuditLog(Long id, String action, String target, Long recordId, String operator,
                    String oldData, String newData, String createdAt) {
        this(id, action, target, recordId, operator, oldData, newData, createdAt, null, null);
    }
}
