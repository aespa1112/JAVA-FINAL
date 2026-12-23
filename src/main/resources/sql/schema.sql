-- ========== 0. 系統元資料與序號表 ==========
CREATE TABLE IF NOT EXISTS system_meta (
    meta_key   TEXT PRIMARY KEY,
    meta_value TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS voucher_sequences (
    prefix   TEXT PRIMARY KEY,
    last_seq INTEGER NOT NULL
);

-- ========== 1. 會計科目 ==========
CREATE TABLE IF NOT EXISTS accounts (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    code        TEXT    NOT NULL UNIQUE,
    name        TEXT    NOT NULL,
    type        TEXT    NOT NULL CHECK (type IN ('ASSET','LIABILITY','EQUITY','REVENUE','EXPENSE')),
    normal_side TEXT    NOT NULL CHECK (normal_side IN ('DEBIT','CREDIT')),
    parent_id   INTEGER REFERENCES accounts(id),
    is_leaf     INTEGER NOT NULL DEFAULT 1 CHECK (is_leaf IN (0,1)),
    enabled     INTEGER NOT NULL DEFAULT 1 CHECK (enabled IN (0,1)),
    -- EAS 流動／非流動分類（v4）：CURRENT 流動、NON_CURRENT 非流動；
    -- 權益／損益類不分類（NULL）。舊庫由 DbManager.migrateToV4 回填。
    classification TEXT CHECK (classification IS NULL OR classification IN ('CURRENT', 'NON_CURRENT'))
);
CREATE INDEX IF NOT EXISTS idx_accounts_parent ON accounts(parent_id);

-- ========== 1b. 最小固定資產登記簿（v4；v5 新增處分／報廢欄位與 RETIRED 狀態；
--   v6 新增 salvage_value_minor 估計殘值欄位，預設 0，須小於成本） ==========
CREATE TABLE IF NOT EXISTS fixed_assets (
    id                                  INTEGER PRIMARY KEY AUTOINCREMENT,
    asset_code                          TEXT    NOT NULL UNIQUE,
    name                                TEXT    NOT NULL,
    asset_account_code                  TEXT    NOT NULL,
    cost_minor                          INTEGER NOT NULL CHECK (cost_minor > 0),
    useful_life_months                  INTEGER NOT NULL CHECK (useful_life_months > 0),
    -- v6：估計殘值（分）。可折舊總額＝成本 − 殘值；殘值須 >= 0 且 < 成本
    -- （EAS 第 8 號、所得稅法第 54 條）。預設 0 時與舊版全額攤提完全一致。
    salvage_value_minor                INTEGER NOT NULL DEFAULT 0
                                        CHECK (salvage_value_minor >= 0 AND salvage_value_minor < cost_minor),
    -- v9：折舊方法（預設直線法；方法變更歷程見 depreciation_method_history）
    depreciation_method                 TEXT    NOT NULL DEFAULT 'STRAIGHT_LINE',
    -- v10：用量型方法預估總量持久化（生產數量法用 estimated_total_units、
    -- 工作時間法用 estimated_total_hours；非用量型或尚未設定時為 NULL）
    estimated_total_units               INTEGER CHECK (estimated_total_units IS NULL OR estimated_total_units > 0),
    estimated_total_hours               INTEGER CHECK (estimated_total_hours IS NULL OR estimated_total_hours > 0),
    accumulated_depreciation_account_code TEXT  NOT NULL,
    depreciation_expense_account_code   TEXT    NOT NULL,
    start_date                          TEXT    NOT NULL,
    status                              TEXT    NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','DISPOSED','RETIRED')),
    -- v5：處分／報廢紀錄（僅於狀態變更時填寫；報廢時 disposal_proceeds_minor 記 0）
    disposal_date                       TEXT,
    disposal_proceeds_minor             INTEGER,
    retired_date                        TEXT,
    disposal_voucher_id                 INTEGER REFERENCES vouchers(id)
);

-- ========== 2. 會計期間 ==========
CREATE TABLE IF NOT EXISTS fiscal_periods (
    id       INTEGER PRIMARY KEY AUTOINCREMENT,
    year     INTEGER NOT NULL,
    month    INTEGER NOT NULL CHECK (month BETWEEN 1 AND 12),
    status   TEXT    NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN','CLOSED')),
    UNIQUE (year, month)
);

-- ========== 2b. 使用者簽名圖檔（v14，K 批；v15 區段 3 L5 銷毀標記） ==========
-- 每位使用者一張簽名圖（PNG/JPEG，服務層驗證 magic bytes／大小／尺寸）；
-- 更換保留舊版本（version 遞增、UNIQUE(username, version)），列不可
-- UPDATE／DELETE——唯一例外為 L5 一次性銷毀標記（destroyed_at／
-- destroyed_by／destruction_batch_id 由 NULL 轉為已銷毀，其餘欄位
-- 必須逐字不變，trigger 強制；版本列不物理刪除，比照附件／保管）。
-- 圖檔存於 attachments/<帳套>/signatures/<使用者>/，
-- 以 SHA-256＋HMAC-SHA256（外部 keystore，沿用附件機制）防竄改。
-- 內部簽核圖檔，不是政府 CA 電子簽章、不具電子簽章法效力。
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
    -- v15 區段 3（L5）：銷毀標記（未被傳票引用之版本經雙人批次銷毀後
    -- 標記，圖檔覆寫刪除、版本列保留追溯；三欄皆 NULL＝未銷毀）
    destroyed_at TEXT,
    destroyed_by TEXT,
    destruction_batch_id TEXT,
    UNIQUE (username, version)
);
CREATE INDEX IF NOT EXISTS idx_user_signatures_username ON user_signatures(username);

CREATE TRIGGER IF NOT EXISTS trg_user_signatures_no_update
BEFORE UPDATE ON user_signatures
WHEN NOT (
    OLD.destroyed_at IS NULL AND OLD.destroyed_by IS NULL
    AND OLD.destruction_batch_id IS NULL
    AND NEW.destroyed_at IS NOT NULL AND NEW.destroyed_by IS NOT NULL
    AND NEW.destruction_batch_id IS NOT NULL
    AND NEW.id = OLD.id AND NEW.username = OLD.username
    AND NEW.version = OLD.version AND NEW.file_name = OLD.file_name
    AND NEW.stored_path = OLD.stored_path
    AND NEW.content_type = OLD.content_type
    AND NEW.file_size = OLD.file_size AND NEW.width = OLD.width
    AND NEW.height = OLD.height AND NEW.sha256_hex = OLD.sha256_hex
    AND NEW.hmac_signature = OLD.hmac_signature
    AND NEW.key_version = OLD.key_version
    AND NEW.uploaded_at = OLD.uploaded_at
)
BEGIN
    SELECT RAISE(ABORT, '簽名圖檔版本紀錄不可修改（僅允許一次性銷毀標記），更換簽名請上傳新版本');
END;

CREATE TRIGGER IF NOT EXISTS trg_user_signatures_no_delete
BEFORE DELETE ON user_signatures
BEGIN
    SELECT RAISE(ABORT, '簽名圖檔版本紀錄不可刪除，舊版本須保留備查');
END;

