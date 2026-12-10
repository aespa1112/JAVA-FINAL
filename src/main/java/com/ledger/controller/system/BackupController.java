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

    /** 備份目前帳套，回傳備份檔路徑。 */
    public Path backupCurrent(String operator) throws Exception {
        Path dbFile = Paths.get(DbManager.getCurrentDbPath());
        Path backupDir = Paths.get("backup");
        return backupService.backup(dbFile, backupDir, operator);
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
