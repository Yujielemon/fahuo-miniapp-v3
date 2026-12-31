package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.app.service.OrderExportService;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;

/**
 * Order export (Qianniu template) and tracking-number backfill.
 * Export defaults to today's paid, unshipped, not-yet-exported orders.
 */
@RestController
@RequestMapping("/api/v1/admin/orders")
public class AdminOrderExportController {
    private final OrderExportService exports;

    public AdminOrderExportController(OrderExportService exports) {
        this.exports = exports;
    }

    @GetMapping("/export/pool")
    @PreAuthorize("hasAuthority('ORDER_EXPORT')")
    public ApiResponse<OrderExportService.Page<OrderExportService.PoolOrder>> pool(
            @AuthenticationPrincipal StaffPrincipal p,
            @RequestParam(required = false) LocalDate date,
            @RequestParam(required = false) String source,
            @RequestParam(defaultValue = "false") boolean includeExported,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize) {
        return ApiResponse.success(exports.pool(p.merchantId(),
                date == null ? LocalDate.now() : date, source, includeExported, page, pageSize));
    }

    @PostMapping("/export")
    @PreAuthorize("hasAuthority('ORDER_EXPORT')")
    public ResponseEntity<byte[]> export(
            @AuthenticationPrincipal StaffPrincipal p, @RequestBody ExportRequest body) {
        OrderExportService.ExportFile file = exports.export(p.merchantId(), p.staffId(),
                new OrderExportService.ExportCommand(
                        body.date() == null ? LocalDate.now() : body.date(),
                        body.source(), body.format(), body.orderIds(), body.reexport()));
        MediaType type = "CSV".equals(file.format())
                ? new MediaType("text", "csv", StandardCharsets.UTF_8)
                : MediaType.parseMediaType(
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        ResponseEntity.BodyBuilder response = ResponseEntity.ok()
                .contentType(type)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(file.fileName(), StandardCharsets.UTF_8).build().toString())
                .header("X-Export-Batch-No", file.batchNo())
                .header("X-Export-Order-Count", String.valueOf(file.orderCount()))
                .header("X-Export-Skipped-Count", String.valueOf(file.skipped().size()))
                // Explicit even when nothing was skipped, so the admin page
                // can tell "detail complete" from "stats header missing".
                .header("X-Export-Skipped-Truncated",
                        OrderExportService.skippedDetailTruncated(file.skipped()) ? "1" : "0");
        if (!file.skipped().isEmpty()) {
            // Bounded to OrderExportService.MAX_SKIPPED_HEADER_BYTES: plain
            // ASCII id:code pairs when they fit, otherwise exact total +
            // per-reason counts + truncated=1 + leading items. Full reasons
            // are in the operation log.
            response.header("X-Export-Skipped",
                    OrderExportService.skippedHeaderValue(file.skipped()));
        }
        return response.body(file.content());
    }

    @GetMapping("/export/batches")
    @PreAuthorize("hasAuthority('ORDER_EXPORT')")
    public ApiResponse<OrderExportService.Page<OrderExportService.BatchView>> batches(
            @AuthenticationPrincipal StaffPrincipal p,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize) {
        return ApiResponse.success(exports.batches(p.merchantId(), page, pageSize));
    }

    /** Backfill from JSON rows: [{orderNo, carrier, trackingNo}]. */
    @PostMapping("/export/import-tracking")
    @PreAuthorize("hasAuthority('ORDER_EXPORT')")
    public ApiResponse<OrderExportService.ImportResult> importTracking(
            @AuthenticationPrincipal StaffPrincipal p,
            @RequestBody List<OrderExportService.ImportRow> rows) {
        return ApiResponse.success(exports.importTracking(p.merchantId(), p.staffId(), rows));
    }

    /** Backfill from CSV text (订单编号,快递公司,单号), header optional. */
    @PostMapping(value = "/export/import-tracking/csv",
            consumes = {"text/csv", "text/plain"})
    @PreAuthorize("hasAuthority('ORDER_EXPORT')")
    public ApiResponse<OrderExportService.ImportResult> importTrackingCsv(
            @AuthenticationPrincipal StaffPrincipal p, @RequestBody String content) {
        return ApiResponse.success(exports.importTracking(p.merchantId(), p.staffId(),
                exports.parseTrackingCsv(content)));
    }

    public record ExportRequest(LocalDate date, String source, String format,
                                List<Long> orderIds, Boolean reexport) {}
}
