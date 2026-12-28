package com.jiejie.fahuo.product;

import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;

/**
 * Maintains product and SKU base prices only.
 *
 * This service deliberately does not decide inheritance, customer-price precedence,
 * tier pricing, quantity pricing, promotions, or rule stacking. Those semantics
 * belong to the complete Scheme E pricing contract and are evaluated by the
 * centralized pricing engine once that contract is restored.
 */
@Service
public class ProductBasePriceService {
    private final JdbcTemplate jdbc;

    public ProductBasePriceService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public void setProductBasePrice(long merchantId, long productId, BigDecimal basePrice) {
        validatePrice(basePrice);
        List<Long> rows = jdbc.query("""
                SELECT id FROM product
                WHERE merchant_id=? AND id=? AND deleted=0
                FOR UPDATE
                """, (rs, rowNum) -> rs.getLong(1), merchantId, productId);
        if (rows.isEmpty()) {
            throw BusinessException.notFound("PRODUCT_NOT_FOUND", "商品不存在");
        }
        jdbc.update("""
                UPDATE product
                SET base_price=?,
                    price_updated_at=CASE WHEN ? IS NULL THEN NULL ELSE NOW(3) END,
                    updated_at=NOW(3)
                WHERE merchant_id=? AND id=? AND deleted=0
                """, basePrice, basePrice, merchantId, productId);
    }

    @Transactional
    public void setSkuBasePrice(long merchantId, long skuId, BigDecimal basePrice) {
        validatePrice(basePrice);
        List<Long> rows = jdbc.query("""
                SELECT id FROM product_sku
                WHERE merchant_id=? AND id=? AND deleted=0
                FOR UPDATE
                """, (rs, rowNum) -> rs.getLong(1), merchantId, skuId);
        if (rows.isEmpty()) {
            throw BusinessException.notFound("SKU_NOT_FOUND", "商品规格不存在");
        }
        jdbc.update("""
                UPDATE product_sku
                SET base_price=?,
                    price_updated_at=CASE WHEN ? IS NULL THEN NULL ELSE NOW(3) END,
                    updated_at=NOW(3)
                WHERE merchant_id=? AND id=? AND deleted=0
                """, basePrice, basePrice, merchantId, skuId);
    }

    private static void validatePrice(BigDecimal price) {
        if (price == null) return;
        if (price.signum() < 0) {
            throw BusinessException.badRequest("PRICE_NEGATIVE", "价格不能小于0");
        }
        BigDecimal normalized = price.stripTrailingZeros();
        if (normalized.scale() > 2 || normalized.precision() - normalized.scale() > 10) {
            throw BusinessException.badRequest(
                    "PRICE_PRECISION_INVALID", "价格最多保留两位小数，整数部分不能超过10位");
        }
    }
}
