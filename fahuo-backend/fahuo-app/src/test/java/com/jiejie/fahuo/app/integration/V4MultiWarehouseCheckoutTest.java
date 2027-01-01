package com.jiejie.fahuo.app.integration;

import com.jiejie.fahuo.app.service.ConsumerAddressService;
import com.jiejie.fahuo.app.service.ConsumerCartService;
import com.jiejie.fahuo.app.service.ConsumerOrderService;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService;
import com.jiejie.fahuo.product.ProductCatalogService;
import com.jiejie.fahuo.product.SchemeEPricingService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V4 D (F10): the multi-warehouse checkout switch must mean the same thing on
 * every consumer path. Switch OFF: one active warehouse must satisfy the whole
 * selected cart. Switch ON: sellable quantity is the sum of the actual
 * available quantity (on-hand minus reserved, clamped at zero) of active
 * warehouses, and order creation still re-validates inside its locks and
 * allocates preferring a single warehouse. Production keeps the switch OFF;
 * tests flip it by reflection only. Synthetic data, no external services.
 */
@Testcontainers(disabledWithoutDocker = true)
class V4MultiWarehouseCheckoutTest {
    private static final String MERCHANT_CODE = "v4d-test";

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_v4d_it")
            .withUsername("test")
            .withPassword("test")
            .withEnv("MYSQL_ROOT_HOST", "%");

    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private ConsumerCartService carts;
    private ConsumerOrderService orders;
    private ProductCatalogService catalog;
    private ConsumerAddressService addresses;
    private ConsumerPrincipal principal;
    private long merchantId;
    private long customerId;
    private long productId;
    private long skuA;
    private long skuB;
    private long wh1;
    private long wh2;
    private long whDisabled;
    private long addressId;
    private final AtomicInteger sequence = new AtomicInteger();

    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration")
                .cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration")
                .load().migrate();
        tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));

        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES(?,'V4D测试商家')",
                MERCHANT_CODE);
        merchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code=?", Long.class, MERCHANT_CODE);
        customerId = insertCustomer("KHV4D001", "v4d-openid-1");
        principal = new ConsumerPrincipal(customerId, merchantId, "V4D客户");
        jdbc.update("""
                INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price)
                VALUES(?, 'V4D-STYLE', 'V4D测试商品', 1, 0, 50.00)
                """, merchantId);
        productId = jdbc.queryForObject(
                "SELECT id FROM product WHERE merchant_id=? AND style_code='V4D-STYLE'",
                Long.class, merchantId);
        skuA = insertSku("V4D-SKU-A", "黑色", "M");
        skuB = insertSku("V4D-SKU-B", "白色", "L");
        wh1 = insertWarehouse("V4D-WH-1", 1, 1, 0);
        wh2 = insertWarehouse("V4D-WH-2", 1, 0, 1);
        whDisabled = insertWarehouse("V4D-WH-OFF", 0, 0, 2);
        jdbc.update("INSERT INTO merchant_shipping_config(merchant_id,flat_shipping_fee,status) VALUES(?,0.00,1)",
                merchantId);

        ConsumerPriceQuoteService quotes = new ConsumerPriceQuoteService(
                jdbc, new SchemeEPricingService(jdbc), MERCHANT_CODE);
        carts = new ConsumerCartService(jdbc, quotes, MERCHANT_CODE);
        addresses = new ConsumerAddressService(jdbc, MERCHANT_CODE);
        orders = new ConsumerOrderService(jdbc, quotes, addresses, MERCHANT_CODE);
        catalog = new ProductCatalogService(jdbc, MERCHANT_CODE);
        addressId = createAddress(principal);
        setMultiWarehouseEnabled(false);
    }

    private long insertCustomer(String customerNo, String openid) {
        jdbc.update("""
                INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)
                VALUES(?,?,?,'V4D客户',1)
                """, merchantId, customerNo, openid);
        return jdbc.queryForObject(
                "SELECT id FROM customer WHERE merchant_id=? AND wx_openid=?",
                Long.class, merchantId, openid);
    }

    private long insertSku(String code, String color, String size) {
        jdbc.update("""
                INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status)
                VALUES(?,?,?,?,?,1)
                """, merchantId, productId, code, color, size);
        return jdbc.queryForObject(
                "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code=?",
                Long.class, merchantId, code);
    }

    private long insertWarehouse(String code, int status, int isDefault, int sortOrder) {
        jdbc.update("""
                INSERT INTO warehouse(merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order)
                VALUES(?,?,?,?,?,?)
                """, merchantId, code, code, status, isDefault, sortOrder);
        return jdbc.queryForObject(
                "SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code=?",
                Long.class, merchantId, code);
    }

    private long createAddress(ConsumerPrincipal owner) {
        return tx.execute(status -> addresses.create(owner,
                new ConsumerAddressService.AddressCommand(
                        "张三", "13800138000", "浙江省", "杭州市", "余杭区",
                        "文一西路100号", null, true))).id();
    }

    private void stock(long warehouseId, long skuId, long onHand, long reserved) {
        jdbc.update("""
                INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty)
                VALUES(?,?,?,?,?)
                """, merchantId, warehouseId, skuId, onHand, reserved);
    }

    /** Test-only switch flip; production configuration stays OFF. */
    private void setMultiWarehouseEnabled(boolean enabled) {
        for (Object service : List.of(carts, orders, catalog)) {
            try {
                ReflectionTestUtils.setField(service, "multiWarehouseCheckoutEnabled", enabled);
            } catch (IllegalArgumentException missing) {
                // A path that does not read the switch yet keeps its old behaviour;
                // the assertions below are what must turn red for it.
            }
        }
    }

    private ConsumerCartService.CartView addToCart(ConsumerPrincipal owner, long skuId, int quantity) {
        return tx.execute(status -> carts.addItem(owner, skuId, quantity, null));
    }

    private String nextKey(String label) {
        return "v4d-" + label + "-" + sequence.incrementAndGet();
    }

    private long reserved(long warehouseId, long skuId) {
        Long value = jdbc.queryForObject("""
                SELECT reserved_qty FROM inventory
                WHERE merchant_id=? AND warehouse_id=? AND sku_id=?
                """, Long.class, merchantId, warehouseId, skuId);
        return value == null ? 0 : value;
    }

    private long orderCount() {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM sales_order WHERE merchant_id=?", Long.class, merchantId);
    }

    private List<String> reservations(long orderId) {
        return jdbc.query("""
                SELECT warehouse_id,sku_id,quantity FROM sales_order_item_reservation
                WHERE merchant_id=? AND order_id=? ORDER BY warehouse_id,sku_id
                """, (rs, n) -> rs.getLong(1) + ":" + rs.getLong(2) + ":" + rs.getLong(3),
                merchantId, orderId);
    }

    @Test
    void twoWarehousesTwoPlusThreeBuyFiveFollowsTheSwitch() {
        stock(wh1, skuA, 2, 0);
        stock(wh2, skuA, 3, 0);
        stock(whDisabled, skuA, 100, 0);
        addToCart(principal, skuA, 5);

        // Switch OFF: no single active warehouse holds 5, every path refuses.
        assertEquals(3, catalog.getSku(skuA).availableQuantity());
        assertEquals(3, catalog.getProduct(productId).skus().stream()
                .filter(s -> s.id() == skuA).findFirst().orElseThrow().availableQuantity());
        var cartOff = carts.getCart(principal);
        assertFalse(cartOff.selectedStockAvailable());
        assertEquals(3, cartOff.items().get(0).availableQuantity());
        assertEquals("BUY_NOW_STOCK_INSUFFICIENT", assertThrows(BusinessException.class,
                () -> tx.execute(status -> carts.prepareBuyNow(principal, skuA, 5, null))).getCode());
        var previewOff = orders.getConfirmation(principal, addressId);
        assertFalse(previewOff.canCreateOrder());
        assertFalse(previewOff.stockAvailable());
        assertTrue(previewOff.blockingReasons().contains("ORDER_STOCK_NOT_ENOUGH"));
        assertFalse(previewOff.items().get(0).stockAvailable());
        assertEquals(5, previewOff.items().get(0).totalAvailableQuantity());
        assertEquals(3, previewOff.items().get(0).maxSingleWarehouseAvailableQuantity());
        assertEquals("ORDER_STOCK_NOT_ENOUGH", assertThrows(BusinessException.class,
                () -> tx.execute(status -> orders.createOrder(
                        principal, addressId, nextKey("off"), ""))).getCode());
        assertEquals(0, orderCount());
        assertEquals(0, reserved(wh1, skuA));
        assertEquals(0, reserved(wh2, skuA));

        // Switch ON: the same 2+3 is sellable everywhere and allocates 2/3.
        setMultiWarehouseEnabled(true);
        assertEquals(5, catalog.getSku(skuA).availableQuantity());
        assertEquals(5, catalog.getProduct(productId).skus().stream()
                .filter(s -> s.id() == skuA).findFirst().orElseThrow().availableQuantity());
        var cartOn = carts.getCart(principal);
        assertTrue(cartOn.selectedStockAvailable());
        assertEquals(5, cartOn.items().get(0).availableQuantity());
        var buyNow = tx.execute(status -> carts.prepareBuyNow(principal, skuA, 5, null));
        assertEquals(1, buyNow.selectedItemCount());
        assertEquals(5, buyNow.selectedQuantity());
        assertTrue(buyNow.selectedStockAvailable());
        var previewOn = orders.getConfirmation(principal, addressId);
        assertTrue(previewOn.canCreateOrder());
        assertTrue(previewOn.stockAvailable());
        assertTrue(previewOn.items().get(0).stockAvailable());
        var order = tx.execute(status -> orders.createOrder(
                principal, addressId, nextKey("on"), "", previewOn.confirmationFingerprint()));
        assertEquals("MULTI", jdbc.queryForObject(
                "SELECT fulfillment_mode FROM sales_order WHERE id=?", String.class, order.orderId()));
        assertEquals(List.of(wh1 + ":" + skuA + ":2", wh2 + ":" + skuA + ":3"),
                reservations(order.orderId()));
        assertEquals(2, reserved(wh1, skuA));
        assertEquals(3, reserved(wh2, skuA));
        assertEquals(0, reserved(whDisabled, skuA));
    }

    @Test
    void buySixIsRejectedWithSwitchOffAndOn() {
        stock(wh1, skuA, 2, 0);
        stock(wh2, skuA, 3, 0);
        addToCart(principal, skuA, 6);

        for (boolean enabled : new boolean[]{false, true}) {
            setMultiWarehouseEnabled(enabled);
            assertEquals(enabled ? 5 : 3, catalog.getSku(skuA).availableQuantity());
            assertFalse(carts.getCart(principal).selectedStockAvailable());
            assertEquals("BUY_NOW_STOCK_INSUFFICIENT", assertThrows(BusinessException.class,
                    () -> tx.execute(status -> carts.prepareBuyNow(principal, skuA, 6, null))).getCode());
            var preview = orders.getConfirmation(principal, addressId);
            assertFalse(preview.canCreateOrder());
            assertFalse(preview.items().get(0).stockAvailable());
            assertEquals("ORDER_STOCK_NOT_ENOUGH", assertThrows(BusinessException.class,
                    () -> tx.execute(status -> orders.createOrder(
                            principal, addressId, nextKey("six"), ""))).getCode());
        }
        assertEquals(0, orderCount());
        assertEquals(0, reserved(wh1, skuA));
        assertEquals(0, reserved(wh2, skuA));
    }

    @Test
    void singleWarehouseSufficientStaysSingleEvenWhenSwitchOn() {
        stock(wh1, skuA, 5, 0);
        stock(wh2, skuA, 3, 0);
        addToCart(principal, skuA, 5);

        assertEquals(5, catalog.getSku(skuA).availableQuantity());
        assertTrue(carts.getCart(principal).selectedStockAvailable());
        assertTrue(orders.getConfirmation(principal, addressId).canCreateOrder());

        setMultiWarehouseEnabled(true);
        assertEquals(8, catalog.getSku(skuA).availableQuantity());
        assertEquals(8, carts.getCart(principal).items().get(0).availableQuantity());
        var preview = orders.getConfirmation(principal, addressId);
        assertTrue(preview.canCreateOrder());
        var order = tx.execute(status -> orders.createOrder(
                principal, addressId, nextKey("single"), "", preview.confirmationFingerprint()));
        // Allocation still prefers one warehouse that can fulfil the whole order.
        assertEquals("SINGLE", jdbc.queryForObject(
                "SELECT fulfillment_mode FROM sales_order WHERE id=?", String.class, order.orderId()));
        assertEquals(List.of(wh1 + ":" + skuA + ":5"), reservations(order.orderId()));
        assertEquals(5, reserved(wh1, skuA));
        assertEquals(0, reserved(wh2, skuA));
    }

    @Test
    void twoSkusSplitAcrossWarehousesFollowTheSwitch() {
        stock(wh1, skuA, 5, 0);
        stock(wh2, skuB, 5, 0);
        addToCart(principal, skuA, 2);
        addToCart(principal, skuB, 2);

        // Switch OFF: each SKU exists somewhere, but no warehouse holds both.
        assertFalse(carts.getCart(principal).selectedStockAvailable());
        var previewOff = orders.getConfirmation(principal, addressId);
        assertFalse(previewOff.canCreateOrder());
        // Per-line stockAvailable is the SKU-own view (V7-011): each SKU is in stock
        // somewhere, while the whole order stays blocked above (canCreateOrder=false).
        assertTrue(previewOff.items().stream().allMatch(item -> item.stockAvailable()));
        assertEquals("ORDER_STOCK_NOT_ENOUGH", assertThrows(BusinessException.class,
                () -> tx.execute(status -> orders.createOrder(
                        principal, addressId, nextKey("split-off"), ""))).getCode());
        assertEquals(0, orderCount());

        setMultiWarehouseEnabled(true);
        assertTrue(carts.getCart(principal).selectedStockAvailable());
        var previewOn = orders.getConfirmation(principal, addressId);
        assertTrue(previewOn.canCreateOrder());
        assertTrue(previewOn.items().stream().allMatch(item -> item.stockAvailable()));
        var order = tx.execute(status -> orders.createOrder(
                principal, addressId, nextKey("split-on"), "", previewOn.confirmationFingerprint()));
        assertEquals("MULTI", jdbc.queryForObject(
                "SELECT fulfillment_mode FROM sales_order WHERE id=?", String.class, order.orderId()));
        assertEquals(List.of(wh1 + ":" + skuA + ":2", wh2 + ":" + skuB + ":2"),
                reservations(order.orderId()));
    }

    @Test
    void disabledWarehouseAndExistingReservationsAreExcluded() {
        // Actual available: wh1 5-3=2, wh2 4-1=3; the disabled warehouse holds 100.
        stock(wh1, skuA, 5, 3);
        stock(wh2, skuA, 4, 1);
        stock(whDisabled, skuA, 100, 0);
        addToCart(principal, skuA, 5);

        assertEquals(3, catalog.getSku(skuA).availableQuantity());
        assertFalse(carts.getCart(principal).selectedStockAvailable());

        setMultiWarehouseEnabled(true);
        assertEquals(5, catalog.getSku(skuA).availableQuantity());
        assertTrue(carts.getCart(principal).selectedStockAvailable());
        var preview = orders.getConfirmation(principal, addressId);
        assertTrue(preview.canCreateOrder());
        var order = tx.execute(status -> orders.createOrder(
                principal, addressId, nextKey("reserved"), "", preview.confirmationFingerprint()));
        assertEquals(List.of(wh1 + ":" + skuA + ":2", wh2 + ":" + skuA + ":3"),
                reservations(order.orderId()));
        assertEquals(5, reserved(wh1, skuA));
        assertEquals(4, reserved(wh2, skuA));
        assertEquals(0, reserved(whDisabled, skuA));
    }

    @Test
    void fullyReservedWarehouseAddsNothingToSellableQuantity() {
        stock(wh1, skuA, 5, 0);
        stock(wh2, skuA, 3, 3);
        addToCart(principal, skuA, 5);

        setMultiWarehouseEnabled(true);
        assertEquals(5, catalog.getSku(skuA).availableQuantity());
        var cart = carts.getCart(principal);
        assertEquals(5, cart.items().get(0).availableQuantity());
        assertTrue(cart.selectedStockAvailable());
        var preview = orders.getConfirmation(principal, addressId);
        assertTrue(preview.canCreateOrder());
        var order = tx.execute(status -> orders.createOrder(
                principal, addressId, nextKey("clamp"), "", preview.confirmationFingerprint()));
        assertEquals(List.of(wh1 + ":" + skuA + ":5"), reservations(order.orderId()));
        assertEquals(3, reserved(wh2, skuA));
    }

    @Test
    void replaceSkuFollowsTheSwitch() {
        stock(wh1, skuA, 9, 0);
        stock(wh1, skuB, 2, 0);
        stock(wh2, skuB, 3, 0);
        var cart = addToCart(principal, skuA, 5);
        long itemId = cart.items().get(0).itemId();

        assertEquals("CART_STOCK_INSUFFICIENT", assertThrows(BusinessException.class,
                () -> tx.execute(status -> carts.replaceSku(
                        principal, itemId, skuA, 5, null, skuB, false))).getCode());
        assertEquals(skuA, carts.getCart(principal).items().get(0).skuId());

        setMultiWarehouseEnabled(true);
        var changed = tx.execute(status -> carts.replaceSku(
                principal, itemId, skuA, 5, null, skuB, false));
        assertEquals(skuB, changed.items().get(0).skuId());
        assertEquals(5, changed.items().get(0).availableQuantity());
        assertTrue(changed.selectedStockAvailable());
    }

    @Test
    void stockChangeAfterPreviewIsRejectedAtCreate() {
        stock(wh1, skuA, 2, 0);
        stock(wh2, skuA, 3, 0);
        addToCart(principal, skuA, 5);
        setMultiWarehouseEnabled(true);

        var preview = orders.getConfirmation(principal, addressId);
        assertTrue(preview.canCreateOrder());
        // Another channel reserves one unit after the preview was rendered.
        jdbc.update("UPDATE inventory SET reserved_qty=1 WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                merchantId, wh2, skuA);

        assertFalse(orders.getConfirmation(principal, addressId).canCreateOrder());
        assertEquals("ORDER_STOCK_NOT_ENOUGH", assertThrows(BusinessException.class,
                () -> tx.execute(status -> orders.createOrder(principal, addressId,
                        nextKey("stale"), "", preview.confirmationFingerprint()))).getCode());
        assertEquals(0, orderCount());
        assertEquals(0, reserved(wh1, skuA));
        assertEquals(1, reserved(wh2, skuA));
        assertEquals(1, carts.getCart(principal).selectedItemCount());
    }

    @Test
    void sameSkuSplitLinesAggregateBeforeJudgingStock() {
        stock(wh1, skuA, 2, 0);
        stock(wh2, skuA, 3, 0);
        // The same SKU under a livestream context is a second selected line;
        // stock must be judged on the aggregated quantity 2+3=5.
        jdbc.update("""
                INSERT INTO livestream_price_activity
                    (merchant_id,activity_code,activity_name,starts_at,ends_at,status)
                VALUES (?, 'V4D-LIVE', 'V4D直播活动',
                        DATE_SUB(NOW(3), INTERVAL 1 HOUR),
                        DATE_ADD(NOW(3), INTERVAL 1 HOUR), 1)
                """, merchantId);
        long activityId = jdbc.queryForObject(
                "SELECT id FROM livestream_price_activity WHERE merchant_id=? AND activity_code='V4D-LIVE'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO livestream_price_activity_item
                    (merchant_id,activity_id,product_id,sku_id,activity_price)
                VALUES (?, ?, ?, ?, 45.00)
                """, merchantId, activityId, productId, skuA);
        addToCart(principal, skuA, 2);
        tx.execute(status -> carts.addItem(principal, skuA, 3, activityId));

        assertFalse(carts.getCart(principal).selectedStockAvailable());
        assertFalse(orders.getConfirmation(principal, addressId).canCreateOrder());

        setMultiWarehouseEnabled(true);
        assertTrue(carts.getCart(principal).selectedStockAvailable());
        var preview = orders.getConfirmation(principal, addressId);
        assertTrue(preview.canCreateOrder());
        assertTrue(preview.items().stream().allMatch(item -> item.stockAvailable()));
        var order = tx.execute(status -> orders.createOrder(
                principal, addressId, nextKey("lines"), "", preview.confirmationFingerprint()));
        assertEquals(5, reservations(order.orderId()).stream()
                .mapToLong(row -> Long.parseLong(row.split(":")[2])).sum());
        assertEquals(2, reserved(wh1, skuA));
        assertEquals(3, reserved(wh2, skuA));
    }

    @Test
    void concurrentBuyersNeverOversellSplitStock() throws Exception {
        stock(wh1, skuA, 2, 0);
        stock(wh2, skuA, 3, 0);
        setMultiWarehouseEnabled(true);
        addToCart(principal, skuA, 5);

        long otherCustomerId = insertCustomer("KHV4D002", "v4d-openid-2");
        ConsumerPrincipal other = new ConsumerPrincipal(otherCustomerId, merchantId, "V4D客户二");
        long otherAddressId = createAddress(other);
        addToCart(other, skuA, 5);

        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> {
                start.await();
                return attemptCreate(principal, addressId, nextKey("race-a"));
            });
            var second = pool.submit(() -> {
                start.await();
                return attemptCreate(other, otherAddressId, nextKey("race-b"));
            });
            start.countDown();
            List<String> results = List.of(
                    first.get(60, TimeUnit.SECONDS), second.get(60, TimeUnit.SECONDS));
            assertEquals(1, results.stream().filter("OK"::equals).count(), results.toString());
            assertEquals(1, results.stream().filter("ORDER_STOCK_NOT_ENOUGH"::equals).count(),
                    results.toString());
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, orderCount());
        assertEquals(2, reserved(wh1, skuA));
        assertEquals(3, reserved(wh2, skuA));
        long orderId = jdbc.queryForObject(
                "SELECT id FROM sales_order WHERE merchant_id=?", Long.class, merchantId);
        assertEquals(List.of(wh1 + ":" + skuA + ":2", wh2 + ":" + skuA + ":3"),
                reservations(orderId));
    }

    private String attemptCreate(ConsumerPrincipal owner, long ownerAddressId, String key) {
        try {
            tx.execute(status -> orders.createOrder(owner, ownerAddressId, key, ""));
            return "OK";
        } catch (BusinessException exception) {
            return exception.getCode();
        }
    }
}
