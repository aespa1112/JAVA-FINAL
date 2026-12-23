package com.ledger.controller.period;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.controller.TabHost;
import com.ledger.dao.AuditDao;
import com.ledger.dao.FiscalPeriodDao;
import com.ledger.model.FiscalPeriod;
import com.ledger.model.OperatorRole;
import com.ledger.service.ClosingService;
import com.ledger.service.DestructionExecutionService;
import com.ledger.service.OpeningBalanceService;
import com.ledger.service.ReportNoteService;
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
import javafx.scene.control.TextArea;
import javafx.scene.control.TextInputDialog;

import java.nio.file.Paths;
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
private DestructionExecutionService destructionService;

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
destructionService = new DestructionExecutionService();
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
// AF 批附註缺漏警告：只警告、不阻擋年結，警告寫入審計。
new ReportNoteService().recordMissingNoteWarning(year, sessionUser, "年結")
.ifPresent(w -> host.showWarn("附註缺漏警告", w));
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

    // ------------------------------------------------------------------
    // 保存期限屆滿實際銷毀（J 批，DestructionExecutionService 雙人批次）。
    //
    // 權限：UI 不另設角色檢查，僅傳目前登入操作人，由服務層強制
    // CHECKER、申請≠核准且執行人≠申請人（L6）；不符時服務層拋
    // BusinessException，UI 以錯誤對話框呈現。RETENTION 範圍僅附件
    // 檔案與保管索引對應關係，傳票列與分錄列保留；AQ LEDGER 批次
    // 依 BOOK 10 年閘門刪除該年度傳票／分錄（銷毀後報表不可再產，
    // 確認畫面明示警告）；執行前自動加密備份（含圖檔 bundle），
    // 執行後寫入不可變銷毀證明。系統僅一位 CHECKER 時無法完成核准，
    // 須另建第二位 CHECKER 帳號，不開後門。
    // ------------------------------------------------------------------

    /** 以可捲動文字區呈現清單並要求確認（銷毀前清單與不可逆警告）。 */
    private boolean confirmWithText(String title, String header, String body) {
        Alert alert = new Alert(Alert.AlertType.CONFIRMATION);
        alert.setTitle(title);
        alert.setHeaderText(header);
        TextArea area = new TextArea(body);
        area.setEditable(false);
        area.setWrapText(true);
        area.setPrefRowCount(16);
        area.setPrefColumnCount(90);
        alert.getDialogPane().setContent(area);
        Optional<ButtonType> res = alert.showAndWait();
        return res.isPresent() && res.get() == ButtonType.OK;
    }

    /** 批次年度標籤：SIGNATURE 批次無會計年度（fiscal_year=0）。 */
    private String batchYearLabel(DestructionExecutionService.DestructionBatch batch) {
        if (batch.isSignatureBatch()) {
            return "簽名批次（無會計年度）";
        }
        return batch.fiscalYear() + " 年度"
                + (batch.isLedgerBatch() ? "（帳冊本體）" : "");
    }

    private String formatDestructionItems(
            java.util.List<DestructionExecutionService.DestructionItem> items) {
        StringBuilder sb = new StringBuilder();
        for (var item : items) {
            if ("ATTACHMENT".equals(item.itemType())) {
                sb.append(String.format("[附件] #%d 傳票 %s（%s）檔案 %s%n    SHA-256: %s 狀態: %s%n",
                        item.attachmentId(), item.voucherId(), item.voucherDate(),
                        item.fileName(), item.sha256Hex(), item.status()));
            } else if ("VOUCHER".equals(item.itemType())) {
                sb.append(String.format("[傳票] %s 編號 %s 日期 %s%n    快照 SHA-256: %s 狀態: %s%n",
                        item.itemKey(), item.fileName(), item.voucherDate(),
                        item.sha256Hex(), item.status()));
            } else if ("SIGNATURE".equals(item.itemType())) {
                sb.append(String.format("[簽名] #%d %s v%d 檔案 %s%n    SHA-256: %s 狀態: %s%n",
                        item.signatureId(), item.signatureUsername(),
                        item.signatureVersion(), item.fileName(),
                        item.sha256Hex(), item.status()));
            } else {
                sb.append(String.format("[保管] #%d 編號 %s 傳票 %s 附件 %s 狀態: %s%n",
                        item.custodyId(), item.custodyNo(), item.voucherId(),
                        item.attachmentId(), item.status()));
            }
            if (item.errorMessage() != null) {
                sb.append("    備註: ").append(item.errorMessage()).append('\n');
            }
        }
        return sb.toString();
    }

    /** 詢問銷毀批次編號（預填第一筆符合狀態者；無符合批次時提示並回傳 empty）。 */
    private Optional<String> askDestructionBatchId(String title, String... statuses) {
        var batches = destructionService.listBatches().stream()
                .filter(b -> java.util.Arrays.asList(statuses).contains(b.status()))
                .toList();
        if (batches.isEmpty()) {
            host.showInfo(title, "目前無符合狀態（" + String.join("／", statuses) + "）的銷毀批次。");
            return Optional.empty();
        }
        StringBuilder sb = new StringBuilder();
        for (var b : batches) {
            sb.append(String.format("%s %s 狀態 %s 申請人 %s%n",
                    b.id(), batchYearLabel(b), b.status(), b.requestedBy()));
        }
        TextInputDialog dlg = new TextInputDialog(batches.get(0).id());
        dlg.setTitle(title);
        dlg.setHeaderText(sb.toString());
        dlg.setContentText("批次編號：");
        Optional<String> input = dlg.showAndWait();
        if (input.isEmpty() || input.get().trim().isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(input.get().trim());
    }

    /** 申請銷毀：預覽清單＋不可逆警告確認後，填理由建立 REQUESTED 批次。 */
    @FXML
    public void onRequestDestruction() {
        askFiscalYear("申請銷毀", "保存期限屆滿銷毀申請（僅會計師 CHECKER；核准須為另一位 CHECKER）")
                .ifPresent(year -> {
                    try {
                        var preview = destructionService.previewDestructionScope(
                                year, currentOperator());
                        String body = "將銷毀以下 " + preview.size() + " 項（附件檔案覆寫後刪除、"
                                + "保管索引標記已銷毀；傳票列與分錄列保留不動）：\n\n"
                                + formatDestructionItems(preview)
                                + "\n注意：銷毀不可逆。申請後須由另一位 CHECKER 核准，"
                                + "執行前系統將自動加密備份並寫入銷毀證明。\n"
                                + "外部未了結事項（訴訟、稅務查核等）請先人工確認不存在。";
                        if (!confirmWithText("申請銷毀", year + " 年度銷毀清單確認", body)) {
                            host.showWarn("已取消", "未提出銷毀申請");
                            return;
                        }
                        TextInputDialog reasonDlg = new TextInputDialog();
                        reasonDlg.setTitle("申請銷毀");
                        reasonDlg.setHeaderText("銷毀原因（必填，將寫入審計與銷毀證明）");
                        reasonDlg.setContentText("原因：");
                        reasonDlg.showAndWait().ifPresent(reason -> {
                            if (reason.trim().isEmpty()) {
                                host.showWarn("已取消", "銷毀申請必須填寫原因");
                                return;
                            }
                            try {
                                var batch = destructionService.requestDestruction(
                                        year, reason.trim(), currentOperator());
                                host.showInfo("申請已建立",
                                        String.format("銷毀批次 %s 已建立（狀態 %s，申請人 %s）。%n"
                                                        + "請由另一位 CHECKER 核准後再執行。",
                                                batch.id(), batch.status(), batch.requestedBy()));
                                host.refreshAudits();
                            } catch (Exception e) {
                                host.showError("申請失敗", e.getMessage());
                            }
                        });
                    } catch (Exception e) {
                        host.showError("申請失敗", e.getMessage());
                    }
                });
    }

    /**
     * 申請帳冊銷毀（AQ）：預覽該年度傳票清單＋報表不可再產警告
     * 確認後，填理由建立 LEDGER 批次。BOOK 10 年閘門、前置條件
     * （附件先銷毀、保管非 ACTIVE）與雙人規則由服務層強制；核准／
     * 執行／取消與其他批次共用按鈕。
     */
    @FXML
    public void onRequestLedgerDestruction() {
        askFiscalYear("申請帳冊銷毀",
                "帳冊本體銷毀申請（帳簿保存 10 年；僅 CHECKER，核准須為另一位 CHECKER）")
                .ifPresent(year -> {
                    try {
                        var preview = destructionService.previewLedgerDestructionScope(
                                year, currentOperator());
                        String body = "將銷毀 " + year + " 年度帳冊本體共 " + preview.size()
                                + " 張傳票及其分錄（刪除傳票／分錄列）：\n\n"
                                + formatDestructionItems(preview)
                                + "\n警告：銷毀不可逆。銷毀後該年度試算表／財務報表／"
                                + "總分類帳不可再產，附註勾稽與稅務匯出（401／扣繳／"
                                + "營所稅）該年度資料不可再組裝，比較期報表上期欄位為空；"
                                + "僅保留銷毀證明、審計鏈與銷毀前備份保存期間（90 天政策）"
                                + "內的回復窗口，不假裝可回復。\n"
                                + "申請後須由另一位 CHECKER 核准，執行人不得為申請人；"
                                + "執行前系統將自動加密備份（含附件／簽名圖檔）並寫入"
                                + "不可變銷毀證明。\n"
                                + "外部未了結事項（訴訟、稅務查核等）請先人工確認不存在。";
                        if (!confirmWithText("申請帳冊銷毀", year + " 年度帳冊銷毀清單確認", body)) {
                            host.showWarn("已取消", "未提出帳冊銷毀申請");
                            return;
                        }
                        TextInputDialog reasonDlg = new TextInputDialog();
                        reasonDlg.setTitle("申請帳冊銷毀");
                        reasonDlg.setHeaderText("銷毀原因（必填，將寫入審計與銷毀證明）");
                        reasonDlg.setContentText("原因：");
                        reasonDlg.showAndWait().ifPresent(reason -> {
                            if (reason.trim().isEmpty()) {
                                host.showWarn("已取消", "帳冊銷毀申請必須填寫原因");
                                return;
                            }
                            try {
                                var batch = destructionService.requestLedgerDestruction(
                                        year, reason.trim(), currentOperator());
                                host.showInfo("申請已建立",
                                        String.format("帳冊銷毀批次 %s 已建立（狀態 %s，申請人 %s）。%n"
                                                        + "請由另一位 CHECKER 核准後再執行。",
                                                batch.id(), batch.status(), batch.requestedBy()));
                                host.refreshAudits();
                            } catch (Exception e) {
                                host.showError("申請失敗", e.getMessage());
                            }
                        });
                    } catch (Exception e) {
                        host.showError("申請失敗", e.getMessage());
                    }
                });
    }

    /**
     * 申請簽名銷毀（L5）：預覽全部未銷毀簽名版本與引用狀況，輸入欲
     * 銷毀版本編號（逗號分隔）後確認建立 SIGNATURE 批次。被傳票引用
     * 者不可銷毀；現行版本銷毀後該使用者視為未設定簽名，確認畫面
     * 明示警告。核准／執行／取消與年度批次共用按鈕（執行人不得為
     * 申請人）。
     */
    @FXML
    public void onRequestSignatureDestruction() {
        try {
            var candidates = destructionService.previewSignatureDestructionScope(
                    currentOperator());
            if (candidates.isEmpty()) {
                host.showInfo("申請簽名銷毀", "目前無未銷毀的簽名版本。");
                return;
            }
            StringBuilder sb = new StringBuilder();
            sb.append("簽名保存／銷毀政策：被任一傳票快照引用（制單／審核，含草稿）")
                    .append("的版本不得銷毀，保留至引用傳票依保存規則處理（帳冊銷毀刪除引用傳票後始可申請）；")
                    .append("未被引用者可經雙人批次銷毀（不受憑證保存年限閘門約束，")
                    .append("雙人核准／執行前備份／銷毀證明不減）。使用者離職／停用")
                    .append("不自動刪除簽名。\n\n");
            for (var c : candidates) {
                sb.append(String.format("#%d %s v%d%s 上傳 %s 引用傳票：已過帳／作廢 %d 張、草稿 %d 張%s%s%n",
                        c.signatureId(), c.username(), c.version(),
                        c.currentVersion() ? "（現行版本）" : "", c.uploadedAt(),
                        c.postedReferenceCount(), c.draftReferenceCount(),
                        c.inOpenBatch() ? "（已在未結批次）" : "",
                        c.eligible() ? "（可申請銷毀）" : "（不可銷毀）"));
            }
            TextInputDialog idsDlg = new TextInputDialog();
            idsDlg.setTitle("申請簽名銷毀");
            idsDlg.setHeaderText(sb.toString());
            idsDlg.setContentText("欲銷毀簽名版本編號（逗號分隔，如 3,5）：");
            var idsInput = idsDlg.showAndWait();
            if (idsInput.isEmpty() || idsInput.get().trim().isEmpty()) {
                host.showWarn("已取消", "未提出簽名銷毀申請");
                return;
            }
            java.util.List<Long> ids = new java.util.ArrayList<>();
            for (String part : idsInput.get().split("[,，\s]+")) {
                if (!part.isBlank()) {
                    ids.add(Long.parseLong(part.trim()));
                }
            }
            boolean includesCurrent = candidates.stream()
                    .anyMatch(c -> ids.contains(c.signatureId()) && c.currentVersion());
            String body = "將申請銷毀簽名版本 " + ids + "（圖檔覆寫刪除、版本列標記已銷毀，"
                    + "不可逆）。\n"
                    + (includesCurrent
                            ? "警告：清單含現行版本，銷毀後該使用者視為未設定簽名"
                                    + "（不回退舊版），之後制單／過帳快照將明示未設定，"
                                    + "須重新上傳才有簽名。\n"
                            : "")
                    + "申請後須由另一位 CHECKER 核准，執行人不得為申請人；"
                    + "執行前系統將自動加密備份並寫入銷毀證明。";
            if (!confirmWithText("申請簽名銷毀", "確認申請銷毀所選簽名版本", body)) {
                host.showWarn("已取消", "未提出簽名銷毀申請");
                return;
            }
            TextInputDialog reasonDlg = new TextInputDialog();
            reasonDlg.setTitle("申請簽名銷毀");
            reasonDlg.setHeaderText("銷毀原因（必填，將寫入審計與銷毀證明）");
            reasonDlg.setContentText("原因：");
            reasonDlg.showAndWait().ifPresent(reason -> {
                if (reason.trim().isEmpty()) {
                    host.showWarn("已取消", "簽名銷毀申請必須填寫原因");
                    return;
                }
                try {
                    var batch = destructionService.requestSignatureDestruction(
                            ids, reason.trim(), currentOperator());
                    host.showInfo("申請已建立",
                            String.format("簽名銷毀批次 %s 已建立（狀態 %s，申請人 %s）。%n"
                                            + "請由另一位 CHECKER 核准後，由核准人或其他 CHECKER 執行。",
                                    batch.id(), batch.status(), batch.requestedBy()));
                    host.refreshAudits();
                } catch (Exception e) {
                    host.showError("申請失敗", e.getMessage());
                }
            });
        } catch (NumberFormatException e) {
            host.showError("輸入錯誤", "簽名版本編號須為數字，以逗號分隔");
        } catch (Exception e) {
            host.showError("申請失敗", e.getMessage());
        }
    }

    /** 核准銷毀：呈現批次清單確認後核准（申請≠核准，服務層強制）。 */
    @FXML
    public void onApproveDestruction() {
        try {
            askDestructionBatchId("核准銷毀", DestructionExecutionService.STATUS_REQUESTED)
                    .ifPresent(batchId -> {
                        try {
                            var batch = destructionService.getBatch(batchId);
                            String body = String.format(
                                    "批次 %s %s 申請人 %s 申請時間 %s%n原因：%s%n%n",
                                    batch.id(), batchYearLabel(batch), batch.requestedBy(),
                                    batch.requestedAt(), batch.reason())
                                    + formatDestructionItems(destructionService.listItems(batchId))
                                    + "\n核准後即可由核准人或其他 CHECKER 執行銷毀（不可逆；"
                                    + "執行人不得為申請人）。申請人不得核准自己的申請。"
                                    + (batch.isSignatureBatch()
                                            ? "\n簽名批次：被傳票引用之版本不得銷毀（核准時重驗）；"
                                                    + "含現行版本時，銷毀後該使用者視為未設定簽名。"
                                            : batch.isLedgerBatch()
                                                    ? "\n帳冊批次（BOOK 10 年）：執行後該年度傳票／"
                                                            + "分錄將刪除、報表不可再產，僅保留證明、"
                                                            + "審計鏈與銷毀前備份窗口。"
                                                    : "");
                            if (!confirmWithText("核准銷毀", "確認核准此銷毀批次", body)) {
                                host.showWarn("已取消", "未核准銷毀批次");
                                return;
                            }
                            var approved = destructionService.approveDestruction(
                                    batchId, currentOperator());
                            host.showInfo("核准完成",
                                    String.format("銷毀批次 %s 已核准（核准人 %s），可執行銷毀。",
                                            approved.id(), approved.approvedBy()));
                            host.refreshAudits();
                        } catch (Exception e) {
                            host.showError("核准失敗", e.getMessage());
                        }
                    });
        } catch (Exception e) {
            host.showError("核准失敗", e.getMessage());
        }
    }

    /** 執行銷毀：清單＋不可逆警告確認後執行（執行前自動加密備份）。 */
    @FXML
    public void onExecuteDestruction() {
        try {
            askDestructionBatchId("執行銷毀",
                    DestructionExecutionService.STATUS_APPROVED,
                    DestructionExecutionService.STATUS_PARTIALLY_EXECUTED)
                    .ifPresent(batchId -> {
                        try {
                            var batch = destructionService.getBatch(batchId);
                            String body = String.format(
                                    "批次 %s %s 申請人 %s 核准人 %s 狀態 %s%n%n",
                                    batch.id(), batchYearLabel(batch), batch.requestedBy(),
                                    batch.approvedBy(), batch.status())
                                    + formatDestructionItems(destructionService.listItems(batchId))
                                    + (batch.isSignatureBatch()
                                            ? "\n警告：執行後簽名圖檔將覆寫刪除、版本列標記已銷毀，"
                                                    + "不可逆。含現行版本時，銷毀後該使用者視為未設定"
                                                    + "簽名（不回退舊版）。被傳票引用之版本執行時重驗、"
                                                    + "引用出現即拒絕。"
                                            : batch.isLedgerBatch()
                                                    ? "\n警告：執行後該年度傳票／分錄將刪除（單一交易，"
                                                            + "不可逆），試算表／財務報表／總分類帳不可再產，"
                                                            + "附註勾稽與稅務匯出該年度資料不可再組裝，比較期"
                                                            + "上期欄位為空；僅保留銷毀證明、審計鏈與銷毀前"
                                                            + "備份保存期間內回復窗口。"
                                                    : "\n警告：執行後附件檔案將覆寫刪除、保管索引標記已銷毀，"
                                                            + "不可逆。")
                                    + "執行人不得為申請人（須由核准人或其他 CHECKER 執行，"
                                    + "服務層強制）。執行前系統將自動加密備份，備份失敗即中止銷毀。"
                                    + "附件／保管／簽名部分失敗時將如實呈現，可修復後重跑未銷毀項；帳冊銷毀為單一交易，失敗整筆回滾。";
                            if (!confirmWithText("執行銷毀", "確認執行銷毀（不可逆）", body)) {
                                host.showWarn("已取消", "未執行銷毀");
                                return;
                            }
                            var result = destructionService.executeDestruction(batchId,
                                    currentOperator(),
                                    Paths.get(DbManager.getCurrentDbPath()),
                                    Paths.get("backup"));
                            StringBuilder sb = new StringBuilder(String.format(
                                    "批次 %s 結果：%s%n本次銷毀 %d 項，失敗 %d 項，累計已銷毀 %d 項%n"
                                            + "執行前備份：%s%n銷毀證明編號：%s%n%n",
                                    result.batchId(), result.status(), result.destroyedThisRun(),
                                    result.failedCount(), result.totalDestroyed(),
                                    result.backupPath(), result.certificateId()));
                            sb.append(formatDestructionItems(result.items()));
                            host.showInfo("銷毀執行結果", sb.toString());
                            host.refreshAudits();
                        } catch (Exception e) {
                            host.showError("執行失敗", e.getMessage());
                        }
                    });
        } catch (Exception e) {
            host.showError("執行失敗", e.getMessage());
        }
    }

    /** 取消未完成銷毀批次（申請人或核准人，理由必填）。 */
    @FXML
    public void onCancelDestruction() {
        try {
            askDestructionBatchId("取消銷毀批次",
                    DestructionExecutionService.STATUS_REQUESTED,
                    DestructionExecutionService.STATUS_APPROVED,
                    DestructionExecutionService.STATUS_PARTIALLY_EXECUTED)
                    .ifPresent(batchId -> {
                        TextInputDialog reasonDlg = new TextInputDialog();
                        reasonDlg.setTitle("取消銷毀批次");
                        reasonDlg.setHeaderText("取消原因（必填）");
                        reasonDlg.setContentText("原因：");
                        reasonDlg.showAndWait().ifPresent(reason -> {
                            if (reason.trim().isEmpty()) {
                                host.showWarn("已取消", "取消銷毀批次必須填寫原因");
                                return;
                            }
                            try {
                                var cancelled = destructionService.cancelDestruction(
                                        batchId, reason.trim(), currentOperator());
                                host.showInfo("已取消",
                                        "銷毀批次 " + cancelled.id() + " 已取消，未銷毀項目已釋放。");
                                host.refreshAudits();
                            } catch (Exception e) {
                                host.showError("取消失敗", e.getMessage());
                            }
                        });
                    });
        } catch (Exception e) {
            host.showError("取消失敗", e.getMessage());
        }
    }

    /**
     * 提前刪除銷毀前備份（O 批）：呈現保存中標記清單，輸入批次編號
     * 與理由（必填）並確認後刪除。UI 僅傳目前操作者，CHECKER 與
     * 理由由服務層強制；刪除含 sidecar 與異地副本、寫審計，銷毀
     * 證明不變。備份只含資料庫，不含附件／簽名圖檔本身。
     */
    @FXML
    public void onDeletePreDestructionBackupEarly() {
        try {
            var active = destructionService.listPreDestructionBackups(currentOperator())
                    .stream()
                    .filter(i -> com.ledger.service.BackupService.PRE_DESTRUCTION_ACTIVE.equals(i.status()))
                    .toList();
            if (active.isEmpty()) {
                host.showInfo("提前刪除銷毀前備份", "目前無保存中的銷毀前備份。");
                return;
            }
            StringBuilder sb = new StringBuilder();
            sb.append("銷毀前備份豁免排程份數修剪；已執行者自銷毀執行、未實際")
                    .append("執行者（中止／取消）自備份時間起算滿 90 天，且起算點後")
                    .append("已有一份經解密抽驗通過的成功加密備份時自動清理。")
                    .append("到期前提前刪除僅 CHECKER、")
                    .append("須填理由並寫審計；刪除含 sidecar 與異地副本，")
                    .append("銷毀證明不變。備份只含資料庫，不含附件／簽名圖檔本身。\n\n");
            for (var info : active) {
                sb.append(String.format("批次 %s 備份時間 %s 執行時間 %s 清理依據 %s%n    備份：%s%n",
                        info.batchId(),
                        info.backupAt() == null ? "（無紀錄）" : info.backupAt(),
                        info.executedAt() == null ? "（未實際執行）" : info.executedAt(),
                        info.cleanupBasis() == null ? "（待判定）" : info.cleanupBasis(),
                        info.backupPath()));
            }
            TextInputDialog batchDlg = new TextInputDialog(active.get(0).batchId());
            batchDlg.setTitle("提前刪除銷毀前備份");
            batchDlg.setHeaderText(sb.toString());
            batchDlg.setContentText("批次編號：");
            var batchInput = batchDlg.showAndWait();
            if (batchInput.isEmpty() || batchInput.get().trim().isEmpty()) {
                host.showWarn("已取消", "未提前刪除銷毀前備份");
                return;
            }
            String batchId = batchInput.get().trim();
            TextInputDialog reasonDlg = new TextInputDialog();
            reasonDlg.setTitle("提前刪除銷毀前備份");
            reasonDlg.setHeaderText("提前刪除理由（必填，將寫入審計）");
            reasonDlg.setContentText("理由：");
            var reasonInput = reasonDlg.showAndWait();
            if (reasonInput.isEmpty() || reasonInput.get().trim().isEmpty()) {
                host.showWarn("已取消", "提前刪除銷毀前備份必須填寫理由");
                return;
            }
            String body = "將提前刪除批次 " + batchId + " 全部保存中的銷毀前備份"
                    + "（含 sidecar 與異地副本，覆寫後刪除，不可逆）。\n"
                    + "理由：" + reasonInput.get().trim() + "\n"
                    + "銷毀證明不變，刪除事實記於標記紀錄與審計。";
            if (!confirmWithText("提前刪除銷毀前備份", "確認提前刪除（不可逆）", body)) {
                host.showWarn("已取消", "未提前刪除銷毀前備份");
                return;
            }
            int deleted = destructionService.deletePreDestructionBackupsEarly(
                    batchId, reasonInput.get().trim(), currentOperator());
            host.showInfo("提前刪除完成",
                    "已刪除批次 " + batchId + " 銷毀前備份 " + deleted + " 份（含 sidecar 與異地副本）。");
            host.refreshAudits();
        } catch (Exception e) {
            host.showError("提前刪除失敗", e.getMessage());
        }
    }

    /** 查看銷毀批次與銷毀證明清單。 */
    @FXML
    public void onListDestructionBatches() {
        try {
            var batches = destructionService.listBatches();
            if (batches.isEmpty()) {
                host.showInfo("銷毀批次／證明", "尚無銷毀批次。");
                return;
            }
            StringBuilder sb = new StringBuilder();
            for (var b : batches) {
                sb.append(String.format("%s %s 狀態 %s 申請 %s／核准 %s／執行 %s%n"
                                + "    備份：%s%n",
                        b.id(), batchYearLabel(b), b.status(), b.requestedBy(),
                        b.approvedBy(), b.executedBy(), b.backupPath()));
                for (var cert : destructionService.listCertificates(b.id())) {
                    sb.append(String.format("    證明 #%d %s 執行 %s（%s）銷毀 %d 項／失敗 %d 項 備份 SHA-256 %s%n",
                            cert.id(), cert.resultStatus(), cert.executedBy(),
                            cert.executedAt(), cert.destroyedCount(), cert.failedCount(),
                            cert.backupSha256()));
                }
            }
            host.showInfo("銷毀批次／證明", sb.toString());
        } catch (Exception e) {
            host.showError("查詢失敗", e.getMessage());
        }
    }
}
