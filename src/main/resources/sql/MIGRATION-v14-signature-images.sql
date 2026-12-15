-- ============================================================================
-- MIGRATION-v14-signature-images.sql — 簽名圖檔 schema v14（v13 → v14，K 批）
-- 適用：aespa1112/JAVA-FINAL，schema_version 13 的既有帳套
-- 執行方式（二擇一）：
--   (1) Java：DbManager.migrateToV14(conn)（與本檔等價、可重複執行）
--   (2) sqlite3 <db> < src/main/resources/sql/MIGRATION-v14-signature-images.sql
-- 注意：
--   * 本檔「只含加法」：新建 user_signatures（每位使用者簽名圖檔版本，
--     更換保留舊版、版本號遞增，列不可 UPDATE／DELETE）與 vouchers
--     制單／審核簽名快照欄位（簽名版本識別＋圖檔 SHA-256）；不改既有
--     欄位定義、不刪資料、不回填舊傳票（舊傳票快照維持 NULL＝未設定，
--     不臆測簽名）。
--   * 快照時點：制單者簽名於建立草稿時快照、審核者簽名於過帳時快照，
--     由 VoucherService 在建立／過帳交易內寫入；已過帳後受既有
--     trg_voucher_no_update 全面保護（本檔不移除、不弱化任何既有觸發器）。
--   * 第三簽（APPROVER）維持 voucher_signatures 文字歷程，不做圖檔快照。
--   * 簽名圖檔為內部簽核圖檔，不是政府 CA 電子簽章、不具電子簽章法效力；
--     圖檔以 SHA-256＋HMAC-SHA256（外部 keystore，沿用附件機制）防竄改。
--   * 冪等：ALTER TABLE ADD COLUMN 由 DbManager 遷移執行器在執行前以
--     PRAGMA table_info 檢查、欄位已存在時跳過（SQLite 的 ALTER TABLE
--     本身不支援 IF NOT EXISTS）；新表／索引／觸發器以 IF NOT EXISTS 補建。
--     直接以 sqlite3 執行本檔前，請先確認 vouchers 尚無簽名快照欄位，
--     或改用 DbManager.migrateToV14。
--   * 版本號刻意不由本檔寫入 system_meta：由 DbManager.migrateSchema()
--     在升級交易內統一將 schema_version 寫為 14（失敗即整體回滾）；遷移
--     稽核紀錄（schema_migrations 表＋audit_log）亦由 DbManager 寫入。
--   * 本檔不含 BEGIN/COMMIT：DbManager.migrateSchema() 已將整個 v13→v14
--     升級包覆於交易中；直接以 sqlite3 執行時請自行包覆交易。
-- ============================================================================

-- ---- 1. 使用者簽名圖檔版本表（舊版保留，不可改寫／刪除） ----
CREATE TABLE IF NOT EXISTS user_signatures (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    username TEXT NOT NULL,
    version INTEGER NOT NULL CHECK (version > 0),
    file_name TEXT NOT NULL,
    stored_path TEXT NOT NULL,
    content_type TEXT NOT NULL CHECK (content_type IN ('image/png', 'image/jpeg')),
    file_size INTEGER NOT NULL CHECK (file_size > 0),
    width INTEGER NOT NULL CHECK (width > 0),
    height INTEGER NOT NULL CHECK (height > 0),
    sha256_hex TEXT NOT NULL,
    hmac_signature TEXT NOT NULL,
    key_version TEXT NOT NULL DEFAULT 'v1',
    uploaded_at TEXT NOT NULL DEFAULT (datetime('now','localtime')),
    UNIQUE (username, version)
);
CREATE INDEX IF NOT EXISTS idx_user_signatures_username ON user_signatures(username);

CREATE TRIGGER IF NOT EXISTS trg_user_signatures_no_update
BEFORE UPDATE ON user_signatures
BEGIN
    SELECT RAISE(ABORT, '簽名圖檔版本紀錄不可修改，更換簽名請上傳新版本');
END;

CREATE TRIGGER IF NOT EXISTS trg_user_signatures_no_delete
BEFORE DELETE ON user_signatures
BEGIN
    SELECT RAISE(ABORT, '簽名圖檔版本紀錄不可刪除，舊版本須保留備查');
END;

-- ---- 2. vouchers：制單／審核簽名快照欄位（未設定簽名時為 NULL） ----
ALTER TABLE vouchers ADD COLUMN preparer_signature_id INTEGER REFERENCES user_signatures(id);
ALTER TABLE vouchers ADD COLUMN preparer_signature_version INTEGER CHECK (preparer_signature_version IS NULL OR preparer_signature_version > 0);
ALTER TABLE vouchers ADD COLUMN preparer_signature_sha256 TEXT;
ALTER TABLE vouchers ADD COLUMN reviewer_signature_id INTEGER REFERENCES user_signatures(id);
ALTER TABLE vouchers ADD COLUMN reviewer_signature_version INTEGER CHECK (reviewer_signature_version IS NULL OR reviewer_signature_version > 0);
ALTER TABLE vouchers ADD COLUMN reviewer_signature_sha256 TEXT;
