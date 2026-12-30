package com.jiejie.fahuo.app.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.service.AdminAftersaleService;
import com.jiejie.fahuo.app.service.AdminFulfillmentService;
import com.jiejie.fahuo.app.service.AdminOrderService;
import com.jiejie.fahuo.app.service.AdminRefundRestockService;
import com.jiejie.fahuo.app.service.AdminRefundService;
import com.jiejie.fahuo.app.service.AdminShippingService;
import com.jiejie.fahuo.app.service.AdminWarehouseService;
import com.jiejie.fahuo.app.service.ConsumerAddressService;
import com.jiejie.fahuo.app.service.ConsumerOrderService;
import com.jiejie.fahuo.app.service.ConsumerPaymentService;
import com.jiejie.fahuo.app.wechat.WechatPayGateway;
import com.jiejie.fahuo.app.wechat.WechatRefundGateway;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService;
import com.jiejie.fahuo.product.SchemeEPricingService;
import com.jiejie.fahuo.system.service.OperationLogService;
import com.wechat.pay.java.service.payments.model.Transaction;
import com.wechat.pay.java.service.payments.model.TransactionAmount;
import com.wechat.pay.java.service.payments.model.TransactionPayer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P1 B2: after a whole-order refund/cancel, no new shippable fulfillment
 * task may be generated (manual regenerate or scheduled sweep), existing
 * unshipped tasks are cancelled once the money is confirmed, picking stays
 * guard-blocked while a refund is in flight, and the manual restock path
 * works after a consumer cancel (tasks already CANCELLED). A share
 * price-difference refund must not block fulfilment; a share AFTERSALE
 * refund must. Provider boundaries are faked.
 */
@Testcontainers(disabledWithoutDocker = true)
class P1B2RefundFulfillmentGuardTest {
    private static final String MERCHANT_CODE = "p1b2-it";

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_p1b2_it")
            .withUsername("test")
            .withPassword("test")
            .withEnv("MYSQL_ROOT_HOST", "%");

