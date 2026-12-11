package com.ledger.controller.system;

import com.ledger.config.SessionContext;
import com.ledger.model.OperatorRole;
import com.ledger.service.VoucherService;
import javafx.fxml.FXML;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;

/**
 * 系統設定分頁：商業名稱（company_name）設定。
 *
 * <p>商業會計處理準則第 6 條：記帳憑證應載明商業名稱；本系統將商業名稱存於
 * system_meta（鍵 company_name，未設定時為空字串），傳票匯出表頭帶出。
 * 僅 CHECKER 可修改；其餘角色欄位唯讀（MAKER／AUDITOR 可見、ADMIN 不可見亦不可改）。</p>
 *
 * <p>系統設定分頁已接進 MainController／main.fxml（「系統設定」分頁）。</p>
 */
public class SystemTabController {

    @FXML private TextField companyNameField;
    @FXML private Button saveCompanyNameButton;
    @FXML private Label companyNameHint;

    private VoucherService voucherService;

    @FXML
    public void initialize() {
        voucherService = new VoucherService();
        refreshCompanyName();
    }

    /** 依目前登入者角色決定欄位是否可編輯；僅 CHECKER 可改。 */
    public void refreshCompanyName() {
        if (companyNameField == null) {
            return;
        }
        companyNameField.setText(voucherService.getCompanyName());
        OperatorRole role = currentRole();
        boolean editable = role == OperatorRole.CHECKER;
        companyNameField.setEditable(editable);
        companyNameField.setDisable(false);
        if (saveCompanyNameButton != null) {
            saveCompanyNameButton.setDisable(!editable);
        }
        if (companyNameHint != null) {
            companyNameHint.setText(editable
                    ? "僅會計師（CHECKER）可修改商業名稱；將顯示於傳票匯出表頭。"
                    : "商業名稱僅會計師（CHECKER）可修改；目前角色為 " + role + "，唯讀。");
        }
    }

    @FXML
    public void onSaveCompanyName() {
        if (companyNameField == null) {
            return;
        }
        if (currentRole() != OperatorRole.CHECKER) {
            if (companyNameHint != null) {
                companyNameHint.setText("權限不足：僅會計師（CHECKER）可修改商業名稱。");
            }
            return;
        }
        try {
            voucherService.setCompanyName(companyNameField.getText(), SessionContext.getUser());
            if (companyNameHint != null) {
                companyNameHint.setText("已儲存商業名稱：" + companyNameField.getText().trim());
            }
        } catch (Exception e) {
            if (companyNameHint != null) {
                companyNameHint.setText("儲存失敗：" + e.getMessage());
            }
        }
    }

    private OperatorRole currentRole() {
        String user = SessionContext.getUser();
        if (user == null || user.isBlank()) {
            return OperatorRole.AUDITOR;
        }
        return OperatorRole.resolve(user);
    }
}
