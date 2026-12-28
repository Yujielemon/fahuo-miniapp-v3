package com.jiejie.fahuo.product;

import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * CRUD and validation for Scheme E customer-specific and livestream prices.
 * Final customer-vs-livestream precedence is deliberately not implemented here.
 */
@Service
public class SchemeEPriceManagementService {
    private final JdbcTemplate jdbc;

    public SchemeEPriceManagementService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<CustomerPriceView> listCustomerPrices(long merchantId, Long customerId,
                                                       Long productId, Integer status) {
        StringBuilder where = new StringBuilder(" WHERE cp.merchant_id=? ");
        List<Object> args = new ArrayList<>();
        args.add(merchantId);
        if (customerId != null) { where.append(" AND cp.customer_id=?"); args.add(customerId); }
        if (productId != null) { where.append(" AND cp.product_id=?"); args.add(productId); }
        if (status != null) { where.append(" AND cp.status=?"); args.add(status); }
        args.add(200);
        return jdbc.query("""
                SELECT cp.id, cp.customer_id, c.display_name, cp.product_id, p.product_name,
                       cp.sku_id, s.sku_code, cp.price, cp.effective_from, cp.effective_to,
                       cp.status, cp.created_at, cp.updated_at
                FROM customer_product_price cp
                JOIN customer c ON c.merchant_id=cp.merchant_id AND c.id=cp.customer_id
                JOIN product p ON p.merchant_id=cp.merchant_id AND p.id=cp.product_id
                LEFT JOIN product_sku s ON s.merchant_id=cp.merchant_id AND s.id=cp.sku_id
                """ + where + " " + """
                ORDER BY cp.updated_at DESC, cp.id DESC
                LIMIT ?
                """, (rs, rowNum) -> new CustomerPriceView(
                rs.getLong("id"), rs.getLong("customer_id"), rs.getString("display_name"),
                rs.getLong("product_id"), rs.getString("product_name"),
                nullableLong(rs, "sku_id"), rs.getString("sku_code"),
                rs.getBigDecimal("price"), toLocalDateTime(rs.getTimestamp("effective_from")),
                toLocalDateTime(rs.getTimestamp("effective_to")), rs.getInt("status"),
                toLocalDateTime(rs.getTimestamp("created_at")),
                toLocalDateTime(rs.getTimestamp("updated_at"))
        ), args.toArray());
    }

