package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.config.TenantSecurityService;
import com.ledger.controller.AdminController;
import com.ledger.exception.BusinessException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * B2（2026-12-12）：per-user 租戶授權管理（service 層＋Admin UI 接線）。
 *
 * <p>涵蓋：registerTenant 僅 ADMIN、註冊自動核發操作者個人授權且不做
 * blanket seed grants、列表查詢僅 ADMIN、停用租戶重新註冊可重新啟用，
 * 以及 admin.fxml 的 fx:id／onAction 與 AdminController 欄位／方法
 * 靜態對應（JavaFX 視窗本身無法在此環境開啟驗證，僅做接線檢查）。</p>
 */
public class TenantGrantAdminTest {

    @BeforeEach
    void setUp() throws Exception {
        System.setProperty("ledger.test", "true");
        SessionContext.clear();
        DbManager.clearCurrentTenant();
        DbManager.closeAllTenants();
        TenantSecurityService.resetForTest();
        Path auth = Paths.get(TenantSecurityService.AUTH_DB_PATH);
        Files.deleteIfExists(auth);
        Files.deleteIfExists(Paths.get(auth + "-wal"));
        Files.deleteIfExists(Paths.get(auth + "-shm"));
        TenantSecurityService.initDb();
        SessionContext.enableTestIdentityProvider("Admin");
    }

    @AfterEach
    void tearDown() {
        SessionContext.clear();
        SessionContext.disableTestIdentityProvider();
        DbManager.clearCurrentTenant();
        DbManager.closeAllTenants();
    }

    @Test
    @DisplayName("B2-01 registerTenant 僅 ADMIN 可執行，非 ADMIN 註冊被拒且租戶未建立")
    void registerTenantAdminOnly() {
        for (String op : List.of("Amy", "Bob", "Charlie")) {
            assertThrows(BusinessException.class,
                    () -> TenantSecurityService.registerTenant("b2_tenant", "n", op),
                    op + " 不得註冊租戶");
        }
        assertFalse(TenantSecurityService.isRegisteredTenant("b2_tenant"));
    }

    @Test
    @DisplayName("B2-02 ADMIN 註冊租戶自動取得個人授權，其他使用者不自動授權（無 blanket seed）")
    void registerTenantAutoGrantsOperatorOnly() {
        String canonical = TenantSecurityService.registerTenant("B2_Tenant", "測試租戶", "Admin");
        assertEquals("b2_tenant", canonical);
        assertTrue(TenantSecurityService.isRegisteredTenant("b2_tenant"));
        assertTrue(TenantSecurityService.isAuthorized("b2_tenant"));
        assertTrue(TenantSecurityService.isUserGranted("admin", "b2_tenant"),
                "註冊者（ADMIN）應自動取得個人授權");
        assertFalse(TenantSecurityService.isUserGranted("amy", "b2_tenant"),
                "其他使用者不得自動取得授權");
        assertFalse(TenantSecurityService.isUserGranted("bob", "b2_tenant"));
        assertEquals(List.of(), TenantSecurityService.listUserTenants("amy", "Admin"));
    }

    @Test
    @DisplayName("B2-03 授權列表查詢僅 ADMIN；核發／撤銷即時反映於列表")
    void grantListsAdminOnlyAndReflectChanges() {
        TenantSecurityService.registerTenant("b2_list", "n", "Admin");
        TenantSecurityService.grantUser("amy", "b2_list", "Admin");

        List<TenantSecurityService.TenantRegistration> regs =
                TenantSecurityService.listTenantRegistrations("Admin");
        assertTrue(regs.stream().anyMatch(r -> r.tenantId().equals("b2_list") && r.enabled()));

        List<TenantSecurityService.UserGrant> grants =
                TenantSecurityService.listAllUserGrants("Admin");
        assertTrue(grants.stream().anyMatch(g -> g.username().equals("amy")
                && g.tenantId().equals("b2_list") && g.grantedBy().equals("Admin")));
        assertEquals(List.of("b2_list"), TenantSecurityService.listUserTenants("amy", "Admin"));

        for (String op : List.of("Amy", "Bob", "Charlie")) {
            assertThrows(BusinessException.class,
                    () -> TenantSecurityService.listTenantRegistrations(op));
            assertThrows(BusinessException.class,
                    () -> TenantSecurityService.listAllUserGrants(op));
            assertThrows(BusinessException.class,
                    () -> TenantSecurityService.listUserTenants("amy", op));
        }

        TenantSecurityService.revokeUser("amy", "b2_list", "Admin");
        assertEquals(List.of(), TenantSecurityService.listUserTenants("amy", "Admin"));
        assertTrue(TenantSecurityService.listAllUserGrants("Admin").stream()
                .noneMatch(g -> g.username().equals("amy") && g.tenantId().equals("b2_list")));
    }

    @Test
    @DisplayName("B2-04 已停用租戶重新註冊可重新啟用並恢復操作者授權")
    void reregisterDisabledTenantReenables() {
        TenantSecurityService.registerTenant("b2_re", "n", "Admin");
        TenantSecurityService.revoke("b2_re", "Admin");
        assertFalse(TenantSecurityService.isAuthorized("b2_re"));
        assertTrue(TenantSecurityService.isRegisteredTenant("b2_re"),
                "停用後仍為已註冊租戶（路徑閘門仍管制）");
        TenantSecurityService.registerTenant("b2_re", "重新啟用", "Admin");
        assertTrue(TenantSecurityService.isAuthorized("b2_re"));
        assertTrue(TenantSecurityService.isUserAuthorized("admin", "b2_re"));
    }

