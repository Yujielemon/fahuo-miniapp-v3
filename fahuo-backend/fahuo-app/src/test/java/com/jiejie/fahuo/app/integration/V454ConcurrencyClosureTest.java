package com.jiejie.fahuo.app.integration;

import com.jiejie.fahuo.app.service.AdminPurchaseService;
import com.jiejie.fahuo.app.service.AdminRefundRestockService;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V45-4 warehouse concurrency closure (W06-W10):
 * 1-4. W08 stocktake fence vs real checkout reservation / cancel-release /
 *      a second pending stocktake / a genuine approve-vs-checkout race.
 * 5.   W06 an empty warehouse with a pending refund-restock on a COMPLETED
 *      order cannot be deactivated.
 * 6-7. W07 transfer approval against a disabled target warehouse, and a
 *      transfer of exactly the available quantity (on_hand - reserved).
 * 8.   W10 purchase over-return is rejected; return approval replayed
 *      concurrently still applies exactly once.
 * 9.   W10 ledger reconciliation after mixed inbound / transfer / purchase
 *      receipt / reservation / cancel-release movements.
 * 10.  W09 allocation priority: equal sort_order falls back to warehouse id,
 *      and the default warehouse wins even with a larger sort_order.
 *
 * Assembly mirrors V453RefundConsistencyTest / V453PartialReturnClosureTest
 * (Testcontainers MySQL 8.4, Flyway clean+migrate, hand-assembled services).
 * Stock is established through approved warehouse operations rather than
 * direct inventory inserts, so inventory_txn sums can be reconciled against
 * the book quantities. Checkout goes through ConsumerOrderService.
 * Docker is mandatory.
 *
 * Note on case 3: approving a zero-delta stocktake must leave an ADJUST flow
 * row (on_hand_delta=0, reserved_delta=0) so the second pending stocktake
 * goes stale. That requires ck_inventory_txn_delta to permit 0/0 rows; if
 * the constraint still forbids them, the first approval fails there and a
 * migration relaxing it is needed.
 */
@Testcontainers
class V454ConcurrencyClosureTest {
    private static final String MERCHANT_CODE = "v454-it";

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_v454_it")
            .withUsername("test")
            .withPassword("test")
            .withEnv("MYSQL_ROOT_HOST", "%");

