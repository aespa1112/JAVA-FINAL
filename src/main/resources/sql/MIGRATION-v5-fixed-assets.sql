-- ============================================================================
-- MIGRATION-v5-fixed-assets.sql — 固定資產處分／報廢／耐用年限變更（Step 4）
-- 適用：aespa1112/JAVA-FINAL，schema_version 4 的既有帳套
-- 執行方式（二擇一）：
--   (1) sqlite3 <db> < src/main/resources/sql/MIGRATION-v5-fixed-assets.sql
--   (2) Java：DbManager.migrateToV5(conn)（與本檔等價、可重複執行）
-- 注意：
--   * 本檔「只含加法＋結構重建」：新增處分／報廢欄位、以新 CHECK
--     （status IN ('ACTIVE','DISPOSED','RETIRED')）重建 fixed_assets 表；
--     不改既有欄位、不刪資料、不新增科目。
--   * SQLite 的 ALTER TABLE ADD COLUMN 無 IF NOT EXISTS，且 CHECK 約束無法
--     以 ALTER 修改，故須以「更名 → 建新表 → 複製 → 刪舊表」重建。
--     本檔假設 fixed_assets 表已存在且為 v4 定義（無新欄位、CHECK 不含
--     RETIRED）；重複執行請改用 DbManager.migrateToV5（執行前以 PRAGMA
--     table_info 與 sqlite_master.sql 檢查是否已升級）。
--   * 版本號刻意不由本檔寫入 system_meta：由 DbManager.migrateSchema()
--     在升級交易內統一將 schema_version 寫為 5（失敗即整體回滾）。
--   * 處分損益科目沿用種子科目表既有科目，不新增：處分利益 4201 其他營業收入、
--     處分／報廢損失 5301 雜項支出（與 AdjustmentService 存貨盤盈／盤虧
--     共用同一組「其他損益」科目，見 FixedAssetService）。
-- ============================================================================

BEGIN TRANSACTION;

-- ---- 1. fixed_assets：重建為 v5 定義（含處分／報廢欄位與 RETIRED 狀態） ----
ALTER TABLE fixed_assets RENAME TO fixed_assets_v4;

CREATE TABLE fixed_assets (
    id                                  INTEGER PRIMARY KEY AUTOINCREMENT,
    asset_code                          TEXT    NOT NULL UNIQUE,
    name                                TEXT    NOT NULL,
    asset_account_code                  TEXT    NOT NULL,
    cost_minor                          INTEGER NOT NULL CHECK (cost_minor > 0),
    useful_life_months                  INTEGER NOT NULL CHECK (useful_life_months > 0),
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
    accumulated_depreciation_account_code, depreciation_expense_account_code,
    start_date, status, disposal_date, disposal_proceeds_minor, retired_date,
    disposal_voucher_id
) SELECT
    id, asset_code, name, asset_account_code, cost_minor, useful_life_months,
    accumulated_depreciation_account_code, depreciation_expense_account_code,
    start_date, status, NULL, NULL, NULL, NULL
FROM fixed_assets_v4;

DROP TABLE fixed_assets_v4;

COMMIT;

-- 驗證（執行後應皆為真）：
--   SELECT count(*) FROM pragma_table_info('fixed_assets') WHERE name IN
--     ('disposal_date','disposal_proceeds_minor','retired_date','disposal_voucher_id'); -- 4
--   SELECT sql FROM sqlite_master WHERE type='table' AND name='fixed_assets'; -- 含 'RETIRED'
--   SELECT count(*) FROM fixed_assets; -- 與遷移前筆數相同
