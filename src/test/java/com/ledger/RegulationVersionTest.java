package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.exception.BusinessException;
import com.ledger.policy.ClosingPolicy;
import com.ledger.policy.RetentionPolicy;
import com.ledger.policy.TaxPolicy;
import com.ledger.dao.RegulationVersionDao.RegulationChangeType;
import com.ledger.service.RegulationVersionService;
import com.ledger.service.RegulationVersionService.TransitionDetails;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P1-06 法規版本管理測試：查詢現行版本、CHECKER 登記新版本（舊版保留）、
 * 非 CHECKER／理由空白拒絕、Policy 物件法規版本綁定。
 *
 * <p>測試資料庫獨立（data/test_regulation_version.db），每個測試皆重建全新
 * 資料庫（含 schema.sql 法規版本種子：四部法規 v1，商業會計處理準則另有
 * R 批 v16 登記之 v2——2026-07-03 修正，2028-01-01 施行）。</p>
 */
public class RegulationVersionTest {

    private static final String TEST_DB_PATH = "data/test_regulation_version.db";

    private RegulationVersionService service;

    /** P4 結構化過渡欄位（測試資料，官方來源明示為測試用、非真實公告）。 */
    private static TransitionDetails details() {
        return new TransitionDetails(2026, RegulationChangeType.AMENDMENT,
                "測試用官方來源（測試資料，非真實公告文號）");
    }

    @BeforeEach
    void setUp() throws Exception {
        DbManager.closeCurrent();
        Path testDb = Paths.get(TEST_DB_PATH);
        Files.deleteIfExists(testDb);
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-wal"));
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-shm"));

        SessionContext.clear();
        System.setProperty("ledger.test", "true");
        SessionContext.enableTestIdentityProvider("Amy");
        DbManager.switchDatabase(TEST_DB_PATH);

        service = new RegulationVersionService();
    }

    @AfterEach
    void tearDown() {
        SessionContext.clear();
        DbManager.closeCurrent();
    }

    @Test
    @DisplayName("P1-06/R: 種子現行版本——處理準則為 v2（2026-07-03 修正登記），其餘三部 v1")
    void seededCurrentVersionsAreV1() {
        for (String name : RegulationVersionService.KNOWN_REGULATIONS) {
            var current = service.currentVersion(name);
            assertTrue(current.isPresent(), name);
            // currentVersion 取生效日最晚者：v2 生效日 2028-01-01，登記後
            // 即為現行標籤（2028 施行前亦同；標籤不驅動程式邏輯）
            boolean standards = "商業會計處理準則".equals(name);
            assertEquals(standards ? "v2" : "v1", current.get().version(), name);
            assertEquals(2026, current.get().applicableYear(), name);
            assertEquals(standards ? 2 : 1, service.listHistory(name).size(), name);
        }
        assertEquals(4, service.listAllCurrent().size());
        assertEquals("v1", service.currentVersionString("商業會計法"));
        // 未登記的法規：查無現行版本，字串版回傳 null，不得以 "v1" 掩蓋未登記狀態
        assertTrue(service.currentVersion("不存在的法規").isEmpty());
        assertNull(service.currentVersionString("不存在的法規"));
    }

    @Test
    @DisplayName("P1-06: CHECKER 登記新版本成功，舊版保留為歷史，現行版本隨之更新")
    void checkerRegistersNewVersion() {
        // 種子已含處理準則 v2（R 批），本測試登記 v3；生效日晚於 v2 之
        // 2028-01-01，登記後為現行版本
        var v3 = service.registerNewVersion("Bob", "商業會計處理準則", "v3",
                LocalDate.of(2029, 1, 1), details(), "v3",
                "測試用登記：依官方公告本文登記（本測試不代表真實修正內容）");
        assertEquals("v3", v3.version());
        assertEquals("商業會計處理準則", v3.regulationName());

        assertEquals("v3", service.currentVersion("商業會計處理準則").orElseThrow().version());
        // 舊版保留：歷史共 3 筆，v2（種子）與 v1 仍在
        var history = service.listHistory("商業會計處理準則");
        assertEquals(3, history.size());
        assertEquals("v3", history.get(0).version());
        assertEquals("v2", history.get(1).version());
        assertEquals("v1", history.get(2).version());
        // 其他法規不受影響
        assertEquals("v1", service.currentVersion("商業會計法").orElseThrow().version());
        assertEquals(4, service.listAllCurrent().size());
    }

    @Test
    @DisplayName("P1-06: 非 CHECKER 不得登記新版本（MAKER／AUDITOR／ADMIN 皆拒絕）")
    void nonCheckerCannotRegister() {
        for (String operator : new String[]{"Amy", "Charlie", "Admin"}) {
            assertThrows(BusinessException.class, () ->
                    service.registerNewVersion(operator, "營業稅法", "v2",
                            LocalDate.of(2026, 7, 3), details(), "v2", "測試用理由"), operator);
        }
        assertEquals("v1", service.currentVersion("營業稅法").orElseThrow().version());
    }

