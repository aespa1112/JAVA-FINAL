package com.ledger.controller;

import com.ledger.config.SessionContext;
import com.ledger.config.TenantSecurityService;
import com.ledger.exception.BusinessException;
import com.ledger.model.OperatorRole;
import com.ledger.service.AuthService;
import javafx.beans.property.SimpleStringProperty;
import javafx.collections.FXCollections;
import javafx.fxml.FXML;
import javafx.fxml.FXMLLoader;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.stage.Stage;

import java.util.ArrayList;
import java.util.List;

public class AdminController {

    @FXML private Label adminLabel;
    @FXML private TableView<AuthService.UserAccount> userTable;
    @FXML private TableColumn<AuthService.UserAccount, String> colUser;
    @FXML private TableColumn<AuthService.UserAccount, String> colDisplay;
    @FXML private TableColumn<AuthService.UserAccount, String> colRole;
    @FXML private TableColumn<AuthService.UserAccount, String> colStatus;

    @FXML private TextField tenantUsername;
    @FXML private TextField tenantIdField;
    @FXML private TextField tenantNote;
    @FXML private ListView<String> tenantGrantList;

    @FXML private TextField newUsername;
    @FXML private PasswordField newPassword;
    @FXML private TextField newDisplay;
    @FXML private ComboBox<OperatorRole> newRole;
    @FXML private Label msgLabel;

    private final AuthService authService = new AuthService();

