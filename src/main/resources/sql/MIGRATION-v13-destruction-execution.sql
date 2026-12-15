-- ============================================================================
-- MIGRATION-v13-destruction-execution.sql — 保存屆滿實際銷毀（J 批）
-- schema v13（v12 → v13）
-- 適用：aespa1112/JAVA-FINAL，schema_version 12 的既有帳套
-- 執行方式（二擇一）：
--   (1) Java：DbManager.migrateToV13(conn)（冪等執行器：以欄位／表定義
--       守衛判斷 custody_records 是否已是 v13 結構，已是新結構時不重建表、
--       不改寫資料；附件欄位以 ADD COLUMN 守衛補齊；新表／索引／觸發器
--       以 IF NOT EXISTS 補建，可重複執行）
--   (2) sqlite3 手動執行：本檔為 v12 → v13 的一次性腳本，重複執行會因
--       ALTER TABLE ADD COLUMN 重複與 custody 重建而失敗或重置銷毀標記，
--       **不可重跑**；手動執行前必須先在交易外關閉外鍵並包覆交易：
--         PRAGMA foreign_keys = OFF;
--         BEGIN;
--         .read src/main/resources/sql/MIGRATION-v13-destruction-execution.sql
--         PRAGMA foreign_key_check;
--         COMMIT;
--         PRAGMA foreign_keys = ON;
-- 注意：
--   * 銷毀範圍僅附件檔案與保管索引對應關係；傳票列與分錄列（帳冊本體）
--     不刪除、不改寫，試算表與報表歷史不受影響。
--   * voucher_attachments 新增 destroyed_at／destroyed_by／
--     destruction_batch_id；附件紀錄列不物理刪除，銷毀後 status 標記
--     DESTROYED 保留稽核追溯（檔案覆寫後刪除）。
--   * custody_records 重建：status CHECK 擴充 ACTIVE／VOID／DESTROYED，
--     新增 destroyed_at／destroyed_by／destruction_batch_id；既有列與
--     VOID 歷史原值保留，custody_access_log 調閱紀錄不遺失。
--   * destruction_batches／destruction_batch_items：雙人核准狀態機
--     （REQUESTED → APPROVED → EXECUTED／PARTIALLY_EXECUTED，另可
--     CANCELLED）；項目為申請當下清單快照（附件識別、銷毀前雜湊、
--     保管編號），部分失敗如實標記 FAILED，重跑僅處理未銷毀項。
--   * destruction_certificates：每次執行一筆不可變銷毀證明（批次、
--     年度、申請／核准／執行人、時間、執行前備份路徑與雜湊、逐項
--     結果明細、雜湊鏈 prev_hash／hash），trigger 禁止 UPDATE／DELETE。
--   * destruction_log 納入 schema 單一事實來源（既有服務層延遲建表
--     定義逐字收納）；J 批執行附件銷毀時同步寫入／更新為 EXECUTED。
--   * 版本號刻意不由本檔寫入 system_meta：由 DbManager.migrateSchema()
--     在升級交易內統一將 schema_version 寫為 13（失敗即整體回滾）。
--   * 本檔不含 BEGIN/COMMIT：DbManager 已將升級包覆於交易中。
-- ============================================================================

PRAGMA legacy_alter_table = ON;
PRAGMA defer_foreign_keys = ON;

-- ---- 1. 附件銷毀標記欄位（紀錄列保留，status 標記 DESTROYED） ----
ALTER TABLE voucher_attachments ADD COLUMN destroyed_at TEXT;
ALTER TABLE voucher_attachments ADD COLUMN destroyed_by TEXT;
ALTER TABLE voucher_attachments ADD COLUMN destruction_batch_id TEXT;

-- ---- 2. custody_records 重建（status 擴充 DESTROYED＋銷毀標記欄位） ----
DROP TABLE IF EXISTS custody_records_new_v13;
CREATE TABLE custody_records_new_v13 (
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
INSERT INTO custody_records_new_v13
    (id, voucher_id, attachment_id, custodian, storage_location, custody_date,
     custody_no, notes, created_at, status, void_reason, voided_by, voided_at,
     supersedes_id, destroyed_at, destroyed_by, destruction_batch_id)
SELECT id, voucher_id, attachment_id, custodian, storage_location, custody_date,
       custody_no, notes, created_at, status, void_reason, voided_by, voided_at,
       supersedes_id, NULL, NULL, NULL
FROM custody_records;
DROP TABLE custody_records;
ALTER TABLE custody_records_new_v13 RENAME TO custody_records;
CREATE UNIQUE INDEX IF NOT EXISTS idx_custody_no_active
    ON custody_records(custody_no) WHERE status = 'ACTIVE';

-- ---- 3. 銷毀核准紀錄（既有 destruction_log 收納） ----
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

-- ---- 4. 銷毀批次（雙人核准狀態機） ----
CREATE TABLE IF NOT EXISTS destruction_batches (
    id TEXT PRIMARY KEY,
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

-- ---- 5. 銷毀批次項目（申請當下清單快照） ----
CREATE TABLE IF NOT EXISTS destruction_batch_items (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    batch_id TEXT NOT NULL REFERENCES destruction_batches(id),
    item_key TEXT NOT NULL,
    item_type TEXT NOT NULL CHECK (item_type IN ('ATTACHMENT', 'CUSTODY')),
    attachment_id INTEGER REFERENCES voucher_attachments(id),
    custody_id INTEGER REFERENCES custody_records(id),
    voucher_id INTEGER REFERENCES vouchers(id),
    voucher_date TEXT,
    custody_no TEXT,
    file_name TEXT,
    stored_path TEXT,
    sha256_hex TEXT,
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

-- ---- 6. 銷毀證明（每次執行一筆，不可變，雜湊鏈） ----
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

PRAGMA legacy_alter_table = OFF;