    private JdbcTemplate jdbc;
    private DataSourceTransactionManager tm;
    private ConsumerOrderService orders;
    private ConsumerPaymentService payments;
    private AdminAftersaleService aftersale;
    private AdminRefundService refunds;
    private AdminRefundRestockService restocks;
    private AdminOrderService adminOrders;
    private AdminFulfillmentService fulfillment;
    private AdminShippingService shipping;
    private FakePayGateway payGateway;
    private FakeRefundGateway refundGateway;
    private ConsumerPrincipal principal;
    private long merchantId;
    private long otherMerchantId;
    private long staff1;
    private long staff2;
    private long customerId;
    private long warehouseId;
    private long warehouse2Id;
    private long skuAId;
    private long skuBId;
    private long skuCId;
    private long cartId;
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
        seed();
        refundGateway = new FakeRefundGateway();
        AdminWarehouseService warehouses = new AdminWarehouseService(jdbc, tm, logs);
        aftersale = new AdminAftersaleService(jdbc, tm, logs, warehouses);
        refunds = new AdminRefundService(jdbc, refundGateway, tm, logs);
        restocks = new AdminRefundRestockService(jdbc, tm, warehouses, logs);
        payGateway = new FakePayGateway();
        payments = new ConsumerPaymentService(jdbc, payGateway, orders,
                new ObjectMapper(), tm, MERCHANT_CODE, aftersale, refunds);
        adminOrders = new AdminOrderService(jdbc, tm, orders, logs, payments);
        fulfillment = new AdminFulfillmentService(jdbc, tm, adminOrders, logs);
        shipping = new AdminShippingService(jdbc, tm, adminOrders);
    }

    private void seed() {
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name,status) VALUES(?, 'P1B2 测试商家',1)",
                MERCHANT_CODE);
        merchantId = jdbc.queryForObject("SELECT id FROM sys_merchant WHERE merchant_code=?",
                Long.class, MERCHANT_CODE);
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name,status) VALUES('p1b2-other','P1B2 其他商家',1)");
        otherMerchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code='p1b2-other'", Long.class);
        for (String name : List.of("p1b2-admin-1", "p1b2-admin-2")) {
            jdbc.update("""
                    INSERT INTO sys_staff(merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                    VALUES(?,?,'test-only-hash',?,1,0,NOW(3))
                    """, merchantId, name, name);
        }
        staff1 = jdbc.queryForObject("SELECT id FROM sys_staff WHERE merchant_id=? AND username='p1b2-admin-1'",
                Long.class, merchantId);
        staff2 = jdbc.queryForObject("SELECT id FROM sys_staff WHERE merchant_id=? AND username='p1b2-admin-2'",
                Long.class, merchantId);
        jdbc.update("INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status) VALUES(?,'P1B2-CUSTOMER','p1b2-openid','P1B2 测试客户',1)",
                merchantId);
        customerId = jdbc.queryForObject("SELECT id FROM customer WHERE merchant_id=? AND wx_openid='p1b2-openid'",
                Long.class, merchantId);
        principal = new ConsumerPrincipal(customerId, merchantId, "P1B2 测试客户");
        skuAId = productSku("P1B2-A", "P1B2-SKU-A");
        skuBId = productSku("P1B2-B", "P1B2-SKU-B");
        skuCId = productSku("P1B2-C", "P1B2-SKU-C");
        jdbc.update("INSERT INTO warehouse(merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order) VALUES(?,'P1B2-WH','P1B2 主仓',1,1,0),(?,'P1B2-WH2','P1B2 第二仓',1,0,1)",
                merchantId, merchantId);
        warehouseId = jdbc.queryForObject("SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='P1B2-WH'",
                Long.class, merchantId);
        warehouse2Id = jdbc.queryForObject("SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='P1B2-WH2'",
                Long.class, merchantId);
        // A only in warehouse 1, B only in warehouse 2 (forces MULTI), C only in 1 (SINGLE).
        stock(warehouseId, skuAId, 10); stock(warehouse2Id, skuAId, 0);
        stock(warehouseId, skuBId, 0); stock(warehouse2Id, skuBId, 10);
        stock(warehouseId, skuCId, 10); stock(warehouse2Id, skuCId, 0);
        jdbc.update("INSERT INTO merchant_shipping_config(merchant_id,flat_shipping_fee,status) VALUES(?,0.00,1)",
                merchantId);
        jdbc.update("INSERT INTO consumer_cart(merchant_id,customer_id) VALUES(?,?)", merchantId, customerId);
        cartId = jdbc.queryForObject("SELECT id FROM consumer_cart WHERE merchant_id=? AND customer_id=?",
                Long.class, merchantId, customerId);
        ConsumerAddressService addresses = new ConsumerAddressService(jdbc, MERCHANT_CODE);
        ConsumerPriceQuoteService quotes = new ConsumerPriceQuoteService(
                jdbc, new SchemeEPricingService(jdbc), MERCHANT_CODE);
        orders = new ConsumerOrderService(jdbc, quotes, addresses, MERCHANT_CODE);
        try {
            var field = ConsumerOrderService.class.getDeclaredField("multiWarehouseCheckoutEnabled");
            field.setAccessible(true);
            field.setBoolean(orders, true);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
        TransactionTemplate tx = new TransactionTemplate(tm);
        var address = tx.execute(s -> addresses.create(principal,
                new ConsumerAddressService.AddressCommand("张三", "13800138000", "浙江省", "杭州市",
                        "余杭区", "文一西路100号", null, true)));
        addressId = address.id();
    }

    private long productSku(String styleCode, String skuCode) {
        jdbc.update("INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price) VALUES(?,?,'P1B2 测试商品',1,0,50.00)",
                merchantId, styleCode);
        long productId = jdbc.queryForObject("SELECT id FROM product WHERE merchant_id=? AND style_code=?",
                Long.class, merchantId, styleCode);
        jdbc.update("INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status) VALUES(?,?,?,'黑色','M',1)",
                merchantId, productId, skuCode);
        return jdbc.queryForObject("SELECT id FROM product_sku WHERE merchant_id=? AND sku_code=?",
                Long.class, merchantId, skuCode);
    }

    private void stock(long warehouse, long sku, int onHand) {
        jdbc.update("INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty) VALUES(?,?,?,?,0)",
                merchantId, warehouse, sku, onHand);
    }

    private ConsumerOrderService.OrderView checkout(Map<Long, Integer> items) {
        jdbc.update("DELETE FROM consumer_cart_item WHERE merchant_id=? AND cart_id=?", merchantId, cartId);
        items.forEach((skuId, quantity) -> jdbc.update("""
                INSERT INTO consumer_cart_item(merchant_id,cart_id,sku_id,quantity,is_selected)
                VALUES(?,?,?, ?,1)
                """, merchantId, cartId, skuId, quantity));
        String key = "p1b2-order-key-" + sequence.incrementAndGet();
        return new TransactionTemplate(tm).execute(s ->
                orders.createOrder(principal, addressId, key, ""));
    }

    private ConsumerOrderService.OrderView multiOrder() {
        var order = checkout(Map.of(skuAId, 1, skuBId, 1));
        assertEquals("MULTI", state("SELECT fulfillment_mode FROM sales_order WHERE id=?", order.orderId()));
        return order;
    }

    private ConsumerOrderService.OrderView singleOrder() {
        var order = checkout(Map.of(skuCId, 1));
        assertEquals("SINGLE", state("SELECT fulfillment_mode FROM sales_order WHERE id=?", order.orderId()));
        return order;
    }

    /** Settles payment; returns the out_trade_no (32 chars, direct-refund shaped). */
    private String pay(ConsumerOrderService.OrderView order) {
        int n = sequence.incrementAndGet();
        String tradeNo = String.format("P1B2%028d", n);
        jdbc.update("""
                INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,attempt_no,out_trade_no,amount,currency,status)
                VALUES(?,?,?,'WECHAT',1,?,?,'CNY','PREPAY')
                """, merchantId, order.orderId(), customerId, tradeNo, order.payableAmount());
        Transaction settled = new Transaction();
        settled.setAppid("wx-p1b2-it");
        settled.setMchid("1900000001");
        settled.setOutTradeNo(tradeNo);
        settled.setTransactionId(String.format("42000000000000000000000000000%03d", n));
        settled.setTradeState(Transaction.TradeStateEnum.SUCCESS);
        settled.setTradeType(Transaction.TradeTypeEnum.JSAPI);
        TransactionAmount amount = new TransactionAmount();
        amount.setCurrency("CNY");
        amount.setTotal(order.payableAmount().movePointRight(2).intValueExact());
        settled.setAmount(amount);
        TransactionPayer payer = new TransactionPayer();
        payer.setOpenid("p1b2-openid");
        settled.setPayer(payer);
        settled.setSuccessTime(OffsetDateTime.now(ZoneOffset.ofHours(8)).toString());
        payments.handleVerifiedNotification(settled);
        assertEquals("PAID", state("SELECT order_status FROM sales_order WHERE id=?", order.orderId()));
        refundGateway.tradeNo = tradeNo;
        refundGateway.transactionId = settled.getTransactionId();
        return tradeNo;
    }

    private void deleteTasks(long orderId) {
        jdbc.update("""
                DELETE e FROM order_fulfillment_event e
                JOIN order_fulfillment t ON t.merchant_id=e.merchant_id AND t.id=e.fulfillment_id
                WHERE e.merchant_id=? AND t.order_id=?
                """, merchantId, orderId);
        jdbc.update("""
                DELETE i FROM order_fulfillment_item i
                JOIN order_fulfillment t ON t.merchant_id=i.merchant_id AND t.id=i.fulfillment_id
                WHERE i.merchant_id=? AND t.order_id=?
                """, merchantId, orderId);
        jdbc.update("DELETE FROM order_fulfillment WHERE merchant_id=? AND order_id=?", merchantId, orderId);
    }

    private long count(String sql, long orderId) {
        Long value = jdbc.queryForObject(sql, Long.class, merchantId, orderId);
        return value == null ? 0 : value;
    }

    private String state(String sql, long orderId) {
        return jdbc.queryForObject(sql, String.class, orderId);
    }

    private long taskCount(long orderId) {
        return count("SELECT COUNT(*) FROM order_fulfillment WHERE merchant_id=? AND order_id=?", orderId);
    }

    private long liveTaskCount(long orderId) {
        return count("SELECT COUNT(*) FROM order_fulfillment WHERE merchant_id=? AND order_id=? AND status<>'CANCELLED'",
                orderId);
    }

    private long onHand(long warehouse, long sku) {
        return jdbc.queryForObject(
                "SELECT on_hand_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                Long.class, merchantId, warehouse, sku);
    }

    // ---- 1: consumer cancel with tasks missing -> nothing regenerates ----

    @Test
    void consumerCancelWithMissingTasksCannotRegenerate() {
        var order = multiOrder();
        pay(order);
        assertEquals(2, taskCount(order.orderId()));
        deleteTasks(order.orderId());

        refundGateway.createStatus = "SUCCESS";
        var cancelled = payments.cancelOrder(principal, order.orderNo());
        assertEquals("SUCCESS", cancelled.status());
        assertEquals(0, taskCount(order.orderId()));

        BusinessException blocked = assertThrows(BusinessException.class, () ->
                adminOrders.regenerateFulfillmentTasks(merchantId, order.orderNo(), staff1));
        assertEquals("FULFILLMENT_TASK_REPAIR_REFUNDED", blocked.getCode());
        assertEquals(0, taskCount(order.orderId()));

        assertEquals(0, payments.repairMissingFulfillmentTasks());
        assertEquals(0, taskCount(order.orderId()));
        // Stock stays deducted until manual restock; no double restock here.
        assertEquals(9, onHand(warehouseId, skuAId));
        assertEquals(9, onHand(warehouse2Id, skuBId));
    }

    // ---- 2: consumer cancel with tasks present -> cancelled, regenerate
    //         conflicts (not a success count), manual restock then works ----

    @Test
    void consumerCancelCancelsTasksAndManualRestockRestoresOnce() {
        var order = multiOrder();
        pay(order);
        refundGateway.createStatus = "SUCCESS";
        assertEquals("SUCCESS", payments.cancelOrder(principal, order.orderNo()).status());
        assertEquals(2, taskCount(order.orderId()));
        assertEquals(0, liveTaskCount(order.orderId()));

        BusinessException blocked = assertThrows(BusinessException.class, () ->
                adminOrders.regenerateFulfillmentTasks(merchantId, order.orderNo(), staff1));
        assertEquals("FULFILLMENT_TASK_REPAIR_REFUNDED", blocked.getCode());
        assertEquals(0, payments.repairMissingFulfillmentTasks());
        assertEquals(0, liveTaskCount(order.orderId()));

        // Picking a cancelled task is refused.
        long taskId = jdbc.queryForObject(
                "SELECT id FROM order_fulfillment WHERE merchant_id=? AND order_id=? ORDER BY id LIMIT 1",
                Long.class, merchantId, order.orderId());
        assertThrows(BusinessException.class, () ->
                fulfillment.startPicking(merchantId, taskId, staff1));

        // Manual restock: submit + independent review restores both warehouses once.
        var restock = restocks.submit(merchantId, staff1, new AdminRefundRestockService.Command(
                order.orderNo(), "p1b2-restock-key-0001", "消费者取消退款成功，实物未出库", true));
        var approved = restocks.review(merchantId, restock.id(), staff2, true, true, "实物核实可售");
        assertEquals("APPROVED", approved.status());
        assertEquals(10, onHand(warehouseId, skuAId));
        assertEquals(10, onHand(warehouse2Id, skuBId));
        assertEquals("REFUNDED", state("SELECT order_status FROM sales_order WHERE id=?", order.orderId()));

        // No second restock, no task resurrection afterwards.
        assertThrows(BusinessException.class, () -> restocks.submit(merchantId, staff1,
                new AdminRefundRestockService.Command(
                        order.orderNo(), "p1b2-restock-key-0002", "重复回库", true)));
        assertEquals(10, onHand(warehouseId, skuAId));
        assertEquals(0, liveTaskCount(order.orderId()));
    }

    // ---- 3: direct full refund SUCCESS cancels unshipped MULTI tasks ----

    @Test
    void directFullRefundSuccessCancelsMultiTasks() {
        var order = multiOrder();
        String tradeNo = pay(order);
        assertEquals(2, liveTaskCount(order.orderId()));
        long taskId = jdbc.queryForObject(
                "SELECT id FROM order_fulfillment WHERE merchant_id=? AND order_id=? ORDER BY id LIMIT 1",
                Long.class, merchantId, order.orderId());
        // TaskRow exposes the refund block so the admin UI can hide actions.
        assertFalse(fulfillment.list(merchantId, "WAITING", order.orderNo(), null, 1, 10)
                .items().get(0).fulfillmentBlocked());

        refundGateway.createStatus = "SUCCESS";
        var refund = refunds.create(merchantId, staff1, tradeNo, order.payableAmount(),
                "整单退款", "p1b2-direct-refund-0001");
        assertEquals("SUCCESS", refund.status());
        assertEquals(0, liveTaskCount(order.orderId()));
        assertTrue(fulfillment.list(merchantId, "ALL", order.orderNo(), null, 1, 10)
                .items().stream().allMatch(t -> t.fulfillmentBlocked()));
        assertThrows(BusinessException.class, () ->
                fulfillment.startPicking(merchantId, taskId, staff1));
        BusinessException blocked = assertThrows(BusinessException.class, () ->
                adminOrders.regenerateFulfillmentTasks(merchantId, order.orderNo(), staff1));
        assertEquals("FULFILLMENT_TASK_REPAIR_REFUNDED", blocked.getCode());
        assertEquals(0, payments.repairMissingFulfillmentTasks());
        assertEquals(0, liveTaskCount(order.orderId()));
    }

    // ---- 4: direct full refund SUCCESS cancels SINGLE shipping task ----

    @Test
    void directFullRefundSuccessCancelsSingleShippingTask() {
        var order = singleOrder();
        String tradeNo = pay(order);
        var created = shipping.create(merchantId, order.orderNo(), staff1);
        assertEquals("PICKING", created.taskStatus());
        assertFalse(created.hasRefund());

        refundGateway.createStatus = "SUCCESS";
        assertEquals("SUCCESS", refunds.create(merchantId, staff1, tradeNo, order.payableAmount(),
                "整单退款", "p1b2-direct-refund-0002").status());
        assertEquals("CANCELLED", jdbc.queryForObject(
                "SELECT status FROM shipping_task WHERE merchant_id=? AND order_id=?",
                String.class, merchantId, order.orderId()));
        // Reopening the cancelled task is guard-blocked, and the row flags the refund.
        assertThrows(BusinessException.class, () ->
                shipping.create(merchantId, order.orderNo(), staff1));
        assertTrue(shipping.detail(merchantId, order.orderNo()).order().hasRefund());
        assertNotNull(shipping.detail(merchantId, order.orderNo()).fulfillmentBlockReason());
    }

    // ---- 5: aftersale REFUND_ONLY approval cancels MULTI tasks ----

    @Test
    void aftersaleRefundOnlyApprovalCancelsMultiTasks() {
        var order = multiOrder();
        pay(order);
        var view = aftersale.submit(principal, order.orderNo(), "不要了");
        assertEquals("REFUND_ONLY", view.type());
        aftersale.review(merchantId, view.id(), staff1, true, "同意退款", null);
        // While the case is active, picking is already guard-blocked.
        long taskId = jdbc.queryForObject(
                "SELECT id FROM order_fulfillment WHERE merchant_id=? AND order_id=? ORDER BY id LIMIT 1",
                Long.class, merchantId, order.orderId());
        assertThrows(BusinessException.class, () ->
                fulfillment.startPicking(merchantId, taskId, staff1));

        var approved = aftersale.approve(merchantId, view.id(), staff2, "资金审批通过");
        assertNotNull(approved.refundNo());
        assertEquals(0, liveTaskCount(order.orderId()));

        refundGateway.createStatus = "SUCCESS";
        assertEquals("SUCCESS", refunds.executeApproved(merchantId, view.id()).status());
        BusinessException blocked = assertThrows(BusinessException.class, () ->
                adminOrders.regenerateFulfillmentTasks(merchantId, order.orderNo(), staff1));
        assertEquals("FULFILLMENT_TASK_REPAIR_REFUNDED", blocked.getCode());
        assertEquals(0, liveTaskCount(order.orderId()));

        // Manual restock still works after approval-time cancellation.
        var restock = restocks.submit(merchantId, staff1, new AdminRefundRestockService.Command(
                order.orderNo(), "p1b2-restock-key-0003", "售后整单退款成功", true));
        assertEquals("APPROVED",
                restocks.review(merchantId, restock.id(), staff2, true, true, "实物核实可售").status());
        assertEquals(10, onHand(warehouseId, skuAId));
        assertEquals(10, onHand(warehouse2Id, skuBId));
    }

    // ---- 6: refund PROCESSING blocks generation and picking ----

    @Test
    void refundProcessingBlocksGenerationAndPicking() {
        var order = multiOrder();
        String tradeNo = pay(order);
        deleteTasks(order.orderId());
        refundGateway.createStatus = "PROCESSING";
        assertEquals("PROCESSING", refunds.create(merchantId, staff1, tradeNo, order.payableAmount(),
                "整单退款", "p1b2-direct-refund-0003").status());

        BusinessException blocked = assertThrows(BusinessException.class, () ->
                adminOrders.regenerateFulfillmentTasks(merchantId, order.orderNo(), staff1));
        assertEquals("FULFILLMENT_TASK_REPAIR_REFUNDED", blocked.getCode());
        assertEquals(0, payments.repairMissingFulfillmentTasks());
        assertEquals(0, taskCount(order.orderId()));
    }

    // ---- 7: partial direct refund does not cancel tasks; guard still blocks
    //         picking (no item linkage, documented pending rule) ----

    @Test
    void partialDirectRefundKeepsTasksButGuardBlocksPicking() {
        var order = multiOrder();
        String tradeNo = pay(order);
        refundGateway.createStatus = "SUCCESS";
        assertEquals("SUCCESS", refunds.create(merchantId, staff1, tradeNo, new BigDecimal("10.00"),
                "部分退款", "p1b2-direct-refund-0004").status());
        assertEquals(2, liveTaskCount(order.orderId()));
        long taskId = jdbc.queryForObject(
                "SELECT id FROM order_fulfillment WHERE merchant_id=? AND order_id=? ORDER BY id LIMIT 1",
                Long.class, merchantId, order.orderId());
        BusinessException blocked = assertThrows(BusinessException.class, () ->
                fulfillment.startPicking(merchantId, taskId, staff1));
        assertEquals("ORDER_FULFILLMENT_BLOCKED", blocked.getCode());
        assertTrue(fulfillment.list(merchantId, "WAITING", order.orderNo(), null, 1, 10)
                .items().stream().allMatch(t -> t.fulfillmentBlocked()));
    }

    // ---- 8: share PRICE_DIFF does not block; share AFTERSALE does ----

    @Test
    void sharePriceDiffDoesNotBlockButAftersaleDoes() {
        var order = multiOrder();
        pay(order);
        deleteTasks(order.orderId());
        insertShareRefund(order, "PRICE_DIFF", "SUCCESS", new BigDecimal("5.00"));

        var repaired = adminOrders.regenerateFulfillmentTasks(merchantId, order.orderNo(), staff1);
        assertEquals(2, repaired.taskCount());
        assertEquals(2, liveTaskCount(order.orderId()));
        assertFalse(fulfillment.list(merchantId, "WAITING", order.orderNo(), null, 1, 10)
                .items().get(0).fulfillmentBlocked());

        insertShareRefund(order, "AFTERSALE", "PROCESSING", new BigDecimal("95.00"));
        assertTrue(fulfillment.list(merchantId, "WAITING", order.orderNo(), null, 1, 10)
                .items().stream().allMatch(t -> t.fulfillmentBlocked()));
        long taskId = jdbc.queryForObject(
                "SELECT id FROM order_fulfillment WHERE merchant_id=? AND order_id=? ORDER BY id LIMIT 1",
                Long.class, merchantId, order.orderId());
        // MULTI guard: share aftersale money no longer covers the payable.
        assertThrows(BusinessException.class, () ->
                fulfillment.startPicking(merchantId, taskId, staff1));
        BusinessException blocked = assertThrows(BusinessException.class, () ->
                adminOrders.regenerateFulfillmentTasks(merchantId, order.orderNo(), staff1));
        assertEquals("FULFILLMENT_TASK_REPAIR_REFUNDED", blocked.getCode());
    }

    // ---- 9: SINGLE share price-diff only: detail block reason is null and
    //         hasRefund stays false; share AFTERSALE flips both ----

    @Test
    void singleSharePriceDiffDetailNotBlocked() {
        var order = singleOrder();
        pay(order);
        // Convert to share-funded shape: remove the normal payment attempt,
        // link a PAID share order whose prepayments net of the price-diff
        // refund exactly cover the payable (fixture payable is 50, so
        // 55 prepaid - 5 price-diff = 50).
        assertEquals(0, new BigDecimal("50.00").compareTo(order.payableAmount()));
        jdbc.update("DELETE FROM payment_transaction WHERE merchant_id=? AND order_id=?",
                merchantId, order.orderId());
        insertShareRefund(order, "PRICE_DIFF", "SUCCESS", new BigDecimal("5.00"),
                new BigDecimal("55.00"));
        var detail = adminOrders.detail(merchantId, order.orderNo());
        assertNull(detail.fulfillmentBlockReason(),
                "price-difference refund must not block fulfilment");
        assertFalse(shipping.detail(merchantId, order.orderNo()).order().hasRefund());

        insertShareRefund(order, "AFTERSALE", "SUCCESS", new BigDecimal("50.00"));
        assertNotNull(adminOrders.detail(merchantId, order.orderNo()).fulfillmentBlockReason());
        assertTrue(shipping.detail(merchantId, order.orderNo()).order().hasRefund());
        assertThrows(BusinessException.class, () ->
                shipping.create(merchantId, order.orderNo(), staff1));
    }

    // ---- 10: duplicate regenerate clicks + cross-merchant isolation ----

    @Test
    void duplicateRegenerateAndCrossMerchantIsolation() throws Exception {
        var order = multiOrder();
        pay(order);
        deleteTasks(order.orderId());
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() ->
                    adminOrders.regenerateFulfillmentTasks(merchantId, order.orderNo(), staff1));
            var second = executor.submit(() ->
                    adminOrders.regenerateFulfillmentTasks(merchantId, order.orderNo(), staff1));
            assertEquals(2, first.get(60, TimeUnit.SECONDS).taskCount());
            assertEquals(2, second.get(60, TimeUnit.SECONDS).taskCount());
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
        assertEquals(2, taskCount(order.orderId()));

        BusinessException notFound = assertThrows(BusinessException.class, () ->
                adminOrders.regenerateFulfillmentTasks(otherMerchantId, order.orderNo(), staff1));
        assertEquals("ORDER_NOT_FOUND", notFound.getCode());
        assertEquals(2, liveTaskCount(order.orderId()));
        assertEquals(0, count("SELECT COUNT(*) FROM order_fulfillment WHERE merchant_id=? AND order_id=?",
                order.orderId()) - 2);
    }

    // ---- 11: detail regenerateAvailable/regenerateBlockReason use the same
    //          rule as manual regenerate (CLOSED refund, active aftersale
    //          without a refund row, cancelled tasks, normal missing) ----

    @Test
    void detailRegenerateAvailabilityMatchesManualRule() {
        var normal = multiOrder();
        pay(normal);
        var complete = adminOrders.detail(merchantId, normal.orderNo());
        assertFalse(complete.regenerateAvailable());
        assertTrue(complete.regenerateBlockReason().contains("已完整"));
        deleteTasks(normal.orderId());
        var missing = adminOrders.detail(merchantId, normal.orderNo());
        assertTrue(missing.regenerateAvailable());
        assertNull(missing.regenerateBlockReason());
        assertTrue(missing.refunds().isEmpty());
        assertEquals(2, adminOrders.regenerateFulfillmentTasks(
                merchantId, normal.orderNo(), staff1).taskCount());

        // A CLOSED normal refund still blocks: money state needs manual
        // verification, no automatic recovery. Purpose is AFTERSALE.
        var closed = multiOrder();
        String closedTrade = pay(closed);
        deleteTasks(closed.orderId());
        insertNormalRefund(closedTrade, "CLOSED", closed.payableAmount());
        var closedDetail = adminOrders.detail(merchantId, closed.orderNo());
        assertFalse(closedDetail.regenerateAvailable());
        assertTrue(closedDetail.regenerateBlockReason().contains("CLOSED"),
                closedDetail.regenerateBlockReason());
        assertEquals(1, closedDetail.refunds().size());
        assertEquals("AFTERSALE", closedDetail.refunds().get(0).purpose());
        assertEquals("CLOSED", closedDetail.refunds().get(0).status());
        BusinessException closedBlocked = assertThrows(BusinessException.class, () ->
                adminOrders.regenerateFulfillmentTasks(merchantId, closed.orderNo(), staff1));
        assertEquals("FULFILLMENT_TASK_REPAIR_REFUNDED", closedBlocked.getCode());
        assertEquals(0, taskCount(closed.orderId()));

        // Active aftersale with no refund row yet: refunds[] alone cannot
        // show the block, the server verdict must.
        var active = multiOrder();
        pay(active);
        deleteTasks(active.orderId());
        aftersale.submit(principal, active.orderNo(), "不要了");
        var activeDetail = adminOrders.detail(merchantId, active.orderNo());
        assertTrue(activeDetail.refunds().isEmpty());
        assertFalse(activeDetail.regenerateAvailable());
        assertTrue(activeDetail.regenerateBlockReason().contains("有效售后"),
                activeDetail.regenerateBlockReason());
        BusinessException activeBlocked = assertThrows(BusinessException.class, () ->
                adminOrders.regenerateFulfillmentTasks(merchantId, active.orderNo(), staff1));
        assertEquals("FULFILLMENT_TASK_REPAIR_REFUNDED", activeBlocked.getCode());
        assertEquals(0, taskCount(active.orderId()));

        // Cancelled tasks are never resurrected, even with no refund row.
        var cancelled = multiOrder();
        pay(cancelled);
        jdbc.update("UPDATE order_fulfillment SET status='CANCELLED' WHERE merchant_id=? AND order_id=?",
                merchantId, cancelled.orderId());
        var cancelledDetail = adminOrders.detail(merchantId, cancelled.orderNo());
        assertFalse(cancelledDetail.regenerateAvailable());
        assertTrue(cancelledDetail.regenerateBlockReason().contains("已被取消"),
                cancelledDetail.regenerateBlockReason());
        BusinessException cancelledBlocked = assertThrows(BusinessException.class, () ->
                adminOrders.regenerateFulfillmentTasks(merchantId, cancelled.orderNo(), staff1));
        assertEquals("FULFILLMENT_TASK_REPAIR_REFUNDED", cancelledBlocked.getCode());
        assertEquals(2, taskCount(cancelled.orderId()));
        assertEquals(0, liveTaskCount(cancelled.orderId()));
    }

    // ---- 12: share refund purpose matrix. PRICE_DIFF in any status never
    //          blocks regenerate; AFTERSALE in any status (incl. PENDING)
    //          always does. Detail purpose/status match the guard. ----

    @Test
    void shareRefundPurposeMatrixMatchesGuard() {
        for (String status : List.of("PENDING", "PROCESSING", "SUCCESS")) {
            for (String type : List.of("PRICE_DIFF", "AFTERSALE")) {
                var order = multiOrder();
                pay(order);
                deleteTasks(order.orderId());
                insertShareRefund(order, type, status,
                        "PRICE_DIFF".equals(type) ? new BigDecimal("5.00")
                                : order.payableAmount());
                var detail = adminOrders.detail(merchantId, order.orderNo());
                assertEquals(1, detail.refunds().size(), type + "/" + status);
                assertEquals(type, detail.refunds().get(0).purpose(), type + "/" + status);
                assertEquals(status, detail.refunds().get(0).status(), type + "/" + status);
                if ("PRICE_DIFF".equals(type)) {
                    assertTrue(detail.regenerateAvailable(), type + "/" + status);
                    assertNull(detail.regenerateBlockReason());
                    assertEquals(2, adminOrders.regenerateFulfillmentTasks(
                            merchantId, order.orderNo(), staff1).taskCount());
                    assertEquals(2, liveTaskCount(order.orderId()));
                } else {
                    assertFalse(detail.regenerateAvailable(), type + "/" + status);
                    assertTrue(detail.regenerateBlockReason().contains("分享售后退款"),
                            detail.regenerateBlockReason());
                    assertTrue(detail.regenerateBlockReason().contains(status),
                            detail.regenerateBlockReason());
                    BusinessException blocked = assertThrows(BusinessException.class, () ->
                            adminOrders.regenerateFulfillmentTasks(
                                    merchantId, order.orderNo(), staff1));
                    assertEquals("FULFILLMENT_TASK_REPAIR_REFUNDED", blocked.getCode());
                    assertEquals(0, taskCount(order.orderId()));
                }
            }
        }
    }

    // ---- 13: concurrency, refund acquires the order lock first. The
    //          refund-create transaction is held open at its operation-log
    //          sync point (order lock held, refund row uncommitted), the
    //          regenerate call queues behind it, then the gateway sync
    //          point holds the refund before apply while regenerate runs:
    //          it must see the CREATING refund and fail, generating nothing.
    //          No sleep anywhere; latches only. ----

    @Test
    void concurrentRefundFirstLockOrderBlocksRegenerate() throws Exception {
        var control = shippedControlOrder();
        var order = multiOrder();
        String tradeNo = pay(order);
        deleteTasks(order.orderId());
        long onHandA = onHand(warehouseId, skuAId);
        long onHandB = onHand(warehouse2Id, skuBId);

        GatedLogs gatedLogs = new GatedLogs(jdbc, "REFUND", "CREATE");
        AdminRefundService gatedRefunds = new AdminRefundService(jdbc, refundGateway, tm, gatedLogs);
        refundGateway.createStatus = "SUCCESS";
        refundGateway.createEntered = new CountDownLatch(1);
        refundGateway.createRelease = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            Future<AdminRefundService.RefundView> refundFuture = executor.submit(() ->
                    gatedRefunds.create(merchantId, staff1, tradeNo, order.payableAmount(),
                            "整单退款", "p1b2-race-refund-first"));
            assertTrue(gatedLogs.entered.await(30, TimeUnit.SECONDS),
                    "refund create transaction must reach the sync point holding the order lock");
            Future<AdminOrderService.RegenerateResult> regenFuture = executor.submit(() ->
                    adminOrders.regenerateFulfillmentTasks(merchantId, order.orderNo(), staff1));
            gatedLogs.release.countDown();
            assertTrue(refundGateway.createEntered.await(30, TimeUnit.SECONDS),
                    "refund must reach the gateway sync point after its create transaction commits");
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> regenFuture.get(30, TimeUnit.SECONDS));
            assertInstanceOf(BusinessException.class, failure.getCause());
            assertEquals("FULFILLMENT_TASK_REPAIR_REFUNDED",
                    ((BusinessException) failure.getCause()).getCode());
            refundGateway.createRelease.countDown();
            assertEquals("SUCCESS", refundFuture.get(30, TimeUnit.SECONDS).status());
        } finally {
            gatedLogs.release.countDown();
            refundGateway.createRelease.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
        assertEquals(0, taskCount(order.orderId()));
        assertEquals(0, liveTaskCount(order.orderId()));
        var detail = adminOrders.detail(merchantId, order.orderNo());
        assertFalse(detail.regenerateAvailable());
        assertEquals("AFTERSALE", detail.refunds().get(0).purpose());
        assertEquals("SUCCESS", detail.refunds().get(0).status());
        assertEquals(onHandA, onHand(warehouseId, skuAId));
        assertEquals(onHandB, onHand(warehouse2Id, skuBId));
        assertEquals(0, restockCount(order.orderId()));
        assertShippedControlUnchanged(control);
    }

    // ---- 14: concurrency, regenerate acquires the order lock first. The
    //          regenerate transaction is held open at its success-log sync
    //          point (order lock held, tasks inserted uncommitted) while
    //          the full refund starts; after release the tasks commit, then
    //          the refund succeeds and cancels exactly those unshipped
    //          tasks. No duplicates, no extra deduction/restock/waybill. ----

    @Test
    void concurrentRegenerateFirstLockOrderThenRefundCancelsTasks() throws Exception {
        var control = shippedControlOrder();
        var order = multiOrder();
        String tradeNo = pay(order);
        deleteTasks(order.orderId());
        long onHandA = onHand(warehouseId, skuAId);
        long onHandB = onHand(warehouse2Id, skuBId);

        GatedLogs gatedLogs = new GatedLogs(jdbc, "ORDER", "REGENERATE_FULFILLMENT_TASKS");
        AdminOrderService gatedAdmin = new AdminOrderService(jdbc, tm, orders, gatedLogs, payments);
        refundGateway.createStatus = "SUCCESS";
        var executor = Executors.newFixedThreadPool(2);
        try {
            Future<AdminOrderService.RegenerateResult> regenFuture = executor.submit(() ->
                    gatedAdmin.regenerateFulfillmentTasks(merchantId, order.orderNo(), staff1));
            assertTrue(gatedLogs.entered.await(30, TimeUnit.SECONDS),
                    "regenerate transaction must reach the sync point holding the order lock");
            Future<AdminRefundService.RefundView> refundFuture = executor.submit(() ->
                    refunds.create(merchantId, staff1, tradeNo, order.payableAmount(),
                            "整单退款", "p1b2-race-regen-first"));
            gatedLogs.release.countDown();
            assertEquals(2, regenFuture.get(30, TimeUnit.SECONDS).taskCount());
            assertEquals("SUCCESS", refundFuture.get(30, TimeUnit.SECONDS).status());
        } finally {
            gatedLogs.release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
        assertEquals(2, taskCount(order.orderId()));
        assertEquals(0, liveTaskCount(order.orderId()));
        assertEquals(2, count("""
                SELECT COUNT(DISTINCT warehouse_id) FROM order_fulfillment
                WHERE merchant_id=? AND order_id=? AND status='CANCELLED'
                """, order.orderId()));
        var detail = adminOrders.detail(merchantId, order.orderNo());
        assertFalse(detail.regenerateAvailable());
        assertTrue(detail.regenerateBlockReason().contains("退款"),
                detail.regenerateBlockReason());
        assertEquals(onHandA, onHand(warehouseId, skuAId));
        assertEquals(onHandB, onHand(warehouse2Id, skuBId));
        assertEquals(0, restockCount(order.orderId()));
        assertShippedControlUnchanged(control);
    }

    // ---- 15: PAYMENT_REVIEW sweep queue. 100 refund-blocked orders ahead
    //          of one repairable order must not starve it: blocked orders
    //          are excluded before the LIMIT 100 and never queried against
    //          WeChat; the repairable order is resolved in one sweep and
    //          the blocked orders stay in PAYMENT_REVIEW (no auto-unblock).

    @Test
    void paymentReviewSweepSkipsBlockedQueueHead() {
        jdbc.update("UPDATE inventory SET on_hand_qty=1000 WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                merchantId, warehouseId, skuCId);
        List<Long> blockedIds = new ArrayList<>();
        long repairableId = -1;
        String repairableTrade = null;
        for (int i = 0; i < 101; i++) {
            var order = singleOrder();
            int n = sequence.incrementAndGet();
            String tradeNo = String.format("P1B2%028d", n);
            String transactionId = String.format("42000000000000000000000000000%03d", n);
            jdbc.update("""
                    INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,
                        attempt_no,out_trade_no,transaction_id,amount,currency,status,success_time)
                    VALUES(?,?,?,'WECHAT',1,?,?,?,'CNY','SUCCESS',NOW(3))
                    """, merchantId, order.orderId(), customerId, tradeNo, transactionId,
                    order.payableAmount());
            jdbc.update("""
                    UPDATE sales_order SET order_status='PAYMENT_REVIEW', payment_status='PAID',
                        paid_amount=?, paid_at=NOW(3),
                        payment_review_reason='P1B2 synthetic review'
                    WHERE merchant_id=? AND id=?
                    """, order.payableAmount(), merchantId, order.orderId());
            payGateway.remoteByTradeNo.put(tradeNo,
                    successTransaction(tradeNo, transactionId, order.payableAmount()));
            if (i < 100) {
                insertNormalRefund(tradeNo, "PROCESSING", order.payableAmount());
                blockedIds.add(order.orderId());
            } else {
                repairableId = order.orderId();
                repairableTrade = tradeNo;
            }
        }
        assertEquals(100, blockedIds.size());
        assertEquals(1, payments.resolvePaymentReviews(),
                "the 101st, repairable order must be reached in one sweep");
        assertEquals("PAID", state("SELECT order_status FROM sales_order WHERE id=?", repairableId));
        assertNull(state("SELECT payment_review_reason FROM sales_order WHERE id=?", repairableId));
        assertEquals("DEDUCTED", state(
                "SELECT status FROM sales_order_item_reservation WHERE order_id=?", repairableId));
        assertEquals(100, count("""
                SELECT COUNT(*) FROM sales_order o
                WHERE o.merchant_id=? AND o.order_status='PAYMENT_REVIEW'
                  AND EXISTS (SELECT 1 FROM payment_refund r
                        JOIN payment_transaction p ON p.merchant_id=r.merchant_id AND p.id=r.payment_id
                       WHERE p.merchant_id=o.merchant_id AND p.order_id=o.id)
                  AND o.id<>?
                """, repairableId));
        assertEquals(List.of(repairableTrade), payGateway.queried,
                "refund-blocked orders must be excluded before the limit, not queried");
        assertEquals(0, payments.resolvePaymentReviews());
        assertEquals(List.of(repairableTrade), payGateway.queried);
    }

    private void insertNormalRefund(String tradeNo, String status, BigDecimal amount) {
        long paymentId = jdbc.queryForObject(
                "SELECT id FROM payment_transaction WHERE merchant_id=? AND out_trade_no=?",
                Long.class, merchantId, tradeNo);
        int n = sequence.incrementAndGet();
        jdbc.update("""
                INSERT INTO payment_refund(merchant_id,payment_id,operator_id,idempotency_key,
                    out_refund_no,amount,reason,status)
                VALUES(?,?,?,?,?,?,?,?)
                """, merchantId, paymentId, staff1, "p1b2-fixture-refund-" + n,
                String.format("P1B2F%027d", n), amount, "P1B2 synthetic " + status, status);
    }

    private Transaction successTransaction(String tradeNo, String transactionId, BigDecimal amount) {
        Transaction tx = new Transaction();
        tx.setAppid("wx-p1b2-it");
        tx.setMchid("1900000001");
        tx.setOutTradeNo(tradeNo);
        tx.setTransactionId(transactionId);
        tx.setTradeState(Transaction.TradeStateEnum.SUCCESS);
        tx.setTradeType(Transaction.TradeTypeEnum.JSAPI);
        TransactionAmount txAmount = new TransactionAmount();
        txAmount.setCurrency("CNY");
        txAmount.setTotal(amount.movePointRight(2).intValueExact());
        tx.setAmount(txAmount);
        TransactionPayer payer = new TransactionPayer();
        payer.setOpenid("p1b2-openid");
        tx.setPayer(payer);
        tx.setSuccessTime(OffsetDateTime.now(ZoneOffset.ofHours(8)).toString());
        return tx;
    }

    /** A separate order with one SHIPPED package: concurrency must not touch it. */
    private ConsumerOrderService.OrderView shippedControlOrder() {
        var control = multiOrder();
        pay(control);
        long[] task = jdbc.query("""
                SELECT id,warehouse_id FROM order_fulfillment
                WHERE merchant_id=? AND order_id=? ORDER BY id LIMIT 1
                """, rs -> rs.next() ? new long[]{rs.getLong(1), rs.getLong(2)} : null,
                merchantId, control.orderId());
        jdbc.update("""
                INSERT INTO logistics_package(merchant_id,fulfillment_id,order_id,warehouse_id,
                    package_no,request_key,status)
                VALUES(?,?,?,?,?,?,'SHIPPED')
                """, merchantId, task[0], control.orderId(), task[1],
                "P1B2-SHIPPED-" + sequence.incrementAndGet(),
                "p1b2-shipped-" + sequence.incrementAndGet());
        return control;
    }

    private void assertShippedControlUnchanged(ConsumerOrderService.OrderView control) {
        assertEquals(1, count("""
                SELECT COUNT(*) FROM logistics_package
                WHERE merchant_id=? AND order_id=? AND status='SHIPPED'
                """, control.orderId()));
        assertEquals(2, liveTaskCount(control.orderId()));
        // No waybill/label rows were created for any order in this test.
        Long waybills = jdbc.queryForObject("""
                SELECT (SELECT COUNT(*) FROM logistics_package_waybill WHERE merchant_id=?)
                     + (SELECT COUNT(*) FROM logistics_package_label_order WHERE merchant_id=?)
                     + (SELECT COUNT(*) FROM logistics_label_order WHERE merchant_id=?)
                """, Long.class, merchantId, merchantId, merchantId);
        assertEquals(0, waybills);
    }

    private long restockCount(long orderId) {
        return count("SELECT COUNT(*) FROM refund_restock WHERE merchant_id=? AND order_id=?", orderId);
    }

    /**
     * Operation-log sync point: the first matching record call signals and
     * waits, holding the caller's transaction (and its order lock) open
     * deterministically. Later matching calls pass through.
     */
    private static final class GatedLogs extends OperationLogService {
        private final String module;
        private final String action;
        private final AtomicBoolean gated = new AtomicBoolean();
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        GatedLogs(JdbcTemplate jdbc, String module, String action) {
            super(jdbc);
            this.module = module;
            this.action = action;
        }

        @Override
        public void record(long merchantId, long operatorId, String module, String action,
                           String type, Long targetId, String desc, String ip, String ua) {
            if (this.module.equals(module) && this.action.equals(action)
                    && gated.compareAndSet(false, true)) {
                entered.countDown();
                try {
                    if (!release.await(60, TimeUnit.SECONDS))
                        throw new IllegalStateException("gated operation log was never released");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
            super.record(merchantId, operatorId, module, action, type, targetId, desc, ip, ua);
        }
    }

    /** Synthetic share linkage for guard-semantics tests (no real share flow). */
    private void insertShareRefund(ConsumerOrderService.OrderView order, String refundType,
                                   String status, BigDecimal amount) {
        insertShareRefund(order, refundType, status, amount, null);
    }

    private void insertShareRefund(ConsumerOrderService.OrderView order, String refundType,
                                   String status, BigDecimal amount, BigDecimal prepaid) {
        Long shareOrderId = jdbc.query(
                "SELECT id FROM share_order WHERE merchant_id=? AND sales_order_id=?",
                r -> r.next() ? r.getLong(1) : null, merchantId, order.orderId());
        if (shareOrderId == null) {
            int n = sequence.incrementAndGet();
            jdbc.update("""
                    INSERT INTO share_link(merchant_id,product_id,share_code,status)
                    SELECT ?,p.id,?,'ENABLED'
                    FROM product_sku s JOIN product p ON p.merchant_id=s.merchant_id AND p.id=s.product_id
                    WHERE s.merchant_id=? AND s.id=?
                    """, merchantId, String.format("P1B2%08d", n), merchantId, skuCId);
            long shareLinkId = jdbc.queryForObject(
                    "SELECT id FROM share_link WHERE merchant_id=? AND share_code=?",
                    Long.class, merchantId, String.format("P1B2%08d", n));
            jdbc.update("""
                    INSERT INTO share_order(merchant_id,share_link_id,customer_id,product_id,sku_id,quantity,
                        amount_input,amount_approved,freight,address_snapshot,status,idempotency_key,
                        sales_order_id,sales_order_no)
                    SELECT ?,?,?,p.id,?,1,?,?,0,'{}','PAID',?,?,?
                    FROM product_sku s JOIN product p ON p.merchant_id=s.merchant_id AND p.id=s.product_id
                    WHERE s.merchant_id=? AND s.id=?
                    """, merchantId, shareLinkId, customerId, skuCId,
                    order.payableAmount(), order.payableAmount(),
                    "p1b2-share-key-" + n, order.orderId(), order.orderNo(), merchantId, skuCId);
            shareOrderId = jdbc.queryForObject(
                    "SELECT id FROM share_order WHERE merchant_id=? AND sales_order_id=?",
                    Long.class, merchantId, order.orderId());
            BigDecimal gross = prepaid == null ? order.payableAmount() : prepaid;
            jdbc.update("""
                    INSERT INTO share_payment_transaction(merchant_id,share_order_id,customer_id,purpose,
                        attempt_no,out_trade_no,transaction_id,amount,currency,status,success_time)
                    VALUES(?,?,?,'INITIAL',1,?,?,?,'CNY','SUCCESS',NOW(3))
                    """, merchantId, shareOrderId, customerId,
                    String.format("P1B2S%027d", n), "share-txn-" + n, gross);
        }
        Long sharePaymentId = jdbc.queryForObject(
                "SELECT id FROM share_payment_transaction WHERE merchant_id=? AND share_order_id=? ORDER BY id LIMIT 1",
                Long.class, merchantId, shareOrderId);
        int n = sequence.incrementAndGet();
        jdbc.update("""
                INSERT INTO share_payment_refund(merchant_id,share_order_id,share_payment_id,out_refund_no,
                    refund_id,amount,reason,status,refund_type)
                VALUES(?,?,?,?,?,?,?, ?,?)
                """, merchantId, shareOrderId, sharePaymentId,
                String.format("P1B2R%027d", n), "share-rf-" + n, amount,
                "P1B2 synthetic " + refundType, status, refundType);
    }

    private static final class FakePayGateway implements WechatPayGateway {
        final Map<String, Transaction> remoteByTradeNo = new HashMap<>();
        final List<String> queried = new ArrayList<>();
        @Override public boolean isEnabled() { return true; }
        @Override public String appId() { return "wx-p1b2-it"; }
        @Override public String merchantId() { return "1900000001"; }
        @Override public PaymentInvocation createPrepay(String outTradeNo, int totalFen,
                String openid, String description, String timeExpire) {
            throw new UnsupportedOperationException();
        }
        @Override public Transaction query(String outTradeNo) {
            queried.add(outTradeNo);
            Transaction remote = remoteByTradeNo.get(outTradeNo);
            if (remote != null) return remote;
            Transaction tx = new Transaction();
            tx.setAppid("wx-p1b2-it");
            tx.setMchid("1900000001");
            tx.setOutTradeNo(outTradeNo);
            tx.setTradeState(Transaction.TradeStateEnum.NOTPAY);
            return tx;
        }
        @Override public void close(String outTradeNo) { }
        @Override public Transaction parseNotification(String serial, String nonce,
                String signature, String timestamp, String signatureType, String rawBody) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class FakeRefundGateway implements WechatRefundGateway {
        String tradeNo;
        String transactionId;
        String createStatus = "SUCCESS";
        volatile CountDownLatch createEntered;
        volatile CountDownLatch createRelease;
        @Override public boolean refundCreationEnabled() { return true; }
        @Override public boolean isEnabled() { return true; }
        @Override public RefundResult createRefund(String transactionId, String outRefundNo,
                long refundFen, long totalFen, String reason) {
            CountDownLatch entered = createEntered;
            CountDownLatch release = createRelease;
            if (entered != null && release != null) {
                entered.countDown();
                try {
                    if (!release.await(60, TimeUnit.SECONDS))
                        throw new IllegalStateException("gated refund gateway was never released");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
            return new RefundResult(outRefundNo, tradeNo, transactionId,
                    "rf-" + outRefundNo, createStatus, refundFen, totalFen, "CNY");
        }
        @Override public RefundResult queryRefund(String outRefundNo) {
            return new RefundResult(outRefundNo, tradeNo, transactionId,
                    "rf-" + outRefundNo, "SUCCESS", 0L, 0L, "CNY");
        }
        @Override public String parseRefundNotification(String serial, String nonce,
                String signature, String timestamp, String signType, String body) {
            throw new UnsupportedOperationException();
        }
    }
}
