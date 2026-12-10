package com.ledger.controller.audit;

import com.ledger.controller.TabHost;
import com.ledger.dao.AuditDao;
import com.ledger.model.AuditLog;
import javafx.beans.property.SimpleStringProperty;
import javafx.collections.FXCollections;
import javafx.fxml.FXML;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;

import java.sql.SQLException;
import java.util.List;

/** 審計日誌分頁。 */
public class AuditTabController {

    @FXML private TableView<AuditLog> auditTable;
    @FXML private TableColumn<AuditLog, String> colAuditId;
    @FXML private TableColumn<AuditLog, String> colAuditAction;
    @FXML private TableColumn<AuditLog, String> colAuditTarget;
    @FXML private TableColumn<AuditLog, String> colAuditRecordId;
    @FXML private TableColumn<AuditLog, String> colAuditOperator;
    @FXML private TableColumn<AuditLog, String> colAuditOldData;
    @FXML private TableColumn<AuditLog, String> colAuditNewData;
    @FXML private TableColumn<AuditLog, String> colAuditTime;

    private TabHost host;

    private AuditDao auditDao;

    public void setHost(TabHost host) {
        this.host = host;
    }

    @FXML
    public void initialize() {
        auditDao = new AuditDao();
        initAuditColumns();
    }

    private void initAuditColumns() {
        colAuditId.setCellValueFactory(d -> new SimpleStringProperty(String.valueOf(d.getValue().id())));
        colAuditAction.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().action()));
        colAuditTarget.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().target()));
        colAuditRecordId.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().recordId() == null ? "" : String.valueOf(d.getValue().recordId())));
        colAuditOperator.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().operator()));
        colAuditOldData.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().oldData()));
        colAuditNewData.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().newData()));
        colAuditTime.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().createdAt()));
    }

    @FXML
    public void loadAudits() {
        try {
            List<AuditLog> list = auditDao.findAll(200);
            auditTable.setItems(FXCollections.observableArrayList(list));
        } catch (SQLException e) {
            host.showError("載入審計日誌失敗", e.getMessage());
        }
    }
}
