package com.ledger.controller.report;

import com.ledger.config.SessionContext;
import com.ledger.controller.TabHost;
import com.ledger.dao.ReportNoteDao;
import com.ledger.dao.ReportNoteDao.NoteFieldDef;
import com.ledger.dao.ReportNoteDao.NoteType;
import com.ledger.dao.ReportNoteDao.ReportNote;
import com.ledger.model.Account;
import com.ledger.model.FinancialStatementItem;
import com.ledger.model.GeneralLedgerItem;
import com.ledger.model.TrialBalanceItem;
import com.ledger.service.ReportNoteService;
import com.ledger.service.ReportReconciliationService;
import com.ledger.service.ReportService;
import com.ledger.service.TaxExportAssemblyService;
import com.ledger.service.TaxExportService;
import com.ledger.service.CitOfficialExportService;
import com.ledger.service.Vat401TetUExportService;
import com.ledger.service.WithholdingOfficialExportService;
import com.ledger.service.VoucherService;
import com.ledger.util.MoneyUtil;
import javafx.beans.property.SimpleStringProperty;
import javafx.collections.FXCollections;
import javafx.fxml.FXML;
import javafx.scene.control.ComboBox;
import javafx.scene.control.DatePicker;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.DirectoryChooser;
import javafx.stage.FileChooser;

