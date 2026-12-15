-- ============================================================================
-- MIGRATION-v15-batch-l.sql — L 批 schema v15（v14 → v15）
-- 適用：aespa1112/JAVA-FINAL，schema_version 14 的既有帳套
-- 執行方式（二擇一）：
--   (1) Java：DbManager.migrateToV15(conn)（與本檔等價、可重複執行）
--   (2) sqlite3 <db> < src/main/resources/sql/MIGRATION-v15-batch-l.sql
-- 結構（L 批後續項目 L3–L6 共用本檔時，於檔尾依序追加新區段，
-- 區段編號遞增；全部語句須冪等——新表／索引／觸發器 IF NOT EXISTS、
-- ALTER TABLE ADD COLUMN 由 DbManager 執行器以 PRAGMA table_info
-- 守衛跳過既有欄位；不得改寫既有區段語意）：
--   區段 1（L1+L2）：附註結構化欄位值子表 report_note_fields
--   區段 2（L4）：各類所得扣繳率版本種子（tax_rate_versions 新 tax_type
--     值 WH_<所得類別>_RES／_NONRES，既有表結構足夠、不改表）
--   區段 3（L5）：簽名圖檔銷毀政策——user_signatures 銷毀標記欄位與
--     不可變 trigger 調整（僅允許一次性銷毀標記）、destruction_batches
--     批次類型、destruction_batch_items 項目類型擴充 SIGNATURE（表
--     重建擴充 CHECK，既有列全數保留）
-- 注意：
--   * 區段 1、2「只含加法」：不改既有欄位定義、不刪資料、不回填。
--     區段 3 含兩處受控調整（L5 披露）：(a) trg_user_signatures_no_update
--     由全面禁止 UPDATE 改為僅允許一次性銷毀標記（destroyed_* 三欄由
--     NULL 轉已銷毀且其餘欄位逐字不變），DELETE 仍全面禁止，保護
--     只增不減；(b) destruction_batch_items 重建以擴充 item_type CHECK
--     納入 SIGNATURE，既有項目列逐欄複製保留、不刪資料。
--   * 已先升 v15（僅區段 1、2）而未跑區段 3 的帳套不會重跑本遷移：
--     DbManager.ensureSignatureDestructionSchema 守衛於開庫
--     （migrateSchema 版本已為 15 時）與銷毀／簽名服務入口冪等補齊
--     區段 3 結構（欄位、trigger、CHECK 重建、索引），與本區段等價。
--     附註「說明」欄位即既有 report_notes.content 本身，舊自由文字
--     資料零改寫直接對應說明欄位（讀取時合成），不另存子表列；
--     其餘結構化欄位值存本子表（金額 value_minor 分、其餘 value_text）。
--   * 附註類型 OTHER_COMPREHENSIVE_INCOME（其他綜合損益，L1）為
--     note_type 文字值的新增列舉，不需 schema 變更。
--   * 欄位定義為系統欄位設計（參考 EAS 附註揭露常見項目），
--     不宣稱為法規要求。
--   * 版本號刻意不由本檔寫入 system_meta：由 DbManager.migrateSchema()
--     在升級交易內統一將 schema_version 寫為 15（失敗即整體回滾）；遷移
--     稽核紀錄（schema_migrations 表＋audit_log）亦由 DbManager 寫入。
--   * 本檔不含 BEGIN/COMMIT：DbManager.migrateSchema() 已將整個 v14→v15
--     升級包覆於交易中；直接以 sqlite3 執行時請自行包覆交易。
-- ============================================================================

-- ---- 區段 1（L1+L2）：附註結構化欄位值子表（列不可改寫／刪除） ----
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

-- ---- 區段 2（L4）：各類所得扣繳率版本種子 ----
-- 既有 tax_rate_versions 結構足夠（新 tax_type 值即可），不改表、不升版。
-- 種子值沿用改版前 TaiwanTaxComplianceService 程式寫死值（薪資 5%／18%、
-- 租金／執行業務／權利金／佣金／利息／競技競賽獎金 10%／20%、退職
-- 6%／18%）；股利非居住者沿用既有 DIV_NONRES 版本，居住者 0% 不扣繳、
-- 版本表費率須大於 0 故不登記。生效日 2010-01-01 為種子基準日（比照
-- DIV_NONRES 種子）、非法規施行日主張；實際申報前須核對現行法規，
-- 試算為 INTERNAL_ESTIMATE_ONLY。查無適用版本時程式退回同值 fallback，
-- 故已先升 v15（區段 1）而未跑本區段的帳套試算結果亦不變；新費率由
-- CHECKER 經 TaxRateVersionService.registerRate 登記（附審計）。
-- 全部 INSERT ... WHERE NOT EXISTS，冪等。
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

