-- ============================================================================
-- MIGRATION-v17-ledger-destruction.sql — AQ 批 schema v17（v16 → v17）
-- 適用：aespa1112/JAVA-FINAL，schema_version 16 的既有帳套
-- 執行方式（二擇一）：
--   (1) Java：DbManager.migrateToV17(conn)（與本檔等價、可重複執行；
--       已是 v17 結構時 Java 執行器僅唯讀檢查、不重建表）
--   (2) sqlite3 <db> < src/main/resources/sql/MIGRATION-v17-ledger-destruction.sql
--       直接執行時請自行包覆交易，並於交易外先 PRAGMA foreign_keys=OFF、
--       交易內 PRAGMA legacy_alter_table=ON 與 defer_foreign_keys=ON，
--       提交前 PRAGMA foreign_key_check 須無違規（比照 SQLite 官方
--       表重建程序；destruction_batch_items 與 destruction_certificates
--       外鍵參照 destruction_batches，legacy_alter_table 使 DROP／RENAME
--       不改寫子表參照名稱）。
-- 內容（AQ 批帳冊本體銷毀，使用者核准升 schema v17）：
--   1. destruction_batches.batch_type CHECK 擴充 LEDGER（帳冊本體
--      銷毀批次，BOOK 10 年閘門；既有 RETENTION／SIGNATURE 不變）。
--      SQLite 無法直接改 CHECK，表重建逐欄複製既有列。
--   2. destruction_batch_items.item_type CHECK 擴充 VOUCHER（逐張
--      傳票快照項目；item_key='V:<傳票id>'、file_name=傳票編號、
--      sha256_hex=銷毀前快照雜湊、voucher_id 留 NULL 避免外鍵阻擋
--      傳票刪除）。表重建逐欄複製既有列。
--   3. 未結 VOUCHER 項目唯一索引（以 item_key 保證同一傳票同時僅
--      存在於一個未結批次），既有三個未結唯一索引重建後補建。
-- 注意：
--   * 只擴充 CHECK 列舉與新增索引：不刪資料、不改寫既有列值、不移除
--     或弱化任何觸發器（destruction_certificates 不可變 trigger 不受
--     本遷移影響；傳票／分錄保護 trigger 不動，僅 AQ 執行交易內受控
--     停用後重建，見 DestructionExecutionService）。
--   * 本檔語句重跑冪等（表重建逐欄複製、索引 IF NOT EXISTS），既有
--     LEDGER／VOUCHER 列亦原樣保留；Java 執行器另以表定義檢查避免
--     無謂重建。
--   * 版本號刻意不由本檔寫入 system_meta：由 DbManager.migrateSchema()
--     在升級交易內統一將 schema_version 寫為 17（失敗即整體回滾）；
--     遷移稽核紀錄（schema_migrations 表＋audit_log）亦由 DbManager 寫入。
--   * 本檔不含 BEGIN/COMMIT：DbManager.migrateSchema() 已將整個
--     v16→v17 升級包覆於交易中。
-- ============================================================================

-- 1. destruction_batches：batch_type CHECK 擴充 LEDGER（表重建，既有列保留）
DROP TABLE IF EXISTS destruction_batches_new_v17;
CREATE TABLE destruction_batches_new_v17 (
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
INSERT INTO destruction_batches_new_v17 (id, batch_type, fiscal_year, reason, requested_by, requested_at, status, approved_by, approved_at, executed_by, executed_at, backup_path, backup_sha256)
SELECT id, batch_type, fiscal_year, reason, requested_by, requested_at, status, approved_by, approved_at, executed_by, executed_at, backup_path, backup_sha256 FROM destruction_batches;
DROP TABLE destruction_batches;
ALTER TABLE destruction_batches_new_v17 RENAME TO destruction_batches;

-- 2. destruction_batch_items：item_type CHECK 擴充 VOUCHER（表重建，既有列保留）
DROP TABLE IF EXISTS destruction_batch_items_new_v17;
CREATE TABLE destruction_batch_items_new_v17 (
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
    signature_id INTEGER REFERENCES user_signatures(id),
    signature_username TEXT,
    signature_version INTEGER,
    status TEXT NOT NULL DEFAULT 'PENDING' CHECK (status IN
        ('PENDING', 'DESTROYED', 'FAILED', 'CANCELLED')),
    error_message TEXT,
    destroyed_at TEXT,
    UNIQUE (batch_id, item_key)
);
INSERT INTO destruction_batch_items_new_v17 (id, batch_id, item_key, item_type, attachment_id, custody_id, voucher_id, voucher_date, custody_no, file_name, stored_path, sha256_hex, signature_id, signature_username, signature_version, status, error_message, destroyed_at)
SELECT id, batch_id, item_key, item_type, attachment_id, custody_id, voucher_id, voucher_date, custody_no, file_name, stored_path, sha256_hex, signature_id, signature_username, signature_version, status, error_message, destroyed_at FROM destruction_batch_items;
DROP TABLE destruction_batch_items;
ALTER TABLE destruction_batch_items_new_v17 RENAME TO destruction_batch_items;

-- 3. 未結項目唯一索引（重建後補建，含 AQ 新增 VOUCHER 以 item_key 唯一）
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
CREATE UNIQUE INDEX IF NOT EXISTS idx_destruction_item_voucher_open
    ON destruction_batch_items(item_key)
    WHERE item_type = 'VOUCHER'
    AND status IN ('PENDING', 'FAILED');
