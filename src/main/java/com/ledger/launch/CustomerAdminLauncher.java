package com.ledger.launch;

import com.ledger.DeploymentUnit;
import com.ledger.Launcher;

/**
 * 客戶伺服器後台 fat jar 入口（Batch AZ）：Manifest Main-Class 不得繼承
 * JavaFX Application，故以本 wrapper 固定單元後分派至
 * {@link DeploymentUnit#CUSTOMER_ADMIN} 的入口類別。
 */
public final class CustomerAdminLauncher {

    private CustomerAdminLauncher() {
    }

    public static void main(String[] args) throws Exception {
        Launcher.launchUnit(DeploymentUnit.CUSTOMER_ADMIN, args);
    }
}