-- ========== 3. 傳票主檔 ==========
CREATE TABLE IF NOT EXISTS vouchers (
    id           INTEGER PRIMARY KEY AUTOINCREMENT,
    period_id    INTEGER NOT NULL REFERENCES fiscal_periods(id),
    voucher_no   TEXT    NOT NULL,
    voucher_date TEXT    NOT NULL,
    summary      TEXT    NOT NULL,
    -- v9：傳票名稱／種類（如轉帳傳票、收款傳票等；與內部 voucher_type 不同，兩者保留）
    voucher_name TEXT,
    -- v11：公司名稱快照（建立傳票時自 system_meta.company_name 快照寫入，
    -- 公司改名不影響舊傳票；未設定時為空字串，舊傳票由 v11 遷移回填）
    company_name TEXT,
    -- v6 之後由 YearEndSchema.safeAddColumn 執行期追加，v9 正式收進 schema.sql
    --（定義逐字抄自 YearEndSchema；safeAddColumn 保留不動，冪等，不會衝突）
    voucher_type TEXT    NOT NULL DEFAULT 'NORMAL',
    status       TEXT    NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT','POSTED','VOID')),
    preparer     TEXT    NOT NULL,
    reviewer     TEXT,
    -- v14：簽名圖檔快照（K 批）。制單者簽名於建立草稿時快照、審核者
    -- 簽名於過帳時快照（版本識別＋圖檔 SHA-256，同一交易內寫入）；
    -- 未設定簽名圖檔時為 NULL（不阻斷制單／過帳，檢視明示未設定）。
    -- 日後更換簽名不影響已快照傳票；已過帳後受 trg_voucher_no_update
    -- 全面保護。第三簽（APPROVER）維持文字歷程，不做圖檔快照。
    preparer_signature_id INTEGER REFERENCES user_signatures(id),
    preparer_signature_version INTEGER CHECK (preparer_signature_version IS NULL OR preparer_signature_version > 0),
    preparer_signature_sha256 TEXT,
    reviewer_signature_id INTEGER REFERENCES user_signatures(id),
    reviewer_signature_version INTEGER CHECK (reviewer_signature_version IS NULL OR reviewer_signature_version > 0),
    reviewer_signature_sha256 TEXT,
    reversed_id  INTEGER REFERENCES vouchers(id),
    created_at   TEXT    NOT NULL DEFAULT (datetime('now','localtime')),
    posted_at    TEXT,
    UNIQUE (period_id, voucher_no)
);
CREATE INDEX IF NOT EXISTS idx_vouchers_date ON vouchers(voucher_date);
CREATE INDEX IF NOT EXISTS idx_vouchers_status ON vouchers(status);

-- ========== 4. 傳票分錄明細 ==========
CREATE TABLE IF NOT EXISTS voucher_entries (
    id           INTEGER PRIMARY KEY AUTOINCREMENT,
    voucher_id   INTEGER NOT NULL REFERENCES vouchers(id) ON DELETE CASCADE,
    line_no      INTEGER NOT NULL,
    account_id   INTEGER NOT NULL REFERENCES accounts(id),
    memo         TEXT,
    debit_minor  INTEGER NOT NULL DEFAULT 0 CHECK (debit_minor  >= 0),
    credit_minor INTEGER NOT NULL DEFAULT 0 CHECK (credit_minor >= 0),
    CHECK (NOT (debit_minor > 0 AND credit_minor > 0)),
    CHECK (debit_minor + credit_minor > 0),
    UNIQUE (voucher_id, line_no)
);
CREATE INDEX IF NOT EXISTS idx_entries_voucher ON voucher_entries(voucher_id);
CREATE INDEX IF NOT EXISTS idx_entries_account ON voucher_entries(account_id);

-- ========== 5. 審計日誌（schema v4：雜湊鏈 prev_hash/hash，見 AuditDao） ==========
CREATE TABLE IF NOT EXISTS audit_log (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    action      TEXT NOT NULL,
    target      TEXT NOT NULL,
    record_id   INTEGER,
    operator    TEXT,
    old_data    TEXT,
    new_data    TEXT,
    created_at  TEXT NOT NULL DEFAULT (datetime('now','localtime')),
    prev_hash   TEXT NOT NULL DEFAULT 'GENESIS',
    hash        TEXT NOT NULL DEFAULT ''
);

-- ========== 6. FTS5 全文檢索 ==========
CREATE VIRTUAL TABLE IF NOT EXISTS vouchers_fts
USING fts5(summary, voucher_no UNINDEXED, content='vouchers', content_rowid='id', tokenize='trigram');

-- FTS 同步觸發器
CREATE TRIGGER IF NOT EXISTS trg_vouchers_fts_ai AFTER INSERT ON vouchers BEGIN
    INSERT INTO vouchers_fts(rowid, summary, voucher_no) VALUES (new.id, new.summary, new.voucher_no);
END;

CREATE TRIGGER IF NOT EXISTS trg_vouchers_fts_ad AFTER DELETE ON vouchers BEGIN
    INSERT INTO vouchers_fts(vouchers_fts, rowid, summary, voucher_no) VALUES ('delete', old.id, old.summary, old.voucher_no);
END;

CREATE TRIGGER IF NOT EXISTS trg_vouchers_fts_au AFTER UPDATE ON vouchers BEGIN
    INSERT INTO vouchers_fts(vouchers_fts, rowid, summary, voucher_no) VALUES ('delete', old.id, old.summary, old.voucher_no);
    INSERT INTO vouchers_fts(rowid, summary, voucher_no) VALUES (new.id, new.summary, new.voucher_no);
END;

-- ========== 7. 審計與安全觸發器 ==========
-- (1) 已過帳憑證禁止刪除
CREATE TRIGGER IF NOT EXISTS trg_voucher_no_delete
BEFORE DELETE ON vouchers
WHEN OLD.status = 'POSTED'
BEGIN
    SELECT RAISE(ABORT, '已過帳憑證不得刪除，請使用紅字沖銷');
END;

-- (2) 傳票主檔防竄改（已過帳時禁止修改任何欄位；草稿階段過帳時除外）
CREATE TRIGGER IF NOT EXISTS trg_voucher_no_update
BEFORE UPDATE ON vouchers
WHEN OLD.status = 'POSTED'
BEGIN
    SELECT RAISE(ABORT, '已過帳憑證完全唯讀，嚴禁修改任何欄位，請使用紅字沖銷');
END;

-- (3) 傳票狀態機保護：嚴禁從 POSTED 回退到 DRAFT 或 VOID，亦嚴禁從 VOID 復原
CREATE TRIGGER IF NOT EXISTS trg_voucher_status_lock
BEFORE UPDATE OF status ON vouchers
WHEN (OLD.status = 'POSTED' AND NEW.status <> 'POSTED')
  OR (OLD.status = 'VOID' AND NEW.status <> 'VOID')
BEGIN
    SELECT RAISE(ABORT, '違反憑證狀態機規則：已過帳憑證禁止回退或變更狀態');
END;

-- (4) 過帳瞬間強制借貸平衡 + 至少兩筆分錄
CREATE TRIGGER IF NOT EXISTS trg_voucher_balance_on_post
BEFORE UPDATE OF status ON vouchers
WHEN NEW.status = 'POSTED' AND OLD.status = 'DRAFT'
BEGIN
    SELECT CASE WHEN
        (SELECT COALESCE(SUM(debit_minor),0)  FROM voucher_entries WHERE voucher_id = NEW.id)
     <> (SELECT COALESCE(SUM(credit_minor),0) FROM voucher_entries WHERE voucher_id = NEW.id)
    THEN RAISE(ABORT, '借貸不平衡，無法過帳') END;

    SELECT CASE WHEN
        (SELECT COUNT(*) FROM voucher_entries WHERE voucher_id = NEW.id) < 2
    THEN RAISE(ABORT, '複式簿記至少需兩筆分錄') END;
