package com.ledger.controller;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.controller.account.AccountTabController;
import com.ledger.controller.audit.AuditTabController;
import com.ledger.controller.period.PeriodTabController;
import com.ledger.controller.report.ReportTabController;
import com.ledger.controller.system.BackupController;
import com.ledger.controller.system.SystemTabController;
import com.ledger.controller.voucher.VoucherTabController;
import com.ledger.model.Account;
import javafx.collections.FXCollections;
import javafx.fxml.FXML;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;

/**
 * 主畫面殼層：只負責工具列（帳套／操作員切換、備份／還原、登出）、
 * 狀態列，以及把各分頁控制器接起來（TabHost）。
 * 各分頁的欄位與行為分別在 controller/voucher、account、period、
 * report、audit 子套件；備份邏輯在 controller/system/BackupController。
 */
public class MainController implements TabHost {

    @FXML private ComboBox<String> clientCombo;
    @FXML private ComboBox<String> operatorCombo;
    @FXML private Label dbPathLabel;
    @FXML private Label statusLabel;

    @FXML private VoucherTabController voucherTabController;
    @FXML private VoucherTabController searchTabController;
    @FXML private AccountTabController accountTabController;
    @FXML private PeriodTabController periodTabController;
    @FXML private ReportTabController reportTabController;
    @FXML private AuditTabController auditTabController;
    @FXML private SystemTabController systemTabController;

    private BackupController backupController;

    // Batch AS（健檢 P2）：排程備份定時器為成員欄位，登出／切換帳套時停止，
    // 避免殘留定時器強參照舊 controller 並在背景重複觸發
    private javafx.animation.Timeline scheduleTimer;

    @FXML
    public void initialize() {
        backupController = new BackupController(this);
        initClientAndOperator();

        // 子控制器已由 fx:include 先行載入並完成各自的 initialize()，
        // 這裡再把 host 接上，讓跨分頁刷新得以運作。
        voucherTabController.setHost(this);
        searchTabController.setHost(this);
        accountTabController.setHost(this);
        periodTabController.setHost(this);
        reportTabController.setHost(this);
        auditTabController.setHost(this);

        loadAllData();

        // F1：啟動時檢查排程備份，運行中每 30 分鐘再檢查；僅 CHECKER
        // 登入時實際備份（service 層把關，不繞過 session 規則）。
        checkScheduledBackupAndNotify();
        scheduleTimer = new javafx.animation.Timeline(
                new javafx.animation.KeyFrame(javafx.util.Duration.minutes(30),
                        e -> checkScheduledBackupAndNotify()));
        scheduleTimer.setCycleCount(javafx.animation.Animation.INDEFINITE);
        scheduleTimer.play();
    }

    /** 排程備份檢查＋失敗提示（F2：失敗下次登入提示，不做外部通知）。 */
    private void checkScheduledBackupAndNotify() {
        try {
            String operator = getSelectedOperator();
            String pendingFailure = backupController.pendingScheduleFailure();
            if (pendingFailure != null
                    && com.ledger.model.OperatorRole.resolve(operator)
                            == com.ledger.model.OperatorRole.CHECKER) {
                showWarn("排程備份失敗", "上次排程備份失敗：" + pendingFailure
                        + "\n請檢查備份目錄與金鑰後手動備份確認。");
                backupController.acknowledgeScheduleFailure(operator);
            }
            var result = backupController.checkScheduledBackup(operator);
            if (result.status() == com.ledger.service.BackupService.ScheduledBackupStatus.SUCCESS) {
                statusLabel.setText("排程備份完成: " + result.backupFile().getFileName());
                refreshAudits();
            } else if (result.status() == com.ledger.service.BackupService.ScheduledBackupStatus.FAILED) {
                showWarn("排程備份失敗", result.message());
                refreshAudits();
            }
        } catch (Exception e) {
            // 排程檢查失敗不阻擋主畫面；失敗已由 service 記錄供下次提示。
            statusLabel.setText("排程備份檢查失敗: " + e.getMessage());
        }
    }

    private void initClientAndOperator() {
        // 客戶帳套已在登入後選擇畫面決定，這裡顯示目前帳套並允許切換
        String currentClient = SessionContext.getClientPath();
        if (currentClient == null || currentClient.isBlank()) {
            currentClient = "data/client_A.db";
        }
        clientCombo.setItems(FXCollections.observableArrayList(
                "data/client_A.db",
                "data/client_B.db",
                "data/client_C.db"
        ));
        if (!clientCombo.getItems().contains(currentClient)) {
            clientCombo.getItems().add(currentClient);
        }
        clientCombo.setValue(currentClient);
        clientCombo.valueProperty().addListener((obs, oldVal, newVal) -> {
            if (newVal != null && !newVal.equals(oldVal)) {
                switchClient(newVal);
            }
        });

        // 操作員強制綁定登入 Session，禁止 UI 切換身分（修復職責分離破口）
        String loginDisplay = SessionContext.getUserDisplay();
        String user = SessionContext.getUser();
        String lockedLabel;
        if (loginDisplay != null && !loginDisplay.isBlank()) {
            lockedLabel = loginDisplay;
        } else if (user != null) {
            lockedLabel = user;
        } else {
            lockedLabel = "Unknown";
        }
        operatorCombo.setItems(FXCollections.observableArrayList(lockedLabel));
        operatorCombo.setValue(lockedLabel);
        operatorCombo.setDisable(true);

        updateDbPathDisplay();
    }

