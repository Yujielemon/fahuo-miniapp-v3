package com.jiejie.fahuo.app.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.system.service.OperationLogService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * V50 order export for Qianniu/Cainiao waybill import (design chapter 7,
 * Q1/Q9: export template first, Kuaidi100 direct later) plus tracking
 * number backfill.
 *
 * Export pool: paid, not yet shipped, single-warehouse orders (share and
 * normal orders share the pool; MULTI orders ship per package and are not
 * exportable here). Every export writes a batch + item rows; exported
 * orders leave the default pool so they are not printed twice, and an
 * explicit re-export is logged. Files are .xlsx (hand-written OOXML, no
 * POI dependency in this backend) or .csv, one row per order item with
 * the Qianniu recipient-template columns.
 *
 * Backfill imports orderNo + carrier + trackingNo rows (CSV text or a
 * JSON row list), validates each row independently and ships through
 * AdminShippingService.shipExternalImport; failures are reported per row
 * and never roll back the rest of the file.
 */
@Service
public class OrderExportService {
    private static final Logger log = LoggerFactory.getLogger(OrderExportService.class);
    static final List<String> COLUMNS = List.of(
            "订单编号", "收件人姓名", "收件人电话", "省", "市", "区", "详细地址",
            "商品名称", "规格", "数量", "买家备注", "卖家备注", "应付金额");
    private static final int MAX_EXPORT_ORDERS = 1000;
    private static final int MAX_IMPORT_ROWS = 1000;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final AdminShippingService shipping;
    private final OperationLogService logs;
    private final ObjectMapper json = new ObjectMapper();