END;

-- (5) 分錄保護：已過帳傳票嚴禁新增分錄
CREATE TRIGGER IF NOT EXISTS trg_entry_no_insert_on_posted
BEFORE INSERT ON voucher_entries
WHEN (SELECT status FROM vouchers WHERE id = NEW.voucher_id) <> 'DRAFT'
BEGIN
    SELECT RAISE(ABORT, '非草稿傳票嚴禁新增分錄');
END;

-- (6) 分錄保護：已過帳傳票嚴禁修改分錄
CREATE TRIGGER IF NOT EXISTS trg_entry_no_update_on_posted
BEFORE UPDATE ON voucher_entries
WHEN (SELECT status FROM vouchers WHERE id = OLD.voucher_id) <> 'DRAFT'
BEGIN
    SELECT RAISE(ABORT, '非草稿傳票嚴禁修改分錄內容');
END;

-- (7) 分錄保護：已過帳傳票嚴禁刪除分錄
CREATE TRIGGER IF NOT EXISTS trg_entry_no_delete_on_posted
BEFORE DELETE ON voucher_entries
WHEN (SELECT status FROM vouchers WHERE id = OLD.voucher_id) <> 'DRAFT'
BEGIN
    SELECT RAISE(ABORT, '非草稿傳票嚴禁刪除分錄');
END;

-- (8) 已結帳期間禁止新增憑證
CREATE TRIGGER IF NOT EXISTS trg_period_locked
BEFORE INSERT ON vouchers
WHEN (SELECT status FROM fiscal_periods WHERE id = NEW.period_id) = 'CLOSED'
BEGIN
    SELECT RAISE(ABORT, '該會計期間已結帳鎖定，不得新增憑證');
END;

-- (8b) v6：已結帳期間禁止將草稿傳票改掛進去（UPDATE OF period_id）。
-- 已過帳傳票另受 trg_voucher_no_update 全面保護；本觸發器針對草稿。
CREATE TRIGGER IF NOT EXISTS trg_period_locked_update
BEFORE UPDATE OF period_id ON vouchers
WHEN (SELECT status FROM fiscal_periods WHERE id = NEW.period_id) = 'CLOSED'
BEGIN
    SELECT RAISE(ABORT, '該會計期間已結帳鎖定，不得將傳票改掛進去');
END;

-- (8c) v6：傳票日期的年月必須與所屬期間的 (year, month) 一致，
-- 防止「1 月傳票掛在 2 月期間」的跨期錯帳。INSERT 與 UPDATE 各一觸發器。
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

-- (9) 審計日誌本身不可被竄改
CREATE TRIGGER IF NOT EXISTS trg_audit_immutable_update
BEFORE UPDATE ON audit_log
BEGIN
    SELECT RAISE(ABORT, '審計日誌為唯讀，禁止修改或刪除');
END;

CREATE TRIGGER IF NOT EXISTS trg_audit_immutable_delete
BEFORE DELETE ON audit_log
BEGIN
    SELECT RAISE(ABORT, '審計日誌為唯讀，禁止修改或刪除');
END;

-- ========== 7a. 服務層延遲建表收納（v9：schema.sql 為單一事實來源） ==========
-- 下列定義逐字抄自各 Service 的 ensure* 建表語句／遷移檔，新鮮資料庫不再依賴
-- Service 啟動順序補表；各 Service 的 ensure* 保留不動（IF NOT EXISTS，冪等）。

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
    voided_at TEXT,
    destroyed_at TEXT,
    destroyed_by TEXT,
    destruction_batch_id TEXT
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
-- 以獨立連線讀寫該庫）；此處收納僅使新鮮帳套資料庫結構完整，不影響授權判斷。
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

-- ========== 7b. v9 驗收改善新物件（與 MIGRATION-v9-acceptance.sql 相同定義） ==========
-- 傳票簽核紀錄（第三簽核人為 APPROVER）
CREATE TABLE IF NOT EXISTS voucher_signatures (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    voucher_id INTEGER NOT NULL REFERENCES vouchers(id),
    signer_name TEXT NOT NULL,
    role TEXT NOT NULL,
    signed_at TEXT NOT NULL,
    UNIQUE(voucher_id, role)
);

-- 憑證保管紀錄與調閱紀錄
-- v12：保管索引作廢更正（H1）——status ACTIVE／VOID、作廢理由／操作者／
-- 時間、supersedes_id 指向被取代的原列；custody_no 僅 ACTIVE 列唯一
-- （partial unique index），作廢後可沿用同一保管編號重登，VOID 列保留備查。
-- v13：保存屆滿實際銷毀（J 批）——status 擴充 DESTROYED，新增
-- destroyed_at／destroyed_by／destruction_batch_id；保管列不物理刪除，
-- 銷毀後標記 DESTROYED 保留歷史，預設查詢僅 ACTIVE。
CREATE TABLE IF NOT EXISTS custody_records (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    voucher_id INTEGER REFERENCES vouchers(id),
    attachment_id INTEGER REFERENCES voucher_attachments(id),
    custodian TEXT NOT NULL,
    storage_location TEXT NOT NULL,
    custody_date TEXT NOT NULL,
    custody_no TEXT NOT NULL,
    notes TEXT,
    created_at TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'VOID', 'DESTROYED')),
    void_reason TEXT,
    voided_by TEXT,
    voided_at TEXT,
    supersedes_id INTEGER REFERENCES custody_records(id),
    destroyed_at TEXT,
    destroyed_by TEXT,
    destruction_batch_id TEXT
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_custody_no_active
    ON custody_records(custody_no) WHERE status = 'ACTIVE';

CREATE TABLE IF NOT EXISTS custody_access_log (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    custody_id INTEGER NOT NULL REFERENCES custody_records(id),
    accessed_by TEXT NOT NULL,
    accessed_at TEXT NOT NULL,
    purpose TEXT
);

-- 備份紀錄與還原演練紀錄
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

