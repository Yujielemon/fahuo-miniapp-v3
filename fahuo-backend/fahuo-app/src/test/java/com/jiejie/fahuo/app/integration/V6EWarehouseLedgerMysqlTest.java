package com.jiejie.fahuo.app.integration;

import com.jiejie.fahuo.app.service.AdminOrderService;
import com.jiejie.fahuo.app.service.AdminWarehouseService;
import com.jiejie.fahuo.app.service.ConsumerAddressService;
import com.jiejie.fahuo.app.service.ConsumerCartService;
import com.jiejie.fahuo.app.service.ConsumerOrderService;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService;
import com.jiejie.fahuo.product.SchemeEPricingService;
import com.jiejie.fahuo.system.service.OperationLogService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MySQLContainer;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V6 E group (Issue #101, V6-15/20/21): warehouse reassignment of a
 * split reservation, inventory ledger before/after/delta semantics, and
 * read-only inventory patrol.
 *
 * The multi-warehouse checkout switch stays OFF in production
 * (FAHUO_MULTI_WAREHOUSE_CHECKOUT_ENABLED=false). Tests flip it by
 * reflection only, to create a same-order-item split reservation; the
 * reassignment path itself does not read the switch. Synthetic data in
 * an isolated Testcontainers MySQL only.
 */
class V6EWarehouseLedgerMysqlTest {
    private static final String MERCHANT_CODE = "v6e-test";

    private static MySQLContainer<?> mysql;

    /**
     * Isolated MySQL only: either a scratch database given by
     * -Dv6e.test.jdbc.url (user/password default test/test, overridable
     * with -Dv6e.test.jdbc.user/password; the schema is cleaned by
     * Flyway, so never point it at a business database), or a
     * Testcontainers mysql:8.4. Skipped when neither is available.
     */
    private static DriverManagerDataSource dataSource() {
        String url = System.getProperty("v6e.test.jdbc.url");
        if (url != null && !url.isBlank()) {
            return new DriverManagerDataSource(url,
                    System.getProperty("v6e.test.jdbc.user", "test"),
                    System.getProperty("v6e.test.jdbc.password", "test"));
        }
        Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(),
                "V6E scratch MySQL not configured and Docker unavailable");
        if (mysql == null) {
            mysql = new MySQLContainer<>("mysql:8.4")
                    .withDatabaseName("fahuo_v6e_it")
                    .withUsername("test")
                    .withPassword("test")
                    .withEnv("MYSQL_ROOT_HOST", "%");
            mysql.start();
        }
        return new DriverManagerDataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
    }

    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private ConsumerCartService carts;
    private ConsumerOrderService orders;
    private AdminOrderService adminOrders;
    private AdminWarehouseService warehouses;
    private ConsumerPrincipal principal;
    private long merchantId;
    private long actorId;
    private long skuA;
    private long skuB;
    private long wh1;
    private long wh2;
    private long wh3;
    private long addressId;
    private final AtomicInteger sequence = new AtomicInteger();

    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = dataSource();
        jdbc = new JdbcTemplate(dataSource);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration")
                .cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration")
                .load().migrate();
        DataSourceTransactionManager manager = new DataSourceTransactionManager(dataSource);
        tx = new TransactionTemplate(manager);

        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES(?,'V6E测试商家')",
                MERCHANT_CODE);
        merchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code=?", Long.class, MERCHANT_CODE);
        jdbc.update("""
                INSERT INTO sys_staff
                (merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                VALUES(?,'actor','test-only-hash','actor',1,0,NOW(3))
                """, merchantId);
        actorId = jdbc.queryForObject(
                "SELECT id FROM sys_staff WHERE merchant_id=? AND username='actor'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)
                VALUES(?,'KHV6E001','v6e-openid','V6E客户',1)
                """, merchantId);
        long customerId = jdbc.queryForObject(
                "SELECT id FROM customer WHERE merchant_id=? AND wx_openid='v6e-openid'",
                Long.class, merchantId);
        principal = new ConsumerPrincipal(customerId, merchantId, "V6E客户");
        jdbc.update("""
                INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price)
                VALUES(?,'V6E-STYLE','V6E测试商品',1,0,50.00)
                """, merchantId);
        long productId = jdbc.queryForObject(
                "SELECT id FROM product WHERE merchant_id=? AND style_code='V6E-STYLE'",
                Long.class, merchantId);
        skuA = insertSku(productId, "V6E-SKU-A", "黑色", "M");
        skuB = insertSku(productId, "V6E-SKU-B", "白色", "L");
        wh1 = insertWarehouse("V6E-WH-1", 1, 0);
        wh2 = insertWarehouse("V6E-WH-2", 0, 1);
        wh3 = insertWarehouse("V6E-WH-3", 0, 2);
        jdbc.update("INSERT INTO merchant_shipping_config(merchant_id,flat_shipping_fee,status) VALUES(?,0.00,1)",
                merchantId);

        ConsumerPriceQuoteService quotes = new ConsumerPriceQuoteService(
                jdbc, new SchemeEPricingService(jdbc), MERCHANT_CODE);
        carts = new ConsumerCartService(jdbc, quotes, MERCHANT_CODE);
        ConsumerAddressService addresses = new ConsumerAddressService(jdbc, MERCHANT_CODE);
        orders = new ConsumerOrderService(jdbc, quotes, addresses, MERCHANT_CODE);
        OperationLogService logs = new OperationLogService(jdbc);
        adminOrders = new AdminOrderService(jdbc, manager, orders, logs);
        warehouses = new AdminWarehouseService(jdbc, manager, logs);
        addressId = tx.execute(status -> addresses.create(principal,
                new ConsumerAddressService.AddressCommand(
                        "张三", "13800138000", "浙江省", "杭州市", "余杭区",
                        "文一西路100号", null, true))).id();
        setMultiWarehouseEnabled(false);
    }

    private long insertSku(long productId, String code, String color, String size) {
        jdbc.update("""
                INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status)
                VALUES(?,?,?,?,?,1)
                """, merchantId, productId, code, color, size);
        return jdbc.queryForObject(
                "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code=?",
                Long.class, merchantId, code);
    }

    private long insertWarehouse(String code, int isDefault, int sortOrder) {
        jdbc.update("""
                INSERT INTO warehouse(merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order)
                VALUES(?,?,?,1,?,?)
                """, merchantId, code, code, isDefault, sortOrder);
        return jdbc.queryForObject(
                "SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code=?",
                Long.class, merchantId, code);
    }

    private void stock(long warehouseId, long skuId, long onHand) {
        jdbc.update("""
                INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty)
                VALUES(?,?,?,?,0)
                """, merchantId, warehouseId, skuId, onHand);
    }

    /** Test-only switch flip; production configuration stays OFF. */
    private void setMultiWarehouseEnabled(boolean enabled) {
        ReflectionTestUtils.setField(carts, "multiWarehouseCheckoutEnabled", enabled);
        ReflectionTestUtils.setField(orders, "multiWarehouseCheckoutEnabled", enabled);
    }

    private ConsumerOrderService.OrderView buy(boolean multi, Object... skuQty) {
        setMultiWarehouseEnabled(multi);
        for (int i = 0; i < skuQty.length; i += 2) {
            long sku = (Long) skuQty[i];
            int qty = (Integer) skuQty[i + 1];
            tx.executeWithoutResult(status -> carts.addItem(principal, sku, qty, null));
        }
        String key = "v6e-order-" + sequence.incrementAndGet();
        var order = tx.execute(status -> orders.createOrder(principal, addressId, key, ""));
        setMultiWarehouseEnabled(false);
        return order;
    }

    /**
     * Same order item split 2 (wh1) + 3 (wh2). wh3 cannot fulfil the
     * order at checkout (only 4, so the planner must split), then is
     * replenished to 10 so it can take the whole order on assign.
     */
    private ConsumerOrderService.OrderView splitOrder() {
        stock(wh1, skuA, 2);
        stock(wh2, skuA, 3);
        stock(wh3, skuA, 4);
        var order = buy(true, skuA, 5);
        assertEquals("MULTI", jdbc.queryForObject(
                "SELECT fulfillment_mode FROM sales_order WHERE id=?", String.class, order.orderId()));
        assertEquals(List.of(wh1 + ":2", wh2 + ":3"), reservations(order.orderId()));
        jdbc.update("UPDATE inventory SET on_hand_qty=10 WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                merchantId, wh3, skuA);
        return order;
    }

    private List<String> reservations(long orderId) {
        return jdbc.query("""
                SELECT warehouse_id,quantity FROM sales_order_item_reservation
                WHERE merchant_id=? AND order_id=? ORDER BY warehouse_id,id
                """, (rs, n) -> rs.getLong(1) + ":" + rs.getLong(2), merchantId, orderId);
    }

    private long[] inventory(long warehouseId, long skuId) {
        return jdbc.query("""
                SELECT on_hand_qty,reserved_qty FROM inventory
                WHERE merchant_id=? AND warehouse_id=? AND sku_id=?
                """, rs -> rs.next() ? new long[]{rs.getLong(1), rs.getLong(2)} : new long[]{0, 0},
                merchantId, warehouseId, skuId);
    }

    private record Txn(long onHandDelta, long reservedDelta, Long onHandBefore, Long onHandAfter,
                       Long reservedBefore, Long reservedAfter, int rows) {}

    private Txn txn(long orderId, long warehouseId, long skuId, String type) {
        return jdbc.query("""
                SELECT on_hand_delta,reserved_delta,on_hand_before,on_hand_after,
                       reserved_before,reserved_after
                FROM inventory_txn
                WHERE merchant_id=? AND reference_type='SALES_ORDER' AND reference_id=?
                  AND warehouse_id=? AND sku_id=? AND txn_type=?
                """, rs -> {
                    if (!rs.next()) return new Txn(0, 0, null, null, null, null, 0);
                    Txn first = new Txn(rs.getLong(1), rs.getLong(2),
                            rs.getObject(3, Long.class), rs.getObject(4, Long.class),
                            rs.getObject(5, Long.class), rs.getObject(6, Long.class), 1);
                    int rows = 1;
                    while (rs.next()) rows++;
                    return new Txn(first.onHandDelta(), first.reservedDelta(), first.onHandBefore(),
                            first.onHandAfter(), first.reservedBefore(), first.reservedAfter(), rows);
                }, merchantId, orderId, warehouseId, skuId, type);
    }

    // ---------- V6-15 ----------

    @Test
    void sameItemSplitAcrossTwoWarehousesAssignToThirdMergesQuantity() {
        var order = splitOrder();
        var summary = adminOrders.assignWarehouse(merchantId, order.orderNo(), actorId, wh3);
        assertEquals(wh3, summary.warehouseId());
        assertEquals("SINGLE", jdbc.queryForObject(
                "SELECT fulfillment_mode FROM sales_order WHERE id=?", String.class, order.orderId()));
        // Merged into exactly one reservation row of 5 at the target; the
        // V11 unique key (merchant, order_item, warehouse) is retained.
        assertEquals(List.of(wh3 + ":5"), reservations(order.orderId()));
        assertArrayEquals(new long[]{2, 0}, inventory(wh1, skuA));
        assertArrayEquals(new long[]{3, 0}, inventory(wh2, skuA));
        assertArrayEquals(new long[]{10, 5}, inventory(wh3, skuA));
        // Ledger: releases at both old warehouses, one reserve at target.
        assertEquals(-2, txn(order.orderId(), wh1, skuA, "RELEASE").reservedDelta());
        assertEquals(-3, txn(order.orderId(), wh2, skuA, "RELEASE").reservedDelta());
        Txn reserve = txn(order.orderId(), wh3, skuA, "RESERVE");
        assertEquals(1, reserve.rows());
        assertEquals(5, reserve.reservedDelta());
        assertEquals(0L, reserve.reservedBefore());
        assertEquals(5L, reserve.reservedAfter());
    }

    @Test
    void sameItemSplitAssignToPrimaryWarehouseConsolidates() {
        var order = splitOrder();
        // Target already holds part of the same item; give it full stock.
        jdbc.update("UPDATE inventory SET on_hand_qty=10 WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                merchantId, wh1, skuA);
        var summary = adminOrders.assignWarehouse(merchantId, order.orderNo(), actorId, wh1);
        assertEquals(wh1, summary.warehouseId());
        assertEquals("SINGLE", jdbc.queryForObject(
                "SELECT fulfillment_mode FROM sales_order WHERE id=?", String.class, order.orderId()));
        assertEquals(List.of(wh1 + ":5"), reservations(order.orderId()));
        assertArrayEquals(new long[]{10, 5}, inventory(wh1, skuA));
        assertArrayEquals(new long[]{3, 0}, inventory(wh2, skuA));
        assertArrayEquals(new long[]{10, 0}, inventory(wh3, skuA));
    }

    @Test
    void differentItemsSplitAcrossWarehousesAssignStillWorks() {
        stock(wh1, skuA, 5);
        stock(wh2, skuB, 5);
        stock(wh3, skuA, 0);
        stock(wh3, skuB, 0);
        var order = buy(true, skuA, 2, skuB, 2);
        assertEquals("MULTI", jdbc.queryForObject(
                "SELECT fulfillment_mode FROM sales_order WHERE id=?", String.class, order.orderId()));
        assertEquals(List.of(wh1 + ":2", wh2 + ":2"), reservations(order.orderId()));
        jdbc.update("UPDATE inventory SET on_hand_qty=10 WHERE merchant_id=? AND warehouse_id=?",
                merchantId, wh3);
        adminOrders.assignWarehouse(merchantId, order.orderNo(), actorId, wh3);
        assertEquals(List.of(wh3 + ":2", wh3 + ":2"), reservations(order.orderId()));
        assertArrayEquals(new long[]{10, 2}, inventory(wh3, skuA));
        assertArrayEquals(new long[]{10, 2}, inventory(wh3, skuB));
        assertArrayEquals(new long[]{5, 0}, inventory(wh1, skuA));
        assertArrayEquals(new long[]{5, 0}, inventory(wh2, skuB));
    }

    @Test
    void singleWarehouseAssignStillWorks() {
        stock(wh1, skuA, 10);
        stock(wh2, skuA, 10);
        var order = buy(false, skuA, 2);
        adminOrders.assignWarehouse(merchantId, order.orderNo(), actorId, wh2);
        assertEquals(List.of(wh2 + ":2"), reservations(order.orderId()));
        assertArrayEquals(new long[]{10, 0}, inventory(wh1, skuA));
        assertArrayEquals(new long[]{10, 2}, inventory(wh2, skuA));
    }

    @Test
    void assignSplitToShortWarehouseRollsBackUnchanged() {
        var order = splitOrder();
        jdbc.update("UPDATE inventory SET on_hand_qty=4 WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                merchantId, wh3, skuA);
        BusinessException blocked = assertThrows(BusinessException.class, () ->
                adminOrders.assignWarehouse(merchantId, order.orderNo(), actorId, wh3));
        assertEquals("ORDER_WAREHOUSE_STOCK", blocked.getCode());
        assertEquals(List.of(wh1 + ":2", wh2 + ":3"), reservations(order.orderId()));
        assertArrayEquals(new long[]{2, 2}, inventory(wh1, skuA));
        assertArrayEquals(new long[]{3, 3}, inventory(wh2, skuA));
        assertArrayEquals(new long[]{4, 0}, inventory(wh3, skuA));
        assertEquals(0, txn(order.orderId(), wh1, skuA, "RELEASE").rows());
        assertEquals("MULTI", jdbc.queryForObject(
                "SELECT fulfillment_mode FROM sales_order WHERE id=?", String.class, order.orderId()));
    }

    @Test
    void assignFailureMidwayRollsBackReleasesAndLedger() {
        var order = splitOrder();
        // Corrupt wh1 reserved below the reservation so the release step
        // fails after the stock check has passed: the whole transaction
        // must roll back (no partial release, no ledger rows).
        jdbc.update("UPDATE inventory SET reserved_qty=1 WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                merchantId, wh1, skuA);
        assertThrows(RuntimeException.class, () ->
                adminOrders.assignWarehouse(merchantId, order.orderNo(), actorId, wh3));
        assertEquals(List.of(wh1 + ":2", wh2 + ":3"), reservations(order.orderId()));
        assertArrayEquals(new long[]{2, 1}, inventory(wh1, skuA));
        assertArrayEquals(new long[]{3, 3}, inventory(wh2, skuA));
        assertArrayEquals(new long[]{10, 0}, inventory(wh3, skuA));
        assertEquals(0, txn(order.orderId(), wh1, skuA, "RELEASE").rows());
        assertEquals(0, txn(order.orderId(), wh2, skuA, "RELEASE").rows());
        assertEquals(0, txn(order.orderId(), wh3, skuA, "RESERVE").rows());
    }

    @Test
    void concurrentAssignOfSplitOrderMergesExactlyOnce() throws Exception {
        var order = splitOrder();
        var pool = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        try {
            var futures = List.of(
                    pool.submit(() -> {
                        start.await();
                        return adminOrders.assignWarehouse(
                                merchantId, order.orderNo(), actorId, wh3).warehouseId();
                    }),
                    pool.submit(() -> {
                        start.await();
                        return adminOrders.assignWarehouse(
                                merchantId, order.orderNo(), actorId, wh3).warehouseId();
                    }));
            start.countDown();
            for (var future : futures) assertEquals(wh3, future.get(30, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertEquals(List.of(wh3 + ":5"), reservations(order.orderId()));
        assertArrayEquals(new long[]{2, 0}, inventory(wh1, skuA));
        assertArrayEquals(new long[]{3, 0}, inventory(wh2, skuA));
        assertArrayEquals(new long[]{10, 5}, inventory(wh3, skuA));
        assertEquals(5, txn(order.orderId(), wh3, skuA, "RESERVE").reservedDelta());
        assertEquals(-2, txn(order.orderId(), wh1, skuA, "RELEASE").reservedDelta());
        assertEquals(-3, txn(order.orderId(), wh2, skuA, "RELEASE").reservedDelta());
    }

    // ---------- V6-20 ----------

    @Test
    void perEntryLedgerBeforeAfterMatchesDelta() {
        var submitted = warehouses.submit(merchantId, actorId,
                new AdminWarehouseService.OperationCommand(
                        "v6e-inbound-00000001", "INBOUND", wh1, null, skuA, 10L, "V6E入库"));
        warehouses.review(merchantId, submitted.id(), actorId, true, "同意", true);
        Txn inbound = jdbc.query("""
                SELECT on_hand_delta,reserved_delta,on_hand_before,on_hand_after,
                       reserved_before,reserved_after
                FROM inventory_txn
                WHERE merchant_id=? AND reference_type='INVENTORY_OPERATION' AND reference_id=?
                """, rs -> rs.next() ? new Txn(rs.getLong(1), rs.getLong(2),
                        rs.getObject(3, Long.class), rs.getObject(4, Long.class),
                        rs.getObject(5, Long.class), rs.getObject(6, Long.class), 1) : null,
                merchantId, submitted.id());
        assertNotNull(inbound);
        assertEquals(10, inbound.onHandDelta());
        assertEquals(0L, inbound.onHandBefore());
        assertEquals(10L, inbound.onHandAfter());
        assertEquals(inbound.onHandDelta(), inbound.onHandAfter() - inbound.onHandBefore());
        assertEquals(0, inbound.reservedDelta());
        assertEquals(0L, inbound.reservedBefore());
        assertEquals(0L, inbound.reservedAfter());
    }

    @Test
    void mergedLedgerDeltaIsSumAndBeforeAfterSpanMovements() {
        stock(wh1, skuA, 10);
        stock(wh2, skuA, 10);
        var order = buy(false, skuA, 2);
        adminOrders.assignWarehouse(merchantId, order.orderNo(), actorId, wh2);
        adminOrders.assignWarehouse(merchantId, order.orderNo(), actorId, wh1);
        // One merged RESERVE row at wh1: checkout +2 and re-assign +2.
        Txn reserve = txn(order.orderId(), wh1, skuA, "RESERVE");
        assertEquals(1, reserve.rows());
        assertEquals(4, reserve.reservedDelta());
        // Before is the first movement's before, after is the latest
        // movement's after. With an intervening RELEASE, after-before
        // (2) intentionally differs from the summed delta (4); the
        // patrol below therefore verifies stock from baseline + summed
        // deltas, never from after-before of a merged row.
        assertEquals(0L, reserve.reservedBefore());
        assertEquals(2L, reserve.reservedAfter());
        Txn release = txn(order.orderId(), wh1, skuA, "RELEASE");
        assertEquals(-2, release.reservedDelta());
        assertEquals(2L, release.reservedBefore());
        assertEquals(0L, release.reservedAfter());
        assertEquals(release.reservedDelta(), release.reservedAfter() - release.reservedBefore());
    }

    @Test
    void mergedOntoHistoricalNullBalanceRowKeepsBeforeUnknown() {
        stock(wh1, skuA, 10);
        stock(wh2, skuA, 10);
        var order = buy(false, skuA, 2);
        // Simulate a pre-V48 historical row: delta present, balances NULL.
        jdbc.update("""
                UPDATE inventory_txn SET on_hand_before=NULL,on_hand_after=NULL,
                       reserved_before=NULL,reserved_after=NULL,operator_type=NULL,operator_id=NULL
                WHERE merchant_id=? AND reference_type='SALES_ORDER' AND reference_id=?
                  AND warehouse_id=? AND txn_type='RESERVE'
                """, merchantId, order.orderId(), wh1);
        adminOrders.assignWarehouse(merchantId, order.orderNo(), actorId, wh2);
        adminOrders.assignWarehouse(merchantId, order.orderNo(), actorId, wh1);
        Txn reserve = txn(order.orderId(), wh1, skuA, "RESERVE");
        assertEquals(4, reserve.reservedDelta());
        // The historical movement's before balance is unknowable; filling
        // it with the latest movement's before would fabricate a span.
        assertNull(reserve.reservedBefore());
        assertNull(reserve.onHandBefore());
        assertEquals(2L, reserve.reservedAfter());
    }

    // ---------- V6-21 ----------

    @Test
    void patrolVerifiesBaselinePlusLedgerAndOnlyAlertsOnDiff() {
        // Inbound through the ledger: baseline 0 + 10 = on-hand 10.
        var submitted = warehouses.submit(merchantId, actorId,
                new AdminWarehouseService.OperationCommand(
                        "v6e-patrol-in-000001", "INBOUND", wh1, null, skuA, 10L, "V6E巡检入库"));
        warehouses.review(merchantId, submitted.id(), actorId, true, "同意", true);
        stock(wh2, skuA, 10);
        var order = buy(false, skuA, 2);
        adminOrders.assignWarehouse(merchantId, order.orderNo(), actorId, wh2);
        adminOrders.assignWarehouse(merchantId, order.orderNo(), actorId, wh1);
        // wh1: baseline 0, deltas +10 inbound, reserve +2-2+2 merged,
        // release -2 => on-hand 10, reserved 2. wh2: seeded 10 captured
        // by the first ledger row's before balance, reserve/release net 0.
        var clean = warehouses.inventoryPatrol(merchantId, actorId);
        assertEquals(2, clean.checked());
        assertEquals(2, clean.ok());
        assertEquals(0, clean.diff());
        assertEquals(0, clean.unverifiable());
        assertTrue(clean.rows().isEmpty());

        // Drift the actual stock without a ledger row: patrol must alert
        // with expected/actual/diff and must not change the quantity.
        jdbc.update("UPDATE inventory SET on_hand_qty=9 WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                merchantId, wh1, skuA);
        var drifted = warehouses.inventoryPatrol(merchantId, actorId);
        assertEquals(1, drifted.diff());
        assertEquals(1, drifted.rows().size());
        var row = drifted.rows().get(0);
        assertEquals("DIFF", row.status());
        assertEquals(wh1, row.warehouseId());
        assertEquals(10L, row.expectedOnHand());
        assertEquals(9L, row.actualOnHand());
        assertEquals(-1L, row.onHandDiff());
        assertEquals(2L, row.expectedReserved());
        assertEquals(2L, row.actualReserved());
        assertArrayEquals(new long[]{9, 2}, inventory(wh1, skuA));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM sys_operation_log
                WHERE merchant_id=? AND module='INVENTORY' AND action='PATROL_DIFF'
                """, Integer.class, merchantId));
    }

    @Test
    void patrolReportsUnverifiableInsteadOfGuessing() {
        // Seeded stock with no ledger row at all.
        stock(wh1, skuA, 7);
        // Historical NULL-balance ledger row.
        stock(wh2, skuA, 10);
        var order = buy(false, skuA, 2);
        jdbc.update("""
                UPDATE inventory_txn SET on_hand_before=NULL,on_hand_after=NULL,
                       reserved_before=NULL,reserved_after=NULL
                WHERE merchant_id=? AND reference_type='SALES_ORDER' AND reference_id=?
                """, merchantId, order.orderId());
        long[] beforeWh1 = inventory(wh1, skuA);
        long[] beforeWh2 = inventory(wh2, skuA);
        var report = warehouses.inventoryPatrol(merchantId, actorId);
        assertEquals(0, report.diff());
        assertEquals(2, report.unverifiable());
        assertEquals(List.of("UNVERIFIABLE_HISTORICAL_BALANCE", "UNVERIFIABLE_NO_LEDGER"),
                report.rows().stream().map(AdminWarehouseService.PatrolRow::status).sorted().toList());
        // Nothing was auto-corrected.
        assertArrayEquals(beforeWh1, inventory(wh1, skuA));
        assertArrayEquals(beforeWh2, inventory(wh2, skuA));
    }
}