    private String getSelectedOperator() {
        // 一律以登入 Session 為準，忽略 ComboBox 顯示文字，防止身分偽造
        String sessionUser = SessionContext.getUser();
        if (sessionUser != null && !sessionUser.isBlank()) {
            return sessionUser.trim();
        }
        String val = operatorCombo.getValue();
        if (val == null) return "Unknown";
        return val.split(" ")[0].trim();
    }

    private void updateDbPathDisplay() {
        dbPathLabel.setText("目前帳套: " + DbManager.getCurrentDbPath());
    }

    private void switchClient(String dbPath) {
        try {
            DbManager.switchDatabase(dbPath);
            updateDbPathDisplay();
            statusLabel.setText("已成功切換至帳套: " + dbPath);
            loadAllData();
        } catch (SQLException e) {
            showError("切換帳套失敗", e.getMessage());
        }
    }

    public void loadAllData() {
        voucherTabController.loadVouchers();
        accountTabController.loadAccounts();
        periodTabController.loadPeriods();
        reportTabController.loadReports();
        auditTabController.loadAudits();
    }

    @FXML
    public void onNewClient() {
        backupController.promptNewClient().ifPresent(path -> {
            if (!clientCombo.getItems().contains(path)) {
                clientCombo.getItems().add(path);
            }
            clientCombo.setValue(path);
        });
    }

    @FXML
    public void onBackupClient() {
        try {
            Path target = backupController.backupCurrent(getSelectedOperator());
            showInfo("備份成功", "資料庫已通過完整性驗證並備份至:\n" + target.toAbsolutePath());
            statusLabel.setText("備份完成: " + target.getFileName());
            refreshAudits();
        } catch (Exception e) {
            showError("備份失敗", e.getMessage());
        }
    }

    @FXML
    public void onRestoreClient() {
        try {
            if (backupController.restoreFlow(getSelectedOperator())) {
                showInfo("還原成功", "資料庫已成功恢復，並通過 PRAGMA integrity_check 驗證！");
                loadAllData();
            }
        } catch (Exception e) {
            showError("還原失敗", e.getMessage());
        }
    }

    @FXML
    public void onRotateBackupKey() {
        if (backupController.rotateBackupKeyFlow(getSelectedOperator())) {
            refreshAudits();
        }
    }

    @FXML
    public void onBackupSchedule() {
        if (backupController.promptScheduleSettings(getSelectedOperator())) {
            checkScheduledBackupAndNotify();
        }
    }

    @FXML
    public void onLogout() {
        if (scheduleTimer != null) scheduleTimer.stop();
        SessionContext.clear();
        try {
            DbManager.closeCurrent();
            javafx.fxml.FXMLLoader loader = new javafx.fxml.FXMLLoader(getClass().getResource("/fxml/login.fxml"));
            javafx.scene.Parent root = loader.load();
            javafx.stage.Stage stage = (javafx.stage.Stage) statusLabel.getScene().getWindow();
            stage.setTitle("登入 — 會計師專業記帳系統");
            stage.setScene(new javafx.scene.Scene(root, 420, 480));
            stage.setResizable(false);
            stage.centerOnScreen();
        } catch (Exception e) {
            showError("登出失敗", e.getMessage());
        }
    }

    @FXML
    public void onSwitchClient() {
        if (scheduleTimer != null) scheduleTimer.stop();
        try {
            javafx.fxml.FXMLLoader loader = new javafx.fxml.FXMLLoader(getClass().getResource("/fxml/clientSelect.fxml"));
            javafx.scene.Parent root = loader.load();
            javafx.stage.Stage stage = (javafx.stage.Stage) statusLabel.getScene().getWindow();
            stage.setTitle("選擇客戶帳套");
            stage.setScene(new javafx.scene.Scene(root, 480, 420));
            stage.setResizable(false);
            stage.centerOnScreen();
        } catch (Exception e) {
            showError("切換帳套畫面失敗", e.getMessage());
        }
    }

    // ---- TabHost：分頁控制器經由此處請求跨分頁刷新、操作員與對話框 ----

    @Override
    public void refreshVouchers() {
        voucherTabController.loadVouchers();
    }

    @Override
    public void refreshAccounts() {
        accountTabController.loadAccounts();
    }

    @Override
    public void refreshPeriods() {
        periodTabController.loadPeriods();
    }

    @Override
    public void refreshReports() {
        reportTabController.loadReports();
    }

    @Override
    public void refreshAudits() {
        auditTabController.loadAudits();
    }

    @Override
    public void setGlAccounts(List<Account> accounts) {
        reportTabController.setGlAccounts(accounts);
    }

    @Override
    public void setStatus(String text) {
        statusLabel.setText(text);
    }

    @Override
    public String getOperator() {
        return getSelectedOperator();
    }

    @Override
    public void showInfo(String title, String msg) {
        UiDialogs.showInfo(title, msg);
    }

    @Override
    public void showWarn(String title, String msg) {
        UiDialogs.showWarn(title, msg);
    }

    @Override
    public void showError(String title, String msg) {
        UiDialogs.showError(title, msg);
    }
}