-- ========== 7d. v13 保存屆滿實際銷毀（J 批；v15 區段 3 L5 簽名批次；
--   v17 AQ 批帳冊本體銷毀） ==========
-- RETENTION 範圍僅附件檔案與保管索引對應（憑證 5 年），傳票／分錄列
-- 保留；附件與保管紀錄列不物理刪除，標記 DESTROYED 留痕。批次雙人
-- 核准（申請≠核准、執行人≠申請人 L6），執行前自動加密備份（AP 批
-- 起 ZIP bundle 含附件／簽名圖檔），證明不可變並以雜湊鏈串接。
-- L5：batch_type 區分 RETENTION（年度保存屆滿，fiscal_year 為會計
-- 年度）與 SIGNATURE（未被傳票引用之簽名版本，獨立批次不與年度項目
-- 混合，fiscal_year 固定 0 表示無會計年度、不受憑證保存年限閘門
-- 約束，雙人流程／備份／證明不減）；項目類型新增 SIGNATURE。
-- AQ（v17）：batch_type 新增 LEDGER（帳冊本體，BOOK 10 年閘門），
-- item_type 新增 VOUCHER（逐張傳票快照：item_key='V:<傳票id>'、
-- file_name=傳票編號、sha256_hex=傳票＋分錄＋簽核列快照雜湊；
-- voucher_id 刻意留 NULL，避免項目列外鍵阻擋傳票刪除，傳票識別由
-- item_key 與不可變證明明細承載）。執行於單一交易受控停用保護
-- trigger、逐表處置外鍵參照、刪除該年度傳票／分錄後重建 trigger；
-- 銷毀後該年度報表不可再產，僅保留證明、審計鏈與銷毀前備份窗口。
CREATE TABLE IF NOT EXISTS destruction_log (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    data_type TEXT NOT NULL,
    target_ref TEXT NOT NULL,
    reason TEXT NOT NULL,
    approved_by TEXT NOT NULL,
    created_at TEXT NOT NULL DEFAULT (datetime('now','localtime')),
    fiscal_year INTEGER,
    retention_years INTEGER,
    batch_id TEXT NOT NULL DEFAULT 'LEGACY-BATCH',
    record_date TEXT,
    closing_completion_date TEXT,
    status TEXT NOT NULL DEFAULT 'APPROVED_PENDING_EXECUTION'
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_destruction_unique_target
    ON destruction_log (data_type, target_ref);

CREATE TABLE IF NOT EXISTS destruction_batches (
    id TEXT PRIMARY KEY,
    batch_type TEXT NOT NULL DEFAULT 'RETENTION'
        CHECK (batch_type IN ('RETENTION', 'SIGNATURE', 'LEDGER')),
    fiscal_year INTEGER NOT NULL,
    reason TEXT NOT NULL,
    requested_by TEXT NOT NULL,
    requested_at TEXT NOT NULL,
    status TEXT NOT NULL CHECK (status IN
        ('REQUESTED', 'APPROVED', 'EXECUTED', 'PARTIALLY_EXECUTED', 'CANCELLED')),
    approved_by TEXT,
    approved_at TEXT,
    executed_by TEXT,
    executed_at TEXT,
    backup_path TEXT,
    backup_sha256 TEXT
);

CREATE TABLE IF NOT EXISTS destruction_batch_items (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    batch_id TEXT NOT NULL REFERENCES destruction_batches(id),
    item_key TEXT NOT NULL,
    item_type TEXT NOT NULL CHECK (item_type IN ('ATTACHMENT', 'CUSTODY', 'SIGNATURE', 'VOUCHER')),
    attachment_id INTEGER REFERENCES voucher_attachments(id),
    custody_id INTEGER REFERENCES custody_records(id),
    voucher_id INTEGER REFERENCES vouchers(id),
    voucher_date TEXT,
    custody_no TEXT,
    file_name TEXT,
    stored_path TEXT,
    sha256_hex TEXT,
    -- v15 區段 3（L5）：SIGNATURE 項目快照（簽名版本識別；銷毀前
    -- SHA-256 存 sha256_hex、圖檔路徑存 stored_path、檔名存 file_name）
    signature_id INTEGER REFERENCES user_signatures(id),
    signature_username TEXT,
    signature_version INTEGER,
    status TEXT NOT NULL DEFAULT 'PENDING' CHECK (status IN
        ('PENDING', 'DESTROYED', 'FAILED', 'CANCELLED')),
    error_message TEXT,
    destroyed_at TEXT,
    UNIQUE (batch_id, item_key)
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_destruction_item_attachment_open
    ON destruction_batch_items(attachment_id)
    WHERE item_type = 'ATTACHMENT' AND attachment_id IS NOT NULL
    AND status IN ('PENDING', 'FAILED');
CREATE UNIQUE INDEX IF NOT EXISTS idx_destruction_item_custody_open
    ON destruction_batch_items(custody_id)
    WHERE item_type = 'CUSTODY' AND custody_id IS NOT NULL
    AND status IN ('PENDING', 'FAILED');
CREATE UNIQUE INDEX IF NOT EXISTS idx_destruction_item_signature_open
    ON destruction_batch_items(signature_id)
    WHERE item_type = 'SIGNATURE' AND signature_id IS NOT NULL
    AND status IN ('PENDING', 'FAILED');
-- AQ（v17）：VOUCHER 項目 voucher_id 留 NULL（見上），未結唯一性以
-- item_key（'V:<傳票id>'）保證，同一傳票同時僅能存在於一個未結批次。
CREATE UNIQUE INDEX IF NOT EXISTS idx_destruction_item_voucher_open
    ON destruction_batch_items(item_key)
    WHERE item_type = 'VOUCHER'
    AND status IN ('PENDING', 'FAILED');

CREATE TABLE IF NOT EXISTS destruction_certificates (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    batch_id TEXT NOT NULL REFERENCES destruction_batches(id),
    fiscal_year INTEGER NOT NULL,
    requested_by TEXT NOT NULL,
    approved_by TEXT NOT NULL,
    executed_by TEXT NOT NULL,
    executed_at TEXT NOT NULL,
    backup_path TEXT,
    backup_sha256 TEXT,
    result_status TEXT NOT NULL CHECK (result_status IN ('EXECUTED', 'PARTIALLY_EXECUTED')),
    destroyed_count INTEGER NOT NULL,
    failed_count INTEGER NOT NULL,
    details TEXT NOT NULL,
    prev_hash TEXT NOT NULL DEFAULT 'GENESIS',
    hash TEXT NOT NULL DEFAULT ''
);
CREATE TRIGGER IF NOT EXISTS trg_destruction_cert_immutable_update
BEFORE UPDATE ON destruction_certificates
BEGIN
    SELECT RAISE(ABORT, '銷毀證明為唯讀，禁止修改');
END;
CREATE TRIGGER IF NOT EXISTS trg_destruction_cert_immutable_delete
BEFORE DELETE ON destruction_certificates
BEGIN
    SELECT RAISE(ABORT, '銷毀證明為唯讀，禁止刪除');
END;

-- 遷移版本稽核表（DbManager 每次執行 schema 遷移時寫入一筆）
CREATE TABLE IF NOT EXISTS schema_migrations (
    version INTEGER PRIMARY KEY,
    applied_at TEXT NOT NULL,
    operator TEXT
);

-- 折舊方法變更歷程
CREATE TABLE IF NOT EXISTS depreciation_method_history (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    asset_code TEXT NOT NULL,
    old_method TEXT,
    new_method TEXT NOT NULL,
    effective_date TEXT NOT NULL,
    operator TEXT NOT NULL,
    created_at TEXT NOT NULL
);

-- 財務報表附註（content 為「說明」欄位值，舊自由文字零改寫對應；
-- note_type 含 L 批新增 OTHER_COMPREHENSIVE_INCOME 其他綜合損益）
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

-- 附註結構化欄位值（v15，L 批；與 MIGRATION-v15-batch-l.sql 區段 1 相同定義）。
-- 非「說明」欄位值存此子表：金額 value_minor（分）、其餘 value_text（正規化文字）；
-- 列不可 UPDATE／DELETE，與附註版本同為不可變紀錄。欄位定義為系統欄位設計，
-- 參考 EAS 附註揭露常見項目，不宣稱為法規要求。
CREATE TABLE IF NOT EXISTS report_note_fields (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    note_id INTEGER NOT NULL REFERENCES report_notes(id),
    field_key TEXT NOT NULL,
    field_type TEXT NOT NULL CHECK (field_type IN ('TEXT','LONG_TEXT','AMOUNT','DATE','RATIO','INTEGER')),
    value_text TEXT,
    value_minor INTEGER,
    UNIQUE(note_id, field_key),
    CHECK ((field_type = 'AMOUNT' AND value_minor IS NOT NULL AND value_text IS NULL)
        OR (field_type <> 'AMOUNT' AND value_text IS NOT NULL AND value_minor IS NULL))
);
CREATE INDEX IF NOT EXISTS idx_report_note_fields_note ON report_note_fields(note_id);

CREATE TRIGGER IF NOT EXISTS trg_report_note_fields_no_update
BEFORE UPDATE ON report_note_fields
BEGIN
    SELECT RAISE(ABORT, '附註欄位值不可修改，編輯請儲存新版本');
END;

CREATE TRIGGER IF NOT EXISTS trg_report_note_fields_no_delete
BEFORE DELETE ON report_note_fields
BEGIN
    SELECT RAISE(ABORT, '附註欄位值不可刪除，舊版本須保留備查');
END;

-- 版本化稅率
CREATE TABLE IF NOT EXISTS tax_rate_versions (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    tax_type TEXT NOT NULL,
    rate REAL NOT NULL,
    effective_date TEXT NOT NULL,
    fiscal_year INTEGER,
    note TEXT,
    UNIQUE(tax_type, rate, effective_date)
);

-- 法規版本登記（現行已查證規則登記為 v1；絕對不要發明條文內容）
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

-- ========== 7c. v10 用量型折舊（與 MIGRATION-v10-usage-depreciation.sql 相同定義；
--   v12 用量作廢更正欄位與 partial unique 見下） ==========
-- 每月用量歷史：生產數量法／工作時間法逐月實際用量。usage_amount 與
-- estimated_total 以 TEXT 存 BigDecimal 十進位字串（不用 REAL，避免浮點誤差）；
-- period_year_month 為折舊月份（YYYY-MM，與每月折舊草稿日期年月一致）；
-- 同一資產同一月份僅一筆有效列（v12 partial unique，僅 ACTIVE 列唯一，
-- 作廢後可重登）。estimated_total 為登錄／提列當下之預估總量快照
-- （主檔 estimated_total_units／hours 為現行估計）。
-- v12：用量作廢更正（H3）——status ACTIVE／VOID、作廢理由／操作者／時間、
-- supersedes_id 指向被取代的原列；理論重算僅計 ACTIVE 列。
CREATE TABLE IF NOT EXISTS depreciation_usage_history (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    asset_code TEXT NOT NULL,
    period_year_month TEXT NOT NULL,
    usage_amount TEXT NOT NULL,
    estimated_total TEXT,
    voucher_id INTEGER REFERENCES vouchers(id),
    operator TEXT NOT NULL,
    created_at TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'VOID')),
    void_reason TEXT,
    voided_by TEXT,
    voided_at TEXT,
    supersedes_id INTEGER REFERENCES depreciation_usage_history(id)
);
CREATE INDEX IF NOT EXISTS idx_dep_usage_asset_period
    ON depreciation_usage_history(asset_code, period_year_month);