-- ---- 區段 3（L5）：簽名圖檔保存／銷毀政策 ----
-- 政策（服務層強制，文件明示）：被任一傳票快照引用（制單／審核
-- snapshot id，含 DRAFT／POSTED／VOID——草稿日後過帳即成已過帳引用，
-- 故一併阻擋）的簽名版本不得銷毀，申請／核准／執行三時點皆檢查；
-- 傳票列本不銷毀，故被引用版本實務上長期保留。未被引用的版本可經
-- J 批雙人批次銷毀（獨立 SIGNATURE 批次，不與年度項目混合；
-- fiscal_year 固定 0 表示無會計年度，不受憑證保存年限屆滿閘門
-- 約束，雙人核准／執行前備份／銷毀證明／審計不減；執行人不得為
-- 申請人，L6）。現行版本可銷毀（離職使用者清理），銷毀後該使用者
-- 視為未設定簽名（不回退舊版），UI 明示警告。使用者離職／停用不
-- 自動刪除簽名，無自動刪除路徑。簽名為內部簽核圖檔，非政府 CA
-- 電子簽章。
ALTER TABLE user_signatures ADD COLUMN destroyed_at TEXT;
ALTER TABLE user_signatures ADD COLUMN destroyed_by TEXT;
ALTER TABLE user_signatures ADD COLUMN destruction_batch_id TEXT;

-- 不可變 trigger 調整（只增不減）：僅允許一次性銷毀標記——
-- destroyed_* 三欄由全 NULL 轉為全非 NULL，且其餘欄位逐字不變；
-- 其餘任何 UPDATE（含第二次標記、改雜湊／路徑／版本）一律拒絕。
DROP TRIGGER IF EXISTS trg_user_signatures_no_update;
CREATE TRIGGER trg_user_signatures_no_update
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

ALTER TABLE destruction_batches ADD COLUMN batch_type TEXT NOT NULL DEFAULT 'RETENTION' CHECK (batch_type IN ('RETENTION', 'SIGNATURE'));
ALTER TABLE destruction_batch_items ADD COLUMN signature_id INTEGER REFERENCES user_signatures(id);
ALTER TABLE destruction_batch_items ADD COLUMN signature_username TEXT;
ALTER TABLE destruction_batch_items ADD COLUMN signature_version INTEGER;

-- item_type CHECK 擴充 SIGNATURE：SQLite 無法直接改 CHECK，表重建
-- 逐欄複製既有列（冪等：重跑時欄位已存在、列原樣保留；索引於
-- 重建後補建）。destruction_batch_items 不被其他表外鍵參照，
-- DROP／RENAME 不影響參照完整性。
DROP TABLE IF EXISTS destruction_batch_items_new_l5;
CREATE TABLE destruction_batch_items_new_l5 (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    batch_id TEXT NOT NULL REFERENCES destruction_batches(id),
    item_key TEXT NOT NULL,
    item_type TEXT NOT NULL CHECK (item_type IN ('ATTACHMENT', 'CUSTODY', 'SIGNATURE')),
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
INSERT INTO destruction_batch_items_new_l5 (id, batch_id, item_key, item_type, attachment_id, custody_id, voucher_id, voucher_date, custody_no, file_name, stored_path, sha256_hex, signature_id, signature_username, signature_version, status, error_message, destroyed_at)
SELECT id, batch_id, item_key, item_type, attachment_id, custody_id, voucher_id, voucher_date, custody_no, file_name, stored_path, sha256_hex, signature_id, signature_username, signature_version, status, error_message, destroyed_at FROM destruction_batch_items;
DROP TABLE destruction_batch_items;
ALTER TABLE destruction_batch_items_new_l5 RENAME TO destruction_batch_items;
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
