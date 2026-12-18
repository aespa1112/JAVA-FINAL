-- ============================================================================
-- MIGRATION-v16-contract-accounts.sql — R 批 schema v16（v15 → v16）
-- 適用：aespa1112/JAVA-FINAL，schema_version 15 的既有帳套
-- 執行方式（二擇一）：
--   (1) Java：DbManager.migrateToV16(conn)（與本檔等價、可重複執行）
--   (2) sqlite3 <db> < src/main/resources/sql/MIGRATION-v16-contract-accounts.sql
-- 內容（商業會計處理準則 2026-07-03 修正，經濟部經商字第11568001020號令，
-- 修正第 15、25、26、33～35、45 條，2028-01-01 施行，得自願自 2026
-- 會計年度提前適用；官方本文：全國法規資料庫 pcode=J0080010）：
--   1. 新增科目 1125 合約資產（ASSET／DEBIT／末級／CURRENT，第 15 條
--      流動資產：已移轉商品或勞務予客戶、未具無條件收取對價之權利，
--      應評估無法收回金額並提列備抵呆帳）。比照 1122 應收帳款不掛
--      parent（1120 統制僅掛 1123 備抵呆帳），最小行為變更。
--   2. 新增科目 2135 合約負債（LIABILITY／CREDIT／末級／CURRENT，
--      第 25 條流動負債：已收取或已可收取對價而須移轉商品或勞務予
--      客戶之義務）。2130 預收款項名稱不改，其口徑依第 25 條縮小為
--      不屬於合約負債之預收部分（文件註記，不改科目名稱避免行為突變）。
--   3. 法規版本登記：商業會計處理準則 v2（effective_date 2028-01-01、
--      applicable_year 2026 為自願提前適用年度、policy_version v2 沿用
--      v1 種子慣例）。transition_note 以 P4 結構化前綴編碼
--      （change_type=AMENDMENT、applicable_year=2026、source_ref 為
--      「經濟部經商字第11568001020號令；全國法規資料庫 pcode=J0080010」
--      之 Base64URL），其後為自由文字說明。既有 v1 列不改寫（歷史保留，
--      其 transition_note 舊敘述維持原文）。
-- 注意：
--   * 只含加法：INSERT OR IGNORE 冪等，不改既有欄位定義、不刪資料、
--     不回填、不移除或弱化任何觸發器。帳套若已自行建立 1125／2135
--     科目或已登記同名法規 v2，本遷移不覆寫其內容（INSERT OR IGNORE）。
--   * 法規版本標籤不驅動程式邏輯（已知限制）：currentVersion 取生效日
--     最晚者，v2 登記後即為現行標籤（2028 施行前亦同），程式行為不因
--     標籤自動切換；合約資產／負債之使用由制單人選科目決定。
--   * 版本號刻意不由本檔寫入 system_meta：由 DbManager.migrateSchema()
--     在升級交易內統一將 schema_version 寫為 16（失敗即整體回滾）；遷移
--     稽核紀錄（schema_migrations 表＋audit_log）亦由 DbManager 寫入。
--   * 本檔不含 BEGIN/COMMIT：DbManager.migrateSchema() 已將整個 v15→v16
--     升級包覆於交易中；直接以 sqlite3 執行時請自行包覆交易。
-- ============================================================================

-- 1. 合約資產／合約負債科目（科目表 68 → 70 筆）
INSERT OR IGNORE INTO accounts (code, name, type, normal_side, is_leaf, enabled, classification) VALUES
('1125', '合約資產', 'ASSET', 'DEBIT', 1, 1, 'CURRENT'),
('2135', '合約負債', 'LIABILITY', 'CREDIT', 1, 1, 'CURRENT');

-- 2. 商業會計處理準則 v2 法規版本登記（結構化前綴＋自由文字，見檔頭）
INSERT OR IGNORE INTO regulation_versions (regulation_name, version, effective_date, applicable_year, policy_version, transition_note) VALUES
('商業會計處理準則', 'v2', '2028-01-01', 2026, 'v2', '[[transition:v1;change_type=AMENDMENT;applicable_year=2026;source_ref=57aT5r-f6YOo57aT5ZWG5a2X56ysMTE1NjgwMDEwMjDomZ_ku6TvvJvlhajlnIvms5Xopo_os4fmlpnluqsgcGNvZGU9SjAwODAwMTA]]
2026-07-03 修正第15、25、26、33～35、45條，2028-01-01 施行，得自願自 2026 會計年度提前適用。第15條新增合約資產（已移轉商品或勞務予客戶、未具無條件收取對價之權利，應評估無法收回金額並提列備抵呆帳），應收帳款改為無條件收取對價之權利；第25條新增合約負債（已收取或已可收取對價而須移轉商品或勞務予客戶之義務），預收款項縮小為不屬於合約負債之預收部分；第33～35條收入、成本、費用改以移轉商品或勞務表述。法規版本標籤不驅動程式邏輯：currentVersion 取生效日最晚者，本列登記後即為現行標籤（2028 施行前亦同），程式行為不因標籤自動切換。');
