-- ============================================================================
-- MIGRATION-v8-seed-accounts.sql — 補入 r13 種子科目 1103／1104／2123／2201
-- 適用：aespa1112/JAVA-FINAL，schema_version 7 的既有帳套
-- 執行方式（二擇一）：
--   (1) sqlite3 <db> < src/main/resources/sql/MIGRATION-v8-seed-accounts.sql
--   (2) Java：DbManager.migrateToV8(conn)（與本檔等價、可重複執行）
-- 注意：
--   * 本檔「只含加法」：INSERT OR IGNORE 補入四筆科目，不改既有欄位、不刪資料、
--     不改既有科目代號；若舊庫曾自行建立同代號科目，不覆寫（請人工核對名稱／分類）。
--   * 代號／名稱／類別／正常方向／末級／啟用皆照 r13 原值：
--     1103 零用金 ASSET DEBIT 1 1、1104 約當現金 ASSET DEBIT 1 1、
--     2123 應付設備款 LIABILITY CREDIT 1 1、2201 長期借款 LIABILITY CREDIT 1 1。
--   * classification（main 第 7 欄）依 main 慣例：1103／1104／2123 為 CURRENT，
--     2201 長期借款為 NON_CURRENT（與 v4 代號區間回填 22% → NON_CURRENT 一致）。
--   * 版本號刻意不由本檔寫入 system_meta：由 DbManager.migrateSchema()
--     在升級交易內統一將 schema_version 寫為 8（失敗即整體回滾）。
-- ============================================================================

BEGIN TRANSACTION;

INSERT OR IGNORE INTO accounts (code, name, type, normal_side, is_leaf, enabled, classification) VALUES
('1103', '零用金', 'ASSET', 'DEBIT', 1, 1, 'CURRENT'),
('1104', '約當現金', 'ASSET', 'DEBIT', 1, 1, 'CURRENT'),
('2123', '應付設備款', 'LIABILITY', 'CREDIT', 1, 1, 'CURRENT'),
('2201', '長期借款', 'LIABILITY', 'CREDIT', 1, 1, 'NON_CURRENT');

COMMIT;