CREATE UNIQUE INDEX IF NOT EXISTS idx_dep_usage_asset_period_active
    ON depreciation_usage_history(asset_code, period_year_month) WHERE status = 'ACTIVE';

-- 用量歷史不可竄改：僅允許 (a) voucher_id 由 NULL 補連結至折舊草稿
-- （其餘欄位含 v12 作廢欄位不變），或 (b) v12 作廢標記：status
-- ACTIVE → VOID 且 void_reason／voided_by／voided_at 由 NULL 填入
-- （其餘欄位不變）；其他 UPDATE 與刪除一律禁止（更正用量以作廢重登
-- 處理，不得改寫歷史數值）。
CREATE TRIGGER IF NOT EXISTS trg_dep_usage_immutable_update
BEFORE UPDATE ON depreciation_usage_history
WHEN NOT (
  (OLD.voucher_id IS NULL AND NEW.voucher_id IS NOT NULL
   AND NEW.asset_code = OLD.asset_code
   AND NEW.period_year_month = OLD.period_year_month
   AND NEW.usage_amount = OLD.usage_amount
   AND NEW.estimated_total IS OLD.estimated_total
   AND NEW.operator = OLD.operator
   AND NEW.created_at = OLD.created_at
   AND NEW.status = OLD.status
   AND NEW.void_reason IS OLD.void_reason
   AND NEW.voided_by IS OLD.voided_by
   AND NEW.voided_at IS OLD.voided_at
   AND NEW.supersedes_id IS OLD.supersedes_id)
  OR
  (OLD.status = 'ACTIVE' AND NEW.status = 'VOID'
   AND OLD.void_reason IS NULL AND NEW.void_reason IS NOT NULL
   AND OLD.voided_by IS NULL AND NEW.voided_by IS NOT NULL
   AND OLD.voided_at IS NULL AND NEW.voided_at IS NOT NULL
   AND NEW.asset_code = OLD.asset_code
   AND NEW.period_year_month = OLD.period_year_month
   AND NEW.usage_amount = OLD.usage_amount
   AND NEW.estimated_total IS OLD.estimated_total
   AND NEW.voucher_id IS OLD.voucher_id
   AND NEW.operator = OLD.operator
   AND NEW.created_at = OLD.created_at
   AND NEW.supersedes_id IS OLD.supersedes_id)
)
BEGIN
    SELECT RAISE(ABORT, '折舊用量歷史為唯讀，禁止修改');
END;

CREATE TRIGGER IF NOT EXISTS trg_dep_usage_immutable_delete
BEFORE DELETE ON depreciation_usage_history
BEGIN
    SELECT RAISE(ABORT, '折舊用量歷史為唯讀，禁止刪除');
END;

-- v9 種子資料：版本化稅率（INSERT ... WHERE NOT EXISTS，冪等）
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

-- L4 種子資料（schema v15 區段 2）：各類所得扣繳率版本化（居住者與非居住者；
-- 股利居住者 0% 不登記、非居住者沿用上方 DIV_NONRES）。值沿用改版前程式
-- 寫死值，生效日 2010-01-01 為種子基準日（比照 DIV_NONRES 種子）、非法規
-- 施行日主張；實際申報前須核對現行法規（INTERNAL_ESTIMATE_ONLY）。
-- INSERT ... WHERE NOT EXISTS，冪等。
INSERT INTO tax_rate_versions (tax_type, rate, effective_date, fiscal_year, note)
SELECT 'WH_SALARY_RES', 0.05, '2010-01-01', NULL, '薪資所得居住者扣繳 5%（L4 種子：值沿用既有程式寫死值，生效日為種子基準日、非法規施行日主張；實際申報前須核對現行法規，INTERNAL_ESTIMATE_ONLY）'
WHERE NOT EXISTS (SELECT 1 FROM tax_rate_versions WHERE tax_type = 'WH_SALARY_RES' AND rate = 0.05 AND effective_date = '2010-01-01');

INSERT INTO tax_rate_versions (tax_type, rate, effective_date, fiscal_year, note)
SELECT 'WH_SALARY_NONRES', 0.18, '2010-01-01', NULL, '薪資所得非居住者扣繳 18%（L4 種子：值沿用既有程式寫死值，生效日為種子基準日、非法規施行日主張；實際申報前須核對現行法規，INTERNAL_ESTIMATE_ONLY）'
WHERE NOT EXISTS (SELECT 1 FROM tax_rate_versions WHERE tax_type = 'WH_SALARY_NONRES' AND rate = 0.18 AND effective_date = '2010-01-01');