import java.io.File;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 帳簿與財務報表分頁（含試算表／資產負債表／損益表／權益變動表／現金流量表／總分類帳子分頁）。 */
public class ReportTabController {

@FXML private TableView<TrialBalanceItem> tbTable;
@FXML private TableColumn<TrialBalanceItem, String> colTbCode;
@FXML private TableColumn<TrialBalanceItem, String> colTbName;
@FXML private TableColumn<TrialBalanceItem, String> colTbType;
@FXML private TableColumn<TrialBalanceItem, String> colTbDebit;
@FXML private TableColumn<TrialBalanceItem, String> colTbCredit;
@FXML private TableColumn<TrialBalanceItem, String> colTbNet;

@FXML private TableView<FinancialStatementItem> bsTable;
@FXML private TableColumn<FinancialStatementItem, String> colBsSection;
@FXML private TableColumn<FinancialStatementItem, String> colBsCode;
@FXML private TableColumn<FinancialStatementItem, String> colBsName;
@FXML private TableColumn<FinancialStatementItem, String> colBsAmount;

@FXML private TableView<FinancialStatementItem> isTable;
@FXML private TableColumn<FinancialStatementItem, String> colIsSection;
@FXML private TableColumn<FinancialStatementItem, String> colIsCode;
@FXML private TableColumn<FinancialStatementItem, String> colIsName;
@FXML private TableColumn<FinancialStatementItem, String> colIsAmount;

@FXML private TableView<FinancialStatementItem> eqTable;
@FXML private TableColumn<FinancialStatementItem, String> colEqSection;
@FXML private TableColumn<FinancialStatementItem, String> colEqCode;
@FXML private TableColumn<FinancialStatementItem, String> colEqName;
@FXML private TableColumn<FinancialStatementItem, String> colEqAmount;

@FXML private TableView<FinancialStatementItem> cfTable;
@FXML private TableColumn<FinancialStatementItem, String> colCfSection;
@FXML private TableColumn<FinancialStatementItem, String> colCfCode;
@FXML private TableColumn<FinancialStatementItem, String> colCfName;
@FXML private TableColumn<FinancialStatementItem, String> colCfAmount;

@FXML private ComboBox<Account> glAccountCombo;
@FXML private TableView<GeneralLedgerItem> glTable;
@FXML private TableColumn<GeneralLedgerItem, String> colGlDate;
@FXML private TableColumn<GeneralLedgerItem, String> colGlVoucherNo;
@FXML private TableColumn<GeneralLedgerItem, String> colGlSummary;
@FXML private TableColumn<GeneralLedgerItem, String> colGlMemo;
@FXML private TableColumn<GeneralLedgerItem, String> colGlDebit;
@FXML private TableColumn<GeneralLedgerItem, String> colGlCredit;
@FXML private TableColumn<GeneralLedgerItem, String> colGlBalance;

@FXML private DatePicker reportStartDatePicker;
@FXML private DatePicker reportEndDatePicker;

/** 比較期（上期）區間：預設為本期區間往前推一年，使用者可自行調整。 */
@FXML private DatePicker priorStartDatePicker;
@FXML private DatePicker priorEndDatePicker;

/** 財務報表附註編輯區（P1-03：依年度與類型編輯，儲存即產生新版本）。 */
@FXML private TextField noteYearField;
@FXML private ComboBox<NoteType> noteTypeCombo;
@FXML private TextField noteTitleField;
@FXML private VBox noteFieldsBox;
@FXML private TextArea noteContentArea;
@FXML private Label noteVersionLabel;
@FXML private ListView<String> noteHistoryList;

/** 稅務匯出（C1）：401／營所稅自動組裝＋扣繳多筆人工輸入（L3），見稅務匯出子分頁。 */
@FXML private TextField taxGuiField;
@FXML private TextField taxCompanyField;
@FXML private TextField vatRocYearField;
@FXML private ComboBox<String> vatPeriodCombo;
@FXML private TextField citYearField;
@FXML private TextField citNonDeductibleField;
@FXML private TextField citExemptField;
@FXML private TextField citLossField;
@FXML private TextArea whRowsArea;
/** 401 TET_U 人工補充輸入（S 批）：分列與身分欄，鍵=值逐行，不存 DB。 */
@FXML private TextArea tetuSupplementArea;
/** 扣繳官方分隔符號格式人工補充輸入（T 批）：證號別／地址／申報欄，鍵=值逐行，不存 DB。 */
@FXML private TextArea whOfficialSupplementArea;
/** 營所稅官方媒體檔案人工補充輸入（U／V／W／X／Y 批）：基本資料／調整／明細欄，鍵=值逐行，不存 DB。 */
@FXML private TextArea citOfficialSupplementArea;
@FXML private Label taxExportResultLabel;

private TabHost host;

private ReportService reportService;
private ReportReconciliationService reconciliationService;
private ReportNoteService noteService;
private TaxExportService taxExportService;
private TaxExportAssemblyService taxAssemblyService;
private Vat401TetUExportService tetuExportService;
private WithholdingOfficialExportService withholdingOfficialExportService;
private CitOfficialExportService citOfficialExportService;
/** 版本歷史列對應的附註版本（與 noteHistoryList 逐列對齊）。 */
private final List<ReportNote> noteHistoryNotes = new ArrayList<>();
/** 結構化欄位編輯器（欄位 key→輸入框；說明欄位用 noteContentArea，不在此表）。 */
private final Map<String, TextField> noteFieldEditors = new LinkedHashMap<>();

public void setHost(TabHost host) {
this.host = host;
}

@FXML
public void initialize() {
reportService = new ReportService();
reconciliationService = new ReportReconciliationService();
noteService = new ReportNoteService();
taxExportService = new TaxExportService();
taxAssemblyService = new TaxExportAssemblyService();
tetuExportService = new Vat401TetUExportService();
withholdingOfficialExportService = new WithholdingOfficialExportService();
citOfficialExportService = new CitOfficialExportService();
initReportColumns();
initTaxExport();
initNoteEditor();

// 預設報表查詢區間為當月 1 日 ~ 今天，提升使用體驗
LocalDate today = LocalDate.now();
reportStartDatePicker.setValue(today.withDayOfMonth(1));
reportEndDatePicker.setValue(today);
// 比較期預設為本期區間往前推一年（去年同期）
priorStartDatePicker.setValue(reportStartDatePicker.getValue().minusYears(1));
priorEndDatePicker.setValue(reportEndDatePicker.getValue().minusYears(1));
}

/** 附註編輯區初始化：年度預設今年、類型下拉顯示中文名稱、切換類型即載入該類型最新版。 */
private void initNoteEditor() {
noteYearField.setText(String.valueOf(LocalDate.now().getYear()));
noteTypeCombo.setItems(FXCollections.observableArrayList(NoteType.values()));
noteTypeCombo.setConverter(new javafx.util.StringConverter<>() {
@Override
public String toString(NoteType type) {
return type == null ? "" : type.label();
}
@Override
public NoteType fromString(String text) {
return null;
}
});
noteTypeCombo.setCellFactory(list -> new javafx.scene.control.ListCell<>() {
@Override
protected void updateItem(NoteType type, boolean empty) {
super.updateItem(type, empty);
setText(empty || type == null ? "" : type.label());
}
});
noteTypeCombo.setValue(NoteType.GENERAL);
noteTypeCombo.setOnAction(event -> onLoadNote());
noteHistoryList.getSelectionModel().selectedIndexProperty().addListener((obs, oldIdx, newIdx) -> {
int i = newIdx == null ? -1 : newIdx.intValue();
if (i >= 0 && i < noteHistoryNotes.size()) {
ReportNote selected = noteHistoryNotes.get(i);
noteTitleField.setText(selected.title());
noteContentArea.setText(selected.content());
populateNoteFields(selected);
noteVersionLabel.setText("檢視 v" + selected.version() + "（舊版，儲存將產生 v"
+ (noteHistoryNotes.stream().mapToInt(ReportNote::version).max().orElse(0) + 1) + "）");
}
});
// 首次載入失敗（如資料庫尚未就緒）不阻擋分頁開啟，留待使用者按「載入」重試。
try {
onLoadNote();
} catch (Exception ignored) {
noteVersionLabel.setText("尚未儲存（儲存後為 v1）");
}
}

/** 附註編輯區輸入的年度；格式錯誤時回傳 -1。 */
private int noteFiscalYear() {
try {
return Integer.parseInt(noteYearField.getText().trim());
} catch (NumberFormatException e) {
return -1;
}
}

/** 載入所選（年度、類型）的最新版附註並刷新版本歷史。 */
@FXML
public void onLoadNote() {
int year = noteFiscalYear();
NoteType type = noteTypeCombo.getValue();
if (year < 0 || type == null) {
if (host != null) host.showWarn("提示", "請輸入正確的年度（例如 2026）並選取附註類型");
return;
}
try {
rebuildNoteFieldEditors(type);
var latest = noteService.getLatest(year, type.code());
if (latest.isPresent()) {
noteTitleField.setText(latest.get().title());
noteContentArea.setText(latest.get().content());
populateNoteFields(latest.get());
noteVersionLabel.setText("目前最新版：v" + latest.get().version()
+ "（" + latest.get().updatedAt() + "，建立者：" + latest.get().createdBy() + "）");
} else {
noteTitleField.setText(type.label());
noteContentArea.setText("");
populateNoteFields(null);
noteVersionLabel.setText("尚未儲存（儲存後為 v1）");
}
List<ReportNote> history = noteService.getHistory(year, type.code());
noteHistoryNotes.clear();
noteHistoryNotes.addAll(history);
List<String> historyLabels = new ArrayList<>();
for (ReportNote note : history) {
historyLabels.add("v" + note.version() + " — " + note.updatedAt()
+ "（" + note.createdBy() + "）" + "　" + note.title());
}
noteHistoryList.setItems(FXCollections.observableArrayList(historyLabels));
} catch (Exception e) {
if (host != null) host.showError("載入附註失敗", e.getMessage());
}
}

/**
 * 依附註類型重建結構化欄位編輯器（L 批）：每類欄位定義逐一呈現
 * 標籤＋輸入框（提示含格式），說明欄位維持下方多行文字區。
 * 欄位定義為系統欄位設計，非法規要求。JavaFX 視覺未驗證，
 * 接線靠 FxmlWiringTest 靜態檢查。
 */
private void rebuildNoteFieldEditors(NoteType type) {
noteFieldEditors.clear();
noteFieldsBox.getChildren().clear();
for (NoteFieldDef def : type.fields()) {
if (ReportNoteDao.DESCRIPTION_KEY.equals(def.key())) {
continue;
}
Label label = new Label(def.label() + (def.required() ? "*:" : ":"));
label.setPrefWidth(200);
TextField editor = new TextField();
editor.setPromptText(def.hint());
editor.setPrefWidth(320);
noteFieldEditors.put(def.key(), editor);
noteFieldsBox.getChildren().add(new HBox(10, label, editor));
}
}

/** 將附註的結構化欄位值填入編輯器；note 為 null 時清空。 */
private void populateNoteFields(ReportNote note) {
noteFieldEditors.forEach((key, editor) -> {
String value = note == null ? null : note.fieldValue(key);
editor.setText(value == null ? "" : value);
});
}

/**
 * 儲存附註為新版本（舊版保留可查）。寫入限 MAKER／CHECKER，
 * 操作人身分以目前登入 Session 為準（正式環境未登入時拒絕）。
 */
@FXML
public void onSaveNote() {
int year = noteFiscalYear();
NoteType type = noteTypeCombo.getValue();
if (year < 0 || type == null) {
if (host != null) host.showWarn("提示", "請輸入正確的年度（例如 2026）並選取附註類型");
return;
}
try {
Map<String, String> fields = new LinkedHashMap<>();
fields.put(ReportNoteDao.DESCRIPTION_KEY, noteContentArea.getText());
noteFieldEditors.forEach((key, editor) -> fields.put(key, editor.getText()));
ReportNote saved = noteService.saveNoteFields(year, type.code(),
noteTitleField.getText(), fields, SessionContext.getUser());
noteVersionLabel.setText("已儲存為 v" + saved.version()
+ "（" + saved.updatedAt() + "，建立者：" + saved.createdBy() + "）");
onLoadNote();
// M4：OCI 附註唯讀勾稽——不一致僅警告，不阻擋儲存（已儲存為新版）、不自動改寫任一邊。
var ociWarning = noteService.ociReconciliationWarning(saved);
if (ociWarning.isPresent()) {
host.showWarn("已儲存（OCI 勾稽警告）", type.label() + "（" + year + " 年度）已儲存為 v" + saved.version() + "，舊版保留可查。\n" + ociWarning.get());
} else {
host.showInfo("儲存成功", type.label() + "（" + year + " 年度）已儲存為 v" + saved.version() + "，舊版保留可查。");
}
} catch (Exception e) {
host.showError("儲存附註失敗", e.getMessage());
}
}

/**
 * M4：匯出年度 OCI 附註勾稽警告（最新版不一致時回傳警告文字，
 * 一致／未填本期金額／無 OCI 附註時回傳 null）。唯讀，不阻擋匯出。
 */
private String ociExportWarning(int year) {
try {
return noteService.getLatest(year, NoteType.OTHER_COMPREHENSIVE_INCOME.code())
.flatMap(noteService::ociReconciliationWarning).orElse(null);
} catch (Exception e) {
return null;
}
}

/**
* 附註缺漏警告（AF 批）：匯出前檢查必填附註類型，只警告、不阻擋，
* 警告寫入審計（NOTE_MISSING_WARNING）。
*/
private void warnMissingNotesBeforeExport(int year) {
try {
noteService.recordMissingNoteWarning(year, SessionContext.getUser(), "報表匯出")
.ifPresent(w -> host.showWarn("附註缺漏警告", w));
} catch (Exception e) {
host.showWarn("附註缺漏警告", "附註缺漏檢查失敗（不阻擋匯出）：" + e.getMessage());
}
}

/** 報表匯出年度：查詢結束日之年度，未選時為今年。 */
private int exportFiscalYear() {
return reportEndDatePicker.getValue() == null
? LocalDate.now().getYear() : reportEndDatePicker.getValue().getYear();
}

/** 匯出本年度附註 CSV（最新版，各類型一列）。 */
@FXML
public void onExportNotesCsv() {
int year = noteFiscalYear();
if (year < 0) {
host.showWarn("提示", "請輸入正確的年度（例如 2026）");
return;
}
warnMissingNotesBeforeExport(year);
FileChooser chooser = new FileChooser();
chooser.setTitle("匯出財務報表附註 CSV");
chooser.setInitialFileName("Report_Notes_" + year + ".csv");
chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("CSV 檔案 (*.csv)", "*.csv"));
File file = chooser.showSaveDialog(null);
if (file != null) {
try {
reportService.exportNotesCsv(year, file.toPath());
String ociWarn = ociExportWarning(year);
if (ociWarn != null) {
host.showWarn("匯出成功（OCI 勾稽警告）", year + " 年度附註已成功匯出至:\n" + file.getAbsolutePath() + "\n" + ociWarn + "\n匯出檔欄位明細已加註差異金額。");
} else {
host.showInfo("匯出成功", year + " 年度附註已成功匯出至:\n" + file.getAbsolutePath());
}
} catch (Exception e) {
host.showError("匯出失敗", e.getMessage());
}
}
}

