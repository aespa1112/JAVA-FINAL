package com.ledger.service;

import com.ledger.config.DbManager;
import com.ledger.dao.VoucherDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.service.SignatureImageService.VoucherSignatureView;
import com.ledger.service.VoucherService.Signature;
import com.ledger.util.MoneyUtil;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.zip.Deflater;
import javax.imageio.ImageIO;

/**
 * 傳票列印 PDF 產生（Batch AD；2026-12-15 決策：PDF 產生優先於
 * JavaFX 直接列印）。
 *
 * <p>零新依賴：既有依賴（POI 等）無 PDF 產生能力，Maven Central
 * 本機不可用、新依賴無法驗證，故以純 JDK 手寫最小 PDF 1.4 產生器
 * （物件／xref 表／FlateDecode 內容串流），符合專案輕量原則。</p>
 *
 * <p>中文字型採 Adobe 標準 CJK 字型參照（Type0／CIDFontType0，
 * MSung-Light＋UniCNS-UCS2-H，繁體中文），不內嵌字型子集——
 * 內嵌子集需字型解析工程，超出本批範圍。代價：呈現依賴閱讀器
 * 提供的 CJK 字型（Adobe Acrobat／多數閱讀器內建或可下載字型包；
 * 部分閱讀器以系統字型替代），字形與字寬跨閱讀器可能略有差異；
 * Poppler 系閱讀器需 poppler-data 提供 UniCNS-UCS2-H CMap，
 * 缺之中文不呈現（2026-12-22 本機實測；Acrobat／Chrome 內建）。
 * 此為揭露的已知限制。附 ToUnicode CMap（CID＝Unicode 碼位），
 * 文字可搜尋／複製／萃取。ASCII 金額與代號改用 Helvetica 標準
 * 字型，字寬精確、右對齊不漂移。</p>
 *
 * <p>僅已過帳（POSTED）傳票可列印：草稿與已作廢一律拒絕，
 * 避免未定案傳票以正式文件形式流出。列印為唯讀動作，不寫入
 * 資料庫、不新增角色權限（沿用傳票檢視權限）。簽名圖僅在
 * {@link SignatureImageService#voucherSignatureViews} 驗證通過
 * 回傳 bytes 時嵌入（JPEG 直嵌 DCTDecode；PNG／GIF 以 JDK
 * ImageIO 解碼後 FlateDecode 嵌入，透明度以 SMask 保留）；
 * 未設定或驗證異常時留姓名與空白簽名欄並註明狀態。簽名圖為
 * 內部簽核圖檔，不是政府 CA 電子簽章，PDF 內明示。</p>
 *
 * <p>金額一律 minor units（分）經 {@link MoneyUtil#format(long)}
 * 格式化，無 double／float 參與金額運算（版面座標為整數點，
 * 圖片縮放比例以整數運算）。</p>
 */
public class VoucherPdfExportService {

    // A4 直式（點）：595 x 842；邊距 42。
    static final int PAGE_W = 595;
    static final int PAGE_H = 842;
    static final int MARGIN = 42;
    static final int CONTENT_W = PAGE_W - 2 * MARGIN; // 511
    private static final int ROW_H = 18;
    private static final int TABLE_TOP_FIRST = 640;
    private static final int TABLE_TOP_NEXT = 770;
    private static final int TABLE_BOTTOM = 120;

    // 表格欄寬（合計 CONTENT_W=511）：序號/科目代號/科目名稱/摘要/借方/貸方
    private static final int[] COL_W = {30, 62, 128, 133, 79, 79};

    private final VoucherDao voucherDao;
    private final VoucherService voucherService;
    private final SignatureImageService signatureImageService;

    public VoucherPdfExportService() {
        this(new VoucherDao(), new VoucherService(), new SignatureImageService());
    }

    public VoucherPdfExportService(VoucherDao voucherDao, VoucherService voucherService,
                                   SignatureImageService signatureImageService) {
        this.voucherDao = voucherDao;
        this.voucherService = voucherService;
        this.signatureImageService = signatureImageService;
    }

