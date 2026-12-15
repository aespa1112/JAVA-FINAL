package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AccountDao;
import com.ledger.dao.AuditDao;
import com.ledger.dao.FiscalPeriodDao;
import com.ledger.dao.VoucherDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.policy.RetentionPolicy;
import com.ledger.service.AttachmentService;
import com.ledger.service.ClosingService;
import com.ledger.service.RetentionPolicyService;
import com.ledger.service.VoucherService;
import org.junit.jupiter.api.*;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Workstream C：保存年限閘門、審計雜湊鏈、附件雜湊／大小／白名單／保留連動。
 * 測試資料庫與 LedgerSystemTest 分離（data/test_retention_audit.db），不動原測試檔。
 */
@TestMethodOrder(MethodOrderer.DisplayName.class)
public class RetentionAuditTest {

    private static final String TEST_DB_PATH = "data/test_retention_audit.db";

    private VoucherService voucherService;
    private VoucherDao voucherDao;
    private AccountDao accountDao;
    private FiscalPeriodDao periodDao;
    private AuditDao auditDao;
    private ClosingService closingService;
    private RetentionPolicyService retentionService;
    private AttachmentService attachmentService;

    @BeforeEach
    void setUp() throws SQLException, IOException {
        DbManager.closeCurrent();
        Path testDb = Paths.get(TEST_DB_PATH);
        Files.deleteIfExists(testDb);
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-wal"));
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-shm"));

        SessionContext.clear();
        System.setProperty("ledger.test", "true");
        SessionContext.enableTestIdentityProvider("Amy");
        DbManager.switchDatabase(TEST_DB_PATH);

        voucherDao = new VoucherDao();
        accountDao = new AccountDao();
        periodDao = new FiscalPeriodDao();
        auditDao = new AuditDao();
        voucherService = new VoucherService(voucherDao, periodDao, auditDao, accountDao);
        closingService = new ClosingService(periodDao, auditDao);
        retentionService = new RetentionPolicyService();
        attachmentService = new AttachmentService();
        // 建出 retention / destruction 表，避免首個斷言受延遲建表影響。
        try (Connection conn = DbManager.get()) {
            retentionService.ensureTables(conn);
            attachmentService.ensureTable(conn);
        }
    }

    @AfterEach
    void tearDown() throws IOException {
        SessionContext.clear();
        DbManager.closeCurrent();
        Path attachDir = Paths.get("attachments", "test_retention_audit");
        if (Files.exists(attachDir)) {
            try (var stream = Files.walk(attachDir)) {
                stream.sorted(Comparator.reverseOrder()).forEach(f -> {
                    try { Files.deleteIfExists(f); } catch (Exception ignored) {}
                });
            }
        }
    }

    // ---------- helpers ----------

    private VoucherEntry entry(String accountCode, String debitStr, String creditStr) throws SQLException {
        var acc = accountDao.findByCode(accountCode)
                .orElseThrow(() -> new IllegalArgumentException("Unknown account: " + accountCode));
        return new VoucherEntry(0, acc.id(), "測試分錄",
                new BigDecimal(debitStr), new BigDecimal(creditStr));
    }

    private Voucher postedVoucher(String date, String summary) throws SQLException {
        var entries = List.of(
                entry("1101", "1000.00", "0"),
                entry("4101", "0", "1000.00"));
        Voucher draft = voucherService.createDraft(date, summary, "Amy", entries);
        voucherService.post(draft.id(), "Bob");
        return voucherDao.findById(draft.id()).orElseThrow();
    }

    private Voucher draftVoucher(String date, String summary) throws SQLException {
        var entries = List.of(
                entry("1101", "1000.00", "0"),
                entry("4101", "0", "1000.00"));
        return voucherService.createDraft(date, summary, "Amy", entries);
    }

    /** 關閉指定年度全部 12 個月（期間須先存在；期間內不可有草稿傳票）。 */
    private void closeYear(int year) throws SQLException {
        try (Connection conn = DbManager.get()) {
            for (int m = 1; m <= 12; m++) {
                periodDao.getOrCreate(conn, year, m);
            }
        }
        for (int m = 1; m <= 12; m++) {
            closingService.closePeriod(year, m, "Bob");
        }
    }

