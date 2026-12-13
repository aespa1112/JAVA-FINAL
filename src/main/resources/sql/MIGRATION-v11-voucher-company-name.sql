-- ============================================================================
-- MIGRATION-v11-voucher-company-name.sql — 公司名稱逐張快照 schema v11（v10 → v11）
-- 適用：aespa1112/JAVA-FINAL，schema_version 10 的既有帳套
-- 執行方式（二擇一）：
--   (1) Java：DbManager.migrateToV11(conn)（與本檔等價、可重複執行）
--   (2) sqlite3 <db> < src/main/resources/sql/MIGRATION-v11-voucher-company-name.sql
-- 注意：
--   * 本檔「只含加法」：vouchers 新增 company_name 欄位並回填舊傳票；
--     不改既有欄位定義、不刪資料、不改既有科目代號。
--   * 回填規則：舊傳票 company_name 以目前 system_meta.company_name 回填
--     （已核准設計）；system_meta 未設定或為空白時不回填、維持 NULL，
--     不發明公司名稱。新傳票由 VoucherService 建立時快照寫入。
--   * 已過帳傳票受 trg_voucher_no_update 全面保護（任何 UPDATE 皆拒絕），
--     回填已過帳傳票必須暫時移除該觸發器；本檔在同一交易內移除、回填、
--     以與 schema.sql 逐字相同的定義重建，交易失敗整體回滾、觸發器不遺失。
--     遷移完成後觸發器保護範圍不變（company_name 快照同受保護）。
--   * 冪等：ALTER TABLE ADD COLUMN 由 DbManager 遷移執行器在執行前以
--     PRAGMA table_info 檢查、欄位已存在時跳過（SQLite 的 ALTER TABLE
--     本身不支援 IF NOT EXISTS）。直接以 sqlite3 執行本檔前，請先確認
--     vouchers 尚無 company_name，或改用 DbManager.migrateToV11。
--     回填僅處理 company_name IS NULL 的傳票，重複執行不改寫已有快照。
--   * 版本號刻意不由本檔寫入 system_meta：由 DbManager.migrateSchema()
--     在升級交易內統一將 schema_version 寫為 11（失敗即整體回滾）；遷移
--     稽核紀錄（schema_migrations 表＋audit_log）亦由 DbManager 寫入。
--   * 本檔不含 BEGIN/COMMIT：DbManager.migrateSchema() 已將整個 v10→v11
--     升級包覆於交易中；直接以 sqlite3 執行時請自行包覆交易，確保
--     觸發器移除／重建與回填原子完成。
-- ============================================================================

-- ---- 1. vouchers：公司名稱快照欄位 ----
ALTER TABLE vouchers ADD COLUMN company_name TEXT;

-- ---- 2. 回填舊傳票（暫時移除已過帳唯讀觸發器，同一交易內重建） ----
DROP TRIGGER IF EXISTS trg_voucher_no_update;

UPDATE vouchers
SET company_name = (SELECT TRIM(meta_value) FROM system_meta WHERE meta_key = 'company_name')
WHERE company_name IS NULL
  AND EXISTS (SELECT 1 FROM system_meta
              WHERE meta_key = 'company_name' AND TRIM(meta_value) <> '');

-- 與 schema.sql §7 (2) 逐字相同的定義重建（保護範圍不變）
CREATE TRIGGER IF NOT EXISTS trg_voucher_no_update
BEFORE UPDATE ON vouchers
WHEN OLD.status = 'POSTED'
BEGIN
    SELECT RAISE(ABORT, '已過帳憑證完全唯讀，嚴禁修改任何欄位，請使用紅字沖銷');
END;
