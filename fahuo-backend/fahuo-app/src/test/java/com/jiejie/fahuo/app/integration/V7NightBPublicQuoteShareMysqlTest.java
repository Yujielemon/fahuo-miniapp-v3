package com.jiejie.fahuo.app.integration;

import com.jiejie.fahuo.app.service.ProductShareTrackingService;
import com.jiejie.fahuo.app.service.ProductShareTrackingService.EventCommand;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService.QuoteItemCommand;
import com.jiejie.fahuo.product.ProductCatalogService;
import com.jiejie.fahuo.product.SchemeEPricingService;
import com.jiejie.fahuo.product.StockLevel;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Issue #112 batch B (V7-028 / V7-042): public quote and share-event
 * hardening. Anonymous callers must not quote SHARE_ONLY products or read
 * internal specification keys; share statistics must not double count
 * duplicates, let invalid events burn a victim share id's quota, bind one
 * share id to two products, or false-block a legitimate open burst.
 */
@Testcontainers
class V7NightBPublicQuoteShareMysqlTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_v7_night_b_it")
            .withUsername("test")
            .withPassword("test")
            .withEnv("MYSQL_ROOT_HOST", "%")
            .withTmpFs(Map.of("/var/lib/mysql", "rw,noexec,nosuid,size=4g"));

    private JdbcTemplate jdbc;
    private ConsumerPriceQuoteService quotes;
    private ProductCatalogService catalog;
    private ProductShareTrackingService shares;
    private long merchantId;
    private long customerId;
    private long publicProductId;
    private long publicSkuId;
    private long publicSku2Id;
    private long shareOnlyProductId;
    private long shareOnlySkuId;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration")
                .cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration")
                .load().migrate();
        seed();
        quotes = new ConsumerPriceQuoteService(jdbc, new SchemeEPricingService(jdbc), "v7-night-b");
        catalog = new ProductCatalogService(jdbc, "v7-night-b");
        shares = new ProductShareTrackingService(jdbc, "v7-night-b");
    }

    private void seed() {
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name,status) VALUES('v7-night-b','夜间B商家',1)");
        merchantId = jdbc.queryForObject("SELECT id FROM sys_merchant WHERE merchant_code='v7-night-b'", Long.class);
        jdbc.update("INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)"
                + " VALUES(?,'NB-CUSTOMER','nb-openid','NB客户',1)", merchantId);
        customerId = jdbc.queryForObject("SELECT id FROM customer WHERE merchant_id=?", Long.class, merchantId);
        jdbc.update("INSERT INTO warehouse(merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order)"
                + " VALUES(?,'NB-WH','主仓',1,1,0)", merchantId);
        long warehouseId = jdbc.queryForObject("SELECT id FROM warehouse WHERE merchant_id=?", Long.class, merchantId);

        jdbc.update("INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price,visibility)"
                + " VALUES(?,'NB-PUBLIC','公开鞋',1,0,100.00,'PUBLIC')", merchantId);
        publicProductId = jdbc.queryForObject(
                "SELECT id FROM product WHERE merchant_id=? AND style_code='NB-PUBLIC'", Long.class, merchantId);
        jdbc.update("INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status,base_price,specification_json)"
                + " VALUES(?,?,'NB-SKU-40','红','40',1,90.00,?)",
                merchantId, publicProductId,
                "{\"材质\":\"头层牛皮\",\"成本价\":\"41.50\",\"供应商\":\"内部供应商甲\",\"internalNote\":\"勿外泄\"}");
        publicSkuId = jdbc.queryForObject("SELECT id FROM product_sku WHERE sku_code='NB-SKU-40'", Long.class);
        jdbc.update("INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status,base_price,specification_json)"
                + " VALUES(?,?,'NB-SKU-41','红','41',1,90.00,?)",
                merchantId, publicProductId,
                "[{\"label\":\"鞋面\",\"value\":\"网布\"},{\"label\":\"进价备注\",\"value\":\"内部进价\"}]");
        publicSku2Id = jdbc.queryForObject("SELECT id FROM product_sku WHERE sku_code='NB-SKU-41'", Long.class);
        jdbc.update("INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty)"
                + " VALUES(?,?,?,7,2)", merchantId, warehouseId, publicSkuId);
        jdbc.update("INSERT INTO customer_product_price(merchant_id,customer_id,product_id,sku_id,price,status)"
                + " VALUES(?,?,?,?,70.00,1)", merchantId, customerId, publicProductId, publicSkuId);

        jdbc.update("INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price,visibility)"
                + " VALUES(?,'NB-SHARE-ONLY','仅分享鞋',1,0,80.00,'SHARE_ONLY')", merchantId);
        shareOnlyProductId = jdbc.queryForObject(
                "SELECT id FROM product WHERE merchant_id=? AND style_code='NB-SHARE-ONLY'", Long.class, merchantId);
        jdbc.update("INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status,base_price)"
                + " VALUES(?,?,'NB-SKU-SHARE','黑','40',1,75.00)", merchantId, shareOnlyProductId);
        shareOnlySkuId = jdbc.queryForObject("SELECT id FROM product_sku WHERE sku_code='NB-SKU-SHARE'", Long.class);
    }

    private EventCommand event(String eventId, String shareId, String type, long productId, Long skuId) {
        return new EventCommand(eventId, shareId, type, "PRODUCT_DETAIL", "FRIEND", productId, skuId, null);
    }

    @Test
    void anonymousQuoteGetsBasePriceNotCustomerPriceAndShareOnlyIsNotQuotable() {
        var anonymous = quotes.quote(List.of(new QuoteItemCommand(publicSkuId, 1, null)));
        assertEquals(new BigDecimal("90.00"), anonymous.items().get(0).unitPrice());
        assertEquals("SKU_BASE", anonymous.items().get(0).priceSource());
        assertNull(anonymous.items().get(0).customerPrice());

        BusinessException hidden = assertThrows(BusinessException.class,
                () -> quotes.quote(List.of(new QuoteItemCommand(shareOnlySkuId, 1, null))));
        assertEquals("SKU_NOT_FOUND", hidden.getCode());
        // A logged-in customer must not quote the hidden product either:
        // the public endpoint is catalogue-only regardless of identity.
        BusinessException hiddenForCustomer = assertThrows(BusinessException.class,
                () -> quotes.quote(List.of(new QuoteItemCommand(shareOnlySkuId, 1, null)),
                        customerId, merchantId));
        assertEquals("SKU_NOT_FOUND", hiddenForCustomer.getCode());
    }

    @Test
    void customerQuoteGetsCustomerPrice() {
        var customer = quotes.quote(List.of(new QuoteItemCommand(publicSkuId, 2, null)),
                customerId, merchantId);
        assertEquals(new BigDecimal("70.00"), customer.items().get(0).unitPrice());
        assertEquals("CUSTOMER_SPECIAL", customer.items().get(0).priceSource());
        assertEquals(new BigDecimal("140.00"), customer.items().get(0).lineAmount());
    }

    @Test
    void publicDetailStripsInternalSpecificationKeys() {
        var detail = catalog.getProduct(publicProductId);
        String objectForm = detail.skus().stream()
                .filter(s -> s.id() == publicSkuId).findFirst().orElseThrow().specificationJson();
        assertTrue(objectForm.contains("头层牛皮"), objectForm);
        assertFalse(objectForm.contains("41.50"), objectForm);
        assertFalse(objectForm.contains("内部供应商甲"), objectForm);
        assertFalse(objectForm.contains("勿外泄"), objectForm);
        String arrayForm = detail.skus().stream()
                .filter(s -> s.id() == publicSku2Id).findFirst().orElseThrow().specificationJson();
        assertTrue(arrayForm.contains("网布"), arrayForm);
        assertFalse(arrayForm.contains("内部进价"), arrayForm);
        // Exact sellable quantity stays internal (V7-028 tiering):
        // 7 on hand - 2 reserved = 5, shown to consumers as LOW_STOCK.
        var sku = detail.skus().stream()
                .filter(s -> s.id() == publicSkuId).findFirst().orElseThrow();
        assertEquals(5, sku.availableQuantity());
        assertEquals(StockLevel.LOW_STOCK, sku.stockLevel());
    }

    @Test
    void duplicateShareEventDoesNotDoubleCountOrBurnQuota() {
        String shareId = "nb-share-duplicate-01";
        var first = shares.record(event("nb-event-duplicate-01", shareId,
                "PRODUCT_OPEN", publicProductId, publicSkuId));
        assertTrue(first.inserted());
        for (int i = 0; i < 40; i++) {
            var duplicate = shares.record(event("nb-event-duplicate-01", shareId,
                    "PRODUCT_OPEN", publicProductId, publicSkuId));
            assertFalse(duplicate.inserted());
        }
        // Retries of the same event must not exhaust the share quota:
        // a genuinely new open under the same share id still records.
        var next = shares.record(event("nb-event-duplicate-02", shareId,
                "PRODUCT_OPEN", publicProductId, publicSkuId));
        assertTrue(next.inserted());
        var analytics = shares.analytics(merchantId, LocalDate.now(), LocalDate.now());
        assertEquals(2, analytics.openCount());
        assertEquals(0, analytics.shareCount());
    }

    @Test
    void invalidShareEventsDoNotBurnVictimShareQuota() {
        String victimShareId = "nb-share-victim-0001";
        for (int i = 0; i < 40; i++) {
            final int attack = i;
            BusinessException rejected = assertThrows(BusinessException.class,
                    () -> shares.record(event("nb-event-attack-" + attack, victimShareId,
                            "PRODUCT_OPEN", shareOnlyProductId, shareOnlySkuId)));
            assertEquals("PRODUCT_NOT_FOUND", rejected.getCode());
        }
        var legit = shares.record(event("nb-event-victim-legit", victimShareId,
                "PRODUCT_OPEN", publicProductId, publicSkuId));
        assertTrue(legit.inserted());
    }

    @Test
    void shareIdIsBoundToItsFirstProduct() {
        String shareId = "nb-share-bound-00001";
        assertTrue(shares.record(event("nb-event-bound-init", shareId,
                "SHARE_INITIATED", publicProductId, publicSkuId)).inserted());
        BusinessException mismatch = assertThrows(BusinessException.class,
                () -> shares.record(event("nb-event-bound-open-x", shareId,
                        "PRODUCT_OPEN", shareOnlyProductId, shareOnlySkuId)));
        // SHARE_ONLY is rejected as not found before binding is consulted;
        // use a second public product to prove the binding itself.
        assertEquals("PRODUCT_NOT_FOUND", mismatch.getCode());

        jdbc.update("INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price,visibility)"
                + " VALUES(?,'NB-PUBLIC-2','公开鞋二',1,0,60.00,'PUBLIC')", merchantId);
        long otherProductId = jdbc.queryForObject(
                "SELECT id FROM product WHERE merchant_id=? AND style_code='NB-PUBLIC-2'", Long.class, merchantId);
        BusinessException bound = assertThrows(BusinessException.class,
                () -> shares.record(event("nb-event-bound-open-2", shareId,
                        "PRODUCT_OPEN", otherProductId, null)));
        assertEquals("PRODUCT_SHARE_EVENT_PRODUCT_MISMATCH", bound.getCode());
        // Same-product open still records.
        assertTrue(shares.record(event("nb-event-bound-open-1", shareId,
                "PRODUCT_OPEN", publicProductId, publicSkuId)).inserted());

        // Open arriving before its initiated event (fire-and-forget race)
        // is accepted, and the later initiated event for the same product
        // is accepted too.
        String racedShareId = "nb-share-raced-00001";
        assertTrue(shares.record(event("nb-event-raced-open", racedShareId,
                "PRODUCT_OPEN", publicProductId, publicSkuId)).inserted());
        assertTrue(shares.record(event("nb-event-raced-init", racedShareId,
                "SHARE_INITIATED", publicProductId, publicSkuId)).inserted());
    }

    @Test
    void legitimateOpenBurstIsNotFalseBlockedButInitiatedIsCapped() {
        String shareId = "nb-share-burst-00001";
        for (int i = 0; i < 35; i++) {
            assertTrue(shares.record(event("nb-event-burst-open-" + i, shareId,
                    "PRODUCT_OPEN", publicProductId, publicSkuId)).inserted(), "open " + i);
        }
        String initiatedShareId = "nb-share-init-cap-01";
        for (int i = 0; i < 10; i++) {
            assertTrue(shares.record(event("nb-event-init-cap-" + i, initiatedShareId,
                    "SHARE_INITIATED", publicProductId, publicSkuId)).inserted(), "initiated " + i);
        }
        BusinessException capped = assertThrows(BusinessException.class,
                () -> shares.record(event("nb-event-init-cap-10", initiatedShareId,
                        "SHARE_INITIATED", publicProductId, publicSkuId)));
        assertEquals("PRODUCT_SHARE_EVENT_RATE_LIMITED", capped.getCode());
    }

    @Test
    void analyticsCountsAreAccurate() {
        assertTrue(shares.record(event("nb-event-stats-init-a", "nb-share-stats-a-001",
                "SHARE_INITIATED", publicProductId, publicSkuId)).inserted());
        assertTrue(shares.record(event("nb-event-stats-open-a1", "nb-share-stats-a-001",
                "PRODUCT_OPEN", publicProductId, publicSkuId)).inserted());
        assertTrue(shares.record(event("nb-event-stats-open-a2", "nb-share-stats-a-001",
                "PRODUCT_OPEN", publicProductId, publicSkuId)).inserted());
        assertTrue(shares.record(event("nb-event-stats-open-b1", "nb-share-stats-b-001",
                "PRODUCT_OPEN", publicProductId, publicSkuId)).inserted());
        var analytics = shares.analytics(merchantId, LocalDate.now(), LocalDate.now());
        assertEquals(1, analytics.shareCount());
        assertEquals(3, analytics.openCount());
        assertEquals(1, analytics.rows().size());
        assertEquals(2, analytics.rows().get(0).openedShareCount());
        assertFalse(analytics.rowsTruncated());
    }

    @Test
    void stockTierBoundariesManualThresholdAndQuantityValidation() {
        // Default threshold 20 (warning_qty NULL): 0/1/19/20/21.
        setStock(0, null);
        assertEquals(StockLevel.SOLD_OUT, catalog.getSku(publicSkuId).stockLevel());
        assertFalse(catalog.getSku(publicSkuId, 1).quantityAvailable());
        setStock(1, null);
        assertEquals(StockLevel.LOW_STOCK, catalog.getSku(publicSkuId).stockLevel());
        setStock(19, null);
        assertEquals(StockLevel.LOW_STOCK, catalog.getSku(publicSkuId).stockLevel());
        setStock(20, null);
        assertEquals(StockLevel.LOW_STOCK, catalog.getSku(publicSkuId).stockLevel());
        setStock(21, null);
        assertEquals(StockLevel.IN_STOCK, catalog.getSku(publicSkuId).stockLevel());
        // Manual threshold 10 (inventory.warning_qty) wins: 10 low, 11 in.
        setStock(10, 10L);
        assertEquals(StockLevel.LOW_STOCK, catalog.getSku(publicSkuId).stockLevel());
        setStock(11, 10L);
        assertEquals(StockLevel.IN_STOCK, catalog.getSku(publicSkuId).stockLevel());
        // Clearing the manual value restores the default: 11 is low again.
        setStock(11, null);
        assertEquals(StockLevel.LOW_STOCK, catalog.getSku(publicSkuId).stockLevel());
        // Manual 0 is valid: 1 piece is in stock, 0 still sold out.
        setStock(1, 0L);
        assertEquals(StockLevel.IN_STOCK, catalog.getSku(publicSkuId).stockLevel());
        setStock(0, 0L);
        assertEquals(StockLevel.SOLD_OUT, catalog.getSku(publicSkuId).stockLevel());
        // Over-quantity validation is separate from the tier: 11 sellable
        // stays LOW_STOCK while quantity 12 is simply not available.
        setStock(11, null);
        assertTrue(catalog.getSku(publicSkuId, 11).quantityAvailable());
        var over = catalog.getSku(publicSkuId, 12);
        assertFalse(over.quantityAvailable());
        assertEquals(StockLevel.LOW_STOCK, over.stockLevel());
        // Detail payload tiers each SKU by its own sellable quantity.
        var detail = catalog.getProduct(publicProductId);
        assertEquals(StockLevel.LOW_STOCK, detail.skus().stream()
                .filter(s -> s.id() == publicSkuId).findFirst().orElseThrow().stockLevel());
        assertEquals(StockLevel.SOLD_OUT, detail.skus().stream()
                .filter(s -> s.id() == publicSku2Id).findFirst().orElseThrow().stockLevel());
    }

    private void setStock(long available, Long warningQty) {
        jdbc.update("UPDATE inventory SET on_hand_qty=?,reserved_qty=0,warning_qty=?"
                + " WHERE merchant_id=? AND sku_id=?",
                available, warningQty, merchantId, publicSkuId);
    }
}
