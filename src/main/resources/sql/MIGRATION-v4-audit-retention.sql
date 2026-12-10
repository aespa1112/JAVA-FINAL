-- ============================================================================
-- MIGRATION v4 — 審計雜湊鏈 + 保留銷毀 + 附件雜湊（workstream C）
-- ============================================================================
-- 用途：將 schema v3 資料庫升級至 v4。僅含「加法」陳述式（ADD COLUMN），
-- 不刪除、不更名、不修改既有欄位；可安全地與其他 workstream 的 v4 提案合併
-- （協調者合併時若另有 workstream 亦提案 v4，須合併為同一 v4、同一版本號，
-- 不可各自 bump 出 v4/v5 兩個版本）。
--
-- 注意：
-- 1. SQLite 的 ALTER TABLE ADD COLUMN 沒有 IF NOT EXISTS 語法；以下陳述式
--    假設欄位尚不存在。DbManager.migrateToV4() 會先以 PRAGMA table_info()
--    檢查欄位是否存在再執行，程式化升級請走 DbManager；本檔案供 DBA／
--    人工檢視與手動執行前核對。
-- 2. 舊版 audit_log 資料列升級後 prev_hash='GENESIS'、hash=''（預設值），
--    verifyAuditChain() 會將其列為 LEGACY_NO_HASH（無法驗證），不誤判為通過；
--    舊列無法事後補算可信雜湊（原始 created_at 精確度與寫入時序已不可考），
--    故不回填。
-- 3. voucher_attachments / destruction_log 兩表由各 Service 的 ensure*
--    延遲建表（本專案既有模式），舊庫中表可能不存在；DbManager 會先檢查
--    表是否存在再補欄。手動執行前請先確認表存在。
-- 4. 執行後須將 system_meta.schema_version 與 PRAGMA user_version 設為 4
--    （DbManager.setSchemaVersion 會同步兩者；手動執行亦須同步）。
-- ============================================================================

-- --- 1. 審計日誌雜湊鏈（audit_log） ----------------------------------------
-- prev_hash：前一筆的 hash；首筆為 'GENESIS'。
-- hash：SHA-256 標準字串之十六進位小寫，見 AuditDao.canonicalString。
ALTER TABLE audit_log ADD COLUMN prev_hash TEXT NOT NULL DEFAULT 'GENESIS';
ALTER TABLE audit_log ADD COLUMN hash TEXT NOT NULL DEFAULT '';

-- --- 2. 附件 SHA-256（voucher_attachments） ---------------------------------
-- 上傳時寫入之檔案 SHA-256（小寫十六進位）；舊檔為 NULL，視為 UNVERIFIED。
ALTER TABLE voucher_attachments ADD COLUMN sha256_hex TEXT;

-- --- 3. 銷毀紀錄加註年度與年數（destruction_log） ---------------------------
-- fiscal_year：被銷毀資料所屬會計年度；retention_years：當時適用之保存年數。
ALTER TABLE destruction_log ADD COLUMN fiscal_year INTEGER;
ALTER TABLE destruction_log ADD COLUMN retention_years INTEGER;

-- --- 4. 版本號（由 DbManager.setSchemaVersion(conn, 4) 執行，等價 SQL 如下） --
-- INSERT INTO system_meta (meta_key, meta_value) VALUES ('schema_version', '4')
--   ON CONFLICT(meta_key) DO UPDATE SET meta_value = excluded.meta_value;
-- PRAGMA user_version = 4;
