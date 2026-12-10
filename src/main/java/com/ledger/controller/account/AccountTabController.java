package com.ledger.controller.account;

import com.ledger.controller.TabHost;
import com.ledger.dao.AccountDao;
import com.ledger.dao.AuditDao;
import com.ledger.model.Account;
import com.ledger.service.AccountService;
import javafx.beans.property.SimpleStringProperty;
import javafx.collections.FXCollections;
import javafx.fxml.FXML;
import javafx.geometry.Insets;
import javafx.scene.control.ButtonType;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.TextField;
import javafx.scene.layout.GridPane;

import java.sql.SQLException;
import java.util.List;

/** 會計科目管理分頁。 */
public class AccountTabController {

    @FXML private TableView<Account> accountTable;
    @FXML private TableColumn<Account, String> colAccCode;
    @FXML private TableColumn<Account, String> colAccName;
    @FXML private TableColumn<Account, String> colAccType;
    @FXML private TableColumn<Account, String> colAccSide;
    @FXML private TableColumn<Account, String> colAccStatus;

    private TabHost host;

    private AccountDao accountDao;
    private AuditDao auditDao;
    private AccountService accountService;

    public void setHost(TabHost host) {
        this.host = host;
    }

    @FXML
    public void initialize() {
        accountDao = new AccountDao();
        auditDao = new AuditDao();
        accountService = new AccountService(accountDao, auditDao);
        initAccountColumns();
    }

    private void initAccountColumns() {
        colAccCode.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().code()));
        colAccName.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().name()));
        colAccType.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().type()));
        colAccSide.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().normalSide()));
        colAccStatus.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().enabled() ? "正常" : "停用"));
    }

    @FXML
    public void loadAccounts() {
        try {
            List<Account> list = accountDao.findAll();
            accountTable.setItems(FXCollections.observableArrayList(list));
            if (host != null) {
                host.setGlAccounts(list);
            }
        } catch (SQLException e) {
            host.showError("載入會計科目失敗", e.getMessage());
        }
    }

    @FXML
    public void onNewAccount() {
        Dialog<Account> dialog = new Dialog<>();
        dialog.setTitle("新增會計科目");
        dialog.setHeaderText("建立新會計科目（符合一級編碼與性別規則）");

        GridPane grid = new GridPane();
        grid.setHgap(10);
        grid.setVgap(10);
        grid.setPadding(new Insets(16));

        TextField codeField = new TextField();
        codeField.setPromptText("例如：1103");
        TextField nameField = new TextField();
        nameField.setPromptText("例如：零用金");

        ComboBox<String> typeCombo = new ComboBox<>(FXCollections.observableArrayList(
                "ASSET", "LIABILITY", "EQUITY", "REVENUE", "EXPENSE"
        ));
        typeCombo.setValue("ASSET");

        ComboBox<String> sideCombo = new ComboBox<>(FXCollections.observableArrayList(
                "DEBIT", "CREDIT"
        ));
        sideCombo.setValue("DEBIT");

        grid.add(new Label("科目代碼:"), 0, 0);
        grid.add(codeField, 1, 0);
        grid.add(new Label("科目名稱:"), 0, 1);
        grid.add(nameField, 1, 1);
        grid.add(new Label("科目類別:"), 0, 2);
        grid.add(typeCombo, 1, 2);
        grid.add(new Label("正常借貸方:"), 0, 3);
        grid.add(sideCombo, 1, 3);

        dialog.getDialogPane().setContent(grid);
        dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);

        dialog.setResultConverter(b -> {
            if (b == ButtonType.OK) {
                try {
                    return accountService.createAccount(
                            codeField.getText(), nameField.getText(),
                            typeCombo.getValue(), sideCombo.getValue(),
                            null, host.getOperator()
                    );
                } catch (Exception e) {
                    host.showError("新增失敗", e.getMessage());
                }
            }
            return null;
        });

        dialog.showAndWait().ifPresent(acc -> {
            host.showInfo("新增成功", "科目 " + acc.code() + " " + acc.name() + " 已成功建立！");
            loadAccounts();
            host.refreshAudits();
        });
    }
}