    @Test
    @DisplayName("P1-06: 登記新版本理由必填；重複版本拒絕；欄位空白拒絕")
    void registerValidation() {
        assertThrows(BusinessException.class, () ->
                service.registerNewVersion("Bob", "營業稅法", "v2",
                        LocalDate.of(2026, 7, 3), details(), "v2", "   "));
        assertThrows(BusinessException.class, () ->
                service.registerNewVersion("Bob", "營業稅法", "v2",
                        LocalDate.of(2026, 7, 3), details(), "v2", null));
        assertThrows(BusinessException.class, () ->
                service.registerNewVersion("Bob", "", "v2",
                        LocalDate.of(2026, 7, 3), details(), "v2", "理由"));
        assertThrows(BusinessException.class, () ->
                service.registerNewVersion("Bob", "營業稅法", "v2",
                        null, details(), "v2", "理由"));

        service.registerNewVersion("Bob", "營業稅法", "v2",
                LocalDate.of(2026, 7, 3), details(), "v2", "測試用理由");
        // 同一法規同一版本重複登記拒絕（UNIQUE 約束）
        assertThrows(BusinessException.class, () ->
                service.registerNewVersion("Bob", "營業稅法", "v2",
                        LocalDate.of(2026, 7, 4), details(), "v2", "重複登記"));
    }

    @Test
    @DisplayName("P1-06: Policy 物件綁定法規版本（預設 v1；既有建構子委派 v1；可指定新版）")
    void policyRegulationVersionBinding() {
        assertEquals("v1", TaxPolicy.DEFAULT.regulationVersion());
        assertEquals("v1", new TaxPolicy(TaxPolicy.VAT_RATE, TaxPolicy.GROSS_DIVISOR,
                TaxPolicy.VAT_NUMERATOR, TaxPolicy.SCALE, TaxPolicy.ROUNDING).regulationVersion());
        assertEquals("v2", new TaxPolicy(TaxPolicy.VAT_RATE, TaxPolicy.GROSS_DIVISOR,
                TaxPolicy.VAT_NUMERATOR, TaxPolicy.SCALE, TaxPolicy.ROUNDING, "v2").regulationVersion());
        assertEquals("v1", TaxPolicy.forRate(new BigDecimal("0.05")).regulationVersion());
        assertThrows(IllegalArgumentException.class, () -> new TaxPolicy(TaxPolicy.VAT_RATE,
                TaxPolicy.GROSS_DIVISOR, TaxPolicy.VAT_NUMERATOR, TaxPolicy.SCALE,
                RoundingMode.HALF_UP, "  "));

        assertEquals("v1", RetentionPolicy.DEFAULT.regulationVersion());
        assertEquals("v1", new RetentionPolicy(Map.of("VOUCHER", 5)).regulationVersion());
        assertEquals("v2", new RetentionPolicy(Map.of("VOUCHER", 5), "v2").regulationVersion());
        assertThrows(IllegalArgumentException.class, () -> new RetentionPolicy(Map.of("VOUCHER", 5), null));

        assertEquals("v1", ClosingPolicy.DEFAULT.regulationVersion());
        assertEquals("v1", new ClosingPolicy(12, 11, "CLOSED", "DRAFT", "POSTED").regulationVersion());
        assertEquals("v2", new ClosingPolicy(12, 11, "CLOSED", "DRAFT", "POSTED", "v2").regulationVersion());
        // 綁定版本不影響既有計算語意
        assertEquals(5, new RetentionPolicy(Map.of("VOUCHER", 5), "v2").retentionYears("VOUCHER"));
        assertTrue(new ClosingPolicy(12, 11, "CLOSED", "DRAFT", "POSTED", "v2").monthRequiresPriorClose(11));
        assertFalse(new ClosingPolicy(12, 11, "CLOSED", "DRAFT", "POSTED", "v2").monthRequiresPriorClose(12));
    }

