-- ============================================================================
-- MIGRATION-v9-acceptance.sql — 驗收改善 schema v9（v8 → v9）
-- 適用：aespa1112/JAVA-FINAL，schema_version 8 的既有帳套
-- 執行方式（二擇一）：
--   (1) Java：DbManager.migrateToV9(conn)（與本檔等價、可重複執行）
--   (2) sqlite3 <db> < src/main/resources/sql/MIGRATION-v9-acceptance.sql
-- 注意：
--   * 本檔「只含加法」：新表、新欄位與種子資料；不改既有欄位、不刪資料、
--     不改既有科目代號、不動任何觸發器。
--   * 冪等：新表一律 CREATE TABLE IF NOT EXISTS；種子資料用 INSERT OR IGNORE
--     或 NOT EXISTS 判斷；三個 ALTER TABLE ADD COLUMN 由 DbManager 的遷移
--     執行器在執行前以 PRAGMA table_info 檢查、欄位已存在時跳過（等效於
--     YearEndSchema.safeAddColumn；SQLite 的 ALTER TABLE 本身不支援
--     IF NOT EXISTS）。直接以 sqlite3 執行本檔前，請先確認 vouchers
--     尚無 voucher_name、voucher_type，fixed_assets 尚無 depreciation_method 欄位，
--     或改用 DbManager.migrateToV9。
--   * 版本號刻意不由本檔寫入 system_meta：由 DbManager.migrateSchema()
--     在升級交易內統一將 schema_version 寫為 9（失敗即整體回滾）；遷移
--     稽核紀錄（schema_migrations 表＋audit_log）亦由 DbManager 寫入。
--   * 本檔不含 BEGIN/COMMIT：DbManager.migrateSchema() 已將整個 v8→v9
--     升級包覆於交易中；直接以 sqlite3 執行時如需交易請自行包覆。
-- ============================================================================

-- ---- 1. vouchers：傳票名稱（與內部 voucher_type 不同，兩者保留） ----
ALTER TABLE vouchers ADD COLUMN voucher_name TEXT;

-- ---- 1b. vouchers：傳票種類（內部 voucher_type；定義逐字抄 schema.sql vouchers，
--   原由 YearEndSchema.safeAddColumn 執行期追加；v9 升級路徑一併補齊，既有列補預設值 'NORMAL'） ----
ALTER TABLE vouchers ADD COLUMN voucher_type TEXT NOT NULL DEFAULT 'NORMAL';

-- ---- 2. 傳票簽核紀錄（第三簽核人為 APPROVER） ----
CREATE TABLE IF NOT EXISTS voucher_signatures (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    voucher_id INTEGER NOT NULL REFERENCES vouchers(id),
    signer_name TEXT NOT NULL,
    role TEXT NOT NULL,
    signed_at TEXT NOT NULL,
    UNIQUE(voucher_id, role)
);

