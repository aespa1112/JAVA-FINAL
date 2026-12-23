package com.ledger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ledger.exception.BusinessException;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.service.SignatureImageService.VerificationStatus;
import com.ledger.service.SignatureImageService.VoucherSignatureView;
import com.ledger.service.VoucherPdfExportService;
import com.ledger.service.VoucherService.Signature;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.Inflater;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;

/**
 * Batch AD 傳票列印 PDF：結構（header/xref/頁數）、內容文字萃取、
 * 草稿/作廢拒絕、簽名圖嵌入與無圖路徑、金額格式化、多頁。
 * PDF 為手寫最小產生器（零新依賴），中文字型為 Adobe 標準 CJK
 * 參照（MSung-Light／UniCNS-UCS2-H）＋ToUnicode，萃取以
 * 解壓內容串流後解碼 UTF-16BE hex 字串核對。
 */
class VoucherPdfExportTest {

    private static Voucher postedVoucher(int entryCount) {
        List<VoucherEntry> entries = new ArrayList<>();
        for (int i = 1; i <= entryCount; i++) {
            boolean debit = i % 2 == 1;
            entries.add(new VoucherEntry((long) i, 1L, i, 100L + i,
                    debit ? "辦公用品採購" : "應付帳款沖銷",
                    debit ? 123456L : 0L, debit ? 0L : 123456L,
                    debit ? "6101" : "2101", debit ? "辦公費" : "應付帳款"));
        }
        return new Voucher(1L, 1L, "V20261222001", "2026-12-22",
                "十二月辦公用品採購", "轉帳傳票", "範例科技有限公司", "NORMAL",
                "POSTED", "maker01", "checker01",
                null, null, null, null, null, null,
                null, "2026-12-22 09:00:00", "2026-12-22 10:00:00", entries);
    }

    private static List<Signature> signatures() {
        return List.of(
                new Signature(1L, 1L, "maker01", "PREPARER", "2026-12-22 09:00:00"),
                new Signature(2L, 1L, "checker01", "REVIEWER", "2026-12-22 10:00:00"),
                new Signature(3L, 1L, "boss01", "APPROVER", "2026-12-22 11:00:00"));
    }

    private static VoucherSignatureView noImage(String role, String name) {
        return new VoucherSignatureView(role, name, false, null, null, null, null,
                null, VerificationStatus.NOT_SET, "未設定簽名圖檔");
    }

    private static List<VoucherSignatureView> noImages() {
        return List.of(noImage("PREPARER", "maker01"), noImage("REVIEWER", "checker01"));
    }

    private static String inflatedStreams(byte[] pdf) throws Exception {
        String raw = new String(pdf, StandardCharsets.ISO_8859_1);
        StringBuilder sb = new StringBuilder();
        Matcher m = Pattern.compile("(?<!end)stream\n").matcher(raw);
        while (m.find()) {
            int start = m.end();
            int end = raw.indexOf("\nendstream", start);
            byte[] data = raw.substring(start, end).getBytes(StandardCharsets.ISO_8859_1);
            try {
                Inflater inflater = new Inflater();
                inflater.setInput(data);
                byte[] buf = new byte[65536];
                int n = inflater.inflate(buf);
                inflater.end();
                if (n > 0) {
                    sb.append(new String(buf, 0, n, StandardCharsets.US_ASCII)).append('\n');
                }
            } catch (Exception ignored) {
                // 非 Flate 串流（如 JPEG DCTDecode）跳過
            }
        }
        return sb.toString();
    }

