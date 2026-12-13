package com.ledger.controller.system;

import com.ledger.config.DbManager;
import com.ledger.controller.TabHost;
import com.ledger.model.OperatorRole;
import com.ledger.service.BackupService;
import javafx.scene.control.Alert;
import javafx.scene.control.ButtonType;
import javafx.scene.control.TextInputDialog;
import javafx.stage.FileChooser;

import java.io.File;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Optional;

/**
 * 帳套備份／還原／新增的邏輯（非分頁的純 helper）。
 * 對話框與檔案選擇在此處理；狀態列、帳套下拉選單與重新整理仍由 MainController 負責。
 */
public class BackupController {

    private final TabHost host;
    private final BackupService backupService;

    public BackupController(TabHost host) {
        this.host = host;
        this.backupService = new BackupService();
    }

    /** 詢問新帳套檔名，回傳清理後的相對路徑（例如 data/client_new.db），取消則為空。 */
    public Optional<String> promptNewClient() {
        TextInputDialog dialog = new TextInputDialog("client_new.db");
        dialog.setTitle("新增客戶帳套");
        dialog.setHeaderText("請輸入新客戶帳套檔名（一個客戶一個 .db 檔案）");
        dialog.setContentText("檔名:");
        return dialog.showAndWait().map(name -> {
            String sanitized = name.trim();
            if (!sanitized.endsWith(".db")) {
                sanitized += ".db";
            }
            return "data/" + sanitized;
        });
    }

    /** 備份目前帳套，回傳加密備份檔路徑（{@code .db.enc}）。 */
    public Path backupCurrent(String operator) throws Exception {
        Path dbFile = Paths.get(DbManager.getCurrentDbPath());
        Path backupDir = Paths.get("backup");
        return backupService.backup(dbFile, backupDir, operator);
    }

    /** 讀取目前異地備份目錄（system_meta.backup_offsite_dir）；未設定回傳 null。 */
    public String getOffsiteDir() {
        return backupService.getOffsiteDir();
    }

    /**
     * 設定異地備份目錄（CHECKER-only；對話框預填目前值，留空可清除設定）。
     * 回傳 true 表示已設定／清除，false 表示使用者取消或權限不足。
     */
    public boolean promptOffsiteDir(String operator) throws Exception {
        OperatorRole role = OperatorRole.resolve(operator);
        if (role != OperatorRole.CHECKER) {
            host.showWarn("權限不足", "異地備份目錄僅會計師（審核人）可設定。");
            return false;
        }
        String current = backupService.getOffsiteDir();
        TextInputDialog dialog = new TextInputDialog(current == null ? "" : current);
        dialog.setTitle("設定異地備份目錄");
        dialog.setHeaderText("第二備份目錄（本機另一路徑；留空可清除設定）");
        dialog.setContentText("目錄（須為絕對路徑）:");
        Optional<String> res = dialog.showAndWait();
        if (res.isEmpty()) {
            return false;
        }
        try {
            backupService.setOffsiteDir(res.get(), operator);
            String after = backupService.getOffsiteDir();
            host.showInfo("已設定", "異地備份目錄：" + (after == null ? "（已清除）" : after));
            return true;
        } catch (Exception e) {
            host.showError("設定失敗", e.getMessage());
            return false;
        }
    }

