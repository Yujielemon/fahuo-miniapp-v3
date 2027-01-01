package com.jiejie.fahuo.app.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.service.AdminOrderService;
import com.jiejie.fahuo.app.service.ConsumerAddressService;
import com.jiejie.fahuo.app.service.ConsumerOrderService;
import com.jiejie.fahuo.app.service.ConsumerPaymentService;
import com.jiejie.fahuo.app.web.AdminOrderController;
import com.jiejie.fahuo.app.wechat.WechatPayGateway;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService;
import com.jiejie.fahuo.product.SchemeEPricingService;
import com.jiejie.fahuo.system.service.OperationLogService;
import com.wechat.pay.java.service.payments.model.Transaction;
import com.wechat.pay.java.service.payments.model.TransactionAmount;
import com.wechat.pay.java.service.payments.model.TransactionPayer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P0-3: fulfillment-task generation failure compensation
 * (scheduled sweep + admin manual regeneration entry).
 *
 * Runs against a scratch MySQL given by -Dp03.test.jdbc.url (user/password
 * default "test"/"test", overridable with -Dp03.test.jdbc.user/password).
 * Skipped when the property is absent, so CI without that database is
 * unaffected. Never point it at the live fahuo_v3_test database.
 *
 * The multi-warehouse checkout switch stays OFF in production; this test
 * enables it on its own ConsumerOrderService instance only, via reflection,
 * the same way V47LogisticsBusinessTest does.
 */
class P03FulfillmentTaskRepairTest {