    @FXML
    public void initialize() {
        adminLabel.setText("目前管理員：" + SessionContext.getUserDisplay());
        msgLabel.setText("");

        colUser.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().username()));
        colDisplay.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().displayName()));
        colRole.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().role().toChinese()));
        colStatus.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().enabled() ? "啟用" : "停用"));

        newRole.setItems(FXCollections.observableArrayList(
                OperatorRole.MAKER, OperatorRole.CHECKER, OperatorRole.AUDITOR
        ));
        newRole.setValue(OperatorRole.MAKER);
        newRole.setCellFactory(lv -> new ListCell<>() {
            @Override protected void updateItem(OperatorRole item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? "" : item.toChinese());
            }
        });
        newRole.setButtonCell(new ListCell<>() {
            @Override protected void updateItem(OperatorRole item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? "" : item.toChinese());
            }
        });

        onRefresh();
        onListAllTenantGrants();
    }

    @FXML
    public void onRefresh() {
        try {
            List<AuthService.UserAccount> list = authService.listUsers();
            userTable.setItems(FXCollections.observableArrayList(list));
            msgLabel.setText("共 " + list.size() + " 位人員");
            msgLabel.setStyle("-fx-text-fill: #94a3b8;");
        } catch (Exception e) {
            showError(e.getMessage());
        }
    }

    @FXML
    public void onCreateUser() {
        try {
            authService.createUser(
                    newUsername.getText(),
                    newPassword.getText(),
                    newDisplay.getText(),
                    newRole.getValue(),
                    SessionContext.getUser()
            );
            newUsername.clear();
            newPassword.clear();
            newDisplay.clear();
            msgLabel.setText("新增成功");
            msgLabel.setStyle("-fx-text-fill: #86efac;");
            onRefresh();
        } catch (BusinessException e) {
            showError(e.getMessage());
        } catch (Exception e) {
            showError("新增失敗：" + e.getMessage());
        }
    }

    @FXML
    public void onEnable() {
        AuthService.UserAccount sel = userTable.getSelectionModel().getSelectedItem();
        if (sel == null) {
            showError("請先選取帳號");
            return;
        }
        try {
            authService.setEnabled(sel.username(), true, SessionContext.getUser());
            msgLabel.setText("已啟用 " + sel.username());
            msgLabel.setStyle("-fx-text-fill: #86efac;");
            onRefresh();
        } catch (Exception e) {
            showError(e.getMessage());
        }
    }

    @FXML
    public void onDisable() {
        AuthService.UserAccount sel = userTable.getSelectionModel().getSelectedItem();
        if (sel == null) {
            showError("請先選取帳號");
            return;
        }
        try {
            authService.setEnabled(sel.username(), false, SessionContext.getUser());
            msgLabel.setText("已停用 " + sel.username());
            msgLabel.setStyle("-fx-text-fill: #fbbf24;");
            onRefresh();
        } catch (Exception e) {
            showError(e.getMessage());
        }
    }

    @FXML
    public void onResetPassword() {
        AuthService.UserAccount sel = userTable.getSelectionModel().getSelectedItem();
        if (sel == null) {
            showError("請先選取帳號");
            return;
        }
        TextInputDialog dialog = new TextInputDialog();
        dialog.setTitle("重設密碼");
        dialog.setHeaderText("為帳號 「" + sel.username() + "」 設定新密碼");
        dialog.setContentText("新密碼：");
        dialog.showAndWait().ifPresent(pwd -> {
            try {
                authService.resetPassword(sel.username(), pwd, SessionContext.getUser());
                msgLabel.setText("已重設 " + sel.username() + " 的密碼");
                msgLabel.setStyle("-fx-text-fill: #86efac;");
            } catch (Exception e) {
                showError(e.getMessage());
            }
        });
    }


    // ---------- 租戶授權管理（B2）：service 層強制 ADMIN，UI 僅傳目前操作者 ----------

    @FXML
    public void onRegisterTenant() {
        try {
            String tenantId = TenantSecurityService.registerTenant(
                    tenantIdField.getText(), tenantNote.getText(), SessionContext.getUser());
            showTenantSuccess("已註冊租戶 " + tenantId + "，並自動核發操作者個人授權");
            onListAllTenantGrants();
        } catch (Exception e) {
            showError("註冊租戶失敗：" + e.getMessage());
        }
    }

    @FXML
    public void onGrantTenantUser() {
        try {
            TenantSecurityService.grantUser(
                    tenantUsername.getText(), tenantIdField.getText(), SessionContext.getUser());
            showTenantSuccess("已核發 " + tenantUsername.getText().trim()
                    + " 對租戶 " + tenantIdField.getText().trim() + " 的個人授權");
            onListAllTenantGrants();
        } catch (Exception e) {
            showError("核發授權失敗：" + e.getMessage());
        }
    }

    @FXML
    public void onRevokeTenantUser() {
        try {
            TenantSecurityService.revokeUser(
                    tenantUsername.getText(), tenantIdField.getText(), SessionContext.getUser());
            showTenantSuccess("已撤銷 " + tenantUsername.getText().trim()
                    + " 對租戶 " + tenantIdField.getText().trim() + " 的個人授權");
            onListAllTenantGrants();
        } catch (Exception e) {
            showError("撤銷授權失敗：" + e.getMessage());
        }
    }

    @FXML
    public void onListUserTenants() {
        try {
            String username = tenantUsername.getText();
            List<String> tenants = TenantSecurityService.listUserTenants(
                    username, SessionContext.getUser());
            List<String> lines = new ArrayList<>();
            lines.add("使用者 " + username.trim() + " 的有效個人授權（共 " + tenants.size() + " 個租戶）：");
            for (String t : tenants) {
                lines.add("  " + username.trim().toLowerCase() + " → " + t);
            }
            tenantGrantList.setItems(FXCollections.observableArrayList(lines));
        } catch (Exception e) {
            showError("查詢授權失敗：" + e.getMessage());
        }
    }

    @FXML
    public void onListAllTenantGrants() {
        try {
            List<String> lines = new ArrayList<>();
            lines.add("已註冊租戶（tenant_acl）：");
            for (TenantSecurityService.TenantRegistration r
                    : TenantSecurityService.listTenantRegistrations(SessionContext.getUser())) {
                lines.add("  " + r.tenantId() + (r.enabled() ? "（啟用）" : "（停用）")
                        + (r.note() == null || r.note().isBlank() ? "" : " — " + r.note()));
            }
            lines.add("有效個人授權（user_tenants）：");
            List<TenantSecurityService.UserGrant> grants =
                    TenantSecurityService.listAllUserGrants(SessionContext.getUser());
            if (grants.isEmpty()) {
                lines.add("  （尚無個人授權；開啟租戶庫前須由 ADMIN 逐一核發）");
            }
            for (TenantSecurityService.UserGrant g : grants) {
                lines.add("  " + g.username() + " → " + g.tenantId()
                        + "（核發者 " + g.grantedBy() + "，" + g.grantedAt() + "）");
            }
            tenantGrantList.setItems(FXCollections.observableArrayList(lines));
        } catch (Exception e) {
            showError("列出租戶授權失敗：" + e.getMessage());
        }
    }

    private void showTenantSuccess(String msg) {
        msgLabel.setText(msg);
        msgLabel.setStyle("-fx-text-fill: #86efac;");
    }

    @FXML
    public void onLogout() {
        SessionContext.clear();
        try {
            FXMLLoader loader = new FXMLLoader(getClass().getResource("/fxml/login.fxml"));
            Parent root = loader.load();
            Stage stage = (Stage) adminLabel.getScene().getWindow();
            stage.setTitle("登入 — 會計師專業記帳系統");
            stage.setScene(new Scene(root, 420, 500));
            stage.setResizable(false);
            stage.centerOnScreen();
        } catch (Exception e) {
            showError("登出失敗：" + e.getMessage());
        }
    }

    private void showError(String msg) {
        msgLabel.setText(msg);
        msgLabel.setStyle("-fx-text-fill: #f87171;");
    }
}