    private JdbcTemplate jdbc;
    private DataSourceTransactionManager tm;
    private AdminWarehouseService warehouses;
    private AdminPurchaseService purchases;
    private AdminRefundRestockService restocks;
    private ConsumerOrderService orders;
    private ConsumerCartService carts;
    private ConsumerPrincipal principal;
    private long merchantId;
    private long staff1;
    private long staff2;
    private long customerId;
    private long warehouseId;
    private long warehouse2Id;
    private long skuId;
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
        tm = new DataSourceTransactionManager(dataSource);
        OperationLogService logs = new OperationLogService(jdbc);
        warehouses = new AdminWarehouseService(jdbc, tm, logs);
        purchases = new AdminPurchaseService(jdbc, tm, warehouses, logs);
        restocks = new AdminRefundRestockService(jdbc, tm, warehouses, logs);
        seed();
    }

    private void seed() {
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name,status) VALUES(?, 'V454 测试商家',1)",
                MERCHANT_CODE);
        merchantId = jdbc.queryForObject("SELECT id FROM sys_merchant WHERE merchant_code=?",
                Long.class, MERCHANT_CODE);
        for (String name : List.of("v454-admin-1", "v454-admin-2")) {
            jdbc.update("""
                    INSERT INTO sys_staff(merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                    VALUES(?,?,'test-only-hash',?,1,0,NOW(3))
                    """, merchantId, name, name);
        }
        staff1 = jdbc.queryForObject("SELECT id FROM sys_staff WHERE merchant_id=? AND username='v454-admin-1'",
                Long.class, merchantId);
        staff2 = jdbc.queryForObject("SELECT id FROM sys_staff WHERE merchant_id=? AND username='v454-admin-2'",
                Long.class, merchantId);
        jdbc.update("INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status) VALUES(?,'V454-CUSTOMER','v454-openid','V454 测试客户',1)",
                merchantId);
        customerId = jdbc.queryForObject("SELECT id FROM customer WHERE merchant_id=? AND wx_openid='v454-openid'",
                Long.class, merchantId);
        principal = new ConsumerPrincipal(customerId, merchantId, "V454 测试客户");
        jdbc.update("INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price) VALUES(?,'V454-STYLE','V454-STYLE',1,0,50.00)",
                merchantId);
        long productId = jdbc.queryForObject("SELECT id FROM product WHERE merchant_id=? AND style_code='V454-STYLE'",
                Long.class, merchantId);
        jdbc.update("INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status) VALUES(?,?,'V454-SKU','蓝色','XL',1)",
                merchantId, productId);
        skuId = jdbc.queryForObject("SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='V454-SKU'",
                Long.class, merchantId);
        // Warehouses through the real service; no inventory rows yet, stock is
        // built per test through approved operations so flows reconcile.
        warehouseId = warehouses.saveWarehouse(merchantId, null, staff1,
                new AdminWarehouseService.WarehouseCommand("V454-WH", "V454 主仓", null, 1, true, 0)).id();
        warehouse2Id = warehouses.saveWarehouse(merchantId, null, staff1,
                new AdminWarehouseService.WarehouseCommand("V454-WH2", "V454 第二仓", null, 1, false, 1)).id();
        jdbc.update("INSERT INTO merchant_shipping_config(merchant_id,flat_shipping_fee,status) VALUES(?,10.00,1)",
                merchantId);
        ConsumerAddressService addresses = new ConsumerAddressService(jdbc, MERCHANT_CODE);
        ConsumerPriceQuoteService quotes = new ConsumerPriceQuoteService(
                jdbc, new SchemeEPricingService(jdbc), MERCHANT_CODE);
        carts = new ConsumerCartService(jdbc, quotes, MERCHANT_CODE);
        orders = new ConsumerOrderService(jdbc, quotes, addresses, MERCHANT_CODE);
        var address = tx().execute(s -> addresses.create(principal,
                new ConsumerAddressService.AddressCommand("张三", "13800138000", "浙江省", "杭州市",
                        "余杭区", "文一西路100号", null, true)));
        addressId = address.id();
    }

    // ---- helpers ----

    private TransactionTemplate tx() {
        TransactionTemplate template = new TransactionTemplate(tm);
        // Mirror ConsumerOrderService's @Transactional(READ_COMMITTED); the
        // hand-assembled service has no Spring proxy to apply it.
        template.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return template;
    }

    private String key(String prefix) {
        return prefix + "-" + String.format("%04d", sequence.incrementAndGet());
    }

    private AdminWarehouseService.Operation submit(String type, long warehouse, Long target, long quantity) {
        return warehouses.submit(merchantId, staff1, new AdminWarehouseService.OperationCommand(
                key("v454-op-" + type.toLowerCase()), type, warehouse, target, skuId, quantity,
                "V454 " + type));
    }

    private AdminWarehouseService.Operation approve(AdminWarehouseService.Operation operation) {
        return warehouses.review(merchantId, operation.id(), staff2, true, "通过");
    }

    private void inbound(long warehouse, long quantity) {
        assertEquals("APPROVED", approve(submit("INBOUND", warehouse, null, quantity)).status());
    }

    private long onHand(long warehouse) {
        List<Long> rows = jdbc.queryForList(
                "SELECT on_hand_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                Long.class, merchantId, warehouse, skuId);
        return rows.isEmpty() ? 0 : rows.get(0);
    }

    private long reserved(long warehouse) {
        List<Long> rows = jdbc.queryForList(
                "SELECT reserved_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                Long.class, merchantId, warehouse, skuId);
        return rows.isEmpty() ? 0 : rows.get(0);
    }

    private String operationStatus(long operationId) {
        return jdbc.queryForObject(
                "SELECT status FROM inventory_operation WHERE merchant_id=? AND id=?",
                String.class, merchantId, operationId);
    }

    private long flowCount(String type, long referenceId) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM inventory_txn
                WHERE merchant_id=? AND txn_type=? AND reference_id=?
                """, Long.class, merchantId, type, referenceId);
    }

    /** SUM(flow deltas) must equal the book quantities for this warehouse/SKU. */
    private void assertLedger(long warehouse) {
        Map<String, Object> sums = jdbc.queryForMap("""
                SELECT COALESCE(SUM(on_hand_delta),0) AS on_sum,
                       COALESCE(SUM(reserved_delta),0) AS res_sum
                FROM inventory_txn WHERE merchant_id=? AND warehouse_id=? AND sku_id=?
                """, merchantId, warehouse, skuId);
        assertEquals(onHand(warehouse), ((Number) sums.get("on_sum")).longValue(),
                "on_hand ledger mismatch, warehouse " + warehouse);
        assertEquals(reserved(warehouse), ((Number) sums.get("res_sum")).longValue(),
                "reserved ledger mismatch, warehouse " + warehouse);
        assertTrue(reserved(warehouse) <= onHand(warehouse),
                "reserved exceeds on_hand, warehouse " + warehouse);
    }

    private void assertAllLedgers() {
        List<long[]> rows = jdbc.query("""
                SELECT warehouse_id,sku_id FROM inventory WHERE merchant_id=?
                ORDER BY warehouse_id,sku_id
                """, (r, n) -> new long[]{r.getLong(1), r.getLong(2)}, merchantId);
        assertFalse(rows.isEmpty(), "expected inventory rows to reconcile");
        for (long[] row : rows) {
            Map<String, Object> sums = jdbc.queryForMap("""
                    SELECT COALESCE(SUM(on_hand_delta),0) AS on_sum,
                           COALESCE(SUM(reserved_delta),0) AS res_sum
                    FROM inventory_txn WHERE merchant_id=? AND warehouse_id=? AND sku_id=?
                    """, merchantId, row[0], row[1]);
            Map<String, Object> book = jdbc.queryForMap("""
                    SELECT on_hand_qty,reserved_qty FROM inventory
                    WHERE merchant_id=? AND warehouse_id=? AND sku_id=?
                    """, merchantId, row[0], row[1]);
            assertEquals(((Number) book.get("on_hand_qty")).longValue(),
                    ((Number) sums.get("on_sum")).longValue(),
                    "on_hand ledger mismatch, warehouse " + row[0] + " sku " + row[1]);
            assertEquals(((Number) book.get("reserved_qty")).longValue(),
                    ((Number) sums.get("res_sum")).longValue(),
                    "reserved ledger mismatch, warehouse " + row[0] + " sku " + row[1]);
        }
    }

    private record PreparedOrder(String requestKey, String fingerprint) {}

    private PreparedOrder prepareOrder(int quantity) {
        tx().executeWithoutResult(s -> carts.addItem(principal, skuId, quantity, null));
        var confirmation = orders.getConfirmation(principal, addressId);
        assertTrue(confirmation.canCreateOrder(),
                "confirmation blocked: " + confirmation.blockingReasons());
        return new PreparedOrder(key("v454-order-request"), confirmation.confirmationFingerprint());
    }

    private ConsumerOrderService.OrderView placeOrder(PreparedOrder prepared) {
        return tx().execute(s -> orders.createOrder(principal, addressId,
                prepared.requestKey(), "", prepared.fingerprint()));
    }

    private ConsumerOrderService.OrderView createOrder(int quantity) {
        return placeOrder(prepareOrder(quantity));
    }

    private void cancelOrder(ConsumerOrderService.OrderView order) {
        Boolean closed = tx().execute(s -> orders.closeUnpaidOrder(order.orderId()));
        assertTrue(Boolean.TRUE.equals(closed), "unpaid order did not close");
        assertEquals("CLOSED", jdbc.queryForObject(
                "SELECT order_status FROM sales_order WHERE merchant_id=? AND id=?",
                String.class, merchantId, order.orderId()));
    }

    private void assertBusiness(String code, Executable executable) {
        BusinessException ex = assertThrows(BusinessException.class, executable);
        assertEquals(code, ex.getCode());
    }

    private record PurchaseFixture(long orderId, long itemId) {}

    private PurchaseFixture createPurchase(long warehouse, long quantity) {
        var supplier = purchases.saveSupplier(merchantId, null, staff1,
                new AdminPurchaseService.SupplierCommand(key("V454-SUP"), "V454 供货商",
                        "联系人", "13800138000", null, null, 1));
        var order = purchases.create(merchantId, staff1, new AdminPurchaseService.Create(
                key("v454-purchase"), supplier.id(), warehouse, null,
                List.of(new AdminPurchaseService.Line(skuId, quantity, new BigDecimal("20.00")))));
        purchases.reviewOrder(merchantId, order.id(), staff2, true, "确认采购");
        long itemId = purchases.detail(merchantId, order.id()).items().get(0).id();
        return new PurchaseFixture(order.id(), itemId);
    }

    private AdminPurchaseService.Movement submitMove(PurchaseFixture purchase, String type, long quantity) {
        return purchases.submitMove(merchantId, purchase.orderId(), staff1,
                new AdminPurchaseService.MoveCommand(key("v454-move-" + type.toLowerCase()),
                        purchase.itemId(), type, quantity, "V454 " + type));
    }

    private <T> List<T> runTogether(Callable<T> first, Callable<T> second) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<T> a = pool.submit(() -> { ready.countDown(); start.await(); return first.call(); });
            Future<T> b = pool.submit(() -> { ready.countDown(); start.await(); return second.call(); });
            assertTrue(ready.await(5, TimeUnit.SECONDS), "workers did not become ready");
            start.countDown();
            return List.of(a.get(30, TimeUnit.SECONDS), b.get(30, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    // ---- 1. W08 stocktake vs real checkout reservation ----

    @Test
    void stocktakeSubmittedBeforeCheckoutReservationGoesStale() {
        inbound(warehouseId, 10);
        var stocktake = submit("STOCKTAKE", warehouseId, null, 8);

        var order = createOrder(3);
        assertEquals(warehouseId, order.warehouseId());
        assertEquals(10, onHand(warehouseId));
        assertEquals(3, reserved(warehouseId));

        // The reservation moved the fence: approval must not overwrite it
        // with the counted quantity.
        assertBusiness("INVENTORY_STOCKTAKE_STALE",
                () -> warehouses.review(merchantId, stocktake.id(), staff2, true, "通过"));
        assertEquals("PENDING", operationStatus(stocktake.id()));
        assertEquals(10, onHand(warehouseId));
        assertEquals(3, reserved(warehouseId));
        assertEquals(0, flowCount("ADJUST", stocktake.id()));
        assertLedger(warehouseId);
    }

    // ---- 2. W08 reserve then cancel-release (net zero) still stale ----

    @Test
    void stocktakeStaleAfterReserveAndCancelReleaseNetZero() {
        inbound(warehouseId, 10);
        var stocktake = submit("STOCKTAKE", warehouseId, null, 8);

        var order = createOrder(3);
        cancelOrder(order);
        // Book quantities are back to the counted snapshot...
        assertEquals(10, onHand(warehouseId));
        assertEquals(0, reserved(warehouseId));

        // ...but RESERVE+RELEASE flows intervened, so the fence still trips.
        assertBusiness("INVENTORY_STOCKTAKE_STALE",
                () -> warehouses.review(merchantId, stocktake.id(), staff2, true, "通过"));
        assertEquals("PENDING", operationStatus(stocktake.id()));
        assertEquals(10, onHand(warehouseId));
        assertEquals(0, reserved(warehouseId));
        assertEquals(0, flowCount("ADJUST", stocktake.id()));
        assertLedger(warehouseId);
    }

    // ---- 3. W08 two pending stocktakes, zero-delta approval leaves a trace ----

    @Test
    void zeroDeltaStocktakeApprovalStalesSecondPendingStocktake() {
        inbound(warehouseId, 10);
        var zeroDelta = submit("STOCKTAKE", warehouseId, null, 10);
        var second = submit("STOCKTAKE", warehouseId, null, 7);

        assertEquals("APPROVED", approve(zeroDelta).status());
        assertEquals(10, onHand(warehouseId));
        // The zero-delta approval must still write an ADJUST flow row;
        // without the trace the second snapshot would still look current.
        assertEquals(1, flowCount("ADJUST", zeroDelta.id()));
        Map<String, Object> adjust = jdbc.queryForMap("""
                SELECT on_hand_delta,reserved_delta FROM inventory_txn
                WHERE merchant_id=? AND txn_type='ADJUST' AND reference_id=?
                """, merchantId, zeroDelta.id());
        assertEquals(0, ((Number) adjust.get("on_hand_delta")).longValue());
        assertEquals(0, ((Number) adjust.get("reserved_delta")).longValue());

        assertBusiness("INVENTORY_STOCKTAKE_STALE",
                () -> warehouses.review(merchantId, second.id(), staff2, true, "通过"));
        assertEquals("PENDING", operationStatus(second.id()));
        assertEquals(10, onHand(warehouseId));
        assertEquals(0, reserved(warehouseId));
        assertLedger(warehouseId);
    }

    // ---- 4. W08 stocktake approval races checkout ----

    @Test
    void stocktakeApprovalRacingCheckoutEndsConsistentEitherWay() throws Exception {
        inbound(warehouseId, 10);
        var stocktake = submit("STOCKTAKE", warehouseId, null, 6);
        // Cart + confirmation prepared before the race; the fingerprint does
        // not cover stock, so checkout stays valid under either outcome.
        PreparedOrder prepared = prepareOrder(4);

        AtomicReference<String> reviewOutcome = new AtomicReference<>();
        AtomicReference<ConsumerOrderService.OrderView> placed = new AtomicReference<>();
        runTogether(
                () -> {
                    try {
                        reviewOutcome.set(warehouses.review(
                                merchantId, stocktake.id(), staff2, true, "通过").status());
                    } catch (BusinessException ex) {
                        reviewOutcome.set(ex.getCode());
                    }
                    return true;
                },
                () -> {
                    placed.set(placeOrder(prepared));
                    return true;
                });

        // Checkout fits under both outcomes (10 or the counted 6), so it
        // must succeed; only the stocktake result depends on who won.
        assertNotNull(placed.get());
        assertEquals(warehouseId, placed.get().warehouseId());
        if ("APPROVED".equals(reviewOutcome.get())) {
            // Approval first: checkout reserved against the counted stock.
            assertEquals("APPROVED", operationStatus(stocktake.id()));
            assertEquals(6, onHand(warehouseId));
            assertEquals(4, reserved(warehouseId));
        } else {
            // Checkout first: the reservation stales the stocktake.
            assertEquals("INVENTORY_STOCKTAKE_STALE", reviewOutcome.get());
            assertEquals("PENDING", operationStatus(stocktake.id()));
            assertEquals(10, onHand(warehouseId));
            assertEquals(4, reserved(warehouseId));
        }
        assertTrue(reserved(warehouseId) <= onHand(warehouseId));
        assertLedger(warehouseId);
    }

    // ---- 5. W06 pending refund-restock blocks deactivation ----

    @Test
    void emptyWarehouseWithPendingRefundRestockCannotBeDeactivated() {
        inbound(warehouseId, 2);
        var order = createOrder(2);
        assertEquals(warehouseId, order.warehouseId());
        // Fixture only: simulate the shipped/signed deduction so the order is
        // COMPLETED and the warehouse empty. The behaviour under test is
        // saveWarehouse; a full pay/ship/sign chain would add nothing here.
        jdbc.update("""
                INSERT INTO inventory_txn(merchant_id,warehouse_id,sku_id,txn_type,
                    on_hand_delta,reserved_delta,reference_type,reference_id,remark)
                VALUES(?,?,?,'DEDUCT',-2,-2,'SALES_ORDER',?,'V454夹具：模拟已发货扣减')
                """, merchantId, warehouseId, skuId, order.orderId());
        jdbc.update("""
                UPDATE inventory SET on_hand_qty=0,reserved_qty=0
                WHERE merchant_id=? AND warehouse_id=? AND sku_id=?
                """, merchantId, warehouseId, skuId);
        jdbc.update("""
                UPDATE sales_order_item_reservation SET status='DEDUCTED'
                WHERE merchant_id=? AND order_id=?
                """, merchantId, order.orderId());
        jdbc.update("""
                UPDATE sales_order SET order_status='COMPLETED',payment_status='PAID',
                    fulfillment_status='SIGNED',paid_amount=payable_amount,completed_at=NOW(3)
                WHERE merchant_id=? AND id=?
                """, merchantId, order.orderId());
        jdbc.update("""
                INSERT INTO refund_restock(merchant_id,order_id,request_key,reason,created_by)
                VALUES(?,?,?,?,?)
                """, merchantId, order.orderId(), key("v454-restock"), "全额退款待回库复核", staff1);
        long restockId = jdbc.queryForObject(
                "SELECT id FROM refund_restock WHERE merchant_id=? AND order_id=?",
                Long.class, merchantId, order.orderId());

        // Preconditions isolate the restock as the only deactivation blocker:
        // empty stock, COMPLETED order, no pending operations/purchases.
        assertEquals(0, onHand(warehouseId));
        assertEquals(0, reserved(warehouseId));
        assertLedger(warehouseId);

        assertBusiness("WAREHOUSE_IN_USE", () -> warehouses.saveWarehouse(
                merchantId, warehouseId, staff1,
                new AdminWarehouseService.WarehouseCommand("V454-WH", "V454 主仓", null, 0, false, 0)));
        assertEquals(1, jdbc.queryForObject(
                "SELECT status FROM warehouse WHERE merchant_id=? AND id=?",
                Integer.class, merchantId, warehouseId));

        // Once the restock is rejected the same deactivation succeeds,
        // proving the pending restock was the blocker.
        assertEquals("REJECTED", restocks.review(
                merchantId, restockId, staff2, false, false, "实物未回仓，驳回恢复").status());
        assertEquals(0, warehouses.saveWarehouse(merchantId, warehouseId, staff1,
                new AdminWarehouseService.WarehouseCommand("V454-WH", "V454 主仓", null, 0, false, 0)).status());
    }

    // ---- 6. W07 transfer target disabled after submit ----

    @Test
    void transferApprovalFailsWhenTargetWarehouseDisabledAfterSubmit() {
        inbound(warehouseId, 10);
        var transfer = submit("TRANSFER", warehouseId, warehouse2Id, 4);
        // saveWarehouse would itself refuse to deactivate the target while
        // this transfer is pending, so flip the status directly to simulate
        // an externally/legacy-disabled warehouse.
        jdbc.update("UPDATE warehouse SET status=0 WHERE merchant_id=? AND id=?",
                merchantId, warehouse2Id);

        assertBusiness("WAREHOUSE_DISABLED",
                () -> warehouses.review(merchantId, transfer.id(), staff2, true, "通过"));
        assertEquals("PENDING", operationStatus(transfer.id()));
        assertEquals(10, onHand(warehouseId));
        assertEquals(0, reserved(warehouseId));
        assertEquals(0, onHand(warehouse2Id));
        assertEquals(0, jdbc.queryForObject("""
                SELECT COUNT(*) FROM inventory_txn WHERE merchant_id=?
                AND txn_type IN ('TRANSFER_OUT','TRANSFER_IN') AND reference_id=?
                """, Long.class, merchantId, transfer.id()));
        assertLedger(warehouseId);
        assertLedger(warehouse2Id);

        // The pending transfer is not poisoned: re-enable and it approves.
        jdbc.update("UPDATE warehouse SET status=1 WHERE merchant_id=? AND id=?",
                merchantId, warehouse2Id);
        assertEquals("APPROVED", approve(transfer).status());
        assertEquals(6, onHand(warehouseId));
        assertEquals(4, onHand(warehouse2Id));
        assertLedger(warehouseId);
        assertLedger(warehouse2Id);
    }

    // ---- 7. W07 transfer of exactly the available quantity ----

    @Test
    void transferOfExactlyAvailableQuantityKeepsReservationIntact() {
        inbound(warehouseId, 10);
        var order = createOrder(4);
        assertEquals(warehouseId, order.warehouseId());
        assertEquals(4, reserved(warehouseId));

        // Available = 10 - 4 = 6; transferring all of it must succeed and
        // leave the reservation untouched.
        var transfer = submit("TRANSFER", warehouseId, warehouse2Id, 6);
        assertEquals("APPROVED", approve(transfer).status());
        assertEquals(4, onHand(warehouseId));
        assertEquals(4, reserved(warehouseId));
        assertEquals(6, onHand(warehouse2Id));
        assertEquals(0, reserved(warehouse2Id));
        assertLedger(warehouseId);
        assertLedger(warehouse2Id);

        // One more unit would eat into the reservation and is refused.
        var excess = submit("TRANSFER", warehouseId, warehouse2Id, 1);
        assertBusiness("INVENTORY_INSUFFICIENT",
                () -> warehouses.review(merchantId, excess.id(), staff2, true, "通过"));
        assertEquals("PENDING", operationStatus(excess.id()));
        assertEquals(4, onHand(warehouseId));
        assertEquals(4, reserved(warehouseId));
        assertEquals(6, onHand(warehouse2Id));
        assertLedger(warehouseId);
        assertLedger(warehouse2Id);
    }

    // ---- 8. W10 purchase over-return + exactly-once return approval ----

    @Test
    void purchaseOverReturnRejectedAndReturnApprovalAppliesExactlyOnce() throws Exception {
        var purchase = createPurchase(warehouseId, 10);
        var receipt = submitMove(purchase, "RECEIVE", 5);
        assertEquals("APPROVED", purchases.reviewMove(
                merchantId, purchase.orderId(), receipt.id(), staff2, true, "验收通过").status());
        assertEquals(5, onHand(warehouseId));

        // Returning 6 against 5 received is refused (at submit, via the
        // capacity check) and stock does not move.
        assertBusiness("PURCHASE_CAPACITY", () -> submitMove(purchase, "RETURN", 6));
        assertEquals(5, onHand(warehouseId));
        assertEquals(0, reserved(warehouseId));
        assertLedger(warehouseId);

        // A legitimate return of 2, approved concurrently by the same
        // reviewer with the same note, applies exactly once.
        var returned = submitMove(purchase, "RETURN", 2);
        List<AdminPurchaseService.Movement> results = runTogether(
                () -> purchases.reviewMove(merchantId, purchase.orderId(), returned.id(),
                        staff2, true, "核实退货"),
                () -> purchases.reviewMove(merchantId, purchase.orderId(), returned.id(),
                        staff2, true, "核实退货"));
        assertTrue(results.stream().allMatch(m -> "APPROVED".equals(m.status())));
        assertEquals(3, onHand(warehouseId));
        assertEquals(2, jdbc.queryForObject("""
                SELECT returned_qty FROM purchase_item
                WHERE merchant_id=? AND order_id=? AND id=?
                """, Long.class, merchantId, purchase.orderId(), purchase.itemId()));
        assertEquals(1, flowCount("PURCHASE_RETURN", returned.id()));
        assertLedger(warehouseId);
    }

    // ---- 9. W10 mixed-movement ledger reconciliation ----

    @Test
    void mixedMovementsReconcileLedgerPerWarehouseAndSku() {
        inbound(warehouseId, 20);
        inbound(warehouse2Id, 5);
        assertEquals("APPROVED", approve(submit("TRANSFER", warehouseId, warehouse2Id, 5)).status());

        var purchase = createPurchase(warehouse2Id, 10);
        var receipt = submitMove(purchase, "RECEIVE", 7);
        assertEquals("APPROVED", purchases.reviewMove(
                merchantId, purchase.orderId(), receipt.id(), staff2, true, "验收通过").status());

        var kept = createOrder(6);
        assertEquals(warehouseId, kept.warehouseId());
        var cancelled = createOrder(2);
        assertEquals(warehouseId, cancelled.warehouseId());
        cancelOrder(cancelled);

        // Warehouse 1: 20 inbound - 5 transfer out, 6 reserved (2 released).
        assertEquals(15, onHand(warehouseId));
        assertEquals(6, reserved(warehouseId));
        // Warehouse 2: 5 inbound + 5 transfer in + 7 purchase receipt.
        assertEquals(17, onHand(warehouse2Id));
        assertEquals(0, reserved(warehouse2Id));

        assertEquals(1, flowCount("TRANSFER_OUT", jdbc.queryForObject("""
                SELECT id FROM inventory_operation WHERE merchant_id=?
                AND operation_type='TRANSFER' AND status='APPROVED'
                """, Long.class, merchantId)));
        assertEquals(2, jdbc.queryForObject("""
                SELECT COUNT(*) FROM inventory_txn WHERE merchant_id=?
                AND warehouse_id=? AND txn_type='RESERVE'
                """, Long.class, merchantId, warehouseId));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM inventory_txn WHERE merchant_id=?
                AND warehouse_id=? AND txn_type='RELEASE'
                """, Long.class, merchantId, warehouseId));
        assertAllLedgers();
    }

    // ---- 10. W09 priority tie-break and default-warehouse precedence ----

    @Test
    void allocationPriorityFallsBackToIdThenDefaultBeatsSortOrder() {
        inbound(warehouseId, 10);
        inbound(warehouse2Id, 10);
        assertTrue(warehouseId < warehouse2Id, "seed creation order defines the id tie-break");

        // Equal sort_order, neither default: the smaller warehouse id wins.
        warehouses.saveWarehouse(merchantId, warehouseId, staff1,
                new AdminWarehouseService.WarehouseCommand("V454-WH", "V454 主仓", null, 1, false, 5));
        warehouses.saveWarehouse(merchantId, warehouse2Id, staff1,
                new AdminWarehouseService.WarehouseCommand("V454-WH2", "V454 第二仓", null, 1, false, 5));
        var tieOrder = createOrder(2);
        assertEquals(warehouseId, tieOrder.warehouseId());
        assertEquals(warehouseId, jdbc.queryForObject("""
                SELECT warehouse_id FROM sales_order_item_reservation
                WHERE merchant_id=? AND order_id=?
                """, Long.class, merchantId, tieOrder.orderId()));
        assertEquals(2, reserved(warehouseId));
        assertEquals(0, reserved(warehouse2Id));

        // Default warehouse with a much larger sort_order still wins over
        // the smaller sort_order non-default warehouse; both can fulfil 3.
        warehouses.saveWarehouse(merchantId, warehouse2Id, staff1,
                new AdminWarehouseService.WarehouseCommand("V454-WH2", "V454 第二仓", null, 1, true, 99));
        assertEquals(warehouse2Id, warehouses.warehouses(merchantId).get(0).id());
        var defaultOrder = createOrder(3);
        assertEquals(warehouse2Id, defaultOrder.warehouseId());
        assertEquals(warehouse2Id, jdbc.queryForObject("""
                SELECT warehouse_id FROM sales_order_item_reservation
                WHERE merchant_id=? AND order_id=?
                """, Long.class, merchantId, defaultOrder.orderId()));
        assertEquals(2, reserved(warehouseId));
        assertEquals(3, reserved(warehouse2Id));
        assertLedger(warehouseId);
        assertLedger(warehouse2Id);
    }
}