INSERT INTO tax_rate_versions (tax_type, rate, effective_date, fiscal_year, note)
SELECT 'WH_RENT_RES', 0.10, '2010-01-01', NULL, '租金所得居住者扣繳 10%（L4 種子：值沿用既有程式寫死值，生效日為種子基準日、非法規施行日主張；實際申報前須核對現行法規，INTERNAL_ESTIMATE_ONLY）'
WHERE NOT EXISTS (SELECT 1 FROM tax_rate_versions WHERE tax_type = 'WH_RENT_RES' AND rate = 0.10 AND effective_date = '2010-01-01');

INSERT INTO tax_rate_versions (tax_type, rate, effective_date, fiscal_year, note)
SELECT 'WH_RENT_NONRES', 0.20, '2010-01-01', NULL, '租金所得非居住者扣繳 20%（L4 種子：值沿用既有程式寫死值，生效日為種子基準日、非法規施行日主張；實際申報前須核對現行法規，INTERNAL_ESTIMATE_ONLY）'
WHERE NOT EXISTS (SELECT 1 FROM tax_rate_versions WHERE tax_type = 'WH_RENT_NONRES' AND rate = 0.20 AND effective_date = '2010-01-01');

INSERT INTO tax_rate_versions (tax_type, rate, effective_date, fiscal_year, note)
SELECT 'WH_PROFESSIONAL_RES', 0.10, '2010-01-01', NULL, '執行業務所得居住者扣繳 10%（L4 種子：值沿用既有程式寫死值，生效日為種子基準日、非法規施行日主張；實際申報前須核對現行法規，INTERNAL_ESTIMATE_ONLY）'
WHERE NOT EXISTS (SELECT 1 FROM tax_rate_versions WHERE tax_type = 'WH_PROFESSIONAL_RES' AND rate = 0.10 AND effective_date = '2010-01-01');

INSERT INTO tax_rate_versions (tax_type, rate, effective_date, fiscal_year, note)
SELECT 'WH_PROFESSIONAL_NONRES', 0.20, '2010-01-01', NULL, '執行業務所得非居住者扣繳 20%（L4 種子：值沿用既有程式寫死值，生效日為種子基準日、非法規施行日主張；實際申報前須核對現行法規，INTERNAL_ESTIMATE_ONLY）'
WHERE NOT EXISTS (SELECT 1 FROM tax_rate_versions WHERE tax_type = 'WH_PROFESSIONAL_NONRES' AND rate = 0.20 AND effective_date = '2010-01-01');

INSERT INTO tax_rate_versions (tax_type, rate, effective_date, fiscal_year, note)
SELECT 'WH_ROYALTY_RES', 0.10, '2010-01-01', NULL, '權利金所得居住者扣繳 10%（L4 種子：值沿用既有程式寫死值，生效日為種子基準日、非法規施行日主張；實際申報前須核對現行法規，INTERNAL_ESTIMATE_ONLY）'
WHERE NOT EXISTS (SELECT 1 FROM tax_rate_versions WHERE tax_type = 'WH_ROYALTY_RES' AND rate = 0.10 AND effective_date = '2010-01-01');

INSERT INTO tax_rate_versions (tax_type, rate, effective_date, fiscal_year, note)
SELECT 'WH_ROYALTY_NONRES', 0.20, '2010-01-01', NULL, '權利金所得非居住者扣繳 20%（L4 種子：值沿用既有程式寫死值，生效日為種子基準日、非法規施行日主張；實際申報前須核對現行法規，INTERNAL_ESTIMATE_ONLY）'
WHERE NOT EXISTS (SELECT 1 FROM tax_rate_versions WHERE tax_type = 'WH_ROYALTY_NONRES' AND rate = 0.20 AND effective_date = '2010-01-01');

INSERT INTO tax_rate_versions (tax_type, rate, effective_date, fiscal_year, note)
SELECT 'WH_COMMISSION_RES', 0.10, '2010-01-01', NULL, '佣金所得居住者扣繳 10%（L4 種子：值沿用既有程式寫死值，生效日為種子基準日、非法規施行日主張；實際申報前須核對現行法規，INTERNAL_ESTIMATE_ONLY）'
WHERE NOT EXISTS (SELECT 1 FROM tax_rate_versions WHERE tax_type = 'WH_COMMISSION_RES' AND rate = 0.10 AND effective_date = '2010-01-01');

INSERT INTO tax_rate_versions (tax_type, rate, effective_date, fiscal_year, note)
SELECT 'WH_COMMISSION_NONRES', 0.20, '2010-01-01', NULL, '佣金所得非居住者扣繳 20%（L4 種子：值沿用既有程式寫死值，生效日為種子基準日、非法規施行日主張；實際申報前須核對現行法規，INTERNAL_ESTIMATE_ONLY）'
WHERE NOT EXISTS (SELECT 1 FROM tax_rate_versions WHERE tax_type = 'WH_COMMISSION_NONRES' AND rate = 0.20 AND effective_date = '2010-01-01');

INSERT INTO tax_rate_versions (tax_type, rate, effective_date, fiscal_year, note)
SELECT 'WH_INTEREST_RES', 0.10, '2010-01-01', NULL, '利息所得居住者扣繳 10%（L4 種子：值沿用既有程式寫死值，生效日為種子基準日、非法規施行日主張；實際申報前須核對現行法規，INTERNAL_ESTIMATE_ONLY）'
WHERE NOT EXISTS (SELECT 1 FROM tax_rate_versions WHERE tax_type = 'WH_INTEREST_RES' AND rate = 0.10 AND effective_date = '2010-01-01');

INSERT INTO tax_rate_versions (tax_type, rate, effective_date, fiscal_year, note)
SELECT 'WH_INTEREST_NONRES', 0.20, '2010-01-01', NULL, '利息所得非居住者扣繳 20%（L4 種子：值沿用既有程式寫死值，生效日為種子基準日、非法規施行日主張；實際申報前須核對現行法規，INTERNAL_ESTIMATE_ONLY）'
WHERE NOT EXISTS (SELECT 1 FROM tax_rate_versions WHERE tax_type = 'WH_INTEREST_NONRES' AND rate = 0.20 AND effective_date = '2010-01-01');

INSERT INTO tax_rate_versions (tax_type, rate, effective_date, fiscal_year, note)
SELECT 'WH_COMPETITION_PRIZE_RES', 0.10, '2010-01-01', NULL, '競技競賽獎金居住者扣繳 10%（L4 種子：值沿用既有程式寫死值，生效日為種子基準日、非法規施行日主張；實際申報前須核對現行法規，INTERNAL_ESTIMATE_ONLY）'
WHERE NOT EXISTS (SELECT 1 FROM tax_rate_versions WHERE tax_type = 'WH_COMPETITION_PRIZE_RES' AND rate = 0.10 AND effective_date = '2010-01-01');

INSERT INTO tax_rate_versions (tax_type, rate, effective_date, fiscal_year, note)
SELECT 'WH_COMPETITION_PRIZE_NONRES', 0.20, '2010-01-01', NULL, '競技競賽獎金非居住者扣繳 20%（L4 種子：值沿用既有程式寫死值，生效日為種子基準日、非法規施行日主張；實際申報前須核對現行法規，INTERNAL_ESTIMATE_ONLY）'
WHERE NOT EXISTS (SELECT 1 FROM tax_rate_versions WHERE tax_type = 'WH_COMPETITION_PRIZE_NONRES' AND rate = 0.20 AND effective_date = '2010-01-01');

