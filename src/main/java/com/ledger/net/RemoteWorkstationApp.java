package com.ledger.net;

import javafx.application.Application;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.geometry.Insets;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.PasswordField;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TextField;
import javafx.scene.control.TextInputDialog;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;

import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 工作站遠端模式 JavaFX 程式（Batch AM，設計 §2.1／§11.2）。
 * 與現行本機桌面模式並存：本程式僅經 socket 連客戶伺服器，
 * 不持有 DB 與業務規則；角色判斷由伺服器強制，本程式僅呈現。
 *
 * <p>流程：輸入伺服器位址／埠 → TLS 連線並核對憑證指紋（TOFU：
 * 首次顯示指紋供人工確認，之後以釘選值比對，存於系統屬性
 * ledger.pinnedFingerprint 或啟動參數）→ 登入 → 主畫面
 * （傳票清單／過帳／作廢、科目清單、工作站管理、系統）。</p>
 */
public class RemoteWorkstationApp extends Application {

    private WorkstationClient client;
    private String username;
    private String role;
    private final Label statusLabel = new Label("未連線");

    @Override
    public void start(Stage stage) {
        TextField hostField = new TextField("::1");
        TextField portField = new TextField("8443");
        TextField userField = new TextField();
        userField.setPromptText("帳號");
        PasswordField passField = new PasswordField();
        passField.setPromptText("密碼");
        Button connectBtn = new Button("連線並登入");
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
        stage.setTitle("遠端工作站 — 連線登入");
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
        AtomicReference<String> seen = new AtomicReference<>();
        new Thread(() -> {
            WorkstationClient c = null;
            try {
                c = WorkstationClient.connect(host, port, fp -> {
                    seen.set(fp);
                    // Batch AV 第 3 項：指紋持久化比對；變更＝疑似 MITM，警告並拒絕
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
                    // TOFU：首次連線顯示指紋供人工核對
                    // Batch AS（健檢 P2）：CountDownLatch 取代 wait/notify
                    AtomicBoolean accepted = new AtomicBoolean(false);
                    CountDownLatch latch = new CountDownLatch(1);
                    Platform.runLater(() -> {
                        Alert alert = new Alert(Alert.AlertType.CONFIRMATION,
                                "伺服器憑證指紋（請與伺服器端顯示核對）：\n" + fp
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
                WorkstationClient connected = c;
                connected.setPushListener(kind -> Platform.runLater(() ->
                        statusLabel.setText("伺服器推送: " + kind
                                + ("SESSION_EXPIRED".equals(kind) ? "（已被強制登出）" : ""))));
                Platform.runLater(() -> showMain(stage));
            } catch (Exception e) {
                // Batch AS（健檢 P2）：登入失敗關閉已建立連線，不洩漏 TLS 連線／reader
                if (c != null) c.close();
                Platform.runLater(() -> statusLabel.setText("連線／登入失敗: " + e.getMessage()));
            }
        }, "remote-connect").start();
    }

    private void showMain(Stage stage) {
        TabPane tabs = new TabPane(
                new Tab("傳票", voucherTab()),
                new Tab("科目", accountTab()),
                new Tab("工作站管理", workstationTab()),
                new Tab("系統", systemTab()));
        // Batch AW 第 5 項：長尾功能分頁（制單/附件/期間/報表/稅務/
        // 附註/資產/使用者/銷毀/租戶授權），角色由伺服器強制
        tabs.getTabs().addAll(new RemoteLongTailTabs(client, statusLabel, stage).tabs());
        tabs.getTabs().forEach(t -> t.setClosable(false));
        BorderPane root = new BorderPane(tabs);
        statusLabel.setText("已登入: " + username + "（" + role + "）");
        root.setBottom(statusLabel);
        stage.setTitle("遠端工作站 — " + username);
        stage.setScene(new Scene(root, 1100, 700));
    }

    private VBox voucherTab() {
        ListView<String> list = new ListView<>();
        Button refresh = new Button("重新整理");
        Button post = new Button("過帳（CHECKER）");
        Button voidBtn = new Button("作廢草稿");
        refresh.setOnAction(e -> runAsync(() -> {
            Payload p = client.request(Protocol.MSG_VOUCHER_LIST, Payload.create());
            Platform.runLater(() -> list.setItems(
                    FXCollections.observableArrayList(p.getStrings(Operations.F_VOUCHER_LINE))));
        }));
        post.setOnAction(e -> {
            Long id = selectedVoucherId(list);
            if (id == null) return;
            runAsync(() -> {
                try {
                    client.request(Protocol.MSG_VOUCHER_POST,
                            Payload.create().putLong(Operations.F_VOUCHER_ID, id));
                } catch (WorkstationClient.WarningException w) {
                    // 警告→確認→重送（Batch AS 健檢 P2：CountDownLatch 取代 wait/notify）
                    AtomicBoolean ok = new AtomicBoolean(false);
                    CountDownLatch latch = new CountDownLatch(1);
                    Platform.runLater(() -> {
                        Alert alert = new Alert(Alert.AlertType.CONFIRMATION,
                                w.warning.message() + "\n\n確認仍要過帳？",
                                ButtonType.OK, ButtonType.CANCEL);
                        ok.set(alert.showAndWait().filter(b -> b == ButtonType.OK).isPresent());
                        latch.countDown();
                    });
                    try {
                        latch.await(120, TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                    if (ok.get()) {
                        client.confirmAndResend(Protocol.MSG_VOUCHER_POST,
                                Payload.create().putLong(Operations.F_VOUCHER_ID, id), w.warning);
                    }
                }
                Platform.runLater(refresh::fire);
            });
        });
        voidBtn.setOnAction(e -> {
            Long id = selectedVoucherId(list);
            if (id == null) return;
            runAsync(() -> {
                client.request(Protocol.MSG_VOUCHER_VOID_DRAFT, Payload.create()
                        .putLong(Operations.F_VOUCHER_ID, id)
                        .putString(Operations.F_REASON, "遠端工作站作廢"));
                Platform.runLater(refresh::fire);
            });
        });
        VBox box = new VBox(8, new HBox(8, refresh, post, voidBtn), list);
        box.setPadding(new Insets(12));
        refresh.fire();
        return box;
    }

    private VBox accountTab() {
        ListView<String> list = new ListView<>();
        Button refresh = new Button("重新整理");
        refresh.setOnAction(e -> runAsync(() -> {
            Payload p = client.request(Protocol.MSG_ACCOUNT_LIST, Payload.create());
            var codes = p.getStrings(CustomerServer.F_ACCOUNT_CODE);
            var names = p.getStrings(CustomerServer.F_ACCOUNT_NAME);
            java.util.List<String> lines = new java.util.ArrayList<>();
            for (int i = 0; i < codes.size(); i++) lines.add(codes.get(i) + " " + names.get(i));
            Platform.runLater(() -> list.setItems(FXCollections.observableArrayList(lines)));
        }));
        VBox box = new VBox(8, refresh, list);
        box.setPadding(new Insets(12));
        refresh.fire();
        return box;
    }

    /** 工作站管理介面（§11.2）：清單 ADMIN／CHECKER 可見，強制登出僅 ADMIN（伺服器強制）。 */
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
                new Label("格式：使用者|角色|連線時間|來源（版本不符由伺服器於 HELLO 拒絕）"), list);
        box.setPadding(new Insets(12));
        return box;
    }

    private VBox systemTab() {
        Button who = new Button("目前身分");
        Button backup = new Button("觸發備份（CHECKER）");
        Button company = new Button("公司名稱");
        Label out = new Label();
        who.setOnAction(e -> runAsync(() -> {
            Payload p = client.request(Protocol.MSG_WHOAMI, Payload.create());
            Platform.runLater(() -> out.setText(p.getString(Protocol.F_USERNAME)
                    + " / " + p.getString(Protocol.F_ROLE)));
        }));
        backup.setOnAction(e -> runAsync(() -> {
            Payload p = client.request(Protocol.MSG_BACKUP_TRIGGER, Payload.create());
            Platform.runLater(() -> out.setText("備份完成: " + p.getString(Operations.F_RESULT_PATH)));
        }));
        company.setOnAction(e -> {
            TextInputDialog dialog = new TextInputDialog();
            dialog.setHeaderText("公司名稱（留空僅查詢，CHECKER 可設定）");
            Optional<String> input = dialog.showAndWait();
            runAsync(() -> {
                Payload req = Payload.create();
                input.filter(v -> !v.isBlank())
                        .ifPresent(v -> req.putString(Protocol.F_DISPLAY_NAME, v));
                Payload p = client.request(Protocol.MSG_COMPANY_NAME, req);
                Platform.runLater(() -> out.setText("公司名稱: " + p.getString(Protocol.F_DISPLAY_NAME)));
            });
        });
        VBox box = new VBox(8, new HBox(8, who, backup, company), out);
        box.setPadding(new Insets(12));
        return box;
    }

    private static Long selectedVoucherId(ListView<String> list) {
        String sel = list.getSelectionModel().getSelectedItem();
        if (sel == null) return null;
        try {
            return Long.parseLong(sel.split("\\|")[0]);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void runAsync(IoRunnable task) {
        new Thread(() -> {
            try {
                task.run();
            } catch (Exception e) {
                Platform.runLater(() -> statusLabel.setText("操作失敗: " + e.getMessage()));
            }
        }, "remote-op").start();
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
