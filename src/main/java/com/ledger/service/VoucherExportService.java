package com.ledger.service;

import com.ledger.config.DbManager;
import com.ledger.dao.VoucherDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.Voucher;
import com.ledger.service.VoucherService.Signature;
import com.ledger.util.MoneyUtil;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.streaming.SXSSFSheet;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;

/**
 * 傳票匯出（商業會計處理準則第 6 條：記帳憑證應載明商業名稱、
 * 憑證種類名稱、日期、編號、會計項目、摘要、金額及簽核人員）。
 *
 * <p>單張匯出與批次匯出（E4：依日期區間，表頭列加明細列同一檔案）共用
 * 列建構與公式注入防護。商業名稱採逐張傳票快照（E1，v11
 * vouchers.company_name），不以目前 system_meta 設定回填舊傳票；
 * 快照為空時如實顯示未設定。簽名圖檔（K 批，schema v14）匯出
 * 制單／審核簽名版本與 SHA-256 雜湊欄位（單張與批次共用列建構、
 * 行為一致）；xlsx 不嵌入簽名圖片（僅版本與雜湊，圖片呈現由
 * AD 批列印 PDF 嵌入），未設定簽名時版本欄明示「未設定簽名圖檔」。
 * 簽名圖檔為內部簽核圖檔，不是政府 CA 電子簽章。列印 PDF 見
 * {@link VoucherPdfExportService}。</p>
 *
 * <p>公式注入防護沿用 {@code ReportService} 模式：CSV 以 tab 前綴中和
 * {@code =、+、-、@} 開頭文字並加引號；xlsx 一律以 STRING 儲存格寫入
 * 文字、危險開頭加單引號，永不建立公式儲存格。xlsx 以 SXSSF 串流寫入
 * （C5），先寫暫存檔再原子移動。</p>
 */
public class VoucherExportService {

    private static final String[] HEADERS = {
            "公司名稱", "傳票號碼", "傳票日期", "傳票名稱", "傳票類型", "狀態",
            "科目代碼", "科目名稱", "摘要", "借方金額", "貸方金額",
            "制單人", "審核人", "核准人",
            "制單簽名版本", "制單簽名SHA-256", "審核簽名版本", "審核簽名SHA-256"
    };

    private final VoucherDao voucherDao;
    private final VoucherService voucherService;

    public VoucherExportService() {
        this(new VoucherDao(), new VoucherService());
    }

    public VoucherExportService(VoucherDao voucherDao, VoucherService voucherService) {
        this.voucherDao = voucherDao;
        this.voucherService = voucherService;
    }

    /** 匯出一張傳票為 CSV（UTF-8，含 BOM 以利 Excel 直接開啟）。 */
    public void exportVoucherCsv(long voucherId, Path targetFile) throws IOException {
        Voucher voucher = loadVoucher(voucherId);
        writeCsv(List.of(
                "商業名稱：" + displayCompanyName(voucher),
                "傳票：" + voucher.voucherNo() + "（" + voucher.voucherName() + "）"),
                buildRows(voucher), targetFile);
    }

    /**
     * 批次匯出日期區間內傳票為單一 CSV（E4）：表頭列加明細列同一檔案，
     * 每列帶公司名稱快照、傳票名稱與 voucher_type。區間含起訖日；
     * 無傳票時仍產生僅含表頭的檔案並回傳 0，由 UI 告知使用者。
     *
     * @return 匯出的傳票張數
     */
    public int exportVouchersCsv(String startDate, String endDate, Path targetFile) throws IOException {
        List<Voucher> vouchers = loadVouchersInRange(startDate, endDate);
        List<Object[]> rows = new ArrayList<>();
        for (Voucher v : vouchers) {
            rows.addAll(buildRows(v));
        }
        writeCsv(List.of("傳票批次匯出", "日期區間：" + startDate + " 至 " + endDate
                + "，共 " + vouchers.size() + " 張"), rows, targetFile);
        return vouchers.size();
    }

    /**
     * 批次匯出日期區間內傳票為單一 xlsx（E4，SXSSF 串流）。
     *
     * @return 匯出的傳票張數
     */
    public int exportVouchersXlsx(String startDate, String endDate, Path targetFile) throws IOException {
        List<Voucher> vouchers = loadVouchersInRange(startDate, endDate);
        List<Object[]> rows = new ArrayList<>();
        for (Voucher v : vouchers) {
            rows.addAll(buildRows(v));
        }
        writeXlsx(List.of("傳票批次匯出", "日期區間：" + startDate + " 至 " + endDate
                + "，共 " + vouchers.size() + " 張"), rows, targetFile);
        return vouchers.size();
    }