INSERT INTO tax_rate_versions (tax_type, rate, effective_date, fiscal_year, note)
SELECT 'WH_RETIREMENT_SEVERANCE_RES', 0.06, '2010-01-01', NULL, '退職所得居住者扣繳 6%（L4 種子：值沿用既有程式寫死值，生效日為種子基準日、非法規施行日主張；實際申報前須核對現行法規，INTERNAL_ESTIMATE_ONLY）'
WHERE NOT EXISTS (SELECT 1 FROM tax_rate_versions WHERE tax_type = 'WH_RETIREMENT_SEVERANCE_RES' AND rate = 0.06 AND effective_date = '2010-01-01');

INSERT INTO tax_rate_versions (tax_type, rate, effective_date, fiscal_year, note)
SELECT 'WH_RETIREMENT_SEVERANCE_NONRES', 0.18, '2010-01-01', NULL, '退職所得非居住者扣繳 18%（L4 種子：值沿用既有程式寫死值，生效日為種子基準日、非法規施行日主張；實際申報前須核對現行法規，INTERNAL_ESTIMATE_ONLY）'
WHERE NOT EXISTS (SELECT 1 FROM tax_rate_versions WHERE tax_type = 'WH_RETIREMENT_SEVERANCE_NONRES' AND rate = 0.18 AND effective_date = '2010-01-01');