    @Test
    @DisplayName("B2-06 低階 grant/revoke 僅 ADMIN（D 批補角色檢查），非 ADMIN 被拒且狀態不變")
    void lowLevelGrantRevokeAdminOnly() {
        for (String op : List.of("Amy", "Bob", "Charlie")) {
            assertThrows(BusinessException.class,
                    () -> TenantSecurityService.grant("b2_low", "n", op),
                    op + " 不得直接寫入 tenant_acl");
        }
        assertFalse(TenantSecurityService.isRegisteredTenant("b2_low"),
                "非 ADMIN grant 被拒後租戶不得建立");

        TenantSecurityService.grant("b2_low", "n", "Admin");
        assertTrue(TenantSecurityService.isAuthorized("b2_low"));

        for (String op : List.of("Amy", "Bob", "Charlie")) {
            assertThrows(BusinessException.class,
                    () -> TenantSecurityService.revoke("b2_low", op),
                    op + " 不得直接停用 tenant_acl");
        }
        assertTrue(TenantSecurityService.isAuthorized("b2_low"),
                "非 ADMIN revoke 被拒後租戶應仍啟用");

        TenantSecurityService.revoke("b2_low", "Admin");
        assertFalse(TenantSecurityService.isAuthorized("b2_low"));
    }

    @Test
    @DisplayName("B2-05 admin.fxml fx:id／onAction 與 AdminController 靜態接線一致")
    void adminFxmlWiring() throws Exception {
        String fxml;
        try (InputStream in = getClass().getResourceAsStream("/fxml/admin.fxml")) {
            assertNotNull(in, "classpath 應有 /fxml/admin.fxml");
            fxml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        // 租戶授權 UI 元件與 handler 必須存在。
        for (String id : List.of("tenantUsername", "tenantIdField", "tenantNote", "tenantGrantList")) {
            assertTrue(fxml.contains("fx:id=\"" + id + "\""), "admin.fxml 缺 fx:id " + id);
        }
        for (String handler : List.of("onRegisterTenant", "onGrantTenantUser", "onRevokeTenantUser",
                "onListUserTenants", "onListAllTenantGrants")) {
            assertTrue(fxml.contains("onAction=\"#" + handler + "\""),
                    "admin.fxml 缺 onAction " + handler);
        }
        // 全部 fx:id 皆有對應 controller 欄位、全部 onAction 皆有對應公開方法。
        Set<String> fieldNames = new HashSet<>();
        for (Field f : AdminController.class.getDeclaredFields()) {
            fieldNames.add(f.getName());
        }
        Matcher idMatcher = Pattern.compile("fx:id=\"([^\"]+)\"").matcher(fxml);
        while (idMatcher.find()) {
            assertTrue(fieldNames.contains(idMatcher.group(1)),
                    "fx:id 無對應欄位: " + idMatcher.group(1));
        }
        Set<String> methodNames = new HashSet<>();
        for (Method m : AdminController.class.getMethods()) {
            methodNames.add(m.getName());
        }
        Matcher actionMatcher = Pattern.compile("onAction=\"#([^\"]+)\"").matcher(fxml);
        int actions = 0;
        while (actionMatcher.find()) {
            actions++;
            assertTrue(methodNames.contains(actionMatcher.group(1)),
                    "onAction 無對應方法: " + actionMatcher.group(1));
        }
        assertTrue(actions >= 10, "應檢查到全部按鈕 handler，實際 " + actions);
    }

    @Test
    @DisplayName("B2-07 listUserTenants 單參數版已收斂為內部實作，僅 ADMIN 版對外")
    void listUserTenantsSingleArgNotPublic() {
        assertThrows(NoSuchMethodException.class,
                () -> TenantSecurityService.class.getMethod("listUserTenants", String.class),
                "無角色檢查的單參數 listUserTenants 不得為 public");
        for (String op : List.of("Amy", "Bob", "Charlie")) {
            assertThrows(BusinessException.class,
                    () -> TenantSecurityService.listUserTenants("amy", op));
        }
    }

    @Test
    @DisplayName("Q04 全新授權庫種子僅 demo／client_a，tenant_alpha／beta 不入正式種子")
    void freshSeedExcludesTestTenants() {
        // setUp 已刪除並重建全新 tenant_auth.db 後 initDb
        assertEquals(List.of("demo", "client_a"),
                TenantSecurityService.defaultSeedTenantIds());
        assertTrue(TenantSecurityService.isRegisteredTenant("demo"));
        assertTrue(TenantSecurityService.isRegisteredTenant("client_a"));
        assertFalse(TenantSecurityService.isRegisteredTenant("tenant_alpha"),
                "tenant_alpha 不得再由正式種子註冊");
        assertFalse(TenantSecurityService.isRegisteredTenant("tenant_beta"),
                "tenant_beta 不得再由正式種子註冊");
        assertFalse(TenantSecurityService.isAuthorized("tenant_alpha"));
        assertFalse(TenantSecurityService.isAuthorized("tenant_beta"));
        // 明確 grant 後才授權（測試租戶改走此路徑）
        TenantSecurityService.grant("tenant_alpha", "test tenant", "Admin");
        assertTrue(TenantSecurityService.isAuthorized("tenant_alpha"));
    }
}
