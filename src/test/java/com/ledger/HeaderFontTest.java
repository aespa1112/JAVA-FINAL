package com.ledger;

import com.ledger.util.HeaderFont;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * HeaderFont 選擇邏輯單元測試（純函式，不啟動 JavaFX toolkit）：
 * JavaFX CSS 字型鏈只取第一順位、缺席不 fallback（2026-12-22 實測），
 * 故表頭字型改由程式偵測實際存在者注入。
 */
public class HeaderFontTest {

    @Test
    @DisplayName("HF-01: 微軟正黑體存在時優先選它（Windows）")
    void jhengHeiFirst() {
        assertEquals("Microsoft JhengHei",
                HeaderFont.choose(Set.of("Noto Sans CJK TC", "Microsoft JhengHei", "PingFang TC"))
                        .orElseThrow());
    }

    @Test
    @DisplayName("HF-02: 無正黑體時落 Noto Sans CJK TC（Linux）")
    void fallsToNoto() {
        assertEquals("Noto Sans CJK TC",
                HeaderFont.choose(Set.of("DejaVu Sans", "Noto Sans CJK TC", "PingFang TC"))
                        .orElseThrow());
    }

    @Test
    @DisplayName("HF-03: 僅蘋方時選 PingFang TC（macOS）")
    void fallsToPingFang() {
        assertEquals("PingFang TC",
                HeaderFont.choose(List.of("Helvetica", "PingFang TC")).orElseThrow());
    }

    @Test
    @DisplayName("HF-04: 三者皆無或空集合回 empty（不注入，維持 CSS 預設）")
    void noneAvailable() {
        assertTrue(HeaderFont.choose(Set.of("DejaVu Sans", "Liberation Sans")).isEmpty());
        assertTrue(HeaderFont.choose(Set.of()).isEmpty());
        assertTrue(HeaderFont.choose(null).isEmpty());
    }

    @Test
    @DisplayName("HF-05: 家族名稱不分大小寫比對，回傳正規名稱")
    void caseInsensitive() {
        assertEquals("Microsoft JhengHei",
                HeaderFont.choose(Set.of("microsoft jhenghei")).orElseThrow());
    }

    @Test
    @DisplayName("HF-06: 注入 CSS 只覆寫表頭 label 字型")
    void stylesheetContent() {
        String css = HeaderFont.stylesheet("Noto Sans CJK TC");
        assertTrue(css.contains(".table-view .column-header .label"));
        assertTrue(css.contains("-fx-font-family: \"Noto Sans CJK TC\""));
    }
}