    public OrderExportService(JdbcTemplate jdbc, PlatformTransactionManager manager,
                              AdminShippingService shipping, OperationLogService logs) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(manager);
        this.shipping = shipping;
        this.logs = logs;
    }

    /** Orders waiting to be exported (paid, unshipped, not yet exported). */
    public Page<PoolOrder> pool(long merchantId, LocalDate date, String source,
                                boolean includeExported, int page, int size) {
        if (page < 1 || page > 100000 || size < 1 || size > 100)
            throw BusinessException.badRequest("ORDER_EXPORT_PAGE_INVALID", "分页参数无效");
        StringBuilder where = new StringBuilder(POOL_WHERE);
        List<Object> args = new ArrayList<>();
        args.add(merchantId);
        appendFilters(where, args, date, source, includeExported);
        Long total = jdbc.queryForObject(
                "SELECT COUNT(*) FROM sales_order o" + where, Long.class, args.toArray());
        args.add(size); args.add((long) (page - 1) * size);
        List<PoolOrder> items = jdbc.query("""
                SELECT o.id, o.order_no, o.source, o.payable_amount, o.paid_at,
                       o.recipient_name_snapshot, o.recipient_phone_snapshot, o.remark,
                       EXISTS(SELECT 1 FROM order_export_item ei
                         WHERE ei.merchant_id=o.merchant_id AND ei.sales_order_id=o.id)
                           AS exported,
                       (SELECT GROUP_CONCAT(CONCAT(oi.product_name_snapshot,' x',oi.quantity)
                                SEPARATOR '；')
                          FROM sales_order_item oi
                         WHERE oi.merchant_id=o.merchant_id AND oi.order_id=o.id)
                           AS items_summary
                FROM sales_order o
                """ + where + " ORDER BY o.paid_at ASC, o.id ASC LIMIT ? OFFSET ?",
                (r, n) -> new PoolOrder(r.getLong("id"), r.getString("order_no"),
                        r.getString("source"), r.getBigDecimal("payable_amount"),
                        r.getObject("paid_at", LocalDateTime.class),
                        r.getString("recipient_name_snapshot"),
                        r.getString("recipient_phone_snapshot"), r.getString("remark"),
                        r.getBoolean("exported"), r.getString("items_summary")),
                args.toArray());
        return new Page<>(items, total == null ? 0 : total);
    }

    /**
     * Exports the selected orders (or the whole filtered pool when no ids
     * are given) and returns the file bytes. Already-exported orders are
     * skipped unless reexport=true, which is recorded on the batch and in
     * the operation log.
     */
    public ExportFile export(long merchantId, long actorId, ExportCommand command) {
        if (command == null)
            throw BusinessException.badRequest("ORDER_EXPORT_INVALID", "导出参数不能为空");
        String format = command.format() == null ? "XLSX"
                : command.format().trim().toUpperCase(Locale.ROOT);
        if (!List.of("XLSX", "CSV").contains(format))
            throw BusinessException.badRequest("ORDER_EXPORT_FORMAT_INVALID",
                    "导出格式仅支持 XLSX/CSV");
        boolean reexport = Boolean.TRUE.equals(command.reexport());
        return tx.execute(s -> {
            List<ExportOrder> orders = selectForExport(merchantId, command, reexport);
            if (orders.isEmpty())
                throw BusinessException.conflict("ORDER_EXPORT_EMPTY",
                        "没有可导出的已付款待发货订单（已导出的订单需勾选重新导出）");
            if (orders.size() > MAX_EXPORT_ORDERS)
                throw BusinessException.badRequest("ORDER_EXPORT_TOO_MANY",
                        "单次导出最多" + MAX_EXPORT_ORDERS + "单，请按日期缩小范围");
            // Lock the order rows so two concurrent exports cannot both
            // claim the same order into different batches.
            for (ExportOrder order : orders) {
                jdbc.query("SELECT id FROM sales_order WHERE merchant_id=? AND id=? FOR UPDATE",
                        r -> r.next() ? r.getLong(1) : null, merchantId, order.id());
            }
            List<ExportOrder> claimable = new ArrayList<>();
            for (ExportOrder order : orders) {
                if (!reexport && alreadyExported(merchantId, order.id())) continue;
                claimable.add(order);
            }
            if (claimable.isEmpty())
                throw BusinessException.conflict("ORDER_EXPORT_EMPTY",
                        "所选订单均已导出，如需再次导出请勾选重新导出");

            String batchNo = "EXP" + LocalDateTime.now()
                    .format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"))
                    + UUID.randomUUID().toString().replace("-", "")
                            .substring(0, 6).toUpperCase(Locale.ROOT);
            jdbc.update("""
                    INSERT INTO order_export_batch
                        (merchant_id, batch_no, file_format, filter_date, filter_source,
                         order_count, reexport, created_by)
                    VALUES (?,?,?,?,?,?,?,?)
                    """, merchantId, batchNo, format, command.date(),
                    blankToNull(command.source()), claimable.size(), reexport ? 1 : 0, actorId);
            Long batchId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            List<List<String>> rows = new ArrayList<>();
            rows.add(COLUMNS);
            for (ExportOrder order : claimable) {
                jdbc.update("""
                        INSERT INTO order_export_item
                            (merchant_id, batch_id, sales_order_id, order_no)
                        VALUES (?,?,?,?)
                        """, merchantId, batchId, order.id(), order.orderNo());
                rows.addAll(orderRows(merchantId, order));
            }
            logs.record(merchantId, actorId, "ORDER_EXPORT",
                    reexport ? "REEXPORT" : "EXPORT", "ORDER_EXPORT_BATCH", batchId,
                    "导出订单批次" + batchNo + " " + claimable.size() + "单 " + format
                            + (reexport ? "（重新导出）" : ""), null, null);
            log.info("order export batch {} merchant {} orders {} format {} reexport {}",
                    batchNo, merchantId, claimable.size(), format, reexport);
            byte[] content = "XLSX".equals(format)
                    ? XlsxWriter.write("订单导出", rows)
                    : csv(rows).getBytes(StandardCharsets.UTF_8);
            return new ExportFile(batchId, batchNo, format, claimable.size(),
                    batchNo + "." + format.toLowerCase(Locale.ROOT), content);
        });
    }

    public Page<BatchView> batches(long merchantId, int page, int size) {
        if (page < 1 || page > 100000 || size < 1 || size > 100)
            throw BusinessException.badRequest("ORDER_EXPORT_PAGE_INVALID", "分页参数无效");
        Long total = jdbc.queryForObject(
                "SELECT COUNT(*) FROM order_export_batch WHERE merchant_id=?",
                Long.class, merchantId);
        List<BatchView> items = jdbc.query("""
                SELECT b.id, b.batch_no, b.file_format, b.filter_date, b.filter_source,
                       b.order_count, b.reexport, b.created_by, s.display_name, b.created_at
                FROM order_export_batch b
                LEFT JOIN sys_staff s ON s.id=b.created_by AND s.merchant_id=b.merchant_id
                WHERE b.merchant_id=? ORDER BY b.id DESC LIMIT ? OFFSET ?
                """, (r, n) -> new BatchView(r.getLong("id"), r.getString("batch_no"),
                        r.getString("file_format"),
                        r.getObject("filter_date", LocalDate.class),
                        r.getString("filter_source"), r.getInt("order_count"),
                        r.getBoolean("reexport"), r.getObject("created_by", Long.class),
                        r.getString("display_name"),
                        r.getObject("created_at", LocalDateTime.class)),
                merchantId, size, (long) (page - 1) * size);
        return new Page<>(items, total == null ? 0 : total);
    }

    /**
     * Tracking-number backfill. Each row ships in its own transaction via
     * AdminShippingService; a bad row is reported and the rest still land.
     * Carrier may be a carrier code (ZTO/zhongtong/...) or the Chinese
     * carrier name as printed by Qianniu.
     */
    public ImportResult importTracking(long merchantId, long actorId, List<ImportRow> rows) {
        if (rows == null || rows.isEmpty() || rows.size() > MAX_IMPORT_ROWS)
            throw BusinessException.badRequest("ORDER_EXPORT_IMPORT_INVALID",
                    "回填行数须为1至" + MAX_IMPORT_ROWS + "行");
        List<ImportRowResult> results = new ArrayList<>();
        int succeeded = 0;
        for (int i = 0; i < rows.size(); i++) {
            ImportRow row = rows.get(i);
            int line = i + 1;
            try {
                if (row == null || blank(row.orderNo()) || blank(row.carrier())
                        || blank(row.trackingNo()))
                    throw BusinessException.badRequest("IMPORT_ROW_INVALID",
                            "订单编号/快递公司/单号不能为空");
                String carrierCode = resolveCarrier(row.carrier().trim());
                shipping.shipExternalImport(merchantId, row.orderNo().trim(), actorId,
                        new AdminShippingService.ShipCommand(carrierCode,
                                row.trackingNo().trim()));
                succeeded++;
                results.add(new ImportRowResult(line, row.orderNo().trim(), true, "SHIPPED",
                        "已发货"));
            } catch (BusinessException e) {
                results.add(new ImportRowResult(line,
                        row == null ? null : row.orderNo(), false, e.getCode(), e.getMessage()));
            } catch (RuntimeException e) {
                log.warn("tracking import row {} failed", line, e);
                results.add(new ImportRowResult(line,
                        row == null ? null : row.orderNo(), false, "IMPORT_RETRY_CHECK",
                        "导入失败，请核对订单状态后重试"));
            }
        }
        final int succeededCount = succeeded;
        tx.executeWithoutResult(s -> logs.record(merchantId, actorId, "ORDER_EXPORT",
                "IMPORT_TRACKING", "ORDER_EXPORT_BATCH", null,
                "单号回填导入 " + rows.size() + "行 成功" + succeededCount
                        + " 失败" + (rows.size() - succeededCount), null, null));
        log.info("tracking import merchant {} rows {} succeeded {}",
                merchantId, rows.size(), succeeded);
        return new ImportResult(rows.size(), succeeded, rows.size() - succeeded, results);
    }

    /** Parses backfill CSV text: header row optional, columns 订单编号,快递公司,单号. */
    public List<ImportRow> parseTrackingCsv(String content) {
        if (content == null || content.isBlank())
            throw BusinessException.badRequest("ORDER_EXPORT_IMPORT_INVALID", "回填文件为空");
        List<ImportRow> rows = new ArrayList<>();
        String[] lines = content.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        for (String line : lines) {
            String trimmed = line.replace("\uFEFF", "").trim();
            if (trimmed.isEmpty()) continue;
            List<String> cells = parseCsvLine(trimmed);
            if (cells.size() < 3) {
                rows.add(new ImportRow(cells.isEmpty() ? null : cells.get(0), null, null));
                continue;
            }
            String orderNo = cells.get(0).trim();
            if (orderNo.equals("订单编号") || orderNo.equalsIgnoreCase("orderNo")
                    || orderNo.equalsIgnoreCase("order_no")) continue; // header
            rows.add(new ImportRow(orderNo, cells.get(1).trim(), cells.get(2).trim()));
        }
        return rows;
    }

    // ------------------------------------------------------------------

    private static final String POOL_WHERE = """
             WHERE o.merchant_id=? AND o.order_status='PAID' AND o.payment_status='PAID'
               AND o.fulfillment_status='UNFULFILLED' AND o.fulfillment_mode='SINGLE'
            """;

    private void appendFilters(StringBuilder where, List<Object> args, LocalDate date,
                               String source, boolean includeExported) {
        if (date != null) {
            where.append(" AND o.paid_at>=? AND o.paid_at<?");
            args.add(date.atStartOfDay());
            args.add(date.plusDays(1).atStartOfDay());
        }
        if (source != null && !source.isBlank()) {
            if (!List.of("NORMAL", "SHARE").contains(source))
                throw BusinessException.badRequest("ORDER_EXPORT_SOURCE_INVALID",
                        "订单来源仅支持 NORMAL/SHARE");
            where.append(" AND o.source=?");
            args.add(source);
        }
        if (!includeExported) {
            where.append("""
                     AND NOT EXISTS(SELECT 1 FROM order_export_item ei
                       WHERE ei.merchant_id=o.merchant_id AND ei.sales_order_id=o.id)""");
        }
    }

    private List<ExportOrder> selectForExport(long merchantId, ExportCommand command,
                                              boolean reexport) {
        StringBuilder where = new StringBuilder(POOL_WHERE);
        List<Object> args = new ArrayList<>();
        args.add(merchantId);
        if (command.orderIds() != null && !command.orderIds().isEmpty()) {
            if (command.orderIds().size() > MAX_EXPORT_ORDERS)
                throw BusinessException.badRequest("ORDER_EXPORT_TOO_MANY",
                        "单次导出最多" + MAX_EXPORT_ORDERS + "单");
            String placeholders = String.join(",",
                    java.util.Collections.nCopies(command.orderIds().size(), "?"));
            where.append(" AND o.id IN (").append(placeholders).append(")");
            args.addAll(command.orderIds());
        } else {
            appendFilters(where, args, command.date(), command.source(), reexport);
        }
        return jdbc.query("""
                SELECT o.id, o.order_no, o.payable_amount, o.remark, o.merchant_remark,
                       o.recipient_name_snapshot, o.recipient_phone_snapshot,
                       CAST(o.address_snapshot AS CHAR) AS address_snapshot
                FROM sales_order o
                """ + where + " ORDER BY o.paid_at ASC, o.id ASC LIMIT ?",
                (r, n) -> new ExportOrder(r.getLong("id"), r.getString("order_no"),
                        r.getBigDecimal("payable_amount"), r.getString("remark"),
                        r.getString("merchant_remark"),
                        r.getString("recipient_name_snapshot"),
                        r.getString("recipient_phone_snapshot"),
                        r.getString("address_snapshot")),
                appendArg(args, MAX_EXPORT_ORDERS + 1));
    }

    private Object[] appendArg(List<Object> args, Object extra) {
        List<Object> copy = new ArrayList<>(args);
        copy.add(extra);
        return copy.toArray();
    }

    private boolean alreadyExported(long merchantId, long salesOrderId) {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM order_export_item
                WHERE merchant_id=? AND sales_order_id=?
                """, Integer.class, merchantId, salesOrderId);
        return count != null && count > 0;
    }

    private List<List<String>> orderRows(long merchantId, ExportOrder order) {
        JsonNode address = null;
        try {
            if (order.addressSnapshot() != null) address = json.readTree(order.addressSnapshot());
        } catch (Exception ignored) {
            // Snapshot is system-written; fall back to recipient columns.
        }
        final String province = text(address, "province");
        final String city = text(address, "city");
        final String district = text(address, "district");
        final String detail = text(address, "detailAddress");
        List<List<String>> rows = new ArrayList<>();
        jdbc.query("""
                SELECT product_name_snapshot, sku_code_snapshot,
                       CAST(specification_snapshot AS CHAR) AS specification, quantity
                FROM sales_order_item
                WHERE merchant_id=? AND order_id=? ORDER BY id
                """, (r, n) -> {
                    rows.add(List.of(
                            order.orderNo(),
                            nullToEmpty(order.recipientName()),
                            nullToEmpty(order.recipientPhone()),
                            nullToEmpty(province), nullToEmpty(city), nullToEmpty(district),
                            nullToEmpty(detail),
                            nullToEmpty(r.getString("product_name_snapshot")),
                            specificationText(r.getString("specification"),
                                    r.getString("sku_code_snapshot")),
                            String.valueOf(r.getInt("quantity")),
                            nullToEmpty(order.remark()),
                            nullToEmpty(order.merchantRemark()),
                            order.payableAmount() == null ? ""
                                    : order.payableAmount().toPlainString()));
                    return null;
                }, merchantId, order.id());
        return rows;
    }

    private String specificationText(String specificationJson, String skuCode) {
        List<String> parts = new ArrayList<>();
        try {
            JsonNode node = specificationJson == null ? null : json.readTree(specificationJson);
            String color = text(node, "colorName");
            String size = text(node, "sizeName");
            if (color != null && !color.isBlank()) parts.add(color);
            if (size != null && !size.isBlank()) parts.add(size);
        } catch (Exception ignored) {
            // Fall through to the SKU code below.
        }
        if (skuCode != null && !skuCode.isBlank()) parts.add(skuCode);
        return String.join(" ", parts);
    }

    private String resolveCarrier(String carrier) {
        // Accept a code as-is, or a Chinese name from the carrier dictionary
        // / the static carrier map used by manual shipping.
        Integer byCode = jdbc.queryForObject(
                "SELECT COUNT(*) FROM logistics_carrier WHERE carrier_code=? AND status=1",
                Integer.class, carrier);
        if (byCode != null && byCode > 0) return carrier;
        String byName = jdbc.query("""
                SELECT carrier_code FROM logistics_carrier
                WHERE carrier_name=? AND status=1 ORDER BY sort_order, carrier_code LIMIT 1
                """, r -> r.next() ? r.getString(1) : null, carrier);
        if (byName != null) return byName;
        for (Map.Entry<String, String> entry : AdminShippingService.CARRIERS.entrySet()) {
            if (entry.getValue().equals(carrier) || entry.getKey().equalsIgnoreCase(carrier))
                return entry.getKey();
        }
        throw BusinessException.badRequest("IMPORT_CARRIER_UNKNOWN",
                "快递公司无法识别：" + carrier);
    }

    static String csv(List<List<String>> rows) {
        StringBuilder out = new StringBuilder("\uFEFF"); // BOM so Excel reads UTF-8
        for (List<String> row : rows) {
            for (int i = 0; i < row.size(); i++) {
                if (i > 0) out.append(',');
                out.append(csvCell(row.get(i)));
            }
            out.append("\r\n");
        }
        return out.toString();
    }

    private static String csvCell(String value) {
        if (value == null) return "";
        // Neutralise spreadsheet formula injection from consumer remarks.
        String safe = value;
        if (!safe.isEmpty() && "=+-@\t\r".indexOf(safe.charAt(0)) >= 0) safe = "'" + safe;
        if (safe.contains(",") || safe.contains("\"") || safe.contains("\n")
                || safe.contains("\r"))
            return '"' + safe.replace("\"", "\"\"") + '"';
        return safe;
    }

    private static List<String> parseCsvLine(String line) {
        List<String> cells = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (quoted) {
                if (ch == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        cell.append('"'); i++;
                    } else quoted = false;
                } else cell.append(ch);
            } else if (ch == '"') {
                quoted = true;
            } else if (ch == ',' || ch == '\t') {
                cells.add(cell.toString()); cell.setLength(0);
            } else cell.append(ch);
        }
        cells.add(cell.toString());
        return cells;
    }

    private static boolean blank(String s) { return s == null || s.isBlank(); }
    private static String blankToNull(String s) { return blank(s) ? null : s.trim(); }
    private static String nullToEmpty(String s) { return s == null ? "" : s; }
    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private record ExportOrder(long id, String orderNo, BigDecimal payableAmount, String remark,
                               String merchantRemark, String recipientName,
                               String recipientPhone, String addressSnapshot) {}

    public record ExportCommand(LocalDate date, String source, String format,
                                List<Long> orderIds, Boolean reexport) {}
    public record ExportFile(long batchId, String batchNo, String format, int orderCount,
                             String fileName, byte[] content) {}
    public record PoolOrder(long id, String orderNo, String source, BigDecimal payableAmount,
                            LocalDateTime paidAt, String recipientName, String recipientPhone,
                            String remark, boolean exported, String itemsSummary) {}
    public record BatchView(long id, String batchNo, String format, LocalDate filterDate,
                            String filterSource, int orderCount, boolean reexport,
                            Long createdBy, String createdByName, LocalDateTime createdAt) {}
    public record ImportRow(String orderNo, String carrier, String trackingNo) {}
    public record ImportRowResult(int line, String orderNo, boolean success, String code,
                                  String message) {}
    public record ImportResult(int total, int succeeded, int failed,
                               List<ImportRowResult> results) {}
    public record Page<T>(List<T> items, long total) {}
}
