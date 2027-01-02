package com.jiejie.fahuo.app.service;

import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.regex.Pattern;

@Service
public class ProductShareTrackingService {
    private static final Pattern ID = Pattern.compile("^[A-Za-z0-9_-]{16,64}$");
    private static final List<String> EVENT_TYPES = List.of("SHARE_INITIATED", "PRODUCT_OPEN");
    private static final List<String> SOURCES = List.of("PRODUCT_DETAIL", "LIVESTREAM");
    private static final List<String> CHANNELS = List.of("FRIEND", "TIMELINE", "LIVE_ROOM");

    // Anonymous endpoint quotas (V7-042), counted per share id + event
    // type and only for events that actually insert: duplicates and
    // rejected events must not burn a victim share id's quota, and a
    // legitimate group/timeline open burst must not be false-blocked
    // by the old single 30/min cap. SHARE_INITIATED is created once per
    // share id by the mini program, so it stays tightly capped;
    // PRODUCT_OPEN legitimately arrives many times per share link.
    // Rotating share ids remains possible; that needs gateway/IP rate
    // limiting (proposal only, see batch report).
    private static final int MAX_INITIATED_PER_SHARE_PER_MINUTE = 10;
    private static final int MAX_OPENS_PER_SHARE_PER_MINUTE = 120;
    // Bound the in-memory window map: rotating forged share ids must
    // not grow it without limit within a minute. When full of current
    // windows, new share ids are allowed untracked (fail-open) --
    // rotation already bypasses per-share caps, while failing closed
    // would false-block legitimate shares.
    private static final int MAX_TRACKED_SHARE_WINDOWS = 10_000;
    private final java.util.concurrent.ConcurrentHashMap<String, long[]> shareWindows =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final JdbcTemplate jdbc;
    private final String merchantCode;

    public ProductShareTrackingService(JdbcTemplate jdbc,
            @org.springframework.beans.factory.annotation.Value("${fahuo.consumer.merchant-code:fahuo}") String merchantCode) {
        this.jdbc = jdbc;
        this.merchantCode = merchantCode;
    }

    public EventResult record(EventCommand command) {
        if (command == null || command.productId() == null || command.productId() < 1
                || !validId(command.eventId()) || !validId(command.shareId())
                || !EVENT_TYPES.contains(command.eventType())
                || !SOURCES.contains(command.shareSource())
                || !CHANNELS.contains(command.shareChannel())
                || (command.skuId() != null && command.skuId() < 1)
                || (command.livestreamActivityId() != null && command.livestreamActivityId() < 1)) {
            throw BusinessException.badRequest("PRODUCT_SHARE_EVENT_INVALID", "分享追踪参数无效");
        }

        Long merchantId = jdbc.query("""
                SELECT id FROM sys_merchant WHERE merchant_code=? AND status=1
                """, rs -> rs.next() ? rs.getLong(1) : null, merchantCode);
        if (merchantId == null) {
            throw BusinessException.notFound("CONSUMER_MERCHANT_NOT_CONFIGURED", "消费者商城尚未配置有效商家");
        }

        // Only public products can be opened/shared from the consumer
        // catalogue (V7-042); a SHARE_ONLY or hidden product id must not
        // be confirmable or countable through this anonymous endpoint.
        Integer productExists = jdbc.queryForObject("""
                SELECT COUNT(*) FROM product p
                WHERE p.merchant_id=? AND p.id=? AND p.status=1 AND p.deleted=0
                  AND p.visibility='PUBLIC'
                """, Integer.class, merchantId, command.productId());
        if (productExists == null || productExists != 1) {
            throw BusinessException.notFound("PRODUCT_NOT_FOUND", "商品不存在或已下架");
        }

        if (command.skuId() != null) {
            Integer skuExists = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM product_sku
                    WHERE merchant_id=? AND product_id=? AND id=? AND deleted=0 AND status=1
                    """, Integer.class, merchantId, command.productId(), command.skuId());
            if (skuExists == null || skuExists != 1) {
                throw BusinessException.notFound("SKU_NOT_FOUND", "商品规格不存在或已停用");
            }
        }

        Long activityId = null;
        if (command.livestreamActivityId() != null) {
            Integer activityMatches = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM livestream_price_activity a
                    JOIN livestream_price_activity_item i
                      ON i.merchant_id=a.merchant_id AND i.activity_id=a.id
                    WHERE a.merchant_id=? AND a.id=? AND i.product_id=?
                      AND (i.sku_id IS NULL OR i.sku_id=?)
                    """, Integer.class, merchantId, command.livestreamActivityId(),
                    command.productId(), command.skuId());
            if (activityMatches != null && activityMatches > 0) activityId = command.livestreamActivityId();
        }

        // A share id is minted for one product share (V7-042): once any
        // event exists for it, events naming a different product are
        // forged or collided and must not pollute that product's
        // opened-share statistics. No prior event (initiated report
        // lost, open arrived first) stays accepted.
        Integer boundToOtherProduct = jdbc.queryForObject("""
                SELECT COUNT(*) FROM product_share_event
                WHERE merchant_id=? AND share_id=? AND product_id<>?
                """, Integer.class, merchantId, command.shareId(), command.productId());
        if (boundToOtherProduct != null && boundToOtherProduct > 0) {
            throw BusinessException.badRequest(
                    "PRODUCT_SHARE_EVENT_PRODUCT_MISMATCH", "分享标识与商品不匹配");
        }

