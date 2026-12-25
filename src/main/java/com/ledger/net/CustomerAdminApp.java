package com.ledger.net;

import javafx.application.Application;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.geometry.Insets;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.PasswordField;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TextField;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 客戶伺服器後台管理介面（Batch AZ 五單元拆分）：桌面 JavaFX 管理端，
 * 經 socket＋TLS 指紋釘選連客戶伺服器，<b>不直連 DB</b>，全部操作
 * 經既有 Operations 由伺服器強制角色（ADMIN／CHECKER），不繞過
 * 職責分離。功能：伺服器資訊（bind／埠／指紋／連線數）、工作站
 * 連線清單與強制登出（ADMIN）、使用者管理（ADMIN）、本地帳套
 * 授權（ADMIN）、備份狀態與觸發備份（CHECKER）、系統伺服器
 * 連結狀態（租戶／版本／更新，唯讀呈現心跳快取）。
 *
 * <p>連線設定（bind／port）為伺服器啟動參數，本後台僅呈現伺服器
 * 回報的實際綁定值，修改須調整啟動腳本／環境變數後重啟伺服器。</p>
 */
public class CustomerAdminApp extends Application {

    private WorkstationClient client;
    private String username;
    private String role;
    private final Label statusLabel = new Label("未連線");

    @Override
    public void start(Stage stage) {
        TextField hostField = new TextField("::1");
        TextField portField = new TextField("8443");
        TextField userField = new TextField();
        userField.setPromptText("管理帳號（ADMIN／CHECKER）");
        PasswordField passField = new PasswordField();
        passField.setPromptText("密碼");
        Button connectBtn = new Button("連線並登入後台");
        connectBtn.setOnAction(e -> connect(stage,
                hostField.getText().trim(), portField.getText().trim(),
                userField.getText().trim(), passField.getText()));
        VBox root = new VBox(10,
                new Label("客戶伺服器位址"), hostField,
                new Label("埠"), portField,
                new Label("帳號"), userField,
                new Label("密碼"), passField,
                connectBtn, statusLabel);
        root.setPadding(new Insets(16));
        stage.setTitle("客戶伺服器後台 — 連線登入");
        stage.setScene(new Scene(root, 420, 460));
        stage.show();
    }

