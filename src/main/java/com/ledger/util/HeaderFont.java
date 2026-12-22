package com.ledger.util;

import javafx.scene.Scene;
import javafx.scene.text.Font;
import javafx.stage.Stage;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * 表格表頭中文字型偵測與注入（AC 批）。
 *
 * 背景（2026-12-22 實測）：JavaFX CSS 的 -fx-font-family 只取字型鏈第一順位，
 * 該字型不存在時解析為無 CJK 的 System，不跳到鏈上第二順位，CSS fallback 鏈
 * 形同虛設。因此改由程式在啟動時偵測實際存在的字型，選第一個命中的注入
 * 動態 stylesheet，覆寫 style.css 的表頭預設。
 *
 * 範圍僅表格表頭（.table-view .column-header .label）；內文字型不在本批。
 */
public final class HeaderFont {

    /** 候選 CJK 字型，依序優先：Windows 微軟正黑體 → Linux Noto → macOS 蘋方。 */
    static final List<String> CANDIDATES = List.of(
            "Microsoft JhengHei",
            "Noto Sans CJK TC",
            "PingFang TC");

    private HeaderFont() {
    }

    /**
     * 純函式：自可用字型家族集合中依候選順序選第一個存在者（不分大小寫比對，
     * 回傳候選的正規名稱）；皆不存在回傳 empty。
     */
    public static Optional<String> choose(Collection<String> families) {
        if (families == null || families.isEmpty()) {
            return Optional.empty();
        }
        for (String candidate : CANDIDATES) {
            for (String family : families) {
                if (family != null && family.equalsIgnoreCase(candidate)) {
                    return Optional.of(candidate);
                }
            }
        }
        return Optional.empty();
    }

    /** 純函式：產生覆寫表頭字型的 CSS 文字。 */
    public static String stylesheet(String fontFamily) {
        return ".table-view .column-header .label { -fx-font-family: \""
                + fontFamily + "\"; }";
    }

    /**
     * 啟動時安裝：偵測字型後，對主視窗目前與之後切換的每個 Scene 注入動態
     * stylesheet（data URI）。須注入 Scene root 的 stylesheets 並附加在其後：
     * JavaFX CSS 優先級 root stylesheet 高於 Scene stylesheet，注入 Scene 層
     * 會被 FXML 載入的 style.css 蓋過（2026-12-22 harness 實測表頭仍 System）。
     * 三個候選皆不存在時不注入，維持 style.css 預設（表頭可能豆腐字，揭露）。
     * 對話框等另開的 Stage 不在此涵蓋範圍。
     */
    public static void install(Stage stage) {
        Optional<String> chosen = choose(Font.getFamilies());
        if (chosen.isEmpty()) {
            return;
        }
        String uri = "data:text/css;base64," + Base64.getEncoder()
                .encodeToString(stylesheet(chosen.get()).getBytes(StandardCharsets.UTF_8));
        apply(stage.getScene(), uri);
        stage.sceneProperty().addListener((obs, oldScene, newScene) -> apply(newScene, uri));
    }

    private static void apply(Scene scene, String uri) {
        if (scene == null) {
            return;
        }
        applyRoot(scene, uri);
        scene.rootProperty().addListener((obs, oldRoot, newRoot) -> applyRoot(scene, uri));
    }

    private static void applyRoot(Scene scene, String uri) {
        if (scene.getRoot() != null && !scene.getRoot().getStylesheets().contains(uri)) {
            scene.getRoot().getStylesheets().add(uri);
        }
    }
}