-- ---- 3. 憑證保管紀錄與調閱紀錄 ----
CREATE TABLE IF NOT EXISTS custody_records (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    voucher_id INTEGER REFERENCES vouchers(id),
    attachment_id INTEGER REFERENCES voucher_attachments(id),
    custodian TEXT NOT NULL,
    storage_location TEXT NOT NULL,
    custody_date TEXT NOT NULL,
    custody_no TEXT NOT NULL UNIQUE,
    notes TEXT,
    created_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS custody_access_log (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    custody_id INTEGER NOT NULL REFERENCES custody_records(id),
    accessed_by TEXT NOT NULL,
    accessed_at TEXT NOT NULL,
    purpose TEXT
);

-- ---- 4. 備份紀錄與還原演練紀錄 ----
CREATE TABLE IF NOT EXISTS backup_records (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    created_at TEXT NOT NULL,
    operator TEXT NOT NULL,
    file_path TEXT NOT NULL,
    file_size_bytes INTEGER,
    sha256_hex TEXT NOT NULL,
    encrypted INTEGER NOT NULL DEFAULT 1,
    offsite_path TEXT,
    offsite_verified INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS restore_drill_records (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    drill_at TEXT NOT NULL,
    operator TEXT NOT NULL,
    backup_id INTEGER REFERENCES backup_records(id),
    result TEXT NOT NULL,
    notes TEXT
);

-- ---- 5. 遷移版本稽核表 ----
CREATE TABLE IF NOT EXISTS schema_migrations (
    version INTEGER PRIMARY KEY,
    applied_at TEXT NOT NULL,
    operator TEXT
);

-- ---- 6. fixed_assets：折舊方法（預設直線法）＋方法變更歷程 ----
ALTER TABLE fixed_assets ADD COLUMN depreciation_method TEXT NOT NULL DEFAULT 'STRAIGHT_LINE';

CREATE TABLE IF NOT EXISTS depreciation_method_history (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    asset_code TEXT NOT NULL,
    old_method TEXT,
    new_method TEXT NOT NULL,
    effective_date TEXT NOT NULL,
    operator TEXT NOT NULL,
    created_at TEXT NOT NULL
);

-- ---- 7. 財務報表附註 ----
CREATE TABLE IF NOT EXISTS report_notes (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    fiscal_year INTEGER NOT NULL,
    note_type TEXT NOT NULL,
    title TEXT NOT NULL,
    content TEXT NOT NULL,
    version INTEGER NOT NULL DEFAULT 1,
    created_by TEXT,
    updated_at TEXT NOT NULL,
    UNIQUE(fiscal_year, note_type, version)
);

-- ---- 8. 版本化稅率 ----
CREATE TABLE IF NOT EXISTS tax_rate_versions (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    tax_type TEXT NOT NULL,
    rate REAL NOT NULL,
    effective_date TEXT NOT NULL,
    fiscal_year INTEGER,
    note TEXT,
    UNIQUE(tax_type, rate, effective_date)
);

INSERT INTO tax_rate_versions (tax_type, rate, effective_date, fiscal_year, note)
SELECT 'VAT', 0.05, '1986-04-01', NULL, '營業稅 5%'
WHERE NOT EXISTS (SELECT 1 FROM tax_rate_versions WHERE tax_type = 'VAT' AND rate = 0.05 AND effective_date = '1986-04-01');

INSERT INTO tax_rate_versions (tax_type, rate, effective_date, fiscal_year, note)
SELECT 'CIT', 0.17, '2010-01-01', NULL, '營所稅 17%'
WHERE NOT EXISTS (SELECT 1 FROM tax_rate_versions WHERE tax_type = 'CIT' AND rate = 0.17 AND effective_date = '2010-01-01');

INSERT INTO tax_rate_versions (tax_type, rate, effective_date, fiscal_year, note)
SELECT 'CIT', 0.20, '2018-01-01', NULL, '營所稅 20%'
WHERE NOT EXISTS (SELECT 1 FROM tax_rate_versions WHERE tax_type = 'CIT' AND rate = 0.20 AND effective_date = '2018-01-01');

INSERT INTO tax_rate_versions (tax_type, rate, effective_date, fiscal_year, note)
SELECT 'DIV_NONRES', 0.20, '2010-01-01', NULL, '非居住者股利扣繳 20%'
WHERE NOT EXISTS (SELECT 1 FROM tax_rate_versions WHERE tax_type = 'DIV_NONRES' AND rate = 0.20 AND effective_date = '2010-01-01');

INSERT INTO tax_rate_versions (tax_type, rate, effective_date, fiscal_year, note)
SELECT 'DIV_NONRES', 0.21, '2018-01-01', NULL, '非居住者股利扣繳 21%'
WHERE NOT EXISTS (SELECT 1 FROM tax_rate_versions WHERE tax_type = 'DIV_NONRES' AND rate = 0.21 AND effective_date = '2018-01-01');

-- ---- 9. 法規版本登記（現行已查證規則登記為 v1；絕對不要發明條文內容） ----
CREATE TABLE IF NOT EXISTS regulation_versions (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    regulation_name TEXT NOT NULL,
    version TEXT NOT NULL,
    effective_date TEXT NOT NULL,
    applicable_year INTEGER,
    policy_version TEXT,
    transition_note TEXT,
    UNIQUE(regulation_name, version)
);

INSERT OR IGNORE INTO regulation_versions (regulation_name, version, effective_date, applicable_year, policy_version, transition_note) VALUES
('商業會計法', 'v1', '2026-01-01', 2026, 'v1', '現行已查證規則登記為 v1；2026-07-03 商業會計處理準則修正內容待取得官方公告本文後再登記'),
('商業會計處理準則', 'v1', '2026-01-01', 2026, 'v1', '現行已查證規則登記為 v1；2026-07-03 商業會計處理準則修正內容待取得官方公告本文後再登記'),
('營業稅法', 'v1', '2026-01-01', 2026, 'v1', '現行已查證規則登記為 v1；2026-07-03 商業會計處理準則修正內容待取得官方公告本文後再登記'),
('電子會計資料處理辦法', 'v1', '2026-01-01', 2026, 'v1', '現行已查證規則登記為 v1；2026-07-03 商業會計處理準則修正內容待取得官方公告本文後再登記');

-- ---- 10. OCI 種子科目（type EQUITY；代號／名稱／類別與 v9 科目表一致） ----
INSERT OR IGNORE INTO accounts (code, name, type, normal_side, is_leaf, enabled, classification) VALUES
('3401', '未實現評價損益', 'EQUITY', 'CREDIT', 1, 1, NULL),
('3402', '國外營運機構財務報表換算之兌換差額', 'EQUITY', 'CREDIT', 1, 1, NULL),
('3403', '確定福利計畫再衡量數', 'EQUITY', 'CREDIT', 1, 1, NULL);

-- ---- 11. 7a 節收納表（定義逐字抄 schema.sql §7a；v8 升級庫一併補齊，
--   使升級庫與新鮮庫結構等同；各 Service 的 ensure* 保留不動，IF NOT EXISTS，冪等） ----
-- 傳票附件（AttachmentService.ensureTable，含 v4 sha256_hex、v7 HMAC／作廢欄位）
CREATE TABLE IF NOT EXISTS voucher_attachments (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    voucher_id INTEGER NOT NULL REFERENCES vouchers(id) ON DELETE CASCADE,
    file_name TEXT NOT NULL,
    stored_path TEXT NOT NULL,
    content_type TEXT,
    file_size INTEGER NOT NULL DEFAULT 0,
    uploaded_by TEXT,
    uploaded_at TEXT NOT NULL DEFAULT (datetime('now','localtime')),
    remark TEXT,
    sha256_hex TEXT,
    doc_no TEXT,
    doc_date TEXT,
    digital_signature TEXT,
    key_version TEXT NOT NULL DEFAULT 'v1',
    status TEXT NOT NULL DEFAULT 'ACTIVE',
    void_reason TEXT,
    voided_by TEXT,
    voided_at TEXT
);
CREATE INDEX IF NOT EXISTS idx_attach_voucher ON voucher_attachments(voucher_id);

-- 每會計年度之決算程序辦理終了日（RetentionPolicyService.ensureTables／MIGRATION-v6；
-- 商業會計法第 38 條起算日，未登記者以次年 6 月 30 日為預設值）
CREATE TABLE IF NOT EXISTS retention_closing (
    fiscal_year INTEGER PRIMARY KEY,
    closing_completed_date TEXT NOT NULL
);

-- 年度決算終了日更正歷程（RetentionPolicyService.ensureTables／MIGRATION-v7，P7）
CREATE TABLE IF NOT EXISTS annual_closing_completion_history (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    fiscal_year INTEGER NOT NULL,
    old_completion_date TEXT NOT NULL,
    new_completion_date TEXT NOT NULL,
    reason TEXT NOT NULL,
    corrected_by TEXT NOT NULL,
    corrected_at TEXT NOT NULL DEFAULT (datetime('now','localtime'))
);

-- 租戶授權表（TenantSecurityService，逐字抄出）。
-- 注意：授權的權威儲存位置是 data/system/tenant_auth.db（TenantSecurityService
-- 以獨立連線讀寫該庫）；此處收納僅使升級帳套資料庫結構完整，不影響授權判斷。
CREATE TABLE IF NOT EXISTS tenant_acl (
    tenant_id TEXT PRIMARY KEY NOT NULL,
    enabled   INTEGER NOT NULL DEFAULT 1 CHECK (enabled IN (0,1)),
    created_at TEXT NOT NULL DEFAULT (datetime('now')),
    note TEXT
);

CREATE TABLE IF NOT EXISTS user_tenants (
    username   TEXT NOT NULL,
    tenant_id  TEXT NOT NULL,
    enabled    INTEGER NOT NULL DEFAULT 1 CHECK (enabled IN (0,1)),
    granted_by TEXT NOT NULL,
    granted_at TEXT NOT NULL DEFAULT (datetime('now')),
    PRIMARY KEY (username, tenant_id)
);

-- 驗證（執行後應皆為真）：
--   SELECT count(*) FROM pragma_table_info('vouchers') WHERE name = 'voucher_name'; -- 1
--   SELECT count(*) FROM pragma_table_info('vouchers') WHERE name = 'voucher_type'; -- 1
--   SELECT count(*) FROM pragma_table_info('fixed_assets') WHERE name = 'depreciation_method'; -- 1
--   SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name IN
--     ('voucher_attachments','retention_closing','annual_closing_completion_history','tenant_acl','user_tenants'); -- 5
--   SELECT count(*) FROM accounts WHERE code IN ('3401','3402','3403'); -- 3
--   SELECT count(*) FROM tax_rate_versions; -- 5
--   SELECT count(*) FROM regulation_versions; -- 4
