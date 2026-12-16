package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AccountDao;
import com.ledger.dao.AuditDao;
import com.ledger.dao.FiscalPeriodDao;
import com.ledger.dao.ReportNoteDao.NoteType;
import com.ledger.dao.VoucherDao;
import com.ledger.model.Account;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.service.VoucherService;
import com.ledger.dao.ReportNoteDao.ReportNote;
import com.ledger.exception.BusinessException;
import com.ledger.service.ReportNoteService;
import com.ledger.service.ReportService;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.math.BigDecimal;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P1-03 財務報表附註測試：版本化 CRUD、權限白名單、分類標準揭露、
 * 匯出（CSV 附加附註區段、xlsx 附註工作表）。
 */
@TestMethodOrder(MethodOrderer.DisplayName.class)
public class ReportNotesTest {

    private static final String TEST_DB_PATH = "data/test_report_notes.db";

    private ReportNoteService noteService;
    private ReportService reportService;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() throws SQLException, IOException {
        DbManager.closeCurrent();
        Path testDb = Paths.get(TEST_DB_PATH);
        if (Files.exists(testDb)) {
            Files.delete(testDb);
        }
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-wal"));
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-shm"));

        SessionContext.clear();
        System.setProperty("ledger.test", "true");
        SessionContext.enableTestIdentityProvider("Amy");
        DbManager.switchDatabase(TEST_DB_PATH);

        noteService = new ReportNoteService();
        reportService = new ReportService();
    }

    @AfterEach
    void tearDown() {
        SessionContext.clear();
        DbManager.closeCurrent();
    }