    @Transactional
    public long createCustomerPrice(long merchantId, long operatorId, CustomerPriceCommand command) {
        validateCustomerPriceCommand(command);
        lockProduct(merchantId, command.productId());
        validateCustomerPriceReferences(merchantId, command);
        if (command.status() == 1) ensureNoCustomerPriceOverlap(merchantId, command, null);
        KeyHolder key = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement("""
                    INSERT INTO customer_product_price
                      (merchant_id, customer_id, product_id, sku_id, price,
                       effective_from, effective_to, status, created_by, updated_by,
                       created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NOW(3), NOW(3))
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, merchantId);
            ps.setLong(2, command.customerId());
            ps.setLong(3, command.productId());
            if (command.skuId() == null) ps.setNull(4, java.sql.Types.BIGINT);
            else ps.setLong(4, command.skuId());
            ps.setBigDecimal(5, command.price());
            ps.setObject(6, command.effectiveFrom());
            ps.setObject(7, command.effectiveTo());
            ps.setInt(8, command.status());
            ps.setLong(9, operatorId);
            ps.setLong(10, operatorId);
            return ps;
        }, key);
        Number generatedId = key.getKey();
        if (generatedId == null) throw new IllegalStateException("数据库未返回客户专属价格 ID");
        return generatedId.longValue();
    }

    @Transactional
    public void updateCustomerPrice(long merchantId, long operatorId, long priceId,
                                    CustomerPriceCommand command) {
        validateCustomerPriceCommand(command);
        List<Long> productIds = jdbc.query("""
                SELECT product_id FROM customer_product_price
                WHERE merchant_id=? AND id=? FOR UPDATE
                """, (rs, rowNum) -> rs.getLong(1), merchantId, priceId);
        if (productIds.isEmpty()) throw customerPriceNotFound();
        lockProduct(merchantId, command.productId());
        validateCustomerPriceReferences(merchantId, command);
        if (command.status() == 1) ensureNoCustomerPriceOverlap(merchantId, command, priceId);
        jdbc.update("""
                UPDATE customer_product_price
                SET customer_id=?, product_id=?, sku_id=?, price=?, effective_from=?,
                    effective_to=?, status=?, updated_by=?, updated_at=NOW(3)
                WHERE merchant_id=? AND id=?
                """, command.customerId(), command.productId(), command.skuId(), command.price(),
                command.effectiveFrom(), command.effectiveTo(), command.status(), operatorId,
                merchantId, priceId);
    }

    @Transactional
    public void setCustomerPriceStatus(long merchantId, long operatorId, long priceId, int status) {
        if (status != 0 && status != 1) {
            throw BusinessException.badRequest("CUSTOMER_PRICE_STATUS_INVALID", "客户专属价格状态不正确");
        }
        List<CustomerPriceCommand> rows = jdbc.query("""
                SELECT customer_id, product_id, sku_id, price, effective_from, effective_to, status
                FROM customer_product_price
                WHERE merchant_id=? AND id=? FOR UPDATE
                """, (rs, rowNum) -> new CustomerPriceCommand(
                rs.getLong("customer_id"), rs.getLong("product_id"), nullableLong(rs, "sku_id"),
                rs.getBigDecimal("price"), toLocalDateTime(rs.getTimestamp("effective_from")),
                toLocalDateTime(rs.getTimestamp("effective_to")), rs.getInt("status")
        ), merchantId, priceId);
        if (rows.isEmpty()) throw customerPriceNotFound();
        CustomerPriceCommand current = rows.get(0);
        if (status == 1) ensureNoCustomerPriceOverlap(merchantId,
                new CustomerPriceCommand(current.customerId(), current.productId(), current.skuId(),
                        current.price(), current.effectiveFrom(), current.effectiveTo(), 1), priceId);
        jdbc.update("""
                UPDATE customer_product_price
                SET status=?, updated_by=?, updated_at=NOW(3)
                WHERE merchant_id=? AND id=?
                """, status, operatorId, merchantId, priceId);
    }

    public List<LivestreamActivitySummary> listLivestreamActivities(long merchantId, Integer status) {
        String filter = status == null ? "" : " AND a.status=?";
        List<Object> args = new ArrayList<>();
        args.add(merchantId);
        if (status != null) args.add(status);
        return jdbc.query("""
                SELECT a.id, a.activity_code, a.activity_name, a.starts_at, a.ends_at,
                       a.status, a.created_at, a.updated_at,
                       (SELECT COUNT(*) FROM livestream_price_activity_item i
                        WHERE i.merchant_id=a.merchant_id AND i.activity_id=a.id) AS item_count
                FROM livestream_price_activity a
                WHERE a.merchant_id=?
                """ + filter + " " + """
                ORDER BY a.starts_at DESC, a.id DESC
                LIMIT 200
                """, (rs, rowNum) -> new LivestreamActivitySummary(
                rs.getLong("id"), rs.getString("activity_code"), rs.getString("activity_name"),
                toLocalDateTime(rs.getTimestamp("starts_at")),
                toLocalDateTime(rs.getTimestamp("ends_at")), rs.getInt("status"),
                rs.getInt("item_count"), toLocalDateTime(rs.getTimestamp("created_at")),
                toLocalDateTime(rs.getTimestamp("updated_at"))
        ), args.toArray());
    }

    public LivestreamActivityDetail getLivestreamActivity(long merchantId, long activityId) {
        List<LivestreamActivitySummary> rows = jdbc.query("""
                SELECT a.id, a.activity_code, a.activity_name, a.starts_at, a.ends_at,
                       a.status, a.created_at, a.updated_at,
                       (SELECT COUNT(*) FROM livestream_price_activity_item i
                        WHERE i.merchant_id=a.merchant_id AND i.activity_id=a.id) AS item_count
                FROM livestream_price_activity a
                WHERE a.merchant_id=? AND a.id=?
                """, (rs, rowNum) -> new LivestreamActivitySummary(
                rs.getLong("id"), rs.getString("activity_code"), rs.getString("activity_name"),
                toLocalDateTime(rs.getTimestamp("starts_at")),
                toLocalDateTime(rs.getTimestamp("ends_at")), rs.getInt("status"),
                rs.getInt("item_count"), toLocalDateTime(rs.getTimestamp("created_at")),
                toLocalDateTime(rs.getTimestamp("updated_at"))
        ), merchantId, activityId);
        if (rows.isEmpty()) throw activityNotFound();
        List<LivestreamActivityItemView> items = jdbc.query("""
                SELECT i.id, i.product_id, p.product_name, i.sku_id, s.sku_code,
                       i.activity_price
                FROM livestream_price_activity_item i
                JOIN product p ON p.merchant_id=i.merchant_id AND p.id=i.product_id
                LEFT JOIN product_sku s ON s.merchant_id=i.merchant_id AND s.id=i.sku_id
                WHERE i.merchant_id=? AND i.activity_id=?
                ORDER BY i.product_id, i.sku_scope_key
                """, (rs, rowNum) -> new LivestreamActivityItemView(
                rs.getLong("id"), rs.getLong("product_id"), rs.getString("product_name"),
                nullableLong(rs, "sku_id"), rs.getString("sku_code"),
                rs.getBigDecimal("activity_price")
        ), merchantId, activityId);
        return new LivestreamActivityDetail(rows.get(0), items);
    }

    @Transactional
    public long createLivestreamActivity(long merchantId, long operatorId,
                                         LivestreamActivityCommand command) {
        validateActivityCommand(command);
        ensureUniqueActivityCode(merchantId, command.activityCode(), null);
        jdbc.update("""
                INSERT INTO livestream_price_activity
                  (merchant_id, activity_code, activity_name, starts_at, ends_at,
                   status, created_by, updated_by, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, 0, ?, ?, NOW(3), NOW(3))
                """, merchantId, command.activityCode().trim(), command.activityName().trim(),
                command.startsAt(), command.endsAt(), operatorId, operatorId);
        Long id = jdbc.queryForObject(
                "SELECT id FROM livestream_price_activity WHERE merchant_id=? AND activity_code=?",
                Long.class, merchantId, command.activityCode().trim());
        if (id == null) throw new IllegalStateException("数据库未返回直播活动 ID");
        insertActivityItems(merchantId, id, command.items());
        return id;
    }

    @Transactional
    public void updateLivestreamActivity(long merchantId, long operatorId, long activityId,
                                          LivestreamActivityCommand command) {
        validateActivityCommand(command);
        List<Integer> statuses = jdbc.query("""
                SELECT status FROM livestream_price_activity
                WHERE merchant_id=? AND id=? FOR UPDATE
                """, (rs, rowNum) -> rs.getInt(1), merchantId, activityId);
        if (statuses.isEmpty()) throw activityNotFound();
        if (statuses.get(0) != 0) {
            throw BusinessException.conflict(
                    "LIVESTREAM_ACTIVITY_NOT_DRAFT", "只有草稿状态的直播活动可以修改");
        }
        ensureUniqueActivityCode(merchantId, command.activityCode(), activityId);
        jdbc.update("""
                UPDATE livestream_price_activity
                SET activity_code=?, activity_name=?, starts_at=?, ends_at=?,
                    updated_by=?, updated_at=NOW(3)
                WHERE merchant_id=? AND id=?
                """, command.activityCode().trim(), command.activityName().trim(),
                command.startsAt(), command.endsAt(), operatorId, merchantId, activityId);
        jdbc.update("DELETE FROM livestream_price_activity_item WHERE merchant_id=? AND activity_id=?",
                merchantId, activityId);
        insertActivityItems(merchantId, activityId, command.items());
    }

    @Transactional
    public void setLivestreamActivityStatus(long merchantId, long operatorId,
                                            long activityId, int status) {
        if (status != 0 && status != 1) {
            throw BusinessException.badRequest("LIVESTREAM_ACTIVITY_STATUS_INVALID", "直播活动状态不正确");
        }
        List<LivestreamActivitySummary> rows = jdbc.query("""
                SELECT a.id, a.activity_code, a.activity_name, a.starts_at, a.ends_at,
                       a.status, a.created_at, a.updated_at,
                       (SELECT COUNT(*) FROM livestream_price_activity_item i
                        WHERE i.merchant_id=a.merchant_id AND i.activity_id=a.id) AS item_count
                FROM livestream_price_activity a
                WHERE a.merchant_id=? AND a.id=? FOR UPDATE
                """, (rs, rowNum) -> new LivestreamActivitySummary(
                rs.getLong("id"), rs.getString("activity_code"), rs.getString("activity_name"),
                toLocalDateTime(rs.getTimestamp("starts_at")),
                toLocalDateTime(rs.getTimestamp("ends_at")), rs.getInt("status"),
                rs.getInt("item_count"), toLocalDateTime(rs.getTimestamp("created_at")),
                toLocalDateTime(rs.getTimestamp("updated_at"))
        ), merchantId, activityId);
        if (rows.isEmpty()) throw activityNotFound();
        LivestreamActivitySummary activity = rows.get(0);
        if (status == 1) {
            if (activity.endsAt().compareTo(LocalDateTime.now()) <= 0) {
                throw BusinessException.conflict("LIVESTREAM_ACTIVITY_EXPIRED", "直播活动结束时间已过，不能启用");
            }
            if (activity.itemCount() == 0) {
                throw BusinessException.conflict("LIVESTREAM_ACTIVITY_ITEMS_REQUIRED", "直播活动至少需要配置一个商品或规格价格");
            }
            ensureNoOverlappingLivestreamActivities(merchantId, activityId, activity.startsAt(), activity.endsAt());
        }
        jdbc.update("""
                UPDATE livestream_price_activity
                SET status=?, updated_by=?, updated_at=NOW(3)
                WHERE merchant_id=? AND id=?
                """, status, operatorId, merchantId, activityId);
    }

    private void insertActivityItems(long merchantId, long activityId,
                                     List<LivestreamActivityItemCommand> items) {
        if (items == null || items.isEmpty()) {
            throw BusinessException.badRequest("LIVESTREAM_ACTIVITY_ITEMS_REQUIRED", "直播活动至少需要配置一个商品或规格价格");
        }
        if (items.size() > 500) {
            throw BusinessException.badRequest("LIVESTREAM_ACTIVITY_ITEM_LIMIT", "单场直播活动最多配置500条商品/规格价格");
        }
        Set<String> scopes = new HashSet<>();
        for (LivestreamActivityItemCommand item : items) {
            if (item == null || item.productId() == null || item.productId() <= 0) {
                throw BusinessException.badRequest("LIVESTREAM_ACTIVITY_ITEM_INVALID", "活动商品不能为空");
            }
            validatePrice(item.activityPrice());
            String scope = item.productId() + ":" + (item.skuId() == null ? "PRODUCT" : item.skuId());
            if (!scopes.add(scope)) {
                throw BusinessException.badRequest("LIVESTREAM_ACTIVITY_ITEM_DUPLICATE", "同一活动不能重复配置相同商品/规格");
            }
            lockProduct(merchantId, item.productId());
            validateSkuBelongsToProduct(merchantId, item.productId(), item.skuId());
            jdbc.update("""
                    INSERT INTO livestream_price_activity_item
                      (merchant_id, activity_id, product_id, sku_id, activity_price, created_at)
                    VALUES (?, ?, ?, ?, ?, NOW(3))
                    """, merchantId, activityId, item.productId(), item.skuId(), item.activityPrice());
        }
    }

    private void ensureNoOverlappingLivestreamActivities(long merchantId, long activityId,
                                                          LocalDateTime startsAt, LocalDateTime endsAt) {
        Integer conflicts = jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM livestream_price_activity_item current_item
                JOIN livestream_price_activity other_activity
                  ON other_activity.merchant_id=current_item.merchant_id
                 AND other_activity.id<>current_item.activity_id
                 AND other_activity.status=1
                 AND other_activity.starts_at < ?
                 AND other_activity.ends_at > ?
                JOIN livestream_price_activity_item other_item
                  ON other_item.merchant_id=current_item.merchant_id
                 AND other_item.activity_id=other_activity.id
                 AND other_item.product_id=current_item.product_id
                 AND other_item.sku_scope_key=current_item.sku_scope_key
                WHERE current_item.merchant_id=? AND current_item.activity_id=?
                """, Integer.class, endsAt, startsAt, merchantId, activityId);
        if (conflicts != null && conflicts > 0) {
            throw BusinessException.conflict(
                    "LIVESTREAM_PRICE_TIME_CONFLICT", "同一商品/规格存在时间重叠的直播活动价");
        }
    }