    /**
     * 復原演練流程（CHECKER-only）：選取備份檔後還原到暫存資料庫並執行
     * integrity_check，結果寫入 restore_drill_records；絕不覆蓋目前帳套。
     * 回傳演練結果，使用者取消或權限不足時回傳 null。
     */
    public BackupService.RestoreDrillResult runRestoreDrillFlow(String operator) throws Exception {
        OperatorRole role = OperatorRole.resolve(operator);
        if (role != OperatorRole.CHECKER) {
            host.showWarn("權限不足", "復原演練僅會計師（審核人）可執行。");
            return null;
        }
        FileChooser chooser = new FileChooser();
        chooser.setTitle("選擇要演練的備份檔");
        chooser.setInitialDirectory(new File("backup"));
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("加密備份 (*.db.enc)", "*.db.enc"));
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("SQLite Database (*.db)", "*.db"));
        File selected = chooser.showOpenDialog(null);
        if (selected == null) {
            return null;
        }
        BackupService.RestoreDrillResult result = backupService.runRestoreDrill(selected.toPath(), operator);
        if (result.passed()) {
            host.showInfo("復原演練通過", "備份檔可正常還原（僅演練，未覆蓋目前帳套）。\n" + result.notes());
        } else {
            host.showWarn("復原演練未通過", "備份檔無法通過演練驗證，請檢查備份檔與金鑰。\n" + result.notes());
        }
        return result;
    }

    /**
     * 排程檢查（F1）：啟動時與運行中定時呼叫。僅 CHECKER 登入時實際
     * 備份（service 層把關）；失敗回傳結果供 UI 提示。
     */
    public BackupService.ScheduledBackupResult checkScheduledBackup(String operator) {
        Path dbFile = Paths.get(DbManager.getCurrentDbPath());
        return backupService.runScheduledBackupIfDue(dbFile, Paths.get("backup"),
                operator, java.time.LocalDateTime.now());
    }

    /** 待提示的排程失敗訊息；無則 null。 */
    public String pendingScheduleFailure() {
        return backupService.pendingScheduleFailure();
    }

    /** CHECKER 確認已知悉排程失敗（清除下次登入提示）。 */
    public void acknowledgeScheduleFailure(String operator) throws Exception {
        backupService.acknowledgeScheduleFailure(operator);
    }

    /**
     * 備份排程設定對話框（F1／F2，CHECKER-only）：啟用、模式（間隔
     * 小時／每日時間）、保留份數。程式須開啟且 CHECKER 登入才執行。
     */
    public boolean promptScheduleSettings(String operator) {
        OperatorRole role = OperatorRole.resolve(operator);
        if (role != OperatorRole.CHECKER) {
            host.showWarn("權限不足", "備份排程設定僅會計師（審核人）可變更。");
            return false;
        }
        BackupService.BackupScheduleSettings current = backupService.getScheduleSettings();
        javafx.scene.control.CheckBox enabledBox =
                new javafx.scene.control.CheckBox("啟用自動備份排程（程式須開啟且會計師登入才執行）");
        enabledBox.setSelected(current.enabled());
        javafx.scene.control.ComboBox<String> modeBox = new javafx.scene.control.ComboBox<>();
        modeBox.getItems().addAll("INTERVAL", "DAILY");
        modeBox.setValue(current.mode());
        javafx.scene.control.TextField intervalField =
                new javafx.scene.control.TextField(Integer.toString(current.intervalHours()));
        javafx.scene.control.TextField dailyField =
                new javafx.scene.control.TextField(current.dailyTime());
        javafx.scene.control.TextField retentionField =
                new javafx.scene.control.TextField(Integer.toString(current.retentionCount()));
        javafx.scene.layout.GridPane grid = new javafx.scene.layout.GridPane();
        grid.setHgap(10);
        grid.setVgap(10);
        grid.add(enabledBox, 0, 0, 2, 1);
        grid.add(new javafx.scene.control.Label("模式（INTERVAL=間隔／DAILY=每日）:"), 0, 1);
        grid.add(modeBox, 1, 1);
        grid.add(new javafx.scene.control.Label("間隔小時（INTERVAL）:"), 0, 2);
        grid.add(intervalField, 1, 2);
        grid.add(new javafx.scene.control.Label("每日時間 HH:mm（DAILY）:"), 0, 3);
        grid.add(dailyField, 1, 3);
        grid.add(new javafx.scene.control.Label("保留份數（預設 14，永遠保留最後一份）:"), 0, 4);
        grid.add(retentionField, 1, 4);
        javafx.scene.control.Dialog<ButtonType> dialog = new javafx.scene.control.Dialog<>();
        dialog.setTitle("備份排程設定");
        dialog.setHeaderText("目前狀態：上次執行 " + (current.lastRunAt() == null ? "（無）" : current.lastRunAt())
                + "，結果 " + (current.lastResult() == null ? "（無）" : current.lastResult()));
        dialog.getDialogPane().setContent(grid);
        dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        var res = dialog.showAndWait();
        if (res.isEmpty() || res.get() != ButtonType.OK) {
            return false;
        }
        try {
            backupService.updateScheduleSettings(enabledBox.isSelected(), modeBox.getValue(),
                    Integer.parseInt(intervalField.getText().trim()), dailyField.getText().trim(),
                    Integer.parseInt(retentionField.getText().trim()), operator);
            host.showInfo("已設定", "備份排程設定已儲存（程式開啟且會計師登入時執行）。");
            return true;
        } catch (Exception e) {
            host.showError("設定失敗", e.getMessage());
            return false;
        }
    }

    /**
     * 備份金鑰輪替流程（F3，CHECKER-only）：確認後產生新版 DEK 並啟用，
     * 舊版保留供舊備份還原；稽核由 service 層寫入。
     */
    public boolean rotateBackupKeyFlow(String operator) {
        OperatorRole role = OperatorRole.resolve(operator);
        if (role != OperatorRole.CHECKER) {
            host.showWarn("權限不足", "備份金鑰輪替僅會計師（審核人）可執行。");
            return false;
        }
        String current = BackupService.getCurrentBackupKeyVersion();
        Alert confirm = new Alert(Alert.AlertType.CONFIRMATION,
                "目前備份金鑰版本：" + current + "\n輪替後新備份改用新版金鑰加密，"
                        + "舊版金鑰保留、舊備份仍可還原。確認輪替？",
                ButtonType.YES, ButtonType.NO);
        confirm.setTitle("確認備份金鑰輪替");
        var res = confirm.showAndWait();
        if (res.isEmpty() || res.get() != ButtonType.YES) {
            return false;
        }
        try {
            String newVersion = backupService.rotateBackupKey(operator);
            host.showInfo("金鑰輪替完成", "備份金鑰已由 " + current + " 輪替為 " + newVersion
                    + "；舊備份仍可還原。");
            return true;
        } catch (Exception e) {
            host.showError("金鑰輪替失敗", e.getMessage());
            return false;
        }
    }

    /**
     * 執行還原流程（權限檢查 → 選檔 → 確認 → 還原）。
     * 回傳 true 表示已還原（呼叫端應重新載入全部資料），false 表示使用者取消。
     */
    public boolean restoreFlow(String operator) throws Exception {
        OperatorRole role = OperatorRole.resolve(operator);
        if (role != OperatorRole.CHECKER) {
            host.showWarn("權限不足", "資料庫還原涉及資料覆蓋，僅會計師（審核人）有權操作。");
            return false;
        }
        FileChooser chooser = new FileChooser();
        chooser.setTitle("選擇還原資料庫備份檔");
        chooser.setInitialDirectory(new File("backup"));
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("加密備份 (*.db.enc)", "*.db.enc"));
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("SQLite Database (*.db)", "*.db"));
        File selected = chooser.showOpenDialog(null);
        if (selected == null) {
            return false;
        }
        // F4：舊明文備份須 CHECKER 明確確認（專屬警告對話框），確認結果
        // 傳入 service 層；未確認 service 亦會拒絕並寫稽核警告。
        boolean encrypted = BackupService.isEncryptedBackup(selected.toPath());
        Alert confirm = new Alert(Alert.AlertType.CONFIRMATION,
                encrypted
                        ? "還原將覆蓋目前帳套檔案，確認要繼續嗎？"
                        : "⚠ 此備份為未加密的舊明文備份。還原將覆蓋目前帳套檔案，"
                                + "且本次還原會寫入稽核警告紀錄。確認要還原明文備份嗎？",
                ButtonType.YES, ButtonType.NO);
        confirm.setTitle(encrypted ? "確認還原" : "確認還原未加密明文備份");
        var res = confirm.showAndWait();
        if (res.isPresent() && res.get() == ButtonType.YES) {
            Path current = Paths.get(DbManager.getCurrentDbPath());
            backupService.restore(selected.toPath(), current, operator, !encrypted);
            return true;
        }
        return false;
    }
}
