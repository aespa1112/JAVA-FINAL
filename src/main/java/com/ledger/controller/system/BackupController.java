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
        Alert confirm = new Alert(Alert.AlertType.CONFIRMATION, "還原將覆蓋目前帳套檔案，確認要繼續嗎？", ButtonType.YES, ButtonType.NO);
        confirm.setTitle("確認還原");
        var res = confirm.showAndWait();
        if (res.isPresent() && res.get() == ButtonType.YES) {
            Path current = Paths.get(DbManager.getCurrentDbPath());
            backupService.restore(selected.toPath(), current, operator);
            return true;
        }
        return false;
    }
}
