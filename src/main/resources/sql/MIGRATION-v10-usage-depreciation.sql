-- ============================================================================
-- MIGRATION-v10-usage-depreciation.sql — 用量型折舊 schema v10（v9 → v10）
-- 適用：aespa1112/JAVA-FINAL，schema_version 9 的既有帳套
-- 執行方式（二擇一）：
--   (1) Java：DbManager.migrateToV10(conn)（與本檔等價、可重複執行）
--   (2) sqlite3 <db> < src/main/resources/sql/MIGRATION-v10-usage-depreciation.sql
-- 注意：
--   * 本檔「只含加法」：fixed_assets 新增預估總量兩欄、新增每月用量歷史表
--     與其不可竄改觸發器；不改既有欄位、不刪資料、不改既有科目代號、
--     不移除任何既有觸發器。
--   * 冪等：新表／索引／觸發器一律 CREATE ... IF NOT EXISTS；兩個
--     ALTER TABLE ADD COLUMN 由 DbManager 的遷移執行器在執行前以
--     PRAGMA table_info 檢查、欄位已存在時跳過（SQLite 的 ALTER TABLE
--     本身不支援 IF NOT EXISTS）。直接以 sqlite3 執行本檔前，請先確認
--     fixed_assets 尚無 estimated_total_units／estimated_total_hours，
--     或改用 DbManager.migrateToV10。
--   * 版本號刻意不由本檔寫入 system_meta：由 DbManager.migrateSchema()
--     在升級交易內統一將 schema_version 寫為 10（失敗即整體回滾）；遷移
--     稽核紀錄（schema_migrations 表＋audit_log）亦由 DbManager 寫入。
--   * 本檔不含 BEGIN/COMMIT：DbManager.migrateSchema() 已將整個 v9→v10
--     升級包覆於交易中；直接以 sqlite3 執行時如需交易請自行包覆。
-- ============================================================================

-- ---- 1. fixed_assets：用量型方法預估總量持久化（v9 僅模型攜帶、不存主檔） ----
-- 生產數量法用 estimated_total_units、工作時間法用 estimated_total_hours；
-- 非用量型或尚未設定時為 NULL，既有資產升級後皆為 NULL（不臆測總量）。
ALTER TABLE fixed_assets ADD COLUMN estimated_total_units INTEGER CHECK (estimated_total_units IS NULL OR estimated_total_units > 0);
ALTER TABLE fixed_assets ADD COLUMN estimated_total_hours INTEGER CHECK (estimated_total_hours IS NULL OR estimated_total_hours > 0);

-- ---- 2. 每月用量歷史（定義與 schema.sql §7c 相同） ----
-- usage_amount／estimated_total 以 TEXT 存 BigDecimal 十進位字串（不用 REAL）；
-- period_year_month 為折舊月份（YYYY-MM）；同一資產同一月份僅一筆。
CREATE TABLE IF NOT EXISTS depreciation_usage_history (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    asset_code TEXT NOT NULL,
    period_year_month TEXT NOT NULL,
    usage_amount TEXT NOT NULL,
    estimated_total TEXT,
    voucher_id INTEGER REFERENCES vouchers(id),
    operator TEXT NOT NULL,
    created_at TEXT NOT NULL,
    UNIQUE(asset_code, period_year_month)
);
CREATE INDEX IF NOT EXISTS idx_dep_usage_asset_period
    ON depreciation_usage_history(asset_code, period_year_month);

-- ---- 3. 用量歷史不可竄改觸發器（僅允許 voucher_id 由 NULL 補連結） ----
CREATE TRIGGER IF NOT EXISTS trg_dep_usage_immutable_update
BEFORE UPDATE ON depreciation_usage_history
WHEN NOT (OLD.voucher_id IS NULL AND NEW.voucher_id IS NOT NULL
  AND NEW.asset_code = OLD.asset_code
  AND NEW.period_year_month = OLD.period_year_month
  AND NEW.usage_amount = OLD.usage_amount
  AND NEW.estimated_total IS OLD.estimated_total
  AND NEW.operator = OLD.operator
  AND NEW.created_at = OLD.created_at)
BEGIN
    SELECT RAISE(ABORT, '折舊用量歷史為唯讀，禁止修改');
END;

CREATE TRIGGER IF NOT EXISTS trg_dep_usage_immutable_delete
BEFORE DELETE ON depreciation_usage_history
BEGIN
    SELECT RAISE(ABORT, '折舊用量歷史為唯讀，禁止刪除');
END;
