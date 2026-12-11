package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.ReportNoteDao.NoteType;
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
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.SQLException;
import java.util.List;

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
            for (int c = 0; c <= 6; c++) {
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
}
