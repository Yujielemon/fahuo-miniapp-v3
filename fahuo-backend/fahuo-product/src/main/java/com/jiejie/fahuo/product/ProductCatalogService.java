package com.jiejie.fahuo.product;

import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 消费者商品目录查询服务。
 *
 * 本阶段只提供已上架商品、启用规格及图片信息。
 * 成交价格和实时库存必须由后续价格中心、库存服务在报价/下单时统一计算。
 */
@Service
public class ProductCatalogService {
    private final JdbcTemplate jdbcTemplate;
    private final String merchantCode;

    public ProductCatalogService(
            JdbcTemplate jdbcTemplate,
            @Value("${fahuo.consumer.merchant-code:fahuo}") String merchantCode
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.merchantCode = merchantCode;
    }

    /**
     * 款式编号或规格编号精确搜索。暂不启用模糊搜索，避免未确认的匹配规则。
     */
    public List<ProductSearchItem> search(String rawKeyword) {
        String keyword = rawKeyword == null ? "" : rawKeyword.trim();
        if (keyword.isEmpty() || keyword.length() > 64) {
            throw BusinessException.badRequest("PRODUCT_SEARCH_KEYWORD_INVALID", "请输入有效的商品编号");
        }

        String sql = """
                SELECT
                    p.id,
                    p.product_name,
                    p.style_code,
                    p.cover_image_url,
                    CASE WHEN p.style_code = ? THEN 'STYLE_CODE' ELSE 'SKU_CODE' END AS matched_by,
                    matched_sku.id AS matched_sku_id,
                    matched_sku.sku_code AS matched_sku_code,
                    matched_sku.color_name AS matched_color_name,
                    matched_sku.size_name AS matched_size_name,
                    EXISTS (
                        SELECT 1
                        FROM product_sku active_sku
                        WHERE active_sku.merchant_id = p.merchant_id
                          AND active_sku.product_id = p.id
                          AND active_sku.status = 1
                    ) AS has_available_sku
                FROM product p
                INNER JOIN sys_merchant m
                    ON m.id = p.merchant_id AND m.status = 1
                LEFT JOIN product_sku matched_sku
                    ON matched_sku.merchant_id = p.merchant_id
                   AND matched_sku.product_id = p.id
                   AND matched_sku.sku_code = ?
                   AND matched_sku.status = 1
                WHERE m.merchant_code = ?
                  AND p.style_code = ? OR (
                      m.merchant_code = ?
                      AND p.status = 1
                      AND p.deleted = 0
                      AND matched_sku.id IS NOT NULL
                  )
                ORDER BY p.sort_order DESC, p.id DESC
                LIMIT 30
                """;

        // 显式分组，确保款式编号命中也必须是当前商家已上架商品。
        String normalizedSql = sql.replace(
                "WHERE m.merchant_code = ?\n                  AND p.style_code = ? OR (\n                      m.merchant_code = ?\n                      AND p.status = 1\n                      AND p.deleted = 0\n                      AND matched_sku.id IS NOT NULL\n                  )",
                "WHERE m.merchant_code = ?\n                  AND p.status = 1\n                  AND p.deleted = 0\n                  AND (p.style_code = ? OR matched_sku.id IS NOT NULL)"
        );

        return jdbcTemplate.query(normalizedSql, (rs, rowNum) -> {
            long matchedSkuId = rs.getLong("matched_sku_id");
            MatchedSku matchedSku = rs.wasNull() ? null : new MatchedSku(
                    matchedSkuId,
                    rs.getString("matched_sku_code"),
                    rs.getString("matched_color_name"),
                    rs.getString("matched_size_name")
            );
            return new ProductSearchItem(
                    rs.getLong("id"),
                    rs.getString("product_name"),
                    rs.getString("style_code"),
                    rs.getString("cover_image_url"),
                    rs.getString("matched_by"),
                    matchedSku,
                    rs.getBoolean("has_available_sku")
            );
        }, keyword, keyword, merchantCode, keyword, merchantCode);
    }

