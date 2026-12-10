-- ============================================================================
-- MIGRATION-v4-adjust-eas.sql — 結帳前調整分錄＋EAS 報表遷移（工作流程 B）
-- 適用：aespa1112/JAVA-FINAL，基準 commit 782566f9，schema_version 3 的既有帳套
-- 執行方式（二擇一）：
--   (1) sqlite3 <db> < src/main/resources/sql/MIGRATION-v4-adjust-eas.sql
--   (2) Java：DbManager.applyAdjustmentEasMigration(conn)（與本檔等價、可重複執行）
-- 注意：
--   * 本檔「只含加法」：新增欄位／新表／INSERT OR IGNORE，不改既有欄位、不刪資料。
--   * 版本號刻意不寫入 system_meta：其他工作流程亦各自提出 v4 遷移，
--     最終版號與寫入點由統籌者合併時統一指定（現有測試將版號釘在 3，
--     逕自改版將使舊庫升級測試失敗）。
--   * SQLite 的 ALTER TABLE ADD COLUMN 無 IF NOT EXISTS；本檔假設欄位尚未存在。
--     重複執行請改用 DbManager.applyAdjustmentEasMigration（執行前以 PRAGMA
--     table_info 檢查欄位是否已存在）。
--   * 科目代號已與工作流程 A 的標準科目表合併確認：累計折舊 1511／1512、
--     累計攤銷 1711、備抵呆帳 1123、呆帳費用 5210、攤銷費用 5211
--     皆由稅務＋科目遷移（MIGRATION-v4-tax-chart.sql／DbManager.migrateToV4）
--     統一補齊；本檔不再插入暫定科目 1402／1501／1502。
-- ============================================================================

BEGIN TRANSACTION;

-- ---- 1. accounts.classification：EAS 流動／非流動分類 -----------------------
-- 'CURRENT' 流動、'NON_CURRENT' 非流動；權益／損益類不分類（NULL）。
ALTER TABLE accounts ADD COLUMN classification TEXT
    CHECK (classification IS NULL OR classification IN ('CURRENT', 'NON_CURRENT'));

-- 代號區間回填（僅補空值，不覆寫人工已設分類）
UPDATE accounts SET classification = 'CURRENT'
    WHERE classification IS NULL
      AND (code LIKE '11%' OR code LIKE '12%' OR code LIKE '21%');

UPDATE accounts SET classification = 'NON_CURRENT'
    WHERE classification IS NULL
      AND (code LIKE '14%' OR code LIKE '15%' OR code LIKE '16%'
        OR code LIKE '17%' OR code LIKE '18%'
        OR code LIKE '22%' OR code LIKE '23%' OR code LIKE '25%');

-- ---- 2. fixed_assets：最小固定資產登記簿 ------------------------------------
CREATE TABLE IF NOT EXISTS fixed_assets (
    id                                  INTEGER PRIMARY KEY AUTOINCREMENT,
    asset_code                          TEXT    NOT NULL UNIQUE,
    name                                TEXT    NOT NULL,
    asset_account_code                  TEXT    NOT NULL,
    cost_minor                          INTEGER NOT NULL CHECK (cost_minor > 0),
    useful_life_months                  INTEGER NOT NULL CHECK (useful_life_months > 0),
    accumulated_depreciation_account_code TEXT  NOT NULL,
    depreciation_expense_account_code   TEXT    NOT NULL,
    start_date                          TEXT    NOT NULL,
    status                              TEXT    NOT NULL DEFAULT 'ACTIVE'
        CHECK (status IN ('ACTIVE', 'DISPOSED'))
);

-- ---- 3. 科目（本檔不插入） -----------------------------------------------------
-- 累計折舊 1511／1512、累計攤銷 1711、備抵呆帳 1123、呆帳費用 5210、
-- 攤銷費用 5211 皆由稅務＋科目遷移統一補齊（見上）。本檔僅處理
-- classification 欄位與 fixed_assets 表，不新增科目。

COMMIT;

-- 驗證（執行後應皆為真）：
--   SELECT count(*) FROM pragma_table_info('accounts') WHERE name = 'classification'; -- 1
--   SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name = 'fixed_assets'; -- 1
--   SELECT code, classification FROM accounts WHERE code IN ('1101','1401','1511','2101'); -- CURRENT/NON_CURRENT/NON_CURRENT/CURRENT