    /** 產生一張已過帳傳票的列印 PDF 並寫入目標檔（暫存檔＋原子移動）。 */
    public void exportVoucherPdf(long voucherId, Path targetFile) throws IOException {
        Voucher voucher = loadVoucher(voucherId);
        byte[] pdf = renderPdf(voucher,
                voucherService.listSignatures(voucherId),
                signatureImageService.voucherSignatureViews(voucherId));
        Path parent = targetFile.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = Files.createTempFile(parent, targetFile.getFileName().toString(), ".tmp");
        try {
            Files.write(tmp, pdf);
            try {
                Files.move(tmp, targetFile,
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, targetFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private Voucher loadVoucher(long voucherId) {
        try (Connection conn = DbManager.get()) {
            return voucherDao.findById(conn, voucherId)
                    .orElseThrow(() -> new BusinessException("傳票不存在: ID " + voucherId));
        } catch (SQLException e) {
            throw new BusinessException("查詢傳票失敗: " + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------------
    // 純函式渲染（供單元測試；不存取資料庫）
    // ------------------------------------------------------------------

    /**
     * 渲染傳票 PDF。非 POSTED 一律拒絕（草稿／作廢）。
     *
     * @param signatures    簽核歷程（取 APPROVER 姓名與各簽核時間）
     * @param signatureViews 制單／審核簽名圖檢視資料（驗證通過才有 bytes）
     */
    public static byte[] renderPdf(Voucher voucher, List<Signature> signatures,
                                   List<VoucherSignatureView> signatureViews) {
        if (voucher == null) {
            throw new BusinessException("傳票不可為空");
        }
        if (!voucher.isPosted()) {
            throw new BusinessException("僅已過帳傳票可列印 PDF，目前狀態: " + voucher.status());
        }
        List<Signature> sigs = signatures == null ? List.of() : signatures;
        List<VoucherSignatureView> views = signatureViews == null ? List.of() : signatureViews;

        String preparer = nameOr(voucher.preparer());
        String reviewer = nameOr(voucher.reviewer());
        String approver = "";
        String preparerAt = "", reviewerAt = "", approverAt = "";
        for (Signature s : sigs) {
            switch (s.role()) {
                case "PREPARER" -> { preparer = s.signerName(); preparerAt = s.signedAt(); }
                case "REVIEWER" -> { reviewer = s.signerName(); reviewerAt = s.signedAt(); }
                case "APPROVER" -> { approver = s.signerName(); approverAt = s.signedAt(); }
                default -> { }
            }
        }
        VoucherSignatureView preparerView = viewOf(views, "PREPARER");
        VoucherSignatureView reviewerView = viewOf(views, "REVIEWER");

        PdfDoc doc = new PdfDoc();
        List<VoucherEntry> entries = voucher.entries();
        int idx = 0;
        int pageNo = 0;
        List<int[]> pageRanges = new ArrayList<>();
        boolean first = true;
        while (true) {
            int top = first ? TABLE_TOP_FIRST : TABLE_TOP_NEXT;
            int capacity = (top - TABLE_BOTTOM) / ROW_H - 1;
            int end = Math.min(entries.size(), idx + Math.max(capacity, 1));
            pageRanges.add(new int[]{idx, end});
            idx = end;
            first = false;
            if (idx >= entries.size()) {
                break;
            }
        }
        int[] last = pageRanges.get(pageRanges.size() - 1);
        int lastTop = pageRanges.size() == 1 ? TABLE_TOP_FIRST : TABLE_TOP_NEXT;
        int lastRows = last[1] - last[0];
        int tableBottomY = lastTop - (lastRows + 1) * ROW_H;
        boolean extraPage = tableBottomY - 168 < 70;
        int totalPages = pageRanges.size() + (extraPage ? 1 : 0);

        for (int p = 0; p < pageRanges.size(); p++) {
            pageNo++;
            PdfPage page = doc.newPage();
            if (p == 0) {
                drawHeader(page, voucher);
            } else {
                page.textCjk(MARGIN, 800, 11, voucher.voucherName() + "（續）");
                page.textAsciiRight(PAGE_W - MARGIN, 800, 10,
                        "No. " + safe(voucher.voucherNo()));
            }
            int top = p == 0 ? TABLE_TOP_FIRST : TABLE_TOP_NEXT;
            drawTableHeader(page, top);
            int y = top - ROW_H;
            for (int i = pageRanges.get(p)[0]; i < pageRanges.get(p)[1]; i++) {
                drawEntryRow(page, y, entries.get(i));
                y -= ROW_H;
            }
            // AI 批：底框落在最後一列之下（y 為最後一列底邊）；舊寫法 y + ROW_H
            // 使底框切過最後一列文字。
            drawTableFrame(page, top, y);
            if (p == pageRanges.size() - 1 && !extraPage) {
                drawTotalsAndSignatures(doc, page, y - 6, voucher,
                        preparer, preparerAt, preparerView,
                        reviewer, reviewerAt, reviewerView,
                        approver, approverAt);
            }
            drawFooter(page, pageNo, totalPages);
        }
        if (extraPage) {
            pageNo++;
            PdfPage page = doc.newPage();
            page.textCjk(MARGIN, 800, 11, voucher.voucherName() + "（續）");
            page.textAsciiRight(PAGE_W - MARGIN, 800, 10,
                    "No. " + safe(voucher.voucherNo()));
            drawTotalsAndSignatures(doc, page, 760, voucher,
                    preparer, preparerAt, preparerView,
                    reviewer, reviewerAt, reviewerView,
                    approver, approverAt);
            drawFooter(page, pageNo, totalPages);
        }
        return doc.build("傳票 " + safe(voucher.voucherNo()));
    }

    private static void drawHeader(PdfPage page, Voucher v) {
        String company = v.companyName() == null || v.companyName().isBlank()
                ? "（公司名稱未設定）" : v.companyName();
        page.textCjkCentered(792, 16, clip(company, 15, CONTENT_W));
        page.textCjkCentered(766, 14, v.voucherName());
        page.line(MARGIN, 752, PAGE_W - MARGIN, 752);
        int y = 732;
        page.textCjk(MARGIN, y, 11, "傳票號碼：" + safe(v.voucherNo()));
        page.textCjk(300, y, 11, "傳票日期：" + safe(v.voucherDate()));
        y -= 20;
        page.textCjk(MARGIN, y, 11, clip("摘要：" + safe(v.summary()), 11, CONTENT_W));
        y -= 20;
        StringBuilder sb = new StringBuilder("狀態：已過帳");
        if (v.postedAt() != null && !v.postedAt().isBlank()) {
            sb.append("　過帳時間：").append(v.postedAt());
        }
        if (v.reversedId() != null) {
            sb.append("　沖銷關聯 ID：").append(v.reversedId());
        }
        page.textCjk(MARGIN, y, 11, clip(sb.toString(), 11, CONTENT_W));
        y -= 20;
        page.textCjk(MARGIN, y, 11, "金額單位：新臺幣元");
    }

    private static void drawTableHeader(PdfPage page, int top) {
        String[] heads = {"序號", "科目代號", "科目名稱", "摘要", "借方金額", "貸方金額"};
        int x = MARGIN;
        page.fillRect(MARGIN, top - ROW_H, CONTENT_W, ROW_H, 230);
        for (int c = 0; c < heads.length; c++) {
            if (c >= 4) {
                page.textCjkRight(x + COL_W[c] - 4, top - 13, 10, heads[c]);
            } else {
                page.textCjk(x + 4, top - 13, 10, heads[c]);
            }
            x += COL_W[c];
        }
    }

    private static void drawEntryRow(PdfPage page, int yTop, VoucherEntry e) {
        int baseline = yTop - 13;
        int x = MARGIN;
        page.textAscii(x + 4, baseline, 10, Integer.toString(e.lineNo()));
        x += COL_W[0];
        page.textAscii(x + 4, baseline, 10,
                clip(safe(e.accountCode()), 10, COL_W[1] - 8));
        x += COL_W[1];
        page.textCjk(x + 4, baseline, 10, clip(safe(e.accountName()), 10, COL_W[2] - 8));
        x += COL_W[2];
        page.textCjk(x + 4, baseline, 10, clip(safe(e.memo()), 10, COL_W[3] - 8));
        x += COL_W[3];
        if (e.debitMinor() != 0) {
            page.textAsciiRight(x + COL_W[4] - 4, baseline, 10,
                    MoneyUtil.format(e.debitMinor()));
        }
        x += COL_W[4];
        if (e.creditMinor() != 0) {
            page.textAsciiRight(x + COL_W[5] - 4, baseline, 10,
                    MoneyUtil.format(e.creditMinor()));
        }
    }

    private static void drawTableFrame(PdfPage page, int top, int bottom) {
        page.rect(MARGIN, bottom, CONTENT_W, top - bottom);
        int x = MARGIN;
        for (int c = 0; c < COL_W.length - 1; c++) {
            x += COL_W[c];
            page.line(x, bottom, x, top);
        }
        page.line(MARGIN, top - ROW_H, PAGE_W - MARGIN, top - ROW_H);
    }

    private static void drawTotalsAndSignatures(PdfDoc doc, PdfPage page, int yTop,
            Voucher v, String preparer, String preparerAt, VoucherSignatureView preparerView,
            String reviewer, String reviewerAt, VoucherSignatureView reviewerView,
            String approver, String approverAt) {
        int xDebit = MARGIN + COL_W[0] + COL_W[1] + COL_W[2] + COL_W[3];
        int baseline = yTop - 14;
        page.textCjkRight(xDebit - 8, baseline, 11, "合計");
        page.textAsciiRight(xDebit + COL_W[4] - 4, baseline, 11,
                MoneyUtil.format(v.totalDebitMinor()));
        page.textAsciiRight(xDebit + COL_W[4] + COL_W[5] - 4, baseline, 11,
                MoneyUtil.format(v.totalCreditMinor()));
        page.line(MARGIN, baseline - 6, PAGE_W - MARGIN, baseline - 6);

        int sigY = baseline - 30;
        int colW = CONTENT_W / 3;
        drawSignatureBlock(doc, page, MARGIN, sigY, colW - 10,
                "制單", preparer, preparerAt, preparerView);
        drawSignatureBlock(doc, page, MARGIN + colW, sigY, colW - 10,
                "審核", reviewer, reviewerAt, reviewerView);
        drawSignatureBlock(doc, page, MARGIN + 2 * colW, sigY, colW - 10,
                "核准", approver, approverAt, null);

        page.textCjk(MARGIN, sigY - 92, 9,
                "簽名圖檔為內部簽核圖檔，不是政府 CA 電子簽章、不具電子簽章法效力。");
    }

    private static void drawSignatureBlock(PdfDoc doc, PdfPage page, int x, int yTop, int w,
            String roleLabel, String name, String signedAt, VoucherSignatureView view) {
        // Batch BE：簽核列長帳號名截斷至欄寬，避免與下一欄重疊
        page.textCjk(x, yTop, 11, clip(
                roleLabel + "：" + (name == null || name.isBlank() ? "（未記錄）" : name),
                11, w));
        int imgY = yTop - 52;
        boolean drawn = false;
        if (view != null && view.imageBytes() != null && view.imageBytes().length > 0) {
            drawn = doc.drawImage(page, view.imageBytes(), x, imgY, w, 44);
        }
        if (!drawn) {
            String note = view == null ? "（文字簽核）"
                    : view.configured() ? "（簽名圖未嵌入：" + safe(view.message()) + "）"
                    : "（未設定簽名圖檔）";
            page.textCjk(x, imgY + 16, 9, clip(note, 9, w));
        }
        page.line(x, imgY - 4, x + w, imgY - 4);
        if (signedAt != null && !signedAt.isBlank()) {
            page.textAscii(x, imgY - 16, 8, clip(signedAt, 8, w));
        }
    }

    private static void drawFooter(PdfPage page, int pageNo, int totalPages) {
        page.textAsciiCentered(36, 9, "Page " + pageNo + " / " + totalPages);
    }

    // ---- 文字寬度估計與截斷（CJK 全形＝字級、ASCII 半形≈0.5 字級） ----

    public static int textWidth(String s, int fontSize) {
        int w = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            w += (c < 0x80 ? fontSize / 2 : fontSize);
        }
        return w;
    }

    public static String clip(String s, int fontSize, int maxWidth) {
        if (textWidth(s, fontSize) <= maxWidth) {
            return s;
        }
        String suffix = "...";
        int budget = maxWidth - textWidth(suffix, fontSize);
        StringBuilder sb = new StringBuilder();
        int w = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            int cw = c < 0x80 ? fontSize / 2 : fontSize;
            if (w + cw > budget) {
                break;
            }
            sb.append(c);
            w += cw;
        }
        return sb.append(suffix).toString();
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    private static String nameOr(String s) {
        return s == null ? "" : s;
    }

    private static VoucherSignatureView viewOf(List<VoucherSignatureView> views, String role) {
        for (VoucherSignatureView view : views) {
            if (role.equals(view.role())) {
                return view;
            }
        }
        return null;
    }

    // ==================================================================
    // 最小 PDF 產生器（PDF 1.4，xref 表，FlateDecode）
    // ==================================================================

    static final class PdfPage {
        final StringBuilder ops = new StringBuilder();
        final TreeSet<Character> usedChars = new TreeSet<>();
        final List<String> imageNames = new ArrayList<>();

        void textCjk(int x, int y, int size, String s) {
            for (char c : s.toCharArray()) {
                usedChars.add(c);
            }
            ops.append("BT /F1 ").append(size).append(" Tf 1 0 0 1 ")
               .append(x).append(' ').append(y).append(" Tm <")
               .append(utf16Hex(s)).append("> Tj ET\n");
        }

        void textCjkRight(int rightX, int y, int size, String s) {
            textCjk(rightX - textWidth(s, size), y, size, s);
        }

        void textCjkCentered(int y, int size, String s) {
            textCjk((PAGE_W - textWidth(s, size)) / 2, y, size, s);
        }

        void textAscii(int x, int y, int size, String s) {
            ops.append("BT /F2 ").append(size).append(" Tf 1 0 0 1 ")
               .append(x).append(' ').append(y).append(" Tm (")
               .append(escapePdfString(s)).append(") Tj ET\n");
        }

        void textAsciiRight(int rightX, int y, int size, String s) {
            textAscii(rightX - helveticaWidth(s, size), y, size, s);
        }

        void textAsciiCentered(int y, int size, String s) {
            textAscii((PAGE_W - helveticaWidth(s, size)) / 2, y, size, s);
        }

        void line(int x1, int y1, int x2, int y2) {
            ops.append("0.5 w ").append(x1).append(' ').append(y1).append(" m ")
               .append(x2).append(' ').append(y2).append(" l S\n");
        }

        void rect(int x, int y, int w, int h) {
            ops.append("0.5 w ").append(x).append(' ').append(y).append(' ')
               .append(w).append(' ').append(h).append(" re S\n");
        }

        void fillRect(int x, int y, int w, int h, int gray255) {
            int g = gray255 * 100 / 255;
            ops.append("0.").append(g < 10 ? "0" : "").append(g).append(" g ")
               .append(x).append(' ').append(y).append(' ').append(w).append(' ')
               .append(h).append(" re f 0 g\n");
        }

        void image(String name, int x, int y, int w, int h) {
            if (!imageNames.contains(name)) {
                imageNames.add(name);
            }
            ops.append("q ").append(w).append(" 0 0 ").append(h).append(' ')
               .append(x).append(' ').append(y).append(" cm /").append(name)
               .append(" Do Q\n");
        }

        static String utf16Hex(String s) {
            StringBuilder sb = new StringBuilder(s.length() * 4);
            for (char c : s.toCharArray()) {
                sb.append(String.format("%04X", (int) c));
            }
            return sb.toString();
        }

        static String escapePdfString(String s) {
            StringBuilder sb = new StringBuilder();
            for (char c : s.toCharArray()) {
                if (c == '(' || c == ')' || c == '\\') {
                    sb.append('\\');
                }
                sb.append(c < 0x80 ? c : '?');
            }
            return sb.toString();
        }

        /** Helvetica 字寬（千分之一 em）：數字 556、逗號/小數點 278 等。 */
        static int helveticaWidth(String s, int size) {
            int units = 0;
            for (char c : s.toCharArray()) {
                units += switch (c) {
                    case '0', '1', '2', '3', '4', '5', '6', '7', '8', '9' -> 556;
                    case ',', '.', ' ', '/', ':' -> 278;
                    case '-' -> 333;
                    case 'P' -> 667;
                    default -> 556;
                };
            }
            return units * size / 1000;
        }
    }

    static final class PdfDoc {
        private final List<PdfPage> pages = new ArrayList<>();
        private final List<byte[]> imageObjects = new ArrayList<>();
        private final List<String> imageNamesAll = new ArrayList<>();
        private final List<Integer> imageObjectIndexes = new ArrayList<>();

        PdfPage newPage() {
            PdfPage page = new PdfPage();
            pages.add(page);
            return page;
        }

        /**
         * 嵌入簽名圖至指定框（等比縮放、靠左下）。JPEG 直嵌；
         * 其餘以 ImageIO 解碼轉 RGB（透明以 SMask）。失敗回 false。
         */
        boolean drawImage(PdfPage page, byte[] bytes, int x, int y, int maxW, int maxH) {
            try {
                BufferedImage img = ImageIO.read(new ByteArrayInputStream(bytes));
                if (img == null) {
                    return false;
                }
                int iw = img.getWidth();
                int ih = img.getHeight();
                if (iw <= 0 || ih <= 0) {
                    return false;
                }
                int w = maxW;
                int h = Math.max(1, maxW * ih / iw);
                if (h > maxH) {
                    h = maxH;
                    w = Math.max(1, maxH * iw / ih);
                }
                String name = "Im" + (imageNamesAll.size() + 1);
                imageObjectIndexes.add(imageObjects.size());
                boolean jpeg = bytes.length > 2
                        && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8;
                if (jpeg) {
                    imageObjects.add(streamObject(
                            "<< /Type /XObject /Subtype /Image /Width " + iw
                            + " /Height " + ih + " /ColorSpace /DeviceRGB"
                            + " /BitsPerComponent 8 /Filter /DCTDecode /Length "
                            + bytes.length + " >>", bytes));
                } else {
                    int[] argb = img.getRGB(0, 0, iw, ih, null, 0, iw);
                    byte[] rgb = new byte[iw * ih * 3];
                    byte[] alpha = new byte[iw * ih];
                    boolean hasAlpha = false;
                    for (int i = 0; i < argb.length; i++) {
                        rgb[i * 3] = (byte) (argb[i] >> 16);
                        rgb[i * 3 + 1] = (byte) (argb[i] >> 8);
                        rgb[i * 3 + 2] = (byte) argb[i];
                        alpha[i] = (byte) (argb[i] >> 24);
                        if (alpha[i] != (byte) 0xFF) {
                            hasAlpha = true;
                        }
                    }
                    byte[] rgbZ = deflate(rgb);
                    if (hasAlpha) {
                        byte[] alphaZ = deflate(alpha);
                        imageObjects.add(null);
                        imageObjects.add(streamObject(
                                "<< /Type /XObject /Subtype /Image /Width " + iw
                                + " /Height " + ih + " /ColorSpace /DeviceGray"
                                + " /BitsPerComponent 8 /Filter /FlateDecode /Length "
                                + alphaZ.length + " >>", alphaZ));
                        imageObjects.set(imageObjects.size() - 2, streamObject(
                                "<< /Type /XObject /Subtype /Image /Width " + iw
                                + " /Height " + ih + " /ColorSpace /DeviceRGB"
                                + " /BitsPerComponent 8 /Filter /FlateDecode"
                                + " /SMask @SMASK@ 0 R /Length "
                                + rgbZ.length + " >>", rgbZ));
                    } else {
                        imageObjects.add(streamObject(
                                "<< /Type /XObject /Subtype /Image /Width " + iw
                                + " /Height " + ih + " /ColorSpace /DeviceRGB"
                                + " /BitsPerComponent 8 /Filter /FlateDecode /Length "
                                + rgbZ.length + " >>", rgbZ));
                    }
                }
                imageNamesAll.add(name);
                page.image(name, x, y, w, h);
                return true;
            } catch (IOException | RuntimeException e) {
                return false;
            }
        }

        byte[] build(String title) {
            // 物件編號：1 Catalog, 2 Pages, 3 Type0, 4 CIDFont,
            // 5 FontDescriptor, 6 ToUnicode, 7 Helvetica,
            // 8.. 影像，之後每頁 Page+Contents，最後 Info。
            int imageBase = 8;
            int pageBase = imageBase + imageObjects.size();
            TreeSet<Character> allChars = new TreeSet<>();
            for (PdfPage p : pages) {
                allChars.addAll(p.usedChars);
            }
            List<byte[]> objects = new ArrayList<>();
            objects.add(ascii("<< /Type /Catalog /Pages 2 0 R >>"));
            StringBuilder kids = new StringBuilder();
            for (int i = 0; i < pages.size(); i++) {
                kids.append(pageBase + i * 2).append(" 0 R ");
            }
            objects.add(ascii("<< /Type /Pages /Kids [" + kids + "] /Count "
                    + pages.size() + " >>"));
            // Encoding 參照 UniCNS-UCS2-H（Unicode -> Adobe-CNS1 CID
            // 對映由閱讀器 CMap 提供；Acrobat/Chrome 內建。Poppler 系
            // 需 poppler-data，缺之中文不呈現——2026-12-22 本機實測，
            // 已知限制揭露於文件。identity CMap 實測字形錯位，不採。）
            objects.add(ascii("<< /Type /Font /Subtype /Type0 /BaseFont /MSung-Light"
                    + " /Encoding /UniCNS-UCS2-H /DescendantFonts [4 0 R]"
                    + " /ToUnicode 6 0 R >>"));
            objects.add(ascii("<< /Type /Font /Subtype /CIDFontType0"
                    + " /BaseFont /MSung-Light"
                    + " /CIDSystemInfo << /Registry (Adobe) /Ordering (CNS1)"
                    + " /Supplement 0 >> /FontDescriptor 5 0 R /DW 1000 >>"));
            objects.add(ascii("<< /Type /FontDescriptor /FontName /MSung-Light"
                    + " /Flags 6 /FontBBox [0 -200 1000 900] /Ascent 880"
                    + " /Descent -120 /CapHeight 700 /StemV 80 >>"));
            byte[] cmap = toUnicode(allChars);
            objects.add(streamObject("<< /Length " + cmap.length + " >>", cmap));
            objects.add(ascii("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica"
                    + " /Encoding /WinAnsiEncoding >>"));
            for (int i = 0; i < imageObjects.size(); i++) {
                byte[] obj = imageObjects.get(i);
                String s = new String(obj, StandardCharsets.ISO_8859_1);
                if (s.contains("@SMASK@")) {
                    s = s.replace("@SMASK@", Integer.toString(imageBase + i + 1));
                    obj = s.getBytes(StandardCharsets.ISO_8859_1);
                }
                objects.add(obj);
            }
            for (int i = 0; i < pages.size(); i++) {
                PdfPage page = pages.get(i);
                StringBuilder xobjects = new StringBuilder();
                for (String name : page.imageNames) {
                    int idx = imageNamesAll.indexOf(name);
                    xobjects.append('/').append(name).append(' ')
                            .append(imageBase + imageObjectIndexes.get(idx))
                            .append(" 0 R ");
                }
                objects.add(ascii("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 "
                        + PAGE_W + ' ' + PAGE_H + "] /Resources << /Font << /F1 3 0 R"
                        + " /F2 7 0 R >> /XObject << " + xobjects + ">> >>"
                        + " /Contents " + (pageBase + i * 2 + 1) + " 0 R >>"));
                byte[] content = deflate(page.ops.toString()
                        .getBytes(StandardCharsets.US_ASCII));
                objects.add(streamObject("<< /Length " + content.length
                        + " /Filter /FlateDecode >>", content));
            }
            objects.add(ascii("<< /Title <" + PdfPage.utf16Hex("\uFEFF" + title)
                    + "> /Producer (JAVA-FINAL) >>"));
            int infoObj = objects.size();

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            writeAscii(out, "%PDF-1.4\n%\u00E2\u00E3\u00CF\u00D3\n");
            int[] offsets = new int[objects.size() + 1];
            for (int i = 0; i < objects.size(); i++) {
                offsets[i + 1] = out.size();
                writeAscii(out, (i + 1) + " 0 obj\n");
                out.writeBytes(objects.get(i));
                writeAscii(out, "\nendobj\n");
            }
            int xrefPos = out.size();
            StringBuilder xref = new StringBuilder();
            xref.append("xref\n0 ").append(objects.size() + 1).append('\n');
            xref.append("0000000000 65535 f \n");
            for (int i = 1; i <= objects.size(); i++) {
                xref.append(String.format("%010d 00000 n \n", offsets[i]));
            }
            xref.append("trailer\n<< /Size ").append(objects.size() + 1)
                .append(" /Root 1 0 R /Info ").append(infoObj)
                .append(" 0 R >>\nstartxref\n").append(xrefPos).append("\n%%EOF\n");
            writeAscii(out, xref.toString());
            return out.toByteArray();
        }

        private static byte[] toUnicode(TreeSet<Character> chars) {
            StringBuilder sb = new StringBuilder();
            sb.append("/CIDInit /ProcSet findresource begin\n")
              .append("12 dict begin\nbegincmap\n")
              .append("/CIDSystemInfo << /Registry (Adobe) /Ordering (UCS)"
                      + " /Supplement 0 >> def\n")
              .append("/CMapName /Adobe-Identity-UCS def\n/CMapType 2 def\n")
              .append("1 begincodespacerange\n<0000> <FFFF>\nendcodespacerange\n");
            List<Character> list = new ArrayList<>(chars);
            for (int start = 0; start < list.size(); start += 100) {
                int end = Math.min(list.size(), start + 100);
                sb.append(end - start).append(" beginbfchar\n");
                for (int i = start; i < end; i++) {
                    sb.append(String.format("<%04X> <%04X>\n",
                            (int) list.get(i), (int) list.get(i)));
                }
                sb.append("endbfchar\n");
            }
            sb.append("endcmap\nCMapName currentdict /CMap defineresource pop\n")
              .append("end\nend\n");
            return sb.toString().getBytes(StandardCharsets.US_ASCII);
        }

        private static byte[] streamObject(String dict, byte[] stream) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            writeAscii(out, dict + "\nstream\n");
            out.writeBytes(stream);
            writeAscii(out, "\nendstream");
            return out.toByteArray();
        }

        private static byte[] ascii(String s) {
            return s.getBytes(StandardCharsets.US_ASCII);
        }

        private static void writeAscii(ByteArrayOutputStream out, String s) {
            out.writeBytes(s.getBytes(StandardCharsets.ISO_8859_1));
        }

        private static byte[] deflate(byte[] data) {
            Deflater deflater = new Deflater(Deflater.BEST_COMPRESSION);
            deflater.setInput(data);
            deflater.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            while (!deflater.finished()) {
                int n = deflater.deflate(buf);
                out.write(buf, 0, n);
            }
            deflater.end();
            return out.toByteArray();
        }
    }
}