    private static String extractCjkText(byte[] pdf) throws Exception {
        String content = inflatedStreams(pdf);
        StringBuilder sb = new StringBuilder();
        Matcher m = Pattern.compile("<([0-9A-F]+)> Tj").matcher(content);
        while (m.find()) {
            String hex = m.group(1);
            for (int i = 0; i + 4 <= hex.length(); i += 4) {
                sb.append((char) Integer.parseInt(hex.substring(i, i + 4), 16));
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    @Test
    void ad01_pdfStructureAndXrefValid() throws Exception {
        byte[] pdf = VoucherPdfExportService.renderPdf(postedVoucher(2), signatures(), noImages());
        String raw = new String(pdf, StandardCharsets.ISO_8859_1);
        assertTrue(raw.startsWith("%PDF-1.4"), "PDF header");
        assertTrue(raw.trim().endsWith("%%EOF"), "PDF EOF");
        assertEquals(1, countOccurrences(raw, "/Type /Page /Parent"), "單頁");
        assertTrue(raw.contains("/MSung-Light") && raw.contains("/UniCNS-UCS2-H"),
                "Adobe 標準 CJK 字型參照");
        assertTrue(raw.contains("/ToUnicode"), "ToUnicode CMap");
        int xrefPos = Integer.parseInt(
                raw.substring(raw.lastIndexOf("startxref") + 9).trim().split("\\s+")[0]);
        assertTrue(raw.startsWith("xref", xrefPos), "startxref 指向 xref");
        String[] lines = raw.substring(xrefPos).split("\n");
        int count = Integer.parseInt(lines[1].trim().split("\\s+")[1]);
        for (int i = 1; i < count; i++) {
            int offset = Integer.parseInt(lines[2 + i].substring(0, 10));
            assertTrue(raw.startsWith(i + " 0 obj", offset),
                    "xref 偏移 " + i + " 應指向物件開頭");
        }
    }

    @Test
    void ad02_contentTextExtractable() throws Exception {
        byte[] pdf = VoucherPdfExportService.renderPdf(postedVoucher(2), signatures(), noImages());
        String text = extractCjkText(pdf);
        assertTrue(text.contains("範例科技有限公司"), "公司名稱快照");
        assertTrue(text.contains("轉帳傳票"), "傳票名稱");
        assertTrue(text.contains("傳票號碼：V20261222001"), "傳票號碼");
        assertTrue(text.contains("傳票日期：2026-12-22"), "傳票日期");
        assertTrue(text.contains("摘要：十二月辦公用品採購"), "摘要");
        assertTrue(text.contains("辦公費") && text.contains("應付帳款"), "科目名稱");
        assertTrue(text.contains("辦公用品採購"), "明細摘要");
        assertTrue(text.contains("合計"), "借貸合計列");
        assertTrue(text.contains("制單：maker01"), "制單簽名欄");
        assertTrue(text.contains("審核：checker01"), "審核簽名欄");
        assertTrue(text.contains("核准：boss01"), "核准簽名欄（第三簽文字）");
        assertTrue(text.contains("不是政府 CA 電子簽章"), "內部簽核聲明");
        assertTrue(text.contains("未設定簽名圖檔"), "無簽名圖註明");
        String content = inflatedStreams(pdf);
        assertTrue(content.contains("(6101)"), "科目代號 ASCII");
        assertTrue(content.contains("(1,234.56)"), "金額 minor units 格式化 123456 分");
        assertTrue(content.contains("(Page 1 / 1)"), "頁碼");
    }

    @Test
    void ad03_draftAndVoidRejected() {
        Voucher posted = postedVoucher(2);
        Voucher draft = new Voucher(posted.id(), posted.periodId(), posted.voucherNo(),
                posted.voucherDate(), posted.summary(), posted.voucherName(),
                posted.companyName(), posted.voucherType(), "DRAFT",
                posted.preparer(), null, null, null, null, null, null, null,
                null, posted.createdAt(), null, posted.entries());
        BusinessException ex = assertThrows(BusinessException.class,
                () -> VoucherPdfExportService.renderPdf(draft, List.of(), List.of()));
        assertTrue(ex.getMessage().contains("僅已過帳傳票可列印"));
        Voucher voided = new Voucher(posted.id(), posted.periodId(), posted.voucherNo(),
                posted.voucherDate(), posted.summary(), posted.voucherName(),
                posted.companyName(), posted.voucherType(), "VOID",
                posted.preparer(), posted.reviewer(), null, null, null, null, null, null,
                null, posted.createdAt(), posted.postedAt(), posted.entries());
        assertThrows(BusinessException.class,
                () -> VoucherPdfExportService.renderPdf(voided, List.of(), List.of()));
    }

    @Test
    void ad04_signaturePngEmbeddedWithSmask() throws Exception {
        BufferedImage img = new BufferedImage(120, 40, BufferedImage.TYPE_INT_ARGB);
        for (int x = 0; x < 120; x++) {
            for (int y = 0; y < 40; y++) {
                img.setRGB(x, y, (x < 60 ? 0xFF000000 : 0x00000000));
            }
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", bos);
        VoucherSignatureView view = new VoucherSignatureView("PREPARER", "maker01",
                true, 1L, 1, "abc", "image/png", bos.toByteArray(),
                VerificationStatus.VERIFIED, "驗證通過");
        byte[] pdf = VoucherPdfExportService.renderPdf(postedVoucher(2), signatures(),
                List.of(view, noImage("REVIEWER", "checker01")));
        String raw = new String(pdf, StandardCharsets.ISO_8859_1);
        assertTrue(raw.contains("/Subtype /Image"), "簽名圖影像物件");
        assertTrue(raw.contains("/SMask"), "PNG 透明度 SMask");
        assertTrue(inflatedStreams(pdf).contains("/Im1 Do"), "內容串流繪製影像");
        assertFalse(extractCjkText(pdf).contains("簽名圖未嵌入"),
                "嵌入成功不應出現未嵌入註記");
    }

    @Test
    void ad05_signatureJpegEmbeddedDirectly() throws Exception {
        BufferedImage img = new BufferedImage(80, 30, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        ImageIO.write(img, "jpg", bos);
        VoucherSignatureView view = new VoucherSignatureView("REVIEWER", "checker01",
                true, 2L, 1, "def", "image/jpeg", bos.toByteArray(),
                VerificationStatus.VERIFIED, "驗證通過");
        byte[] pdf = VoucherPdfExportService.renderPdf(postedVoucher(2), signatures(),
                List.of(noImage("PREPARER", "maker01"), view));
        String raw = new String(pdf, StandardCharsets.ISO_8859_1);
        assertTrue(raw.contains("/DCTDecode"), "JPEG 直嵌 DCTDecode");
        assertTrue(inflatedStreams(pdf).contains("/Im1 Do"), "內容串流繪製影像");
    }

    @Test
    void ad06_multiPageEntries() throws Exception {
        byte[] pdf = VoucherPdfExportService.renderPdf(postedVoucher(60), signatures(), noImages());
        String raw = new String(pdf, StandardCharsets.ISO_8859_1);
        int pages = countOccurrences(raw, "/Type /Page /Parent");
        assertTrue(pages >= 2, "60 列分錄應多頁，實際 " + pages);
        String content = inflatedStreams(pdf);
        assertTrue(content.contains("(Page 1 / " + pages + ")"), "首頁頁碼");
        assertTrue(content.contains("(Page " + pages + " / " + pages + ")"), "末頁頁碼");
        assertTrue(extractCjkText(pdf).contains("合計"), "末頁合計列");
    }

    @Test
    void ad07_longTextClipped() {
        String longText = "這是一個非常長的摘要文字".repeat(10);
        String clipped = VoucherPdfExportService.clip(longText, 10, 100);
        assertTrue(clipped.endsWith("..."), "超寬截斷加省略號");
        assertTrue(VoucherPdfExportService.textWidth(clipped, 10) <= 100, "截斷後不超寬");
        assertEquals("短", VoucherPdfExportService.clip("短", 10, 100), "未超寬不截斷");
    }

    @Test
    void ai01_tableFrameBottomBelowLastRow() throws Exception {
        // AI 批：解析 content stream 框線座標。首頁表頭 top=640、ROW_H=18，
        // 表頭列＋2 列分錄 => 表格底框 y 應為 640-3*18=586，
        // 落在最後一列文字 baseline（604-13=591）之下；
        // 舊寫法 drawTableFrame(page, top, y + ROW_H) 底框為 604，切過最後一列。
        byte[] pdf = VoucherPdfExportService.renderPdf(postedVoucher(2), signatures(), noImages());
        String content = inflatedStreams(pdf);
        Matcher rect = Pattern.compile("42 (\\d+) 511 (\\d+) re S").matcher(content);
        assertTrue(rect.find(), "應有表格外框 rect");
        int bottom = Integer.parseInt(rect.group(1));
        int height = Integer.parseInt(rect.group(2));
        assertEquals(586, bottom, "底框應在最後一列之下（640-3*18）");
        assertEquals(54, height, "框高＝表頭列＋2 列分錄");
        assertEquals(640, bottom + height, "框頂＝表頭 top");
        assertTrue(bottom < 591, "底框低於最後一列 baseline 591，不切字");
        assertFalse(content.contains("42 604 511"), "不得再出現舊底框 604");
        assertTrue(content.contains("72 586 m 72 640 l S"),
                "欄位直線下端應與底框齊平（586）");
    }

    private static int countOccurrences(String s, String sub) {
        int count = 0;
        int idx = 0;
        while ((idx = s.indexOf(sub, idx)) >= 0) {
            count++;
            idx += sub.length();
        }
        return count;
    }
}
