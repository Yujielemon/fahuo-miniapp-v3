package com.jiejie.fahuo.app.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService.QuoteLine;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService.QuoteResult;
import com.jiejie.fahuo.product.ProductCatalogService.CatalogItem;
import com.jiejie.fahuo.product.ProductCatalogService.CatalogSku;
import com.jiejie.fahuo.product.ProductCatalogService.ProductDetail;
import com.jiejie.fahuo.product.ProductCatalogService.ProductImage;
import com.jiejie.fahuo.product.ProductCatalogService.ProductSearchItem;
import com.jiejie.fahuo.product.ProductCatalogService.ProductSku;
import com.jiejie.fahuo.product.ProductCatalogService.SkuDetail;
import com.jiejie.fahuo.product.StockLevel;
import com.jiejie.fahuo.app.service.ConsumerCartService.CartItemView;
import com.jiejie.fahuo.app.service.ShareOrderService.Variant;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Issue #112 batch B (V7-028): the public quote/catalog payloads carry only
 * fields the mini program actually reads. Internal price composition,
 * merchandising order, match provenance and other no-dependency fields
 * stay in the Java records for backend use but never serialize to an
 * anonymous caller.
 */
class PublicQuoteFieldConvergenceTest {
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    private JsonNode json(Object value) throws Exception {
        return mapper.readTree(mapper.writeValueAsString(value));
    }

    @Test
    void quoteLineSerializesOnlyPayableFields() throws Exception {
        QuoteLine line = new QuoteLine(1L, "公开鞋", 2L, "NB-SKU-40", 2, null,
                new BigDecimal("100.00"), new BigDecimal("90.00"),
                new BigDecimal("70.00"), null,
                new BigDecimal("70.00"), new BigDecimal("140.00"),
                "CUSTOMER_SPECIAL", true, null);
        JsonNode node = json(line);
        // Fields the mini program reads (catalog applyQuotes, product
        // quoteMatches + price display) must stay.
        for (String field : List.of("productId", "skuId", "quantity", "livestreamActivityId",
                "unitPrice", "lineAmount", "priceSource", "priceAvailable", "livestreamPriceHit")) {
            assertTrue(node.has(field), field + " missing from " + node);
        }
        assertFalse(node.get("livestreamPriceHit").asBoolean());
        // Internal ladder and no-dependency echoes must not serialize.
        for (String field : List.of("productBasePrice", "skuBasePrice", "customerPrice",
                "livestreamPrice", "productName", "skuCode", "unavailableReason")) {
            assertFalse(node.has(field), field + " leaked in " + node);
        }
        // Java accessors remain for cart/order snapshots.
        assertEquals(new BigDecimal("70.00"), line.customerPrice());
        assertEquals("公开鞋", line.productName());
    }

    @Test
    void quoteResultSerializesStatusAndItemsOnly() throws Exception {
        QuoteResult result = new QuoteResult("READY", List.of(),
                new BigDecimal("140.00"), LocalDateTime.of(2027, 1, 1, 22, 0));
        JsonNode node = json(result);
        assertTrue(node.has("status"));
        assertTrue(node.has("items"));
        assertFalse(node.has("totalAmount"), node.toString());
        assertFalse(node.has("quotedAt"), node.toString());
        assertEquals(new BigDecimal("140.00"), result.totalAmount());
    }

    @Test
    void catalogSearchAndDetailHideNoDependencyFields() throws Exception {
        CatalogItem item = new CatalogItem(1L, "公开鞋", "NB-PUBLIC", "cover.jpg", 99,
                new CatalogSku(2L, "NB-SKU-40", "红", "40", "sku.jpg"), 2L);
        JsonNode catalogNode = json(item);
        assertFalse(catalogNode.has("sortOrder"), catalogNode.toString());
        assertTrue(catalogNode.has("representativeSku"));
        assertTrue(catalogNode.has("skuCount"));
        assertEquals(99, item.sortOrder());

        ProductSearchItem search = new ProductSearchItem(1L, "公开鞋", "NB-PUBLIC",
                "cover.jpg", "SKU_CODE", null, true);
        JsonNode searchNode = json(search);
        assertFalse(searchNode.has("matchedBy"), searchNode.toString());
        assertTrue(searchNode.has("hasAvailableSku"));
        assertEquals("SKU_CODE", search.matchedBy());

        ProductDetail detail = new ProductDetail(1L, "公开鞋", "NB-PUBLIC", "副标题",
                "描述", "详情", "cover.jpg",
                List.of(new ProductImage(3L, "detail.jpg", "DETAIL")),
                List.of(new ProductSku(2L, "NB-SKU-40", "红", "40", "{}", "sku.jpg", 5,
                        StockLevel.LOW_STOCK)),
                true);
        JsonNode detailNode = json(detail);
        assertFalse(detailNode.has("hasAvailableSku"), detailNode.toString());
        assertFalse(detailNode.get("images").get(0).has("imageType"), detailNode.toString());
        assertTrue(detailNode.get("images").get(0).has("imageUrl"));
        // V7-028 stock tiering: only the tier serializes, never the
        // exact sellable quantity.
        assertFalse(detailNode.get("skus").get(0).has("availableQuantity"),
                detailNode.toString());
        assertEquals("LOW_STOCK",
                detailNode.get("skus").get(0).get("stockLevel").asText());
    }