/** 匯出本年度附註 Excel（最新版，各類型一列）。 */
@FXML
public void onExportNotesXlsx() {
int year = noteFiscalYear();
if (year < 0) {
host.showWarn("提示", "請輸入正確的年度（例如 2026）");
return;
}
// M4：OCI 勾稽不一致時於匯出成功訊息附警告（匯出檔欄位明細另加註差異）；不阻擋匯出。
String ociWarn = ociExportWarning(year);
exportXlsx("匯出財務報表附註 Excel", "Report_Notes_" + year + ".xlsx",
year + " 年度附註" + (ociWarn == null ? "" : "（OCI 勾稽警告：" + ociWarn + " 匯出檔欄位明細已加註差異金額）"),
target -> reportService.exportNotesXlsx(year, target));
}

private void initReportColumns() {
colTbCode.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().accountCode()));
colTbName.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().accountName()));
colTbType.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().accountType()));
colTbDebit.setCellValueFactory(d -> new SimpleStringProperty(MoneyUtil.format(d.getValue().totalDebitMinor())));
colTbCredit.setCellValueFactory(d -> new SimpleStringProperty(MoneyUtil.format(d.getValue().totalCreditMinor())));
colTbNet.setCellValueFactory(d -> new SimpleStringProperty(MoneyUtil.format(d.getValue().netMinor())));

colBsSection.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().section()));
colBsCode.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().code()));
colBsName.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().name()));
colBsAmount.setCellValueFactory(d -> new SimpleStringProperty(MoneyUtil.format(d.getValue().amountMinor())));

colIsSection.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().section()));
colIsCode.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().code()));
colIsName.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().name()));
colIsAmount.setCellValueFactory(d -> new SimpleStringProperty(MoneyUtil.format(d.getValue().amountMinor())));

colEqSection.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().section()));
colEqCode.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().code()));
colEqName.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().name()));
colEqAmount.setCellValueFactory(d -> new SimpleStringProperty(MoneyUtil.format(d.getValue().amountMinor())));

colCfSection.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().section()));
colCfCode.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().code()));
colCfName.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().name()));
colCfAmount.setCellValueFactory(d -> new SimpleStringProperty(MoneyUtil.format(d.getValue().amountMinor())));

colGlDate.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().voucherDate()));
colGlVoucherNo.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().voucherNo()));
colGlSummary.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().summary()));
colGlMemo.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().memo()));
colGlDebit.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().debitMinor() > 0? MoneyUtil.format(d.getValue().debitMinor()): ""));
colGlCredit.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().creditMinor() > 0? MoneyUtil.format(d.getValue().creditMinor()): ""));
colGlBalance.setCellValueFactory(d -> new SimpleStringProperty(MoneyUtil.format(d.getValue().balanceMinor())));
}

/** 由會計科目分頁同步總分類帳的科目選單（原 loadAccounts 的一部分）。 */
public void setGlAccounts(List<Account> accounts) {
glAccountCombo.setItems(FXCollections.observableArrayList(accounts));
if (!accounts.isEmpty()) {
glAccountCombo.setValue(accounts.get(0));
}
}

@FXML
public void loadReports() {
String startDate = reportStartDatePicker.getValue() == null? null: reportStartDatePicker.getValue().toString();
String endDate = reportEndDatePicker.getValue() == null? null: reportEndDatePicker.getValue().toString();

tbTable.setItems(FXCollections.observableArrayList(reportService.getTrialBalance(startDate, endDate)));
bsTable.setItems(FXCollections.observableArrayList(reportService.getBalanceSheet(endDate)));
isTable.setItems(FXCollections.observableArrayList(reportService.getIncomeStatement(startDate, endDate)));
eqTable.setItems(FXCollections.observableArrayList(reportService.getEquityChanges(startDate, endDate)));
cfTable.setItems(FXCollections.observableArrayList(reportService.getCashFlow(startDate, endDate)));

Account glAcc = glAccountCombo.getValue();
if (glAcc!= null) {
glTable.setItems(FXCollections.observableArrayList(reportService.getGeneralLedger(glAcc.id(), startDate, endDate)));
}
}

