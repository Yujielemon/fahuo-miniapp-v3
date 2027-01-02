package com.jiejie.fahuo.product;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.regex.Pattern;

/**
 * 消费者商品目录查询服务。
 *
 * 本服务只提供已上架商品、启用规格及图片信息。
 * 成交价格通过 ConsumerPriceQuoteService 统一试算；实时库存仍由库存服务在报价/下单时校验。
 */
@Service
public class ProductCatalogService {
    private final JdbcTemplate jdbcTemplate;
    private final String merchantCode;
    // Same switch checkout allocates by: OFF shows the largest single active
    // warehouse, ON sums actual availability across active warehouses.
    @Value("${fahuo.consumer.multi-warehouse-checkout-enabled:false}")
    private boolean multiWarehouseCheckoutEnabled;

    public ProductCatalogService(
            JdbcTemplate jdbcTemplate,
            @Value("${fahuo.consumer.merchant-code:fahuo}") String merchantCode
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.merchantCode = merchantCode;
    }

    /** 商品名、款式编号、规格编号模糊搜索；精确编号优先排序。 */
    public List<ProductSearchItem> search(String rawKeyword) {
        String keyword = rawKeyword == null ? "" : rawKeyword.trim();
        if (keyword.isEmpty() || keyword.length() > 64) {
            throw BusinessException.badRequest("PRODUCT_SEARCH_KEYWORD_INVALID", "请输入搜索关键词");
        }

        String like = "%" + keyword.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        String sql = """
                SELECT
                    p.id,
                    p.product_name,
                    p.style_code,
                    p.cover_image_url,
                    CASE WHEN p.style_code = ? THEN 'STYLE_CODE' WHEN matched_sku.sku_code = ? THEN 'SKU_CODE' WHEN p.product_name LIKE ? ESCAPE '\\\\' THEN 'PRODUCT_NAME' WHEN p.style_code LIKE ? ESCAPE '\\\\' THEN 'STYLE_CODE' ELSE 'SKU_CODE' END AS matched_by,
                    matched_sku.id AS matched_sku_id,
                    matched_sku.sku_code AS matched_sku_code,
                    matched_sku.color_name AS matched_color_name,
                    matched_sku.size_name AS matched_size_name,
                    matched_sku.image_url AS matched_image_url,
                    EXISTS (
                        SELECT 1
                        FROM product_sku active_sku
                        WHERE active_sku.merchant_id = p.merchant_id
                          AND active_sku.product_id = p.id
                          AND active_sku.deleted = 0
                          AND active_sku.status = 1
                    ) AS has_available_sku
                FROM product p
                INNER JOIN sys_merchant m
                    ON m.id = p.merchant_id AND m.status = 1
                LEFT JOIN product_sku matched_sku
                    ON matched_sku.id = (
                        SELECT candidate.id FROM product_sku candidate
                        WHERE candidate.merchant_id = p.merchant_id
                          AND candidate.product_id = p.id
                          AND candidate.deleted = 0
                          AND candidate.sku_code LIKE ? ESCAPE '\\\\'
                          AND candidate.status = 1
                        ORDER BY CASE WHEN candidate.sku_code = ? THEN 0 ELSE 1 END, candidate.sort_order ASC, candidate.id ASC
                        LIMIT 1
                    )
                WHERE m.merchant_code = ?
                  AND p.status = 1
                  AND p.deleted = 0
                  AND p.visibility = 'PUBLIC'
                  AND (p.product_name LIKE ? ESCAPE '\\\\' OR p.style_code LIKE ? ESCAPE '\\\\' OR matched_sku.id IS NOT NULL)
                ORDER BY CASE WHEN p.style_code = ? OR matched_sku.sku_code = ? THEN 0 ELSE 1 END, p.sort_order DESC, p.id DESC
                LIMIT 30
                """;

        return jdbcTemplate.query(sql, (rs, rowNum) -> {
            long matchedSkuId = rs.getLong("matched_sku_id");
            MatchedSku matchedSku = rs.wasNull() ? null : new MatchedSku(
                    matchedSkuId,
                    rs.getString("matched_sku_code"),
                    rs.getString("matched_color_name"),
                    rs.getString("matched_size_name"),
                    rs.getString("matched_image_url")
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
        }, keyword, keyword, like, like, like, keyword, merchantCode, like, like, keyword, keyword);
    }

    /** Keyset pagination over the merchant's public assortment, not a sales ranking. */
    public CatalogPage catalog(Integer afterSort, Long afterId, int size) {
        if(size<1||size>20||(afterSort==null)!=(afterId==null)||(afterId!=null&&afterId<1))
            throw BusinessException.badRequest("PRODUCT_CATALOG_CURSOR_INVALID","商品列表分页参数无效");
        String cursor=afterId==null?"":" AND (p.sort_order < ? OR (p.sort_order = ? AND p.id < ?))";
        String sql="""
            SELECT p.id,p.product_name,p.style_code,p.cover_image_url,p.sort_order,
                s.id AS sku_id,s.sku_code,s.color_name,s.size_name,s.image_url,
                (SELECT COUNT(*) FROM product_sku a WHERE a.merchant_id=p.merchant_id AND a.product_id=p.id AND a.deleted=0 AND a.status=1) AS sku_count
            FROM product p JOIN sys_merchant m ON m.id=p.merchant_id AND m.status=1
            LEFT JOIN product_sku s ON s.id=(
                SELECT a.id FROM product_sku a WHERE a.merchant_id=p.merchant_id AND a.product_id=p.id AND a.deleted=0 AND a.status=1
                ORDER BY a.sort_order ASC,a.id ASC LIMIT 1
            ) AND s.merchant_id=p.merchant_id AND s.product_id=p.id AND s.deleted=0 AND s.status=1
            WHERE m.merchant_code=? AND p.status=1 AND p.deleted=0 AND p.visibility='PUBLIC'
            """+cursor+" ORDER BY p.sort_order DESC,p.id DESC LIMIT ?";
        Object[] args=afterId==null?new Object[]{merchantCode,size+1}:new Object[]{merchantCode,afterSort,afterSort,afterId,size+1};
        List<CatalogItem> rows=jdbcTemplate.query(sql,(rs,n)->{
            long sku=rs.getLong("sku_id");
            CatalogSku representative=rs.wasNull()?null:new CatalogSku(sku,rs.getString("sku_code"),rs.getString("color_name"),rs.getString("size_name"),rs.getString("image_url"));
            return new CatalogItem(rs.getLong("id"),rs.getString("product_name"),rs.getString("style_code"),rs.getString("cover_image_url"),rs.getInt("sort_order"),representative,rs.getLong("sku_count"));
        },args);
        boolean more=rows.size()>size;
        List<CatalogItem> items=List.copyOf(rows.subList(0,Math.min(size,rows.size())));
        CatalogItem last=items.isEmpty()?null:items.get(items.size()-1);
        return new CatalogPage(items,more,more?last.sortOrder():null,more?last.id():null);
    }
    public record CatalogSku(long id,String skuCode,String colorName,String sizeName,String imageUrl){}
    // sortOrder is merchandising order with no mini-program dependency
    // (pagination uses CatalogPage.nextSort); keep the accessor, hide
    // the field from anonymous callers (V7-028).
    public record CatalogItem(long id,String productName,String styleCode,String coverImage,@JsonIgnore int sortOrder,CatalogSku representativeSku,long skuCount){}
    public record CatalogPage(List<CatalogItem> items,boolean hasMore,Integer nextSort,Long nextId){}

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
                  AND p.visibility = 'PUBLIC'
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
                SELECT s.id, s.sku_code, s.color_name, s.size_name, s.specification_json, s.image_url,
                    COALESCE((SELECT %s
                        FROM inventory i JOIN warehouse w ON w.merchant_id=i.merchant_id AND w.id=i.warehouse_id AND w.status=1
                        WHERE i.merchant_id=s.merchant_id AND i.sku_id=s.id),0) AS available_quantity,
                    (SELECT MIN(i.warning_qty)
                        FROM inventory i JOIN warehouse w ON w.merchant_id=i.merchant_id AND w.id=i.warehouse_id AND w.status=1
                        WHERE i.merchant_id=s.merchant_id AND i.sku_id=s.id) AS stock_threshold
                FROM product_sku s
                WHERE s.merchant_id = ? AND s.product_id = ? AND s.deleted = 0 AND s.status = 1
                ORDER BY s.sort_order ASC, s.id ASC
                """.formatted(availableAggregate()), (rs, rowNum) -> {
            long available = rs.getLong("available_quantity");
            return new ProductSku(
                rs.getLong("id"),
                rs.getString("sku_code"),
                rs.getString("color_name"),
                rs.getString("size_name"),
                publicSpecificationJson(rs.getString("specification_json")),
                rs.getString("image_url"),
                (int) Math.min(999, available),
                StockLevel.of(available, rs.getObject("stock_threshold", Long.class))
            );
        }, product.merchantId(), product.id());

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
        return getSku(skuId, 1);
    }

    /**
     * Stock refresh for one SKU and the quantity the consumer picked.
     * The response carries only the display tier plus whether that exact
     * quantity can be fulfilled (V7-028); the sellable count itself
     * never serializes. Quantity is validated 1..999, never capped by
     * the display threshold.
     */
    public SkuDetail getSku(long skuId, int quantity) {
        if (quantity < 1 || quantity > 999) {
            throw BusinessException.badRequest("SKU_QUANTITY_INVALID", "购买数量必须为1至999");
        }
        String sql = """
                SELECT s.id, s.product_id, p.product_name, p.style_code,
                       s.sku_code, s.color_name, s.size_name,
                       s.specification_json, s.image_url,
                       COALESCE((SELECT %s
                         FROM inventory i JOIN warehouse w ON w.merchant_id=i.merchant_id AND w.id=i.warehouse_id AND w.status=1
                         WHERE i.merchant_id=s.merchant_id AND i.sku_id=s.id),0) AS available_quantity,
                       (SELECT MIN(i.warning_qty)
                         FROM inventory i JOIN warehouse w ON w.merchant_id=i.merchant_id AND w.id=i.warehouse_id AND w.status=1
                         WHERE i.merchant_id=s.merchant_id AND i.sku_id=s.id) AS stock_threshold
                FROM product_sku s
                INNER JOIN product p ON p.id = s.product_id AND p.merchant_id = s.merchant_id
                INNER JOIN sys_merchant m ON m.id = s.merchant_id AND m.status = 1
                WHERE s.id = ?
                  AND m.merchant_code = ?
                  AND s.deleted = 0
                  AND s.status = 1
                  AND p.status = 1
                  AND p.deleted = 0
                  AND p.visibility = 'PUBLIC'
                """.formatted(availableAggregate());

        List<SkuDetail> rows = jdbcTemplate.query(sql, (rs, rowNum) -> {
            long available = rs.getLong("available_quantity");
            return new SkuDetail(
                rs.getLong("id"),
                rs.getLong("product_id"),
                rs.getString("product_name"),
                rs.getString("style_code"),
                rs.getString("sku_code"),
                rs.getString("color_name"),
                rs.getString("size_name"),
                rs.getString("specification_json"),
                rs.getString("image_url"),
                (int) Math.min(999, available),
                StockLevel.of(available, rs.getObject("stock_threshold", Long.class)),
                available >= quantity
            );
        }, skuId, merchantCode);

        if (rows.isEmpty()) {
            throw BusinessException.notFound("SKU_NOT_FOUND", "商品规格不存在或已停用");
        }
        return rows.get(0);
    }

    /**
     * Sellable-quantity aggregate under the checkout switch. Actual
     * availability per warehouse is clamped at zero so a damaged row can
     * never subtract from what other warehouses can sell.
     */
    private String availableAggregate() {
        return multiWarehouseCheckoutEnabled
                ? "SUM(GREATEST(i.on_hand_qty-i.reserved_qty,0))"
                : "MAX(GREATEST(i.on_hand_qty-i.reserved_qty,0))";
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
            // Match provenance is a ranking internal; the search page
            // renders matchedSku, never matchedBy (V7-028).
            @JsonIgnore String matchedBy,
            MatchedSku matchedSku,
            boolean hasAvailableSku
    ) {
    }

    public record MatchedSku(
            long id,
            String skuCode,
            String colorName,
            String sizeName,
            String imageUrl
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
            // Derived from skus being non-empty; the product page reads
            // skus directly (V7-028).
            @JsonIgnore boolean hasAvailableSku
    ) {
    }

    public record ProductImage(long id, String imageUrl,
                               // Always DETAIL in the public query; the
                               // gallery reads id + imageUrl only.
                               @JsonIgnore String imageType) {
    }

    public record ProductSku(
            long id,
            String skuCode,
            String colorName,
            String sizeName,
            String specificationJson,
            String imageUrl,
            // Exact sellable quantity is internal only (V7-028 stock
            // tiering): consumers receive stockLevel, never the count.
            @JsonIgnore int availableQuantity,
            StockLevel stockLevel
    ) {
    }

    // The mini program's stock refresh reads id/productId/stockLevel/
    // quantityAvailable only; descriptive fields duplicate the product
    // detail payload, specificationJson must not bypass the public
    // specification filter, and the exact sellable quantity must not
    // reach consumers, so none of them serialize here (V7-028).
    // Accessors remain for backend/tests.
    public record SkuDetail(
            long id,
            long productId,
            @JsonIgnore String productName,
            @JsonIgnore String styleCode,
            @JsonIgnore String skuCode,
            @JsonIgnore String colorName,
            @JsonIgnore String sizeName,
            @JsonIgnore String specificationJson,
            @JsonIgnore String imageUrl,
            @JsonIgnore int availableQuantity,
            StockLevel stockLevel,
            boolean quantityAvailable
    ) {
    }

    private static final ObjectMapper SPEC_MAPPER = new ObjectMapper();
    // Mirrors the mini program's display filter (utils/product-selection
    // INTERNAL_SPEC_KEY): merchant-entered specification JSON must not
    // carry internal cost/supplier/note keys to anonymous callers. The
    // frontend filter alone only hid them on screen while the raw JSON
    // stayed readable in the response (V7-028).
    private static final Pattern INTERNAL_SPEC_KEY = Pattern.compile(
            "内部|成本|供应商|进价|底价|备注|internal|cost|supplier|remark|note",
            Pattern.CASE_INSENSITIVE);

    /**
     * Strips internal-looking keys from merchant specification JSON for
     * the public detail payload. Supports the object form
     * ({label: value}) and the array form ([{label/name, value/text}]).
     * Unparseable or scalar content fails closed to an empty object,
     * matching the mini program rendering nothing for it.
     */
    static String publicSpecificationJson(String raw) {
        if (raw == null || raw.isBlank()) return raw;
        try {
            JsonNode root = SPEC_MAPPER.readTree(raw);
            if (root.isObject()) {
                ObjectNode cleaned = SPEC_MAPPER.createObjectNode();
                root.fields().forEachRemaining(entry -> {
                    if (!INTERNAL_SPEC_KEY.matcher(entry.getKey()).find()) {
                        cleaned.set(entry.getKey(), entry.getValue());
                    }
                });
                return SPEC_MAPPER.writeValueAsString(cleaned);
            }
            if (root.isArray()) {
                ArrayNode cleaned = SPEC_MAPPER.createArrayNode();
                for (JsonNode row : root) {
                    String label = row.isObject()
                            ? row.path("label").asText(row.path("name").asText(""))
                            : "";
                    if (!INTERNAL_SPEC_KEY.matcher(label).find()) {
                        cleaned.add(row);
                    }
                }
                return SPEC_MAPPER.writeValueAsString(cleaned);
            }
            return "{}";
        } catch (Exception exception) {
            return "{}";
        }
    }
}
