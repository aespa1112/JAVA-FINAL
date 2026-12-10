-- ============================================================================
-- MIGRATION-v6-optimization.sql — 五項優化（Step 1–5）
-- 適用：aespa1112/JAVA-FINAL，schema_version 5 的既有帳套
-- 執行方式（二擇一）：
--   (1) sqlite3 <db> < src/main/resources/sql/MIGRATION-v6-optimization.sql
--   (2) Java：DbManager.migrateToV6(conn)（與本檔等價、可重複執行）
-- 注意：
--   * 本檔「只含加法」：新增 7201／7202 營業外損益科目、fixed_assets 殘值欄位、
--     retention_closing 決算終了日表、三個期間一致性觸發器；不改既有欄位、
--     不刪資料、不改既有科目代號。
--   * fixed_assets 以「更名 → 建新表 → 複製 → 刪舊表」重建為 v6 定義（含殘值
--     CHECK 約束；既有資產殘值預設 0，與舊版全額攤提完全一致）。
--     本檔假設 fixed_assets 表已存在且為 v5 定義；重複執行請改用
--     DbManager.migrateToV6（執行前以 PRAGMA table_info 檢查是否已升級）。
--   * 版本號刻意不由本檔寫入 system_meta：由 DbManager.migrateSchema()
--     在升級交易內統一將 schema_version 寫為 6（失敗即整體回滾）。
--   * 營業外科目代號依經濟部「商業會計項目表」（104 年 12 月）：
--     720 處分不動產、廠房及設備損益 → 7201 利益、7202 損失。
-- ============================================================================

BEGIN TRANSACTION;

-- ---- 1. 營業外損益科目 7201／7202（INSERT OR IGNORE，可重複執行） ----
INSERT OR IGNORE INTO accounts (code, name, type, normal_side, is_leaf, enabled, classification) VALUES
('7201', '處分不動產、廠房及設備利益', 'REVENUE', 'CREDIT', 1, 1, NULL),
('7202', '處分不動產、廠房及設備損失', 'EXPENSE', 'DEBIT', 1, 1, NULL);

-- ---- 2. fixed_assets：重建為 v6 定義（含 salvage_value_minor 殘值欄位） ----
ALTER TABLE fixed_assets RENAME TO fixed_assets_v5;

CREATE TABLE fixed_assets (
    id                                  INTEGER PRIMARY KEY AUTOINCREMENT,
    asset_code                          TEXT    NOT NULL UNIQUE,
    name                                TEXT    NOT NULL,
    asset_account_code                  TEXT    NOT NULL,
    cost_minor                          INTEGER NOT NULL CHECK (cost_minor > 0),
    useful_life_months                  INTEGER NOT NULL CHECK (useful_life_months > 0),
    salvage_value_minor                INTEGER NOT NULL DEFAULT 0
                                        CHECK (salvage_value_minor >= 0 AND salvage_value_minor < cost_minor),
    accumulated_depreciation_account_code TEXT  NOT NULL,
    depreciation_expense_account_code   TEXT    NOT NULL,
    start_date                          TEXT    NOT NULL,
    status                              TEXT    NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','DISPOSED','RETIRED')),
    disposal_date                       TEXT,
    disposal_proceeds_minor             INTEGER,
    retired_date                        TEXT,
    disposal_voucher_id                 INTEGER REFERENCES vouchers(id)
);

INSERT INTO fixed_assets (
    id, asset_code, name, asset_account_code, cost_minor, useful_life_months,
    salvage_value_minor,
    accumulated_depreciation_account_code, depreciation_expense_account_code,
    start_date, status, disposal_date, disposal_proceeds_minor, retired_date,
    disposal_voucher_id
) SELECT
    id, asset_code, name, asset_account_code, cost_minor, useful_life_months,
    0,
    accumulated_depreciation_account_code, depreciation_expense_account_code,
    start_date, status, disposal_date, disposal_proceeds_minor, retired_date,
    disposal_voucher_id
FROM fixed_assets_v5;

DROP TABLE fixed_assets_v5;

-- ---- 3. retention_closing：每會計年度之決算程序終了日（商業會計法第 38 條起算日） ----
-- 無紀錄時以次年 6 月 30 日（股東常會承認財務報表期限）為預設值，見 RetentionPolicy。
CREATE TABLE IF NOT EXISTS retention_closing (
    fiscal_year              INTEGER PRIMARY KEY,
    closing_completed_date   TEXT    NOT NULL
);

-- ---- 4. 期間一致性觸發器（v6 新增；舊觸發器不受影響） ----
CREATE TRIGGER IF NOT EXISTS trg_period_locked_update
BEFORE UPDATE OF period_id ON vouchers
WHEN (SELECT status FROM fiscal_periods WHERE id = NEW.period_id) = 'CLOSED'
BEGIN
    SELECT RAISE(ABORT, '該會計期間已結帳鎖定，不得將傳票改掛進去');
END;

CREATE TRIGGER IF NOT EXISTS trg_voucher_date_period_insert
BEFORE INSERT ON vouchers
WHEN (SELECT year FROM fiscal_periods WHERE id = NEW.period_id)
       <> CAST(strftime('%Y', NEW.voucher_date) AS INTEGER)
  OR (SELECT month FROM fiscal_periods WHERE id = NEW.period_id)
       <> CAST(strftime('%m', NEW.voucher_date) AS INTEGER)
BEGIN
    SELECT RAISE(ABORT, '傳票日期與所屬會計期間不符');
END;

CREATE TRIGGER IF NOT EXISTS trg_voucher_date_period_update
BEFORE UPDATE OF voucher_date, period_id ON vouchers
WHEN (SELECT year FROM fiscal_periods WHERE id = NEW.period_id)
       <> CAST(strftime('%Y', NEW.voucher_date) AS INTEGER)
  OR (SELECT month FROM fiscal_periods WHERE id = NEW.period_id)
       <> CAST(strftime('%m', NEW.voucher_date) AS INTEGER)
BEGIN
    SELECT RAISE(ABORT, '傳票日期與所屬會計期間不符');
END;

COMMIT;

-- 驗證（執行後應皆為真）：
--   SELECT count(*) FROM accounts WHERE code IN ('7201','7202'); -- 2
--   SELECT count(*) FROM pragma_table_info('fixed_assets') WHERE name = 'salvage_value_minor'; -- 1
--   SELECT count(*) FROM fixed_assets; -- 與遷移前筆數相同
--   SELECT count(*) FROM sqlite_master WHERE type='trigger' AND (name LIKE 'trg_period_locked%' OR name LIKE 'trg_voucher_date_period%'); -- 4
--   SELECT sql FROM sqlite_master WHERE type='table' AND name='retention_closing'; -- 表存在
