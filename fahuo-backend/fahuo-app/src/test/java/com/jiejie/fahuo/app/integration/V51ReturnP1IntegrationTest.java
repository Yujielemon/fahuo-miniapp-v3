package com.jiejie.fahuo.app.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsGateway;
import com.jiejie.fahuo.app.service.AdminAftersaleService;
import com.jiejie.fahuo.app.service.AdminLogisticsService;
import com.jiejie.fahuo.app.service.AdminOrderService;
import com.jiejie.fahuo.app.service.AdminRefundService;
import com.jiejie.fahuo.app.service.ConsumerAddressService;
import com.jiejie.fahuo.app.service.ConsumerCartService;
import com.jiejie.fahuo.app.service.ConsumerOrderService;
import com.jiejie.fahuo.app.service.ConsumerPaymentService;
import com.jiejie.fahuo.app.wechat.WechatLogisticsGateway;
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
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V51 return P1: consumer cancel (unpaid close / paid auto-refund), per-SKU
 * partial refund with over-refund caps, refund ABNORMAL rebuild x3 to
 * manual, refusal track auto-case, exchange difference. Provider boundaries
 * are faked; Docker is mandatory like the other integration suites.
 */
@Testcontainers
class V51ReturnP1IntegrationTest {
    private static final String MERCHANT_CODE = "v51-p1-it";

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_v51_return_p1_it")
            .withUsername("test")
            .withPassword("test")
            .withEnv("MYSQL_ROOT_HOST", "%");