    private int countDestructionLog() throws SQLException {
        try (Connection conn = DbManager.get();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM destruction_log")) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    private int countAuditAction(String action) throws SQLException {
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM audit_log WHERE action = ?")) {
            ps.setString(1, action);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private Path tempFile(String suffix, byte[] content) throws IOException {
        Path p = Files.createTempFile("retention-test-", suffix);
        Files.write(p, content);
        return p;
    }

    // ---------- 1. 保存年限：未屆滿拒絕 ----------

    @Test
    @DisplayName("C01: 憑證未滿 5 年拒絕銷毀")
    void testC01_VoucherBefore5YearsRejected() {
        BusinessException be = assertThrows(BusinessException.class, () ->
                retentionService.recordDestructionApproval(
                        "VOUCHER", "2025-0001", "測試銷毀", "Bob",
                        2025, LocalDate.of(2030, 6, 1), false));
        assertTrue(be.getMessage().contains("未達法定保存年限"), be.getMessage());
    }

    @Test
    @DisplayName("C02: 帳簿／報表未滿 10 年拒絕銷毀")
    void testC02_BookBefore10YearsRejected() {
        BusinessException be = assertThrows(BusinessException.class, () ->
                retentionService.recordDestructionApproval(
                        "BOOK", "2025", "測試銷毀", "Bob",
                        2025, LocalDate.of(2034, 12, 31), false));
        assertTrue(be.getMessage().contains("未達法定保存年限"), be.getMessage());

        BusinessException be2 = assertThrows(BusinessException.class, () ->
                retentionService.recordDestructionApproval(
                        "REPORT", "2025", "測試銷毀", "Bob",
                        2025, LocalDate.of(2035, 12, 31), false));
        assertTrue(be2.getMessage().contains("未達法定保存年限"), be2.getMessage());
    }

    @Test
    @DisplayName("C03: 屆滿後 CHECKER＋理由核准成功（須先登記實際完成日），並寫入 destruction_log 與 audit_log")
    void testC03_ApprovedAfterExpiry() throws SQLException {
        // P0-05 拒絕制：未登錄實際決算完成日的年度一律拒絕核准，故先登記 2020 年度實際完成日。
        retentionService.recordAnnualClosingCompletion(2020, LocalDate.of(2021, 5, 1), "Bob");
        retentionService.recordDestructionApproval(
                "VOUCHER", "2020-0001", "保存年限屆滿，依規定銷毀", "Bob",
                2020, LocalDate.of(2026, 12, 10), false);
        assertEquals(1, countDestructionLog());
        assertEquals(1, countAuditAction("DESTROY_APPROVE"));

        try (Connection conn = DbManager.get();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT fiscal_year, retention_years FROM destruction_log")) {
            assertTrue(rs.next());
            assertEquals(2020, rs.getInt("fiscal_year"));
            assertEquals(5, rs.getInt("retention_years"));
        }
    }

    @Test
    @DisplayName("C04: 非 CHECKER（MAKER／AUDITOR）核准一律拒絕")
    void testC04_NonCheckerRejected() {
        BusinessException be1 = assertThrows(BusinessException.class, () ->
                retentionService.recordDestructionApproval(
                        "VOUCHER", "2020-0001", "理由", "Amy",
                        2020, LocalDate.of(2026, 12, 10), false));
        assertTrue(be1.getMessage().contains("僅限會計師"), be1.getMessage());

        BusinessException be2 = assertThrows(BusinessException.class, () ->
                retentionService.recordDestructionApproval(
                        "VOUCHER", "2020-0001", "理由", "Charlie",
                        2020, LocalDate.of(2026, 12, 10), false));
        assertTrue(be2.getMessage().contains("僅限會計師"), be2.getMessage());
        assertEquals(0, countDestructionLogSafe());
    }

    @Test
    @DisplayName("C05: 理由空白拒絕銷毀")
    void testC05_EmptyReasonRejected() {
        assertThrows(BusinessException.class, () ->
                retentionService.recordDestructionApproval(
                        "VOUCHER", "2020-0001", "   ", "Bob",
                        2020, LocalDate.of(2026, 12, 10), false));
        assertThrows(BusinessException.class, () ->
                retentionService.recordDestructionApproval(
                        "VOUCHER", "2020-0001", null, "Bob",
                        2020, LocalDate.of(2026, 12, 10), false));
        assertEquals(0, countDestructionLogSafe());
    }

    private int countDestructionLogSafe() {
        try {
            return countDestructionLog();
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    // ---------- 2. 未了結事項 ----------

    @Test
    @DisplayName("C06: 未了結旗標為真時，即使年限屆滿亦拒絕")
    void testC06_UnsettledFlagRejected() {
        BusinessException be = assertThrows(BusinessException.class, () ->
                retentionService.recordDestructionApproval(
                        "VOUCHER", "2020-0001", "理由", "Bob",
                        2020, LocalDate.of(2026, 12, 10), true));
        assertTrue(be.getMessage().contains("未了結"), be.getMessage());
    }

    @Test
    @DisplayName("C07: DB 判定未了結：草稿→未了結；過帳但期間未結→未了結；期間全結→已了結")
    void testC07_UnsettledDerivedFromDb() throws SQLException {
        Voucher draft = draftVoucher("2020-06-01", "未了結判定用草稿");
        assertTrue(retentionService.isUnsettled("VOUCHER", String.valueOf(draft.id())),
                "草稿傳票應為未了結");

        voucherService.post(draft.id(), "Bob");
        assertTrue(retentionService.isUnsettled("VOUCHER", String.valueOf(draft.id())),
                "已過帳但所屬期間未結帳，應為未了結");
        assertTrue(retentionService.isUnsettled("BOOK", "2020"),
                "2020 年度尚有未結期間，帳簿應為未了結");

        closeYear(2020);
        assertFalse(retentionService.isUnsettled("VOUCHER", String.valueOf(draft.id())),
                "過帳且期間已結，應為已了結");
        assertFalse(retentionService.isUnsettled("BOOK", "2020"));
        assertTrue(retentionService.isUnsettled("VOUCHER", "999999"),
                "查無傳票應視為未了結（fail-closed）");
    }

    @Test
    @DisplayName("C08: 四參數舊簽章可由 DB 推導年度並核准（已過帳、已結帳、已屆滿、已登記實際完成日）")
    void testC08_LegacySignatureDerivesFiscalYear() throws SQLException {
        Voucher v = postedVoucher("2020-06-01", "舊簽章推導用");
        closeYear(2020);
        // P0-05 拒絕制：未登錄實際決算完成日的年度一律拒絕核准，故先登記 2020 年度實際完成日。
        retentionService.recordAnnualClosingCompletion(2020, LocalDate.of(2021, 5, 1), "Bob");
        retentionService.recordDestructionApproval(
                "VOUCHER", String.valueOf(v.id()), "保存年限屆滿銷毀", "Bob");
        assertEquals(1, countDestructionLogSafe());
    }

    // ---------- 3. 會計年度終了日起算 ----------

    @Test
    @DisplayName("C09: 起算日為決算程序終了日（預設次年 6 月 30 日），非紀錄日亦非 12/31")
    void testC09_FiscalYearEndAsStartDate() {
        // 2025-01-10 的憑證：舊演算法（紀錄日＋5 年）會在 2030-06-01 誤判合格；
        // 正確演算法以決算終了日 2026-06-30 起算，2030-06-01 仍不合格。
        assertFalse(retentionService.isEligibleForDestruction(
                "VOUCHER", LocalDate.of(2025, 1, 10), LocalDate.of(2030, 6, 1)));
        // 2025 年 12 月憑證：2030 年 1 月不合格（任務指定案例）。
        assertFalse(retentionService.isEligibleForDestruction(
                "VOUCHER", LocalDate.of(2025, 12, 15), LocalDate.of(2030, 1, 15)));
        // 屆滿日當天（2031-06-30）仍不合格，翌日（2031-07-01）才合格。
        assertFalse(retentionService.isEligibleForDestruction("VOUCHER", 2025, LocalDate.of(2031, 6, 30)));
        assertTrue(retentionService.isEligibleForDestruction("VOUCHER", 2025, LocalDate.of(2031, 7, 1)));
        assertEquals(LocalDate.of(2025, 12, 31), RetentionPolicyService.fiscalYearEnd(2025));
        assertEquals(LocalDate.of(2026, 6, 30),
                RetentionPolicy.closingCompletionDateDefault(2025));
        assertEquals(LocalDate.of(2031, 6, 30), retentionService.retentionExpiryDate("VOUCHER", 2025));
        // 帳簿 10 年：2020 年度須到 2031-07-01 才合格。
        assertFalse(retentionService.isEligibleForDestruction("BOOK", 2020, LocalDate.of(2031, 6, 30)));
        assertTrue(retentionService.isEligibleForDestruction("BOOK", 2020, LocalDate.of(2031, 7, 1)));
    }

    @Test
    @DisplayName("C09b: 指定決算終了日後，保存屆滿日以該日為起算基準")
    void testC09b_CustomClosingCompletionDate() throws SQLException {
        retentionService.setClosingCompletionDate(2025, LocalDate.of(2026, 4, 15), "Bob");
        assertEquals(LocalDate.of(2026, 4, 15), retentionService.getClosingCompletionDate(2025));
        assertEquals(LocalDate.of(2031, 4, 15), retentionService.retentionExpiryDate("VOUCHER", 2025));
        assertFalse(retentionService.isEligibleForDestruction("VOUCHER", 2025, LocalDate.of(2031, 4, 15)));
        assertTrue(retentionService.isEligibleForDestruction("VOUCHER", 2025, LocalDate.of(2031, 4, 16)));
        // 同一年度的報表亦以該決算終了日起算（2026-04-15＋10 年＝2036-04-15）
        assertEquals(LocalDate.of(2036, 4, 15), retentionService.retentionExpiryDate("REPORT", 2025));
        // 未設定年度仍以預設次年 6 月 30 日起算
        assertEquals(LocalDate.of(2035, 6, 30), retentionService.retentionExpiryDate("REPORT", 2024));
    }

    @Test
    @DisplayName("C09c: 決算終了日不得早於該年 12 月 31 日（12/31 當日可接受，與新 API 統一）")
    void testC09c_InvalidClosingCompletionDateRejected() {
        assertThrows(BusinessException.class, () ->
                retentionService.setClosingCompletionDate(2025, LocalDate.of(2025, 12, 30), "Bob"));
        assertThrows(BusinessException.class, () ->
                retentionService.setClosingCompletionDate(2025, LocalDate.of(2025, 6, 30), "Bob"));
        // A3 統一後 12/31 當日可接受（原舊 API 嚴格晚於 12/31 規則已廢止）。
        retentionService.setClosingCompletionDate(2025, LocalDate.of(2025, 12, 31), "Bob");
        assertEquals(LocalDate.of(2025, 12, 31), retentionService.getClosingCompletionDate(2025));
    }

    // ---------- 4. 審計雜湊鏈 ----------

    @Test
    @DisplayName("C10: 乾淨日誌雜湊鏈驗證通過，且 prev_hash 正確串連")
    void testC10_CleanChainVerifies() throws SQLException {
        try (Connection conn = DbManager.get()) {
            auditDao.log(conn, "TEST_A", "vouchers", 1L, "Amy", null, "a");
            auditDao.log(conn, "TEST_B", "vouchers", 2L, "Bob", "a", "b");
            auditDao.log(conn, "TEST_C", "vouchers", 3L, "Bob", null, null);
        }
        var result = auditDao.verifyAuditChain();
        assertTrue(result.valid(), "乾淨日誌應驗證通過，問題：" + result.problems());
        assertTrue(result.brokenIds().isEmpty());

        var rows = auditDao.findAll(10);
        // 新鮮測試庫建庫時 DbManager 會寫一筆 SCHEMA_MIGRATE 遷移稽核
        // （recordMigrationAudit，v9 起），故共 4 筆：遷移 1 筆＋測試 3 筆。
        assertEquals(4, rows.size());
        // 依 id 升冪檢查串連：首筆 prev=GENESIS，其後 prev=前筆 hash。
        // （註：List.reversed() 為 Java 21 API，本專案為 Java 17，故以顯式反轉取代。）
        var asc = new java.util.ArrayList<>(rows);
        java.util.Collections.reverse(asc);
        assertEquals("SCHEMA_MIGRATE", asc.get(0).action(), "首筆應為建庫遷移稽核");
        assertEquals(AuditDao.GENESIS_PREV_HASH, asc.get(0).prevHash());
        assertEquals(asc.get(0).hash(), asc.get(1).prevHash());
        assertEquals(asc.get(1).hash(), asc.get(2).prevHash());
        assertEquals(asc.get(2).hash(), asc.get(3).prevHash());
        assertNotNull(asc.get(0).hash());
        assertEquals(64, asc.get(0).hash().length(), "SHA-256 十六進位應為 64 字元");
    }

    @Test
    @DisplayName("C11: 竄改任一欄位後雜湊鏈驗證失敗並指出損壞列")
    void testC11_TamperingDetected() throws SQLException {
        long secondId;
        try (Connection conn = DbManager.get()) {
            auditDao.log(conn, "TEST_A", "vouchers", 1L, "Amy", null, "a");
            auditDao.log(conn, "TEST_B", "vouchers", 2L, "Bob", "a", "b");
            auditDao.log(conn, "TEST_C", "vouchers", 3L, "Bob", null, null);
            secondId = auditDao.findAll(10).stream()
                    .filter(r -> "TEST_B".equals(r.action()))
                    .findFirst().orElseThrow().id();
        }
        assertTrue(auditDao.verifyAuditChain().valid());

        // 測試內直接竄改：審計日誌 trigger 禁止 UPDATE，須先移除 trigger 再改。
        try (Connection conn = DbManager.get();
             Statement st = conn.createStatement()) {
            st.execute("DROP TRIGGER IF EXISTS trg_audit_immutable_update");
            st.executeUpdate("UPDATE audit_log SET new_data = 'TAMPERED' WHERE id = " + secondId);
        }
        try {
            var result = auditDao.verifyAuditChain();
            assertFalse(result.valid(), "竄改後驗證必須失敗");
            assertTrue(result.brokenIds().contains(secondId),
                    "損壞列應包含被竄改的 id=" + secondId + "，實際：" + result.brokenIds());
            assertFalse(result.problems().isEmpty());
        } finally {
            // 恢復全部 trigger（含審計不可變 trigger）。
            try (Connection conn = DbManager.get()) {
                DbManager.upgradeTriggers(conn);
            }
        }
    }

    @Test
    @DisplayName("C12: 雜湊鏈標準格式可重現（canonical 字串＋SHA-256）")
    void testC12_CanonicalFormatReproducible() {
        String canonical = AuditDao.canonicalString(
                "GENESIS", "POST", "vouchers", 7L, "Bob", "DRAFT", "POSTED", "2026-01-01 10:00:00");
        assertEquals("GENESIS|POST|vouchers|7|Bob|DRAFT|POSTED|2026-01-01 10:00:00", canonical);
        String hash = AuditDao.computeHash(
                "GENESIS", "POST", "vouchers", 7L, "Bob", "DRAFT", "POSTED", "2026-01-01 10:00:00");
        assertEquals(64, hash.length());
        assertEquals(hash, AuditDao.computeHash(
                "GENESIS", "POST", "vouchers", 7L, "Bob", "DRAFT", "POSTED", "2026-01-01 10:00:00"));
        // null 欄位視為空字串。
        assertEquals("GENESIS|POST|vouchers||Bob|||2026-01-01 10:00:00",
                AuditDao.canonicalString("GENESIS", "POST", "vouchers", null, "Bob", null, null, "2026-01-01 10:00:00"));
    }

    // ---------- 5. 附件 ----------

    @Test
    @DisplayName("C13: 上傳附件存入 SHA-256，驗證通過")
    void testC13_AttachmentHashStoredAndVerified() throws Exception {
        Voucher v = postedVoucher("2026-11-05", "附件雜湊測試");
        byte[] content = "原始憑證掃描檔內容".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Path src = tempFile(".pdf", content);
        try {
            var att = attachmentService.addAttachment(v.id(), src, "發票掃描", "Amy");
            assertNotNull(att.sha256Hex());
            assertEquals(AttachmentService.sha256Hex(content), att.sha256Hex());
            assertEquals(content.length, att.fileSize());

            var verification = attachmentService.verifyAttachment(att.id());
            assertEquals("VERIFIED", verification.status());
            assertTrue(verification.verified());
            assertEquals(att.sha256Hex(), verification.actualHash());

            var listed = attachmentService.listByVoucher(v.id());
            assertEquals(1, listed.size());
            assertEquals(att.sha256Hex(), listed.get(0).sha256Hex());
        } finally {
            Files.deleteIfExists(src);
        }
    }

    @Test
    @DisplayName("C14: 附件檔案遭竄改後驗證為 MISMATCH，讀取被拒")
    void testC14_AttachmentTamperDetected() throws Exception {
        Voucher v = postedVoucher("2026-11-05", "附件竄改測試");
        Path src = tempFile(".pdf", "原始內容".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        try {
            var att = attachmentService.addAttachment(v.id(), src, null, "Amy");
            Files.write(Paths.get(att.storedPath()),
                    "被竄改的內容".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var verification = attachmentService.verifyAttachment(att.id());
            assertEquals("MISMATCH", verification.status());
            assertFalse(verification.verified());
            BusinessException be = assertThrows(BusinessException.class, () ->
                    attachmentService.readAttachment(att.id(), "Charlie"));
            assertTrue(be.getMessage().contains("雜湊不符"), be.getMessage());
        } finally {
            Files.deleteIfExists(src);
        }
    }

    @Test
    @DisplayName("C15: 舊版無雜湊附件視為 UNVERIFIED，不宣稱已驗證，但可讀取")
    void testC15_LegacyAttachmentUnverified() throws Exception {
        Voucher v = postedVoucher("2026-11-05", "舊檔附件測試");
        Path dir = Paths.get("attachments", "test_retention_audit", String.valueOf(v.id()));
        Files.createDirectories(dir);
        Path legacyFile = dir.resolve("legacy.pdf");
        Files.write(legacyFile, "舊版附件".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        long attId;
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "INSERT INTO voucher_attachments (voucher_id, file_name, stored_path, file_size, uploaded_by, sha256_hex) "
                     + "VALUES (?,?,?,?,?,NULL)", Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, v.id());
            ps.setString(2, "legacy.pdf");
            ps.setString(3, legacyFile.toString().replace('\\', '/'));
            ps.setLong(4, Files.size(legacyFile));
            ps.setString(5, "Amy");
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                attId = keys.next() ? keys.getLong(1) : 0;
            }
        }
        var verification = attachmentService.verifyAttachment(attId);
        assertEquals("UNVERIFIED_LEGACY", verification.status());
        assertFalse(verification.verified());
        // 舊檔仍可讀取（不阻擋業務），但呼叫端須知其未經驗證。
        assertEquals(legacyFile, attachmentService.readAttachment(attId, "Charlie"));
    }

    @Test
    @DisplayName("C16: 超過 10 MB 的附件被拒絕")
    void testC16_OversizeAttachmentRejected() throws Exception {
        Voucher v = draftVoucher("2026-11-05", "超大附件測試");
        byte[] big = new byte[(int) AttachmentService.MAX_FILE_SIZE_BYTES + 1];
        Path src = tempFile(".pdf", big);
        try {
            BusinessException be = assertThrows(BusinessException.class, () ->
                    attachmentService.addAttachment(v.id(), src, null, "Amy"));
            assertTrue(be.getMessage().contains("10 MB"), be.getMessage());
            assertTrue(attachmentService.listByVoucher(v.id()).isEmpty());
        } finally {
            Files.deleteIfExists(src);
        }
    }

    @Test
    @DisplayName("C17: 白名單外副檔名被拒絕，白名單內（xlsx）可上傳")
    void testC17_ExtensionWhitelistEnforced() throws Exception {
        Voucher v = draftVoucher("2026-11-05", "副檔名測試");
        Path exe = tempFile(".exe", "x".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Path gif = tempFile(".gif", "x".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        // 無副檔名檔案：直接以不含「.」的檔名建立（createTempFile 會補上副檔名，不適用）。
        Path noExt = Paths.get(System.getProperty("java.io.tmpdir"),
                "retention-test-noext-" + System.nanoTime());
        Files.write(noExt, "x".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Path xlsx = tempFile(".xlsx", "x".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        try {
            assertThrows(BusinessException.class, () ->
                    attachmentService.addAttachment(v.id(), exe, null, "Amy"));
            assertThrows(BusinessException.class, () ->
                    attachmentService.addAttachment(v.id(), gif, null, "Amy"));
            assertThrows(BusinessException.class, () ->
                    attachmentService.addAttachment(v.id(), noExt, null, "Amy"));
            var att = attachmentService.addAttachment(v.id(), xlsx, null, "Amy");
            assertNotNull(att.sha256Hex());
        } finally {
            Files.deleteIfExists(exe);
            Files.deleteIfExists(gif);
            Files.deleteIfExists(noExt);
            Files.deleteIfExists(xlsx);
        }
    }

    // ---------- 6. 附件保留連動 ----------

    @Test
    @DisplayName("C18: 已過帳附件二參數刪除被拒；屆滿後單人三參數銷毀被封堵並導向雙人批次（J 批），未屆滿拒絕")
    void testC18_AttachmentRetentionGate() throws Exception {
        // 2020 年度：已過帳、期間全結、已屆滿、已登記實際完成日；
        // J 批起單人三參數路徑封堵實際刪除，實際銷毀改走雙人批次流程。
        Voucher old = postedVoucher("2020-06-01", "舊附件保留測試");
        closeYear(2020);
        // P0-05 拒絕制：未登錄實際決算完成日的年度一律拒絕核准，故先登記 2020 年度實際完成日。
        retentionService.recordAnnualClosingCompletion(2020, LocalDate.of(2021, 5, 1), "Bob");
        Path srcOld = tempFile(".pdf", "舊附件".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        AttachmentService.Attachment attOld;
        try {
            attOld = attachmentService.addAttachment(old.id(), srcOld, null, "Amy");
        } finally {
            Files.deleteIfExists(srcOld);
        }
        assertThrows(BusinessException.class, () ->
                attachmentService.deleteAttachment(attOld.id(), "Bob"));
        BusinessException blocked = assertThrows(BusinessException.class, () ->
                attachmentService.deleteAttachment(attOld.id(), "Bob", "保存年限屆滿銷毀"));
        assertTrue(blocked.getMessage().contains("單人核准銷毀已停用"), blocked.getMessage());
        assertTrue(blocked.getMessage().contains("雙人批次流程"), blocked.getMessage());
        assertEquals(1, attachmentService.listByVoucher(old.id()).size(),
                "單人路徑不得刪除附件紀錄列");
        assertTrue(Files.exists(Paths.get(attOld.storedPath())), "單人路徑不得刪除附件檔案");
        assertEquals(0, countDestructionLogSafe(), "單人路徑不得建立銷毀核准紀錄");
        assertTrue(countAuditAction("DESTROY_DENIED") >= 1, "封堵須寫 DESTROY_DENIED 審計");

        // 2025 年度：已過帳、期間全結、但未屆滿（須至 2031）→ 核准銷毀亦拒絕。
        Voucher recent = postedVoucher("2025-06-01", "新附件保留測試");
        closeYear(2025);
        Path srcNew = tempFile(".pdf", "新附件".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        AttachmentService.Attachment attNew;
        try {
            attNew = attachmentService.addAttachment(recent.id(), srcNew, null, "Amy");
        } finally {
            Files.deleteIfExists(srcNew);
        }
        BusinessException be = assertThrows(BusinessException.class, () ->
                attachmentService.deleteAttachment(attNew.id(), "Bob", "提早銷毀"));
        assertTrue(be.getMessage().contains("未達法定保存年限"), be.getMessage());
        assertEquals(1, attachmentService.listByVoucher(recent.id()).size());
    }

    @Test
    @DisplayName("C19: 草稿傳票附件仍可由制單人直接刪除（保存時鐘尚未起算）")
    void testC19_DraftAttachmentDirectDelete() throws Exception {
        Voucher draft = draftVoucher("2026-11-05", "草稿附件刪除測試");
        Path src = tempFile(".txt", "草稿附件".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        try {
            var att = attachmentService.addAttachment(draft.id(), src, null, "Amy");
            attachmentService.deleteAttachment(att.id(), "Amy");
            assertTrue(attachmentService.listByVoucher(draft.id()).isEmpty());
        } finally {
            Files.deleteIfExists(src);
        }
    }

    @Test
    @DisplayName("C21: 草稿附件三參數銷毀亦受保存閘門（D 批統一）——未屆滿拒絕、未登記決算日拒絕、屆滿且已登記仍封堵單人刪除並導向雙人批次（J 批）")
    void testC21_DraftAttachmentDestructionGate() throws Exception {
        // 未屆滿：2025 年度草稿（保存須至 2031）→ 核准銷毀拒絕，附件保留。
        Voucher recentDraft = draftVoucher("2025-06-01", "草稿附件核准銷毀測試-未屆滿");
        Path srcRecent = tempFile(".pdf", "草稿附件".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        AttachmentService.Attachment attRecent;
        try {
            attRecent = attachmentService.addAttachment(recentDraft.id(), srcRecent, null, "Amy");
        } finally {
            Files.deleteIfExists(srcRecent);
        }
        BusinessException be = assertThrows(BusinessException.class, () ->
                attachmentService.deleteAttachment(attRecent.id(), "Bob", "提早銷毀草稿附件"));
        assertTrue(be.getMessage().contains("未達法定保存年限"), be.getMessage());
        assertEquals(1, attachmentService.listByVoucher(recentDraft.id()).size());

        // 已屆滿但未登記實際決算完成日：2019 年度草稿 → 比照 P0-05 拒絕制拒絕。
        Voucher oldDraft = draftVoucher("2019-06-01", "草稿附件核准銷毀測試-未登記");
        Path srcOld = tempFile(".pdf", "舊草稿附件".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        AttachmentService.Attachment attOld;
        try {
            attOld = attachmentService.addAttachment(oldDraft.id(), srcOld, null, "Amy");
        } finally {
            Files.deleteIfExists(srcOld);
        }
        BusinessException be2 = assertThrows(BusinessException.class, () ->
                attachmentService.deleteAttachment(attOld.id(), "Bob", "銷毀舊草稿附件"));
        assertTrue(be2.getMessage().contains("尚未登記實際決算完成日"), be2.getMessage());
        assertEquals(1, attachmentService.listByVoucher(oldDraft.id()).size());

        // 已屆滿且已登記：先登記 2018 年度實際決算完成日（2019-05-01，
        // 保存 5 年至 2024-05-01 已屆滿；登記時該年度不得有未過帳草稿，
        // 故先登記再建草稿）。J 批起單人三參數路徑封堵實際刪除，
        // 附件與檔案保留、不建立 destruction_log。
        retentionService.recordAnnualClosingCompletion(2018, LocalDate.of(2019, 5, 1), "Bob");
        Voucher expiredDraft = draftVoucher("2018-06-01", "草稿附件核准銷毀測試-已屆滿");
        Path srcExpired = tempFile(".pdf", "屆滿草稿附件".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        AttachmentService.Attachment attExpired;
        try {
            attExpired = attachmentService.addAttachment(expiredDraft.id(), srcExpired, null, "Amy");
        } finally {
            Files.deleteIfExists(srcExpired);
        }
        BusinessException blocked = assertThrows(BusinessException.class, () ->
                attachmentService.deleteAttachment(attExpired.id(), "Bob", "保存年限屆滿銷毀草稿附件"));
        assertTrue(blocked.getMessage().contains("單人核准銷毀已停用"), blocked.getMessage());
        assertEquals(1, attachmentService.listByVoucher(expiredDraft.id()).size());
        assertTrue(Files.exists(Paths.get(attExpired.storedPath())));
        assertEquals(0, countDestructionLogSafe());
        assertTrue(countAuditAction("DESTROY_DENIED") >= 1);
    }

    @Test
    @DisplayName("C20: 遷移後 schema_version 為 15（v15），且新欄位存在")
    void testC20_SchemaVersion4() throws SQLException {
        try (Connection conn = DbManager.get()) {
            assertEquals(15, DbManager.getSchemaVersion(conn));
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("PRAGMA table_info(audit_log)")) {
                boolean hasPrev = false, hasHash = false;
                while (rs.next()) {
                    if ("prev_hash".equals(rs.getString("name"))) hasPrev = true;
                    if ("hash".equals(rs.getString("name"))) hasHash = true;
                }
                assertTrue(hasPrev && hasHash, "audit_log 應有 prev_hash 與 hash 欄位");
            }
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("PRAGMA table_info(voucher_attachments)")) {
                boolean hasSha = false;
                while (rs.next()) {
                    if ("sha256_hex".equals(rs.getString("name"))) hasSha = true;
                }
                assertTrue(hasSha, "voucher_attachments 應有 sha256_hex 欄位");
            }
            // v5：fixed_assets 處分／報廢欄位與 RETIRED 狀態
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("PRAGMA table_info(fixed_assets)")) {
                boolean hasDisposalDate = false, hasProceeds = false, hasRetiredDate = false, hasVoucherId = false;
                while (rs.next()) {
                    switch (rs.getString("name")) {
                        case "disposal_date" -> hasDisposalDate = true;
                        case "disposal_proceeds_minor" -> hasProceeds = true;
                        case "retired_date" -> hasRetiredDate = true;
                        case "disposal_voucher_id" -> hasVoucherId = true;
                    }
                }
                assertTrue(hasDisposalDate && hasProceeds && hasRetiredDate && hasVoucherId,
                        "fixed_assets 應有 v5 處分／報廢欄位");
            }
        }
    }
}
