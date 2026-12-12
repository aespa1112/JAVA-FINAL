package com.ledger;

import javafx.fxml.FXML;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * C6：全域 FXML／controller 靜態接線檢查。
 *
 * <p>此環境無法啟動桌面 GUI，JavaFX 視覺啟動仍未驗證；本測試以靜態方式
 * 對 classpath {@code /fxml/*.fxml} 全部檔案（main、login、admin、
 * clientSelect 與各 tab）檢查：</p>
 * <ul>
 *   <li>{@code fx:controller} 類別存在；</li>
 *   <li>每個 {@code fx:id} 在 controller 有對應 {@code @FXML} 欄位
 *       （含繼承欄位），同一檔案內 {@code fx:id} 不得重複；</li>
 *   <li>{@code fx:include} 的 source 檔案存在且同在掃描範圍內，其
 *       {@code fx:id} 依 FXMLLoader 慣例對應 {@code <id>} 或
 *       {@code <id>Controller} 的 {@code @FXML} 欄位；</li>
 *   <li>每個事件處理屬性（{@code onAction="#handler"} 等 {@code on*}）
 *       在 controller 有對應方法，且為 public 或標註 {@code @FXML}、
 *       參數 0 個或 1 個（事件物件），符合 FXMLLoader 呼叫慣例；</li>
 *   <li>controller 若有 {@code initialize()}，須為 public 或標註
 *       {@code @FXML}（FXMLLoader 只呼叫此類方法）。</li>
 * </ul>
 *
 * <p>既有個別接線測試（TenantGrantAdminTest B2-05、DepreciationUsageTest
 * U08、FixedAssetTest F29）保留不刪，本測試為全域覆蓋。</p>
 */
public class FxmlWiringTest {

    private static final String FX_NS = "http://javafx.com/fxml/1";

    /** 預期必備的 FXML（缺任一即失敗，避免掃描範圍悄悄縮小）。 */
    private static final List<String> EXPECTED_FXML = List.of(
            "main.fxml", "login.fxml", "admin.fxml", "clientSelect.fxml",
            "voucher-tab.fxml", "account-tab.fxml", "period-tab.fxml",
            "report-tab.fxml", "search-tab.fxml", "audit-tab.fxml",
            "system-tab.fxml");

    /** 列出 classpath /fxml 下全部 .fxml 檔名（file 協定掃目錄；否則用預期清單逐一驗證存在）。 */
    private List<String> listFxmlFiles() throws Exception {
        URL dir = getClass().getResource("/fxml");
        assertNotNull(dir, "classpath 應有 /fxml 目錄");
        if ("file".equals(dir.getProtocol())) {
            Path path = Paths.get(dir.toURI());
            try (Stream<Path> stream = Files.list(path)) {
                List<String> names = stream
                        .map(p -> p.getFileName().toString())
                        .filter(n -> n.endsWith(".fxml"))
                        .sorted()
                        .toList();
                assertFalse(names.isEmpty(), "/fxml 目錄不應為空");
                return names;
            }
        }
        for (String name : EXPECTED_FXML) {
            assertNotNull(getClass().getResource("/fxml/" + name),
                    "classpath 應有 /fxml/" + name);
        }
        return EXPECTED_FXML;
    }

    private Document parseFxml(String name) throws Exception {
        try (InputStream in = getClass().getResourceAsStream("/fxml/" + name)) {
            assertNotNull(in, "classpath 應有 /fxml/" + name);
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            return factory.newDocumentBuilder().parse(in);
        }
    }

    /** controller（含父類別）全部 @FXML 欄位名。 */
    private Set<String> fxmlFieldNames(Class<?> controller) {
        Set<String> names = new HashSet<>();
        for (Class<?> c = controller; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (f.isAnnotationPresent(FXML.class)) {
                    names.add(f.getName());
                }
            }
        }
        return names;
    }

    /** controller（含父類別）全部方法，依名稱索引。 */
    private Map<String, List<Method>> methodsByName(Class<?> controller) {
        Map<String, List<Method>> map = new HashMap<>();
        for (Class<?> c = controller; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                map.computeIfAbsent(m.getName(), k -> new ArrayList<>()).add(m);
            }
        }
        return map;
    }

    private static boolean isFxmlCallable(Method m) {
        return Modifier.isPublic(m.getModifiers()) || m.isAnnotationPresent(FXML.class);
    }

    @Test
    @DisplayName("W01: 全部 FXML 的 fx:controller／fx:id／on* handler 與 controller 靜態接線一致")
    void testW01_AllFxmlWiring() throws Exception {
        List<String> files = listFxmlFiles();
        for (String expected : EXPECTED_FXML) {
            assertTrue(files.contains(expected),
                    "掃描範圍應含 " + expected + "，實際 " + files);
        }

        List<String> problems = new ArrayList<>();
        Map<String, int[]> coverage = new TreeMap<>(); // 檔名 -> [fx:id 數, handler 數]

        for (String file : files) {
            Document doc = parseFxml(file);
            Element root = doc.getDocumentElement();
            String controllerName = root.getAttributeNS(FX_NS, "controller");
            if (controllerName == null || controllerName.isBlank()) {
                problems.add(file + ": 缺 fx:controller");
                continue;
            }
            Class<?> controller;
            try {
                controller = Class.forName(controllerName.trim());
            } catch (ClassNotFoundException e) {
                problems.add(file + ": fx:controller 類別不存在 " + controllerName);
                continue;
            }
            Set<String> fields = fxmlFieldNames(controller);
            Map<String, List<Method>> methods = methodsByName(controller);

            // initialize() 若存在須可被 FXMLLoader 呼叫
            for (Method m : methods.getOrDefault("initialize", List.of())) {
                if (m.getParameterCount() == 0 && !isFxmlCallable(m)) {
                    problems.add(file + ": " + controller.getSimpleName()
                            + ".initialize() 非 public 且未標註 @FXML，FXMLLoader 不會呼叫");
                }
            }

            Set<String> seenIds = new HashSet<>();
            int idCount = 0;
            int handlerCount = 0;
            NodeList all = doc.getElementsByTagName("*");
            for (int i = 0; i < all.getLength(); i++) {
                Element el = (Element) all.item(i);
                boolean isInclude = FX_NS.equals(el.getNamespaceURI())
                        && "include".equals(el.getLocalName());
                String fxId = el.getAttributeNS(FX_NS, "id");
                if (fxId != null && !fxId.isBlank()) {
                    idCount++;
                    if (!seenIds.add(fxId)) {
                        problems.add(file + ": fx:id 重複 " + fxId);
                    }
                    if (isInclude) {
                        String source = el.getAttribute("source");
                        if (source == null || source.isBlank()
                                || !files.contains(source.trim())) {
                            problems.add(file + ": fx:include fx:id=" + fxId
                                    + " 的 source 不在掃描範圍內: " + source);
                        }
                        if (!fields.contains(fxId) && !fields.contains(fxId + "Controller")) {
                            problems.add(file + ": fx:include fx:id=" + fxId + " 在 "
                                    + controller.getSimpleName() + " 無對應 @FXML 欄位 "
                                    + fxId + " 或 " + fxId + "Controller");
                        }
                    } else if (!fields.contains(fxId)) {
                        problems.add(file + ": fx:id=" + fxId + " 在 "
                                + controller.getSimpleName() + " 無對應 @FXML 欄位");
                    }
                }
                NamedNodeMap attrs = el.getAttributes();
                for (int a = 0; a < attrs.getLength(); a++) {
                    Node attr = attrs.item(a);
                    String attrName = attr.getNodeName();
                    String value = attr.getNodeValue();
                    if (attrName.matches("on[A-Z][A-Za-z]*") && value != null
                            && value.startsWith("#")) {
                        handlerCount++;
                        String handler = value.substring(1).trim();
                        List<Method> candidates = methods.getOrDefault(handler, List.of());
                        boolean ok = candidates.stream().anyMatch(m ->
                                isFxmlCallable(m) && m.getParameterCount() <= 1);
                        if (!ok) {
                            problems.add(file + ": " + attrName + "=\"#" + handler
                                    + "\" 在 " + controller.getSimpleName()
                                    + " 無對應可呼叫方法（public 或 @FXML，參數 ≤1）");
                        }
                    }
                }
            }
            coverage.put(file, new int[]{idCount, handlerCount});
        }

        assertTrue(problems.isEmpty(),
                () -> "FXML 接線問題共 " + problems.size() + " 項：\n"
                        + String.join("\n", problems));
        // 覆蓋範圍下限：避免解析失效時空轉通過
        assertEquals(files.size(), coverage.size(), "每個 FXML 皆應完成檢查");
        int totalIds = coverage.values().stream().mapToInt(v -> v[0]).sum();
        int totalHandlers = coverage.values().stream().mapToInt(v -> v[1]).sum();
        assertTrue(totalIds >= 150, "fx:id 總數應 ≥150，實際 " + totalIds
                + "，各檔 " + coverage.keySet());
        assertTrue(totalHandlers >= 80, "handler 總數應 ≥80，實際 " + totalHandlers);
    }
}
