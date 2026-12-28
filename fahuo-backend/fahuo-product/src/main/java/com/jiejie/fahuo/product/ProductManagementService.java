package com.jiejie.fahuo.product;

import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.List;

@Service
public class ProductManagementService {
    private final JdbcTemplate jdbc;

    public ProductManagementService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public ProductPage listProducts(long merchantId, String rawKeyword, Integer status,
                                    Long categoryId, int rawPage, int rawPageSize) {
        int page = Math.max(1, rawPage);
        int pageSize = Math.min(100, Math.max(1, rawPageSize));
        String keyword = rawKeyword == null ? "" : rawKeyword.trim();

        StringBuilder where = new StringBuilder(" WHERE p.merchant_id=? AND p.deleted=0 ");
        List<Object> args = new ArrayList<>();
        args.add(merchantId);

        if (!keyword.isEmpty()) {
            String like = "%" + keyword + "%";
            where.append("""
                     AND (
                       p.product_name LIKE ?
                       OR p.style_code LIKE ?
                       OR EXISTS (
                         SELECT 1 FROM product_sku s
                         WHERE s.merchant_id=p.merchant_id
                           AND s.product_id=p.id
                           AND s.deleted=0
                           AND s.sku_code LIKE ?
                       )
                     )
                    """);
            args.add(like);
            args.add(like);
            args.add(like);
        }
        if (status != null) {
            where.append(" AND p.status=?");
            args.add(status);
        }
        if (categoryId != null) {
            where.append(" AND p.category_id=?");
            args.add(categoryId);
        }

        Long totalValue = jdbc.queryForObject(
                "SELECT COUNT(*) FROM product p" + where,
                Long.class,
                args.toArray()
        );
        long total = totalValue == null ? 0 : totalValue;

        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(pageSize);
        pageArgs.add((page - 1) * pageSize);

        String sql = """
                SELECT p.id, p.product_name, p.style_code, p.category_id,
                       c.category_name, p.status, p.sort_order, p.cover_image_url, p.base_price,
                       (SELECT COUNT(*) FROM product_sku s
                        WHERE s.merchant_id=p.merchant_id AND s.product_id=p.id AND s.deleted=0) AS sku_count,
                       (SELECT COUNT(*) FROM product_sku s
                        WHERE s.merchant_id=p.merchant_id AND s.product_id=p.id AND s.deleted=0 AND s.status=1) AS active_sku_count,
                       p.updated_at
                FROM product p
                LEFT JOIN product_category c
                  ON c.id=p.category_id AND c.merchant_id=p.merchant_id
                """ + where + " " + """
                ORDER BY p.sort_order DESC, p.id DESC
                LIMIT ? OFFSET ?
                """;

        List<ProductListItem> items = jdbc.query(sql, (rs, rowNum) -> new ProductListItem(
                rs.getLong("id"),
                rs.getString("product_name"),
                rs.getString("style_code"),
                nullableLong(rs, "category_id"),
                rs.getString("category_name"),
                rs.getInt("status"),
                rs.getInt("sort_order"),
                rs.getString("cover_image_url"),
                rs.getBigDecimal("base_price"),
                rs.getInt("sku_count"),
                rs.getInt("active_sku_count"),
                rs.getTimestamp("updated_at").toLocalDateTime()
        ), pageArgs.toArray());

        return new ProductPage(items, total, page, pageSize);
    }