@FXML
public void onExportReportCsv() {
warnMissingNotesBeforeExport(exportFiscalYear());
FileChooser chooser = new FileChooser();
chooser.setTitle("匯出試算表 CSV");
chooser.setInitialFileName("Trial_Balance_" + LocalDate.now() + ".csv");
chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("CSV 檔案 (*.csv)", "*.csv"));
File file = chooser.showSaveDialog(null);
if (file!= null) {
try {
String startDate = reportStartDatePicker.getValue() == null? null: reportStartDatePicker.getValue().toString();
String endDate = reportEndDatePicker.getValue() == null? null: reportEndDatePicker.getValue().toString();
reportService.exportTrialBalanceCsv(startDate, endDate, file.toPath());
host.showInfo("匯出成功", "試算表已成功匯出至:\n" + file.getAbsolutePath());
} catch (Exception e) {
host.showError("匯出失敗", e.getMessage());
}
}
}

@FXML
public void onExportReportXlsx() {
warnMissingNotesBeforeExport(exportFiscalYear());
FileChooser chooser = new FileChooser();
chooser.setTitle("匯出試算表 Excel");
chooser.setInitialFileName("Trial_Balance_" + LocalDate.now() + ".xlsx");
chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("Excel 檔案 (*.xlsx)", "*.xlsx"));
File file = chooser.showSaveDialog(null);
if (file!= null) {
try {
String startDate = reportStartDatePicker.getValue() == null? null: reportStartDatePicker.getValue().toString();
String endDate = reportEndDatePicker.getValue() == null? null: reportEndDatePicker.getValue().toString();
reportService.exportTrialBalanceXlsx(startDate, endDate, file.toPath());
host.showInfo("匯出成功", "試算表已成功匯出至:\n" + file.getAbsolutePath());
} catch (Exception e) {
host.showError("匯出失敗", e.getMessage());
}
}
}

    // ------------------------------------------------------------------
    // 其餘五份報表的 Excel 匯出（Item 3）與五份比較期報表的 Excel 匯出
    // （Item 2），皆沿用 onExportReportXlsx 的模式：FileChooser →
    // ReportService.export*Xlsx → host.showInfo/showError。
    //
    // 比較期區間：由上方「比較期（上期）」DatePicker 明確指定，預設為本期
    // 區間往前推一年（去年同期）。資產負債表為時點報表，僅用截止日
    // （本期截止日＝查詢結束日，上期截止日＝比較期結束日）。
    // 總分類帳為逐筆明細，不做比較期欄位，故無比較期版本。
    // ------------------------------------------------------------------

    /** 供新匯出按鈕共用的 xlsx 匯出流程（檔名、標題、成功訊息由呼叫端指定）。 */
    private interface XlsxExporter {
        void export(java.nio.file.Path target) throws Exception;
    }

    private void exportXlsx(String title, String initialFileName, String label, XlsxExporter exporter) {
        warnMissingNotesBeforeExport(exportFiscalYear());
        FileChooser chooser = new FileChooser();
        chooser.setTitle(title);
        chooser.setInitialFileName(initialFileName);
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("Excel 檔案 (*.xlsx)", "*.xlsx"));
        File file = chooser.showSaveDialog(null);
        if (file != null) {
            try {
                exporter.export(file.toPath());
                host.showInfo("匯出成功", label + "已成功匯出至:\n" + file.getAbsolutePath());
            } catch (Exception e) {
                host.showError("匯出失敗", e.getMessage());
            }
        }
    }

    private String pickerDate(DatePicker picker) {
        return picker.getValue() == null ? null : picker.getValue().toString();
    }

    private String currentStart() {
        return pickerDate(reportStartDatePicker);
    }

    private String currentEnd() {
        return pickerDate(reportEndDatePicker);
    }

    /** 比較期區間是否已選取；未選時提示並回傳 false。 */
    private boolean requirePriorRange() {
        if (priorStartDatePicker.getValue() == null || priorEndDatePicker.getValue() == null) {
            host.showWarn("提示", "請先選取比較期（上期）區間");
            return false;
        }
        return true;
    }

    @FXML
    public void onExportBalanceSheetXlsx() {
        String asOf = currentEnd();
        exportXlsx("匯出資產負債表 Excel", "Balance_Sheet_" + LocalDate.now() + ".xlsx", "資產負債表",
                target -> reportService.exportBalanceSheetXlsx(asOf, target));
    }

    @FXML
    public void onExportIncomeStatementXlsx() {
        String start = currentStart();
        String end = currentEnd();
        exportXlsx("匯出損益表 Excel", "Income_Statement_" + LocalDate.now() + ".xlsx", "損益表",
                target -> reportService.exportIncomeStatementXlsx(start, end, target));
    }

    @FXML
    public void onExportEquityChangesXlsx() {
        String start = currentStart();
        String end = currentEnd();
        exportXlsx("匯出權益變動表 Excel", "Equity_Changes_" + LocalDate.now() + ".xlsx", "權益變動表",
                target -> reportService.exportEquityChangesXlsx(start, end, target));
    }

    @FXML
    public void onExportCashFlowXlsx() {
        String start = currentStart();
        String end = currentEnd();
        exportXlsx("匯出現金流量表 Excel", "Cash_Flow_" + LocalDate.now() + ".xlsx", "現金流量表",
                target -> reportService.exportCashFlowXlsx(start, end, target));
    }

    @FXML
    public void onExportGeneralLedgerXlsx() {
        Account glAcc = glAccountCombo.getValue();
        if (glAcc == null) {
            host.showWarn("提示", "請先在總分類帳分頁選取科目");
            return;
        }
        String start = currentStart();
        String end = currentEnd();
        exportXlsx("匯出總分類帳 Excel",
                "General_Ledger_" + glAcc.code() + "_" + LocalDate.now() + ".xlsx",
                "總分類帳（" + glAcc.code() + " " + glAcc.name() + "）",
                target -> reportService.exportGeneralLedgerXlsx(glAcc.id(), glAcc.name(), start, end, target));
    }

    @FXML
    public void onExportTrialBalanceComparisonXlsx() {
        if (!requirePriorRange()) return;
        String start = currentStart();
        String end = currentEnd();
        String priorStart = pickerDate(priorStartDatePicker);
        String priorEnd = pickerDate(priorEndDatePicker);
        exportXlsx("匯出試算表比較期 Excel", "Trial_Balance_Comparison_" + LocalDate.now() + ".xlsx",
                "試算表比較期（本期 " + start + "～" + end + "，上期 " + priorStart + "～" + priorEnd + "）",
                target -> reportService.exportTrialBalanceComparisonXlsx(start, end, priorStart, priorEnd, target));
    }

    @FXML
    public void onExportBalanceSheetComparisonXlsx() {
        if (!requirePriorRange()) return;
        String asOf = currentEnd();
        String priorAsOf = pickerDate(priorEndDatePicker);
        exportXlsx("匯出資產負債表比較期 Excel", "Balance_Sheet_Comparison_" + LocalDate.now() + ".xlsx",
                "資產負債表比較期（本期截止 " + asOf + "，上期截止 " + priorAsOf + "）",
                target -> reportService.exportBalanceSheetComparisonXlsx(asOf, priorAsOf, target));
    }

    @FXML
    public void onExportIncomeStatementComparisonXlsx() {
        if (!requirePriorRange()) return;
        String start = currentStart();
        String end = currentEnd();
        String priorStart = pickerDate(priorStartDatePicker);
        String priorEnd = pickerDate(priorEndDatePicker);
        exportXlsx("匯出損益表比較期 Excel", "Income_Statement_Comparison_" + LocalDate.now() + ".xlsx",
                "損益表比較期（本期 " + start + "～" + end + "，上期 " + priorStart + "～" + priorEnd + "）",
                target -> reportService.exportIncomeStatementComparisonXlsx(start, end, priorStart, priorEnd, target));
    }

    @FXML
    public void onExportEquityChangesComparisonXlsx() {
        if (!requirePriorRange()) return;
        String start = currentStart();
        String end = currentEnd();
        String priorStart = pickerDate(priorStartDatePicker);
        String priorEnd = pickerDate(priorEndDatePicker);
        exportXlsx("匯出權益變動表比較期 Excel", "Equity_Changes_Comparison_" + LocalDate.now() + ".xlsx",
                "權益變動表比較期（本期 " + start + "～" + end + "，上期 " + priorStart + "～" + priorEnd + "）",
                target -> reportService.exportEquityChangesComparisonXlsx(start, end, priorStart, priorEnd, target));
    }

    @FXML
    public void onExportCashFlowComparisonXlsx() {
        if (!requirePriorRange()) return;
        String start = currentStart();
        String end = currentEnd();
        String priorStart = pickerDate(priorStartDatePicker);
        String priorEnd = pickerDate(priorEndDatePicker);
        exportXlsx("匯出現金流量表比較期 Excel", "Cash_Flow_Comparison_" + LocalDate.now() + ".xlsx",
                "現金流量表比較期（本期 " + start + "～" + end + "，上期 " + priorStart + "～" + priorEnd + "）",
                target -> reportService.exportCashFlowComparisonXlsx(start, end, priorStart, priorEnd, target));
    }

    // ------------------------------------------------------------------
    // D5：其餘五份報表與五份比較期報表的 CSV 匯出按鈕（試算表單期 CSV
    // 原已有）。CSV service 方法皆已存在，沿用既有匯出邏輯與公式注入
    // 防護（escapeCsv 含去前導空白檢查）；總分類帳無比較期版本。
    // ------------------------------------------------------------------

    /** 供 CSV 匯出按鈕共用的匯出流程（與 exportXlsx 同模式）。 */
    private void exportCsv(String title, String initialFileName, String label, XlsxExporter exporter) {
        warnMissingNotesBeforeExport(exportFiscalYear());
        FileChooser chooser = new FileChooser();
        chooser.setTitle(title);
        chooser.setInitialFileName(initialFileName);
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("CSV 檔案 (*.csv)", "*.csv"));
        File file = chooser.showSaveDialog(null);
        if (file != null) {
            try {
                exporter.export(file.toPath());
                host.showInfo("匯出成功", label + "已成功匯出至:\n" + file.getAbsolutePath());
            } catch (Exception e) {
                host.showError("匯出失敗", e.getMessage());
            }
        }
    }

    @FXML
    public void onExportBalanceSheetCsv() {
        String asOf = currentEnd();
        exportCsv("匯出資產負債表 CSV", "Balance_Sheet_" + LocalDate.now() + ".csv", "資產負債表",
                target -> reportService.exportBalanceSheetCsv(asOf, target));
    }

    @FXML
    public void onExportIncomeStatementCsv() {
        String start = currentStart();
        String end = currentEnd();
        exportCsv("匯出損益表 CSV", "Income_Statement_" + LocalDate.now() + ".csv", "損益表",
                target -> reportService.exportIncomeStatementCsv(start, end, target));
    }

    @FXML
    public void onExportEquityChangesCsv() {
        String start = currentStart();
        String end = currentEnd();
        exportCsv("匯出權益變動表 CSV", "Equity_Changes_" + LocalDate.now() + ".csv", "權益變動表",
                target -> reportService.exportEquityChangesCsv(start, end, target));
    }

    @FXML
    public void onExportCashFlowCsv() {
        String start = currentStart();
        String end = currentEnd();
        exportCsv("匯出現金流量表 CSV", "Cash_Flow_" + LocalDate.now() + ".csv", "現金流量表",
                target -> reportService.exportCashFlowCsv(start, end, target));
    }

    @FXML
    public void onExportGeneralLedgerCsv() {
        Account glAcc = glAccountCombo.getValue();
        if (glAcc == null) {
            host.showWarn("提示", "請先在總分類帳分頁選取科目");
            return;
        }
        String start = currentStart();
        String end = currentEnd();
        exportCsv("匯出總分類帳 CSV",
                "General_Ledger_" + glAcc.code() + "_" + LocalDate.now() + ".csv",
                "總分類帳（" + glAcc.code() + " " + glAcc.name() + "）",
                target -> reportService.exportGeneralLedgerCsv(glAcc.id(), glAcc.name(), start, end, target));
    }

    @FXML
    public void onExportTrialBalanceComparisonCsv() {
        if (!requirePriorRange()) return;
        String start = currentStart();
        String end = currentEnd();
        String priorStart = pickerDate(priorStartDatePicker);
        String priorEnd = pickerDate(priorEndDatePicker);
        exportCsv("匯出試算表比較期 CSV", "Trial_Balance_Comparison_" + LocalDate.now() + ".csv",
                "試算表比較期（本期 " + start + "～" + end + "，上期 " + priorStart + "～" + priorEnd + "）",
                target -> reportService.exportTrialBalanceComparisonCsv(start, end, priorStart, priorEnd, target));
    }

    @FXML
    public void onExportBalanceSheetComparisonCsv() {
        if (!requirePriorRange()) return;
        String asOf = currentEnd();
        String priorAsOf = pickerDate(priorEndDatePicker);
        exportCsv("匯出資產負債表比較期 CSV", "Balance_Sheet_Comparison_" + LocalDate.now() + ".csv",
                "資產負債表比較期（本期截止 " + asOf + "，上期截止 " + priorAsOf + "）",
                target -> reportService.exportBalanceSheetComparisonCsv(asOf, priorAsOf, target));
    }

    @FXML
    public void onExportIncomeStatementComparisonCsv() {
        if (!requirePriorRange()) return;
        String start = currentStart();
        String end = currentEnd();
        String priorStart = pickerDate(priorStartDatePicker);
        String priorEnd = pickerDate(priorEndDatePicker);
        exportCsv("匯出損益表比較期 CSV", "Income_Statement_Comparison_" + LocalDate.now() + ".csv",
                "損益表比較期（本期 " + start + "～" + end + "，上期 " + priorStart + "～" + priorEnd + "）",
                target -> reportService.exportIncomeStatementComparisonCsv(start, end, priorStart, priorEnd, target));
    }

    @FXML
    public void onExportEquityChangesComparisonCsv() {
        if (!requirePriorRange()) return;
        String start = currentStart();
        String end = currentEnd();
        String priorStart = pickerDate(priorStartDatePicker);
        String priorEnd = pickerDate(priorEndDatePicker);
        exportCsv("匯出權益變動表比較期 CSV", "Equity_Changes_Comparison_" + LocalDate.now() + ".csv",
                "權益變動表比較期（本期 " + start + "～" + end + "，上期 " + priorStart + "～" + priorEnd + "）",
                target -> reportService.exportEquityChangesComparisonCsv(start, end, priorStart, priorEnd, target));
    }

    @FXML
    public void onExportCashFlowComparisonCsv() {
        if (!requirePriorRange()) return;
        String start = currentStart();
        String end = currentEnd();
        String priorStart = pickerDate(priorStartDatePicker);
        String priorEnd = pickerDate(priorEndDatePicker);
        exportCsv("匯出現金流量表比較期 CSV", "Cash_Flow_Comparison_" + LocalDate.now() + ".csv",
                "現金流量表比較期（本期 " + start + "～" + end + "，上期 " + priorStart + "～" + priorEnd + "）",
                target -> reportService.exportCashFlowComparisonCsv(start, end, priorStart, priorEnd, target));
    }

    // ------------------------------------------------------------------
    // 稅務匯出（C1）：401／營所稅結算由已過帳傳票自動組裝
    // （TaxExportAssemblyService），扣繳所得人資料帳上無來源、多筆人工
    // 輸入（L3：文字區逐行，單行即單筆）。401 另有官方申報書檔
    // TET_U 匯出（S 批，附件六 112 欄；分列與身分欄人工補充輸入，
    // 勾稽不一致整批拒絕）；自訂 CSV／固定格式與扣繳／營所稅維持
    // 未對照。皆僅供內部試算（INTERNAL_ESTIMATE_ONLY），非申報本身，
    // BAN.TXT 與檢核程式前端審核不在範圍。匯出權限沿用本分頁既有
    // 匯出按鈕慣例：無角色限制（不自創權限模型）。申報人個資僅
    // 匯出時輸入，不存 DB、不寫 log。JavaFX 視覺未驗證（靜態接線
    // 測試涵蓋 fx:id／handler）。
    // ------------------------------------------------------------------

    private void initTaxExport() {
        LocalDate today = LocalDate.now();
        vatRocYearField.setText(String.valueOf(today.getYear() - 1911));
        vatPeriodCombo.setItems(FXCollections.observableArrayList(
                "第1期（1-2月）", "第2期（3-4月）", "第3期（5-6月）",
                "第4期（7-8月）", "第5期（9-10月）", "第6期（11-12月）"));
        vatPeriodCombo.setValue(vatPeriodCombo.getItems().get((today.getMonthValue() - 1) / 2));
        citYearField.setText(String.valueOf(today.getYear()));
        // 公司名稱預填 system_meta company_name、統一編號預填
        // company_tax_id（N1；皆可能為空，使用者可修改，未設定統編
        // 維持人工輸入）。讀取失敗不阻擋分頁開啟。
        try {
            VoucherService voucherService = new VoucherService();
            taxCompanyField.setText(voucherService.getCompanyName());
            taxGuiField.setText(voucherService.getCompanyTaxId());
        } catch (Exception ignored) {
            taxCompanyField.setText("");
            taxGuiField.setText("");
        }
    }

    private int parseIntField(TextField field, String label) {
        try {
            return Integer.parseInt(field.getText().trim());
        } catch (Exception e) {
            throw new IllegalArgumentException(label + "格式錯誤: " + field.getText());
        }
    }

    private long parseMoneyField(TextField field, String label) {
        try {
            return MoneyUtil.toMinor(field.getText());
        } catch (Exception e) {
            throw new IllegalArgumentException(label + "金額格式錯誤（元）: " + field.getText());
        }
    }

    private interface TaxFileExporter {
        void export(java.nio.file.Path target) throws Exception;
    }

    /** 稅務匯出共用流程：FileChooser → 匯出 → 結果標籤＋定位警語提示。 */
    private void exportTaxFile(String title, String initialFileName, String extDesc, String ext,
                               String summary, TaxFileExporter exporter) {
        exportTaxFile(title, initialFileName, extDesc, ext, summary, exporter,
                TaxExportService.EXPORT_POSITIONING);
    }

    private void exportTaxFile(String title, String initialFileName, String extDesc, String ext,
                               String summary, TaxFileExporter exporter, String positioning) {
        FileChooser chooser = new FileChooser();
        chooser.setTitle(title);
        chooser.setInitialFileName(initialFileName);
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter(extDesc, ext));
        File file = chooser.showSaveDialog(null);
        if (file == null) {
            return;
        }
        try {
            exporter.export(file.toPath());
            taxExportResultLabel.setText(summary + "；已匯出至 " + file.getAbsolutePath()
                    + "（INTERNAL_ESTIMATE_ONLY，非申報本身）");
            host.showInfo("匯出成功", summary + "\n已成功匯出至:\n" + file.getAbsolutePath()
                    + "\n\n" + positioning);
        } catch (Exception e) {
            taxExportResultLabel.setText("匯出失敗：" + e.getMessage());
            host.showError("匯出失敗", e.getMessage());
        }
    }

    @FXML
    public void onExportVat401Csv() {
        try {
            int rocYear = parseIntField(vatRocYearField, "401 申報民國年");
            int period = vatPeriodCombo.getSelectionModel().getSelectedIndex() + 1;
            var data = taxAssemblyService.assembleVat401(
                    taxGuiField.getText(), taxCompanyField.getText(), rocYear, period);
            String summary = "401 民國" + rocYear + "年第" + period + "期：銷售額 "
                    + MoneyUtil.format(data.salesMinor()) + "、銷項稅額 "
                    + MoneyUtil.format(data.outputVatMinor()) + "、可扣抵進項 "
                    + MoneyUtil.format(data.deductibleInputVatMinor()) + "、上期留抵 "
                    + MoneyUtil.format(data.priorCreditMinor()) + "、應納 "
                    + MoneyUtil.format(data.taxPayableMinor()) + "、留抵 "
                    + MoneyUtil.format(data.carryforwardMinor()) + "（元）"
                    // N4：組裝警告（疑似結轉拆分）同步顯示於匯出摘要，
                    // 提示人工核對；匯出檔定位文字亦含同一警告。
                    + (data.warnings().isEmpty() ? ""
                            : "；⚠ " + String.join("；⚠ ", data.warnings()));
            exportTaxFile("匯出 401 營業稅資料檔 CSV",
                    "vat401-" + rocYear + "0" + period + ".csv", "CSV 檔案 (*.csv)", "*.csv",
                    summary, target -> taxExportService.exportVat401CsvToFile(data, target));
        } catch (Exception e) {
            taxExportResultLabel.setText("組裝失敗：" + e.getMessage());
            host.showError("401 組裝失敗", e.getMessage());
        }
    }

    /**
     * 401 官方申報書檔 TET_U 匯出（S 批）：帳上合計自動組裝帶入
     * （序號 14/20/82/87/88/91/92），分列與身分欄由下方補充文字區
     * 人工輸入（鍵=值逐行，見 Vat401TetUExportService.parseSupplementalText）；
     * 分列勾稽不一致、未填分列未歸類確認、應為零欄位未明示確認、
     * 非整元皆整批拒絕並顯示差額／原因。檔名預設統編.TET_U。
     */
    @FXML
    public void onExportVat401TetU() {
        try {
            int rocYear = parseIntField(vatRocYearField, "401 申報民國年");
            int period = vatPeriodCombo.getSelectionModel().getSelectedIndex() + 1;
            var data = taxAssemblyService.assembleVat401(
                    taxGuiField.getText(), taxCompanyField.getText(), rocYear, period);
            var supplement = tetuExportService.parseSupplementalText(tetuSupplementArea.getText());
            // 先完整驗證／產生內容（勾稽失敗在此拒絕，不開啟存檔對話框）
            tetuExportService.exportTetU(data, supplement);
            String summary = "401 TET_U 民國" + rocYear + "年第" + period + "期：銷售額 "
                    + MoneyUtil.format(data.salesMinor()) + "、銷項稅額 "
                    + MoneyUtil.format(data.outputVatMinor()) + "、可扣抵進項 "
                    + MoneyUtil.format(data.deductibleInputVatMinor()) + "、上期留抵 "
                    + MoneyUtil.format(data.priorCreditMinor()) + "、應納 "
                    + MoneyUtil.format(data.taxPayableMinor()) + "、留抵 "
                    + MoneyUtil.format(data.carryforwardMinor()) + "（元）"
                    + (data.warnings().isEmpty() ? ""
                            : "；⚠ " + String.join("；⚠ ", data.warnings()));
            exportTaxFile("匯出 401 申報書檔 TET_U",
                    Vat401TetUExportService.fileName(data.gui()),
                    "TET_U 檔案 (*.TET_U)", "*.TET_U", summary,
                    target -> tetuExportService.exportTetUToFile(data, supplement, target),
                    Vat401TetUExportService.TET_U_POSITIONING);
        } catch (Exception e) {
            taxExportResultLabel.setText("匯出失敗：" + e.getMessage());
            host.showError("401 TET_U 匯出失敗", e.getMessage());
        }
    }

    @FXML
    public void onExportCitCsv() {
        try {
            int taxYear = parseIntField(citYearField, "營所稅課稅年度");
            var data = taxAssemblyService.assembleCit(
                    taxGuiField.getText(), taxCompanyField.getText(), taxYear,
                    parseMoneyField(citNonDeductibleField, "不可扣抵費用"),
                    parseMoneyField(citExemptField, "免稅所得"),
                    parseMoneyField(citLossField, "虧損扣抵"));
            String summary = "營所稅 " + taxYear + " 年度：帳面淨利 "
                    + MoneyUtil.format(data.bookNetIncomeMinor()) + "、課稅所得額 "
                    + MoneyUtil.format(data.taxableIncomeMinor()) + "、應納稅額 "
                    + MoneyUtil.format(data.taxPayableMinor()) + "（元）";
            exportTaxFile("匯出營所稅結算資料檔 CSV", "cit-" + taxYear + ".csv",
                    "CSV 檔案 (*.csv)", "*.csv", summary,
                    target -> taxExportService.exportCitCsvToFile(data, target));
        } catch (Exception e) {
            taxExportResultLabel.setText("組裝失敗：" + e.getMessage());
            host.showError("營所稅組裝失敗", e.getMessage());
        }
    }

    /**
     * 營所稅官方媒體檔案匯出（U–AA 批）：主檔 .001 含本稅全表
     * （001/010/020/030/040/05A/05B/05C/060/09A–09D/130/151/
     * 160/05D/B10–B73/C10–C20/110/120）與租稅減免全表
     * （A1–A32 頁），另採七頁宣告另採時明細另產獨立檔
     * （.K01/.X01/.G01/.B01/.C01/.E01/.A01），格式對照財政
     * 資訊中心 114 年度本稅及租稅減免檔案格式 Ver114.1 與
     * 單獨頁次另採媒申檔案格式 Ver114.00；帳載／餘額自動
     * 組裝，基本資料與調整／明細欄由下方補充文字區人工輸入
     * （鍵=值逐行，見 CitOfficialExportService
     * .parseSupplementalText；租減另採五頁宣告鍵 Y 主檔／
     * S 另採／N 免填，媒體遞送單填遞送機關代號才產出）；
     * 勾稽不一致、缺必填、非整元整份拒絕。先完整組裝驗證，
     * 再選目錄一次寫入全部檔案（官方檔名）。仍非申報本身
     * （INTERNAL_ESTIMATE_ONLY）。JavaFX 視覺未驗證。
     */
    @FXML
    public void onExportCitOfficial() {
        try {
            int taxYear = parseIntField(citYearField, "營所稅課稅年度");
            var book = taxAssemblyService.assembleCitOfficialBook(
                    taxGuiField.getText(), taxCompanyField.getText(), taxYear,
                    parseMoneyField(citNonDeductibleField, "不可扣抵費用"),
                    parseMoneyField(citExemptField, "免稅所得"),
                    parseMoneyField(citLossField, "虧損扣抵"));
            var supplement = citOfficialExportService.parseSupplementalText(
                    citOfficialSupplementArea.getText());
            // 先完整組裝驗證（勾稽失敗在此拒絕，不開啟目錄選擇）
            var result = citOfficialExportService.exportOfficialMulti(
                    book, supplement);
            var main = result.main();
            StringBuilder summary = new StringBuilder(
                    "營所稅官方媒體檔案 " + taxYear + " 年度（主檔 "
                            + main.fileName() + " 共 " + main.recordCount()
                            + " 筆紀錄");
            for (var file : result.separateFiles()) {
                summary.append("；另採 ").append(file.fileName())
                        .append(" 共 ").append(file.recordCount()).append(" 筆");
            }
            summary.append("）：帳面淨利 ").append(main.bookNetYuan())
                    .append("、課稅所得額 ").append(main.taxableYuan())
                    .append("、應納稅額 ").append(main.taxYuan())
                    .append("、資產總額 ").append(main.balanceTotalYuan())
                    .append("（元）");
            DirectoryChooser chooser = new DirectoryChooser();
            chooser.setTitle("選擇營所稅官方媒體檔案匯出目錄（主檔＋另採獨立檔一次寫入）");
            File directory = chooser.showDialog(null);
            if (directory == null) {
                return;
            }
            var written = citOfficialExportService.writeMultiToDirectory(
                    result, directory.toPath());
            StringBuilder paths = new StringBuilder();
            for (var path : written) {
                paths.append("\n").append(path.toAbsolutePath());
            }
            taxExportResultLabel.setText(summary + "；已匯出至 "
                    + directory.getAbsolutePath()
                    + "（INTERNAL_ESTIMATE_ONLY，非申報本身）");
            host.showInfo("匯出成功", summary + "\n已成功匯出至:" + paths
                    + "\n\n" + CitOfficialExportService.OFFICIAL_POSITIONING);
        } catch (Exception e) {
            taxExportResultLabel.setText("匯出失敗：" + e.getMessage());
            host.showError("營所稅官方格式匯出失敗", e.getMessage());
        }
    }

    /**
     * 扣繳多筆輸入（L3）：文字區逐行組裝（每行一筆、| 分隔六欄，
     * 單行即單筆），逐行解析、逐筆驗證，任一錯誤整批拒絕並指出
     * 第幾行／第幾筆（TaxExportAssemblyService.assembleWithholding）。
     */
    private List<TaxExportService.WithholdingRow> withholdingInput() {
        return taxAssemblyService.assembleWithholding(
                taxGuiField.getText(), taxCompanyField.getText(), whRowsArea.getText());
    }

    /** 扣繳多筆總額核對摘要（筆數與合計，元），匯出前後皆顯示供核對。 */
    private String withholdingSummary(String label, List<TaxExportService.WithholdingRow> rows) {
        var totals = taxExportService.summarizeWithholding(rows);
        return label + "（多筆人工輸入，共 " + totals.rowCount() + " 筆：給付總額合計 "
                + MoneyUtil.format(totals.grossMinor()) + "、扣繳稅額合計 "
                + MoneyUtil.format(totals.withheldMinor()) + "、給付淨額合計 "
                + MoneyUtil.format(totals.netMinor()) + " 元）";
    }

    @FXML
    public void onExportWithholdingCsv() {
        try {
            var rows = withholdingInput();
            exportTaxFile("匯出扣繳憑單資料檔 CSV", "withholding-" + LocalDate.now() + ".csv",
                    "CSV 檔案 (*.csv)", "*.csv", withholdingSummary("扣繳憑單資料檔", rows),
                    target -> taxExportService.exportWithholdingCsvToFile(rows, target));
        } catch (Exception e) {
            taxExportResultLabel.setText("匯出失敗：" + e.getMessage());
            host.showError("扣繳匯出失敗", e.getMessage());
        }
    }

    /**
     * 扣繳官方分隔符號格式（T 批，115 年 12 月修正版要點）：先完整
     * 驗證（代號明示、逐筆證號別／地址／所屬期間、申報書勾稽、
     * 單位基本資料）才開存檔對話框；個資補充輸入不存 DB。
     * JavaFX 視覺未驗證（靜態接線見 FxmlWiringTest）。
     */
    @FXML
    public void onExportWithholdingOfficial() {
        try {
            var rows = withholdingInput();
            var supplement = withholdingOfficialExportService.parseSupplementalText(
                    whOfficialSupplementArea.getText());
            var result = withholdingOfficialExportService.exportOfficial(rows, supplement);
            String summary = "扣繳官方分隔符號格式（共 " + result.rowCount() + " 筆所得資料、"
                    + result.declarationGroupCount() + " 組申報書資料：給付總額合計 "
                    + result.grossYuan() + "、扣繳稅額合計 " + result.withheldYuan()
                    + "、給付淨額合計 " + result.netYuan() + " 元）";
            exportTaxFile("匯出扣繳官方分隔符號格式", result.fileName(),
                    "官方分隔符號格式檔案 (*.U8)", "*.U8", summary,
                    target -> withholdingOfficialExportService.exportOfficialToFile(
                            rows, supplement, target),
                    WithholdingOfficialExportService.OFFICIAL_POSITIONING);
        } catch (Exception e) {
            taxExportResultLabel.setText("匯出失敗：" + e.getMessage());
            host.showError("扣繳官方格式匯出失敗", e.getMessage());
        }
    }

    @FXML
    public void onExportWithholdingFixedWidth() {
        try {
            var rows = withholdingInput();
            exportTaxFile("匯出扣繳憑單固定格式文字檔", "withholding-" + LocalDate.now() + ".txt",
                    "文字檔 (*.txt)", "*.txt", withholdingSummary("扣繳憑單固定格式文字檔", rows),
                    target -> taxExportService.exportWithholdingFixedWidthToFile(rows, target));
        } catch (Exception e) {
            taxExportResultLabel.setText("匯出失敗：" + e.getMessage());
            host.showError("扣繳匯出失敗", e.getMessage());
        }
    }