    private void writeCsv(List<String> titleLines, List<Object[]> rows, Path targetFile) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (String title : titleLines) {
            sb.append(escapeCsv(title)).append("\n");
        }
        for (String h : HEADERS) {
            sb.append(escapeCsv(h)).append(",");
        }
        sb.setLength(sb.length() - 1);
        sb.append("\n");
        for (Object[] row : rows) {
            for (int i = 0; i < row.length; i++) {
                Object v = row[i];
                if (v instanceof Long minor) {
                    sb.append(MoneyUtil.toMajor(minor).toPlainString());
                } else {
                    sb.append(escapeCsv(v == null ? "" : String.valueOf(v)));
                }
                sb.append(",");
            }
            sb.setLength(sb.length() - 1);
            sb.append("\n");
        }
        Path parent = targetFile.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        byte[] bom = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
        byte[] body = sb.toString().getBytes(StandardCharsets.UTF_8);
        byte[] all = new byte[bom.length + body.length];
        System.arraycopy(bom, 0, all, 0, bom.length);
        System.arraycopy(body, 0, all, bom.length, body.length);
        Files.write(targetFile, all);
    }

    /** 匯出一張傳票為 xlsx（先寫暫存檔再原子移動，失敗不留半成品）。 */
    public void exportVoucherXlsx(long voucherId, Path targetFile) throws IOException {
        Voucher voucher = loadVoucher(voucherId);
        writeXlsx(List.of(
                "商業名稱：" + displayCompanyName(voucher),
                "傳票：" + voucher.voucherNo() + "（" + voucher.voucherName() + "）"),
                buildRows(voucher), targetFile);
    }

    private void writeXlsx(List<String> titleLines, List<Object[]> rows, Path targetFile) throws IOException {
        Path parent = targetFile.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = Files.createTempFile(parent, targetFile.getFileName().toString(), ".tmp");
        // C5：與 ReportService 一致改 SXSSF 串流寫入（單張傳票列數雖少，
        // 統一寫法避免兩套匯出路徑；逐列循序寫入與 SXSSF 相容）。
        // dispose() 釋放暫存檔，close() 釋放工作簿資源。
        SXSSFWorkbook wb = new SXSSFWorkbook(100);
        try {
            Font headerFont = wb.createFont();
            headerFont.setBold(true);
            CellStyle headerStyle = wb.createCellStyle();
            headerStyle.setFont(headerFont);
            CellStyle moneyStyle = wb.createCellStyle();
            moneyStyle.setDataFormat(wb.createDataFormat().getFormat("#,##0.00"));

            SXSSFSheet sheet = wb.createSheet("傳票");
            sheet.trackAllColumnsForAutoSizing();
            int rowIdx = 0;
            for (String title : titleLines) {
                Row titleRow = sheet.createRow(rowIdx++);
                setTextCell(titleRow, 0, title);
            }
            Row headerRow = sheet.createRow(rowIdx++);
            for (int i = 0; i < HEADERS.length; i++) {
                Cell cell = headerRow.createCell(i, CellType.STRING);
                cell.setCellValue(safeXlsxText(HEADERS[i]));
                cell.setCellStyle(headerStyle);
            }
            for (Object[] values : rows) {
                Row row = sheet.createRow(rowIdx++);
                for (int i = 0; i < values.length; i++) {
                    Object v = values[i];
                    if (v instanceof Long minor) {
                        Cell cell = row.createCell(i, CellType.NUMERIC);
                        cell.setCellValue(MoneyUtil.toMajor(minor).doubleValue());
                        cell.setCellStyle(moneyStyle);
                    } else if (v instanceof String text) {
                        setTextCell(row, i, text);
                    } else if (v == null) {
                        setTextCell(row, i, "");
                    } else {
                        setTextCell(row, i, String.valueOf(v));
                    }
                }
            }
            for (int i = 0; i < HEADERS.length; i++) {
                sheet.autoSizeColumn(i);
            }
            try (OutputStream out = Files.newOutputStream(tmp)) {
                wb.write(out);
            }
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(tmp);
            throw e;
        } finally {
            wb.close(); // POI close() 一併清除 SXSSF 暫存檔（dispose 已 deprecated）
        }
        try {
            Files.move(tmp, targetFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, targetFile, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** 公司名稱快照顯示：快照為空如實標示未設定，不以目前設定回填。 */
    private static String displayCompanyName(Voucher voucher) {
        return voucher.companyName() == null || voucher.companyName().isBlank()
                ? "（未設定）" : voucher.companyName();
    }

    /** 依日期區間載入傳票（含明細），依日期／編號升冪；區間不合法即拒絕。 */
    private List<Voucher> loadVouchersInRange(String startDate, String endDate) {
        java.time.LocalDate start;
        java.time.LocalDate end;
        try {
            start = java.time.LocalDate.parse(startDate == null ? "" : startDate.trim());
            end = java.time.LocalDate.parse(endDate == null ? "" : endDate.trim());
        } catch (RuntimeException e) {
            throw new BusinessException("批次匯出日期格式錯誤（須為 yyyy-MM-dd）: "
                    + startDate + " 至 " + endDate);
        }
        if (start.isAfter(end)) {
            throw new BusinessException("批次匯出起始日期不可晚於結束日期: " + start + " 至 " + end);
        }
        try (Connection conn = DbManager.get()) {
            List<Voucher> vouchers = new ArrayList<>(
                    voucherDao.findAll(conn, null, start.toString(), end.toString(), null));
            vouchers.sort(java.util.Comparator.comparing(Voucher::voucherDate)
                    .thenComparing(Voucher::voucherNo));
            return vouchers;
        } catch (SQLException e) {
            throw new BusinessException("查詢傳票失敗: " + e.getMessage(), e);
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

    /** 每筆分錄一列；簽核人由簽核歷程帶入（PREPARER／REVIEWER／APPROVER）。 */
    private List<Object[]> buildRows(Voucher voucher) {
        String approver = "";
        String reviewer = voucher.reviewer() == null ? "" : voucher.reviewer();
        String preparer = voucher.preparer() == null ? "" : voucher.preparer();
        for (Signature s : voucherService.listSignatures(voucher.id())) {
            switch (s.role()) {
                case "PREPARER" -> preparer = s.signerName();
                case "REVIEWER" -> reviewer = s.signerName();
                case "APPROVER" -> approver = s.signerName();
                default -> { }
            }
        }
        List<Object[]> rows = new ArrayList<>();
        for (var e : voucher.entries()) {
            rows.add(new Object[]{
                    voucher.companyName(),
                    voucher.voucherNo(),
                    voucher.voucherDate(),
                    voucher.voucherName(),
                    voucher.voucherType(),
                    voucher.status(),
                    e.accountCode(),
                    e.accountName(),
                    e.memo(),
                    e.debitMinor(),
                    e.creditMinor(),
                    preparer,
                    reviewer,
                    approver,
                    signatureVersionLabel(voucher.preparerSignatureVersion()),
                    voucher.preparerSignatureSha256() == null
                            ? "" : voucher.preparerSignatureSha256(),
                    signatureVersionLabel(voucher.reviewerSignatureVersion()),
                    voucher.reviewerSignatureSha256() == null
                            ? "" : voucher.reviewerSignatureSha256()
            });
        }
        return rows;
    }

    /** 簽名版本匯出標示：未設定明示「未設定簽名圖檔」，不留白假裝已簽。 */
    private static String signatureVersionLabel(Integer version) {
        return version == null ? SignatureImageService.NOT_SET_LABEL : "v" + version;
    }

    // ---- 公式注入防護（與 ReportService.escapeCsv／safeXlsxText 相同規則） ----

    private static String escapeCsv(Object val) {
        if (val == null) {
            return "\"\"";
        }
        String s = String.valueOf(val);
        String lead = s.stripLeading();
        if (!lead.isEmpty()) {
            char first = lead.charAt(0);
            if (first == '=' || first == '+' || first == '-' || first == '@') {
                s = "\t" + s;
            }
        }
        return "\"" + s.replace("\"", "\"\"") + "\"";
    }

    private static String safeXlsxText(String value) {
        if (value == null) {
            return "";
        }
        String trimmed = value.stripLeading();
        if (!trimmed.isEmpty()) {
            char first = trimmed.charAt(0);
            if (first == '=' || first == '+' || first == '-' || first == '@') {
                return "'" + value;
            }
        }
        return value;
    }

    private static void setTextCell(Row row, int col, String value) {
        Cell cell = row.createCell(col, CellType.STRING);
        cell.setCellValue(safeXlsxText(value));
    }
}
