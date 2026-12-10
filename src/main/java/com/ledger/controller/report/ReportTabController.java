package com.ledger.controller.report;

import com.ledger.controller.TabHost;
import com.ledger.model.Account;
import com.ledger.model.FinancialStatementItem;
import com.ledger.model.GeneralLedgerItem;
import com.ledger.model.TrialBalanceItem;
import com.ledger.service.ReportReconciliationService;
import com.ledger.service.ReportService;
import com.ledger.util.MoneyUtil;
import javafx.beans.property.SimpleStringProperty;
import javafx.collections.FXCollections;
import javafx.fxml.FXML;
import javafx.scene.control.ComboBox;
import javafx.scene.control.DatePicker;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.stage.FileChooser;

import java.io.File;
import java.time.LocalDate;
import java.util.List;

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

private TabHost host;

private ReportService reportService;
private ReportReconciliationService reconciliationService;

public void setHost(TabHost host) {
this.host = host;
}

@FXML
public void initialize() {
reportService = new ReportService();
reconciliationService = new ReportReconciliationService();
initReportColumns();

// 預設報表查詢區間為當月 1 日 ~ 今天，提升使用體驗
LocalDate today = LocalDate.now();
reportStartDatePicker.setValue(today.withDayOfMonth(1));
reportEndDatePicker.setValue(today);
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
