package com.ledger.config;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * Schema 遷移執行器（Batch AY，優化建議第 9 項）：自 DbManager 拆出
 * v4–v17 遷移實作，公開 API 仍由 DbManager.migrateToVx 委派，
 * 行為與交易語意不變。共用守衛（tableExists 等）留在 DbManager
 * 以 package-private 提供。
 */
final class DbMigrationRunner {

    private DbMigrationRunner() {
    }

    /**
     * v3 → v4 遷移（workstream C；與 MIGRATION-v4-audit-retention.sql 相同內容）。
     * 僅加法：audit_log 加 prev_hash/hash、voucher_attachments 加 sha256_hex、
     * destruction_log 加 fiscal_year/retention_years。SQLite 的 ALTER TABLE
     * ADD COLUMN 無 IF NOT EXISTS，故先以 PRAGMA table_info 檢查再補欄；
     * voucher_attachments / destruction_log 由各 Service 延遲建表，表不存在時跳過
     * （首次使用時由 ensure* 以含新欄位的建表語句建立）。
     * 注意：其他 workstream 亦可能提案 v4 遷移，協調者合併時須合併為同一 v4。
     * 舊版 audit_log 列升級後 hash 為 ''，驗證時列為 LEGACY_NO_HASH，不回填。
     */
    public static void migrateToV4(Connection conn) throws SQLException {
        if (DbManager.tableExists(conn, "audit_log")) {
            if (!DbManager.columnExists(conn, "audit_log", "prev_hash")) {
                try (Statement st = conn.createStatement()) {
                    st.execute("ALTER TABLE audit_log ADD COLUMN prev_hash TEXT NOT NULL DEFAULT 'GENESIS'");
                }
            }
            if (!DbManager.columnExists(conn, "audit_log", "hash")) {
                try (Statement st = conn.createStatement()) {
                    st.execute("ALTER TABLE audit_log ADD COLUMN hash TEXT NOT NULL DEFAULT ''");
                }
            }
        }
        if (DbManager.tableExists(conn, "voucher_attachments") && !DbManager.columnExists(conn, "voucher_attachments", "sha256_hex")) {
            try (Statement st = conn.createStatement()) {
                st.execute("ALTER TABLE voucher_attachments ADD COLUMN sha256_hex TEXT");
            }
        }
        if (DbManager.tableExists(conn, "destruction_log")) {
            if (!DbManager.columnExists(conn, "destruction_log", "fiscal_year")) {
                try (Statement st = conn.createStatement()) {
                    st.execute("ALTER TABLE destruction_log ADD COLUMN fiscal_year INTEGER");
                }
            }
            if (!DbManager.columnExists(conn, "destruction_log", "retention_years")) {
                try (Statement st = conn.createStatement()) {
                    st.execute("ALTER TABLE destruction_log ADD COLUMN retention_years INTEGER");
                }
            }
        }
        // v4 稅務＋科目階層化（工作流 A）：僅新增科目，冪等 INSERT OR IGNORE。
        // 新建庫由 schema.sql 直接建立相同科目；舊庫升級在此補齊，否則 TaxService
        // 會因缺少 1142/2126 等科目而拒絕入帳。
        if (DbManager.tableExists(conn, "accounts")) {
            try (Statement st = conn.createStatement()) {
                st.execute("INSERT OR IGNORE INTO accounts (code, name, type, normal_side, parent_id, is_leaf, enabled) VALUES "
                        + "('1100', '流動資產', 'ASSET', 'DEBIT', NULL, 0, 1),"
                        + "('1120', '應收帳款（統制）', 'ASSET', 'DEBIT', NULL, 0, 1),"
                        + "('1200', '存貨（統制）', 'ASSET', 'DEBIT', NULL, 0, 1),"
                        + "('1500', '不動產、廠房及設備（統制）', 'ASSET', 'DEBIT', NULL, 0, 1),"
                        + "('1700', '無形資產（統制）', 'ASSET', 'DEBIT', NULL, 0, 1),"
                        + "('2120', '應付稅捐（統制）', 'LIABILITY', 'CREDIT', NULL, 0, 1),"
                        + "('6100', '製造成本（統制）', 'EXPENSE', 'DEBIT', NULL, 0, 1)");
                st.execute("INSERT OR IGNORE INTO accounts (code, name, type, normal_side, parent_id, is_leaf, enabled) VALUES "
                        + "('1142', '進項稅額', 'ASSET', 'DEBIT', NULL, 1, 1),"
                        + "('1143', '留抵稅額', 'ASSET', 'DEBIT', NULL, 1, 1),"
                        + "('1144', '預付租金', 'ASSET', 'DEBIT', NULL, 1, 1),"
                        + "('1145', '預付保險費', 'ASSET', 'DEBIT', NULL, 1, 1),"
                        + "('1146', '暫付款', 'ASSET', 'DEBIT', NULL, 1, 1),"
                        + "('2126', '銷項稅額', 'LIABILITY', 'CREDIT', NULL, 1, 1),"
                        + "('2127', '應付營業稅', 'LIABILITY', 'CREDIT', NULL, 1, 1),"
                        + "('2128', '應付所得稅', 'LIABILITY', 'CREDIT', NULL, 1, 1),"
                        + "('2129', '應付費用', 'LIABILITY', 'CREDIT', NULL, 1, 1),"
                        + "('2130', '預收款項', 'LIABILITY', 'CREDIT', NULL, 1, 1),"
                        + "('1123', '備抵呆帳', 'ASSET', 'CREDIT', NULL, 1, 1),"
                        + "('1202', '備抵存貨跌價損失', 'ASSET', 'CREDIT', NULL, 1, 1),"
                        + "('1511', '累計折舊—不動產、廠房及設備', 'ASSET', 'CREDIT', NULL, 1, 1),"
                        + "('1512', '累計折舊—運輸設備', 'ASSET', 'CREDIT', NULL, 1, 1),"
                        + "('1701', '電腦軟體', 'ASSET', 'DEBIT', NULL, 1, 1),"
                        + "('1711', '累計攤銷—電腦軟體', 'ASSET', 'CREDIT', NULL, 1, 1),"
                        + "('5102', '存貨跌價損失', 'EXPENSE', 'DEBIT', NULL, 1, 1),"
                        + "('5209', '所得稅費用', 'EXPENSE', 'DEBIT', NULL, 1, 1),"
                        + "('5210', '呆帳費用', 'EXPENSE', 'DEBIT', NULL, 1, 1),"
                        + "('5211', '攤銷費用', 'EXPENSE', 'DEBIT', NULL, 1, 1),"
                        + "('6101', '製造成本—直接材料', 'EXPENSE', 'DEBIT', NULL, 1, 1),"
                        + "('6102', '製造成本—直接人工', 'EXPENSE', 'DEBIT', NULL, 1, 1),"
                        + "('6103', '製造費用', 'EXPENSE', 'DEBIT', NULL, 1, 1),"
                        + "('6201', '勞務成本', 'EXPENSE', 'DEBIT', NULL, 1, 1)");
                st.execute("UPDATE accounts SET parent_id = (SELECT id FROM accounts WHERE code = '1120') WHERE code = '1123'");
                st.execute("UPDATE accounts SET parent_id = (SELECT id FROM accounts WHERE code = '1200') WHERE code = '1202'");
                st.execute("UPDATE accounts SET parent_id = (SELECT id FROM accounts WHERE code = '1500') WHERE code IN ('1511', '1512')");
                st.execute("UPDATE accounts SET parent_id = (SELECT id FROM accounts WHERE code = '1700') WHERE code IN ('1701', '1711')");
                st.execute("UPDATE accounts SET parent_id = (SELECT id FROM accounts WHERE code = '2120') WHERE code IN ('2126', '2127', '2128')");
                st.execute("UPDATE accounts SET parent_id = (SELECT id FROM accounts WHERE code = '6100') WHERE code IN ('6101', '6102', '6103')");
            }
        }
        // v4 EAS 部分（須在科目補齊之後執行，否則 classification 回填
        // 會漏掉本次新增的科目）：classification 欄位＋回填、fixed_assets 登記簿。
        // （本方法由 migrateSchema 在交易內呼叫；applyAdjustmentEasMigration
        // 偵測到 autoCommit=false 時不自行提交，交由外層統一提交。）
        DbManager.applyAdjustmentEasMigration(conn);
    }