-- v9 種子資料：法規版本登記（INSERT OR IGNORE，UNIQUE(regulation_name, version)）
-- R 批（schema v16）：2026-07-03 商業會計處理準則修正已依官方本文登記為
-- 該準則 v2（見下與 MIGRATION-v16-contract-accounts.sql，兩處內容一致）。
-- 新鮮庫 v1 種子敘述更新為已登記 v2 之事實；既有帳套 v1 列不改寫（遷移
-- 只新增 v2 列，v1 舊敘述保留為歷史）。法規版本標籤不驅動程式邏輯：
-- currentVersion 取生效日最晚者，v2 登記後即為現行標籤（2028 施行前亦同）。
INSERT OR IGNORE INTO regulation_versions (regulation_name, version, effective_date, applicable_year, policy_version, transition_note) VALUES
('商業會計法', 'v1', '2026-01-01', 2026, 'v1', '現行已查證規則登記為 v1；2026-07-03 商業會計處理準則修正已依官方本文登記為該準則 v2（R 批，schema v16）'),
('商業會計處理準則', 'v1', '2026-01-01', 2026, 'v1', '現行已查證規則登記為 v1；2026-07-03 商業會計處理準則修正已依官方本文登記為該準則 v2（R 批，schema v16）'),
('營業稅法', 'v1', '2026-01-01', 2026, 'v1', '現行已查證規則登記為 v1；2026-07-03 商業會計處理準則修正已依官方本文登記為該準則 v2（R 批，schema v16）'),
('電子會計資料處理辦法', 'v1', '2026-01-01', 2026, 'v1', '現行已查證規則登記為 v1；2026-07-03 商業會計處理準則修正已依官方本文登記為該準則 v2（R 批，schema v16）'),
('商業會計處理準則', 'v2', '2028-01-01', 2026, 'v2', '[[transition:v1;change_type=AMENDMENT;applicable_year=2026;source_ref=57aT5r-f6YOo57aT5ZWG5a2X56ysMTE1NjgwMDEwMjDomZ_ku6TvvJvlhajlnIvms5Xopo_os4fmlpnluqsgcGNvZGU9SjAwODAwMTA]]
2026-07-03 修正第15、25、26、33～35、45條，2028-01-01 施行，得自願自 2026 會計年度提前適用。第15條新增合約資產（已移轉商品或勞務予客戶、未具無條件收取對價之權利，應評估無法收回金額並提列備抵呆帳），應收帳款改為無條件收取對價之權利；第25條新增合約負債（已收取或已可收取對價而須移轉商品或勞務予客戶之義務），預收款項縮小為不屬於合約負債之預收部分；第33～35條收入、成本、費用改以移轉商品或勞務表述。法規版本標籤不驅動程式邏輯：currentVersion 取生效日最晚者，本列登記後即為現行標籤（2028 施行前亦同），程式行為不因標籤自動切換。');

-- ========== 8. 預設標準會計科目種子資料 ==========
-- v8 新增（port 自 r13）：1103 零用金、1104 約當現金（CURRENT）、
-- 2123 應付設備款（CURRENT）、2201 長期借款（NON_CURRENT；22xx 依 v4 回填規則為非流動）。
INSERT OR IGNORE INTO accounts (code, name, type, normal_side, is_leaf, enabled, classification) VALUES
('1101', '庫存現金', 'ASSET', 'DEBIT', 1, 1, 'CURRENT'),
('1102', '銀行存款', 'ASSET', 'DEBIT', 1, 1, 'CURRENT'),
('1103', '零用金', 'ASSET', 'DEBIT', 1, 1, 'CURRENT'),
('1104', '約當現金', 'ASSET', 'DEBIT', 1, 1, 'CURRENT'),
('1122', '應收帳款', 'ASSET', 'DEBIT', 1, 1, 'CURRENT'),
('1141', '預付款項', 'ASSET', 'DEBIT', 1, 1, 'CURRENT'),
('1201', '存貨', 'ASSET', 'DEBIT', 1, 1, 'CURRENT'),
('1401', '不動產、廠房及設備', 'ASSET', 'DEBIT', 1, 1, 'NON_CURRENT'),
('2101', '短期借款', 'LIABILITY', 'CREDIT', 1, 1, 'CURRENT'),
('2121', '應付票據', 'LIABILITY', 'CREDIT', 1, 1, 'CURRENT'),
('2122', '應付帳款', 'LIABILITY', 'CREDIT', 1, 1, 'CURRENT'),
('2123', '應付設備款', 'LIABILITY', 'CREDIT', 1, 1, 'CURRENT'),
('2124', '應付薪資', 'LIABILITY', 'CREDIT', 1, 1, 'CURRENT'),
('2125', '應付稅捐', 'LIABILITY', 'CREDIT', 1, 1, 'CURRENT'),
('2201', '長期借款', 'LIABILITY', 'CREDIT', 1, 1, 'NON_CURRENT'),
('3101', '普通股股本', 'EQUITY', 'CREDIT', 1, 1, NULL),
('3201', '資本公積', 'EQUITY', 'CREDIT', 1, 1, NULL),
('3301', '保留盈餘', 'EQUITY', 'CREDIT', 1, 1, NULL),
('3302', '本期損益', 'EQUITY', 'CREDIT', 1, 1, NULL),
('4101', '銷貨收入', 'REVENUE', 'CREDIT', 1, 1, NULL),
('4102', '勞務收入', 'REVENUE', 'CREDIT', 1, 1, NULL),
('4201', '其他營業收入', 'REVENUE', 'CREDIT', 1, 1, NULL),
('5101', '銷貨成本', 'EXPENSE', 'DEBIT', 1, 1, NULL),
('5201', '薪資支出', 'EXPENSE', 'DEBIT', 1, 1, NULL),
('5202', '租金支出', 'EXPENSE', 'DEBIT', 1, 1, NULL),
('5203', '水電瓦斯費', 'EXPENSE', 'DEBIT', 1, 1, NULL),
('5204', '郵電費', 'EXPENSE', 'DEBIT', 1, 1, NULL),
('5205', '差旅費', 'EXPENSE', 'DEBIT', 1, 1, NULL),
('5206', '文具用品', 'EXPENSE', 'DEBIT', 1, 1, NULL),
('5207', '稅捐', 'EXPENSE', 'DEBIT', 1, 1, NULL),
('5208', '折舊費用', 'EXPENSE', 'DEBIT', 1, 1, NULL),
('5301', '雜項支出', 'EXPENSE', 'DEBIT', 1, 1, NULL),
-- ========== v4（稅務＋科目階層化）新增科目：僅新增，28 筆原有科目一字未動 ==========
-- 統制（非末級）科目：is_leaf=0，不得直接記帳（VoucherService.validateAccountsUsable 攔截）
('1100', '流動資產', 'ASSET', 'DEBIT', 0, 1, 'CURRENT'),
('1120', '應收帳款（統制）', 'ASSET', 'DEBIT', 0, 1, 'CURRENT'),
('1200', '存貨（統制）', 'ASSET', 'DEBIT', 0, 1, 'CURRENT'),
('1500', '不動產、廠房及設備（統制）', 'ASSET', 'DEBIT', 0, 1, 'NON_CURRENT'),
('1700', '無形資產（統制）', 'ASSET', 'DEBIT', 0, 1, 'NON_CURRENT'),
('2120', '應付稅捐（統制）', 'LIABILITY', 'CREDIT', 0, 1, 'CURRENT'),
('6100', '製造成本（統制）', 'EXPENSE', 'DEBIT', 0, 1, NULL),
-- 末級科目：營業稅相關
('1142', '進項稅額', 'ASSET', 'DEBIT', 1, 1, 'CURRENT'),
('1143', '留抵稅額', 'ASSET', 'DEBIT', 1, 1, 'CURRENT'),
('1144', '預付租金', 'ASSET', 'DEBIT', 1, 1, 'CURRENT'),
('1145', '預付保險費', 'ASSET', 'DEBIT', 1, 1, 'CURRENT'),
('1146', '暫付款', 'ASSET', 'DEBIT', 1, 1, 'CURRENT'),
('2126', '銷項稅額', 'LIABILITY', 'CREDIT', 1, 1, 'CURRENT'),
('2127', '應付營業稅', 'LIABILITY', 'CREDIT', 1, 1, 'CURRENT'),
('2128', '應付所得稅', 'LIABILITY', 'CREDIT', 1, 1, 'CURRENT'),
('2129', '應付費用', 'LIABILITY', 'CREDIT', 1, 1, 'CURRENT'),
-- 2130 預收款項：R 批起口徑依處理準則第 25 條（2026-07-03 修正）縮小為
-- 不屬於合約負債之預收部分；科目名稱不改，避免行為突變（合約負債見 2135）。
('2130', '預收款項', 'LIABILITY', 'CREDIT', 1, 1, 'CURRENT'),
-- 末級科目：備抵／累計折舊／累計攤銷（抵減科目，正常方向為貸方）
('1123', '備抵呆帳', 'ASSET', 'CREDIT', 1, 1, 'CURRENT'),
('1202', '備抵存貨跌價損失', 'ASSET', 'CREDIT', 1, 1, 'CURRENT'),
('1511', '累計折舊—不動產、廠房及設備', 'ASSET', 'CREDIT', 1, 1, 'NON_CURRENT'),
('1512', '累計折舊—運輸設備', 'ASSET', 'CREDIT', 1, 1, 'NON_CURRENT'),
('1701', '電腦軟體', 'ASSET', 'DEBIT', 1, 1, 'NON_CURRENT'),
('1711', '累計攤銷—電腦軟體', 'ASSET', 'CREDIT', 1, 1, 'NON_CURRENT'),
-- 末級科目：所得稅費用、呆帳／攤銷費用、存貨跌價損失
('5102', '存貨跌價損失', 'EXPENSE', 'DEBIT', 1, 1, NULL),
('5209', '所得稅費用', 'EXPENSE', 'DEBIT', 1, 1, NULL),
('5210', '呆帳費用', 'EXPENSE', 'DEBIT', 1, 1, NULL),
('5211', '攤銷費用', 'EXPENSE', 'DEBIT', 1, 1, NULL),
-- 末級科目：6xxx 製造成本
('6101', '製造成本—直接材料', 'EXPENSE', 'DEBIT', 1, 1, NULL),
('6102', '製造成本—直接人工', 'EXPENSE', 'DEBIT', 1, 1, NULL),
('6103', '製造費用', 'EXPENSE', 'DEBIT', 1, 1, NULL),
('6201', '勞務成本', 'EXPENSE', 'DEBIT', 1, 1, NULL),
-- ========== v6（營業外收益及費損）新增科目：處分不動產、廠房及設備損益 ==========
-- 代號依經濟部「商業會計項目表」（104 年 12 月，商業會計法第 27 條）：
-- 720 處分不動產、廠房及設備損益 → 7201 利益（REVENUE）、7202 損失（EXPENSE）。
-- 損益表已將 7xxx 歸類為營業外收支（ReportDao.isNonOperatingCode）。
('7201', '處分不動產、廠房及設備利益', 'REVENUE', 'CREDIT', 1, 1, NULL),
('7202', '處分不動產、廠房及設備損失', 'EXPENSE', 'DEBIT', 1, 1, NULL),
-- ========== v9（其他綜合損益）新增科目：OCI 權益類科目 ==========
('3401', '未實現評價損益', 'EQUITY', 'CREDIT', 1, 1, NULL),
('3402', '國外營運機構財務報表換算之兌換差額', 'EQUITY', 'CREDIT', 1, 1, NULL),
('3403', '確定福利計畫再衡量數', 'EQUITY', 'CREDIT', 1, 1, NULL),
-- ========== v16（R 批，商業會計處理準則 2026-07-03 修正）新增科目 ==========
-- 1125 合約資產（第 15 條流動資產：已移轉商品或勞務予客戶、未具無條件
-- 收取對價之權利，應評估無法收回金額並提列備抵呆帳）；比照 1122 應收
-- 帳款不掛 parent（1120 統制僅掛 1123 備抵呆帳），最小行為變更。
-- 2135 合約負債（第 25 條流動負債：已收取或已可收取對價而須移轉商品
-- 或勞務予客戶之義務）。科目表 68 → 70 筆。
('1125', '合約資產', 'ASSET', 'DEBIT', 1, 1, 'CURRENT'),
('2135', '合約負債', 'LIABILITY', 'CREDIT', 1, 1, 'CURRENT');

-- ========== v4 階層連結：將新增末級科目掛入統制科目 ==========
-- 注意：原有 28 筆科目之 parent_id 刻意保持 NULL（不重新掛接），以免改變既有
-- 餘額、報表與測試行為；新科目之階層由此處建立。1401 不動產、廠房及設備維持
-- 末級可記帳狀態，不改為統制科目；其累計折舊 1511/1512 改掛 1500 統制科目。
UPDATE accounts SET parent_id = (SELECT id FROM accounts WHERE code = '1120') WHERE code = '1123';
UPDATE accounts SET parent_id = (SELECT id FROM accounts WHERE code = '1200') WHERE code = '1202';
UPDATE accounts SET parent_id = (SELECT id FROM accounts WHERE code = '1500') WHERE code IN ('1511', '1512');
UPDATE accounts SET parent_id = (SELECT id FROM accounts WHERE code = '1700') WHERE code IN ('1701', '1711');
UPDATE accounts SET parent_id = (SELECT id FROM accounts WHERE code = '2120') WHERE code IN ('2126', '2127', '2128');
UPDATE accounts SET parent_id = (SELECT id FROM accounts WHERE code = '6100') WHERE code IN ('6101', '6102', '6103');
