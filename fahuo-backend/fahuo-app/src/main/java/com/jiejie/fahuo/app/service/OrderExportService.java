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
 * exportable here) that also pass the same eligibility the internal
 * fulfilment guard applies (P0 F01): no active aftersale, no blocking
 * refund (any normal-channel refund row; share AFTERSALE refunds), no
 * duplicate/uncertain payment, share prepayments net of refunds covering
 * the payable (a genuine share PRICE_DIFF refund therefore stays
 * exportable), and complete DEDUCTED reservation detail. The pool
 * preview, by-id, by-date/source and authorised re-export paths all use
 * this one eligibility definition; re-export never bypasses it.
 *
 * Concurrency (P0 F02): candidate rows are locked in stable id order and
 * eligibility plus prior-export state are revalidated with locking
 * (current) reads while the order locks are held, so a refund/shipment
 * committed after the candidate read, or a competing export that claimed
 * the order first, is seen and the order is skipped with a reason instead
 * of being claimed from a stale repeatable-read snapshot. No unconditional
 * unique index is used, so authorised re-export stays legal. Every export
 * writes a batch + item rows matching the file exactly; an export where
 * everything is skipped writes no batch. Exported orders leave the
 * default pool so they are not printed twice, and an explicit re-export
 * is logged. Files are .xlsx (hand-written OOXML, no POI dependency in
 * this backend) or .csv, one row per order item with the Qianniu
 * recipient-template columns.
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
    /**
     * Hard byte cap for the X-Export-Skipped response header. A mixed batch
     * can skip up to {@link #MAX_EXPORT_ORDERS} orders; listing every
     * id:code pair would exceed common proxy header limits, so beyond this
     * cap the header carries the exact total, per-reason counts and a
     * truncation marker instead (see {@link #skippedHeaderValue}).
     */
    public static final int MAX_SKIPPED_HEADER_BYTES = 1024;
    /** Operation-log descriptions are cut at 255 chars; stay inside it. */
    private static final int MAX_LOG_DESCRIPTION_CHARS = 255;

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
        StringBuilder where = new StringBuilder(POOL_WHERE).append(ELIGIBLE_WHERE);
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
     * are given; an explicit list containing null is rejected, never
     * widened to the pool) and returns the file bytes. Already-exported orders are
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
        // An explicit id list containing null is a malformed selection, not
        // an empty selection: filtering the nulls out would turn [null]
        // into the whole date pool and [valid, null] into a silent partial
        // export. Reject before the transaction so no batch is written.
        // Only a null or genuinely empty list means the date pool.
        if (command.orderIds() != null
                && command.orderIds().stream().anyMatch(java.util.Objects::isNull))
            throw BusinessException.badRequest("ORDER_EXPORT_ORDER_IDS_INVALID",
                    "订单ID列表不能包含空值，请重新选择订单");
        List<Long> requestedIds = command.orderIds() == null ? List.of()
                : command.orderIds().stream().distinct().toList();
        return tx.execute(s -> {
            List<ExportOrder> orders = selectForExport(merchantId, command, requestedIds, reexport);
            if (orders.size() > MAX_EXPORT_ORDERS)
                throw BusinessException.badRequest("ORDER_EXPORT_TOO_MANY",
                        "单次导出最多" + MAX_EXPORT_ORDERS + "单，请按日期缩小范围");
            List<SkippedOrder> skipped = new ArrayList<>();
            if (!requestedIds.isEmpty()) {
                java.util.Set<Long> found = new java.util.HashSet<>();
                orders.forEach(o -> found.add(o.id()));
                for (Long id : requestedIds) {
                    if (!found.contains(id)) skipped.add(new SkippedOrder(id, null,
                            "ORDER_NOT_FOUND", "订单不存在或不属于本商户"));
                }
            }
            // Lock the order rows in stable id order (same lock path as the
            // fulfilment guard: merchant fence + merchant/order_no index),
            // then revalidate eligibility and prior-export state with
            // locking current reads. The candidate read above may be a
            // stale repeatable-read snapshot: a refund, shipment or a
            // competing export committed since then must be seen here,
            // never claimed from the snapshot.
            Map<Long, LockedOrder> locked = new LinkedHashMap<>();
            List<ExportOrder> lockOrder = new ArrayList<>(orders);
            lockOrder.sort(java.util.Comparator.comparingLong(ExportOrder::id));
            for (ExportOrder order : lockOrder) {
                LockedOrder row = SalesOrderLock.byId(jdbc, merchantId, order.id(),
                        "id,order_no,order_status,payment_status,fulfillment_status,"
                                + "fulfillment_mode,paid_amount,payable_amount,"
                                + "payment_review_reason,remark,merchant_remark,"
                                + "recipient_name_snapshot,recipient_phone_snapshot,"
                                + "CAST(address_snapshot AS CHAR) AS address_snapshot",
                        r -> r.next() ? new LockedOrder(r.getLong("id"), r.getString("order_no"),
                                r.getString("order_status"), r.getString("payment_status"),
                                r.getString("fulfillment_status"), r.getString("fulfillment_mode"),
                                r.getBigDecimal("paid_amount"), r.getBigDecimal("payable_amount"),
                                r.getString("payment_review_reason"), r.getString("remark"),
                                r.getString("merchant_remark"),
                                r.getString("recipient_name_snapshot"),
                                r.getString("recipient_phone_snapshot"),
                                r.getString("address_snapshot")) : null);
                if (row != null) locked.put(order.id(), row);
            }
            List<ExportOrder> claimable = new ArrayList<>();
            for (ExportOrder order : orders) {
                LockedOrder row = locked.get(order.id());
                if (row == null) {
                    skipped.add(new SkippedOrder(order.id(), order.orderNo(),
                            "ORDER_NOT_FOUND", "订单不存在或不属于本商户"));
                    continue;
                }
                SkippedOrder block = ineligibility(merchantId, row);
                if (block == null && !reexport && alreadyExported(merchantId, order.id()))
                    block = new SkippedOrder(order.id(), row.orderNo(),
                            "ALREADY_EXPORTED", "已导出，如需再次导出请勾选重新导出");
                if (block != null) {
                    skipped.add(block);
                    continue;
                }
                // File rows use the locked current values, not the candidate snapshot.
                claimable.add(new ExportOrder(row.id(), row.orderNo(), row.payableAmount(),
                        row.remark(), row.merchantRemark(), row.recipientName(),
                        row.recipientPhone(), row.addressSnapshot()));
            }
            if (claimable.isEmpty())
                throw BusinessException.conflict("ORDER_EXPORT_EMPTY",
                        "没有可导出的已付款待发货订单"
                                + (skipped.isEmpty()
                                        ? "（已导出的订单需勾选重新导出）"
                                        : "，跳过：" + skippedSummary(skipped, 512)));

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
            String logBase = "导出订单批次" + batchNo + " " + claimable.size() + "单 " + format
                    + (reexport ? "（重新导出）" : "");
            logs.record(merchantId, actorId, "ORDER_EXPORT",
                    reexport ? "REEXPORT" : "EXPORT", "ORDER_EXPORT_BATCH", batchId,
                    skipped.isEmpty() ? logBase
                            : logBase + "，跳过" + skipped.size() + "单："
                                    + skippedSummary(skipped,
                                            MAX_LOG_DESCRIPTION_CHARS - logBase.length()
                                                    - ("，跳过" + skipped.size() + "单：").length()),
                    null, null);
            log.info("order export batch {} merchant {} orders {} skipped {} format {} reexport {}",
                    batchNo, merchantId, claimable.size(), skipped.size(), format, reexport);
            byte[] content = "XLSX".equals(format)
                    ? XlsxWriter.write("订单导出", rows)
                    : csv(rows).getBytes(StandardCharsets.UTF_8);
            return new ExportFile(batchId, batchNo, format, claimable.size(),
                    batchNo + "." + format.toLowerCase(Locale.ROOT), content,
                    List.copyOf(skipped));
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

    /**
     * F01 eligibility, mirroring AdminOrderService.requireFulfillable
     * (SINGLE) plus the explicit share-aftersale block: paid exactly the
     * payable with no review reason, no active aftersale, no share
     * AFTERSALE refund, and either (a) no normal payment row and share
     * prepayments net of non-superseded refunds exactly covering the
     * payable with no uncertain share payment/refund (a genuine share
     * PRICE_DIFF refund stays exportable), or (b) exactly one successful
     * normal payment of the payable, no other live attempt, and no normal
     * refund row in any status (a normal small refund is not a price
     * diff). DEDUCTED reservation detail must match the items in the
     * order warehouse. This fragment is only the candidate/preview
     * filter; export() revalidates the same rules with locking reads.
     */
    private static final String ELIGIBLE_WHERE = """
               AND o.paid_amount=o.payable_amount AND o.payable_amount>0
               AND o.payment_review_reason IS NULL
               AND NOT EXISTS(SELECT 1 FROM aftersale_case ac
                 WHERE ac.merchant_id=o.merchant_id AND ac.order_id=o.id
                   AND ac.active_order_id IS NOT NULL)
               AND NOT EXISTS(SELECT 1 FROM share_payment_refund sr
                 JOIN share_order so ON so.merchant_id=sr.merchant_id AND so.id=sr.share_order_id
                 WHERE so.merchant_id=o.merchant_id AND so.sales_order_id=o.id
                   AND sr.refund_type='AFTERSALE' AND sr.superseded=0)
               AND (
                 (NOT EXISTS(SELECT 1 FROM payment_transaction pt
                    WHERE pt.merchant_id=o.merchant_id AND pt.order_id=o.id)
                  AND EXISTS(SELECT 1 FROM share_order so
                    WHERE so.merchant_id=o.merchant_id AND so.sales_order_id=o.id
                      AND so.status='PAID'
                      AND (SELECT COALESCE(SUM(sp.amount),0) FROM share_payment_transaction sp
                            WHERE sp.merchant_id=so.merchant_id AND sp.share_order_id=so.id
                              AND sp.status='SUCCESS')
                        - (SELECT COALESCE(SUM(sr2.amount),0) FROM share_payment_refund sr2
                            WHERE sr2.merchant_id=so.merchant_id AND sr2.share_order_id=so.id
                              AND sr2.superseded=0)
                        = o.payable_amount
                      AND NOT EXISTS(SELECT 1 FROM share_payment_transaction sp2
                            WHERE sp2.merchant_id=so.merchant_id AND sp2.share_order_id=so.id
                              AND sp2.status IN ('CREATING','PREPAY','UNKNOWN'))
                      AND NOT EXISTS(SELECT 1 FROM share_payment_refund sr3
                            WHERE sr3.merchant_id=so.merchant_id AND sr3.share_order_id=so.id
                              AND sr3.superseded=0
                              AND (sr3.status IN ('ABNORMAL','CLOSED') OR sr3.manual_required=1))))
                 OR ((SELECT COUNT(*) FROM payment_transaction pt
                       WHERE pt.merchant_id=o.merchant_id AND pt.order_id=o.id
                         AND pt.status='SUCCESS' AND pt.amount=o.payable_amount)=1
                     AND (SELECT COUNT(*) FROM payment_transaction pt
                       WHERE pt.merchant_id=o.merchant_id AND pt.order_id=o.id
                         AND pt.status NOT IN ('CLOSED','FAILED'))=1
                     AND NOT EXISTS(SELECT 1 FROM payment_refund pr
                       JOIN payment_transaction pt
                         ON pt.merchant_id=pr.merchant_id AND pt.id=pr.payment_id
                       WHERE pt.merchant_id=o.merchant_id AND pt.order_id=o.id))
               )
               AND EXISTS(SELECT 1 FROM sales_order_item oi
                 WHERE oi.merchant_id=o.merchant_id AND oi.order_id=o.id)
               AND NOT EXISTS(SELECT 1 FROM sales_order_item oi
                 WHERE oi.merchant_id=o.merchant_id AND oi.order_id=o.id
                   AND (SELECT COALESCE(SUM(r.quantity),0)
                          FROM sales_order_item_reservation r
                         WHERE r.merchant_id=oi.merchant_id AND r.order_id=oi.order_id
                           AND r.order_item_id=oi.id AND r.status='DEDUCTED'
                           AND r.sku_id=oi.sku_id AND r.warehouse_id=o.warehouse_id)
                       <> oi.quantity)
               AND NOT EXISTS(SELECT 1 FROM sales_order_item_reservation r
                 LEFT JOIN sales_order_item oi
                   ON oi.merchant_id=r.merchant_id AND oi.order_id=r.order_id
                  AND oi.id=r.order_item_id
                 WHERE r.merchant_id=o.merchant_id AND r.order_id=o.id
                   AND (oi.id IS NULL OR r.sku_id<>oi.sku_id
                        OR r.warehouse_id<>o.warehouse_id OR r.status<>'DEDUCTED'))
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
                                              List<Long> requestedIds, boolean reexport) {
        List<Object> args = new ArrayList<>();
        args.add(merchantId);
        StringBuilder where;
        if (!requestedIds.isEmpty()) {
            if (requestedIds.size() > MAX_EXPORT_ORDERS)
                throw BusinessException.badRequest("ORDER_EXPORT_TOO_MANY",
                        "单次导出最多" + MAX_EXPORT_ORDERS + "单");
            // Explicit ids are fetched merchant-scoped regardless of state
            // so ineligible ones are reported as skipped with a reason
            // after the locked revalidation, not silently dropped.
            where = new StringBuilder(" WHERE o.merchant_id=?");
            String placeholders = String.join(",",
                    java.util.Collections.nCopies(requestedIds.size(), "?"));
            where.append(" AND o.id IN (").append(placeholders).append(")");
            args.addAll(requestedIds);
        } else {
            where = new StringBuilder(POOL_WHERE).append(ELIGIBLE_WHERE);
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

    /**
     * Prior-export check as a locking current read. A plain COUNT would be
     * a repeatable-read snapshot read and could miss a competing export's
     * committed item row (F02); FOR UPDATE sees the latest committed rows
     * once the order lock has serialised the two exports. Authorised
     * re-export skips this check, so no unique index is needed.
     */
    private boolean alreadyExported(long merchantId, long salesOrderId) {
        return !jdbc.query("""
                SELECT id FROM order_export_item
                WHERE merchant_id=? AND sales_order_id=? ORDER BY id FOR UPDATE
                """, (r, n) -> r.getLong(1), merchantId, salesOrderId).isEmpty();
    }

    /**
     * Value for the X-Export-Skipped response header, always within
     * {@link #MAX_SKIPPED_HEADER_BYTES} UTF-8 bytes (the value is ASCII).
     * Small skip lists keep the plain {@code id:code,id:code} form. When
     * that would exceed the cap the value becomes
     * {@code total=N;CODE=count,...;truncated=1;items=id:code,...} with as
     * many leading items as fit: the total and per-reason counts stay exact
     * and the truncation is explicit, never a silently cut list.
     */
    /** Whether the skipped-detail header had to drop leading items. */
    public static boolean skippedDetailTruncated(List<SkippedOrder> skipped) {
        String plain = String.join(",", skipped.stream()
                .map(s -> s.orderId() + ":" + s.code()).toList());
        return plain.getBytes(StandardCharsets.UTF_8).length > MAX_SKIPPED_HEADER_BYTES;
    }

    public static String skippedHeaderValue(List<SkippedOrder> skipped) {
        List<String> pairs = skipped.stream()
                .map(s -> s.orderId() + ":" + s.code()).toList();
        String plain = String.join(",", pairs);
        if (plain.getBytes(StandardCharsets.UTF_8).length <= MAX_SKIPPED_HEADER_BYTES)
            return plain;
        StringBuilder out = new StringBuilder("total=").append(skipped.size()).append(';');
        skippedCounts(skipped).forEach((code, count) ->
                out.append(code).append('=').append(count).append(','));
        out.setLength(out.length() - 1);
        out.append(";truncated=1;items=");
        for (String pair : pairs) {
            int extra = pair.length() + (out.charAt(out.length() - 1) == '=' ? 0 : 1);
            if (out.length() + extra > MAX_SKIPPED_HEADER_BYTES) break;
            if (out.charAt(out.length() - 1) != '=') out.append(',');
            out.append(pair);
        }
        return out.toString();
    }

    private static Map<String, Integer> skippedCounts(List<SkippedOrder> skipped) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (SkippedOrder s : skipped) counts.merge(s.code(), 1, Integer::sum);
        return counts;
    }

    /**
     * Short log name for a skip code. The full codes are up to 30 chars
     * (DUPLICATE_OR_UNCERTAIN_PAYMENT); with all 13 reasons present their
     * counts alone exceed the operation log's remaining budget (211 chars
     * for 1 exported + 999 skipped CSV, 204 for XLSX re-export), so the
     * summary must count by these bounded names instead. The response
     * header keeps the full codes (see {@link #skippedHeaderValue}).
     */
    private static String skippedShortName(String code) {
        return switch (code) {
            case "ORDER_NOT_FOUND" -> "不存在";
            case "MULTI_WAREHOUSE" -> "多仓";
            case "ORDER_NOT_PAID" -> "未付款";
            case "ALREADY_SHIPPED" -> "已发货";
            case "PAYMENT_REVIEW" -> "待核实";
            case "PAYMENT_AMOUNT_MISMATCH" -> "金额不符";
            case "ACTIVE_AFTERSALE" -> "有效售后";
            case "SHARE_AFTERSALE_REFUND" -> "分享售后退";
            case "SHARE_PAYMENT_NOT_COVERED" -> "分享未覆盖";
            case "DUPLICATE_OR_UNCERTAIN_PAYMENT" -> "重复收款";
            case "REFUND_EXISTS" -> "有退款";
            case "RESERVATION_INCOMPLETE" -> "扣减不全";
            case "ALREADY_EXPORTED" -> "已导出";
            default -> code;
        };
    }

    /** Two-letter fallback code, only for budgets too small for short names. */
    private static String skippedShortCode(String code) {
        return switch (code) {
            case "ORDER_NOT_FOUND" -> "NF";
            case "MULTI_WAREHOUSE" -> "MW";
            case "ORDER_NOT_PAID" -> "NP";
            case "ALREADY_SHIPPED" -> "SH";
            case "PAYMENT_REVIEW" -> "PR";
            case "PAYMENT_AMOUNT_MISMATCH" -> "AM";
            case "ACTIVE_AFTERSALE" -> "AA";
            case "SHARE_AFTERSALE_REFUND" -> "SR";
            case "SHARE_PAYMENT_NOT_COVERED" -> "SC";
            case "DUPLICATE_OR_UNCERTAIN_PAYMENT" -> "DP";
            case "REFUND_EXISTS" -> "RE";
            case "RESERVATION_INCOMPLETE" -> "RI";
            case "ALREADY_EXPORTED" -> "AE";
            default -> code;
        };
    }

    /**
     * Human-readable skip summary bounded to {@code maxChars} characters.
     * When every skipped order fits it lists them all; otherwise it keeps
     * the exact total, per-reason counts (by short name, so all 13 reasons
     * fit the log budget) and an explicit truncation marker, then fills
     * whole leading orders into whatever room remains. Items are only
     * ever added whole: the summary is never hard-cut, so a bounded
     * operation-log description (255 chars) or error message cannot lose
     * later counts or the marker inside a long code name.
     */
    private static String skippedSummary(List<SkippedOrder> skipped, int maxChars) {
        List<String> parts = new ArrayList<>();
        for (SkippedOrder s : skipped)
            parts.add((s.orderNo() == null ? "#" + s.orderId() : s.orderNo()) + "：" + s.reason());
        String full = String.join("；", parts);
        if (full.length() <= maxChars) return full;
        Map<String, Integer> counts = skippedCounts(skipped);
        StringBuilder out = new StringBuilder("共").append(skipped.size()).append("单（");
        counts.forEach((code, count) ->
                out.append(skippedShortName(code)).append('×').append(count).append('、'));
        out.setLength(out.length() - 1);
        out.append("），明细已截断");
        if (out.length() > maxChars) {
            // Budget too small even for short names (never happens for the
            // 204+ char log budget or the 512-char error summary): recount
            // by two-letter codes, still whole items only.
            StringBuilder compact = new StringBuilder("共").append(skipped.size()).append("单(");
            counts.forEach((code, count) ->
                    compact.append(skippedShortCode(code)).append('×').append(count).append(','));
            compact.setLength(compact.length() - 1);
            compact.append(")明细已截断");
            if (compact.length() <= maxChars) return compact.toString();
            String minimal = "共" + skipped.size() + "单，明细已截断";
            if (minimal.length() <= maxChars) return minimal;
            // No room for even the total: keep the marker whole or nothing,
            // never a hard-cut fragment.
            return maxChars >= "明细已截断".length() ? "明细已截断" : "";
        }
        boolean first = true;
        for (String part : parts) {
            int extra = part.length() + 1; // '：' before the first, '；' after
            if (out.length() + extra > maxChars) break;
            out.append(first ? '：' : '；').append(part);
            first = false;
        }
        return out.toString();
    }

    /**
     * Locked revalidation of one candidate against the F01 eligibility
     * rules (same definition as ELIGIBLE_WHERE and the fulfilment guard).
     * The caller holds the order row lock; every check here is a locking
     * current read so state committed after the candidate read is seen.
     * Returns the skip reason, or null when the order may be exported.
     */
    private SkippedOrder ineligibility(long merchantId, LockedOrder o) {
        if (!"SINGLE".equals(o.fulfillmentMode()))
            return skip(o, "MULTI_WAREHOUSE", "多仓订单不进千牛导出");
        if (!"PAID".equals(o.orderStatus()) || !"PAID".equals(o.paymentStatus()))
            return skip(o, "ORDER_NOT_PAID", "订单未处于已付款状态");
        if (!"UNFULFILLED".equals(o.fulfillmentStatus()))
            return skip(o, "ALREADY_SHIPPED", "已发货或履约已推进");
        if (o.reviewReason() != null)
            return skip(o, "PAYMENT_REVIEW", "收款待核实");
        if (o.paidAmount() == null || o.payableAmount() == null
                || o.payableAmount().signum() <= 0
                || o.paidAmount().compareTo(o.payableAmount()) != 0)
            return skip(o, "PAYMENT_AMOUNT_MISMATCH", "实付与应付不一致，可能重复收款");
        if (!jdbc.query("""
                SELECT id FROM aftersale_case
                WHERE merchant_id=? AND order_id=? AND active_order_id IS NOT NULL FOR UPDATE
                """, (r, n) -> r.getLong(1), merchantId, o.id()).isEmpty())
            return skip(o, "ACTIVE_AFTERSALE", "存在有效售后申请");
        if (!jdbc.query("""
                SELECT r.id FROM share_payment_refund r
                JOIN share_order so ON so.merchant_id=r.merchant_id AND so.id=r.share_order_id
                WHERE so.merchant_id=? AND so.sales_order_id=?
                  AND r.refund_type='AFTERSALE' AND r.superseded=0 FOR UPDATE OF r
                """, (r, n) -> r.getLong(1), merchantId, o.id()).isEmpty())
            return skip(o, "SHARE_AFTERSALE_REFUND", "存在分享售后退款");
        List<GuardPayment> payments = jdbc.query("""
                SELECT id,status,amount FROM payment_transaction
                WHERE merchant_id=? AND order_id=? ORDER BY id FOR UPDATE
                """, (r, n) -> new GuardPayment(r.getLong(1), r.getString(2),
                        r.getBigDecimal(3)), merchantId, o.id());
        if (payments.isEmpty()) {
            // Share pay-first order: money sits in share_payment_transaction.
            if (!sharePrepaidCovers(merchantId, o.id(), o.payableAmount()))
                return skip(o, "SHARE_PAYMENT_NOT_COVERED",
                        "分享预付净额未覆盖应付或存在不确定交易");
        } else {
            boolean paymentOk = payments.stream()
                    .filter(p -> "SUCCESS".equals(p.status())
                            && p.amount().compareTo(o.payableAmount()) == 0).count() == 1
                    && payments.stream()
                    .filter(p -> !"CLOSED".equals(p.status())
                            && !"FAILED".equals(p.status())).count() == 1;
            if (!paymentOk)
                return skip(o, "DUPLICATE_OR_UNCERTAIN_PAYMENT", "支付交易存在不确定或重复收款");
            for (GuardPayment p : payments) {
                if (!jdbc.query("""
                        SELECT id FROM payment_refund
                        WHERE merchant_id=? AND payment_id=? FOR UPDATE
                        """, (r, n) -> r.getLong(1), merchantId, p.id()).isEmpty())
                    return skip(o, "REFUND_EXISTS", "存在退款记录，需核实售后后才能导出");
            }
        }
        if (!OrderReservationIntegrity.matches(jdbc, merchantId, o.id(), "DEDUCTED"))
            return skip(o, "RESERVATION_INCOMPLETE", "库存扣减明细不完整或不一致");
        return null;
    }

    private SkippedOrder skip(LockedOrder o, String code, String reason) {
        return new SkippedOrder(o.id(), o.orderNo(), code, reason);
    }

    /**
     * Share funding check with locking reads: the linked share order must
     * be PAID and its successful prepayments, net of non-superseded
     * refunds (a genuine PRICE_DIFF refund lowers the approved total),
     * must exactly cover the payable, with no unresolved payment attempt
     * or abnormal/closed/manual refund. Mirrors the fulfilment guard.
     */
    private boolean sharePrepaidCovers(long merchantId, long orderId, BigDecimal payable) {
        Long shareOrderId = jdbc.query("""
                SELECT id FROM share_order
                WHERE merchant_id=? AND sales_order_id=? AND status='PAID' FOR UPDATE
                """, r -> r.next() ? r.getLong(1) : null, merchantId, orderId);
        if (shareOrderId == null) return false;
        BigDecimal paid = BigDecimal.ZERO;
        boolean uncertain = false;
        for (Object[] row : jdbc.query("""
                SELECT status,amount FROM share_payment_transaction
                WHERE merchant_id=? AND share_order_id=? ORDER BY id FOR UPDATE
                """, (r, n) -> new Object[]{r.getString(1), r.getBigDecimal(2)},
                merchantId, shareOrderId)) {
            if ("SUCCESS".equals(row[0])) paid = paid.add((BigDecimal) row[1]);
            else if (List.of("CREATING", "PREPAY", "UNKNOWN").contains(row[0])) uncertain = true;
        }
        BigDecimal refunded = BigDecimal.ZERO;
        for (Object[] row : jdbc.query("""
                SELECT amount,status,manual_required,refund_type FROM share_payment_refund
                WHERE merchant_id=? AND share_order_id=? AND superseded=0 ORDER BY id FOR UPDATE
                """, (r, n) -> new Object[]{r.getBigDecimal(1), r.getString(2),
                        r.getBoolean(3), r.getString(4)}, merchantId, shareOrderId)) {
            refunded = refunded.add((BigDecimal) row[0]);
            if ("ABNORMAL".equals(row[1]) || "CLOSED".equals(row[1])
                    || Boolean.TRUE.equals(row[2]) || "AFTERSALE".equals(row[3]))
                uncertain = true;
        }
        return !uncertain && paid.subtract(refunded).compareTo(payable) == 0;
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
    private record LockedOrder(long id, String orderNo, String orderStatus, String paymentStatus,
                               String fulfillmentStatus, String fulfillmentMode,
                               BigDecimal paidAmount, BigDecimal payableAmount,
                               String reviewReason, String remark, String merchantRemark,
                               String recipientName, String recipientPhone,
                               String addressSnapshot) {}
    private record GuardPayment(long id, String status, BigDecimal amount) {}

    public record ExportCommand(LocalDate date, String source, String format,
                                List<Long> orderIds, Boolean reexport) {}
    /** One candidate that was not claimed, with the reason it was skipped. */
    public record SkippedOrder(long orderId, String orderNo, String code, String reason) {}
    public record ExportFile(long batchId, String batchNo, String format, int orderCount,
                             String fileName, byte[] content, List<SkippedOrder> skipped) {}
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