@FXML
public void onReconcileReports() {
String start = reportStartDatePicker.getValue() == null? null: reportStartDatePicker.getValue().toString();
String end = reportEndDatePicker.getValue() == null? null: reportEndDatePicker.getValue().toString();
try {
var results = reconciliationService.reconcile(start, end);
StringBuilder sb = new StringBuilder();
boolean allPassed = true;
boolean hasFailed = false;
boolean hasNotChecked = false;
for (var r: results) {
String tag;
if (r.status() == ReportReconciliationService.CheckStatus.PASSED) {
tag = "";
} else if (r.status() == ReportReconciliationService.CheckStatus.FAILED) {
tag = "";
hasFailed = true;
allPassed = false;
} else {
tag = "";
hasNotChecked = true;
allPassed = false;
}
sb.append(tag).append(" ").append(r.name()).append(" — ").append(r.detail()).append("\n");
}
if (allPassed) host.showInfo("報表勾稽", "全部通過\n\n" + sb);
else if (hasFailed) host.showWarn("報表勾稽", "存在勾稽失敗項目\n\n" + sb);
else host.showWarn("報表勾稽", "存在未檢查項目，未全部通過\n\n" + sb);
} catch (Exception e) {
host.showError("勾稽失敗", e.getMessage());
}
}
}