    private void validateCustomerPriceCommand(CustomerPriceCommand command) {
        if (command == null || command.customerId() == null || command.customerId() <= 0
                || command.productId() == null || command.productId() <= 0
                || command.status() == null || (command.status() != 0 && command.status() != 1)) {
            throw BusinessException.badRequest("CUSTOMER_PRICE_REQUIRED", "客户、商品和价格状态不能为空");
        }
        validatePrice(command.price());
        if (command.effectiveFrom() != null && command.effectiveTo() != null
                && !command.effectiveFrom().isBefore(command.effectiveTo())) {
            throw BusinessException.badRequest("CUSTOMER_PRICE_PERIOD_INVALID", "客户专属价格生效时间必须早于失效时间");
        }
    }

    private void validateCustomerPriceReferences(long merchantId, CustomerPriceCommand command) {
        Integer customerCount = jdbc.queryForObject("""
                SELECT COUNT(*) FROM customer WHERE merchant_id=? AND id=? AND status=1
                """, Integer.class, merchantId, command.customerId());
        if (customerCount == null || customerCount == 0) {
            throw BusinessException.notFound("CUSTOMER_NOT_FOUND", "客户不存在或已停用");
        }
        validateSkuBelongsToProduct(merchantId, command.productId(), command.skuId());
    }

