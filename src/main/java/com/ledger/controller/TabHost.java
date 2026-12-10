package com.ledger.controller;

import com.ledger.model.Account;

import java.util.List;

/**
 * MainController（殼層）與各分頁控制器之間的溝通介面。
 * 分頁控制器只依賴此介面，不直接依賴 MainController，避免循環依賴；
 * 跨分頁的重新整理一律經由 host 轉發。
 */
public interface TabHost {

    void refreshVouchers();

    void refreshAccounts();

    void refreshPeriods();

    void refreshReports();

    void refreshAudits();

    /** 會計科目清單異動時，同步更新報表分頁的總分類帳科目選單。 */
    void setGlAccounts(List<Account> accounts);

    void setStatus(String text);

    String getOperator();

    void showInfo(String title, String msg);

    void showWarn(String title, String msg);

    void showError(String title, String msg);
}