    private void connect(Stage stage, String host, String portText, String user, String pass) {
        int port;
        try {
            port = Integer.parseInt(portText);
        } catch (NumberFormatException e) {
            statusLabel.setText("埠格式錯誤");
            return;
        }
        String pinnedProp = System.getProperty("ledger.pinnedFingerprint", "");
        PinnedFingerprints pins = new PinnedFingerprints();
        new Thread(() -> {
            WorkstationClient c = null;
            try {
                c = WorkstationClient.connect(host, port, fp -> {
                    try {
                        if (!pinnedProp.isEmpty()) return fp.equalsIgnoreCase(pinnedProp);
                        PinnedFingerprints.Verdict verdict = pins.verify(host, port, fp);
                        if (verdict == PinnedFingerprints.Verdict.MATCH) return true;
                        if (verdict == PinnedFingerprints.Verdict.MISMATCH) {
                            Platform.runLater(() -> statusLabel.setText(
                                    "警告：伺服器憑證指紋與釘選不符，疑似中間人攻擊，已拒絕連線"));
                            return false;
                        }
                    } catch (Exception e) {
                        return false;
                    }
                    AtomicBoolean accepted = new AtomicBoolean(false);
                    CountDownLatch latch = new CountDownLatch(1);
                    Platform.runLater(() -> {
                        Alert alert = new Alert(Alert.AlertType.CONFIRMATION,
                                "客戶伺服器憑證指紋（請與伺服器端顯示核對）：\n" + fp
                                        + "\n\n確認無誤後釘選此指紋？",
                                ButtonType.OK, ButtonType.CANCEL);
                        alert.setHeaderText("首次連線指紋確認");
                        accepted.set(alert.showAndWait()
                                .filter(b -> b == ButtonType.OK).isPresent());
                        latch.countDown();
                    });
                    try {
                        latch.await(120, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                    if (accepted.get()) {
                        try { pins.pin(host, port, fp); } catch (Exception ignored) { }
                    }
                    return accepted.get();
                });
                Payload login = c.login(user, pass);
                client = c;
                username = login.getString(Protocol.F_USERNAME);
                role = login.getString(Protocol.F_ROLE);
                client.setPushListener(kind -> Platform.runLater(() ->
                        statusLabel.setText("伺服器推送: " + kind
                                + ("SESSION_EXPIRED".equals(kind) ? "（已被強制登出）" : ""))));
                Platform.runLater(() -> showMain(stage));
            } catch (Exception e) {
                if (c != null) c.close();
                Platform.runLater(() -> statusLabel.setText("連線／登入失敗: " + e.getMessage()));
            }
        }, "customer-admin-connect").start();
    }

    private void showMain(Stage stage) {
        TabPane tabs = new TabPane(
                new Tab("伺服器資訊", serverInfoTab()),
                new Tab("工作站連線", workstationTab()),
                new Tab("使用者", userTab()),
                new Tab("帳套授權", tenantTab()),
                new Tab("備份", backupTab()),
                new Tab("系統連結", systemLinkTab()));
        tabs.getTabs().forEach(t -> t.setClosable(false));
        BorderPane root = new BorderPane(tabs);
        statusLabel.setText("已登入: " + username + "（" + role + "）");
        root.setBottom(statusLabel);
        stage.setTitle("客戶伺服器後台 — " + username);
        stage.setScene(new Scene(root, 1000, 640));
    }

    private VBox serverInfoTab() {
        ListView<String> list = new ListView<>();
        Button refresh = new Button("重新整理");
        refresh.setOnAction(e -> runAsync(() -> {
            Payload p = client.request(Protocol.MSG_SERVER_INFO, Payload.create());
            java.util.List<String> lines = new java.util.ArrayList<>();
            lines.add("綁定位址: " + orDash(p.getString(Operations.F_BIND_ADDRESS)));
            lines.add("埠: " + p.getLongOr(Operations.F_PORT, -1));
            lines.add("啟動時間: " + orDash(p.getString(Operations.F_STARTED_AT)));
            lines.add("憑證指紋: " + orDash(p.getString(Operations.F_FINGERPRINT)));
            lines.add("目前連線 session 數: " + p.getLongOr(Operations.F_SESSION_COUNT, 0));
            lines.add("帳套檔名: " + orDash(p.getString(Operations.F_DB_NAME)));
            lines.add("協定版本: " + p.getLongOr(Protocol.F_VERSION_MAJOR, 0)
                    + "." + p.getLongOr(Protocol.F_VERSION_MINOR, 0));
            lines.add("（bind／port 為啟動參數，修改須調整腳本／環境變數後重啟）");
            Platform.runLater(() -> list.setItems(FXCollections.observableArrayList(lines)));
        }));
        VBox box = new VBox(8, refresh, list);
        box.setPadding(new Insets(12));
        refresh.fire();
        return box;
    }

    private VBox workstationTab() {
        ListView<String> list = new ListView<>();
        Button refresh = new Button("重新整理連線清單");
        Button force = new Button("強制登出選取使用者（ADMIN）");
        refresh.setOnAction(e -> runAsync(() -> {
            Payload p = client.request(Protocol.MSG_WORKSTATION_LIST, Payload.create());
            Platform.runLater(() -> list.setItems(FXCollections.observableArrayList(
                    p.getStrings(CustomerServer.F_WORKSTATION))));
        }));
        force.setOnAction(e -> {
            String sel = list.getSelectionModel().getSelectedItem();
            if (sel == null) return;
            String target = sel.split("\\|")[0];
            runAsync(() -> {
                client.request(Protocol.MSG_FORCE_LOGOUT, Payload.create()
                        .putString(CustomerServer.F_TARGET_USERNAME, target));
                Platform.runLater(refresh::fire);
            });
        });
        VBox box = new VBox(8, new HBox(8, refresh, force),
                new Label("格式：使用者|角色|連線時間|來源"), list);
        box.setPadding(new Insets(12));
        refresh.fire();
        return box;
    }

    private VBox userTab() {
        ListView<String> list = new ListView<>();
        Button refresh = new Button("重新整理使用者（ADMIN）");
        refresh.setOnAction(e -> runAsync(() -> {
            Payload p = client.request(Protocol.MSG_USER_LIST, Payload.create());
            Platform.runLater(() -> list.setItems(FXCollections.observableArrayList(
                    p.getStrings(Operations.F_LINE))));
        }));
        TextField newUser = new TextField();
        newUser.setPromptText("新帳號");
        PasswordField newPass = new PasswordField();
        newPass.setPromptText("新密碼");
        TextField displayName = new TextField();
        displayName.setPromptText("顯示名稱");
        ComboBox<String> roleBox = new ComboBox<>(FXCollections.observableArrayList(
                "MAKER", "CHECKER", "ADMIN", "AUDITOR"));
        roleBox.setValue("MAKER");
        Button create = new Button("建立使用者（ADMIN）");
        create.setOnAction(e -> runAsync(() -> {
            client.request(Protocol.MSG_USER_CREATE, Payload.create()
                    .putString(Protocol.F_USERNAME, newUser.getText().trim())
                    .putString(CustomerServer.F_PASSWORD, newPass.getText())
                    .putString(Protocol.F_DISPLAY_NAME, displayName.getText().trim())
                    .putString(Protocol.F_ROLE, roleBox.getValue()));
            Platform.runLater(() -> {
                newPass.clear();
                refresh.fire();
            });
        }));
        Button toggle = new Button("啟用／停用選取使用者（ADMIN）");
        toggle.setOnAction(e -> {
            String sel = list.getSelectionModel().getSelectedItem();
            if (sel == null) return;
            String[] parts = sel.split("\\|", -1);
            boolean enabled = parts.length > 3 && "1".equals(parts[3]);
            runAsync(() -> {
                client.request(Protocol.MSG_USER_SET_ENABLED, Payload.create()
                        .putString(Protocol.F_USERNAME, parts[0])
                        .putBool(Operations.F_ENABLED, !enabled));
                Platform.runLater(refresh::fire);
            });
        });
        VBox box = new VBox(8, new HBox(8, refresh, toggle),
                new Label("格式：帳號|顯示名稱|角色|啟用(1/0)"), list,
                new HBox(8, newUser, newPass, displayName, roleBox, create));
        box.setPadding(new Insets(12));
        return box;
    }

    private VBox tenantTab() {
        ListView<String> list = new ListView<>();
        Button refresh = new Button("重新整理帳套授權（ADMIN）");
        refresh.setOnAction(e -> runAsync(() -> {
            Payload p = client.request(Protocol.MSG_TENANT_LIST_LOCAL, Payload.create());
            Platform.runLater(() -> list.setItems(FXCollections.observableArrayList(
                    p.getStrings(Operations.F_LINE))));
        }));
        TextField tenantId = new TextField();
        tenantId.setPromptText("帳套識別");
        TextField note = new TextField();
        note.setPromptText("備註");
        Button grant = new Button("授權帳套");
        grant.setOnAction(e -> runAsync(() -> {
            client.request(Protocol.MSG_TENANT_GRANT, Payload.create()
                    .putString(Operations.F_TENANT_LOCAL_ID, tenantId.getText().trim())
                    .putString(Operations.F_NOTE, note.getText().trim()));
            Platform.runLater(refresh::fire);
        }));
        Button revoke = new Button("撤銷選取帳套");
        revoke.setOnAction(e -> {
            String sel = list.getSelectionModel().getSelectedItem();
            if (sel == null) return;
            String id = sel.split("\\|")[0];
            runAsync(() -> {
                client.request(Protocol.MSG_TENANT_REVOKE, Payload.create()
                        .putString(Operations.F_TENANT_LOCAL_ID, id));
                Platform.runLater(refresh::fire);
            });
        });
        TextField grantUser = new TextField();
        grantUser.setPromptText("使用者帳號");
        CheckBox grantEnabled = new CheckBox("授權（取消勾選為撤銷）");
        grantEnabled.setSelected(true);
        Button grantUserBtn = new Button("設定使用者帳套授權");
        grantUserBtn.setOnAction(e -> runAsync(() -> {
            client.request(Protocol.MSG_TENANT_GRANT_USER, Payload.create()
                    .putString(Protocol.F_USERNAME, grantUser.getText().trim())
                    .putString(Operations.F_TENANT_LOCAL_ID, tenantId.getText().trim())
                    .putBool(Operations.F_ENABLED, grantEnabled.isSelected()));
            Platform.runLater(() -> statusLabel.setText("使用者帳套授權已更新"));
        }));
        VBox box = new VBox(8, new HBox(8, refresh, revoke),
                new Label("格式：帳套識別|啟用(1/0)|備註"), list,
                new HBox(8, tenantId, note, grant),
                new HBox(8, grantUser, grantEnabled, grantUserBtn));
        box.setPadding(new Insets(12));
        return box;
    }

    private VBox backupTab() {
        ListView<String> list = new ListView<>();
        Button refresh = new Button("重新整理備份狀態");
        refresh.setOnAction(e -> runAsync(() -> {
            Payload p = client.request(Protocol.MSG_BACKUP_STATUS, Payload.create());
            java.util.List<String> lines = new java.util.ArrayList<>();
            lines.add("排程啟用: " + Boolean.TRUE.equals(p.getBool(Operations.F_ENABLED)));
            lines.add("排程模式: " + orDash(p.getString(Operations.F_KIND))
                    + "（間隔 " + p.getLongOr(Operations.F_YEAR, 0) + " 小時／每日 "
                    + orDash(p.getString(Operations.F_NOTE)) + "）");
            lines.add("保留份數: " + p.getLongOr(Operations.F_AMOUNT_MINOR, 0));
            lines.add("最近排程執行: " + orDash(p.getString(Operations.F_LAST_AT))
                    + " 結果: " + orDash(p.getString(Operations.F_STATUS_FILTER)));
            lines.add("最近備份檔: " + orDash(p.getString(Operations.F_RESULT_PATH)));
            String error = p.getString(Operations.F_LAST_ERROR);
            if (error != null) lines.add("最近失敗: " + error);
            lines.add("（排程僅於伺服器開啟且有 CHECKER session 時執行，不開後門）");
            Platform.runLater(() -> list.setItems(FXCollections.observableArrayList(lines)));
        }));
        Button trigger = new Button("立即觸發備份（CHECKER）");
        trigger.setOnAction(e -> runAsync(() -> {
            Payload p = client.request(Protocol.MSG_BACKUP_TRIGGER, Payload.create());
            Platform.runLater(() -> {
                statusLabel.setText("備份完成: " + p.getString(Operations.F_RESULT_PATH));
                refresh.fire();
            });
        }));
        VBox box = new VBox(8, new HBox(8, refresh, trigger), list);
        box.setPadding(new Insets(12));
        refresh.fire();
        return box;
    }

    private VBox systemLinkTab() {
        ListView<String> list = new ListView<>();
        Button refresh = new Button("重新整理系統連結狀態");
        refresh.setOnAction(e -> runAsync(() -> {
            Payload p = client.request(Protocol.MSG_SYSTEM_LINK_STATUS, Payload.create());
            java.util.List<String> lines = new java.util.ArrayList<>();
            if (!Boolean.TRUE.equals(p.getBool(Operations.F_CONFIGURED))) {
                lines.add("系統伺服器連結未設定（啟動客戶伺服器時以 LEDGER_SYSTEM_HOST／"
                        + "LEDGER_TENANT_ID／LEDGER_NODE_TOKEN 設定）");
            } else {
                lines.add("系統server: " + orDash(p.getString(Operations.F_BIND_ADDRESS))
                        + ":" + p.getLongOr(Operations.F_PORT, -1));
                lines.add("租戶: " + orDash(p.getString(Operations.F_TENANT_LOCAL_ID))
                        + " 授權狀態: " + orDash(p.getString(SystemServer.F_TENANT_STATUS)));
                lines.add("目前版本: " + orDash(p.getString(SystemServer.F_VERSION))
                        + " 最新版本: " + orDash(p.getString(SystemServer.F_LATEST_VERSION))
                        + (Boolean.TRUE.equals(p.getBool(SystemServer.F_MANDATORY))
                                ? "（強制升級）" : ""));
                lines.add("最近心跳: " + orDash(p.getString(Operations.F_LAST_AT))
                        + "（每 60 秒自動心跳，本頁為快取呈現）");
                String error = p.getString(Operations.F_LAST_ERROR);
                if (error != null) lines.add("最近心跳錯誤: " + error);
                // Batch BA／BE：寬限狀態（ONLINE／GRACE 允許、DISABLED／EXPIRED 拒絕新登入）
                String grace = orDash(p.getString(Operations.F_GRACE_STATE));
                lines.add("離線寬限狀態: " + grace
                        + " 上次授權確認: "
                        + orDash(p.getString(Operations.F_GRACE_LAST_SUCCESS_AT))
                        + " 寬限到期: "
                        + orDash(p.getString(Operations.F_GRACE_EXPIRES_AT)));
                if ("GRACE".equals(grace)) {
                    lines.add("（寬限期內既有連線與新登入允許，逾限將拒絕新登入）");
                } else if ("DISABLED".equals(grace)) {
                    lines.add("（租戶已停用：立即拒絕新登入，既有連線不受影響，"
                            + "請聯絡管理員恢復授權）");
                } else if ("EXPIRED".equals(grace)) {
                    lines.add("（寬限已逾：拒絕新登入，既有連線不受影響，"
                            + "請恢復授權／系統伺服器連線）");
                }
            }
            Platform.runLater(() -> list.setItems(FXCollections.observableArrayList(lines)));
        }));
        VBox box = new VBox(8, refresh, list);
        box.setPadding(new Insets(12));
        refresh.fire();
        return box;
    }

    private static String orDash(String text) {
        return text == null || text.isBlank() ? "—" : text;
    }

    private void runAsync(IoRunnable task) {
        new Thread(() -> {
            try {
                task.run();
            } catch (Exception e) {
                Platform.runLater(() -> statusLabel.setText("操作失敗: " + e.getMessage()));
            }
        }, "customer-admin-op").start();
    }

    @FunctionalInterface
    private interface IoRunnable {
        void run() throws Exception;
    }

    @Override
    public void stop() {
        if (client != null) client.close();
    }

    public static void main(String[] args) {
        launch(args);
    }
}