    private void ensureNoCustomerPriceOverlap(long merchantId, CustomerPriceCommand command, Long excludedId) {
        String excluded = excludedId == null ? "" : " AND id<>?";
        List<Object> args = new ArrayList<>();
        args.add(merchantId);
        args.add(command.customerId());
        args.add(command.productId());
        args.add(command.skuId());
        args.add(command.effectiveTo());
        args.add(command.effectiveFrom());
        if (excludedId != null) args.add(excludedId);
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM customer_product_price
                WHERE merchant_id=? AND customer_id=? AND product_id=?
                  AND sku_id <=> ? AND status=1
                  AND COALESCE(effective_from, '1000-01-01 00:00:00') < COALESCE(?, '9999-12-31 23:59:59')
                  AND COALESCE(effective_to, '9999-12-31 23:59:59') > COALESCE(?, '1000-01-01 00:00:00')
                """ + excluded, Integer.class, args.toArray());
        if (count != null && count > 0) {
            throw BusinessException.conflict(
                    "CUSTOMER_PRICE_PERIOD_CONFLICT", "同一客户、商品和规格的专属价格生效时间不能重叠");
        }
    }

    private void validateActivityCommand(LivestreamActivityCommand command) {
        if (command == null || !StringUtils.hasText(command.activityCode())
                || !StringUtils.hasText(command.activityName())
                || command.startsAt() == null || command.endsAt() == null
                || !command.startsAt().isBefore(command.endsAt())) {
            throw BusinessException.badRequest(
                    "LIVESTREAM_ACTIVITY_REQUIRED", "活动编码、名称及正确的开始/结束时间不能为空");
        }
        if (command.activityCode().trim().length() > 64 || command.activityName().trim().length() > 128) {
            throw BusinessException.badRequest("LIVESTREAM_ACTIVITY_FIELD_TOO_LONG", "活动编码或名称长度超出限制");
        }
    }

    private void ensureUniqueActivityCode(long merchantId, String code, Long excludedId) {
        Integer count = excludedId == null
                ? jdbc.queryForObject("""
                    SELECT COUNT(*) FROM livestream_price_activity
                    WHERE merchant_id=? AND activity_code=?
                    """, Integer.class, merchantId, code.trim())
                : jdbc.queryForObject("""
                    SELECT COUNT(*) FROM livestream_price_activity
                    WHERE merchant_id=? AND activity_code=? AND id<>?
                    """, Integer.class, merchantId, code.trim(), excludedId);
        if (count != null && count > 0) {
            throw BusinessException.conflict("LIVESTREAM_ACTIVITY_CODE_EXISTS", "直播活动编码已存在");
        }
    }

    private void validateSkuBelongsToProduct(long merchantId, long productId, Long skuId) {
        if (skuId == null) {
            Integer productCount = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM product WHERE merchant_id=? AND id=? AND deleted=0
                    """, Integer.class, merchantId, productId);
            if (productCount == null || productCount == 0) {
                throw BusinessException.notFound("PRODUCT_NOT_FOUND", "商品不存在");
            }
            return;
        }
        Integer skuCount = jdbc.queryForObject("""
                SELECT COUNT(*) FROM product_sku
                WHERE merchant_id=? AND product_id=? AND id=? AND deleted=0
                """, Integer.class, merchantId, productId, skuId);
        if (skuCount == null || skuCount == 0) {
            throw BusinessException.badRequest("SKU_PRODUCT_MISMATCH", "所选规格不属于当前商品");
        }
    }

    private void lockProduct(long merchantId, long productId) {
        List<Long> rows = jdbc.query("""
                SELECT id FROM product
                WHERE merchant_id=? AND id=? AND deleted=0 FOR UPDATE
                """, (rs, rowNum) -> rs.getLong(1), merchantId, productId);
        if (rows.isEmpty()) throw BusinessException.notFound("PRODUCT_NOT_FOUND", "商品不存在");
    }

    private static void validatePrice(BigDecimal price) {
        if (price == null || price.signum() < 0) {
            throw BusinessException.badRequest("PRICE_INVALID", "价格不能为空且不能小于0");
        }
        BigDecimal normalized = price.stripTrailingZeros();
        if (normalized.scale() > 2 || normalized.precision() - normalized.scale() > 10) {
            throw BusinessException.badRequest(
                    "PRICE_PRECISION_INVALID", "价格最多保留两位小数，整数部分不能超过10位");
        }
    }

    private static Long nullableLong(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private static LocalDateTime toLocalDateTime(java.sql.Timestamp value) {
        return value == null ? null : value.toLocalDateTime();
    }

    private static BusinessException customerPriceNotFound() {
        return BusinessException.notFound("CUSTOMER_PRICE_NOT_FOUND", "客户专属价格记录不存在");
    }

    private static BusinessException activityNotFound() {
        return BusinessException.notFound("LIVESTREAM_ACTIVITY_NOT_FOUND", "直播活动不存在");
    }

    public record CustomerPriceCommand(
            Long customerId, Long productId, Long skuId, BigDecimal price,
            LocalDateTime effectiveFrom, LocalDateTime effectiveTo, Integer status
    ) {}

    public record CustomerPriceView(
            long id, long customerId, String customerName, long productId, String productName,
            Long skuId, String skuCode, BigDecimal price, LocalDateTime effectiveFrom,
            LocalDateTime effectiveTo, int status, LocalDateTime createdAt, LocalDateTime updatedAt
    ) {}

    public record LivestreamActivityItemCommand(Long productId, Long skuId, BigDecimal activityPrice) {}

    public record LivestreamActivityCommand(
            String activityCode, String activityName, LocalDateTime startsAt,
            LocalDateTime endsAt, List<LivestreamActivityItemCommand> items
    ) {}

    public record LivestreamActivitySummary(
            long id, String activityCode, String activityName, LocalDateTime startsAt,
            LocalDateTime endsAt, int status, int itemCount,
            LocalDateTime createdAt, LocalDateTime updatedAt
    ) {}

    public record LivestreamActivityItemView(
            long id, long productId, String productName, Long skuId,
            String skuCode, BigDecimal activityPrice
    ) {}

    public record LivestreamActivityDetail(
            LivestreamActivitySummary activity, List<LivestreamActivityItemView> items
    ) {}
}
