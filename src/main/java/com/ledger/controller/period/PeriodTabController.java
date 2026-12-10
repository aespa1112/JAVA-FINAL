package com.ledger.controller.period;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.controller.TabHost;
import com.ledger.dao.AuditDao;
import com.ledger.dao.FiscalPeriodDao;
import com.ledger.model.FiscalPeriod;
import com.ledger.model.OperatorRole;
import com.ledger.service.ClosingService;
import com.ledger.service.OpeningBalanceService;
import com.ledger.service.YearEndClosingService;
import javafx.beans.property.SimpleStringProperty;
import javafx.collections.FXCollections;
import javafx.fxml.FXML;
import javafx.scene.control.Alert;
import javafx.scene.control.ButtonType;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.TextInputDialog;

import java.sql.SQLException;
import java.util.List;

/** 會計期間與結帳分頁。 */
public class PeriodTabController {

@FXML private TableView<FiscalPeriod> periodTable;
@FXML private TableColumn<FiscalPeriod, String> colPeriodYear;
@FXML private TableColumn<FiscalPeriod, String> colPeriodMonth;
@FXML private TableColumn<FiscalPeriod, String> colPeriodStatus;

private TabHost host;

private FiscalPeriodDao periodDao;
private AuditDao auditDao;
private ClosingService closingService;
private YearEndClosingService yearEndClosingService;
private OpeningBalanceService openingBalanceService;

public void setHost(TabHost host) {
this.host = host;
}

@FXML
public void initialize() {
periodDao = new FiscalPeriodDao();
auditDao = new AuditDao();
closingService = new ClosingService(periodDao, auditDao);
yearEndClosingService = new YearEndClosingService();
openingBalanceService = new OpeningBalanceService();
initPeriodColumns();
}

private void initPeriodColumns() {
colPeriodYear.setCellValueFactory(d -> new SimpleStringProperty(String.valueOf(d.getValue().year())));
colPeriodMonth.setCellValueFactory(d -> new SimpleStringProperty(String.format("%02d 月", d.getValue().month())));
colPeriodStatus.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().isOpen()? "未結帳 (OPEN)": "已結帳 (CLOSED)"));
}

@FXML
public void loadPeriods() {
try {
List<FiscalPeriod> list = periodDao.findAll();
periodTable.setItems(FXCollections.observableArrayList(list));
} catch (SQLException e) {
host.showError("載入會計期間失敗", e.getMessage());
}
}

@FXML
public void onClosePeriod() {
OperatorRole role = OperatorRole.resolve(host.getOperator());
if (role!= OperatorRole.CHECKER) { host.showWarn("權限不足", "期末結帳涉及帳簿鎖定，僅會計師（審核人）有權操作。"); return;}
FiscalPeriod selected = periodTable.getSelectionModel().getSelectedItem();
if (selected == null) {
host.showWarn("提示", "請先選取要結帳的會計期間");
return;
}

try {
closingService.closePeriod(selected.year(), selected.month(), host.getOperator());
host.showInfo("結帳完成", String.format("%d年%02d月 期間已成功結帳鎖定！", selected.year(), selected.month()));
loadPeriods();
host.refreshAudits();
} catch (Exception e) {
host.showError("結帳未通過", e.getMessage());
}
}

@FXML
public void onReopenPeriod() {
OperatorRole role = OperatorRole.resolve(host.getOperator());
if (role!= OperatorRole.CHECKER) { host.showWarn("權限不足", "反結帳操作僅會計師（審核人）有權執行。"); return;}
FiscalPeriod selected = periodTable.getSelectionModel().getSelectedItem();
if (selected == null) {
host.showWarn("提示", "請先選取要反結帳的會計期間");
return;
}

TextInputDialog reasonDialog = new TextInputDialog();
reasonDialog.setTitle("反結帳原因");
reasonDialog.setHeaderText(String.format("即將重新開啟 %d年%02d月，請填寫原因（必填）", selected.year(), selected.month()));
reasonDialog.setContentText("原因：");
var opt = reasonDialog.showAndWait();
if (opt.isEmpty() || opt.get().trim().isEmpty()) {
host.showWarn("已取消", "反結帳必須填寫原因");
return;
}

try {
closingService.reopenPeriod(selected.year(), selected.month(), host.getOperator(), opt.get().trim());
host.showInfo("反結帳成功", String.format("%d年%02d月 期間已重新開啟！\n原因：%s", selected.year(), selected.month(), opt.get().trim()));
loadPeriods();
host.refreshAudits();
} catch (Exception e) {
host.showError("反結帳失敗", e.getMessage());
}
}

@FXML
public void onYearEndClose() {
String sessionUser = SessionContext.isLoggedIn()? SessionContext.getUser(): host.getOperator();
OperatorRole sr = OperatorRole.resolve(sessionUser);
if (sr!= OperatorRole.MAKER && sr!= OperatorRole.CHECKER) {
host.showWarn("權限不足", "僅記帳員（MAKER）可建立結帳草稿，會計師（CHECKER）可審核過帳");
return;
}

TextInputDialog yearDlg = new TextInputDialog(String.valueOf(java.time.LocalDate.now().getYear()));
yearDlg.setTitle("年度結帳");
yearDlg.setHeaderText(sr == OperatorRole.MAKER
? "記帳員（MAKER）建立結帳草稿分錄"
: "會計師（CHECKER）審核並過帳結帳草稿");
yearDlg.setContentText("會計年度：");
yearDlg.showAndWait().ifPresent(yearStr -> {
try {
int year = Integer.parseInt(yearStr.trim());
if (sr == OperatorRole.MAKER) {
long draftId = yearEndClosingService.createYearEndDraft(year, sessionUser);
host.showInfo("年度結帳草稿已建立", "已成功建立 " + year + " 年度結帳草稿（傳票 ID: " + draftId + "）。\n狀態已持久化為 DRAFT。\n依內控職責分離原則，請由審核會計師（CHECKER）登入系統審核並過帳。");
} else {
long postedId = yearEndClosingService.reviewAndPostYearEnd(year, sessionUser);
host.showInfo("年度結帳完成", year + " 年度結帳傳票（ID: " + postedId + "）已審核過帳！\n全年度（1～12月）期間已全數鎖定（CLOSED）。");
}
loadPeriods();
host.refreshVouchers();
host.refreshReports();
host.refreshAudits();
} catch (Exception ex) {
host.showError("年度結帳失敗", ex.getMessage());
}
});
}

