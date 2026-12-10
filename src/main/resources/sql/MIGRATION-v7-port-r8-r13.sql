-- ============================================================================
-- MIGRATION-v7-port-r8-r13.sql — port r8–r13 鏈：銷毀批次／更正歷程／附件 HMAC
-- 適用：aespa1112/JAVA-FINAL，schema_version 6 的既有帳套
-- 執行方式（二擇一）：
--   (1) sqlite3 <db> < src/main/resources/sql/MIGRATION-v7-port-r8-r13.sql
--   (2) Java：DbManager.migrateToV7(conn)（與本檔等價、可重複執行）
-- 注意：
--   * 本檔「只含加法」：新增更正歷程表、destruction_log 批次／狀態欄位與
--     UNIQUE(data_type, target_ref) 索引、voucher_attachments HMAC／作廢欄位；
--     不改既有欄位、不刪資料、不改既有科目代號。
--   * UNIQUE 索引若因既有重複資料無法建立，請先清理重複核准紀錄再執行；
--     DbManager.migrateToV7 於該情況改為 best-effort（不阻斷升級，程式層
--     pre-check 仍可防護重複核准）。
--   * 版本號刻意不由本檔寫入 system_meta：由 DbManager.migrateSchema()
--     在升級交易內統一將 schema_version 寫為 7（失敗即整體回滾）。
-- ============================================================================

BEGIN TRANSACTION;

-- ---- 1. 年度決算終了日更正歷程（P7） ----
CREATE TABLE IF NOT EXISTS annual_closing_completion_history (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    fiscal_year INTEGER NOT NULL,
    old_completion_date TEXT NOT NULL,
    new_completion_date TEXT NOT NULL,
    reason TEXT NOT NULL,
    corrected_by TEXT NOT NULL,
    corrected_at TEXT NOT NULL DEFAULT (datetime('now','localtime'))
);

-- ---- 2. destruction_log：批次／狀態欄位（P7） ----
-- SQLite ALTER TABLE ADD COLUMN 不支援 IF NOT EXISTS；重複執行本檔前請確認欄位
-- 是否已存在，或改用 DbManager.migrateToV7（會先檢查欄位）。
ALTER TABLE destruction_log ADD COLUMN batch_id TEXT NOT NULL DEFAULT 'LEGACY-BATCH';
ALTER TABLE destruction_log ADD COLUMN record_date TEXT;
ALTER TABLE destruction_log ADD COLUMN closing_completion_date TEXT;
ALTER TABLE destruction_log ADD COLUMN status TEXT NOT NULL DEFAULT 'APPROVED_PENDING_EXECUTION';
CREATE UNIQUE INDEX IF NOT EXISTS idx_destruction_unique_target
    ON destruction_log (data_type, target_ref);

-- ---- 3. voucher_attachments：HMAC／作廢欄位（P5） ----
ALTER TABLE voucher_attachments ADD COLUMN doc_no TEXT;
ALTER TABLE voucher_attachments ADD COLUMN doc_date TEXT;
ALTER TABLE voucher_attachments ADD COLUMN digital_signature TEXT;
ALTER TABLE voucher_attachments ADD COLUMN key_version TEXT NOT NULL DEFAULT 'v1';
ALTER TABLE voucher_attachments ADD COLUMN status TEXT NOT NULL DEFAULT 'ACTIVE';
ALTER TABLE voucher_attachments ADD COLUMN void_reason TEXT;
ALTER TABLE voucher_attachments ADD COLUMN voided_by TEXT;
ALTER TABLE voucher_attachments ADD COLUMN voided_at TEXT;

COMMIT;