    @Test
    void skuDetailSerializesOnlyIdentityAndStock() throws Exception {
        SkuDetail sku = new SkuDetail(2L, 1L, "公开鞋", "NB-PUBLIC", "NB-SKU-40",
                "红", "40", "{\"成本价\":\"41.50\"}", "sku.jpg", 5,
                StockLevel.LOW_STOCK, true);
        JsonNode node = json(sku);
        // Product page stock refresh reads id/productId/stockLevel/
        // quantityAvailable (V7-028); the exact quantity never leaks.
        assertEquals(2, node.get("id").asInt());
        assertEquals(1, node.get("productId").asInt());
        assertEquals("LOW_STOCK", node.get("stockLevel").asText());
        assertTrue(node.get("quantityAvailable").asBoolean());
        for (String field : List.of("productName", "styleCode", "skuCode", "colorName",
                "sizeName", "specificationJson", "imageUrl", "availableQuantity")) {
            assertFalse(node.has(field), field + " leaked in " + node);
        }
        assertEquals("NB-SKU-40", sku.skuCode());
        assertEquals(5, sku.availableQuantity());
    }

    @Test
    void stockLevelBoundariesDefaultManualClearedAndZero() {
        // Default threshold 20: 0 sold out, 1..20 low, 21+ in stock.
        assertEquals(StockLevel.SOLD_OUT, StockLevel.of(0, null));
        assertEquals(StockLevel.LOW_STOCK, StockLevel.of(1, null));
        assertEquals(StockLevel.LOW_STOCK, StockLevel.of(19, null));
        assertEquals(StockLevel.LOW_STOCK, StockLevel.of(20, null));
        assertEquals(StockLevel.IN_STOCK, StockLevel.of(21, null));
        // Manual threshold 10 wins over the default.
        assertEquals(StockLevel.LOW_STOCK, StockLevel.of(10, 10L));
        assertEquals(StockLevel.IN_STOCK, StockLevel.of(11, 10L));
        // Cleared manual value (NULL) restores the default of 20.
        assertEquals(StockLevel.LOW_STOCK, StockLevel.of(11, null));
        // Manual 0 is a valid setting: any positive quantity is in stock.
        assertEquals(StockLevel.IN_STOCK, StockLevel.of(1, 0L));
        assertEquals(StockLevel.SOLD_OUT, StockLevel.of(0, 0L));
    }

    @Test
    void cartAndShareVariantSerializeTierNotExactQuantity() throws Exception {
        CartItemView item = new CartItemView(1L, 2L, 3L, "公开鞋", "NB-PUBLIC",
                "NB-SKU-40", "红", "40", "sku.jpg", 2, true, null,
                new BigDecimal("90.00"), new BigDecimal("180.00"), "SKU_BASE",
                true, null, true, 5L, StockLevel.LOW_STOCK, true, false);
        JsonNode cartNode = json(item);
        assertFalse(cartNode.has("availableQuantity"), cartNode.toString());
        assertEquals("LOW_STOCK", cartNode.get("stockLevel").asText());
        assertTrue(cartNode.get("stockAvailable").asBoolean());
        assertEquals(2, cartNode.get("quantity").asInt());
        assertEquals(5L, item.availableQuantity());

        Variant variant = new Variant(3L, "红", "40", true, StockLevel.IN_STOCK);
        JsonNode variantNode = json(variant);
        assertFalse(variantNode.has("availableQuantity"), variantNode.toString());
        assertEquals("IN_STOCK", variantNode.get("stockLevel").asText());
        assertTrue(variantNode.get("available").asBoolean());
    }
}