    private Workbook openXlsx(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return WorkbookFactory.create(in);
        }
    }

    /** 附註工作表是否有一列的文字儲存格包含指定文字。 */
    private static boolean notesSheetContains(Sheet sheet, String text) {
        for (Row row : sheet) {
            for (int c = 0; c <= 7; c++) {
                var cell = row.getCell(c);
                if (cell != null
                        && cell.getCellType() == org.apache.poi.ss.usermodel.CellType.STRING
                        && cell.getStringCellValue() != null
                        && cell.getStringCellValue().contains(text)) {
                    return true;
                }
            }
        }
        return false;
    }

    @Test
    @DisplayName("N01: 編輯產生新版本——最新版為 v2，舊版 v1 保留可查")
    void testN01_SaveCreatesNewVersionAndOldVersionRetained() {
        ReportNote v1 = noteService.saveNote(2026, "GENERAL", "財務報表附註",
                "第一版附註內容。", "Amy");
        assertEquals(1, v1.version());
        ReportNote v2 = noteService.saveNote(2026, "GENERAL", "財務報表附註",
                "第二版附註內容（已更新）。", "Bob");
        assertEquals(2, v2.version());

        var latest = noteService.getLatest(2026, "GENERAL").orElseThrow();
        assertEquals(2, latest.version());
        assertEquals("第二版附註內容（已更新）。", latest.content());
        assertEquals("Bob", latest.createdBy());

        var old = noteService.getVersion(2026, "GENERAL", 1).orElseThrow();
        assertEquals("第一版附註內容。", old.content());
        assertEquals("Amy", old.createdBy());

        List<ReportNote> history = noteService.getHistory(2026, "GENERAL");
        assertEquals(2, history.size(), "歷史應保留兩版");
        assertEquals(2, history.get(0).version(), "歷史由新到舊排序");
        assertEquals(1, history.get(1).version());

        assertTrue(noteService.getLatest(2026, "OTHER").isEmpty(), "未儲存的類型應無最新版");
        assertTrue(noteService.getVersion(2026, "GENERAL", 99).isEmpty(), "不存在的版號應為空");
    }

    @Test
    @DisplayName("N02: 驗證與權限——空內容／無效年度／無效類型／AUDITOR 寫入皆拒絕")
    void testN02_ValidationAndRoleWhitelist() {
        assertThrows(BusinessException.class,
                () -> noteService.saveNote(2026, "GENERAL", "標題", "   ", "Amy"),
                "附註內容不可為空");
        assertThrows(BusinessException.class,
                () -> noteService.saveNote(1800, "GENERAL", "標題", "內容", "Amy"),
                "年度須為 1900–2100");
        assertThrows(BusinessException.class,
                () -> noteService.saveNote(2026, "NO_SUCH_TYPE", "標題", "內容", "Amy"),
                "類型須為已知附註類型");
        assertThrows(BusinessException.class,
                () -> noteService.saveNote(2026, "GENERAL", "標題", "內容", "Charlie"),
                "AUDITOR 全系統唯讀，不可寫入附註");
        assertThrows(BusinessException.class,
                () -> noteService.saveNote(2026, "GENERAL", "標題", "內容", "Admin"),
                "ADMIN 不在附註寫入白名單內");

        // MAKER 與 CHECKER 皆可寫入；標題為空時以類型名稱補預設標題
        ReportNote saved = noteService.saveNote(2026, "OTHER", "  ", "其他揭露內容。", "Bob");
        assertEquals(1, saved.version());
        assertEquals(NoteType.OTHER.label(), saved.title());
    }

    @Test
    @DisplayName("N03: 分類標準揭露——無人工附註時取預設文字，有人工附註時優先取人工文字")
    void testN03_ClassificationDisclosureDefaultsAndOverrides() {
        String def = noteService.getClassificationDisclosure(2026);
        assertTrue(def.contains("優先依會計科目檔 classification 欄位"),
                "預設文字須說明分類欄位優先，實際：" + def);
        assertTrue(def.contains("11xx、12xx"), "預設文字須含代號區間推斷規則，實際：" + def);
        assertFalse(noteService.hasSavedClassificationStandard(2026));

        noteService.saveNote(2026, "CLASSIFICATION_STANDARD", "流動與非流動分類標準",
                "本公司流動與非流動之區分以營業週期一年為標準。", "Amy");
        assertTrue(noteService.hasSavedClassificationStandard(2026));
        assertEquals("本公司流動與非流動之區分以營業週期一年為標準。",
                noteService.getClassificationDisclosure(2026));
        assertEquals("本公司流動與非流動之區分以營業週期一年為標準。",
                reportService.getClassificationDisclosure(2026));
    }

    @Test
    @DisplayName("N04: 匯出——資產負債表 CSV 附加附註區段與分類標準，xlsx 有附註工作表")
    void testN04_BalanceSheetExportIncludesNotesAndClassification() throws Exception {
        noteService.saveNote(2026, "GENERAL", "財務報表附註", "附註甲：本年度無重大期後事項。", "Amy");
        noteService.saveNote(2026, "CONTINGENT_LIABILITY", "重大或有負債", "附註乙：無未決訴訟。", "Bob");

        Path csv = tempDir.resolve("bs_notes.csv");
        reportService.exportBalanceSheetCsv("2026-12-31", csv);
        String content = Files.readString(csv);
        assertTrue(content.contains("財務報表附註"), "CSV 應附加附註區段");
        assertTrue(content.contains("附註甲：本年度無重大期後事項。"), "CSV 應含人工附註內容");
        assertTrue(content.contains("附註乙：無未決訴訟。"), "CSV 應含或有負債附註");
        assertTrue(content.contains("優先依會計科目檔 classification 欄位"),
                "無人工分類標準時 CSV 應附預設分類標準文字");

        Path xlsx = tempDir.resolve("bs_notes.xlsx");
        reportService.exportBalanceSheetXlsx("2026-12-31", xlsx);
        try (Workbook wb = openXlsx(xlsx)) {
            Sheet notes = wb.getSheet("附註");
            assertNotNull(notes, "xlsx 應有「附註」工作表");
            assertTrue(notesSheetContains(notes, "附註甲：本年度無重大期後事項。"));
            assertTrue(notesSheetContains(notes, "附註乙：無未決訴訟。"));
            assertTrue(notesSheetContains(notes, "優先依會計科目檔 classification 欄位"),
                    "附註工作表應含分類標準揭露列");
            assertNotNull(wb.getSheet("資產負債表"), "主工作表須保留");
        }
    }

    @Test
    @DisplayName("N05: 附註單獨匯出與無附註年度——CSV／xlsx 皆為最新版一列，無附註時不附加區段")
    void testN05_NotesOnlyExportAndEmptyYear() throws Exception {
        noteService.saveNote(2026, "ACCOUNTING_POLICY", "重大會計政策", "採曆年制，金額以元為單位。", "Amy");
        noteService.saveNote(2026, "ACCOUNTING_POLICY", "重大會計政策", "採曆年制，金額以分為單位記錄、以元列示。", "Bob");

        Path csv = tempDir.resolve("notes.csv");
        reportService.exportNotesCsv(2026, csv);
        String content = Files.readString(csv);
        assertTrue(content.contains("採曆年制，金額以分為單位記錄、以元列示。"), "應匯出最新版 v2");
        assertFalse(content.contains("採曆年制，金額以元為單位。"), "舊版 v1 不得出現在最新版匯出");
        assertTrue(content.contains("v2"), "應標示版本");

        Path xlsx = tempDir.resolve("notes.xlsx");
        reportService.exportNotesXlsx(2026, xlsx);
        try (Workbook wb = openXlsx(xlsx)) {
            Sheet sheet = wb.getSheet("附註");
            assertNotNull(sheet);
            assertTrue(notesSheetContains(sheet, "採曆年制，金額以分為單位記錄、以元列示。"));
        }

        // 無附註年度：試算表 CSV 完全不附加附註區段（既有輸出不變）
        Path tbCsv = tempDir.resolve("tb_empty.csv");
        reportService.exportTrialBalanceCsv("2027-01-01", "2027-01-31", tbCsv);
        assertFalse(Files.readString(tbCsv).contains("財務報表附註"),
                "無附註年度不得附加附註區段");

        // 無附註年度的附註單獨匯出只有標題列
        Path emptyCsv = tempDir.resolve("notes_empty.csv");
        reportService.exportNotesCsv(2027, emptyCsv);
        assertEquals(1, Files.readAllLines(emptyCsv).size(), "無附註時只有標題列");
    }

    @Test
    @DisplayName("N06: 人工分類標準寫入後，資產負債表 CSV 改用人工文字而非預設文字")
    void testN06_SavedClassificationStandardReplacesDefaultInExport() throws Exception {
        noteService.saveNote(2026, "CLASSIFICATION_STANDARD", "流動與非流動分類標準",
                "本公司以營業週期一年區分流動與非流動。", "Amy");

        Path csv = tempDir.resolve("bs_custom.csv");
        reportService.exportBalanceSheetCsv("2026-12-31", csv);
        String content = Files.readString(csv);
        assertTrue(content.contains("本公司以營業週期一年區分流動與非流動。"),
                "CSV 應採用人工分類標準文字");
        assertFalse(content.contains("優先依會計科目檔 classification 欄位"),
                "有人類附註時不得再輸出預設文字");
    }

    @Test
    @DisplayName("N07: 期後事項與盈餘分配限制兩類亦可儲存、查詢與匯出")
    void testN07_SubsequentEventAndProfitDistributionNotes() throws Exception {
        ReportNote se = noteService.saveNote(2026, "SUBSEQUENT_EVENT", "重大期後事項",
                "資產負債表日後董事會決議辦理現金增資。", "Amy");
        assertEquals(1, se.version());
        ReportNote pd = noteService.saveNote(2026, "PROFIT_DISTRIBUTION", "盈餘分配限制",
                "依公司章程，盈餘分配須先提列法定盈餘公積。", "Amy");
        assertEquals(1, pd.version());

        assertEquals("資產負債表日後董事會決議辦理現金增資。",
                noteService.getLatest(2026, "SUBSEQUENT_EVENT").orElseThrow().content());
        assertEquals("依公司章程，盈餘分配須先提列法定盈餘公積。",
                noteService.getLatest(2026, "PROFIT_DISTRIBUTION").orElseThrow().content());
        assertEquals(2, noteService.listLatest(2026).size(), "該年度最新版附註應為 2 則");

        // 單獨匯出應含兩則最新版附註
        Path csv = tempDir.resolve("notes_n07.csv");
        reportService.exportNotesCsv(2026, csv);
        String content = Files.readString(csv);
        assertTrue(content.contains("資產負債表日後董事會決議辦理現金增資。"));
        assertTrue(content.contains("依公司章程，盈餘分配須先提列法定盈餘公積。"));
    }

    @Test
    @DisplayName("N08: OCI 附註類別（L1）——可儲存／版本化／匯出，欄位定義含金額與說明")
    void testN08_OciNoteCategory() throws Exception {
        ReportNote v1 = noteService.saveNoteFields(2026, "OTHER_COMPREHENSIVE_INCOME", "",
                Map.of("oci_component", "3403 確定福利計畫再衡量數",
                        "oci_amount", "300000.00",
                        "tax_effect_amount", "-60000.00",
                        "description", "本期再衡量利益主要來自精算假設變動，人工登錄。"),
                "Amy");
        assertEquals(1, v1.version());
        assertEquals("其他綜合損益", v1.title(), "標題為空時以類型名稱補預設標題");
        assertEquals("300000.00", v1.fieldValue("oci_amount"));
        assertEquals("-60000.00", v1.fieldValue("tax_effect_amount"));
        assertEquals("本期再衡量利益主要來自精算假設變動，人工登錄。", v1.content(),
                "content 為說明欄位值");

        ReportNote v2 = noteService.saveNote(2026, "OTHER_COMPREHENSIVE_INCOME", "其他綜合損益",
                "第二版說明（舊自由文字 API）。", "Bob");
        assertEquals(2, v2.version());
        assertEquals("第二版說明（舊自由文字 API）。",
                noteService.getLatest(2026, "OTHER_COMPREHENSIVE_INCOME").orElseThrow().content());
        assertEquals("300000.00",
                noteService.getVersion(2026, "OTHER_COMPREHENSIVE_INCOME", 1).orElseThrow()
                        .fieldValue("oci_amount"),
                "舊版結構化欄位保留可查");

        Path csv = tempDir.resolve("notes_oci.csv");
        reportService.exportNotesCsv(2026, csv);
        String content = Files.readString(csv);
        assertTrue(content.contains("其他綜合損益"), "匯出應含 OCI 附註類型");
        assertTrue(content.contains("第二版說明（舊自由文字 API）。"), "匯出應為最新版說明");
    }

    @Test
    @DisplayName("N09: 結構化欄位儲存／讀回／匯出欄位明細——金額 minor units、日期／比率／正整數正規化")
    void testN09_StructuredFieldsSaveReadExport() throws Exception {
        ReportNote saved = noteService.saveNoteFields(2026, "CONTINGENT_LIABILITY", "重大或有負債",
                Map.of("contingency_type", "未決訴訟",
                        "estimated_amount", "1,234,567.89",
                        "probability", "30.50",
                        "expected_resolution_date", "2027-06-30",
                        "description", "專利訴訟繫屬中，估計金額人工登錄。"),
                "Amy");
        assertEquals("1234567.89", saved.fieldValue("estimated_amount"),
                "金額正規化為元字串（儲存為 minor units）");
        assertEquals("30.5", saved.fieldValue("probability"), "比率正規化");
        assertEquals("2027-06-30", saved.fieldValue("expected_resolution_date"));

        // 子表金額以 minor units 儲存
        try (Connection conn = DbManager.get(); Statement st = conn.createStatement();
             var rs = st.executeQuery("SELECT value_minor, value_text FROM report_note_fields "
                     + "WHERE note_id = " + saved.id() + " AND field_key = 'estimated_amount'")) {
            assertTrue(rs.next());
            assertEquals(123_456_789L, rs.getLong(1), "金額須以分（minor units）儲存");
            assertNull(rs.getString(2), "金額欄位 value_text 為 NULL");
        }

        ReportNote latest = noteService.getLatest(2026, "CONTINGENT_LIABILITY").orElseThrow();
        assertEquals(saved.fields(), latest.fields(), "讀回欄位值應與儲存一致");
        assertTrue(latest.fieldDetailText().contains("估計金額=1234567.89"));
        assertTrue(latest.fieldDetailText().contains("發生可能性=30.5"));

        // 分類標準結構化欄位（正整數）＋說明仍為分類揭露文字
        noteService.saveNoteFields(2026, "CLASSIFICATION_STANDARD", "",
                Map.of("operating_cycle_months", "12",
                        "current_asset_criteria", "一年內變現",
                        "description", "本公司以營業週期一年區分流動與非流動。"),
                "Bob");
        assertEquals("12", noteService.getLatest(2026, "CLASSIFICATION_STANDARD")
                .orElseThrow().fieldValue("operating_cycle_months"));
        assertEquals("本公司以營業週期一年區分流動與非流動。",
                noteService.getClassificationDisclosure(2026),
                "分類揭露取說明欄位，不受結構化欄位影響");

        Path csv = tempDir.resolve("notes_fields.csv");
        reportService.exportNotesCsv(2026, csv);
        String content = Files.readString(csv);
        assertTrue(content.contains("欄位明細"), "附註 CSV 應有欄位明細欄");
        assertTrue(content.contains("估計金額=1234567.89"), "CSV 欄位明細應含金額欄位");
        assertTrue(content.contains("營業週期（月）=12"), "CSV 欄位明細應含正整數欄位");

        Path xlsx = tempDir.resolve("notes_fields.xlsx");
        reportService.exportNotesXlsx(2026, xlsx);
        try (Workbook wb = openXlsx(xlsx)) {
            Sheet sheet = wb.getSheet("附註");
            assertNotNull(sheet);
            assertTrue(notesSheetContains(sheet, "欄位明細"), "xlsx 應有欄位明細欄");
            assertTrue(notesSheetContains(sheet, "估計金額=1234567.89"),
                    "xlsx 欄位明細應含金額欄位");
        }

        // 報表 CSV 附註區段同樣含欄位明細
        Path bsCsv = tempDir.resolve("bs_fields.csv");
        reportService.exportBalanceSheetCsv("2026-12-31", bsCsv);
        assertTrue(Files.readString(bsCsv).contains("估計金額=1234567.89"),
                "資產負債表 CSV 附註區段應含欄位明細");
    }

    @Test
    @DisplayName("N10: 結構化欄位驗證——未知欄位／必填缺漏／格式不合／AUDITOR 寫入皆拒絕")
    void testN10_StructuredFieldValidation() {
        assertThrows(BusinessException.class, () -> noteService.saveNoteFields(
                2026, "GENERAL", "", Map.of("no_such_field", "x", "description", "說明"), "Amy"),
                "未知欄位拒絕");
        assertThrows(BusinessException.class, () -> noteService.saveNoteFields(
                2026, "GENERAL", "", Map.of("basis_of_preparation", "權責發生制"), "Amy"),
                "必填說明缺漏拒絕");
        assertThrows(BusinessException.class, () -> noteService.saveNoteFields(
                2026, "CONTINGENT_LIABILITY", "",
                Map.of("estimated_amount", "不是金額", "description", "說明"), "Amy"),
                "金額格式不合拒絕");
        assertThrows(BusinessException.class, () -> noteService.saveNoteFields(
                2026, "CONTINGENT_LIABILITY", "",
                Map.of("estimated_amount", "100.001", "description", "說明"), "Amy"),
                "金額小數超過分拒絕（不捨入假裝精確）");
        assertThrows(BusinessException.class, () -> noteService.saveNoteFields(
                2026, "SUBSEQUENT_EVENT", "",
                Map.of("event_date", "2027-13-40", "description", "說明"), "Amy"),
                "日期格式不合拒絕");
        assertThrows(BusinessException.class, () -> noteService.saveNoteFields(
                2026, "PROFIT_DISTRIBUTION", "",
                Map.of("legal_reserve_ratio", "101", "description", "說明"), "Amy"),
                "比率超過 100 拒絕");
        assertThrows(BusinessException.class, () -> noteService.saveNoteFields(
                2026, "CLASSIFICATION_STANDARD", "",
                Map.of("operating_cycle_months", "0", "description", "說明"), "Amy"),
                "正整數欄位為 0 拒絕");
        assertThrows(BusinessException.class, () -> noteService.saveNoteFields(
                2026, "OTHER_COMPREHENSIVE_INCOME", "",
                Map.of("description", "說明"), "Charlie"),
                "AUDITOR 全系統唯讀，不可寫入結構化附註");
        assertThrows(BusinessException.class, () -> noteService.saveNoteFields(
                2026, "OTHER_COMPREHENSIVE_INCOME", "",
                Map.of("description", "說明"), "Admin"),
                "ADMIN 不在附註寫入白名單內");

        // 每類欄位定義皆含必填說明欄位（承接舊資料），共八類
        assertEquals(8, NoteType.values().length, "附註共八類（含 OCI）");
        for (NoteType type : NoteType.values()) {
            var defs = noteService.fieldDefinitions(type.code());
            assertTrue(defs.stream().anyMatch(d -> d.key().equals("description") && d.required()),
                    type.label() + " 須含必填說明欄位");
        }
    }

    @Test
    @DisplayName("N11: 舊自由文字資料遷移保留——無子表列的舊版讀回為說明欄位，新版編輯不影響舊版")
    void testN11_LegacyFreeTextMapsToDescription() throws Exception {
        // 模擬 v14 以前資料：直接寫入 report_notes（無 report_note_fields 列）
        try (Connection conn = DbManager.get(); Statement st = conn.createStatement()) {
            st.execute("INSERT INTO report_notes (fiscal_year, note_type, title, content, version, created_by, updated_at) "
                    + "VALUES (2025, 'CONTINGENT_LIABILITY', '重大或有負債', '舊版自由文字：無未決訴訟。', 1, 'Amy', '2025-12-31 10:00:00')");
        }
        ReportNote legacy = noteService.getLatest(2025, "CONTINGENT_LIABILITY").orElseThrow();
        assertEquals("舊版自由文字：無未決訴訟。", legacy.content());
        assertEquals(Map.of("description", "舊版自由文字：無未決訴訟。"), legacy.fields(),
                "舊資料 fields 僅含說明欄位（零改寫對應）");
        assertEquals("", legacy.fieldDetailText(), "舊版無欄位明細");

        ReportNote v2 = noteService.saveNoteFields(2025, "CONTINGENT_LIABILITY", "重大或有負債",
                Map.of("estimated_amount", "50000", "description", "新版說明。"), "Bob");
        assertEquals(2, v2.version());
        ReportNote old = noteService.getVersion(2025, "CONTINGENT_LIABILITY", 1).orElseThrow();
        assertEquals("舊版自由文字：無未決訴訟。", old.content(), "舊版保留可查");
        assertEquals(Map.of("description", "舊版自由文字：無未決訴訟。"), old.fields());

        Path csv = tempDir.resolve("notes_legacy.csv");
        reportService.exportNotesCsv(2025, csv);
        String content = Files.readString(csv);
        assertTrue(content.contains("新版說明。"));
        assertTrue(content.contains("估計金額=50000.00"), "金額匯出正規化為元（兩位小數）");
    }

    /** 過帳一張 OCI 傳票：借現金／貸 3401（Amy 制單、Bob 過帳）。 */
    private void postOciVoucher(String date, String amount) throws Exception {
        AccountDao accountDao = new AccountDao();
        VoucherService voucherService = new VoucherService(
                new VoucherDao(), new FiscalPeriodDao(), new AuditDao(), accountDao);
        Account cash = accountDao.findByCode("1101").orElseThrow();
        Account oci = accountDao.findByCode("3401").orElseThrow();
        Voucher draft = voucherService.createDraft(date, "OCI 勾稽測試", "Amy", List.of(
                new VoucherEntry(0, cash.id(), "測試分錄", new BigDecimal(amount), BigDecimal.ZERO),
                new VoucherEntry(0, oci.id(), "測試分錄", BigDecimal.ZERO, new BigDecimal(amount))));
        voucherService.post(draft.id(), "Bob");
    }

    @Test
    @DisplayName("N12: OCI 附註勾稽警告（M4）——不一致警告不阻擋儲存、匯出加註差異；一致／未填不警告")
    void testN12_OciNoteReconciliationWarning() throws Exception {
        // 2044 年度（未來年度避登帳期限）34xx 淨變動 = 500 元
        postOciVoucher("2044-03-01", "500.00");
        assertEquals(50_000L, reportService.getOciChange("2044-01-01", "2044-12-31"));

        // 附註本期金額 300,000 元 ≠ 500 元：儲存成功（不阻擋），勾稽差異
        // = 附註 − 34xx = +299,500 元（minor units）
        ReportNote saved = noteService.saveNoteFields(2044, "OTHER_COMPREHENSIVE_INCOME", "",
                Map.of("oci_amount", "300000.00", "description", "人工登錄金額與帳上不一致。"),
                "Amy");
        assertEquals(1, saved.version(), "不一致不阻擋儲存");
        var rec = noteService.checkOciReconciliation(saved).orElseThrow();
        assertEquals(30_000_000L, rec.noteAmountMinor());
        assertEquals(50_000L, rec.ledgerOciMinor());
        assertEquals(29_950_000L, rec.differenceMinor(), "差異＝附註金額 − 34xx 淨變動");
        assertFalse(rec.matches());
        assertEquals("+299,500.00", rec.signedDifferenceText());
        String warning = noteService.ociReconciliationWarning(saved).orElseThrow();
        assertTrue(warning.contains("差異（附註金額 − 34xx 淨變動）= +299,500.00 元"), warning);
        assertTrue(warning.contains("不阻擋儲存"), warning);
        // 不自動改寫任一邊：附註金額與帳上 OCI 皆不變
        assertEquals("300000.00", noteService.getLatest(2044, "OTHER_COMPREHENSIVE_INCOME")
                .orElseThrow().fieldValue("oci_amount"));
        assertEquals(50_000L, reportService.getOciChange("2044-01-01", "2044-12-31"));

        // 匯出加註差異：附註單獨 CSV／xlsx、報表 CSV 附註區段
        Path csv = tempDir.resolve("notes_oci_warn.csv");
        reportService.exportNotesCsv(2044, csv);
        String csvContent = Files.readString(csv);
        assertTrue(csvContent.contains("OCI勾稽警告"), csvContent);
        assertTrue(csvContent.contains("差異（附註金額−34xx淨變動）=+299,500.00元"), csvContent);
        Path xlsx = tempDir.resolve("notes_oci_warn.xlsx");
        reportService.exportNotesXlsx(2044, xlsx);
        try (Workbook wb = openXlsx(xlsx)) {
            assertTrue(notesSheetContains(wb.getSheet("附註"), "OCI勾稽警告"));
            assertTrue(notesSheetContains(wb.getSheet("附註"), "+299,500.00"));
        }
        Path bsCsv = tempDir.resolve("bs_oci_warn.csv");
        reportService.exportBalanceSheetCsv("2044-12-31", bsCsv);
        assertTrue(Files.readString(bsCsv).contains("OCI勾稽警告"),
                "報表 CSV 附註區段亦加註差異");

        // 負差異：附註 100 元 < 34xx 500 元 → 差異 -400 元
        ReportNote v2 = noteService.saveNoteFields(2044, "OTHER_COMPREHENSIVE_INCOME", "",
                Map.of("oci_amount", "100.00", "description", "附註金額小於帳上。"), "Bob");
        var rec2 = noteService.checkOciReconciliation(v2).orElseThrow();
        assertEquals(-40_000L, rec2.differenceMinor());
        assertEquals("-400.00", rec2.signedDifferenceText());

        // 一致：附註 500 元 = 34xx 500 元 → 不警告、匯出無加註
        ReportNote v3 = noteService.saveNoteFields(2044, "OTHER_COMPREHENSIVE_INCOME", "",
                Map.of("oci_amount", "500.00", "description", "與帳上一致。"), "Amy");
        assertTrue(noteService.checkOciReconciliation(v3).orElseThrow().matches());
        assertTrue(noteService.ociReconciliationWarning(v3).isEmpty());
        Path csvOk = tempDir.resolve("notes_oci_ok.csv");
        reportService.exportNotesCsv(2044, csvOk);
        assertFalse(Files.readString(csvOk).contains("OCI勾稽警告"), "一致時匯出不加註");

        // 未填本期金額（選填）：不警告
        ReportNote v4 = noteService.saveNoteFields(2044, "OTHER_COMPREHENSIVE_INCOME", "",
                Map.of("description", "未填本期金額。"), "Amy");
        assertTrue(noteService.checkOciReconciliation(v4).isEmpty(), "未填選填金額不勾稽");
        assertTrue(noteService.ociReconciliationWarning(v4).isEmpty());

        // 非 OCI 附註與 null：不勾稽
        ReportNote general = noteService.saveNote(2044, "GENERAL", "", "一般附註。", "Amy");
        assertTrue(noteService.checkOciReconciliation(general).isEmpty());
        assertTrue(noteService.checkOciReconciliation(null).isEmpty());

        // 年度判定依附註所屬年度：2043 年度無 34xx 變動，附註 500 元差異 +500 元
        ReportNote y2043 = noteService.saveNoteFields(2043, "OTHER_COMPREHENSIVE_INCOME", "",
                Map.of("oci_amount", "500.00", "description", "上年度附註。"), "Amy");
        var rec2043 = noteService.checkOciReconciliation(y2043).orElseThrow();
        assertEquals(0L, rec2043.ledgerOciMinor(), "2043 年度 34xx 淨變動為 0");
        assertEquals(50_000L, rec2043.differenceMinor());
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + needle.length())) {
            count++;
        }
        return count;
    }

    private String notesSheetText(Path xlsx) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (Workbook wb = openXlsx(xlsx)) {
            Sheet notes = wb.getSheet("附註");
            assertNotNull(notes, "xlsx 應有「附註」工作表");
            for (Row row : notes) {
                for (int c = 0; c <= 7; c++) {
                    var cell = row.getCell(c);
                    if (cell != null
                            && cell.getCellType() == org.apache.poi.ss.usermodel.CellType.STRING
                            && cell.getStringCellValue() != null) {
                        sb.append(cell.getStringCellValue()).append('\n');
                    }
                }
            }
        }
        return sb.toString();
    }

    /** 資產負債表四處匯出（單期／比較期 × CSV／xlsx）的附註揭露文字。 */
    private List<String> balanceSheetFourExports(String tag) throws Exception {
        Path csv = tempDir.resolve(tag + "_bs.csv");
        reportService.exportBalanceSheetCsv("2026-12-31", csv);
        Path compCsv = tempDir.resolve(tag + "_bs_comp.csv");
        reportService.exportBalanceSheetComparisonCsv("2026-12-31", "2025-12-31", compCsv);
        Path xlsx = tempDir.resolve(tag + "_bs.xlsx");
        reportService.exportBalanceSheetXlsx("2026-12-31", xlsx);
        Path compXlsx = tempDir.resolve(tag + "_bs_comp.xlsx");
        reportService.exportBalanceSheetComparisonXlsx("2026-12-31", "2025-12-31", compXlsx);
        return List.of(Files.readString(csv), Files.readString(compCsv),
                notesSheetText(xlsx), notesSheetText(compXlsx));
    }

    @Test
    @DisplayName("N13: 分類標準揭露四處一致（P3）——單期／比較期 × CSV／xlsx，預設與人工版皆只出現一次")
    void testN13_ClassificationDisclosureConsistentAcrossFourExports() throws Exception {
        // 無人工附註：四處皆附預設揭露一次，標題口徑一致
        String defaultText = reportService.getClassificationDisclosure(2026);
        List<String> defaultExports = balanceSheetFourExports("default");
        String[] labels = {"單期 CSV", "比較期 CSV", "單期 xlsx", "比較期 xlsx"};
        for (int i = 0; i < 4; i++) {
            assertEquals(1, countOccurrences(defaultExports.get(i), defaultText),
                    labels[i] + " 預設分類標準揭露應恰出現一次");
            assertTrue(defaultExports.get(i).contains("流動與非流動分類標準（預設）"),
                    labels[i] + " 預設揭露標題口徑一致");
        }

        // 有人工附註：四處皆採人工文字一次，不再附預設文字、不重複
        String manualText = "本公司以營業週期一年區分流動與非流動（人工版）。";
        noteService.saveNote(2026, "CLASSIFICATION_STANDARD", "流動與非流動分類標準",
                manualText, "Amy");
        List<String> manualExports = balanceSheetFourExports("manual");
        for (int i = 0; i < 4; i++) {
            assertEquals(1, countOccurrences(manualExports.get(i), manualText),
                    labels[i] + " 人工分類標準應恰出現一次（xlsx 不得末列重複）");
            assertFalse(manualExports.get(i).contains("優先依會計科目檔 classification 欄位"),
                    labels[i] + " 有人工版時不得再輸出預設文字");
            assertFalse(manualExports.get(i).contains("流動與非流動分類標準（預設）"),
                    labels[i] + " 有人工版時不得出現預設列標題");
        }
    }
}