    public ProductDetail getProduct(long merchantId, long productId) {
        List<ProductDetailBase> rows = jdbc.query("""
                SELECT p.id, p.category_id, c.category_name, p.product_name, p.style_code,
                       p.subtitle, p.description, p.detail_content, p.cover_image_url, p.base_price,
                       p.status, p.sort_order, p.updated_at
                FROM product p
                LEFT JOIN product_category c
                  ON c.id=p.category_id AND c.merchant_id=p.merchant_id
                WHERE p.merchant_id=? AND p.id=? AND p.deleted=0
                """, (rs, rowNum) -> new ProductDetailBase(
                rs.getLong("id"),
                nullableLong(rs, "category_id"),
                rs.getString("category_name"),
                rs.getString("product_name"),
                rs.getString("style_code"),
                rs.getString("subtitle"),
                rs.getString("description"),
                rs.getString("detail_content"),
                rs.getString("cover_image_url"),
                rs.getBigDecimal("base_price"),
                rs.getInt("status"),
                rs.getInt("sort_order"),
                rs.getTimestamp("updated_at").toLocalDateTime()
        ), merchantId, productId);

        if (rows.isEmpty()) {
            throw BusinessException.notFound("PRODUCT_NOT_FOUND", "商品不存在");
        }

        ProductDetailBase product = rows.get(0);
        List<ProductSkuView> skus = jdbc.query("""
                SELECT id, sku_code, color_name, size_name, specification_json,
                       image_url, base_price, status, sort_order
                FROM product_sku
                WHERE merchant_id=? AND product_id=? AND deleted=0
                ORDER BY sort_order DESC, id ASC
                """, (rs, rowNum) -> new ProductSkuView(
                rs.getLong("id"),
                rs.getString("sku_code"),
                rs.getString("color_name"),
                rs.getString("size_name"),
                rs.getString("specification_json"),
                rs.getString("image_url"),
                rs.getBigDecimal("base_price"),
                rs.getInt("status"),
                rs.getInt("sort_order")
        ), merchantId, productId);

        List<ProductImageView> images = jdbc.query("""
                SELECT id, image_url, image_type, sku_id, sort_order
                FROM product_image
                WHERE merchant_id=? AND product_id=?
                ORDER BY image_type ASC, sort_order ASC, id ASC
                """, (rs, rowNum) -> new ProductImageView(
                rs.getLong("id"),
                rs.getString("image_url"),
                rs.getString("image_type"),
                nullableLong(rs, "sku_id"),
                rs.getInt("sort_order")
        ), merchantId, productId);

        return new ProductDetail(
                product.id(), product.categoryId(), product.categoryName(),
                product.productName(), product.styleCode(), product.subtitle(),
                product.description(), product.detailContent(), product.coverImageUrl(), product.basePrice(),
                product.status(), product.sortOrder(), product.updatedAt(), skus, images
        );
    }

