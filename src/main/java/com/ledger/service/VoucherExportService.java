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
 * 傳票列印／匯出（商業會計處理準則第 6 條：記帳憑證應載明商業名稱、
 * 憑證種類名稱、日期、編號、會計項目、摘要、金額及簽核人員）。
 *
 * <p>表頭帶出商業名稱、傳票名稱、日期、傳票號碼、會計項目、摘要、金額、
 * 制單／審核／核准人。公式注入防護沿用 {@code ReportService} 模式：
 * CSV 以 tab 前綴中和 {@code =、+、-、@} 開頭文字並加引號；
 * xlsx 一律以 STRING 儲存格寫入文字、危險開頭加單引號，永不建立公式儲存格。</p>
 */
public class VoucherExportService {

    private static final String[] HEADERS = {
            "傳票號碼", "傳票日期", "傳票名稱", "科目代碼", "科目名稱",
            "摘要", "借方金額", "貸方金額", "制單人", "審核人", "核准人"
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
        List<Object[]> rows = buildRows(voucher);
        StringBuilder sb = new StringBuilder();
        sb.append(escapeCsv("商業名稱：" + voucherService.getCompanyName())).append("\n");
        sb.append(escapeCsv("傳票：" + voucher.voucherNo() + "（" + voucher.voucherName() + "）")).append("\n");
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
        List<Object[]> rows = buildRows(voucher);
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
            Row titleRow = sheet.createRow(rowIdx++);
            setTextCell(titleRow, 0, "商業名稱：" + voucherService.getCompanyName());
            Row subRow = sheet.createRow(rowIdx++);
            setTextCell(subRow, 0, "傳票：" + voucher.voucherNo() + "（" + voucher.voucherName() + "）");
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
            wb.dispose();
            wb.close();
        }
        try {
            Files.move(tmp, targetFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, targetFile, StandardCopyOption.REPLACE_EXISTING);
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
                    voucher.voucherNo(),
                    voucher.voucherDate(),
                    voucher.voucherName(),
                    e.accountCode(),
                    e.accountName(),
                    e.memo(),
                    e.debitMinor(),
                    e.creditMinor(),
                    preparer,
                    reviewer,
                    approver
            });
        }
        return rows;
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
