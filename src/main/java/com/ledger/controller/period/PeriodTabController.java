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
import com.ledger.service.RetentionPolicyService;
import com.ledger.service.YearEndClosingService;
import javafx.beans.property.SimpleStringProperty;
import javafx.collections.FXCollections;
import javafx.fxml.FXML;
import javafx.scene.control.Alert;
import javafx.scene.control.ButtonType;
import javafx.scene.control.DatePicker;
import javafx.scene.control.Dialog;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.TextInputDialog;

import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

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
private RetentionPolicyService retentionService;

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
retentionService = new RetentionPolicyService();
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

/**
* 例外核准理由輸入（P1-04 登帳期限）：比照傳票分頁過帳流程，
* 理由將寫入審計紀錄；取消或空白時回傳 empty。
*/
private Optional<String> promptExceptionReason(String headerMessage) {
TextInputDialog reasonDialog = new TextInputDialog();
reasonDialog.setTitle("例外核准");
reasonDialog.setHeaderText(headerMessage);
reasonDialog.setContentText("例外理由（將寫入審計紀錄）:");
Optional<String> input = reasonDialog.showAndWait();
if (input.isEmpty() || input.get().isBlank()) {
return Optional.empty();
}
return Optional.of(input.get().trim());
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
try {
long postedId = yearEndClosingService.reviewAndPostYearEnd(year, sessionUser);
host.showInfo("年度結帳完成", year + " 年度結帳傳票（ID: " + postedId + "）已審核過帳！\n全年度（1～12月）期間已全數鎖定（CLOSED）。");
} catch (Exception ex) {
// 結帳傳票逾兩個月登帳期限：提示 CHECKER 輸入例外理由後以例外核准重試一次（P1-04）。
if (ex.getMessage() == null || !ex.getMessage().contains("例外理由")) throw ex;
Optional<String> reason = promptExceptionReason(ex.getMessage());
if (reason.isEmpty()) { host.showWarn("提示", "未填寫例外理由，年度結帳已取消。"); return; }
long postedId = yearEndClosingService.reviewAndPostYearEnd(year, sessionUser, reason.get());
host.showInfo("年度結帳完成（例外核准）", year + " 年度結帳傳票（ID: " + postedId + "）已審核過帳！\n全年度（1～12月）期間已全數鎖定（CLOSED）。\n例外理由已寫入審計紀錄。");
}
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
try {
long revId = yearEndClosingService.confirmReopenYear(year, sessionUser);
host.showInfo("年度反結帳完成", year + " 年反結沖銷傳票（ID: " + revId + "）已過帳！\n該年度期間已重新開放（OPEN）。");
} catch (Exception ex) {
// 沖銷傳票逾兩個月登帳期限：提示 CHECKER 輸入例外理由後以例外核准重試一次（P1-04）。
if (ex.getMessage() == null || !ex.getMessage().contains("例外理由")) throw ex;
Optional<String> reason = promptExceptionReason(ex.getMessage());
if (reason.isEmpty()) { host.showWarn("提示", "未填寫例外理由，年度反結帳已取消。"); return; }
long revId = yearEndClosingService.confirmReopenYear(year, sessionUser, reason.get());
host.showInfo("年度反結帳完成（例外核准）", year + " 年反結沖銷傳票（ID: " + revId + "）已過帳！\n該年度期間已重新開放（OPEN）。\n例外理由已寫入審計紀錄。");
}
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

    // ------------------------------------------------------------------
    // 年度決算程序完成日（RetentionPolicyService.record/correct，寫入
    // retention_closing；更正歷程留存於 annual_closing_completion_history）。
    //
    // 權限：UI 不另設角色檢查，直接把目前登入操作人傳給服務層，由服務層
    // 以 SessionContext.resolveOperator + OperatorRole 強制 CHECKER；
    // 非 CHECKER 時服務層拋 BusinessException，UI 以錯誤對話框呈現，
    // 避免 UI 自訂檢查與服務層規則漂移。
    // ------------------------------------------------------------------

    /** 目前登入操作人（與 onYearEndClose 相同取法：登入者優先，否則取殼層操作人）。 */
    private String currentOperator() {
        return SessionContext.isLoggedIn() ? SessionContext.getUser() : host.getOperator();
    }

    /** 以對話框詢問會計年度；取消或非數字時回傳 empty。 */
    private Optional<Integer> askFiscalYear(String title, String header) {
        TextInputDialog yearDlg = new TextInputDialog(String.valueOf(LocalDate.now().getYear()));
        yearDlg.setTitle(title);
        yearDlg.setHeaderText(header);
        yearDlg.setContentText("會計年度：");
        Optional<String> input = yearDlg.showAndWait();
        if (input.isEmpty() || input.get().trim().isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(Integer.parseInt(input.get().trim()));
        } catch (NumberFormatException e) {
            host.showError("輸入錯誤", "會計年度須為數字，例如 2026");
            return Optional.empty();
        }
    }

    /** 以 DatePicker 對話框詢問日期；取消或未選時回傳 empty。 */
    private Optional<LocalDate> askDate(String title, String header, LocalDate defaultDate) {
        Dialog<LocalDate> dlg = new Dialog<>();
        dlg.setTitle(title);
        dlg.setHeaderText(header);
        dlg.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        DatePicker picker = new DatePicker(defaultDate);
        dlg.getDialogPane().setContent(picker);
        dlg.setResultConverter(b -> b == ButtonType.OK ? picker.getValue() : null);
        return dlg.showAndWait();
    }

    /** 查詢某年度已登錄的決算程序完成日（未登錄者提示預設起算日，並區分已登記／未登錄）。 */
    @FXML
    public void onQueryClosingCompletion() {
        askFiscalYear("查詢決算完成日", "查詢某會計年度已登錄的決算程序辦理終了日").ifPresent(year -> {
            try {
                LocalDate recorded = retentionService.getAnnualClosingCompletionDate(year);
                if (recorded != null) {
                    host.showInfo("決算完成日",
                            String.format("%d 年度決算程序辦理終了日：%s\n（已登記實際完成日，保存年限自該日起算）", year, recorded));
                } else {
                    host.showInfo("決算完成日",
                            String.format("%d 年度尚未登錄決算完成日（未登錄，顯示預設值）。\n未登錄時保存起算預設為次年 6 月 30 日（%d-06-30），僅供顯示參考。\n"
                                            + "注意：未登錄實際決算完成日的年度，銷毀核准一律拒絕；請先登記實際決算完成日後再申請銷毀。",
                                    year, year + 1));
                }
            } catch (Exception e) {
                host.showError("查詢失敗", e.getMessage());
            }
        });
    }

    /** 登記某年度的決算程序完成日（CHECKER-only，由服務層強制）。 */
    @FXML
    public void onRecordClosingCompletion() {
        askFiscalYear("登記決算完成日", "登記年度決算程序辦理終了日（僅會計師 CHECKER）").ifPresent(year -> {
            askDate("登記決算完成日", year + " 年度決算程序辦理終了日（不得早於 " + year + "-12-31）",
                    LocalDate.of(year + 1, 6, 30)).ifPresent(date -> {
                try {
                    retentionService.recordAnnualClosingCompletion(year, date, currentOperator());
                    host.showInfo("登記完成",
                            String.format("%d 年度決算程序辦理終了日已登錄：%s\n保存年限自該日起算。", year, date));
                    host.refreshAudits();
                } catch (Exception e) {
                    host.showError("登記失敗", e.getMessage());
                }
            });
        });
    }

    /** 更正已登錄的決算完成日（僅能往後、須附理由；CHECKER-only，由服務層強制）。 */
    @FXML
    public void onCorrectClosingCompletion() {
        askFiscalYear("更正決算完成日", "更正已登錄的決算完成日（僅會計師 CHECKER，僅能往後延、須附理由）").ifPresent(year -> {
            askDate("更正決算完成日", year + " 年度更正後決算程序辦理終了日（不得早於原登錄日）",
                    LocalDate.of(year + 1, 6, 30)).ifPresent(newDate -> {
                TextInputDialog reasonDlg = new TextInputDialog();
                reasonDlg.setTitle("更正決算完成日");
                reasonDlg.setHeaderText("更正原因（必填，將留存於更正歷程）");
                reasonDlg.setContentText("原因：");
                reasonDlg.showAndWait().ifPresent(reason -> {
                    if (reason.trim().isEmpty()) {
                        host.showWarn("已取消", "更正決算完成日必須填寫原因");
                        return;
                    }
                    try {
                        var corrected = retentionService.correctAnnualClosingCompletion(
                                year, newDate, reason.trim(), currentOperator());
                        host.showInfo("更正完成",
                                String.format("%d 年度決算完成日已更正：%s → %s\n原因：%s\n（歷程已留存）",
                                        year, corrected.oldCompletionDate(), corrected.newCompletionDate(),
                                        corrected.reason()));
                        host.refreshAudits();
                    } catch (Exception e) {
                        host.showError("更正失敗", e.getMessage());
                    }
                });
            });
        });
    }

    /** 查看某年度決算完成日的更正歷程。 */
    @FXML
    public void onListClosingCorrections() {
        askFiscalYear("決算完成日更正歷程", "查看某會計年度決算完成日的更正歷程").ifPresent(year -> {
            try {
                var history = retentionService.listClosingCorrections(year);
                if (history.isEmpty()) {
                    host.showInfo("更正歷程", year + " 年度無決算完成日更正紀錄。");
                    return;
                }
                StringBuilder sb = new StringBuilder();
                for (var c : history) {
                    sb.append(String.format("#%d　%s → %s\n　原因：%s\n　更正人：%s　時間：%s\n",
                            c.id(), c.oldCompletionDate(), c.newCompletionDate(),
                            c.reason(), c.correctedBy(), c.correctedAt()));
                }
                host.showInfo("更正歷程", year + " 年度決算完成日更正歷程（共 " + history.size() + " 筆）：\n\n" + sb);
            } catch (Exception e) {
                host.showError("查詢失敗", e.getMessage());
            }
        });
    }
}
