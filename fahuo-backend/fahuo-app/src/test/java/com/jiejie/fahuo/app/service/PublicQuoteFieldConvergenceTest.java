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
                List.of(new ProductSku(2L, "NB-SKU-40", "红", "40", "{}", "sku.jpg", 5)),
                true);
        JsonNode detailNode = json(detail);
        assertFalse(detailNode.has("hasAvailableSku"), detailNode.toString());
        assertFalse(detailNode.get("images").get(0).has("imageType"), detailNode.toString());
        assertTrue(detailNode.get("images").get(0).has("imageUrl"));
        // Exact quantity is still serialized this batch: the stepper caps
        // quantity by it and tiering is a pending product decision.
        assertEquals(5, detailNode.get("skus").get(0).get("availableQuantity").asInt());
    }

    @Test
    void skuDetailSerializesOnlyIdentityAndStock() throws Exception {
        SkuDetail sku = new SkuDetail(2L, 1L, "公开鞋", "NB-PUBLIC", "NB-SKU-40",
                "红", "40", "{\"成本价\":\"41.50\"}", "sku.jpg", 5);
        JsonNode node = json(sku);
        // Product page stock refresh reads id/productId/availableQuantity.
        assertEquals(2, node.get("id").asInt());
        assertEquals(1, node.get("productId").asInt());
        assertEquals(5, node.get("availableQuantity").asInt());
        for (String field : List.of("productName", "styleCode", "skuCode", "colorName",
                "sizeName", "specificationJson", "imageUrl")) {
            assertFalse(node.has(field), field + " leaked in " + node);
        }
        assertEquals("NB-SKU-40", sku.skuCode());
    }
}
