package com.jiejie.fahuo.product;

import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * Scheme E candidate resolver.
 *
 * A: product base price.
 * B: SKU base price, falling back to A when absent.
 * C: customer-specific price (SKU scope is more specific than product scope).
 * D: an explicitly supplied, active livestream activity price.
 *
 * When C and D both match, the confirmed Scheme E policy selects the lower
 * price. Equal prices are attributed to both sources.
 */
@Service
public class SchemeEPricingService {
    private final JdbcTemplate jdbc;

    public SchemeEPricingService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public PriceQuote quote(long merchantId, long skuId, Long customerId,
                            Long livestreamActivityId, LocalDateTime quotedAt) {
        LocalDateTime at = quotedAt == null ? LocalDateTime.now() : quotedAt;
        List<ProductPriceBase> products = jdbc.query("""
                SELECT p.id AS product_id, p.product_name, p.base_price AS product_base_price,
                       s.id AS sku_id, s.sku_code, s.base_price AS sku_base_price
                FROM product_sku s
                JOIN product p ON p.merchant_id=s.merchant_id AND p.id=s.product_id
                WHERE s.merchant_id=? AND s.id=? AND s.deleted=0 AND s.status=1
                  AND p.status=1 AND p.deleted=0
                """, (rs, rowNum) -> new ProductPriceBase(
                rs.getLong("product_id"), rs.getString("product_name"),
                rs.getBigDecimal("product_base_price"), rs.getLong("sku_id"),
                rs.getString("sku_code"), rs.getBigDecimal("sku_base_price")
        ), merchantId, skuId);
        if (products.isEmpty()) {
            throw BusinessException.notFound("SKU_NOT_FOUND", "商品规格不存在或当前不可销售");
        }
        ProductPriceBase product = products.get(0);
        BigDecimal basePrice = product.skuBasePrice() != null
                ? product.skuBasePrice() : product.productBasePrice();
        String baseSource = product.skuBasePrice() != null ? "SKU_BASE" : "PRODUCT_BASE";

        CustomerPrice customerPrice = null;
        if (customerId != null) {
            Integer customerExists = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM customer
                    WHERE merchant_id=? AND id=? AND status=1
                    """, Integer.class, merchantId, customerId);
            if (customerExists == null || customerExists == 0) {
                throw BusinessException.notFound("CUSTOMER_NOT_FOUND", "客户不存在或已停用");
            }
            List<CustomerPrice> customerPrices = jdbc.query("""
                    SELECT id, price
                    FROM customer_product_price
                    WHERE merchant_id=? AND customer_id=? AND product_id=?
                      AND (sku_id=? OR sku_id IS NULL)
                      AND status=1
                      AND (effective_from IS NULL OR effective_from<=?)
                      AND (effective_to IS NULL OR effective_to>?)
                    ORDER BY CASE WHEN sku_id=? THEN 0 ELSE 1 END,
                             updated_at DESC, id DESC
                    LIMIT 1
                    """, (rs, rowNum) -> new CustomerPrice(
                    rs.getLong("id"), rs.getBigDecimal("price")
            ), merchantId, customerId, product.productId(), skuId, at, at, skuId);
            if (!customerPrices.isEmpty()) customerPrice = customerPrices.get(0);
        }

        LivestreamPrice livePrice = null;
        if (livestreamActivityId != null) {
            List<LivestreamActivityWindow> activities = jdbc.query("""
                    SELECT status, starts_at, ends_at
                    FROM livestream_price_activity
                    WHERE merchant_id=? AND id=?
                    """, (rs, rowNum) -> new LivestreamActivityWindow(
                    rs.getInt("status"),
                    rs.getTimestamp("starts_at").toLocalDateTime(),
                    rs.getTimestamp("ends_at").toLocalDateTime()
            ), merchantId, livestreamActivityId);
            if (activities.isEmpty()) {
                throw BusinessException.notFound("LIVESTREAM_ACTIVITY_NOT_FOUND", "直播活动不存在");
            }
            LivestreamActivityWindow activity = activities.get(0);
            boolean activeNow = activity.status() == 1
                    && !at.isBefore(activity.startsAt())
                    && at.isBefore(activity.endsAt());
            if (activeNow) {
                List<LivestreamPrice> livePrices = jdbc.query("""
                        SELECT ai.id, ai.activity_price
                        FROM livestream_price_activity_item ai
                        WHERE ai.merchant_id=? AND ai.activity_id=? AND ai.product_id=?
                          AND (ai.sku_id=? OR ai.sku_id IS NULL)
                        ORDER BY CASE WHEN ai.sku_id=? THEN 0 ELSE 1 END, ai.id DESC
                        LIMIT 1
                        """, (rs, rowNum) -> new LivestreamPrice(
                        rs.getLong("id"), rs.getBigDecimal("activity_price")
                ), merchantId, livestreamActivityId, product.productId(), skuId, skuId);
                if (!livePrices.isEmpty()) livePrice = livePrices.get(0);
            }
            // 活动未开始、已结束或停用时不命中 D，自动回落到客户价或基础价。
        }

        BigDecimal finalPrice = null;
        String priceSource = "UNRESOLVED";
        boolean resolutionRequired = false;
        String resolutionReason = null;

        if (customerPrice != null && livePrice != null) {
            int comparison = customerPrice.price().compareTo(livePrice.price());
            if (comparison < 0) {
                finalPrice = customerPrice.price();
                priceSource = "CUSTOMER_SPECIAL";
            } else if (comparison > 0) {
                finalPrice = livePrice.price();
                priceSource = "LIVESTREAM_ACTIVITY";
            } else {
                finalPrice = customerPrice.price();
                priceSource = "CUSTOMER_AND_LIVESTREAM";
            }
        } else if (customerPrice != null) {
            finalPrice = customerPrice.price();
            priceSource = "CUSTOMER_SPECIAL";
        } else if (livePrice != null) {
            finalPrice = livePrice.price();
            priceSource = "LIVESTREAM_ACTIVITY";
        } else if (basePrice != null) {
            finalPrice = basePrice;
            priceSource = baseSource;
        } else {
            resolutionRequired = true;
            resolutionReason = "BASE_PRICE_NOT_CONFIGURED";
        }

        return new PriceQuote(
                product.productId(), product.productName(), product.skuId(), product.skuCode(),
                product.productBasePrice(), product.skuBasePrice(), basePrice, baseSource,
                customerId, customerPrice == null ? null : customerPrice.id(),
                customerPrice == null ? null : customerPrice.price(),
                livestreamActivityId, livePrice == null ? null : livePrice.id(),
                livePrice == null ? null : livePrice.price(),
                finalPrice, priceSource, resolutionRequired, resolutionReason, at);
    }

    private record ProductPriceBase(
            long productId, String productName, BigDecimal productBasePrice,
            long skuId, String skuCode, BigDecimal skuBasePrice
    ) {}

    private record CustomerPrice(long id, BigDecimal price) {}

    private record LivestreamPrice(long id, BigDecimal price) {}

    private record LivestreamActivityWindow(
            int status, LocalDateTime startsAt, LocalDateTime endsAt
    ) {}

    public record PriceQuote(
            long productId, String productName, long skuId, String skuCode,
            BigDecimal productBasePrice, BigDecimal skuBasePrice,
            BigDecimal inheritedBasePrice, String basePriceSource,
            Long customerId, Long customerPriceId, BigDecimal customerPrice,
            Long livestreamActivityId, Long livestreamPriceItemId, BigDecimal livestreamPrice,
            BigDecimal finalPrice, String priceSource,
            boolean resolutionRequired, String resolutionReason,
            LocalDateTime quotedAt
    ) {}
}
