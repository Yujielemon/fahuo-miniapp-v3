package com.jiejie.fahuo.app.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.service.AdminAftersaleService;
import com.jiejie.fahuo.app.service.AdminRefundService;
import com.jiejie.fahuo.app.service.AdminWarehouseService;
import com.jiejie.fahuo.app.service.ConsumerAddressService;
import com.jiejie.fahuo.app.service.ConsumerCartService;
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
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V45-3 refund consistency gaps:
 * 1. UNKNOWN refund that WeChat has never seen is resent with the same
 *    out_refund_no by reconcile (manual_required past the retry cap, or
 *    when WeChat had already acknowledged it) instead of sticking forever.
 * 2. Local CLOSED + remote SUCCESS records the truth, flags manual handling
 *    and blocks rebuild (no double refund).
 * 3. Unshipped per-SKU partial refunds are rejected at submit and approve.
 * 4. Refunding the unshipped part writes a quantity occupation and
 *    recomputes order fulfillment from the remaining packages.
 * 5. validatePayment reserves non-superseded ABNORMAL/CLOSED amounts, the
 *    same basis as AdminRefundService.create.
 * Assembly mirrors V453PartialReturnClosureTest; Docker is mandatory.
 */
@Testcontainers
class V453RefundConsistencyTest {
    private static final String MERCHANT_CODE = "v453-rc-it";

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_v453_rc_it")
            .withUsername("test")
            .withPassword("test")
            .withEnv("MYSQL_ROOT_HOST", "%");