    public ProductDetail getProduct(long productId) {
        String productSql = """
                SELECT p.id, p.merchant_id, p.product_name, p.style_code,
                       p.subtitle, p.description, p.detail_content, p.cover_image_url
                FROM product p
                INNER JOIN sys_merchant m ON m.id = p.merchant_id AND m.status = 1
                WHERE p.id = ?
                  AND m.merchant_code = ?
                  AND p.status = 1
                  AND p.deleted = 0
                """;

        List<ProductRow> products = jdbcTemplate.query(productSql, (rs, rowNum) -> new ProductRow(
                rs.getLong("id"),
                rs.getLong("merchant_id"),
                rs.getString("product_name"),
                rs.getString("style_code"),
                rs.getString("subtitle"),
                rs.getString("description"),
                rs.getString("detail_content"),
                rs.getString("cover_image_url")
        ), productId, merchantCode);

        if (products.isEmpty()) {
            throw BusinessException.notFound("PRODUCT_NOT_FOUND", "商品不存在或已下架");
        }

        ProductRow product = products.get(0);
        List<ProductImage> images = jdbcTemplate.query("""
                SELECT id, image_url, image_type
                FROM product_image
                WHERE merchant_id = ? AND product_id = ? AND image_type = 'DETAIL'
                ORDER BY sort_order ASC, id ASC
                """, (rs, rowNum) -> new ProductImage(
                rs.getLong("id"),
                rs.getString("image_url"),
                rs.getString("image_type")
        ), product.merchantId(), product.id());

        List<ProductSku> skus = jdbcTemplate.query("""
                SELECT id, sku_code, color_name, size_name, specification_json, image_url
                FROM product_sku
                WHERE merchant_id = ? AND product_id = ? AND status = 1
                ORDER BY sort_order ASC, id ASC
                """, (rs, rowNum) -> new ProductSku(
                rs.getLong("id"),
                rs.getString("sku_code"),
                rs.getString("color_name"),
                rs.getString("size_name"),
                rs.getString("specification_json"),
                rs.getString("image_url")
        ), product.merchantId(), product.id());

        return new ProductDetail(
                product.id(),
                product.productName(),
                product.styleCode(),
                product.subtitle(),
                product.description(),
                product.detailContent(),
                product.coverImage(),
                images,
                skus,
                !skus.isEmpty()
        );
    }

    public SkuDetail getSku(long skuId) {
        String sql = """
                SELECT s.id, s.product_id, p.product_name, p.style_code,
                       s.sku_code, s.color_name, s.size_name,
                       s.specification_json, s.image_url
                FROM product_sku s
                INNER JOIN product p ON p.id = s.product_id AND p.merchant_id = s.merchant_id
                INNER JOIN sys_merchant m ON m.id = s.merchant_id AND m.status = 1
                WHERE s.id = ?
                  AND m.merchant_code = ?
                  AND s.status = 1
                  AND p.status = 1
                  AND p.deleted = 0
                """;

        List<SkuDetail> rows = jdbcTemplate.query(sql, (rs, rowNum) -> new SkuDetail(
                rs.getLong("id"),
                rs.getLong("product_id"),
                rs.getString("product_name"),
                rs.getString("style_code"),
                rs.getString("sku_code"),
                rs.getString("color_name"),
                rs.getString("size_name"),
                rs.getString("specification_json"),
                rs.getString("image_url")
        ), skuId, merchantCode);

        if (rows.isEmpty()) {
            throw BusinessException.notFound("SKU_NOT_FOUND", "商品规格不存在或已停用");
        }
        return rows.get(0);
    }

    private record ProductRow(
            long id,
            long merchantId,
            String productName,
            String styleCode,
            String subtitle,
            String description,
            String detailContent,
            String coverImage
    ) {
    }

    public record ProductSearchItem(
            long id,
            String productName,
            String styleCode,
            String coverImage,
            String matchedBy,
            MatchedSku matchedSku,
            boolean hasAvailableSku
    ) {
    }

    public record MatchedSku(
            long id,
            String skuCode,
            String colorName,
            String sizeName
    ) {
    }

    public record ProductDetail(
            long id,
            String productName,
            String styleCode,
            String subtitle,
            String description,
            String detailContent,
            String coverImage,
            List<ProductImage> images,
            List<ProductSku> skus,
            boolean hasAvailableSku
    ) {
    }

    public record ProductImage(long id, String imageUrl, String imageType) {
    }

    public record ProductSku(
            long id,
            String skuCode,
            String colorName,
            String sizeName,
            String specificationJson,
            String imageUrl
    ) {
    }

    public record SkuDetail(
            long id,
            long productId,
            String productName,
            String styleCode,
            String skuCode,
            String colorName,
            String sizeName,
            String specificationJson,
            String imageUrl
    ) {
    }
}