    @Transactional
    public long createProduct(long merchantId, ProductSaveCommand command) {
        String productName = required(command.productName(), "商品名称");
        String styleCode = required(command.styleCode(), "款式编号");
        validateCategory(merchantId, command.categoryId());
        ensureUniqueStyleCode(merchantId, styleCode, null);

        KeyHolder key = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement("""
                    INSERT INTO product
                      (merchant_id, category_id, style_code, product_name, subtitle,
                       description, detail_content, cover_image_url, status, sort_order,
                       deleted, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, ?, 0, NOW(3), NOW(3))
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, merchantId);
            if (command.categoryId() == null) ps.setNull(2, java.sql.Types.BIGINT);
            else ps.setLong(2, command.categoryId());
            ps.setString(3, styleCode);
            ps.setString(4, productName);
            ps.setString(5, trimToNull(command.subtitle()));
            ps.setString(6, trimToNull(command.description()));
            ps.setString(7, trimToNull(command.detailContent()));
            ps.setString(8, trimToNull(command.coverImageUrl()));
            ps.setInt(9, command.sortOrder() == null ? 0 : command.sortOrder());
            return ps;
        }, key);
        return generatedId(key);
    }

    @Transactional
    public void updateProduct(long merchantId, long productId, ProductSaveCommand command) {
        ensureProduct(merchantId, productId);
        String productName = required(command.productName(), "商品名称");
        String styleCode = required(command.styleCode(), "款式编号");
        validateCategory(merchantId, command.categoryId());
        ensureUniqueStyleCode(merchantId, styleCode, productId);

        int changed = jdbc.update("""
                UPDATE product
                SET category_id=?, style_code=?, product_name=?, subtitle=?,
                    description=?, detail_content=?, cover_image_url=?,
                    sort_order=?, updated_at=NOW(3)
                WHERE merchant_id=? AND id=? AND deleted=0
                """,
                command.categoryId(), styleCode, productName, trimToNull(command.subtitle()),
                trimToNull(command.description()), trimToNull(command.detailContent()),
                trimToNull(command.coverImageUrl()), command.sortOrder() == null ? 0 : command.sortOrder(),
                merchantId, productId);
        if (changed != 1) throw BusinessException.notFound("PRODUCT_NOT_FOUND", "商品不存在");
    }

    @Transactional
    public void setProductStatus(long merchantId, long productId, boolean published) {
        ensureProduct(merchantId, productId);
        if (published) {
            Integer skuCount = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM product_sku
                    WHERE merchant_id=? AND product_id=? AND deleted=0 AND status=1
                    """, Integer.class, merchantId, productId);
            if (skuCount == null || skuCount == 0) {
                throw BusinessException.conflict("PRODUCT_SKU_REQUIRED", "商品至少需要一个启用的规格才能上架");
            }
        }
        jdbc.update("""
                UPDATE product SET status=?, updated_at=NOW(3)
                WHERE merchant_id=? AND id=? AND deleted=0
                """, published ? 1 : 0, merchantId, productId);
    }

    @Transactional
    public SkuSaveResult createSku(long merchantId, long productId, SkuSaveCommand command) {
        ensureProduct(merchantId, productId);
        String skuCode = required(command.skuCode(), "规格编号");
        validateSpecificationJson(command.specificationJson());
        String colorName = trimToNull(command.colorName());
        String sizeName = normalizeSizeName(command.sizeName());
        ensureNoDuplicateSize(merchantId, productId, colorName, sizeName, null);
        RenamedDeletedSku renamed = releaseDeletedSkuCode(merchantId, skuCode, null);

        KeyHolder key = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement("""
                    INSERT INTO product_sku
                      (merchant_id, product_id, sku_code, color_name, size_name,
                       specification_json, image_url, status, sort_order, deleted, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0, NOW(3), NOW(3))
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, merchantId);
            ps.setLong(2, productId);
            ps.setString(3, skuCode);
            ps.setString(4, colorName);
            ps.setString(5, sizeName);
            ps.setString(6, normalizeSpecificationJson(command.specificationJson()));
            ps.setString(7, trimToNull(command.imageUrl()));
            ps.setInt(8, command.status() == null ? 1 : command.status());
            ps.setInt(9, command.sortOrder() == null ? 0 : command.sortOrder());
            return ps;
        }, key);
        return new SkuSaveResult(generatedId(key), renamed);
    }

    @Transactional
    public SkuSaveResult updateSku(long merchantId, long skuId, SkuSaveCommand command) {
        List<long[]> skuRows = jdbc.query("""
                SELECT product_id, deleted FROM product_sku WHERE merchant_id=? AND id=?
                """, (rs, rowNum) -> new long[]{rs.getLong(1), rs.getLong(2)}, merchantId, skuId);
        if (skuRows.isEmpty() || skuRows.get(0)[1] == 1) {
            throw BusinessException.notFound("SKU_NOT_FOUND", "商品规格不存在或已删除");
        }
        long productId = skuRows.get(0)[0];
        Integer productStatus = jdbc.queryForObject(
                "SELECT status FROM product WHERE merchant_id=? AND id=? AND deleted=0 FOR UPDATE",
                Integer.class, merchantId, productId);
        if (productStatus != null && productStatus == 1
                && command.status() != null && command.status() == 0) {
            Integer activeSkuCount = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM product_sku
                    WHERE merchant_id=? AND product_id=? AND deleted=0 AND status=1
                    """, Integer.class, merchantId, productId);
            if (activeSkuCount != null && activeSkuCount <= 1) {
                throw BusinessException.conflict(
                        "PRODUCT_LAST_ACTIVE_SKU",
                        "商品已上架，不能停用最后一个启用规格；请先下架商品或启用其他规格");
            }
        }
        String skuCode = required(command.skuCode(), "规格编号");
        validateSpecificationJson(command.specificationJson());
        String colorName = trimToNull(command.colorName());
        String sizeName = normalizeSizeName(command.sizeName());
        ensureNoDuplicateSize(merchantId, productId, colorName, sizeName, skuId);
        RenamedDeletedSku renamed = releaseDeletedSkuCode(merchantId, skuCode, skuId);

        jdbc.update("""
                UPDATE product_sku
                SET sku_code=?, color_name=?, size_name=?, specification_json=?,
                    image_url=?, status=?, sort_order=?, updated_at=NOW(3)
                WHERE merchant_id=? AND id=? AND deleted=0
                """,
                skuCode, colorName, sizeName,
                normalizeSpecificationJson(command.specificationJson()), trimToNull(command.imageUrl()),
                command.status() == null ? 1 : command.status(),
                command.sortOrder() == null ? 0 : command.sortOrder(), merchantId, skuId);
        return new SkuSaveResult(skuId, renamed);
    }

    /**
     * Logical delete (V51): the row stays for orders/inventory/history, only
     * deleted=1 (and status=0 as a second line of defence so any status=1
     * sellable check also excludes it). Returns the sku_code for the
     * operation log. Reusing the code later renames this row (see
     * releaseDeletedSkuCode) so the code can be created again.
     */
    @Transactional
    public String deleteSku(long merchantId, long skuId) {
        List<Long> productIds = jdbc.query("""
                SELECT product_id FROM product_sku WHERE merchant_id=? AND id=?
                """, (rs, rowNum) -> rs.getLong(1), merchantId, skuId);
        if (productIds.isEmpty()) {
            throw BusinessException.notFound("SKU_NOT_FOUND", "商品规格不存在");
        }
        long productId = productIds.get(0);
        // Lock the product first, same order as updateSku/setProductStatus,
        // so publish/disable/delete cannot race past the last-active guard.
        Integer productStatus = jdbc.queryForObject(
                "SELECT status FROM product WHERE merchant_id=? AND id=? AND deleted=0 FOR UPDATE",
                Integer.class, merchantId, productId);
        List<Object[]> rows = jdbc.query("""
                SELECT sku_code, status, deleted FROM product_sku
                WHERE merchant_id=? AND id=? FOR UPDATE
                """, (rs, rowNum) -> new Object[]{
                        rs.getString(1), rs.getInt(2), rs.getInt(3)}, merchantId, skuId);
        if (rows.isEmpty()) {
            throw BusinessException.notFound("SKU_NOT_FOUND", "商品规格不存在");
        }
        String skuCode = (String) rows.get(0)[0];
        int skuStatus = (Integer) rows.get(0)[1];
        int deleted = (Integer) rows.get(0)[2];
        if (deleted == 1) {
            throw BusinessException.conflict("SKU_ALREADY_DELETED", "规格已被删除，不能重复删除");
        }
        if (productStatus != null && productStatus == 1 && skuStatus == 1) {
            Integer activeSkuCount = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM product_sku
                    WHERE merchant_id=? AND product_id=? AND deleted=0 AND status=1
                    """, Integer.class, merchantId, productId);
            if (activeSkuCount != null && activeSkuCount <= 1) {
                throw BusinessException.conflict(
                        "PRODUCT_LAST_ACTIVE_SKU",
                        "商品已上架，不能删除最后一个启用规格；请先下架商品或启用其他规格");
            }
        }
        int changed = jdbc.update("""
                UPDATE product_sku
                SET deleted=1, status=0, updated_at=NOW(3)
                WHERE merchant_id=? AND id=? AND deleted=0
                """, merchantId, skuId);
        if (changed != 1) {
            throw BusinessException.conflict("SKU_ALREADY_DELETED", "规格已被删除，不能重复删除");
        }
        return skuCode;
    }

    @Transactional
    public void replaceImages(long merchantId, long productId, List<ImageCommand> commands) {
        ensureProduct(merchantId, productId);
        List<ImageCommand> images = commands == null ? List.of() : commands;
        if (images.size() > 30) {
            throw BusinessException.badRequest("PRODUCT_IMAGE_LIMIT", "单个商品最多维护30张详情图片");
        }

        for (ImageCommand image : images) {
            if (!StringUtils.hasText(image.imageUrl()) || image.imageUrl().trim().length() > 512) {
                throw BusinessException.badRequest("PRODUCT_IMAGE_URL_INVALID", "图片地址不能为空且不能超过512个字符");
            }
        }

        // 本接口只维护详情图片，不触碰 product_image 中其他类型的图片记录。
        jdbc.update("""
                DELETE FROM product_image
                WHERE merchant_id=? AND product_id=? AND image_type='DETAIL'
                """, merchantId, productId);
        for (ImageCommand image : images) {
            jdbc.update("""
                    INSERT INTO product_image
                      (merchant_id, product_id, sku_id, image_url, image_type, sort_order, created_at)
                    VALUES (?, ?, NULL, ?, 'DETAIL', ?, NOW(3))
                    """, merchantId, productId, image.imageUrl().trim(),
                    image.sortOrder() == null ? 0 : image.sortOrder());
        }
    }

    public List<CategoryView> listCategories(long merchantId) {
        return jdbc.query("""
                SELECT id, parent_id, category_name, sort_order, status
                FROM product_category
                WHERE merchant_id=?
                ORDER BY sort_order DESC, id ASC
                """, (rs, rowNum) -> new CategoryView(
                rs.getLong("id"), nullableLong(rs, "parent_id"),
                rs.getString("category_name"), rs.getInt("sort_order"), rs.getInt("status")
        ), merchantId);
    }

    @Transactional
    public long createCategory(long merchantId, CategorySaveCommand command) {
        String name = required(command.categoryName(), "分类名称");
        validateParentCategory(merchantId, command.parentId());
        ensureUniqueCategoryName(merchantId, name, null);
        KeyHolder key = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement("""
                    INSERT INTO product_category
                      (merchant_id, parent_id, category_name, sort_order, status, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, NOW(3), NOW(3))
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, merchantId);
            if (command.parentId() == null) ps.setNull(2, java.sql.Types.BIGINT);
            else ps.setLong(2, command.parentId());
            ps.setString(3, name);
            ps.setInt(4, command.sortOrder() == null ? 0 : command.sortOrder());
            ps.setInt(5, command.status() == null ? 1 : command.status());
            return ps;
        }, key);
        return generatedId(key);
    }

    @Transactional
    public void updateCategory(long merchantId, long categoryId, CategorySaveCommand command) {
        ensureCategory(merchantId, categoryId);
        String name = required(command.categoryName(), "分类名称");
        validateParentCategory(merchantId, command.parentId());
        if (command.parentId() != null) {
            if (command.parentId() == categoryId || isDescendant(merchantId, categoryId, command.parentId())) {
                throw BusinessException.conflict("CATEGORY_PARENT_CYCLE", "不能将分类移动到自身或其子分类下");
            }
        }
        ensureUniqueCategoryName(merchantId, name, categoryId);
        jdbc.update("""
                UPDATE product_category
                SET parent_id=?, category_name=?, sort_order=?, status=?, updated_at=NOW(3)
                WHERE merchant_id=? AND id=?
                """, command.parentId(), name,
                command.sortOrder() == null ? 0 : command.sortOrder(),
                command.status() == null ? 1 : command.status(), merchantId, categoryId);
    }

    @Transactional
    public void setCategoryStatus(long merchantId, long categoryId, int status) {
        ensureCategory(merchantId, categoryId);
        jdbc.update("""
                UPDATE product_category SET status=?, updated_at=NOW(3)
                WHERE merchant_id=? AND id=?
                """, status, merchantId, categoryId);
    }

    private void ensureProduct(long merchantId, long productId) {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM product WHERE merchant_id=? AND id=? AND deleted=0
                """, Integer.class, merchantId, productId);
        if (count == null || count == 0) {
            throw BusinessException.notFound("PRODUCT_NOT_FOUND", "商品不存在");
        }
    }

    private void ensureCategory(long merchantId, long categoryId) {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM product_category WHERE merchant_id=? AND id=?
                """, Integer.class, merchantId, categoryId);
        if (count == null || count == 0) {
            throw BusinessException.notFound("CATEGORY_NOT_FOUND", "商品分类不存在");
        }
    }

    private void validateCategory(long merchantId, Long categoryId) {
        if (categoryId == null) return;
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM product_category
                WHERE merchant_id=? AND id=? AND status=1
                """, Integer.class, merchantId, categoryId);
        if (count == null || count == 0) {
            throw BusinessException.badRequest("PRODUCT_CATEGORY_INVALID", "商品分类不存在或已停用");
        }
    }

    private void validateParentCategory(long merchantId, Long parentId) {
        if (parentId == null) return;
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM product_category
                WHERE merchant_id=? AND id=? AND status=1
                """, Integer.class, merchantId, parentId);
        if (count == null || count == 0) {
            throw BusinessException.badRequest("CATEGORY_PARENT_INVALID", "上级分类不存在或已停用");
        }
    }

    private boolean isDescendant(long merchantId, long categoryId, long possibleDescendant) {
        Integer count = jdbc.queryForObject("""
                WITH RECURSIVE descendants AS (
                    SELECT id FROM product_category WHERE merchant_id=? AND parent_id=?
                    UNION ALL
                    SELECT c.id FROM product_category c
                    INNER JOIN descendants d ON c.parent_id=d.id
                    WHERE c.merchant_id=?
                )
                SELECT COUNT(*) FROM descendants WHERE id=?
                """, Integer.class, merchantId, categoryId, merchantId, possibleDescendant);
        return count != null && count > 0;
    }

    private void ensureUniqueCategoryName(long merchantId, String name, Long excludedId) {
        Integer count;
        if (excludedId == null) {
            count = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM product_category
                    WHERE merchant_id=? AND category_name=?
                    """, Integer.class, merchantId, name);
        } else {
            count = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM product_category
                    WHERE merchant_id=? AND category_name=? AND id<>?
                    """, Integer.class, merchantId, name, excludedId);
        }
        if (count != null && count > 0) {
            throw BusinessException.conflict("CATEGORY_NAME_EXISTS", "同一商家下分类名称不能重复");
        }
    }

    private void ensureUniqueStyleCode(long merchantId, String code, Long excludedId) {
        Integer count;
        if (excludedId == null) {
            count = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM product
                    WHERE merchant_id=? AND style_code=? AND deleted=0
                    """, Integer.class, merchantId, code);
        } else {
            count = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM product
                    WHERE merchant_id=? AND style_code=? AND id<>? AND deleted=0
                    """, Integer.class, merchantId, code, excludedId);
        }
        if (count != null && count > 0) {
            throw BusinessException.conflict("PRODUCT_STYLE_CODE_EXISTS", "款式编号已存在");
        }
    }

    /**
     * Code reuse after logical delete: an active SKU with the same code
     * still conflicts. A deleted SKU holding the code is renamed to
     * "{code}-已删除-{yyyyMMddHHmm}" using the deleted row's deletion
     * time (its updated_at, stamped by deleteSku; no deleted_at column),
     * truncated to the 64-char column, seconds/old-id appended on
     * collision, so the code is free
     * for the new SKU. The deleted row keeps deleted=1 and all its data;
     * rows referencing it by id (inventory, purchase, ...) still point to
     * it, and order snapshots are untouched. Caller logs the rename.
     */
    private RenamedDeletedSku releaseDeletedSkuCode(long merchantId, String code, Long excludedId) {
        List<Object[]> rows;
        if (excludedId == null) {
            rows = jdbc.query("""
                    SELECT id, deleted, UNIX_TIMESTAMP(updated_at) FROM product_sku
                    WHERE merchant_id=? AND sku_code=? FOR UPDATE
                    """, (rs, rowNum) -> new Object[]{rs.getLong(1), rs.getInt(2),
                            java.time.Instant.ofEpochSecond(rs.getLong(3))},
                    merchantId, code);
        } else {
            rows = jdbc.query("""
                    SELECT id, deleted, UNIX_TIMESTAMP(updated_at) FROM product_sku
                    WHERE merchant_id=? AND sku_code=? AND id<>? FOR UPDATE
                    """, (rs, rowNum) -> new Object[]{rs.getLong(1), rs.getInt(2),
                            java.time.Instant.ofEpochSecond(rs.getLong(3))},
                    merchantId, code, excludedId);
        }
        RenamedDeletedSku renamed = null;
        for (Object[] row : rows) {
            long existingId = (Long) row[0];
            int deleted = (Integer) row[1];
            if (deleted == 0) {
                throw BusinessException.conflict("PRODUCT_SKU_CODE_EXISTS", "规格编号已存在");
            }
            String reservedCode = reservedDeletedCode(merchantId, code, existingId, (java.time.Instant) row[2]);
            int changed = jdbc.update("""
                    UPDATE product_sku SET sku_code=?, updated_at=NOW(3)
                    WHERE merchant_id=? AND id=? AND deleted=1 AND sku_code=?
                    """, reservedCode, merchantId, existingId, code);
            if (changed != 1) {
                throw BusinessException.conflict("PRODUCT_SKU_CODE_EXISTS", "规格编号已存在");
            }
            renamed = new RenamedDeletedSku(existingId, code, reservedCode);
        }
        return renamed;
    }

    private String reservedDeletedCode(long merchantId, String code, long deletedSkuId,
                                       java.time.Instant deletedAt) {
        // deletedAt is UNIX_TIMESTAMP(updated_at) from the DB (updated_at
        // is stamped by deleteSku; no deleted_at column), rendered in
        // Asia/Shanghai for the reserved code regardless of server zone.
        LocalDateTime when = deletedAt == null
                ? LocalDateTime.now(ZoneId.of("Asia/Shanghai"))
                : LocalDateTime.ofInstant(deletedAt, ZoneId.of("Asia/Shanghai"));
        String minute = when.format(DateTimeFormatter.ofPattern("yyyyMMddHHmm"));
        String second = when.format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"));
        // Preferred: {code}-已删除-{yyyyMMddHHmm}; on collision add
        // seconds, then the old sku id, then a counter.
        String[] suffixes = {
                "-已删除-" + minute,
                "-已删除-" + second,
                "-已删除-" + second + "-" + deletedSkuId
        };
        for (String suffix : suffixes) {
            String candidate = fitCode(code, suffix);
            if (!skuCodeTaken(merchantId, candidate)) return candidate;
        }
        int attempt = 2;
        while (true) {
            String candidate = fitCode(code, suffixes[2] + "-" + attempt++);
            if (!skuCodeTaken(merchantId, candidate)) return candidate;
        }
    }

    private static String fitCode(String code, String suffix) {
        return code.length() + suffix.length() > 64
                ? code.substring(0, 64 - suffix.length()) + suffix
                : code + suffix;
    }

    private boolean skuCodeTaken(long merchantId, String candidate) {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM product_sku WHERE merchant_id=? AND sku_code=?
                """, Integer.class, merchantId, candidate);
        return count != null && count > 0;
    }

    private boolean skuBelongsToProduct(long merchantId, long productId, long skuId) {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM product_sku
                WHERE merchant_id=? AND product_id=? AND id=? AND deleted=0
                """, Integer.class, merchantId, productId, skuId);
        return count != null && count > 0;
    }


    /** Size names are stored uppercase without surrounding spaces (m -> M, 3xl -> 3XL). */
    private static String normalizeSizeName(String value) {
        String trimmed = trimToNull(value);
        return trimmed == null ? null : trimmed.toUpperCase(Locale.ROOT);
    }

    private static final Pattern SPEC_SIZE_VALUE = Pattern.compile(
            "(\"(?:尺码|size|sizeName)\"\\s*:\\s*\")([^\"]*)(\")", Pattern.CASE_INSENSITIVE);

    /** Keep the size value inside specification_json consistent with size_name. */
    private static String normalizeSpecificationJson(String json) {
        String trimmed = trimToNull(json);
        if (trimmed == null) return null;
        Matcher matcher = SPEC_SIZE_VALUE.matcher(trimmed);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String normalized = matcher.group(2).trim().toUpperCase(Locale.ROOT);
            matcher.appendReplacement(out, Matcher.quoteReplacement(
                    matcher.group(1) + normalized + matcher.group(3)));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    /** Duplicate check runs on the normalized (uppercase) size: m and M are the same size. */
    private void ensureNoDuplicateSize(long merchantId, long productId, String colorName,
                                       String sizeName, Long excludeSkuId) {
        if (sizeName == null) return;
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM product_sku
                WHERE merchant_id=? AND product_id=? AND deleted=0
                  AND (color_name <=> ?)
                  AND UPPER(TRIM(size_name))=?
                  AND (? IS NULL OR id<>?)
                """, Integer.class, merchantId, productId, colorName, sizeName,
                excludeSkuId, excludeSkuId);
        if (count != null && count > 0) {
            throw BusinessException.conflict("PRODUCT_SKU_SIZE_DUPLICATE",
                    "该颜色下尺码 " + sizeName + " 已存在，不能重复创建");
        }
    }

    private void validateSpecificationJson(String json) {
        if (!StringUtils.hasText(json)) return;
        if (json.length() > 4000) {
            throw BusinessException.badRequest("PRODUCT_SPECIFICATION_TOO_LONG", "规格扩展信息不能超过4000个字符");
        }
        Integer valid = jdbc.queryForObject("SELECT JSON_VALID(?)", Integer.class, json);
        if (valid == null || valid != 1) {
            throw BusinessException.badRequest("PRODUCT_SPECIFICATION_JSON_INVALID", "规格扩展信息必须是有效的 JSON");
        }
    }

    private static String required(String value, String field) {
        if (!StringUtils.hasText(value)) {
            throw BusinessException.badRequest("VALIDATION_ERROR", field + "不能为空");
        }
        return value.trim();
    }

    private static String trimToNull(String value) {
        return StringUtils.hasText(value) ? value.trim() : null;
    }

    private static long generatedId(KeyHolder key) {
        Number number = key.getKey();
        if (number == null) throw new IllegalStateException("数据库未返回新记录 ID");
        return number.longValue();
    }

    private static Long nullableLong(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private record ProductDetailBase(
            long id, Long categoryId, String categoryName, String productName, String styleCode,
            String subtitle, String description, String detailContent, String coverImageUrl,
            BigDecimal basePrice, int status, int sortOrder, LocalDateTime updatedAt
    ) {}

    public record ProductPage(List<ProductListItem> items, long total, int page, int pageSize) {}
    public record ProductListItem(
            long id, String productName, String styleCode, Long categoryId, String categoryName,
            int status, int sortOrder, String coverImageUrl, BigDecimal basePrice,
            int skuCount, int activeSkuCount,
            LocalDateTime updatedAt
    ) {}
    public record ProductDetail(
            long id, Long categoryId, String categoryName, String productName, String styleCode,
            String subtitle, String description, String detailContent, String coverImageUrl,
            BigDecimal basePrice, int status, int sortOrder, LocalDateTime updatedAt,
            List<ProductSkuView> skus, List<ProductImageView> images
    ) {}
    public record ProductSkuView(
            long id, String skuCode, String colorName, String sizeName, String specificationJson,
            String imageUrl, BigDecimal basePrice, int status, int sortOrder
    ) {}
    public record ProductImageView(long id, String imageUrl, String imageType, Long skuId, int sortOrder) {}
    public record CategoryView(long id, Long parentId, String categoryName, int sortOrder, int status) {}

    public record ProductSaveCommand(
            String productName, String styleCode, Long categoryId, String subtitle,
            String description, String detailContent, String coverImageUrl, Integer sortOrder
    ) {}
    public record RenamedDeletedSku(long skuId, String originalCode, String reservedCode) {}
    public record SkuSaveResult(long skuId, RenamedDeletedSku renamedDeletedSku) {}
    public record SkuSaveCommand(
            String skuCode, String colorName, String sizeName, String specificationJson,
            String imageUrl, Integer status, Integer sortOrder
    ) {}
    public record ImageCommand(String imageUrl, Integer sortOrder) {}
    public record CategorySaveCommand(
            String categoryName, Long parentId, Integer sortOrder, Integer status
    ) {}
}