    private JdbcTemplate jdbc;
    private DataSourceTransactionManager tm;
    private OperationLogService logs;
    private ConsumerOrderService orders;
    private ConsumerCartService carts;
    private ConsumerAddressService addresses;
    private ConsumerPrincipal principal;
    private AdminAftersaleService aftersale;
    private AdminRefundService refunds;
    private ConsumerPaymentService payments;
    private FakePayGateway payGateway;
    private FakeRefundGateway refundGateway;
    private long merchantId;
    private long staff1;
    private long staff2;
    private long customerId;
    private long warehouseId;
    private long skuId;
    private long exchangeSkuId;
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
        logs = new OperationLogService(jdbc);
        seed();
        payGateway = new FakePayGateway();
        refundGateway = new FakeRefundGateway();
        aftersale = new AdminAftersaleService(jdbc, tm, logs,
                new com.jiejie.fahuo.app.service.AdminWarehouseService(jdbc, tm, logs));
        refunds = new AdminRefundService(jdbc, refundGateway, tm, logs);
        payments = new ConsumerPaymentService(jdbc, payGateway, orders, new ObjectMapper(),
                tm, MERCHANT_CODE, aftersale, refunds);
    }

    private void seed() {
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name,status) VALUES(?, 'V51 P1 测试商家',1)",
                MERCHANT_CODE);
        merchantId = jdbc.queryForObject("SELECT id FROM sys_merchant WHERE merchant_code=?",
                Long.class, MERCHANT_CODE);
        for (String name : List.of("v51-admin-1", "v51-admin-2")) {
            jdbc.update("""
                    INSERT INTO sys_staff(merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                    VALUES(?,?,'test-only-hash',?,1,0,NOW(3))
                    """, merchantId, name, name);
        }
        staff1 = jdbc.queryForObject("SELECT id FROM sys_staff WHERE merchant_id=? AND username='v51-admin-1'",
                Long.class, merchantId);
        staff2 = jdbc.queryForObject("SELECT id FROM sys_staff WHERE merchant_id=? AND username='v51-admin-2'",
                Long.class, merchantId);
        jdbc.update("INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status) VALUES(?,'V51-CUSTOMER','v51-openid','V51 测试客户',1)",
                merchantId);
        customerId = jdbc.queryForObject("SELECT id FROM customer WHERE merchant_id=? AND wx_openid='v51-openid'",
                Long.class, merchantId);
        principal = new ConsumerPrincipal(customerId, merchantId, "V51 测试客户");
        jdbc.update("INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price) VALUES(?,'V51-STYLE','V51 测试商品',1,0,50.00)",
                merchantId);
        long productId = jdbc.queryForObject("SELECT id FROM product WHERE merchant_id=? AND style_code='V51-STYLE'",
                Long.class, merchantId);
        jdbc.update("INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status) VALUES(?,?,'V51-SKU','蓝色','XL',1)",
                merchantId, productId);
        skuId = jdbc.queryForObject("SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='V51-SKU'",
                Long.class, merchantId);
        jdbc.update("INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price) VALUES(?,'V51-STYLE-2','V51 换货商品',1,0,80.00)",
                merchantId);
        long product2 = jdbc.queryForObject("SELECT id FROM product WHERE merchant_id=? AND style_code='V51-STYLE-2'",
                Long.class, merchantId);
        jdbc.update("INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status) VALUES(?,?,'V51-SKU-2','红色','XL',1)",
                merchantId, product2);
        exchangeSkuId = jdbc.queryForObject("SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='V51-SKU-2'",
                Long.class, merchantId);
        jdbc.update("INSERT INTO warehouse(merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order) VALUES(?,'V51-WH','V51 测试仓',1,1,0)",
                merchantId);
        warehouseId = jdbc.queryForObject("SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='V51-WH'",
                Long.class, merchantId);
        jdbc.update("INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty) VALUES(?,?,?,100,0),(?,?,?,100,0)",
                merchantId, warehouseId, skuId, merchantId, warehouseId, exchangeSkuId);
        jdbc.update("INSERT INTO merchant_shipping_config(merchant_id,flat_shipping_fee,status) VALUES(?,10.00,1)",
                merchantId);
        addresses = new ConsumerAddressService(jdbc, MERCHANT_CODE);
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
                "v51-p1-order-request-" + n, "", confirmation.confirmationFingerprint()));
    }

    private String settle(ConsumerOrderService.OrderView order) {
        int n = sequence.incrementAndGet();
        String tradeNo = String.format("V51IT%027d", n);
        jdbc.update("""
                INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,attempt_no,out_trade_no,amount,currency,status)
                VALUES(?,?,?,'WECHAT',1,?,?,'CNY','PREPAY')
                """, merchantId, order.orderId(), customerId, tradeNo, order.payableAmount());
        Transaction settled = new Transaction();
        settled.setAppid("wx-v51-it");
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
        payer.setOpenid("v51-openid");
        settled.setPayer(payer);
        settled.setSuccessTime(OffsetDateTime.now(ZoneOffset.ofHours(8)).toString());
        payments.handleVerifiedNotification(settled);
        refundGateway.tradeNo = tradeNo;
        refundGateway.transactionId = settled.getTransactionId();
        return tradeNo;
    }

    @Test
    void unpaidCancelClosesRemoteAttemptAndReleasesReservation() {
        var order = createOrder(2);
        String tradeNo = String.format("V51IT%027d", 900);
        jdbc.update("""
                INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,attempt_no,out_trade_no,amount,currency,status)
                VALUES(?,?,?,'WECHAT',1,?,?,'CNY','PREPAY')
                """, merchantId, order.orderId(), customerId, tradeNo, order.payableAmount());
        long reservedBefore = jdbc.queryForObject(
                "SELECT reserved_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                Long.class, merchantId, warehouseId, skuId);
        assertEquals(2L, reservedBefore);

        var view = payments.cancelOrder(principal, order.orderNo());

        assertEquals("CLOSED", view.status());
        assertEquals(tradeNo, payGateway.closedTradeNo);
        assertEquals("CLOSED", jdbc.queryForObject(
                "SELECT order_status FROM sales_order WHERE merchant_id=? AND id=?",
                String.class, merchantId, order.orderId()));
        assertEquals("CLOSED", jdbc.queryForObject(
                "SELECT status FROM payment_transaction WHERE merchant_id=? AND out_trade_no=?",
                String.class, merchantId, tradeNo));
        assertEquals(0L, jdbc.queryForObject(
                "SELECT reserved_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                Long.class, merchantId, warehouseId, skuId));
        // Idempotent second cancel.
        assertEquals("CLOSED", payments.cancelOrder(principal, order.orderNo()).status());
    }

    @Test
    void paidPackedCancelAutoApprovesAndRefunds() {
        var order = createOrder(2); // 100 + 10 shipping = 110
        settle(order);
        jdbc.update("INSERT INTO shipping_task(merchant_id,order_id,warehouse_id,status,created_by,packed_by,packed_at) VALUES(?,?,?,'PACKED',?,?,NOW(3))",
                merchantId, order.orderId(), warehouseId, staff1, staff1);
        refundGateway.createStatus = "SUCCESS";

        var view = payments.cancelOrder(principal, order.orderNo());

        assertEquals("SUCCESS", view.status());
        assertNotNull(view.refundNo());
        assertEquals("CANCELLED", jdbc.queryForObject(
                "SELECT status FROM shipping_task WHERE merchant_id=? AND order_id=?",
                String.class, merchantId, order.orderId()));
        var row = jdbc.queryForMap(
                "SELECT case_type,status,source,amount,reviewed_by,finance_by FROM aftersale_case WHERE merchant_id=? AND order_id=?",
                merchantId, order.orderId());
        assertEquals("REFUND_ONLY", row.get("case_type"));
        assertEquals("APPROVED", row.get("status"));
        assertEquals("CANCEL", row.get("source"));
        assertEquals(0, new BigDecimal("110.00").compareTo((BigDecimal) row.get("amount")));
        assertEquals(0L, ((Number) row.get("reviewed_by")).longValue());
        assertEquals(0L, ((Number) row.get("finance_by")).longValue());
        assertEquals("SUCCESS", jdbc.queryForObject(
                "SELECT status FROM payment_refund WHERE merchant_id=? AND out_refund_no=?",
                String.class, merchantId, view.refundNo()));
    }

    @Test
    void partialRefundBySkuCapsQuantityAndCumulativeAmount() {
        var order = createOrder(4); // 200 + 10 shipping = 210
        String tradeNo = settle(order);
        long itemId = jdbc.queryForObject(
                "SELECT id FROM sales_order_item WHERE merchant_id=? AND order_id=?",
                Long.class, merchantId, order.orderId());
        refundGateway.createStatus = "SUCCESS";
        // V45-3: per-SKU partial refunds require shipment first (unshipped
        // money-only partials are rejected); signed orders return goods.
        jdbc.update("""
                UPDATE sales_order SET order_status='COMPLETED',fulfillment_status='SIGNED',completed_at=NOW(3)
                WHERE merchant_id=? AND id=?
                """, merchantId, order.orderId());

        for (int round = 0; round < 2; round++) {
            var view = aftersale.submitPartialItems(principal, order.orderNo(), "退一件",
                    List.of(new AdminAftersaleService.ItemQty(itemId, 1)));
            assertEquals("PARTIAL_REFUND", view.type());
            assertEquals(0, new BigDecimal("50.00").compareTo(view.amount())); // shipping kept
            aftersale.review(merchantId, view.id(), staff1, true, "同意退货", "寄回主仓，退货运费自付");
            aftersale.sendReturn(principal, order.orderNo(), view.id(), "SF", "RETURN12345");
            aftersale.inspectItems(merchantId, view.id(), staff1,
                    List.of(new AdminAftersaleService.ItemInspection(itemId, 1, 1, 0)), "实收一件可售");
            aftersale.approve(merchantId, view.id(), staff2, "验收后退款");
            assertEquals("SUCCESS", refunds.executeApproved(merchantId, view.id()).status());
        }
        assertEquals(2, jdbc.queryForObject(
                "SELECT COUNT(*) FROM aftersale_item WHERE merchant_id=?", Integer.class, merchantId));
        // Quantity cap: 2 of 4 already refunded.
        assertThrows(BusinessException.class, () -> aftersale.submitPartialItems(
                principal, order.orderNo(), "再退三件",
                List.of(new AdminAftersaleService.ItemQty(itemId, 3))));
        // Cumulative cap: 100 success + 20 abnormal (reserved, V45-3) +
        // 100 wanted > 210 paid.
        long paymentId = jdbc.queryForObject(
                "SELECT id FROM payment_transaction WHERE merchant_id=? AND order_id=?",
                Long.class, merchantId, order.orderId());
        jdbc.update("""
                INSERT INTO payment_refund(merchant_id,payment_id,operator_id,idempotency_key,out_refund_no,amount,reason,status)
                VALUES(?,?,?,'v51-abnormal-cap-01','bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb',20.00,'异常退款','ABNORMAL')
                """, merchantId, paymentId, staff1);
        BusinessException ex = assertThrows(BusinessException.class, () -> aftersale.submitPartialItems(
                principal, order.orderNo(), "再退两件",
                List.of(new AdminAftersaleService.ItemQty(itemId, 2))));
        assertEquals("AFTERSALE_REFUND_EXCEEDED", ex.getCode());
    }

    @Test
    void abnormalRefundManualConfirmRebuildsThreeTimesThenManual() {
        var order = createOrder(2); // payable 110
        settle(order);
        String oldNo = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        long paymentId = jdbc.queryForObject(
                "SELECT id FROM payment_transaction WHERE merchant_id=? AND order_id=?",
                Long.class, merchantId, order.orderId());
        jdbc.update("""
                INSERT INTO payment_refund(merchant_id,payment_id,operator_id,idempotency_key,out_refund_no,amount,reason,status,updated_at)
                VALUES(?,?,?,'v51-abnormal-0001',?,110.00,'整单售后退款','ABNORMAL',DATE_SUB(NOW(3),INTERVAL 10 MINUTE))
                """, merchantId, paymentId, staff1, oldNo);
        jdbc.update("""
                INSERT INTO aftersale_case(merchant_id,order_id,customer_id,case_type,status,reason,amount,refund_no,source)
                VALUES(?,?,?,'REFUND_ONLY','APPROVED','取消退款',110.00,?,'CANCEL')
                """, merchantId, order.orderId(), customerId, oldNo);
        refundGateway.createStatus = "PROCESSING";

        // V56: ABNORMAL does not auto-rebuild; flagged manual for todo.
        refunds.rebuildAbnormalRefunds();
        assertEquals(1, jdbc.queryForObject(
                "SELECT manual_required FROM payment_refund WHERE merchant_id=? AND out_refund_no=?",
                Integer.class, merchantId, oldNo));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM payment_refund WHERE merchant_id=? AND payment_id=?",
                Integer.class, merchantId, paymentId));
        String current = oldNo;
        for (int retry = 1; retry <= 3; retry++) {
            refunds.confirmRebuild(merchantId, staff1, current);
            String fresh = jdbc.queryForObject(
                    "SELECT refund_no FROM aftersale_case WHERE merchant_id=? AND order_id=?",
                    String.class, merchantId, order.orderId());
            assertNotEquals(current, fresh);
            assertEquals(1, jdbc.queryForObject(
                    "SELECT superseded FROM payment_refund WHERE merchant_id=? AND out_refund_no=?",
                    Integer.class, merchantId, current));
            assertEquals(retry, jdbc.queryForObject(
                    "SELECT retry_count FROM payment_refund WHERE merchant_id=? AND out_refund_no=?",
                    Integer.class, merchantId, fresh));
            current = fresh;
            jdbc.update("""
                    UPDATE payment_refund SET status='ABNORMAL',updated_at=DATE_SUB(NOW(3),INTERVAL 10 MINUTE)
                    WHERE merchant_id=? AND out_refund_no=?
                    """, merchantId, current);
        }
        String exhausted = current;
        assertThrows(BusinessException.class, () -> refunds.confirmRebuild(merchantId, staff1, exhausted));
        assertEquals(1, jdbc.queryForObject(
                "SELECT manual_required FROM payment_refund WHERE merchant_id=? AND out_refund_no=?",
                Integer.class, merchantId, current));
        assertEquals(4, jdbc.queryForObject(
                "SELECT COUNT(*) FROM payment_refund WHERE merchant_id=? AND payment_id=?",
                Integer.class, merchantId, paymentId));
    }

    @Test
    void refusalTrackCreatesReturnCaseDeductingShippingThenRefundsAfterInspection() {
        var order = createOrder(2); // payable 110, shipping 10
        settle(order);
        jdbc.update("UPDATE sales_order SET order_status='SHIPPED',fulfillment_status='SHIPPED' WHERE merchant_id=? AND id=?",
                merchantId, order.orderId());
        jdbc.update("""
                INSERT INTO shipping_task(merchant_id,order_id,warehouse_id,status,carrier_code,tracking_no,created_by,shipped_by,shipped_at)
                VALUES(?,?,?,'SHIPPED','zhongtong','ZT123456789',?,?,NOW(3))
                """, merchantId, order.orderId(), warehouseId, staff1, staff1);
        long taskId = jdbc.queryForObject("SELECT id FROM shipping_task WHERE merchant_id=? AND order_id=?",
                Long.class, merchantId, order.orderId());
        jdbc.update("""
                INSERT INTO logistics_waybill(merchant_id,task_id,provider,provider_order_no,carrier_code,tracking_no,status,created_by)
                VALUES(?,?,'EXTERNAL',?,'zhongtong','ZT123456789','ACTIVE',?)
                """, merchantId, taskId, order.orderNo(), staff1);
        // Shipped orders cannot be cancelled directly.
        assertThrows(ResponseStatusException.class,
                () -> payments.cancelOrder(principal, order.orderNo()));

        AdminLogisticsService logistics = new AdminLogisticsService(jdbc, tm,
                new AdminOrderService(jdbc, tm, orders, logs), logs, null, null, aftersale);
        var payload = new Kuaidi100LogisticsGateway.CallbackPayload("zhongtong", "ZT123456789",
                List.of(new WechatLogisticsGateway.Track(1_700_000_000L, 300004, "收件人拒收，快件退回")));
        assertTrue(logistics.applyKuaidi100Callback(MERCHANT_CODE, payload));
        // Redelivery with a new track time must not duplicate the case.
        var again = new Kuaidi100LogisticsGateway.CallbackPayload("zhongtong", "ZT123456789",
                List.of(new WechatLogisticsGateway.Track(1_700_000_100L, 300004, "收件人拒签，退回寄件人")));
        assertTrue(logistics.applyKuaidi100Callback(MERCHANT_CODE, again));

        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM aftersale_case WHERE merchant_id=? AND order_id=?",
                Integer.class, merchantId, order.orderId()));
        var row = jdbc.queryForMap(
                "SELECT id,case_type,status,source,amount FROM aftersale_case WHERE merchant_id=? AND order_id=?",
                merchantId, order.orderId());
        assertEquals("RETURN_REFUND", row.get("case_type"));
        assertEquals("RETURN_SENT", row.get("status"));
        assertEquals("REFUSAL", row.get("source"));
        assertEquals(0, new BigDecimal("100.00").compareTo((BigDecimal) row.get("amount")));
        long caseId = ((Number) row.get("id")).longValue();
        refundGateway.createStatus = "SUCCESS";
        aftersale.inspect(merchantId, caseId, staff1, "SELLABLE", true, "退回验收可售");
        aftersale.approve(merchantId, caseId, staff2, "验收后退款");
        assertEquals("SUCCESS", refunds.executeApproved(merchantId, caseId).status());
    }

    @Test
    void exchangePositiveDifferenceWaitsSupplementConfirmation() {
        var order = createOrder(2); // 50 each + 10 shipping
        settle(order);
        jdbc.update("""
                UPDATE sales_order SET order_status='COMPLETED',fulfillment_status='SIGNED',completed_at=NOW(3)
                WHERE merchant_id=? AND id=?
                """, merchantId, order.orderId());
        long itemId = jdbc.queryForObject(
                "SELECT id FROM sales_order_item WHERE merchant_id=? AND order_id=?",
                Long.class, merchantId, order.orderId());

        var view = aftersale.submitExchange(principal, order.orderNo(), "换大一号",
                itemId, exchangeSkuId, 1);
        assertEquals("EXCHANGE", view.type());
        assertEquals(0, BigDecimal.ZERO.compareTo(view.amount()));
        assertEquals(0, new BigDecimal("30.00").compareTo(view.exchangeDiffAmount()));
        assertEquals("PENDING", view.supplementStatus());

        aftersale.review(merchantId, view.id(), staff1, true, "同意换货", "寄回原商品");
        aftersale.sendReturn(principal, order.orderNo(), view.id(), "SF", "RETURN12345");
        aftersale.inspect(merchantId, view.id(), staff1, "SELLABLE", true, "验收可售");
        var approved = aftersale.approve(merchantId, view.id(), staff2, "差价待补款");
        assertEquals("APPROVED", approved.status());
        assertNull(approved.refundNo());
        assertEquals("PAID", aftersale.confirmSupplement(merchantId, view.id(), staff2, "已线下补款")
                .supplementStatus());
    }

    private static final class FakePayGateway implements WechatPayGateway {
        String closedTradeNo;
        @Override public boolean isEnabled() { return true; }
        @Override public String appId() { return "wx-v51-it"; }
        @Override public String merchantId() { return "1900000001"; }
        @Override public PaymentInvocation createPrepay(String outTradeNo, int totalFen,
                String openid, String description, String timeExpire) {
            throw new UnsupportedOperationException();
        }
        @Override public Transaction query(String outTradeNo) {
            Transaction tx = new Transaction();
            tx.setAppid("wx-v51-it");
            tx.setMchid("1900000001");
            tx.setOutTradeNo(outTradeNo);
            tx.setTradeState(Transaction.TradeStateEnum.NOTPAY);
            return tx;
        }
        @Override public void close(String outTradeNo) { closedTradeNo = outTradeNo; }
        @Override public Transaction parseNotification(String serial, String nonce,
                String signature, String timestamp, String signatureType, String rawBody) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class FakeRefundGateway implements WechatRefundGateway {
        String tradeNo;
        String transactionId;
        String createStatus = "SUCCESS";
        @Override public boolean refundCreationEnabled() { return true; }
        @Override public boolean isEnabled() { return true; }
        @Override public RefundResult createRefund(String transactionId, String outRefundNo,
                long refundFen, long totalFen, String reason) {
            return new RefundResult(outRefundNo, tradeNo, transactionId,
                    "rf-" + outRefundNo, createStatus, refundFen, totalFen, "CNY");
        }
        @Override public RefundResult queryRefund(String outRefundNo) {
            return new RefundResult(outRefundNo, tradeNo, transactionId,
                    "rf-" + outRefundNo, "ABNORMAL", 11000L, 11000L, "CNY");
        }
        @Override public String parseRefundNotification(String serial, String nonce,
                String signature, String timestamp, String signType, String body) {
            throw new UnsupportedOperationException();
        }
    }
}