        // Duplicate event ids are idempotent retries: answer without
        // consuming quota or double counting. The unique key below
        // still guards the concurrent-insert race.
        Integer duplicate = jdbc.queryForObject("""
                SELECT COUNT(*) FROM product_share_event
                WHERE merchant_id=? AND event_id=?
                """, Integer.class, merchantId, command.eventId());
        if (duplicate != null && duplicate > 0) {
            return new EventResult(false, command.eventType());
        }

        if (!withinShareRateLimit(command.shareId(), command.eventType())) {
            throw BusinessException.tooManyRequests("PRODUCT_SHARE_EVENT_RATE_LIMITED", "分享统计请求过于频繁");
        }

        int inserted = jdbc.update("""
                INSERT IGNORE INTO product_share_event
                  (merchant_id,event_id,share_id,event_type,share_source,share_channel,
                   product_id,sku_id,activity_id)
                VALUES (?,?,?,?,?,?,?,?,?)
                """, merchantId, command.eventId(), command.shareId(), command.eventType(),
                command.shareSource(), command.shareChannel(), command.productId(), command.skuId(), activityId);
        return new EventResult(inserted == 1, command.eventType());
    }

    public ShareAnalyticsView analytics(long merchantId, LocalDate from, LocalDate to) {
        if (merchantId < 1 || from == null || to == null || from.isAfter(to)
                || ChronoUnit.DAYS.between(from, to) > 365) {
            throw BusinessException.badRequest("PRODUCT_SHARE_RANGE_INVALID", "分享统计日期范围无效，最多查询366天");
        }
        LocalDateTime start = from.atStartOfDay();
        LocalDateTime end = to.plusDays(1).atStartOfDay();
        Totals totals = jdbc.query("""
                SELECT
                  COALESCE(SUM(CASE WHEN event_type='SHARE_INITIATED' THEN 1 ELSE 0 END),0),
                  COALESCE(SUM(CASE WHEN event_type='PRODUCT_OPEN' THEN 1 ELSE 0 END),0)
                FROM product_share_event
                WHERE merchant_id=? AND created_at>=? AND created_at<?
                """, rs -> rs.next() ? new Totals(rs.getLong(1), rs.getLong(2)) : new Totals(0, 0),
                merchantId, start, end);
        List<ShareAnalyticsRow> rows = jdbc.query("""
                SELECT p.id,p.product_name,p.style_code,e.share_source,e.share_channel,
                  SUM(CASE WHEN e.event_type='SHARE_INITIATED' THEN 1 ELSE 0 END) AS share_count,
                  SUM(CASE WHEN e.event_type='PRODUCT_OPEN' THEN 1 ELSE 0 END) AS open_count,
                  COUNT(DISTINCT CASE WHEN e.event_type='PRODUCT_OPEN' THEN e.share_id END) AS opened_share_count
                FROM product_share_event e
                JOIN product p ON p.merchant_id=e.merchant_id AND p.id=e.product_id
                WHERE e.merchant_id=? AND e.created_at>=? AND e.created_at<?
                GROUP BY p.id,p.product_name,p.style_code,e.share_source,e.share_channel
                ORDER BY share_count DESC,open_count DESC,p.id DESC
                LIMIT 501
                """, (rs, n) -> new ShareAnalyticsRow(rs.getLong("id"), rs.getString("product_name"),
                rs.getString("style_code"), rs.getString("share_source"), rs.getString("share_channel"),
                rs.getLong("share_count"), rs.getLong("open_count"), rs.getLong("opened_share_count")),
                merchantId, start, end);
        boolean rowsTruncated = rows.size() > 500;
        List<ShareAnalyticsRow> visibleRows = rowsTruncated ? rows.subList(0, 500) : rows;
        return new ShareAnalyticsView(from, to, totals.shareCount(), totals.openCount(),
                visibleRows, rowsTruncated);
    }

    private boolean withinShareRateLimit(String shareId, String eventType) {
        int cap = "SHARE_INITIATED".equals(eventType)
                ? MAX_INITIATED_PER_SHARE_PER_MINUTE
                : MAX_OPENS_PER_SHARE_PER_MINUTE;
        long minute = System.currentTimeMillis() / 60000L;
        String key = shareId + '|' + eventType;
        if (!shareWindows.containsKey(key) && shareWindows.size() >= MAX_TRACKED_SHARE_WINDOWS) {
            shareWindows.entrySet().removeIf(e -> e.getValue()[0] != minute);
            if (shareWindows.size() >= MAX_TRACKED_SHARE_WINDOWS) {
                return true;
            }
        }
        long[] window = shareWindows.compute(key, (k, old) -> {
            if (old == null || old[0] != minute) return new long[]{minute, 1};
            old[1]++;
            return old;
        });
        return window[1] <= cap;
    }

    private boolean validId(String value) {
        return value != null && ID.matcher(value).matches();
    }

    private record Totals(long shareCount, long openCount) {}
    public record EventCommand(String eventId, String shareId, String eventType, String shareSource,
                               String shareChannel, Long productId, Long skuId, Long livestreamActivityId) {}
    public record EventResult(boolean inserted, String eventType) {}
    public record ShareAnalyticsView(LocalDate from, LocalDate to, long shareCount, long openCount,
                                     List<ShareAnalyticsRow> rows, boolean rowsTruncated) {
        public ShareAnalyticsView { rows = List.copyOf(rows); }
    }
    public record ShareAnalyticsRow(long productId, String productName, String styleCode,
                                     String shareSource, String shareChannel, long shareCount,
                                     long openCount, long openedShareCount) {}
}
