package com.ledger.controller;

import javafx.scene.control.Alert;
import javafx.scene.control.ButtonType;

/** 共用的對話框 helper，殼層與各分頁控制器皆經由此處顯示提示（唯一實作位置）。 */
public final class UiDialogs {

    private UiDialogs() {
    }

    public static void showInfo(String title, String msg) {
        Alert a = new Alert(Alert.AlertType.INFORMATION, msg, ButtonType.OK);
        a.setTitle(title);
        a.setHeaderText(null);
        a.showAndWait();
    }

    public static void showWarn(String title, String msg) {
        Alert a = new Alert(Alert.AlertType.WARNING, msg, ButtonType.OK);
        a.setTitle(title);
        a.setHeaderText(null);
        a.showAndWait();
    }

    public static void showError(String title, String msg) {
        Alert a = new Alert(Alert.AlertType.ERROR, msg, ButtonType.OK);
        a.setTitle(title);
        a.setHeaderText(null);
        a.showAndWait();
    }
}
