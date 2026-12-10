-- ============================================================================
-- MIGRATION-v4-tax-chart.sql — v3 → v4（稅務＋會計科目階層化）
-- 工作流 A（Tax + Chart of Accounts）提案，2026-12-10
-- ============================================================================
-- 適用對象：已存在之 v3 資料庫（schema_version = 3，28 筆種子科目）。
-- 新建資料庫不需執行本檔：schema.sql 已包含相同新增科目，initFullSchema
-- 會直接建立 v4 科目表。
--
-- 原則（與其他工作流之 v4 提案合併時之約定）：
--   1. 僅新增（INSERT OR IGNORE）與階層連結（UPDATE parent_id）；
--      不刪除、不更名、不修改原有 28 筆科目之代碼、名稱、type、
--      normal_side、is_leaf、enabled 與餘額。
--   2. 本檔可重複執行（冪等）：INSERT OR IGNORE 防重複代碼；
--      UPDATE 以 code 定位，可重複執行。
--   3. 本檔「不」自行變更 schema_version。版本號由協調者統一處理：
--      DbManager.CURRENT_SCHEMA_VERSION 由 3 改為 4，並在
--      DbManager.migrateSchema() 加入 `if (version < 4) { upgradeToV4(conn); }`
--      分支（upgradeToV4 執行本檔內容，置於同一交易內，失敗即回滾）。
--      另需同步更新 LedgerSystemTest 中斷言 user_version = 3 的兩個測試
--      （testOldDatabaseTriggerUpgrade、testV2ToV3DatabaseMigration）為 4，
--      該兩處為本工作流刻意未動之既有測試。
--   4. 本檔不新增任何資料表欄位：parent_id、is_leaf 皆為 schema v3 已有欄位。
--      無 DDL，只有 DML。
--
-- 執行方式（擇一）：
--   sqlite3 data/client_A.db < MIGRATION-v4-tax-chart.sql
--   或由 DbManager.migrateSchema() 之 v4 分支於交易內執行本檔語句。
-- ============================================================================

-- ---------- 步驟 1：新增 7 筆統制（非末級）科目 ----------
INSERT OR IGNORE INTO accounts (code, name, type, normal_side, parent_id, is_leaf, enabled) VALUES
('1100', '流動資產', 'ASSET', 'DEBIT', NULL, 0, 1),
('1120', '應收帳款（統制）', 'ASSET', 'DEBIT', NULL, 0, 1),
('1200', '存貨（統制）', 'ASSET', 'DEBIT', NULL, 0, 1),
('1500', '不動產、廠房及設備（統制）', 'ASSET', 'DEBIT', NULL, 0, 1),
('1700', '無形資產（統制）', 'ASSET', 'DEBIT', NULL, 0, 1),
('2120', '應付稅捐（統制）', 'LIABILITY', 'CREDIT', NULL, 0, 1),
('6100', '製造成本（統制）', 'EXPENSE', 'DEBIT', NULL, 0, 1);

-- ---------- 步驟 2：新增 22 筆末級科目 ----------
INSERT OR IGNORE INTO accounts (code, name, type, normal_side, parent_id, is_leaf, enabled) VALUES
('1142', '進項稅額', 'ASSET', 'DEBIT', NULL, 1, 1),
('1143', '留抵稅額', 'ASSET', 'DEBIT', NULL, 1, 1),
('1144', '預付租金', 'ASSET', 'DEBIT', NULL, 1, 1),
('1145', '預付保險費', 'ASSET', 'DEBIT', NULL, 1, 1),
('1146', '暫付款', 'ASSET', 'DEBIT', NULL, 1, 1),
('2126', '銷項稅額', 'LIABILITY', 'CREDIT', NULL, 1, 1),
('2127', '應付營業稅', 'LIABILITY', 'CREDIT', NULL, 1, 1),
('2128', '應付所得稅', 'LIABILITY', 'CREDIT', NULL, 1, 1),
('2129', '應付費用', 'LIABILITY', 'CREDIT', NULL, 1, 1),
('2130', '預收款項', 'LIABILITY', 'CREDIT', NULL, 1, 1),
('1123', '備抵呆帳', 'ASSET', 'CREDIT', NULL, 1, 1),
('1202', '備抵存貨跌價損失', 'ASSET', 'CREDIT', NULL, 1, 1),
('1511', '累計折舊—不動產、廠房及設備', 'ASSET', 'CREDIT', NULL, 1, 1),
('1512', '累計折舊—運輸設備', 'ASSET', 'CREDIT', NULL, 1, 1),
('1701', '電腦軟體', 'ASSET', 'DEBIT', NULL, 1, 1),
('1711', '累計攤銷—電腦軟體', 'ASSET', 'CREDIT', NULL, 1, 1),
('5102', '存貨跌價損失', 'EXPENSE', 'DEBIT', NULL, 1, 1),
('5209', '所得稅費用', 'EXPENSE', 'DEBIT', NULL, 1, 1),
('5210', '呆帳費用', 'EXPENSE', 'DEBIT', NULL, 1, 1),
('5211', '攤銷費用', 'EXPENSE', 'DEBIT', NULL, 1, 1),
('6101', '製造成本—直接材料', 'EXPENSE', 'DEBIT', NULL, 1, 1),
('6102', '製造成本—直接人工', 'EXPENSE', 'DEBIT', NULL, 1, 1),
('6103', '製造費用', 'EXPENSE', 'DEBIT', NULL, 1, 1),
('6201', '勞務成本', 'EXPENSE', 'DEBIT', NULL, 1, 1);

-- ---------- 步驟 3：階層連結（僅針對本次新增科目） ----------
UPDATE accounts SET parent_id = (SELECT id FROM accounts WHERE code = '1120') WHERE code = '1123';
UPDATE accounts SET parent_id = (SELECT id FROM accounts WHERE code = '1200') WHERE code = '1202';
UPDATE accounts SET parent_id = (SELECT id FROM accounts WHERE code = '1500') WHERE code IN ('1511', '1512');
UPDATE accounts SET parent_id = (SELECT id FROM accounts WHERE code = '1700') WHERE code IN ('1701', '1711');
UPDATE accounts SET parent_id = (SELECT id FROM accounts WHERE code = '2120') WHERE code IN ('2126', '2127', '2128');
UPDATE accounts SET parent_id = (SELECT id FROM accounts WHERE code = '6100') WHERE code IN ('6101', '6102', '6103');

-- ---------- 步驟 4（協調者執行，不在本檔內自動執行）：版本號 ----------
-- UPDATE system_meta SET meta_value = '4' WHERE meta_key = 'schema_version';
-- PRAGMA user_version = 4;
-- （由 DbManager.setSchemaVersion(conn, 4) 統一寫入，確保 system_meta 與
--  PRAGMA user_version 一致；切勿僅改其中一處。）

-- ---------- 驗證查詢（執行後應得 57 筆科目，其中 7 筆非末級） ----------
-- SELECT COUNT(*) FROM accounts;                                  -- 預期 57
-- SELECT COUNT(*) FROM accounts WHERE is_leaf = 0;                -- 預期 7
-- SELECT code FROM accounts WHERE code IN ('1142','2126','2127','1511','5209','6101');