    private JdbcTemplate freshDatabase() {
        String url = System.getProperty("p03.test.jdbc.url");
        Assumptions.assumeTrue(url != null && !url.isBlank(), "P0-3 scratch MySQL not configured");
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(url,
                System.getProperty("p03.test.jdbc.user", "test"),
                System.getProperty("p03.test.jdbc.password", "test")));
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration")
                .cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration")
                .load().migrate();
        return jdbc;
    }

    private record Fixture(JdbcTemplate jdbc, long merchantId, long actorId,
                           long warehouseId, long warehouse2Id,
                           long skuAId, long skuBId, long skuCId,
                           long cartId, long addressId, ConsumerPrincipal principal,
                           ConsumerOrderService orders, ConsumerPaymentService payments,
                           AdminOrderService adminOrders,
                           AtomicReference<Transaction> remote, AtomicInteger keySeq,
                           TransactionTemplate tx) {}

    private Fixture fixture() {
        JdbcTemplate jdbc = freshDatabase();
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('p03-test','P0-3测试商家')");
        Long merchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code='p03-test'", Long.class);
        jdbc.update("""
                INSERT INTO sys_staff
                (merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                VALUES(?,?,'test-only-hash',?,1,0,NOW(3))
                """, merchantId, "actor", "actor");
        Long actorId = jdbc.queryForObject(
                "SELECT id FROM sys_staff WHERE merchant_id=? AND username='actor'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)
                VALUES(?, 'KHP03001', 'p03-test-openid', 'P0-3测试客户', 1)
                """, merchantId);
        Long customerId = jdbc.queryForObject(
                "SELECT id FROM customer WHERE merchant_id=? AND wx_openid='p03-test-openid'",
                Long.class, merchantId);
        ConsumerPrincipal principal = new ConsumerPrincipal(customerId, merchantId, "P0-3测试客户");
        long skuAId = productSku(jdbc, merchantId, "P03-A", "P03-SKU-A");
        long skuBId = productSku(jdbc, merchantId, "P03-B", "P03-SKU-B");
        long skuCId = productSku(jdbc, merchantId, "P03-C", "P03-SKU-C");
        jdbc.update("INSERT INTO consumer_cart(merchant_id,customer_id) VALUES(?, ?)",
                merchantId, customerId);
        Long cartId = jdbc.queryForObject(
                "SELECT id FROM consumer_cart WHERE merchant_id=? AND customer_id=?",
                Long.class, merchantId, customerId);
        jdbc.update("""
                INSERT INTO warehouse
                    (merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order)
                VALUES(?, 'P03-WH', 'P0-3测试仓', 1, 1, 0)
                """, merchantId);
        Long warehouseId = jdbc.queryForObject(
                "SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='P03-WH'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO warehouse
                    (merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order)
                VALUES(?, 'P03-WH2', 'P0-3第二仓', 1, 0, 1)
                """, merchantId);
        Long warehouse2Id = jdbc.queryForObject(
                "SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='P03-WH2'",
                Long.class, merchantId);
        // SKU A only in warehouse 1, SKU B only in warehouse 2 (forces MULTI),
        // SKU C only in warehouse 1 (stays SINGLE).
        stock(jdbc, merchantId, warehouseId, skuAId, 10);
        stock(jdbc, merchantId, warehouse2Id, skuAId, 0);
        stock(jdbc, merchantId, warehouseId, skuBId, 0);
        stock(jdbc, merchantId, warehouse2Id, skuBId, 10);
        stock(jdbc, merchantId, warehouseId, skuCId, 10);
        stock(jdbc, merchantId, warehouse2Id, skuCId, 0);
        jdbc.update("""
                INSERT INTO merchant_shipping_config(merchant_id,flat_shipping_fee,status)
                VALUES(?, 0.00, 1)
                """, merchantId);

        TransactionTemplate tx = new TransactionTemplate(
                new DataSourceTransactionManager(jdbc.getDataSource()));
        ConsumerAddressService addressService = new ConsumerAddressService(jdbc, "p03-test");
        var address = tx.execute(status -> addressService.create(principal,
                new ConsumerAddressService.AddressCommand(
                        "李四", "13800138001", "浙江省", "杭州市", "西湖区",
                        "P0-3测试路1号", null, true)));
        ConsumerPriceQuoteService quotes = new ConsumerPriceQuoteService(
                jdbc, new SchemeEPricingService(jdbc), "p03-test");
        ConsumerOrderService orders = new ConsumerOrderService(
                jdbc, quotes, addressService, "p03-test");
        enableMultiWarehouseCheckout(orders);
        var remote = new AtomicReference<Transaction>();
        WechatPayGateway gateway = new WechatPayGateway() {
            @Override public boolean isEnabled() { return true; }
            @Override public String appId() { return "wx-p03-test"; }
            @Override public String merchantId() { return "1900000001"; }
            @Override public PaymentInvocation createPrepay(
                    String no, int fen, String openid, String description, String timeExpire) {
                throw new UnsupportedOperationException();
            }
            @Override public Transaction query(String no) { return remote.get(); }
            @Override public void close(String no) { throw new UnsupportedOperationException(); }
            @Override public Transaction parseNotification(
                    String serial, String nonce, String signature, String timestamp,
                    String signatureType, String rawBody) {
                throw new UnsupportedOperationException();
            }
        };
        ConsumerPaymentService payments = new ConsumerPaymentService(
                jdbc, gateway, orders, new ObjectMapper(),
                new DataSourceTransactionManager(jdbc.getDataSource()), "p03-test");
        AdminOrderService adminOrders = new AdminOrderService(jdbc,
                new DataSourceTransactionManager(jdbc.getDataSource()), orders,
                new OperationLogService(jdbc), payments);
        return new Fixture(jdbc, merchantId, actorId, warehouseId, warehouse2Id,
                skuAId, skuBId, skuCId, cartId, address.id(), principal,
                orders, payments, adminOrders, remote, new AtomicInteger(), tx);
    }

    private long productSku(JdbcTemplate jdbc, long merchantId, String styleCode, String skuCode) {
        jdbc.update("""
                INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price)
                VALUES(?, ?, 'P0-3测试商品', 1, 0, 50.00)
                """, merchantId, styleCode);
        Long productId = jdbc.queryForObject(
                "SELECT id FROM product WHERE merchant_id=? AND style_code=?",
                Long.class, merchantId, styleCode);
        jdbc.update("""
                INSERT INTO product_sku
                    (merchant_id,product_id,sku_code,color_name,size_name,status)
                VALUES(?, ?, ?, '黑色', 'M', 1)
                """, merchantId, productId, skuCode);
        return jdbc.queryForObject(
                "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code=?",
                Long.class, merchantId, skuCode);
    }

    private void stock(JdbcTemplate jdbc, long merchantId, long warehouseId, long skuId, int onHand) {
        jdbc.update("""
                INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty)
                VALUES(?, ?, ?, ?, 0)
                """, merchantId, warehouseId, skuId, onHand);
    }

    private static void enableMultiWarehouseCheckout(ConsumerOrderService orders) {
        try {
            var field = ConsumerOrderService.class.getDeclaredField("multiWarehouseCheckoutEnabled");
            field.setAccessible(true);
            field.setBoolean(orders, true);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private ConsumerOrderService.OrderView checkout(Fixture f, Map<Long, Integer> items) {
        f.jdbc().update("DELETE FROM consumer_cart_item WHERE merchant_id=? AND cart_id=?",
                f.merchantId(), f.cartId());
        items.forEach((skuId, quantity) -> f.jdbc().update("""
                INSERT INTO consumer_cart_item(merchant_id,cart_id,sku_id,quantity,is_selected)
                VALUES(?, ?, ?, ?, 1)
                """, f.merchantId(), f.cartId(), skuId, quantity));
        String key = "p03-order-key-" + f.keySeq().incrementAndGet();
        return f.tx().execute(status ->
                f.orders().createOrder(f.principal(), f.addressId(), key, ""));
    }

    private ConsumerOrderService.OrderView multiOrder(Fixture f) {
        var order = checkout(f, Map.of(f.skuAId(), 1, f.skuBId(), 1));
        assertEquals("MULTI", state(f, "SELECT fulfillment_mode FROM sales_order WHERE id=?",
                order.orderId()));
        return order;
    }

    private String insertAttempt(Fixture f, ConsumerOrderService.OrderView order) {
        String tradeNo = String.format(Locale.ROOT, "%032d", order.orderId());
        f.jdbc().update("""
                INSERT INTO payment_transaction
                    (merchant_id,order_id,customer_id,payment_channel,attempt_no,
                     out_trade_no,amount,currency,status)
                VALUES(?, ?, ?, 'WECHAT', 1, ?, ?, 'CNY', 'PREPAY')
                """, f.merchantId(), order.orderId(), f.principal().customerId(),
                tradeNo, order.payableAmount());
        return tradeNo;
    }

    private Transaction remoteTransaction(Fixture f, String tradeNo, BigDecimal amount,
                                          Transaction.TradeStateEnum tradeState) {
        TransactionAmount txnAmount = new TransactionAmount();
        txnAmount.setCurrency("CNY");
        txnAmount.setTotal(amount.movePointRight(2).intValueExact());
        TransactionPayer payer = new TransactionPayer();
        payer.setOpenid("p03-test-openid");
        Transaction transaction = new Transaction();
        transaction.setAppid("wx-p03-test");
        transaction.setMchid("1900000001");
        transaction.setOutTradeNo(tradeNo);
        transaction.setTransactionId(String.format(Locale.ROOT, "42%030d",
                Long.parseLong(tradeNo)));
        transaction.setTradeState(tradeState);
        transaction.setTradeType(Transaction.TradeTypeEnum.JSAPI);
        transaction.setAmount(txnAmount);
        transaction.setPayer(payer);
        transaction.setSuccessTime(OffsetDateTime.now(ZoneOffset.ofHours(8)).toString());
        return transaction;
    }

    private void pay(Fixture f, ConsumerOrderService.OrderView order) {
        String tradeNo = insertAttempt(f, order);
        Transaction paid = remoteTransaction(f, tradeNo, order.payableAmount(),
                Transaction.TradeStateEnum.SUCCESS);
        f.remote().set(paid);
        f.payments().handleVerifiedNotification(paid);
        assertEquals("PAID", state(f, "SELECT order_status FROM sales_order WHERE id=?",
                order.orderId()));
    }

    private void deleteTasks(Fixture f, long orderId) {
        f.jdbc().update("""
                DELETE e FROM order_fulfillment_event e
                JOIN order_fulfillment t ON t.merchant_id=e.merchant_id AND t.id=e.fulfillment_id
                WHERE e.merchant_id=? AND t.order_id=?
                """, f.merchantId(), orderId);
        f.jdbc().update("""
                DELETE i FROM order_fulfillment_item i
                JOIN order_fulfillment t ON t.merchant_id=i.merchant_id AND t.id=i.fulfillment_id
                WHERE i.merchant_id=? AND t.order_id=?
                """, f.merchantId(), orderId);
        f.jdbc().update("DELETE FROM order_fulfillment WHERE merchant_id=? AND order_id=?",
                f.merchantId(), orderId);
    }

    private long taskCount(Fixture f, long orderId) {
        return count(f, "SELECT COUNT(*) FROM order_fulfillment WHERE merchant_id=? AND order_id=?",
                orderId);
    }

    private long auditCount(Fixture f) {
        return count(f, """
                SELECT COUNT(*) FROM sys_operation_log
                WHERE merchant_id=? AND action='REGENERATE_FULFILLMENT_TASKS'
                """, -1);
    }

    private long count(Fixture f, String sql, long orderId) {
        Long value = orderId < 0
                ? f.jdbc().queryForObject(sql, Long.class, f.merchantId())
                : f.jdbc().queryForObject(sql, Long.class, f.merchantId(), orderId);
        return value == null ? 0 : value;
    }

    private String state(Fixture f, String sql, long orderId) {
        return f.jdbc().queryForObject(sql, String.class, orderId);
    }

    // ---- Item 1: tasks deleted, sweep rebuilds them ----

    @Test
    void sweepRebuildsDeletedTasks() {
        Fixture f = fixture();
        var order = multiOrder(f);
        pay(f, order);
        assertEquals(2, taskCount(f, order.orderId()));

        deleteTasks(f, order.orderId());
        assertEquals(0, taskCount(f, order.orderId()));

        assertEquals(1, f.payments().repairMissingFulfillmentTasks());
        assertEquals(2, taskCount(f, order.orderId()));
        assertEquals(List.of(f.warehouseId(), f.warehouse2Id()), f.jdbc().queryForList("""
                SELECT warehouse_id FROM order_fulfillment
                WHERE merchant_id=? AND order_id=? ORDER BY warehouse_id
                """, Long.class, f.merchantId(), order.orderId()));
        assertEquals(2, count(f, """
                SELECT COUNT(*) FROM order_fulfillment_item
                WHERE merchant_id=? AND order_id=?
                """, order.orderId()));
        // Idempotent: a second sweep finds no candidate.
        assertEquals(0, f.payments().repairMissingFulfillmentTasks());
        assertEquals(2, taskCount(f, order.orderId()));
    }

    // ---- Item 2: inconsistent tasks are never overwritten ----

    @Test
    void inconsistentTasksAreNotOverwritten() {
        Fixture f = fixture();
        var order = multiOrder(f);
        pay(f, order);
        // Simulate manual database damage: one of the two tasks is gone, so
        // the existing task set disagrees with the deducted allocation.
        Long taskId = f.jdbc().queryForObject("""
                SELECT id FROM order_fulfillment
                WHERE merchant_id=? AND order_id=? ORDER BY warehouse_id LIMIT 1
                """, Long.class, f.merchantId(), order.orderId());
        f.jdbc().update("DELETE FROM order_fulfillment_event WHERE merchant_id=? AND fulfillment_id=?",
                f.merchantId(), taskId);
        f.jdbc().update("DELETE FROM order_fulfillment_item WHERE merchant_id=? AND fulfillment_id=?",
                f.merchantId(), taskId);
        f.jdbc().update("DELETE FROM order_fulfillment WHERE merchant_id=? AND id=?",
                f.merchantId(), taskId);
        assertEquals(1, taskCount(f, order.orderId()));

        assertEquals(0, f.payments().repairMissingFulfillmentTasks());
        assertEquals(1, taskCount(f, order.orderId()));
        assertEquals("PAID", state(f, "SELECT order_status FROM sales_order WHERE id=?",
                order.orderId()));

        BusinessException blocked = assertThrows(BusinessException.class, () ->
                f.adminOrders().regenerateFulfillmentTasks(f.merchantId(), order.orderNo(), f.actorId()));
        assertEquals("FULFILLMENT_TASK_REPAIR_FAILED", blocked.getCode());
        assertEquals(1, taskCount(f, order.orderId()));
        assertEquals(1, auditCount(f), "manual failure must be audited");
    }

    // ---- Item 3: SINGLE / REVIEW / shipped orders are never selected ----

    @Test
    void ineligibleOrdersAreNotSelected() {
        Fixture f = fixture();
        var single = checkout(f, Map.of(f.skuCId(), 1));
        assertEquals("SINGLE", state(f, "SELECT fulfillment_mode FROM sales_order WHERE id=?",
                single.orderId()));
        pay(f, single);

        var review = multiOrder(f);
        pay(f, review);
        deleteTasks(f, review.orderId());
        f.jdbc().update("""
                UPDATE sales_order SET order_status='PAYMENT_REVIEW',
                    payment_review_reason='p03-test'
                WHERE merchant_id=? AND id=?
                """, f.merchantId(), review.orderId());

        var shipped = multiOrder(f);
        pay(f, shipped);
        deleteTasks(f, shipped.orderId());
        f.jdbc().update("""
                UPDATE sales_order SET fulfillment_status='SHIPPED'
                WHERE merchant_id=? AND id=?
                """, f.merchantId(), shipped.orderId());

        assertEquals(0, f.payments().repairMissingFulfillmentTasks());
        assertEquals(0, taskCount(f, review.orderId()));
        assertEquals(0, taskCount(f, shipped.orderId()));
    }

    // ---- Item 4: concurrent sweeps have a single winner ----

    @Test
    void concurrentSweepHasSingleWinner() throws Exception {
        Fixture f = fixture();
        var order = multiOrder(f);
        pay(f, order);
        deleteTasks(f, order.orderId());

        var executor = Executors.newFixedThreadPool(2);
        try {
            var start = new CountDownLatch(1);
            var first = executor.submit(() -> {
                start.await();
                return f.payments().repairMissingFulfillmentTasks();
            });
            var second = executor.submit(() -> {
                start.await();
                return f.payments().repairMissingFulfillmentTasks();
            });
            start.countDown();
            int repaired = first.get(60, TimeUnit.SECONDS) + second.get(60, TimeUnit.SECONDS);
            assertEquals(1, repaired, "exactly one sweep may repair the order");
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
        assertEquals(2, taskCount(f, order.orderId()));
        assertEquals(2, count(f, """
                SELECT COUNT(DISTINCT warehouse_id) FROM order_fulfillment
                WHERE merchant_id=? AND order_id=?
                """, order.orderId()));
    }

    // ---- Item 5: manual entry branches ----

    @Test
    void manualEntryBranches() throws Exception {
        Fixture f = fixture();

        // Scenario 1: paid MULTI order, tasks missing -> direct regeneration.
        var paid = multiOrder(f);
        pay(f, paid);
        deleteTasks(f, paid.orderId());
        var repaired = f.adminOrders().regenerateFulfillmentTasks(
                f.merchantId(), paid.orderNo(), f.actorId());
        assertEquals("PAID_REPAIR", repaired.scenario());
        assertEquals(2, repaired.taskCount());
        assertEquals(2, taskCount(f, paid.orderId()));

        // Scenario 2: pending order, WeChat says SUCCESS -> settle + tasks.
        var pending = multiOrder(f);
        String pendingTradeNo = insertAttempt(f, pending);
        f.remote().set(remoteTransaction(f, pendingTradeNo, pending.payableAmount(),
                Transaction.TradeStateEnum.SUCCESS));
        var settled = f.adminOrders().regenerateFulfillmentTasks(
                f.merchantId(), pending.orderNo(), f.actorId());
        assertEquals("PENDING_SETTLE", settled.scenario());
        assertEquals("PAID", settled.orderStatus());
        assertEquals(2, settled.taskCount());
        assertEquals(2, taskCount(f, pending.orderId()));

        // Scenario 2 with a non-SUCCESS remote state -> 409, order untouched.
        var unpaid = multiOrder(f);
        String unpaidTradeNo = insertAttempt(f, unpaid);
        f.remote().set(remoteTransaction(f, unpaidTradeNo, unpaid.payableAmount(),
                Transaction.TradeStateEnum.NOTPAY));
        BusinessException notPaid = assertThrows(BusinessException.class, () ->
                f.adminOrders().regenerateFulfillmentTasks(
                        f.merchantId(), unpaid.orderNo(), f.actorId()));
        assertEquals("FULFILLMENT_TASK_REPAIR_NOT_APPLICABLE", notPaid.getCode());
        assertEquals("PENDING_PAYMENT", state(f,
                "SELECT order_status FROM sales_order WHERE id=?", unpaid.orderId()));

        // Other states (paid SINGLE order) -> 409 not applicable.
        var single = checkout(f, Map.of(f.skuCId(), 1));
        pay(f, single);
        BusinessException notApplicable = assertThrows(BusinessException.class, () ->
                f.adminOrders().regenerateFulfillmentTasks(
                        f.merchantId(), single.orderNo(), f.actorId()));
        assertEquals("FULFILLMENT_TASK_REPAIR_NOT_APPLICABLE", notApplicable.getCode());

        // Every manual call above (2 successes + 2 failures) is audited.
        assertEquals(4, auditCount(f));

        // Permission gate lives on the controller annotation; without the
        // authority Spring Security answers 403 before the service runs.
        var method = AdminOrderController.class.getMethod(
                "regenerateFulfillmentTasks",
                com.jiejie.fahuo.auth.model.StaffPrincipal.class, String.class);
        PreAuthorize preAuthorize = method.getAnnotation(PreAuthorize.class);
        assertNotNull(preAuthorize);
        assertTrue(preAuthorize.value().contains("ORDER_READ"));
        assertTrue(preAuthorize.value().contains("ORDER_FULFILLMENT_REPAIR"));
    }

    // ---- Item 6: healthy order, sweep writes nothing ----

    @Test
    void normalOrderSweepWritesNothing() {
        Fixture f = fixture();
        var order = multiOrder(f);
        pay(f, order);
        List<Long> taskIdsBefore = f.jdbc().queryForList("""
                SELECT id FROM order_fulfillment
                WHERE merchant_id=? AND order_id=? ORDER BY id
                """, Long.class, f.merchantId(), order.orderId());
        long eventsBefore = count(f, """
                SELECT COUNT(*) FROM order_fulfillment_event
                WHERE merchant_id=? AND order_id=?
                """, order.orderId());

        assertEquals(0, f.payments().repairMissingFulfillmentTasks());

        assertEquals(taskIdsBefore, f.jdbc().queryForList("""
                SELECT id FROM order_fulfillment
                WHERE merchant_id=? AND order_id=? ORDER BY id
                """, Long.class, f.merchantId(), order.orderId()));
        assertEquals(eventsBefore, count(f, """
                SELECT COUNT(*) FROM order_fulfillment_event
                WHERE merchant_id=? AND order_id=?
                """, order.orderId()));
    }

    // ---- Item 7: migration count tracks Stage0 (59 after V59 consumer order list index) ----

    @Test
    void flywayMigrationCountTracksStage0() {
        Fixture f = fixture();
        Long applied = f.jdbc().queryForObject("""
                SELECT COUNT(*) FROM flyway_schema_history
                WHERE success=1 AND version IS NOT NULL
                """, Long.class);
        assertEquals(59L, applied);
    }
}
