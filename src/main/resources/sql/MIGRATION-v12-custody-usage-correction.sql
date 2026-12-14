-- ============================================================================
-- MIGRATION-v12-custody-usage-correction.sql — 保管索引／用量歷史作廢更正
-- schema v12（v11 → v12，H 批 H1＋H3 單一遷移）
-- 適用：aespa1112/JAVA-FINAL，schema_version 11 的既有帳套
-- 執行方式（二擇一）：
--   (1) Java：DbManager.migrateToV12(conn)（讀取本檔逐句執行並以逐表守衛
--       判斷是否已是 v12 結構：已是新結構時僅補建索引／更新觸發器定義、
--       不重建表、不改寫資料，故可重複執行；表不存在或僅部分新欄位時
--       由 Java 端以等價定義補建／保留既有作廢欄位重建）
--   (2) sqlite3 手動執行：本檔為 v11 → v12 的一次性重建腳本，重複執行
--       會把已作廢列重置為 ACTIVE，**不可重跑**；手動執行前必須先在
--       交易外關閉外鍵並包覆交易，順序如下：
--         PRAGMA foreign_keys = OFF;
--         BEGIN;
--         .read src/main/resources/sql/MIGRATION-v12-custody-usage-correction.sql
--         PRAGMA foreign_key_check;
--         COMMIT;
--         PRAGMA foreign_keys = ON;
-- 注意：
--   * custody_records：新增 status（ACTIVE／VOID）／void_reason／
--     voided_by／voided_at／supersedes_id；custody_no 的欄位級 UNIQUE
--     改為 partial unique index（僅 ACTIVE 列唯一），作廢後可沿用同一
--     保管編號重登。SQLite 無法以 ALTER 移除欄位級 UNIQUE，故重建表：
--     建新表 → 複製（既有列 status='ACTIVE'）→ 刪舊表 → 更名。
--     custody_access_log 以表名 custody_records 參照主表且 id 原值保留，
--     更名後自動指向新表，調閱紀錄不遺失。重建期間以
--     legacy_alter_table 避免更名改寫其他物件的參照、以
--     defer_foreign_keys 延後外鍵檢查至交易提交（Java 路徑另於交易外
--     關閉 foreign_keys 並於提交前 foreign_key_check）。
--   * depreciation_usage_history：新增相同作廢欄位組；
--     UNIQUE(asset_code, period_year_month) 改為 partial unique index
--     （僅 ACTIVE 列唯一），作廢後可同資產同月份重登；一般索引
--     idx_dep_usage_asset_period 保留。不可變觸發器
--     trg_dep_usage_immutable_update 調整為允許兩種 UPDATE：
--     (a) voucher_id 由 NULL 補連結（其餘欄位含新欄位不變）；
--     (b) 作廢標記 status ACTIVE → VOID 且 void_reason／voided_by／
--     voided_at 由 NULL 填入（其餘欄位不變）。其他 UPDATE 與 DELETE
--     一律拒絕（保護只增不減，僅新增作廢標記例外）。
--   * 版本號刻意不由本檔寫入 system_meta：由 DbManager.migrateSchema()
--     在升級交易內統一將 schema_version 寫為 12（失敗即整體回滾）；
--     遷移稽核紀錄（schema_migrations 表＋audit_log）亦由 DbManager 寫入。
--   * 本檔不含 BEGIN/COMMIT：DbManager 已將升級包覆於交易中。
-- ============================================================================

PRAGMA legacy_alter_table = ON;
PRAGMA defer_foreign_keys = ON;

-- ---- 1. custody_records 重建（v12 定義與 schema.sql §7b 相同） ----
DROP TABLE IF EXISTS custody_records_new_v12;
CREATE TABLE custody_records_new_v12 (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    voucher_id INTEGER REFERENCES vouchers(id),
    attachment_id INTEGER REFERENCES voucher_attachments(id),
    custodian TEXT NOT NULL,
    storage_location TEXT NOT NULL,
    custody_date TEXT NOT NULL,
    custody_no TEXT NOT NULL,
    notes TEXT,
    created_at TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'VOID')),
    void_reason TEXT,
    voided_by TEXT,
    voided_at TEXT,
    supersedes_id INTEGER REFERENCES custody_records(id)
);
INSERT INTO custody_records_new_v12
    (id, voucher_id, attachment_id, custodian, storage_location, custody_date,
     custody_no, notes, created_at, status, void_reason, voided_by, voided_at,
     supersedes_id)
SELECT id, voucher_id, attachment_id, custodian, storage_location, custody_date,
       custody_no, notes, created_at, 'ACTIVE', NULL, NULL, NULL, NULL
FROM custody_records;
DROP TABLE custody_records;
ALTER TABLE custody_records_new_v12 RENAME TO custody_records;
CREATE UNIQUE INDEX IF NOT EXISTS idx_custody_no_active
    ON custody_records(custody_no) WHERE status = 'ACTIVE';

-- ---- 2. depreciation_usage_history 重建（v12 定義與 schema.sql §7c 相同） ----
DROP TABLE IF EXISTS depreciation_usage_history_new_v12;
CREATE TABLE depreciation_usage_history_new_v12 (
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
INSERT INTO depreciation_usage_history_new_v12
    (id, asset_code, period_year_month, usage_amount, estimated_total,
     voucher_id, operator, created_at, status, void_reason, voided_by,
     voided_at, supersedes_id)
SELECT id, asset_code, period_year_month, usage_amount, estimated_total,
       voucher_id, operator, created_at, 'ACTIVE', NULL, NULL, NULL, NULL
FROM depreciation_usage_history;
DROP TABLE depreciation_usage_history;
ALTER TABLE depreciation_usage_history_new_v12 RENAME TO depreciation_usage_history;
CREATE INDEX IF NOT EXISTS idx_dep_usage_asset_period
    ON depreciation_usage_history(asset_code, period_year_month);
CREATE UNIQUE INDEX IF NOT EXISTS idx_dep_usage_asset_period_active
    ON depreciation_usage_history(asset_code, period_year_month) WHERE status = 'ACTIVE';

-- ---- 3. 用量歷史不可變觸發器（新定義：補連結或作廢標記，其餘拒絕） ----
DROP TRIGGER IF EXISTS trg_dep_usage_immutable_update;
CREATE TRIGGER trg_dep_usage_immutable_update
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
DROP TRIGGER IF EXISTS trg_dep_usage_immutable_delete;
CREATE TRIGGER trg_dep_usage_immutable_delete
BEFORE DELETE ON depreciation_usage_history
BEGIN
    SELECT RAISE(ABORT, '折舊用量歷史為唯讀，禁止刪除');
END;

PRAGMA legacy_alter_table = OFF;