    @Test
    @DisplayName("P4-01: 結構化過渡欄位登記與讀回——異動類型／適用年度／官方來源可解析，自由文字保留")
    void structuredTransitionRegistration() {
        var v2 = service.registerNewVersion("Bob", "營業稅法", "v2",
                LocalDate.of(2027, 1, 1),
                new TransitionDetails(2027, RegulationChangeType.INTERPRETATION,
                        "測試用公告文號（測試資料）"),
                "v2", "依官方公告本文登記之過渡說明（測試）");
        assertTrue(v2.structuredTransition());
        assertEquals(RegulationChangeType.INTERPRETATION, v2.changeType());
        assertEquals("測試用公告文號（測試資料）", v2.sourceReference());
        assertEquals(2027, v2.applicableYear(), "適用年度同步寫入既有欄位");
        assertEquals("依官方公告本文登記之過渡說明（測試）", v2.transitionNoteText(),
                "自由文字說明不含結構化前綴");

        // 歷史讀回同樣可解析；舊版 v1 仍為非結構化原文
        var history = service.listHistory("營業稅法");
        assertEquals(2, history.size());
        assertTrue(history.get(0).structuredTransition());
        assertEquals(RegulationChangeType.INTERPRETATION, history.get(0).changeType());
        assertFalse(history.get(1).structuredTransition(), "種子 v1 為舊紀錄");
        assertNull(history.get(1).changeType());
        assertNull(history.get(1).sourceReference());
        assertEquals(history.get(1).transitionNote(), history.get(1).transitionNoteText(),
                "舊紀錄原文完整保留可讀");
        assertTrue(history.get(1).transitionNoteText().contains("已依官方本文登記為該準則 v2"),
                "新鮮庫 v1 種子敘述為已登記 v2 之事實（R 批）");
    }

    @Test
    @DisplayName("R-01: 商業會計處理準則 v2 登記內容——生效日／適用年度／結構化欄位／官方來源")
    void standardsV2RegistrationContent() {
        var v2 = service.currentVersion("商業會計處理準則").orElseThrow();
        assertEquals("v2", v2.version());
        assertEquals(LocalDate.of(2028, 1, 1), v2.effectiveDate(), "2028-01-01 施行");
        assertEquals(2026, v2.applicableYear(), "自願自 2026 會計年度提前適用");
        assertEquals("v2", v2.policyVersion());
        assertTrue(v2.structuredTransition());
        assertEquals(RegulationChangeType.AMENDMENT, v2.changeType());
        assertEquals("經濟部經商字第11568001020號令；全國法規資料庫 pcode=J0080010",
                v2.sourceReference());
        String text = v2.transitionNoteText();
        assertTrue(text.contains("第15、25、26、33～35、45條"), text);
        assertTrue(text.contains("合約資產") && text.contains("合約負債"), text);
        assertTrue(text.contains("不驅動程式邏輯"), "明示標籤不驅動程式邏輯");
        // v1 保留為歷史、非結構化原文
        var history = service.listHistory("商業會計處理準則");
        assertEquals(2, history.size());
        assertEquals("v1", history.get(1).version());
        assertFalse(history.get(1).structuredTransition());
    }

    @Test
    @DisplayName("P4-02: 結構化欄位驗證——缺異動類型／適用年度不合／官方來源空白皆拒絕，現行版本不變")
    void structuredTransitionValidation() {
        assertThrows(BusinessException.class, () ->
                service.registerNewVersion("Bob", "營業稅法", "v2",
                        LocalDate.of(2027, 1, 1), null, "v2", "理由"));
        assertThrows(BusinessException.class, () ->
                service.registerNewVersion("Bob", "營業稅法", "v2",
                        LocalDate.of(2027, 1, 1),
                        new TransitionDetails(2027, null, "來源"), "v2", "理由"));
        assertThrows(BusinessException.class, () ->
                service.registerNewVersion("Bob", "營業稅法", "v2",
                        LocalDate.of(2027, 1, 1),
                        new TransitionDetails(null, RegulationChangeType.AMENDMENT, "來源"),
                        "v2", "理由"));
        assertThrows(BusinessException.class, () ->
                service.registerNewVersion("Bob", "營業稅法", "v2",
                        LocalDate.of(2027, 1, 1),
                        new TransitionDetails(1800, RegulationChangeType.AMENDMENT, "來源"),
                        "v2", "理由"));
        assertThrows(BusinessException.class, () ->
                service.registerNewVersion("Bob", "營業稅法", "v2",
                        LocalDate.of(2027, 1, 1),
                        new TransitionDetails(2200, RegulationChangeType.AMENDMENT, "來源"),
                        "v2", "理由"));
        assertThrows(BusinessException.class, () ->
                service.registerNewVersion("Bob", "營業稅法", "v2",
                        LocalDate.of(2027, 1, 1),
                        new TransitionDetails(2027, RegulationChangeType.AMENDMENT, "  "),
                        "v2", "理由"));
        assertThrows(BusinessException.class, () ->
                service.registerNewVersion("Bob", "營業稅法", "v2",
                        LocalDate.of(2027, 1, 1),
                        new TransitionDetails(2027, RegulationChangeType.AMENDMENT, null),
                        "v2", "理由"));
        assertEquals("v1", service.currentVersion("營業稅法").orElseThrow().version(),
                "驗證拒絕不登記、現行版本不變");
        assertEquals(1, service.listHistory("營業稅法").size());
    }
}