@FXML
public void onYearEndReopen() {
String sessionUser = SessionContext.isLoggedIn()? SessionContext.getUser(): host.getOperator();
if (OperatorRole.resolve(sessionUser)!= OperatorRole.CHECKER) {
host.showWarn("權限不足", "年度反結帳僅會計師可執行");
return;
}
TextInputDialog yearDlg = new TextInputDialog(String.valueOf(java.time.LocalDate.now().getYear()));
yearDlg.setTitle("年度反結帳");
yearDlg.setHeaderText("雙人反結帳控制（發起沖銷草稿 → 第二位會計師審核過帳）");
yearDlg.setContentText("會計年度：");
yearDlg.showAndWait().ifPresent(yearStr -> {
try {
int year = Integer.parseInt(yearStr.trim());
// 判斷當前是否已有待審核的反結草稿
boolean hasReopenDraft = false;
try (var conn = DbManager.get()) {
yearEndClosingService.ensureTable(conn);
try (var ps = conn.prepareStatement("SELECT status FROM year_end_closings WHERE fiscal_year=? ORDER BY closing_sequence DESC, id DESC LIMIT 1")) {
ps.setInt(1, year);
try (var rs = ps.executeQuery()) {
if (rs.next() && "REOPEN_DRAFT".equals(rs.getString("status"))) {
hasReopenDraft = true;
}
}
}
}

if (hasReopenDraft) {
Alert confirm = new Alert(Alert.AlertType.CONFIRMATION);
confirm.setTitle("審核反結傳票");
confirm.setHeaderText("已存在 " + year + " 年度待審核之紅字沖銷草稿");
confirm.setContentText("是否以目前登入之會計師（" + sessionUser + "）完成審核過帳並解鎖該年度期間？");
var res = confirm.showAndWait();
if (res.isPresent() && res.get() == ButtonType.OK) {
long revId = yearEndClosingService.confirmReopenYear(year, sessionUser);
host.showInfo("年度反結帳完成", year + " 年反結沖銷傳票（ID: " + revId + "）已過帳！\n該年度期間已重新開放（OPEN）。");
loadPeriods();
host.refreshVouchers();
host.refreshAudits();
}
return;
}

TextInputDialog reasonDlg = new TextInputDialog();
reasonDlg.setTitle("反結帳原因");
reasonDlg.setHeaderText("必填原因（將發起紅字沖銷草稿）");
reasonDlg.setContentText("原因：");
reasonDlg.showAndWait().ifPresent(reason -> {
try {
long revDraftId = yearEndClosingService.initiateReopenYear(year, sessionUser, reason.trim());
host.showInfo("年度反結草稿已建立", year + " 年紅字沖銷草稿 ID: " + revDraftId + " 已建立。\n狀態為 REOPEN_DRAFT，期間仍維持鎖定。\n依內控職責分離原則，請由第二位會計師登入審核過帳完成反結！");
loadPeriods();
host.refreshVouchers();
host.refreshAudits();
} catch (Exception ex) {
host.showError("年度反結帳失敗", ex.getMessage());
}
});
} catch (Exception ex) {
host.showError("年度反結帳失敗", ex.getMessage());
}
});
}

@FXML
public void onImportOpening() {
// 白名單：期初草稿僅 MAKER 可建立；建立後須由另一位 CHECKER 過帳才生效。
if (OperatorRole.resolve(host.getOperator())!= OperatorRole.MAKER) {
host.showWarn("權限不足", "期初餘額草稿僅記帳員可建立，須再由會計師審核過帳");
return;
}
TextInputDialog dateDlg = new TextInputDialog(java.time.LocalDate.now().withDayOfYear(1).toString());
dateDlg.setTitle("期初餘額");
dateDlg.setHeaderText("示範：借 1101 / 貸 3101");
dateDlg.setContentText("日期：");
dateDlg.showAndWait().ifPresent(date -> {
TextInputDialog amtDlg = new TextInputDialog("100000");
amtDlg.setHeaderText("金額（元）");
amtDlg.showAndWait().ifPresent(amtStr -> {
try {
long major = new java.math.BigDecimal(amtStr.trim()).movePointRight(2).longValueExact();
var lines = java.util.List.of(
new OpeningBalanceService.OpeningLine("1101", major, 0, "期初現金"),
new OpeningBalanceService.OpeningLine("3101", 0, major, "期初股本")
);
long id = openingBalanceService.importOpening(date.trim(), lines, host.getOperator());
host.showInfo("期初草稿已建立", "期初傳票草稿 ID: " + id + "（DRAFT）。\n請由會計師（審核人）審核過帳後才生效。");
host.refreshVouchers();
host.refreshReports();
host.refreshAudits();
} catch (Exception ex) {
host.showError("期初失敗", ex.getMessage());
}
});
});
}
}