    /**
     * v4 → v5 遷移（固定資產處分／報廢；與 MIGRATION-v5-fixed-assets.sql 相同內容，冪等）。
     * 僅加法＋結構重建：fixed_assets 新增 disposal_date／disposal_proceeds_minor／
     * retired_date／disposal_voucher_id，並將 status CHECK 擴充為
     * ('ACTIVE','DISPOSED','RETIRED')。SQLite 無法以 ALTER 修改 CHECK，故以
     * 「更名 → 建新表 → 複製 → 刪舊表」重建；重建前先以 PRAGMA table_info
     * 補欄（若表為 v4 定義但遷移中途已補欄，仍可續行），再以 sqlite_master.sql
     * 檢查是否已含 RETIRED，未含才重建。表不存在時跳過（首次使用時由
     * AdjustmentService.ensureFixedAssetTable 以含新欄位的建表語句建立）。
     * 本方法不管理交易：由 migrateSchema 在升級交易內呼叫。
     */
    public static void migrateToV5(Connection conn) throws SQLException {
        if (!DbManager.tableExists(conn, "fixed_assets")) {
            return;
        }
        if (!DbManager.columnExists(conn, "fixed_assets", "disposal_date")) {
            try (Statement st = conn.createStatement()) {
                st.execute("ALTER TABLE fixed_assets ADD COLUMN disposal_date TEXT");
            }
        }
        if (!DbManager.columnExists(conn, "fixed_assets", "disposal_proceeds_minor")) {
            try (Statement st = conn.createStatement()) {
                st.execute("ALTER TABLE fixed_assets ADD COLUMN disposal_proceeds_minor INTEGER");
            }
        }
        if (!DbManager.columnExists(conn, "fixed_assets", "retired_date")) {
            try (Statement st = conn.createStatement()) {
                st.execute("ALTER TABLE fixed_assets ADD COLUMN retired_date TEXT");
            }
        }
        if (!DbManager.columnExists(conn, "fixed_assets", "disposal_voucher_id")) {
            try (Statement st = conn.createStatement()) {
                st.execute("ALTER TABLE fixed_assets ADD COLUMN disposal_voucher_id INTEGER REFERENCES vouchers(id)");
            }
        }
        String tableSql = null;
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT sql FROM sqlite_master WHERE type='table' AND name='fixed_assets'")) {
            if (rs.next()) {
                tableSql = rs.getString(1);
            }
        }
        if (tableSql != null && !tableSql.contains("RETIRED")) {
            try (Statement st = conn.createStatement()) {
                st.execute("DROP TABLE IF EXISTS fixed_assets_v4");
                st.execute("ALTER TABLE fixed_assets RENAME TO fixed_assets_v4");
                st.execute("CREATE TABLE fixed_assets ("
                        + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                        + "asset_code TEXT NOT NULL UNIQUE, "
                        + "name TEXT NOT NULL, "
                        + "asset_account_code TEXT NOT NULL, "
                        + "cost_minor INTEGER NOT NULL CHECK (cost_minor > 0), "
                        + "useful_life_months INTEGER NOT NULL CHECK (useful_life_months > 0), "
                        + "accumulated_depreciation_account_code TEXT NOT NULL, "
                        + "depreciation_expense_account_code TEXT NOT NULL, "
                        + "start_date TEXT NOT NULL, "
                        + "status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','DISPOSED','RETIRED')), "
                        + "disposal_date TEXT, "
                        + "disposal_proceeds_minor INTEGER, "
                        + "retired_date TEXT, "
                        + "disposal_voucher_id INTEGER REFERENCES vouchers(id))");
                st.execute("INSERT INTO fixed_assets ("
                        + "id, asset_code, name, asset_account_code, cost_minor, useful_life_months, "
                        + "accumulated_depreciation_account_code, depreciation_expense_account_code, "
                        + "start_date, status, disposal_date, disposal_proceeds_minor, retired_date, "
                        + "disposal_voucher_id) SELECT "
                        + "id, asset_code, name, asset_account_code, cost_minor, useful_life_months, "
                        + "accumulated_depreciation_account_code, depreciation_expense_account_code, "
                        + "start_date, status, disposal_date, disposal_proceeds_minor, retired_date, "
                        + "disposal_voucher_id FROM fixed_assets_v4");
                st.execute("DROP TABLE fixed_assets_v4");
            }
        }
    }

    /**
     * v5 → v6 遷移（五項優化；與 MIGRATION-v6-optimization.sql 等價、冪等）。
     *
     * <p>內容：營業外損益科目 7201／7202（INSERT OR IGNORE）、fixed_assets
     * 重建為 v6 定義（新增 salvage_value_minor 殘值欄位，預設 0；既有資產
     * 殘值 0，與舊版全額攤提完全一致）、retention_closing 決算終了日表、
     * 期間一致性觸發器（經 upgradeTriggers 由 schema.sql 重建全部觸發器）。</p>
     *
     * <p>由 {@link #migrateSchema} 在 v6 升級交易內呼叫；亦可單獨呼叫（此時本方法
     * 自行管理交易）。若呼叫端已在交易內（autoCommit=false），本方法不提交、
     * 不回滾，交由呼叫端統一提交。</p>
     */
    public static void migrateToV6(Connection conn) throws SQLException {
        boolean originAutoCommit = conn.getAutoCommit();
        boolean manageTransaction = originAutoCommit;
        if (manageTransaction) {
            conn.setAutoCommit(false);
        }
        try {
            // 1. 營業外損益科目 7201／7202（可重複執行）
            try (Statement st = conn.createStatement()) {
                st.execute("INSERT OR IGNORE INTO accounts (code, name, type, normal_side, is_leaf, enabled, classification) VALUES "
                        + "('7201', '處分不動產、廠房及設備利益', 'REVENUE', 'CREDIT', 1, 1, NULL), "
                        + "('7202', '處分不動產、廠房及設備損失', 'EXPENSE', 'DEBIT', 1, 1, NULL)");
            }
            // 2. fixed_assets：補殘值欄位；若 CHECK 約束尚未到位則重建為 v6 定義
            if (DbManager.tableExists(conn, "fixed_assets")) {
                if (!DbManager.columnExists(conn, "fixed_assets", "salvage_value_minor")) {
                    try (Statement st = conn.createStatement()) {
                        st.execute("ALTER TABLE fixed_assets ADD COLUMN salvage_value_minor INTEGER NOT NULL DEFAULT 0");
                    }
                }
                String tableSql = null;
                try (Statement st = conn.createStatement();
                     ResultSet rs = st.executeQuery("SELECT sql FROM sqlite_master WHERE type='table' AND name='fixed_assets'")) {
                    if (rs.next()) {
                        tableSql = rs.getString(1);
                    }
                }
                if (tableSql != null && !tableSql.contains("salvage_value_minor < cost_minor")) {
                    try (Statement st = conn.createStatement()) {
                        st.execute("DROP TABLE IF EXISTS fixed_assets_v5");
                        st.execute("ALTER TABLE fixed_assets RENAME TO fixed_assets_v5");
                        st.execute("CREATE TABLE fixed_assets ("
                                + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                                + "asset_code TEXT NOT NULL UNIQUE, "
                                + "name TEXT NOT NULL, "
                                + "asset_account_code TEXT NOT NULL, "
                                + "cost_minor INTEGER NOT NULL CHECK (cost_minor > 0), "
                                + "useful_life_months INTEGER NOT NULL CHECK (useful_life_months > 0), "
                                + "salvage_value_minor INTEGER NOT NULL DEFAULT 0 "
                                + "CHECK (salvage_value_minor >= 0 AND salvage_value_minor < cost_minor), "
                                + "accumulated_depreciation_account_code TEXT NOT NULL, "
                                + "depreciation_expense_account_code TEXT NOT NULL, "
                                + "start_date TEXT NOT NULL, "
                                + "status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','DISPOSED','RETIRED')), "
                                + "disposal_date TEXT, "
                                + "disposal_proceeds_minor INTEGER, "
                                + "retired_date TEXT, "
                                + "disposal_voucher_id INTEGER REFERENCES vouchers(id))");
                        st.execute("INSERT INTO fixed_assets ("
                                + "id, asset_code, name, asset_account_code, cost_minor, useful_life_months, "
                                + "salvage_value_minor, accumulated_depreciation_account_code, "
                                + "depreciation_expense_account_code, start_date, status, disposal_date, "
                                + "disposal_proceeds_minor, retired_date, disposal_voucher_id) SELECT "
                                + "id, asset_code, name, asset_account_code, cost_minor, useful_life_months, "
                                + "salvage_value_minor, accumulated_depreciation_account_code, "
                                + "depreciation_expense_account_code, start_date, status, disposal_date, "
                                + "disposal_proceeds_minor, retired_date, disposal_voucher_id FROM fixed_assets_v5");
                        st.execute("DROP TABLE fixed_assets_v5");
                    }
                }
            }
            // 3. retention_closing：每會計年度之決算程序終了日（商業會計法第 38 條起算日）
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE IF NOT EXISTS retention_closing ("
                        + "fiscal_year INTEGER PRIMARY KEY, "
                        + "closing_completed_date TEXT NOT NULL)");
            }
            // 4. 期間一致性觸發器：由 schema.sql 重建全部觸發器（含 v6 新增三個）
            DbManager.upgradeTriggers(conn);
            if (manageTransaction) {
                conn.commit();
            }
        } catch (Exception e) {
            if (manageTransaction) {
                conn.rollback();
            }
            throw new SQLException("遷移至 v6 失敗，已安全回滾: " + e.getMessage(), e);
        } finally {
            if (manageTransaction) {
                conn.setAutoCommit(originAutoCommit);
            }
        }
    }

    /**
     * 遷移至 v7（port r8–r13：銷毀批次／更正歷程／附件 HMAC 欄位）。
     * <ul>
     *   <li>新增 {@code annual_closing_completion_history}：年度決算終了日更正歷程（P7）。</li>
     *   <li>{@code destruction_log} 補 {@code batch_id}/{@code record_date}/
     *       {@code closing_completion_date}/{@code status} 欄位，並對
     *       {@code (data_type, target_ref)} 建 UNIQUE 索引（重複銷毀核准防護，P7；
     *       既有重複資料存在時索引建立改為 best-effort，不阻斷升級）。</li>
     *   <li>{@code voucher_attachments} 補 HMAC／作廢欄位（P5）。</li>
     * </ul>
     * 由 {@link #migrateSchema} 在 v7 升級交易內呼叫；亦可單獨呼叫（自行管理交易）。
     */
    public static void migrateToV7(Connection conn) throws SQLException {
        boolean originAutoCommit = conn.getAutoCommit();
        boolean manageTransaction = originAutoCommit;
        if (manageTransaction) {
            conn.setAutoCommit(false);
        }
        try {
            // 1. 年度決算終了日更正歷程
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE IF NOT EXISTS annual_closing_completion_history ("
                        + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                        + "fiscal_year INTEGER NOT NULL, "
                        + "old_completion_date TEXT NOT NULL, "
                        + "new_completion_date TEXT NOT NULL, "
                        + "reason TEXT NOT NULL, "
                        + "corrected_by TEXT NOT NULL, "
                        + "corrected_at TEXT NOT NULL DEFAULT (datetime('now','localtime')))");
            }
            // 2. destruction_log 批次／狀態欄位（既有表若不存在則略過）
            if (DbManager.tableExists(conn, "destruction_log")) {
                if (!DbManager.columnExists(conn, "destruction_log", "batch_id")) {
                    try (Statement st = conn.createStatement()) {
                        st.execute("ALTER TABLE destruction_log ADD COLUMN batch_id TEXT NOT NULL DEFAULT 'LEGACY-BATCH'");
                    }
                }
                if (!DbManager.columnExists(conn, "destruction_log", "record_date")) {
                    try (Statement st = conn.createStatement()) {
                        st.execute("ALTER TABLE destruction_log ADD COLUMN record_date TEXT");
                    }
                }
                if (!DbManager.columnExists(conn, "destruction_log", "closing_completion_date")) {
                    try (Statement st = conn.createStatement()) {
                        st.execute("ALTER TABLE destruction_log ADD COLUMN closing_completion_date TEXT");
                    }
                }
                if (!DbManager.columnExists(conn, "destruction_log", "status")) {
                    try (Statement st = conn.createStatement()) {
                        st.execute("ALTER TABLE destruction_log ADD COLUMN status TEXT NOT NULL DEFAULT 'APPROVED_PENDING_EXECUTION'");
                    }
                }
                // UNIQUE(data_type, target_ref)：重複核准防護；既有重複資料時 best-effort
                try (Statement st = conn.createStatement()) {
                    st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_destruction_unique_target "
                            + "ON destruction_log (data_type, target_ref)");
                } catch (SQLException ignored) {
                    // 既有重複資料：索引無法建立，程式層 pre-check 仍可防護，升級不中斷
                }
            }
            // 3. voucher_attachments HMAC／作廢欄位（既有表若不存在則略過）
            if (DbManager.tableExists(conn, "voucher_attachments")) {
                String[] cols = {
                        "doc_no TEXT",
                        "doc_date TEXT",
                        "digital_signature TEXT",
                        "key_version TEXT NOT NULL DEFAULT 'v1'",
                        "status TEXT NOT NULL DEFAULT 'ACTIVE'",
                        "void_reason TEXT",
                        "voided_by TEXT",
                        "voided_at TEXT"
                };
                for (String col : cols) {
                    String colName = col.split(" ")[0];
                    if (!DbManager.columnExists(conn, "voucher_attachments", colName)) {
                        try (Statement st = conn.createStatement()) {
                            st.execute("ALTER TABLE voucher_attachments ADD COLUMN " + col);
                        }
                    }
                }
            }
            if (manageTransaction) {
                conn.commit();
            }
        } catch (Exception e) {
            if (manageTransaction) {
                conn.rollback();
            }
            throw new SQLException("遷移至 v7 失敗，已安全回滾: " + e.getMessage(), e);
        } finally {
            if (manageTransaction) {
                conn.setAutoCommit(originAutoCommit);
            }
        }
    }

    /**
     * 遷移至 v8（leftover-r13-items，port 自 r13）：補入 r13 種子科目
     * 1103 零用金、1104 約當現金、2123 應付設備款、2201 長期借款
     * （代號／名稱／類別／正常方向／末級／啟用皆照 r13 原值；
     * classification 依 main 慣例：1103／1104／2123 為 CURRENT，
     * 2201 長期借款為 NON_CURRENT，與 v4 代號區間回填規則一致）。
     * INSERT OR IGNORE，冪等；若舊庫曾自行建立同代號科目，不覆寫。
     * 由 {@link #migrateSchema} 在 v8 升級交易內呼叫；亦可單獨呼叫（自行管理交易）。
     */
    public static void migrateToV8(Connection conn) throws SQLException {
        boolean originAutoCommit = conn.getAutoCommit();
        boolean manageTransaction = originAutoCommit;
        if (manageTransaction) {
            conn.setAutoCommit(false);
        }
        try {
            try (Statement st = conn.createStatement()) {
                st.execute("INSERT OR IGNORE INTO accounts (code, name, type, normal_side, is_leaf, enabled, classification) VALUES "
                        + "('1103', '零用金', 'ASSET', 'DEBIT', 1, 1, 'CURRENT'), "
                        + "('1104', '約當現金', 'ASSET', 'DEBIT', 1, 1, 'CURRENT'), "
                        + "('2123', '應付設備款', 'LIABILITY', 'CREDIT', 1, 1, 'CURRENT'), "
                        + "('2201', '長期借款', 'LIABILITY', 'CREDIT', 1, 1, 'NON_CURRENT')");
            }
            if (manageTransaction) {
                conn.commit();
            }
        } catch (Exception e) {
            if (manageTransaction) {
                conn.rollback();
            }
            throw new SQLException("遷移至 v8 失敗，已安全回滾: " + e.getMessage(), e);
        } finally {
            if (manageTransaction) {
                conn.setAutoCommit(originAutoCommit);
            }
        }
    }

    /**
     * 遷移至 v9（驗收改善，MIGRATION-v9-acceptance.sql 的 Java 對等執行器，冪等）。
     *
     * <p>內容：vouchers.voucher_name、voucher_signatures、custody_records／
     * custody_access_log、backup_records／restore_drill_records、
     * schema_migrations、fixed_assets.depreciation_method＋
     * depreciation_method_history、report_notes、tax_rate_versions（含 5 筆
     * 種子稅率）、regulation_versions（含 4 筆法規 v1 登記）、OCI 科目
     * 3401／3402／3403。</p>
     *
     * <p>執行方式：讀取 classpath 資源 {@code /sql/MIGRATION-v9-acceptance.sql}
     * 並逐句執行。SQLite 的 ALTER TABLE ADD COLUMN 不支援 IF NOT EXISTS，
     * 故執行器在執行 ALTER 句前以 PRAGMA table_info 檢查、欄位已存在時跳過
     * （等效於 YearEndSchema.safeAddColumn；其餘語句本身即為 IF NOT EXISTS／
     * INSERT OR IGNORE／NOT EXISTS，天然冪等）。由 {@link #migrateSchema}
     * 在 v9 升級交易內呼叫；亦可單獨呼叫（自行管理交易）。</p>
     */
    public static void migrateToV9(Connection conn) throws SQLException {
        boolean originAutoCommit = conn.getAutoCommit();
        boolean manageTransaction = originAutoCommit;
        if (manageTransaction) {
            conn.setAutoCommit(false);
        }
        try {
            List<String> statements = DbManager.loadMigrationStatements("/sql/MIGRATION-v9-acceptance.sql");
            try (Statement st = conn.createStatement()) {
                for (String sql : statements) {
                    if (DbManager.isRedundantAddColumn(conn, sql)) {
                        continue;
                    }
                    st.execute(sql);
                }
            }
            if (manageTransaction) {
                conn.commit();
            }
        } catch (Exception e) {
            if (manageTransaction) {
                conn.rollback();
            }
            throw new SQLException("遷移至 v9 失敗，已安全回滾: " + e.getMessage(), e);
        } finally {
            if (manageTransaction) {
                conn.setAutoCommit(originAutoCommit);
            }
        }
    }

    /**
     * 遷移至 v10（用量型折舊，MIGRATION-v10-usage-depreciation.sql 的 Java
     * 對等執行器，冪等）。
     *
     * <p>內容：fixed_assets.estimated_total_units／estimated_total_hours
     * （用量型方法預估總量持久化，既有資產為 NULL、不臆測總量）、
     * depreciation_usage_history 每月用量歷史表（含索引與不可竄改觸發器，
     * 僅允許 voucher_id 由 NULL 補連結）。只含加法，不移除既有觸發器。</p>
     *
     * <p>執行方式與 {@link #migrateToV9} 相同：讀取 classpath 資源
     * {@code /sql/MIGRATION-v10-usage-depreciation.sql} 逐句執行，ALTER
     * 句先以 PRAGMA table_info 檢查、欄位已存在時跳過。由
     * {@link #migrateSchema} 在 v10 升級交易內呼叫；亦可單獨呼叫
     * （自行管理交易）。</p>
     */
    public static void migrateToV10(Connection conn) throws SQLException {
        boolean originAutoCommit = conn.getAutoCommit();
        boolean manageTransaction = originAutoCommit;
        if (manageTransaction) {
            conn.setAutoCommit(false);
        }
        try {
            List<String> statements = DbManager.loadMigrationStatements("/sql/MIGRATION-v10-usage-depreciation.sql");
            try (Statement st = conn.createStatement()) {
                for (String sql : statements) {
                    if (DbManager.isRedundantAddColumn(conn, sql)) {
                        continue;
                    }
                    st.execute(sql);
                }
            }
            if (manageTransaction) {
                conn.commit();
            }
        } catch (Exception e) {
            if (manageTransaction) {
                conn.rollback();
            }
            throw new SQLException("遷移至 v10 失敗，已安全回滾: " + e.getMessage(), e);
        } finally {
            if (manageTransaction) {
                conn.setAutoCommit(originAutoCommit);
            }
        }
    }

    /**
     * 遷移至 v11（公司名稱逐張快照，MIGRATION-v11-voucher-company-name.sql
     * 的 Java 對等執行器，冪等）。
     *
     * <p>內容：vouchers.company_name（建立傳票時自 system_meta.company_name
     * 快照寫入；舊傳票以目前 system_meta 值回填，未設定時維持 NULL、
     * 不發明名稱）。回填已過帳傳票須暫時移除 trg_voucher_no_update，
     * 於同一交易內以與 schema.sql 逐字相同的定義重建，失敗整體回滾；
     * 遷移完成後觸發器保護範圍不變。只含加法，不移除既有保護。</p>
     *
     * <p>執行方式與 {@link #migrateToV10} 相同：讀取 classpath 資源
     * {@code /sql/MIGRATION-v11-voucher-company-name.sql} 逐句執行，ALTER
     * 句先以 PRAGMA table_info 檢查、欄位已存在時跳過。由
     * {@link #migrateSchema} 在 v11 升級交易內呼叫；亦可單獨呼叫
     * （自行管理交易）。</p>
     */
    public static void migrateToV11(Connection conn) throws SQLException {
        boolean originAutoCommit = conn.getAutoCommit();
        boolean manageTransaction = originAutoCommit;
        if (manageTransaction) {
            conn.setAutoCommit(false);
        }
        try {
            List<String> statements = DbManager.loadMigrationStatements("/sql/MIGRATION-v11-voucher-company-name.sql");
            try (Statement st = conn.createStatement()) {
                for (String sql : statements) {
                    if (DbManager.isRedundantAddColumn(conn, sql)) {
                        continue;
                    }
                    st.execute(sql);
                }
            }
            if (manageTransaction) {
                conn.commit();
            }
        } catch (Exception e) {
            if (manageTransaction) {
                conn.rollback();
            }
            throw new SQLException("遷移至 v11 失敗，已安全回滾: " + e.getMessage(), e);
        } finally {
            if (manageTransaction) {
                conn.setAutoCommit(originAutoCommit);
            }
        }
    }

    /** v12 兩張重建表的結構狀態（逐表守衛，見 {@link #migrateToV12}）。 */
    private enum V12TableState {
        /** 表不存在：以 v12 定義直接建表。 */
        MISSING,
        /** v11 結構（無作廢欄位）：執行遷移檔該表重建段。 */
        LEGACY,
        /** 部分新欄位或新欄位齊全但舊 UNIQUE 仍在：Java 動態重建並保留既有作廢欄位值。 */
        PARTIAL,
        /** 已是 v12 結構：跳過重建，僅補建索引／更新觸發器定義。 */
        CURRENT
    }

    /**
     * 遷移至 v12（保管索引／用量歷史作廢更正，H1＋H3，
     * MIGRATION-v12-custody-usage-correction.sql 的 Java 對等執行器，冪等）。
     *
     * <p>內容：custody_records 與 depreciation_usage_history 各新增
     * status（ACTIVE／VOID）／void_reason／voided_by／voided_at／
     * supersedes_id，欄位／表級 UNIQUE 改為 partial unique index（僅
     * ACTIVE 列唯一，作廢後可沿用編號／同月份重登）；用量不可變觸發器
     * 調整為允許 voucher_id 補連結或作廢標記，其餘 UPDATE／DELETE
     * 一律拒絕。既有列一律 status='ACTIVE'，id 與資料原值保留；
     * custody_access_log 以表名參照 custody_records 且 id 不變，
     * 調閱紀錄完整保留。</p>
     *
     * <p>執行方式：讀取 classpath 資源
     * {@code /sql/MIGRATION-v12-custody-usage-correction.sql} 逐句執行，
     * 但表重建無法以純 SQL 判斷「已是新結構」而跳過（重跑會把 VOID 列
     * 重置），故比照 {@link #isRedundantAddColumn} 守衛慣例擴充為逐表
     * 狀態守衛（{@link V12TableState}，以 PRAGMA table_info 欄位與
     * sqlite_master 表定義是否仍含 UNIQUE 判定）：LEGACY 表執行遷移檔
     * 重建段；CURRENT 表跳過重建、僅執行索引／觸發器補建句（觸發器以
     * DROP＋CREATE 更新為新定義，舊庫的 CREATE TRIGGER IF NOT EXISTS
     * 不會更新既有定義）；MISSING／PARTIAL 表由 Java 以與遷移檔／
     * schema.sql 相同定義補建／動態重建（PARTIAL 保留既有作廢欄位值）。
     * 重複執行不報錯、不改寫資料。</p>
     *
     * <p>外鍵處理：單獨呼叫（自行管理交易）時於交易外關閉
     * foreign_keys、提交前 foreign_key_check、提交後還原；由
     * {@link #migrateSchema} 升級交易內呼叫時，migrateSchema 已於交易外
     * 關閉 foreign_keys（呼叫端自有交易時則以 legacy_alter_table＋
     * defer_foreign_keys 延後檢查至呼叫端提交）。</p>
     */
    public static void migrateToV12(Connection conn) throws SQLException {
        boolean originAutoCommit = conn.getAutoCommit();
        boolean manageTransaction = originAutoCommit;
        boolean originForeignKeys = DbManager.foreignKeysEnabled(conn);
        boolean originLegacyAlterTable = legacyAlterTableEnabled(conn);
        if (manageTransaction) {
            DbManager.setForeignKeys(conn, false);
            conn.setAutoCommit(false);
        }
        try {
            V12TableState custodyState = v12TableState(conn, "custody_records");
            V12TableState usageState = v12TableState(conn, "depreciation_usage_history");
            try (Statement st = conn.createStatement()) {
                st.execute("PRAGMA legacy_alter_table = ON");
                st.execute("PRAGMA defer_foreign_keys = ON");
            }
            if (custodyState == V12TableState.MISSING) {
                createCustodyTablesV12(conn);
            } else if (custodyState == V12TableState.PARTIAL) {
                rebuildCustodyPartialV12(conn);
            }
            if (usageState == V12TableState.MISSING) {
                createUsageTableV12(conn);
            } else if (usageState == V12TableState.PARTIAL) {
                rebuildUsagePartialV12(conn);
            }
            List<String> statements =
                    DbManager.loadMigrationStatements("/sql/MIGRATION-v12-custody-usage-correction.sql");
            try (Statement st = conn.createStatement()) {
                for (String sql : statements) {
                    if (!shouldExecuteV12Statement(sql, custodyState, usageState)) {
                        continue;
                    }
                    st.execute(sql);
                }
            }
            // 調閱紀錄表若缺失（極舊庫）補建，定義與 schema.sql §7b 相同。
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE IF NOT EXISTS custody_access_log ("
                        + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                        + "custody_id INTEGER NOT NULL REFERENCES custody_records(id), "
                        + "accessed_by TEXT NOT NULL, "
                        + "accessed_at TEXT NOT NULL, "
                        + "purpose TEXT)");
            }
            if (manageTransaction) {
                DbManager.assertForeignKeyCheck(conn);
                conn.commit();
            }
        } catch (Exception e) {
            if (manageTransaction) {
                conn.rollback();
            }
            throw new SQLException("遷移至 v12 失敗，已安全回滾: " + e.getMessage(), e);
        } finally {
            try (Statement st = conn.createStatement()) {
                st.execute("PRAGMA legacy_alter_table = "
                        + (originLegacyAlterTable ? "ON" : "OFF"));
            } catch (SQLException ignored) {
                // 連線已損壞時還原失敗不掩蓋原例外；legacy_alter_table 為連線狀態。
            }
            if (manageTransaction) {
                conn.setAutoCommit(originAutoCommit);
                DbManager.setForeignKeys(conn, originForeignKeys);
            }
        }
    }

    /** 讀取目前連線的 PRAGMA legacy_alter_table 設定（1＝開啟）。 */
    private static boolean legacyAlterTableEnabled(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA legacy_alter_table")) {
            return rs.next() && rs.getInt(1) != 0;
        }
    }

    /** 判定一張 v12 重建表的結構狀態（欄位齊全且表定義無 UNIQUE 才算 CURRENT）。 */
    private static V12TableState v12TableState(Connection conn, String table) throws SQLException {
        if (!DbManager.tableExists(conn, table)) {
            return V12TableState.MISSING;
        }
        String[] newColumns = {"status", "void_reason", "voided_by", "voided_at", "supersedes_id"};
        int present = 0;
        for (String column : newColumns) {
            if (DbManager.columnExists(conn, table, column)) {
                present++;
            }
        }
        if (present == 0) {
            return V12TableState.LEGACY;
        }
        String tableSql = null;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT sql FROM sqlite_master WHERE type='table' AND name=?")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    tableSql = rs.getString(1);
                }
            }
        }
        boolean hasTableUnique = tableSql != null
                && tableSql.toUpperCase().contains("UNIQUE");
        if (present == newColumns.length && !hasTableUnique) {
            return V12TableState.CURRENT;
        }
        return V12TableState.PARTIAL;
    }

    /**
     * v12 遷移檔逐句守衛：PRAGMA 句一律執行；保管／用量段依逐表狀態決定
     * （LEGACY 全段執行、CURRENT 僅索引／觸發器補建句、MISSING／PARTIAL
     * 跳過改由 Java 處理）。段落歸屬以句中表名／物件名判定，遷移檔每句
     * 皆含所屬表名或 dep_usage／custody 物件名。
     */
    private static boolean shouldExecuteV12Statement(String sql,
                                                     V12TableState custodyState,
                                                     V12TableState usageState) {
        String lower = sql.toLowerCase();
        boolean custodyStatement = lower.contains("custody");
        boolean usageStatement = lower.contains("dep_usage")
                || lower.contains("depreciation_usage");
        if (!custodyStatement && !usageStatement) {
            return true;
        }
        String upper = sql.trim().toUpperCase();
        boolean ensureStatement = upper.startsWith("CREATE UNIQUE INDEX")
                || upper.startsWith("CREATE INDEX")
                || upper.startsWith("DROP TRIGGER")
                || upper.startsWith("CREATE TRIGGER");
        V12TableState state = custodyStatement ? custodyState : usageState;
        return switch (state) {
            case LEGACY -> true;
            case CURRENT -> ensureStatement;
            case MISSING, PARTIAL -> false;
        };
    }

    /** 以 v12 定義建立 custody_records＋partial unique index＋調閱紀錄表（表缺失時）。 */
    private static void createCustodyTablesV12(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS custody_records ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "voucher_id INTEGER REFERENCES vouchers(id), "
                    + "attachment_id INTEGER REFERENCES voucher_attachments(id), "
                    + "custodian TEXT NOT NULL, "
                    + "storage_location TEXT NOT NULL, "
                    + "custody_date TEXT NOT NULL, "
                    + "custody_no TEXT NOT NULL, "
                    + "notes TEXT, "
                    + "created_at TEXT NOT NULL, "
                    + "status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'VOID')), "
                    + "void_reason TEXT, "
                    + "voided_by TEXT, "
                    + "voided_at TEXT, "
                    + "supersedes_id INTEGER REFERENCES custody_records(id))");
            st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_custody_no_active "
                    + "ON custody_records(custody_no) WHERE status = 'ACTIVE'");
            st.execute("CREATE TABLE IF NOT EXISTS custody_access_log ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "custody_id INTEGER NOT NULL REFERENCES custody_records(id), "
                    + "accessed_by TEXT NOT NULL, "
                    + "accessed_at TEXT NOT NULL, "
                    + "purpose TEXT)");
        }
    }

    /** PARTIAL 狀態 custody_records 動態重建：保留既有作廢欄位值，缺欄補預設。 */
    private static void rebuildCustodyPartialV12(Connection conn) throws SQLException {
        String statusExpr = DbManager.columnExists(conn, "custody_records", "status")
                ? "COALESCE(status, 'ACTIVE')" : "'ACTIVE'";
        String voidReasonExpr = DbManager.columnExists(conn, "custody_records", "void_reason")
                ? "void_reason" : "NULL";
        String voidedByExpr = DbManager.columnExists(conn, "custody_records", "voided_by")
                ? "voided_by" : "NULL";
        String voidedAtExpr = DbManager.columnExists(conn, "custody_records", "voided_at")
                ? "voided_at" : "NULL";
        String supersedesExpr = DbManager.columnExists(conn, "custody_records", "supersedes_id")
                ? "supersedes_id" : "NULL";
        try (Statement st = conn.createStatement()) {
            st.execute("DROP TABLE IF EXISTS custody_records_new_v12");
            st.execute("CREATE TABLE custody_records_new_v12 ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "voucher_id INTEGER REFERENCES vouchers(id), "
                    + "attachment_id INTEGER REFERENCES voucher_attachments(id), "
                    + "custodian TEXT NOT NULL, "
                    + "storage_location TEXT NOT NULL, "
                    + "custody_date TEXT NOT NULL, "
                    + "custody_no TEXT NOT NULL, "
                    + "notes TEXT, "
                    + "created_at TEXT NOT NULL, "
                    + "status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'VOID')), "
                    + "void_reason TEXT, "
                    + "voided_by TEXT, "
                    + "voided_at TEXT, "
                    + "supersedes_id INTEGER REFERENCES custody_records(id))");
            st.execute("INSERT INTO custody_records_new_v12 "
                    + "(id, voucher_id, attachment_id, custodian, storage_location, custody_date, "
                    + "custody_no, notes, created_at, status, void_reason, voided_by, voided_at, "
                    + "supersedes_id) SELECT id, voucher_id, attachment_id, custodian, "
                    + "storage_location, custody_date, custody_no, notes, created_at, "
                    + statusExpr + ", " + voidReasonExpr + ", " + voidedByExpr + ", "
                    + voidedAtExpr + ", " + supersedesExpr + " FROM custody_records");
            st.execute("DROP TABLE custody_records");
            st.execute("ALTER TABLE custody_records_new_v12 RENAME TO custody_records");
            st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_custody_no_active "
                    + "ON custody_records(custody_no) WHERE status = 'ACTIVE'");
        }
    }

    /** 以 v12 定義建立 depreciation_usage_history＋索引＋不可變觸發器（表缺失時）。 */
    private static void createUsageTableV12(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS depreciation_usage_history ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "asset_code TEXT NOT NULL, "
                    + "period_year_month TEXT NOT NULL, "
                    + "usage_amount TEXT NOT NULL, "
                    + "estimated_total TEXT, "
                    + "voucher_id INTEGER REFERENCES vouchers(id), "
                    + "operator TEXT NOT NULL, "
                    + "created_at TEXT NOT NULL, "
                    + "status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'VOID')), "
                    + "void_reason TEXT, "
                    + "voided_by TEXT, "
                    + "voided_at TEXT, "
                    + "supersedes_id INTEGER REFERENCES depreciation_usage_history(id))");
            st.execute("CREATE INDEX IF NOT EXISTS idx_dep_usage_asset_period "
                    + "ON depreciation_usage_history(asset_code, period_year_month)");
            st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_dep_usage_asset_period_active "
                    + "ON depreciation_usage_history(asset_code, period_year_month) "
                    + "WHERE status = 'ACTIVE'");
        }
        createUsageTriggersV12(conn);
    }

    /** PARTIAL 狀態 depreciation_usage_history 動態重建：保留既有作廢欄位值，缺欄補預設。 */
    private static void rebuildUsagePartialV12(Connection conn) throws SQLException {
        String statusExpr = DbManager.columnExists(conn, "depreciation_usage_history", "status")
                ? "COALESCE(status, 'ACTIVE')" : "'ACTIVE'";
        String voidReasonExpr = DbManager.columnExists(conn, "depreciation_usage_history", "void_reason")
                ? "void_reason" : "NULL";
        String voidedByExpr = DbManager.columnExists(conn, "depreciation_usage_history", "voided_by")
                ? "voided_by" : "NULL";
        String voidedAtExpr = DbManager.columnExists(conn, "depreciation_usage_history", "voided_at")
                ? "voided_at" : "NULL";
        String supersedesExpr = DbManager.columnExists(conn, "depreciation_usage_history", "supersedes_id")
                ? "supersedes_id" : "NULL";
        try (Statement st = conn.createStatement()) {
            st.execute("DROP TABLE IF EXISTS depreciation_usage_history_new_v12");
            st.execute("CREATE TABLE depreciation_usage_history_new_v12 ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "asset_code TEXT NOT NULL, "
                    + "period_year_month TEXT NOT NULL, "
                    + "usage_amount TEXT NOT NULL, "
                    + "estimated_total TEXT, "
                    + "voucher_id INTEGER REFERENCES vouchers(id), "
                    + "operator TEXT NOT NULL, "
                    + "created_at TEXT NOT NULL, "
                    + "status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'VOID')), "
                    + "void_reason TEXT, "
                    + "voided_by TEXT, "
                    + "voided_at TEXT, "
                    + "supersedes_id INTEGER REFERENCES depreciation_usage_history(id))");
            st.execute("INSERT INTO depreciation_usage_history_new_v12 "
                    + "(id, asset_code, period_year_month, usage_amount, estimated_total, "
                    + "voucher_id, operator, created_at, status, void_reason, voided_by, "
                    + "voided_at, supersedes_id) SELECT id, asset_code, period_year_month, "
                    + "usage_amount, estimated_total, voucher_id, operator, created_at, "
                    + statusExpr + ", " + voidReasonExpr + ", " + voidedByExpr + ", "
                    + voidedAtExpr + ", " + supersedesExpr
                    + " FROM depreciation_usage_history");
            st.execute("DROP TABLE depreciation_usage_history");
            st.execute("ALTER TABLE depreciation_usage_history_new_v12 "
                    + "RENAME TO depreciation_usage_history");
            st.execute("CREATE INDEX IF NOT EXISTS idx_dep_usage_asset_period "
                    + "ON depreciation_usage_history(asset_code, period_year_month)");
            st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_dep_usage_asset_period_active "
                    + "ON depreciation_usage_history(asset_code, period_year_month) "
                    + "WHERE status = 'ACTIVE'");
        }
        createUsageTriggersV12(conn);
    }

    /**
     * 以 v12 新定義重建用量不可變觸發器（DROP＋CREATE；與遷移檔／schema.sql
     * §7c 相同定義：允許 voucher_id 補連結或作廢標記，其餘 UPDATE／DELETE 拒絕）。
     */
    private static void createUsageTriggersV12(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("DROP TRIGGER IF EXISTS trg_dep_usage_immutable_update");
            st.execute("CREATE TRIGGER trg_dep_usage_immutable_update "
                    + "BEFORE UPDATE ON depreciation_usage_history "
                    + "WHEN NOT ("
                    + "(OLD.voucher_id IS NULL AND NEW.voucher_id IS NOT NULL "
                    + "AND NEW.asset_code = OLD.asset_code "
                    + "AND NEW.period_year_month = OLD.period_year_month "
                    + "AND NEW.usage_amount = OLD.usage_amount "
                    + "AND NEW.estimated_total IS OLD.estimated_total "
                    + "AND NEW.operator = OLD.operator "
                    + "AND NEW.created_at = OLD.created_at "
                    + "AND NEW.status = OLD.status "
                    + "AND NEW.void_reason IS OLD.void_reason "
                    + "AND NEW.voided_by IS OLD.voided_by "
                    + "AND NEW.voided_at IS OLD.voided_at "
                    + "AND NEW.supersedes_id IS OLD.supersedes_id) "
                    + "OR "
                    + "(OLD.status = 'ACTIVE' AND NEW.status = 'VOID' "
                    + "AND OLD.void_reason IS NULL AND NEW.void_reason IS NOT NULL "
                    + "AND OLD.voided_by IS NULL AND NEW.voided_by IS NOT NULL "
                    + "AND OLD.voided_at IS NULL AND NEW.voided_at IS NOT NULL "
                    + "AND NEW.asset_code = OLD.asset_code "
                    + "AND NEW.period_year_month = OLD.period_year_month "
                    + "AND NEW.usage_amount = OLD.usage_amount "
                    + "AND NEW.estimated_total IS OLD.estimated_total "
                    + "AND NEW.voucher_id IS OLD.voucher_id "
                    + "AND NEW.operator = OLD.operator "
                    + "AND NEW.created_at = OLD.created_at "
                    + "AND NEW.supersedes_id IS OLD.supersedes_id)) "
                    + "BEGIN SELECT RAISE(ABORT, '折舊用量歷史為唯讀，禁止修改'); END");
            st.execute("DROP TRIGGER IF EXISTS trg_dep_usage_immutable_delete");
            st.execute("CREATE TRIGGER trg_dep_usage_immutable_delete "
                    + "BEFORE DELETE ON depreciation_usage_history "
                    + "BEGIN SELECT RAISE(ABORT, '折舊用量歷史為唯讀，禁止刪除'); END");
        }
    }

    /**
     * 遷移至 v13（保存屆滿實際銷毀，J 批，
     * MIGRATION-v13-destruction-execution.sql 的 Java 對等執行器，冪等）。
     *
     * <p>內容：voucher_attachments 新增 destroyed_at／destroyed_by／
     * destruction_batch_id（紀錄列不物理刪除，銷毀後 status 標記
     * DESTROYED）；custody_records 重建使 status CHECK 擴充 DESTROYED
     * 並新增相同銷毀標記欄位（既有列與 VOID 歷史原值保留，調閱紀錄
     * 不遺失）；新建 destruction_batches／destruction_batch_items
     * （雙人核准狀態機與申請清單快照）、destruction_certificates
     * （不可變銷毀證明，trigger 禁止 UPDATE／DELETE），並將既有
     * destruction_log 收納進 schema 單一事實來源。傳票／分錄列不動。</p>
     *
     * <p>冪等守衛：附件欄位以 columnExists 判斷補欄；custody_records
     * 以表定義是否含 DESTROYED 且銷毀欄位齊全判斷是否已是 v13 結構，
     * 已是新結構時不重建、不改寫資料（重跑不重置 DESTROYED 標記）；
     * 表缺失時以 v13 定義建表；部分欄位時動態重建並保留既有值。
     * 新表／索引／觸發器以 IF NOT EXISTS 補建。</p>
     *
     * <p>外鍵處理比照 {@link #migrateToV12}：單獨呼叫時於交易外關閉
     * foreign_keys、提交前 foreign_key_check、提交後還原；由
     * {@link #migrateSchema} 升級交易內呼叫時已於交易外關閉（呼叫端
     * 自有交易時以 legacy_alter_table＋defer_foreign_keys 延後檢查）。</p>
     */
    public static void migrateToV13(Connection conn) throws SQLException {
        boolean originAutoCommit = conn.getAutoCommit();
        boolean manageTransaction = originAutoCommit;
        boolean originForeignKeys = DbManager.foreignKeysEnabled(conn);
        boolean originLegacyAlterTable = legacyAlterTableEnabled(conn);
        if (manageTransaction) {
            DbManager.setForeignKeys(conn, false);
            conn.setAutoCommit(false);
        }
        try {
            try (Statement st = conn.createStatement()) {
                st.execute("PRAGMA legacy_alter_table = ON");
                st.execute("PRAGMA defer_foreign_keys = ON");
            }
            DbManager.ensureAttachmentTableV13(conn);
            DbManager.ensureCustodyTableV13(conn);
            DbManager.createDestructionTablesV13(conn);
            if (manageTransaction) {
                DbManager.assertForeignKeyCheck(conn);
                conn.commit();
            }
        } catch (Exception e) {
            if (manageTransaction) {
                conn.rollback();
            }
            throw new SQLException("遷移至 v13 失敗，已安全回滾: " + e.getMessage(), e);
        } finally {
            try (Statement st = conn.createStatement()) {
                st.execute("PRAGMA legacy_alter_table = "
                        + (originLegacyAlterTable ? "ON" : "OFF"));
            } catch (SQLException ignored) {
                // 連線已損壞時還原失敗不掩蓋原例外；legacy_alter_table 為連線狀態。
            }
            if (manageTransaction) {
                conn.setAutoCommit(originAutoCommit);
                DbManager.setForeignKeys(conn, originForeignKeys);
            }
        }
    }

    /**
     * 遷移至 v14（簽名圖檔 K 批，MIGRATION-v14-signature-images.sql
     * 的 Java 對等執行器，冪等）。
     *
     * <p>內容：新建 user_signatures（每位使用者簽名圖檔版本，更換保留
     * 舊版、版本號遞增，列不可 UPDATE／DELETE）與 vouchers 制單／審核
     * 簽名快照欄位（簽名版本識別＋圖檔 SHA-256；制單於建立草稿時、
     * 審核於過帳時由 VoucherService 在同一交易內快照）。舊傳票快照
     * 維持 NULL（未設定），不臆測簽名；第三簽維持文字歷程。只含加法，
     * 不移除、不弱化任何既有觸發器（已過帳快照受 trg_voucher_no_update
     * 全面保護）。簽名圖檔為內部簽核圖檔，不是政府 CA 電子簽章。</p>
     *
     * <p>執行方式與 {@link #migrateToV11} 相同：讀取 classpath 資源
     * {@code /sql/MIGRATION-v14-signature-images.sql} 逐句執行，ALTER
     * 句先以 PRAGMA table_info 檢查、欄位已存在時跳過，新表／索引／
     * 觸發器以 IF NOT EXISTS 補建。由 {@link #migrateSchema} 在 v14
     * 升級交易內呼叫；亦可單獨呼叫（自行管理交易）。</p>
     */
    public static void migrateToV14(Connection conn) throws SQLException {
        boolean originAutoCommit = conn.getAutoCommit();
        boolean manageTransaction = originAutoCommit;
        if (manageTransaction) {
            conn.setAutoCommit(false);
        }
        try {
            List<String> statements = DbManager.loadMigrationStatements("/sql/MIGRATION-v14-signature-images.sql");
            try (Statement st = conn.createStatement()) {
                for (String sql : statements) {
                    if (DbManager.isRedundantAddColumn(conn, sql)) {
                        continue;
                    }
                    st.execute(sql);
                }
            }
            if (manageTransaction) {
                conn.commit();
            }
        } catch (Exception e) {
            if (manageTransaction) {
                conn.rollback();
            }
            throw new SQLException("遷移至 v14 失敗，已安全回滾: " + e.getMessage(), e);
        } finally {
            if (manageTransaction) {
                conn.setAutoCommit(originAutoCommit);
            }
        }
    }

    /**
     * 遷移至 v15（L 批，MIGRATION-v15-batch-l.sql 的 Java 對等執行器，冪等）。
     *
     * <p>本批 L1+L2 內容（區段 1）：新建 report_note_fields 附註結構化
     * 欄位值子表（非「說明」欄位值；金額 value_minor 分、其餘 value_text；
     * 列不可 UPDATE／DELETE）。「說明」欄位即既有 report_notes.content，
     * 舊自由文字資料零改寫對應，不回填子表列；附註新類型
     * OTHER_COMPREHENSIVE_INCOME 為 note_type 文字值，不需 schema 變更。
     * 只含加法，不移除、不弱化任何既有觸發器。</p>
     *
     * <p>區段 2（L4）：各類所得扣繳率版本種子（tax_rate_versions 新
     * tax_type 值 {@code WH_<所得類別>_RES／_NONRES} 共 16 筆，既有表
     * 結構足夠、不改表；值沿用改版前程式寫死值，生效日為種子基準日、
     * 非法規施行日主張）。查無適用版本時程式退回同值 fallback，故已先
     * 升 v15（僅區段 1）而未跑區段 2 的帳套試算結果不變。</p>
     *
     * <p>區段 3（L5）：簽名圖檔銷毀政策——user_signatures 新增銷毀
     * 標記欄位（destroyed_at／destroyed_by／destruction_batch_id），
     * 不可變 trigger 調整為僅允許一次性銷毀標記（其餘欄位逐字不變、
     * DELETE 仍禁止，只增不減）；destruction_batches 新增 batch_type
     * （RETENTION／SIGNATURE）；destruction_batch_items 重建擴充
     * item_type CHECK 納入 SIGNATURE 並新增簽名快照欄位（既有列逐欄
     * 保留）。已先升 v15 而未跑區段 3 的帳套不會重跑本遷移，由
     * {@link #ensureSignatureDestructionSchema} 守衛於開庫與服務入口
     * 冪等補齊（披露於 migration 檔區段 3 註解）。L3／L6 無 schema
     * 變更。</p>
     *
     * <p>執行方式與 {@link #migrateToV14} 相同：讀取 classpath 資源
     * {@code /sql/MIGRATION-v15-batch-l.sql} 逐句執行，ALTER 句先以
     * PRAGMA table_info 檢查、欄位已存在時跳過，新表／索引／觸發器以
     * IF NOT EXISTS 補建。由 {@link #migrateSchema} 在 v15 升級交易內
     * 呼叫；亦可單獨呼叫（自行管理交易）。</p>
     */
    public static void migrateToV15(Connection conn) throws SQLException {
        boolean originAutoCommit = conn.getAutoCommit();
        boolean manageTransaction = originAutoCommit;
        if (manageTransaction) {
            conn.setAutoCommit(false);
        }
        try {
            List<String> statements = DbManager.loadMigrationStatements("/sql/MIGRATION-v15-batch-l.sql");
            try (Statement st = conn.createStatement()) {
                for (String sql : statements) {
                    if (DbManager.isRedundantAddColumn(conn, sql)) {
                        continue;
                    }
                    st.execute(sql);
                }
            }
            // 區段 3 守衛：SQL 檔已含等價語句，此處再冪等確認（例如
            // destruction 表由 ensure 路徑以舊定義先建時補齊 CHECK）。
            DbManager.ensureSignatureDestructionSchema(conn);
            if (manageTransaction) {
                conn.commit();
            }
        } catch (Exception e) {
            if (manageTransaction) {
                conn.rollback();
            }
            throw new SQLException("遷移至 v15 失敗，已安全回滾: " + e.getMessage(), e);
        } finally {
            if (manageTransaction) {
                conn.setAutoCommit(originAutoCommit);
            }
        }
    }

    /**
     * 遷移至 v16（R 批，MIGRATION-v16-contract-accounts.sql 的 Java
     * 對等執行器，冪等）。
     *
     * <p>內容（商業會計處理準則 2026-07-03 修正，經濟部經商字第
     * 11568001020號令，修正第 15、25、26、33～35、45 條，2028-01-01
     * 施行，得自願自 2026 會計年度提前適用；全國法規資料庫
     * pcode=J0080010）：新增科目 1125 合約資產（ASSET／DEBIT／末級／
     * CURRENT，第 15 條流動資產；比照 1122 不掛 parent）與 2135 合約
     * 負債（LIABILITY／CREDIT／末級／CURRENT，第 25 條流動負債），
     * 科目表 68 → 70 筆；2130 預收款項名稱不改，口徑依第 25 條縮小為
     * 非合約負債部分（文件註記）。法規版本登記商業會計處理準則 v2
     * （effective_date 2028-01-01、applicable_year 2026 自願提前適用
     * 年度、policy_version v2，transition_note 為 P4 結構化前綴
     * AMENDMENT＋官方來源＋自由文字說明）；既有 v1 列不改寫。只含
     * 加法（INSERT OR IGNORE），不移除、不弱化任何既有觸發器；帳套已
     * 自行建立同代號科目或登記同名 v2 者不覆寫。法規版本標籤不驅動
     * 程式邏輯：currentVersion 取生效日最晚者，v2 登記後即為現行標籤
     * （2028 施行前亦同）。</p>
     *
     * <p>執行方式與 {@link #migrateToV15} 相同：讀取 classpath 資源
     * {@code /sql/MIGRATION-v16-contract-accounts.sql} 逐句執行。由
     * {@link #migrateSchema} 在 v16 升級交易內呼叫；亦可單獨呼叫
     * （自行管理交易）。</p>
     */
    public static void migrateToV16(Connection conn) throws SQLException {
        boolean originAutoCommit = conn.getAutoCommit();
        boolean manageTransaction = originAutoCommit;
        if (manageTransaction) {
            conn.setAutoCommit(false);
        }
        try {
            List<String> statements = DbManager.loadMigrationStatements("/sql/MIGRATION-v16-contract-accounts.sql");
            try (Statement st = conn.createStatement()) {
                for (String sql : statements) {
                    if (DbManager.isRedundantAddColumn(conn, sql)) {
                        continue;
                    }
                    st.execute(sql);
                }
            }
            if (manageTransaction) {
                conn.commit();
            }
        } catch (Exception e) {
            if (manageTransaction) {
                conn.rollback();
            }
            throw new SQLException("遷移至 v16 失敗，已安全回滾: " + e.getMessage(), e);
        } finally {
            if (manageTransaction) {
                conn.setAutoCommit(originAutoCommit);
            }
        }
    }

    /**
     * 遷移至 v17（AQ 批帳冊本體銷毀，
     * MIGRATION-v17-ledger-destruction.sql 的 Java 對等執行器，冪等）。
     *
     * <p>內容：destruction_batches.batch_type CHECK 擴充 LEDGER、
     * destruction_batch_items.item_type CHECK 擴充 VOUCHER（兩表重建
     * 逐欄複製既有列，批次／項目／證明資料與證明不可變 trigger 保留），
     * 並補建未結 VOUCHER 項目唯一索引（item_key）。只擴充 CHECK 列舉，
     * 不刪資料、不弱化任何觸發器。</p>
     *
     * <p>冪等守衛：兩表定義已含 LEDGER／VOUCHER 時僅補建索引、唯讀
     * 檢查，不重建表、不改寫資料（故可於開庫守衛與銷毀服務入口重複
     * 呼叫）；表缺失時先以現行定義建表。外鍵處理比照
     * {@link #migrateToV13}：單獨呼叫時於交易外關閉 foreign_keys、
     * 提交前 foreign_key_check、提交後還原；由 {@link #migrateSchema}
     * 升級交易內呼叫時已於交易外關閉（呼叫端自有交易時以
     * legacy_alter_table＋defer_foreign_keys 延後檢查）。</p>
     */
    public static void migrateToV17(Connection conn) throws SQLException {
        if (!DbManager.tableExists(conn, "destruction_batches")
                || !DbManager.tableExists(conn, "destruction_batch_items")
                || !DbManager.tableExists(conn, "destruction_certificates")) {
            DbManager.createDestructionTablesV13(conn);
        }
        // 部分升級帳套（已升 v15 僅區段 1、2，尚無 batch_type／簽名
        // 快照欄位）直接升 v17 時，先以 L5 守衛補齊欄位，表重建複製
        // 語句才有欄位可複製（守衛新建欄位 CHECK 已含 LEDGER／VOUCHER）。
        if (!DbManager.columnExists(conn, "destruction_batches", "batch_type")
                || !DbManager.columnExists(conn, "destruction_batch_items", "signature_id")) {
            DbManager.ensureSignatureDestructionSchema(conn);
        }
        String batchesSql = tableSql(conn, "destruction_batches");
        String itemsSql = tableSql(conn, "destruction_batch_items");
        boolean batchesCurrent = batchesSql != null && batchesSql.contains("LEDGER");
        boolean itemsCurrent = itemsSql != null && itemsSql.contains("VOUCHER");
        if (batchesCurrent && itemsCurrent) {
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_destruction_item_voucher_open "
                        + "ON destruction_batch_items(item_key) "
                        + "WHERE item_type = 'VOUCHER' "
                        + "AND status IN ('PENDING', 'FAILED')");
            }
            return;
        }
        boolean originAutoCommit = conn.getAutoCommit();
        boolean manageTransaction = originAutoCommit;
        boolean originForeignKeys = DbManager.foreignKeysEnabled(conn);
        boolean originLegacyAlterTable = legacyAlterTableEnabled(conn);
        if (manageTransaction) {
            DbManager.setForeignKeys(conn, false);
            conn.setAutoCommit(false);
        }
        try {
            try (Statement st = conn.createStatement()) {
                st.execute("PRAGMA legacy_alter_table = ON");
                st.execute("PRAGMA defer_foreign_keys = ON");
            }
            List<String> statements =
                    DbManager.loadMigrationStatements("/sql/MIGRATION-v17-ledger-destruction.sql");
            try (Statement st = conn.createStatement()) {
                for (String sql : statements) {
                    st.execute(sql);
                }
            }
            if (manageTransaction) {
                DbManager.assertForeignKeyCheck(conn);
                conn.commit();
            }
        } catch (Exception e) {
            if (manageTransaction) {
                conn.rollback();
            }
            throw new SQLException("遷移至 v17 失敗，已安全回滾: " + e.getMessage(), e);
        } finally {
            try (Statement st = conn.createStatement()) {
                st.execute("PRAGMA legacy_alter_table = "
                        + (originLegacyAlterTable ? "ON" : "OFF"));
            } catch (SQLException ignored) {
                // 連線已損壞時還原失敗不掩蓋原例外；legacy_alter_table 為連線狀態。
            }
            if (manageTransaction) {
                conn.setAutoCommit(originAutoCommit);
                DbManager.setForeignKeys(conn, originForeignKeys);
            }
        }
    }

    /** 讀取表定義 SQL（sqlite_master）；表不存在時回傳 null。 */
    private static String tableSql(Connection conn, String table) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT sql FROM sqlite_master WHERE type = 'table' AND name = ?")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

}