    private JdbcTemplate jdbc;
    private DataSourceTransactionManager tm;
    private ConsumerOrderService orders;
    private ConsumerCartService carts;
    private ConsumerPrincipal principal;
    private AdminAftersaleService aftersale;
    private AdminRefundService refunds;
    private ConsumerPaymentService payments;
    private FakeRefundGateway refundGateway;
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
        seed();
        refundGateway = new FakeRefundGateway();
        aftersale = new AdminAftersaleService(jdbc, tm, logs,
                new AdminWarehouseService(jdbc, tm, logs));
        refunds = new AdminRefundService(jdbc, refundGateway, tm, logs);
        payments = new ConsumerPaymentService(jdbc, new FakePayGateway(), orders,
                new ObjectMapper(), tm, MERCHANT_CODE, aftersale, refunds);
    }

    private void seed() {
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name,status) VALUES(?, 'V453RC 测试商家',1)",
                MERCHANT_CODE);
        merchantId = jdbc.queryForObject("SELECT id FROM sys_merchant WHERE merchant_code=?",
                Long.class, MERCHANT_CODE);
        for (String name : List.of("v453rc-admin-1", "v453rc-admin-2")) {
            jdbc.update("""
                    INSERT INTO sys_staff(merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                    VALUES(?,?,'test-only-hash',?,1,0,NOW(3))
                    """, merchantId, name, name);
        }
        staff1 = jdbc.queryForObject("SELECT id FROM sys_staff WHERE merchant_id=? AND username='v453rc-admin-1'",
                Long.class, merchantId);
        staff2 = jdbc.queryForObject("SELECT id FROM sys_staff WHERE merchant_id=? AND username='v453rc-admin-2'",
                Long.class, merchantId);
        jdbc.update("INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status) VALUES(?,'V453RC-CUSTOMER','v453rc-openid','V453RC 测试客户',1)",
                merchantId);
        customerId = jdbc.queryForObject("SELECT id FROM customer WHERE merchant_id=? AND wx_openid='v453rc-openid'",
                Long.class, merchantId);
        principal = new ConsumerPrincipal(customerId, merchantId, "V453RC 测试客户");
        jdbc.update("INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price) VALUES(?,'V453RC-STYLE','V453RC-STYLE',1,0,50.00)",
                merchantId);
        long productId = jdbc.queryForObject("SELECT id FROM product WHERE merchant_id=? AND style_code='V453RC-STYLE'",
                Long.class, merchantId);
        jdbc.update("INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status) VALUES(?,?,'V453RC-SKU','蓝色','XL',1)",
                merchantId, productId);
        skuId = jdbc.queryForObject("SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='V453RC-SKU'",
                Long.class, merchantId);
        jdbc.update("INSERT INTO warehouse(merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order) VALUES(?,'V453RC-WH','V453RC 主仓',1,1,0),(?,'V453RC-WH2','V453RC 第二仓',1,0,1)",
                merchantId, merchantId);
        warehouseId = jdbc.queryForObject("SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='V453RC-WH'",
                Long.class, merchantId);
        warehouse2Id = jdbc.queryForObject("SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='V453RC-WH2'",
                Long.class, merchantId);
        for (long wh : List.of(warehouseId, warehouse2Id))
            jdbc.update("INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty) VALUES(?,?,?,100,0)",
                    merchantId, wh, skuId);
        jdbc.update("INSERT INTO merchant_shipping_config(merchant_id,flat_shipping_fee,status) VALUES(?,10.00,1)",
                merchantId);
        ConsumerAddressService addresses = new ConsumerAddressService(jdbc, MERCHANT_CODE);
        ConsumerPriceQuoteService quotes = new ConsumerPriceQuoteService(
                jdbc, new SchemeEPricingService(jdbc), MERCHANT_CODE);
        carts = new ConsumerCartService(jdbc, quotes, MERCHANT_CODE);
        orders = new ConsumerOrderService(jdbc, quotes, addresses, MERCHANT_CODE);
        TransactionTemplate tx = new TransactionTemplate(tm);
        var address = tx.execute(s -> addresses.create(principal,
                new ConsumerAddressService.AddressCommand("张三", "13800138000", "浙江省", "杭州市",
                        "余杭区", "文一西路100号", null, true)));
        addressId = address.id();
    }

    private ConsumerOrderService.OrderView createOrder(int quantity) {
        int n = sequence.incrementAndGet();
        TransactionTemplate tx = new TransactionTemplate(tm);
        tx.executeWithoutResult(s -> carts.addItem(principal, skuId, quantity, null));
        var confirmation = orders.getConfirmation(principal, addressId);
        assertTrue(confirmation.canCreateOrder());
        return tx.execute(s -> orders.createOrder(principal, addressId,
                "v453rc-order-request-" + n, "", confirmation.confirmationFingerprint()));
    }

    private void settle(ConsumerOrderService.OrderView order) {
        int n = sequence.incrementAndGet();
        String tradeNo = String.format("V453RC%026d", n);
        jdbc.update("""
                INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,attempt_no,out_trade_no,amount,currency,status)
                VALUES(?,?,?,'WECHAT',1,?,?,'CNY','PREPAY')
                """, merchantId, order.orderId(), customerId, tradeNo, order.payableAmount());
        Transaction settled = new Transaction();
        settled.setAppid("wx-v453rc-it");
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
        payer.setOpenid("v453rc-openid");
        settled.setPayer(payer);
        settled.setSuccessTime(OffsetDateTime.now(ZoneOffset.ofHours(8)).toString());
        payments.handleVerifiedNotification(settled);
        refundGateway.tradeNo = tradeNo;
        refundGateway.transactionId = settled.getTransactionId();
        refundGateway.totalFen = order.payableAmount().movePointRight(2).longValueExact();
    }

    private long paymentId(ConsumerOrderService.OrderView order) {
        return jdbc.queryForObject(
                "SELECT id FROM payment_transaction WHERE merchant_id=? AND order_id=?",
                Long.class, merchantId, order.orderId());
    }

    private long itemId(ConsumerOrderService.OrderView order) {
        return jdbc.queryForObject(
                "SELECT id FROM sales_order_item WHERE merchant_id=? AND order_id=?",
                Long.class, merchantId, order.orderId());
    }

    private void insertRefund(ConsumerOrderService.OrderView order, String no, String amount,
                              String status, int retryCount) {
        jdbc.update("""
                INSERT INTO payment_refund(merchant_id,payment_id,operator_id,idempotency_key,
                    out_refund_no,amount,reason,status,retry_count,updated_at)
                VALUES(?,?,?, ?, ?, ?, '整单售后退款', ?, ?, DATE_SUB(NOW(3),INTERVAL 10 MINUTE))
                """, merchantId, paymentId(order), staff1, "v453rc-" + no.substring(0, 8),
                no, new BigDecimal(amount), status, retryCount);
        refundGateway.refundFen = new BigDecimal(amount).movePointRight(2).longValueExact();
    }

    private String refundField(String no, String column) {
        return String.valueOf(jdbc.queryForObject(
                "SELECT " + column + " FROM payment_refund WHERE merchant_id=? AND out_refund_no=?",
                Object.class, merchantId, no));
    }

    // ---- 1. UNKNOWN + WeChat查无此单 ----

    @Test
    void unknownRefundNotFoundAtWechatResendsSameNumber() {
        var order = createOrder(2); // payable 110
        settle(order);
        String no = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        insertRefund(order, no, "110.00", "UNKNOWN", 0);
        refundGateway.queryNotFound = true;
        refundGateway.createStatus = "PROCESSING";

        refunds.reconcile();

        assertEquals(1, refundGateway.createCalls.get());
        assertEquals(no, refundGateway.lastCreateNo); // same number, no new row
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM payment_refund WHERE merchant_id=?", Integer.class, merchantId));
        assertEquals("PROCESSING", refundField(no, "status"));
        assertEquals("0", refundField(no, "manual_required"));
        // Acknowledged by WeChat: resend attempts no longer eat rebuild budget.
        assertEquals("0", refundField(no, "retry_count"));
    }

    @Test
    void unknownRefundNotFoundPastRetryCapGoesManual() {
        var order = createOrder(2);
        settle(order);
        String no = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
        insertRefund(order, no, "110.00", "UNKNOWN", 3);
        refundGateway.queryNotFound = true;

        refunds.reconcile();

        assertEquals(0, refundGateway.createCalls.get());
        assertEquals("UNKNOWN", refundField(no, "status"));
        assertEquals("1", refundField(no, "manual_required"));
    }

    @Test
    void processingRefundNotFoundAtWechatGoesManualWithoutResend() {
        var order = createOrder(2);
        settle(order);
        String no = "cccccccccccccccccccccccccccccccc";
        insertRefund(order, no, "110.00", "PROCESSING", 0);
        refundGateway.queryNotFound = true;

        refunds.reconcile();

        // WeChat acknowledged it before; resending could double-refund.
        assertEquals(0, refundGateway.createCalls.get());
        assertEquals("1", refundField(no, "manual_required"));
    }

    // ---- 2. local CLOSED + remote SUCCESS ----

    @Test
    void closedRefundRemoteSuccessRecordsTruthManualAndBlocksRebuild() {
        var order = createOrder(2);
        settle(order);
        String no = "dddddddddddddddddddddddddddddddd";
        insertRefund(order, no, "110.00", "CLOSED", 0);
        refundGateway.queryStatus = "SUCCESS";

        var view = refunds.sync(merchantId, no);

        assertEquals("SUCCESS", view.status());
        assertEquals("SUCCESS", refundField(no, "status"));
        assertEquals("1", refundField(no, "manual_required"));
        // Rebuild must not create a replacement (double refund).
        refunds.rebuildAbnormalRefunds();
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM payment_refund WHERE merchant_id=?", Integer.class, merchantId));
    }

    // ---- 3. unshipped per-SKU partial ----

    @Test
    void unshippedPerSkuPartialRejectedAtSubmitAndApprove() {
        var order = createOrder(4); // PAID / UNFULFILLED after settle
        settle(order);
        long item = itemId(order);

        BusinessException submit = assertThrows(BusinessException.class, () ->
                aftersale.submitPartialItems(principal, order.orderNo(), "未发货退一件",
                        List.of(new AdminAftersaleService.ItemQty(item, 1))));
        assertEquals("AFTERSALE_UNSHIPPED_PARTIAL", submit.getCode());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM aftersale_case WHERE merchant_id=?", Integer.class, merchantId));

        // Legacy case created before the guard: finance approval also blocks.
        jdbc.update("""
                INSERT INTO aftersale_case(merchant_id,order_id,customer_id,case_type,status,reason,amount,reviewed_by,review_note)
                VALUES(?,?,?,'PARTIAL_REFUND','ACCEPTED','未发货退一件',50.00,?,'同意')
                """, merchantId, order.orderId(), customerId, staff1);
        long caseId = jdbc.queryForObject(
                "SELECT id FROM aftersale_case WHERE merchant_id=? AND order_id=?",
                Long.class, merchantId, order.orderId());
        jdbc.update("INSERT INTO aftersale_item(merchant_id,case_id,order_item_id,sku_id,quantity,amount) VALUES(?,?,?,?,1,50.00)",
                merchantId, caseId, item, skuId);
        BusinessException approve = assertThrows(BusinessException.class, () ->
                aftersale.approve(merchantId, caseId, staff2, "同意退款"));
        assertEquals("AFTERSALE_UNSHIPPED_PARTIAL", approve.getCode());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM payment_refund WHERE merchant_id=?", Integer.class, merchantId));
    }

    // ---- 4. refund unshipped part: occupation + fulfillment recompute ----

    @Test
    void partialRefundOfUnshippedPartOccupiesQuantityAndRecomputesFulfillment() {
        var order = createOrder(4); // 4*50 + 10 = 210
        settle(order);
        long item = itemId(order);
        // MULTI: warehouse1 package (3) already SIGNED, warehouse2 package
        // (1) still PACKED; order PARTIALLY_SHIPPED.
        jdbc.update("""
                UPDATE sales_order SET fulfillment_mode='MULTI',order_status='PAID',
                    fulfillment_status='PARTIALLY_SHIPPED'
                WHERE merchant_id=? AND id=?
                """, merchantId, order.orderId());
        jdbc.update("""
                UPDATE sales_order_item_reservation SET quantity=3
                WHERE merchant_id=? AND order_item_id=? AND warehouse_id=?
                """, merchantId, item, warehouseId);
        jdbc.update("""
                INSERT INTO sales_order_item_reservation(merchant_id,order_id,order_item_id,warehouse_id,sku_id,quantity,status)
                VALUES(?,?,?,?,?,1,'DEDUCTED')
                """, merchantId, order.orderId(), item, warehouse2Id, skuId);
        long fulfillmentA = insertFulfillment(order, warehouseId, "SIGNED", item, 3, "SIGNED");
        long fulfillmentB = insertFulfillment(order, warehouse2Id, "PACKED", item, 1, "PACKED");

        var view = aftersale.submit(principal, order.orderNo(), "部分发货退未发部分");
        assertEquals("PARTIAL_REFUND", view.type());
        assertEquals(0, new BigDecimal("50.00").compareTo(view.amount()));
        aftersale.review(merchantId, view.id(), staff1, true, "同意退未发部分", null);
        var approved = aftersale.approve(merchantId, view.id(), staff2, "资金审批通过");
        assertNotNull(approved.refundNo());

        // Unshipped package/task cancelled; shipped part all signed, so the
        // order completes instead of sticking in PARTIALLY_SHIPPED.
        assertEquals("CANCELLED", jdbc.queryForObject(
                "SELECT status FROM order_fulfillment WHERE merchant_id=? AND id=?",
                String.class, merchantId, fulfillmentB));
        assertEquals("SIGNED", jdbc.queryForObject(
                "SELECT status FROM order_fulfillment WHERE merchant_id=? AND id=?",
                String.class, merchantId, fulfillmentA));
        var orderRow = jdbc.queryForMap(
                "SELECT order_status,fulfillment_status,completed_at FROM sales_order WHERE merchant_id=? AND id=?",
                merchantId, order.orderId());
        assertEquals("COMPLETED", orderRow.get("order_status"));
        assertEquals("SIGNED", orderRow.get("fulfillment_status"));
        assertNotNull(orderRow.get("completed_at"));

        // Quantity occupation: the refunded unshipped piece is claimed.
        var occupation = jdbc.queryForMap(
                "SELECT quantity,amount FROM aftersale_item WHERE merchant_id=? AND case_id=?",
                merchantId, view.id());
        assertEquals(1, ((Number) occupation.get("quantity")).intValue());
        assertEquals(0, new BigDecimal("50.00").compareTo((BigDecimal) occupation.get("amount")));
        // Claiming all 4 again exceeds the remaining 3.
        assertThrows(BusinessException.class, () -> aftersale.submitPartialItems(
                principal, order.orderNo(), "退四件",
                List.of(new AdminAftersaleService.ItemQty(item, 4))));
        // The signed shipped part can now enter per-SKU return.
        var returned = aftersale.submitPartialItems(principal, order.orderNo(), "退已签收三件",
                List.of(new AdminAftersaleService.ItemQty(item, 3)));
        assertEquals(0, new BigDecimal("150.00").compareTo(returned.amount()));
    }

    private long insertFulfillment(ConsumerOrderService.OrderView order, long warehouse,
                                   String taskStatus, long item, int qty, String packageStatus) {
        jdbc.update("INSERT INTO order_fulfillment(merchant_id,order_id,warehouse_id,status) VALUES(?,?,?,?)",
                merchantId, order.orderId(), warehouse, taskStatus);
        long fulfillmentId = jdbc.queryForObject(
                "SELECT id FROM order_fulfillment WHERE merchant_id=? AND order_id=? AND warehouse_id=?",
                Long.class, merchantId, order.orderId(), warehouse);
        jdbc.update("""
                INSERT INTO order_fulfillment_item(merchant_id,fulfillment_id,order_id,warehouse_id,order_item_id)
                VALUES(?,?,?,?,?)
                """, merchantId, fulfillmentId, order.orderId(), warehouse, item);
        jdbc.update("""
                INSERT INTO logistics_package(merchant_id,fulfillment_id,order_id,warehouse_id,
                    package_no,request_key,selection_mode,status)
                VALUES(?,?,?,?,?,?,'AUTO',?)
                """, merchantId, fulfillmentId, order.orderId(), warehouse,
                "V453RC-PKG-" + fulfillmentId, "v453rc-package-" + fulfillmentId, packageStatus);
        long packageId = jdbc.queryForObject(
                "SELECT id FROM logistics_package WHERE merchant_id=? AND fulfillment_id=?",
                Long.class, merchantId, fulfillmentId);
        jdbc.update("""
                INSERT INTO logistics_package_item(merchant_id,fulfillment_id,package_id,order_item_id,quantity)
                VALUES(?,?,?,?,?)
                """, merchantId, fulfillmentId, packageId, item, qty);
        return fulfillmentId;
    }

    // ---- 5. validatePayment reserves ABNORMAL/CLOSED ----

    @Test
    void validatePaymentReservesAbnormalAndClosedUntilSuperseded() {
        var order = createOrder(4); // payable 210
        settle(order);
        jdbc.update("""
                UPDATE sales_order SET order_status='COMPLETED',fulfillment_status='SIGNED',completed_at=NOW(3)
                WHERE merchant_id=? AND id=?
                """, merchantId, order.orderId());
        long item = itemId(order);
        // 160 ABNORMAL (not superseded) + 100 wanted > 210: blocked, same
        // basis as AdminRefundService.create.
        insertRefund(order, "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee", "160.00", "ABNORMAL", 0);
        BusinessException ex = assertThrows(BusinessException.class, () ->
                aftersale.submitPartialItems(principal, order.orderNo(), "退两件",
                        List.of(new AdminAftersaleService.ItemQty(item, 2))));
        assertEquals("AFTERSALE_REFUND_EXCEEDED", ex.getCode());
        // Once superseded by a rebuild, the replacement row carries the
        // amount; a CLOSED row of 160 reserves just the same.
        jdbc.update("UPDATE payment_refund SET superseded=1 WHERE merchant_id=? AND out_refund_no='eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee'",
                merchantId);
        insertRefund(order, "ffffffffffffffffffffffffffffffff", "160.00", "CLOSED", 0);
        assertThrows(BusinessException.class, () ->
                aftersale.submitPartialItems(principal, order.orderNo(), "退两件",
                        List.of(new AdminAftersaleService.ItemQty(item, 2))));
        jdbc.update("UPDATE payment_refund SET superseded=1 WHERE merchant_id=? AND out_refund_no='ffffffffffffffffffffffffffffffff'",
                merchantId);
        var view = aftersale.submitPartialItems(principal, order.orderNo(), "退两件",
                List.of(new AdminAftersaleService.ItemQty(item, 2)));
        assertEquals(0, new BigDecimal("100.00").compareTo(view.amount()));
    }

    private static final class FakePayGateway implements WechatPayGateway {
        @Override public boolean isEnabled() { return true; }
        @Override public String appId() { return "wx-v453rc-it"; }
        @Override public String merchantId() { return "1900000001"; }
        @Override public PaymentInvocation createPrepay(String outTradeNo, int totalFen,
                String openid, String description, String timeExpire) {
            throw new UnsupportedOperationException();
        }
        @Override public Transaction query(String outTradeNo) {
            Transaction tx = new Transaction();
            tx.setAppid("wx-v453rc-it");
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
        long totalFen;
        long refundFen;
        String createStatus = "SUCCESS";
        String queryStatus = "SUCCESS";
        boolean queryNotFound;
        final AtomicInteger createCalls = new AtomicInteger();
        volatile String lastCreateNo;
        @Override public boolean refundCreationEnabled() { return true; }
        @Override public boolean isEnabled() { return true; }
        @Override public RefundResult createRefund(String transactionId, String outRefundNo,
                long refundFen, long totalFen, String reason) {
            createCalls.incrementAndGet();
            lastCreateNo = outRefundNo;
            return new RefundResult(outRefundNo, tradeNo, transactionId,
                    "rf-" + outRefundNo, createStatus, refundFen, totalFen, "CNY");
        }
        @Override public RefundResult queryRefund(String outRefundNo) {
            if (queryNotFound) throw new RefundNotFoundException(outRefundNo);
            return new RefundResult(outRefundNo, tradeNo, transactionId,
                    "rf-" + outRefundNo, queryStatus, refundFen, totalFen, "CNY");
        }
        @Override public String parseRefundNotification(String serial, String nonce,
                String signature, String timestamp, String signType, String body) {
            throw new UnsupportedOperationException();
        }
    }
}
