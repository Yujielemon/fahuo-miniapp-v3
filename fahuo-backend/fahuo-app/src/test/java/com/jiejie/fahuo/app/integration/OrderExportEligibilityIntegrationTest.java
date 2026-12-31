package com.jiejie.fahuo.app.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.service.AdminOrderService;
import com.jiejie.fahuo.app.service.AdminShippingService;
import com.jiejie.fahuo.app.service.ConsumerAddressService;
import com.jiejie.fahuo.app.service.ConsumerCartService;
import com.jiejie.fahuo.app.service.ConsumerOrderService;
import com.jiejie.fahuo.app.service.ConsumerPaymentService;
import com.jiejie.fahuo.app.service.OrderExportService;
import com.jiejie.fahuo.app.web.AdminOrderExportController;
import com.jiejie.fahuo.app.wechat.WechatPayGateway;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService;
import com.jiejie.fahuo.product.SchemeEPricingService;
import com.jiejie.fahuo.system.service.OperationLogService;
import com.wechat.pay.java.service.payments.model.Transaction;
import com.wechat.pay.java.service.payments.model.TransactionAmount;
import com.wechat.pay.java.service.payments.model.TransactionPayer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P0 F01/F02 regression: the Qianniu export pool / file must only contain
 * orders the internal fulfilment guard would let ship, and two concurrent
 * non-reexport exports must not claim the same order into two batches.
 * Real services against isolated MySQL 8.4 (Testcontainers), synthetic data,
 * mock WeChat gateway. Assertions encode the CORRECT behaviour (the
 * logic-review probe asserted the observed defect; this is its inverse).
 */
@Testcontainers
class OrderExportEligibilityIntegrationTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_test").withUsername("test").withPassword("test")
            .withEnv("MYSQL_ROOT_HOST", "%");

    private record Fixture(JdbcTemplate jdbc, long merchantId, long actorId, long customerId,
                           long productId, long skuId, long warehouseId,
                           ConsumerPrincipal principal, long addressId,
                           ConsumerOrderService orders, ConsumerPaymentService payments,
                           OrderExportService exports, AdminOrderService adminOrders,
                           TransactionTemplate tx, AtomicReference<Transaction> remote) {}

    private Fixture fixture() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()));
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration")
                .cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration")
                .load().migrate();

        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('export-it','导出测试商家')");
        long merchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code='export-it'", Long.class);
        jdbc.update("""
                INSERT INTO sys_staff(merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                VALUES(?,'actor','test-only-hash','actor',1,0,NOW(3))""", merchantId);
        long actorId = jdbc.queryForObject(
                "SELECT id FROM sys_staff WHERE merchant_id=? AND username='actor'", Long.class, merchantId);
        jdbc.update("""
                INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)
                VALUES(?,'KHEX0001','export-it-openid','导出测试客户',1)""", merchantId);
        long customerId = jdbc.queryForObject(
                "SELECT id FROM customer WHERE merchant_id=? AND wx_openid='export-it-openid'",
                Long.class, merchantId);
        ConsumerPrincipal principal = new ConsumerPrincipal(customerId, merchantId, "导出测试客户");
        jdbc.update("""
                INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price,visibility)
                VALUES(?,'EX-STYLE','导出测试商品',1,0,50.00,'PUBLIC')""", merchantId);
        long productId = jdbc.queryForObject(
                "SELECT id FROM product WHERE merchant_id=? AND style_code='EX-STYLE'", Long.class, merchantId);
        jdbc.update("INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status) VALUES(?,?,'EX-SKU','黑色','M',1)",
                merchantId, productId);
        long skuId = jdbc.queryForObject(
                "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='EX-SKU'", Long.class, merchantId);
        jdbc.update("INSERT INTO warehouse(merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order) VALUES(?,'EX-WH','导出一仓',1,1,0)",
                merchantId);
        long warehouseId = jdbc.queryForObject(
                "SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='EX-WH'", Long.class, merchantId);
        jdbc.update("INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty) VALUES(?,?,?,100,0)",
                merchantId, warehouseId, skuId);
        jdbc.update("INSERT INTO merchant_shipping_config(merchant_id,flat_shipping_fee,status) VALUES(?,0.00,1)",
                merchantId);

        var manager = new DataSourceTransactionManager(jdbc.getDataSource());
        TransactionTemplate tx = new TransactionTemplate(manager);
        ConsumerAddressService addresses = new ConsumerAddressService(jdbc, "export-it");
        var address = tx.execute(s -> addresses.create(principal,
                new ConsumerAddressService.AddressCommand(
                        "李四", "13800138001", "浙江省", "杭州市", "西湖区", "导出路1号", null, true)));
        ConsumerPriceQuoteService quotes = new ConsumerPriceQuoteService(
                jdbc, new SchemeEPricingService(jdbc), "export-it");
        ConsumerOrderService orders = new ConsumerOrderService(jdbc, quotes, addresses, "export-it");
        OperationLogService logs = new OperationLogService(jdbc);
        AdminOrderService adminOrders = new AdminOrderService(jdbc, manager, orders, logs);
        AdminShippingService shipping = new AdminShippingService(jdbc, manager, adminOrders);
        OrderExportService exports = new OrderExportService(jdbc, manager, shipping, logs);
        var remote = new AtomicReference<Transaction>();
        WechatPayGateway gateway = new WechatPayGateway() {
            @Override public boolean isEnabled() { return true; }
            @Override public String appId() { return "wx-export-it"; }
            @Override public String merchantId() { return "1900000001"; }
            @Override public PaymentInvocation createPrepay(String n, int v, String o, String d, String t) {
                throw new UnsupportedOperationException();
            }
            @Override public Transaction query(String n) { return remote.get(); }
            @Override public void close(String n) { throw new UnsupportedOperationException(); }
            @Override public Transaction parseNotification(String a, String b, String c, String d, String e, String body) {
                throw new UnsupportedOperationException();
            }
        };
        ConsumerPaymentService payments = new ConsumerPaymentService(
                jdbc, gateway, orders, new ObjectMapper(), manager, "export-it");
        return new Fixture(jdbc, merchantId, actorId, customerId, productId, skuId, warehouseId,
                principal, address.id(), orders, payments, exports, adminOrders, tx, remote);
    }

    /** Paid SINGLE order: qty 2 @50 = 100.00, deducted from warehouse 1. */
    private ConsumerOrderService.OrderView paidOrder(Fixture f, String key) {
        f.jdbc().update("DELETE FROM consumer_cart_item WHERE merchant_id=? AND cart_id IN "
                + "(SELECT id FROM consumer_cart WHERE merchant_id=? AND customer_id=?)",
                f.merchantId(), f.merchantId(), f.customerId());
        f.jdbc().update("DELETE FROM consumer_cart WHERE merchant_id=? AND customer_id=?",
                f.merchantId(), f.customerId());
        f.jdbc().update("INSERT INTO consumer_cart(merchant_id,customer_id) VALUES(?,?)",
                f.merchantId(), f.customerId());
        long cartId = f.jdbc().queryForObject(
                "SELECT id FROM consumer_cart WHERE merchant_id=? AND customer_id=?",
                Long.class, f.merchantId(), f.customerId());
        f.jdbc().update("INSERT INTO consumer_cart_item(merchant_id,cart_id,sku_id,quantity,is_selected) VALUES(?,?,?,?,1)",
                f.merchantId(), cartId, f.skuId(), 2);
        var order = f.tx().execute(s -> f.orders().createOrder(f.principal(), f.addressId(), key, ""));
        String digits = key.replaceAll("[^0-9]", "");
        String outTradeNo = ("EX" + digits + "000000000000000000000000000000").substring(0, 32);
        f.jdbc().update("""
                INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,attempt_no,out_trade_no,amount,currency,status)
                VALUES(?,?,?,'WECHAT',1,?,100.00,'CNY','PREPAY')""",
                f.merchantId(), order.orderId(), f.customerId(), outTradeNo);
        TransactionAmount amount = new TransactionAmount();
        amount.setCurrency("CNY");
        amount.setTotal(10000);
        TransactionPayer payer = new TransactionPayer();
        payer.setOpenid("export-it-openid");
        Transaction t = new Transaction();
        t.setAppid("wx-export-it");
        t.setMchid("1900000001");
        t.setOutTradeNo(outTradeNo);
        t.setTransactionId(String.format("420000000000000000000000%08d", order.orderId()));
        t.setTradeState(Transaction.TradeStateEnum.SUCCESS);
        t.setTradeType(Transaction.TradeTypeEnum.JSAPI);
        t.setAmount(amount);
        t.setPayer(payer);
        t.setSuccessTime(OffsetDateTime.now(ZoneOffset.ofHours(8)).toString());
        f.payments().handleVerifiedNotification(t);
        assertEquals("PAID", f.jdbc().queryForObject(
                "SELECT order_status FROM sales_order WHERE id=?", String.class, order.orderId()));
        return order;
    }

    private void insertRefund(Fixture f, long orderId, String amount, String status, String refundNo) {
        long paymentId = f.jdbc().queryForObject(
                "SELECT id FROM payment_transaction WHERE merchant_id=? AND order_id=? ORDER BY id LIMIT 1",
                Long.class, f.merchantId(), orderId);
        f.jdbc().update("""
                INSERT INTO payment_refund(merchant_id,payment_id,operator_id,idempotency_key,out_refund_no,amount,reason,status)
                VALUES(?,?,?,?,?,?,?,?)""",
                f.merchantId(), paymentId, f.actorId(), "ex-" + refundNo, refundNo,
                new BigDecimal(amount), "导出测试退款", status);
    }

    /** Turns a paid order into a share-converted order with the given share funding. */
    private void convertToShare(Fixture f, ConsumerOrderService.OrderView order, String tag,
                                String sharePaid, String refundAmount, String refundType) {
        f.jdbc().update("UPDATE sales_order SET source='SHARE' WHERE id=?", order.orderId());
        f.jdbc().update("DELETE FROM payment_transaction WHERE order_id=?", order.orderId());
        f.jdbc().update("INSERT INTO share_link(merchant_id,product_id,share_code,created_by) VALUES(?,?,?,?)",
                f.merchantId(), f.productId(), tag, f.actorId());
        long linkId = f.jdbc().queryForObject(
                "SELECT id FROM share_link WHERE share_code=?", Long.class, tag);
        f.jdbc().update("""
                INSERT INTO share_order(merchant_id,share_link_id,customer_id,product_id,sku_id,quantity,
                  amount_input,amount_approved,freight,address_snapshot,status,idempotency_key,sales_order_id,sales_order_no)
                VALUES(?,?,?,?,?,1,100.00,100.00,0.00,'{}','PAID',?,?,?)""",
                f.merchantId(), linkId, f.customerId(), f.productId(), f.skuId(),
                "ex-share-" + tag, order.orderId(), order.orderNo());
        long shareOrderId = f.jdbc().queryForObject(
                "SELECT id FROM share_order WHERE merchant_id=? AND sales_order_id=?",
                Long.class, f.merchantId(), order.orderId());
        f.jdbc().update("""
                INSERT INTO share_payment_transaction(merchant_id,share_order_id,customer_id,purpose,attempt_no,out_trade_no,amount,status,transaction_id)
                VALUES(?,?,?,'INITIAL',1,?,?,'SUCCESS',?)""",
                f.merchantId(), shareOrderId, f.customerId(),
                ("EXSHAREPAY" + tag + "000000000000000000").substring(0, 32),
                new BigDecimal(sharePaid),
                ("42000000000000000000000000" + tag.replaceAll("[^0-9]", "") + "000000").substring(0, 32));
        if (refundAmount != null) {
            long sharePaymentId = f.jdbc().queryForObject(
                    "SELECT id FROM share_payment_transaction WHERE merchant_id=? AND share_order_id=?",
                    Long.class, f.merchantId(), shareOrderId);
            f.jdbc().update("""
                    INSERT INTO share_payment_refund(merchant_id,share_order_id,share_payment_id,out_refund_no,amount,reason,status,refund_type)
                    VALUES(?,?,?,?,?,?,'SUCCESS',?)""",
                    f.merchantId(), shareOrderId, sharePaymentId,
                    ("EXSHAREREFUND" + tag + "0000000000000").substring(0, 32),
                    new BigDecimal(refundAmount), "分享退款", refundType);
        }
    }

    private String csv(OrderExportService.ExportFile file) {
        return new String(file.content(), StandardCharsets.UTF_8);
    }

    private String xlsxSheet(OrderExportService.ExportFile file) throws Exception {
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(file.content()))) {
            for (var e = zip.getNextEntry(); e != null; e = zip.getNextEntry()) {
                if (e.getName().endsWith("sheet1.xml"))
                    return new String(zip.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("no sheet1.xml in xlsx");
    }

    private int batchCount(Fixture f) {
        return f.jdbc().queryForObject("SELECT COUNT(*) FROM order_export_batch WHERE merchant_id=?",
                Integer.class, f.merchantId());
    }

    private int itemCount(Fixture f, long orderId) {
        return f.jdbc().queryForObject(
                "SELECT COUNT(*) FROM order_export_item WHERE merchant_id=? AND sales_order_id=?",
                Integer.class, f.merchantId(), orderId);
    }

    private void assertExportEmpty(Fixture f, OrderExportService.ExportCommand cmd) {
        BusinessException e = assertThrows(BusinessException.class,
                () -> f.exports().export(f.merchantId(), f.actorId(), cmd));
        assertEquals("ORDER_EXPORT_EMPTY", e.getCode(), e.getMessage());
    }

    private String guardResult(Fixture f, String orderNo) {
        try {
            f.tx().executeWithoutResult(s -> f.adminOrders().requireFulfillable(f.merchantId(), orderNo));
            return "PASS";
        } catch (BusinessException e) {
            return "BLOCKED:" + e.getMessage();
        }
    }

    // ---------------- F01: eligibility ----------------

    @Test
    void fullRefundSuccessNotRestockedExcludedEverywhere() {
        Fixture f = fixture();
        var refunded = paidOrder(f, "ex-order-00000001");
        var good = paidOrder(f, "ex-order-00000002");
        insertRefund(f, refunded.orderId(), "100.00", "SUCCESS", "EXREFUND0000000000000000000001");
        assertEquals("PAID", f.jdbc().queryForObject(
                "SELECT order_status FROM sales_order WHERE id=?", String.class, refunded.orderId()));

        var pool = f.exports().pool(f.merchantId(), null, null, false, 1, 20);
        assertEquals(1, pool.total());
        assertEquals(good.orderNo(), pool.items().get(0).orderNo());
        // by-id and reexport cannot bypass
        assertExportEmpty(f, new OrderExportService.ExportCommand(
                null, null, "CSV", List.of(refunded.orderId()), false));
        assertExportEmpty(f, new OrderExportService.ExportCommand(
                null, null, "CSV", List.of(refunded.orderId()), true));
        assertEquals(0, batchCount(f), "all-skipped export must not leave an empty batch");

        // mixed batch: only the good order lands, file/batch/items agree
        var mixed = f.exports().export(f.merchantId(), f.actorId(),
                new OrderExportService.ExportCommand(null, null, "CSV",
                        List.of(refunded.orderId(), good.orderId()), false));
        assertEquals(1, mixed.orderCount());
        assertEquals(1, mixed.skipped().size(), "mixed batch must explain the skip");
        assertEquals(refunded.orderId(), mixed.skipped().get(0).orderId());
        assertEquals("REFUND_EXISTS", mixed.skipped().get(0).code());
        assertTrue(csv(mixed).contains(good.orderNo()));
        assertFalse(csv(mixed).contains(refunded.orderNo()));
        assertEquals(1, f.jdbc().queryForObject(
                "SELECT order_count FROM order_export_batch WHERE id=?", Integer.class, mixed.batchId()));
        assertEquals(1, itemCount(f, good.orderId()));
        assertEquals(0, itemCount(f, refunded.orderId()));
        assertTrue(guardResult(f, refunded.orderNo()).startsWith("BLOCKED"));
        assertEquals("PASS", guardResult(f, good.orderNo()));
    }

    @Test
    void activeAftersaleExcludedAndReexportDoesNotBypass() {
        Fixture f = fixture();
        var order = paidOrder(f, "ex-order-00000003");
        var file = f.exports().export(f.merchantId(), f.actorId(),
                new OrderExportService.ExportCommand(null, null, "CSV", List.of(order.orderId()), false));
        assertEquals(1, file.orderCount());
        f.jdbc().update("""
                INSERT INTO aftersale_case(merchant_id,order_id,customer_id,case_type,status,reason,amount)
                VALUES(?,?,?,'REFUND_ONLY','PENDING','导出测试售后',100.00)""",
                f.merchantId(), order.orderId(), f.customerId());
        assertEquals(0, f.exports().pool(f.merchantId(), null, null, true, 1, 20).total(),
                "active-aftersale order leaves even the include-exported pool");
        LocalDate paidDate = f.jdbc().queryForObject(
                "SELECT DATE(paid_at) FROM sales_order WHERE id=?", LocalDate.class, order.orderId());
        assertExportEmpty(f, new OrderExportService.ExportCommand(paidDate, null, "CSV", null, true));
        assertExportEmpty(f, new OrderExportService.ExportCommand(
                null, null, "CSV", List.of(order.orderId()), true));
        assertEquals(1, batchCount(f));
        assertEquals(1, itemCount(f, order.orderId()));
    }

    @Test
    void shareAftersaleExcludedEvenWhenNetStillCovers() {
        Fixture f = fixture();
        var order = paidOrder(f, "ex-order-00000004");
        // Net 200 - 100 AFTERSALE = 100 = payable, so a pure net check would
        // pass; the explicit share-aftersale block must still exclude it.
        convertToShare(f, order, "EXCODE000004", "200.00", "100.00", "AFTERSALE");
        assertEquals(0, f.exports().pool(f.merchantId(), null, "SHARE", false, 1, 20).total());
        assertExportEmpty(f, new OrderExportService.ExportCommand(null, "SHARE", "CSV", null, false));
        assertExportEmpty(f, new OrderExportService.ExportCommand(
                null, null, "CSV", List.of(order.orderId()), true));
        assertEquals(0, batchCount(f));
    }

    @Test
    void sharePriceDiffNetCoverRetainedCsvAndXlsx() throws Exception {
        Fixture f = fixture();
        var order = paidOrder(f, "ex-order-00000005");
        // Prepaid 105, review approved 100, PRICE_DIFF refund 5: net covers.
        convertToShare(f, order, "EXCODE000005", "105.00", "5.00", "PRICE_DIFF");
        assertEquals(1, f.exports().pool(f.merchantId(), null, "SHARE", false, 1, 20).total());
        assertEquals(0, f.exports().pool(f.merchantId(), null, "NORMAL", false, 1, 20).total());
        var xlsx = f.exports().export(f.merchantId(), f.actorId(),
                new OrderExportService.ExportCommand(null, "SHARE", "XLSX", null, false));
        assertEquals(1, xlsx.orderCount());
        assertTrue(xlsxSheet(xlsx).contains(order.orderNo()));
        assertEquals(1, itemCount(f, order.orderId()));
        var csv = f.exports().export(f.merchantId(), f.actorId(),
                new OrderExportService.ExportCommand(null, null, "CSV", List.of(order.orderId()), true));
        assertTrue(csv(csv).contains(order.orderNo()));
        assertEquals("PASS", guardResult(f, order.orderNo()));
    }

    @Test
    void normalPartialRefundConservativelyExcluded() {
        Fixture f = fixture();
        var order = paidOrder(f, "ex-order-00000006");
        // A normal-channel small refund is not a share price-diff: the
        // internal guard blocks on any refund row, export must too.
        insertRefund(f, order.orderId(), "5.00", "SUCCESS", "EXREFUND0000000000000000000006");
        assertEquals(0, f.exports().pool(f.merchantId(), null, null, false, 1, 20).total());
        assertExportEmpty(f, new OrderExportService.ExportCommand(
                null, null, "CSV", List.of(order.orderId()), false));
        assertTrue(guardResult(f, order.orderNo()).startsWith("BLOCKED"));
        assertEquals(0, batchCount(f));
    }

    @Test
    void duplicatePaymentF12StateExcluded() {
        Fixture f = fixture();
        var cleared = paidOrder(f, "ex-order-00000007");
        var reviewing = paidOrder(f, "ex-order-00000008");
        // F12 end state: second successful payment, paid 200 vs payable 100,
        // review reason silently cleared, order back to PAID/UNFULFILLED.
        for (var o : List.of(cleared, reviewing)) {
            f.jdbc().update("""
                    INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,attempt_no,out_trade_no,amount,currency,status,transaction_id)
                    VALUES(?,?,?,'WECHAT',2,?,100.00,'CNY','SUCCESS',?)""",
                    f.merchantId(), o.orderId(), f.customerId(),
                    String.format("EXDUP%027d", o.orderId()),
                    String.format("4200000000000000000000009%07d", o.orderId()));
            f.jdbc().update("UPDATE sales_order SET paid_amount=200.00 WHERE id=?", o.orderId());
        }
        f.jdbc().update("UPDATE sales_order SET payment_review_reason='同一订单出现多笔成功支付，请核实并处理重复收款' WHERE id=?",
                reviewing.orderId());
        assertEquals(0, f.exports().pool(f.merchantId(), null, null, false, 1, 20).total());
        assertExportEmpty(f, new OrderExportService.ExportCommand(
                null, null, "CSV", List.of(cleared.orderId(), reviewing.orderId()), true));
        assertEquals(0, batchCount(f));
    }

    @Test
    void shippedAndMultiAndCrossMerchantExcluded() {
        Fixture f = fixture();
        var shipped = paidOrder(f, "ex-order-00000009");
        var multi = paidOrder(f, "ex-order-00000010");
        f.jdbc().update("UPDATE sales_order SET fulfillment_status='SHIPPED' WHERE id=?", shipped.orderId());
        f.jdbc().update("UPDATE sales_order SET fulfillment_mode='MULTI' WHERE id=?", multi.orderId());
        assertEquals(0, f.exports().pool(f.merchantId(), null, null, false, 1, 20).total());
        assertExportEmpty(f, new OrderExportService.ExportCommand(
                null, null, "CSV", List.of(shipped.orderId(), multi.orderId()), true));

        f.jdbc().update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('export-it-2','另一商家')");
        long other = f.jdbc().queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code='export-it-2'", Long.class);
        var good = paidOrder(f, "ex-order-00000011");
        assertEquals(0, f.exports().pool(other, null, null, false, 1, 20).total());
        BusinessException e = assertThrows(BusinessException.class, () -> f.exports().export(
                other, f.actorId(), new OrderExportService.ExportCommand(
                        null, null, "CSV", List.of(good.orderId()), false)));
        assertEquals("ORDER_EXPORT_EMPTY", e.getCode());
        assertEquals(0, f.jdbc().queryForObject(
                "SELECT COUNT(*) FROM order_export_batch WHERE merchant_id=?", Integer.class, other));
        // still exportable by its own merchant afterwards
        assertEquals(1, f.exports().export(f.merchantId(), f.actorId(),
                new OrderExportService.ExportCommand(null, null, "CSV", List.of(good.orderId()), false))
                .orderCount());
    }

    @Test
    void authorizedReexportStillWorks() {
        Fixture f = fixture();
        var order = paidOrder(f, "ex-order-00000012");
        assertEquals(1, f.exports().export(f.merchantId(), f.actorId(),
                new OrderExportService.ExportCommand(null, null, "CSV", List.of(order.orderId()), false))
                .orderCount());
        assertEquals(0, f.exports().pool(f.merchantId(), null, null, false, 1, 20).total());
        assertEquals(1, f.exports().pool(f.merchantId(), null, null, true, 1, 20).total());
        assertExportEmpty(f, new OrderExportService.ExportCommand(
                null, null, "CSV", List.of(order.orderId()), false));
        var again = f.exports().export(f.merchantId(), f.actorId(),
                new OrderExportService.ExportCommand(null, null, "CSV", List.of(order.orderId()), true));
        assertEquals(1, again.orderCount());
        assertEquals(2, batchCount(f));
        assertEquals(2, itemCount(f, order.orderId()));
    }

    // ---------------- F02: concurrency / stale candidate ----------------

    private Connection lockHolder(long orderId) throws Exception {
        Connection c = DriverManager.getConnection(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        c.setAutoCommit(false);
        try (var ps = c.prepareStatement("SELECT id FROM sales_order WHERE id=? FOR UPDATE")) {
            ps.setLong(1, orderId);
            try (var rs = ps.executeQuery()) { assertTrue(rs.next()); }
        }
        return c;
    }

    /** Waits until {@code expected} transactions are in LOCK WAIT (sync point). */
    private void awaitLockWaits(int expected) throws Exception {
        try (Connection root = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", "test")) {
            long deadline = System.currentTimeMillis() + 30_000;
            while (System.currentTimeMillis() < deadline) {
                try (var st = root.createStatement();
                     var rs = st.executeQuery(
                             "SELECT COUNT(*) FROM information_schema.innodb_trx WHERE trx_state='LOCK WAIT'")) {
                    rs.next();
                    if (rs.getInt(1) >= expected) return;
                }
                Thread.sleep(100);
            }
        }
        fail("export transaction(s) never reached the order-row lock wait");
    }

    @Test
    void concurrentNonReexportsOnlyOneClaims() throws Exception {
        Fixture f = fixture();
        var order = paidOrder(f, "ex-order-00000013");
        String isolation = f.jdbc().queryForObject("SELECT @@transaction_isolation", String.class);
        // Hold the order row so both exports read their candidate first and
        // queue on the lock; then release. Deterministic interleaving.
        try (Connection holder = lockHolder(order.orderId())) {
            var pool = Executors.newFixedThreadPool(2);
            Callable<String> task = () -> {
                try {
                    var file = f.exports().export(f.merchantId(), f.actorId(),
                            new OrderExportService.ExportCommand(null, null, "CSV",
                                    List.of(order.orderId()), false));
                    return "OK:" + file.orderCount() + ":" + file.batchNo();
                } catch (BusinessException e) {
                    return "ERR:" + e.getCode();
                }
            };
            Future<String> a = pool.submit(task);
            Future<String> b = pool.submit(task);
            awaitLockWaits(2);
            holder.commit();
            List<String> results = List.of(a.get(), b.get());
            pool.shutdownNow();
            System.out.println("EXPORT-IT concurrent isolation=" + isolation + " results=" + results);
            assertEquals(1, results.stream().filter(r -> r.startsWith("OK")).count(),
                    "exactly one concurrent non-reexport may claim the order: " + results);
            assertEquals(1, results.stream().filter(r -> r.equals("ERR:ORDER_EXPORT_EMPTY")).count());
        }
        assertEquals(1, batchCount(f));
        assertEquals(1, itemCount(f, order.orderId()));
    }

    @Test
    void candidateReadThenRefundCommitIsExcluded() throws Exception {
        Fixture f = fixture();
        var order = paidOrder(f, "ex-order-00000014");
        long paymentId = f.jdbc().queryForObject(
                "SELECT id FROM payment_transaction WHERE merchant_id=? AND order_id=?",
                Long.class, f.merchantId(), order.orderId());
        try (Connection holder = lockHolder(order.orderId())) {
            // Refund lands in the holder transaction, still uncommitted while
            // the export reads its (eligible) candidate and queues on the lock.
            try (var ps = holder.prepareStatement("""
                    INSERT INTO payment_refund(merchant_id,payment_id,operator_id,idempotency_key,out_refund_no,amount,reason,status)
                    VALUES(?,?,?,?,?,'100.00','候选后退款','SUCCESS')""")) {
                ps.setLong(1, f.merchantId());
                ps.setLong(2, paymentId);
                ps.setLong(3, f.actorId());
                ps.setString(4, "ex-race-refund-14");
                ps.setString(5, "EXREFUND0000000000000000000014");
                ps.executeUpdate();
            }
            var pool = Executors.newSingleThreadExecutor();
            Future<String> future = pool.submit(() -> {
                try {
                    var file = f.exports().export(f.merchantId(), f.actorId(),
                            new OrderExportService.ExportCommand(null, null, "CSV",
                                    List.of(order.orderId()), false));
                    return "OK:" + file.orderCount();
                } catch (BusinessException e) {
                    return "ERR:" + e.getCode();
                }
            });
            awaitLockWaits(1);
            holder.commit();
            String result = future.get();
            pool.shutdownNow();
            assertEquals("ERR:ORDER_EXPORT_EMPTY", result,
                    "refund committed after candidate read must be revalidated under the lock");
        }
        assertEquals(0, batchCount(f));
        assertEquals(0, itemCount(f, order.orderId()));
    }

    @Test
    void candidateReadThenShippedCommitIsExcluded() throws Exception {
        Fixture f = fixture();
        var order = paidOrder(f, "ex-order-00000015");
        try (Connection holder = lockHolder(order.orderId())) {
            try (var ps = holder.prepareStatement(
                    "UPDATE sales_order SET fulfillment_status='SHIPPED' WHERE id=?")) {
                ps.setLong(1, order.orderId());
                ps.executeUpdate();
            }
            var pool = Executors.newSingleThreadExecutor();
            Future<String> future = pool.submit(() -> {
                try {
                    var file = f.exports().export(f.merchantId(), f.actorId(),
                            new OrderExportService.ExportCommand(null, null, "CSV",
                                    List.of(order.orderId()), false));
                    return "OK:" + file.orderCount();
                } catch (BusinessException e) {
                    return "ERR:" + e.getCode();
                }
            });
            awaitLockWaits(1);
            holder.commit();
            assertEquals("ERR:ORDER_EXPORT_EMPTY", future.get(),
                    "shipment committed after candidate read must be revalidated under the lock");
            pool.shutdownNow();
        }
        assertEquals(0, batchCount(f));
        assertEquals(0, itemCount(f, order.orderId()));
    }

    // ---------------- v2: explicit null ids / bounded skipped reporting ----------------

    @Test
    void explicitNullOrderIdRejectedBeforeAnyBatch() {
        Fixture f = fixture();
        var good = paidOrder(f, "ex-order-00000016");
        // [null] must not degrade into the date pool, and [valid, null] must
        // not silently export just the valid one: an explicit list containing
        // null is rejected before the transaction, writing no batch.
        for (List<Long> ids : List.of(
                Arrays.asList((Long) null),
                Arrays.asList(good.orderId(), null),
                Arrays.asList(null, good.orderId()))) {
            BusinessException e = assertThrows(BusinessException.class,
                    () -> f.exports().export(f.merchantId(), f.actorId(),
                            new OrderExportService.ExportCommand(
                                    LocalDate.now(), null, "CSV", ids, false)),
                    "explicit ids containing null must be rejected: " + ids);
            assertEquals("ORDER_EXPORT_ORDER_IDS_INVALID", e.getCode(), e.getMessage());
            assertEquals(0, batchCount(f), "rejected null list must write no batch");
            assertEquals(0, itemCount(f, good.orderId()));
        }
        // The agreed empty list still means the date pool, and a clean
        // explicit list / authorised re-export still work afterwards.
        LocalDate paidDate = f.jdbc().queryForObject(
                "SELECT DATE(paid_at) FROM sales_order WHERE id=?", LocalDate.class, good.orderId());
        var byDate = f.exports().export(f.merchantId(), f.actorId(),
                new OrderExportService.ExportCommand(paidDate, null, "CSV", List.of(), false));
        assertEquals(1, byDate.orderCount());
        assertTrue(csv(byDate).contains(good.orderNo()));
        var reexport = f.exports().export(f.merchantId(), f.actorId(),
                new OrderExportService.ExportCommand(null, null, "CSV",
                        List.of(good.orderId()), true));
        assertEquals(1, reexport.orderCount());
        assertEquals(2, batchCount(f));
    }

    @Test
    void oneSuccess999SkippedHeaderAndLogBounded() {
        Fixture f = fixture();
        var good = paidOrder(f, "ex-order-00000017");
        // 999 shipped clones: explicit 1000-id request, 1 claimable.
        List<Object[]> clones = new ArrayList<>();
        for (int i = 0; i < 999; i++)
            clones.add(new Object[]{String.format("EXSKIP%06d", i),
                    "ex-skip-" + i, good.orderId()});
        f.jdbc().batchUpdate("""
                INSERT INTO sales_order(merchant_id,order_no,customer_id,address_id,warehouse_id,
                  idempotency_key,order_status,payment_status,fulfillment_status,fulfillment_mode,
                  source,item_amount,shipping_fee,payable_amount,paid_amount,
                  recipient_name_snapshot,recipient_phone_snapshot,address_snapshot,
                  created_at,payment_deadline_at,paid_at)
                SELECT merchant_id,?,customer_id,address_id,warehouse_id,?,
                  'PAID','PAID','SHIPPED',fulfillment_mode,source,item_amount,shipping_fee,
                  payable_amount,paid_amount,recipient_name_snapshot,recipient_phone_snapshot,
                  address_snapshot,created_at,payment_deadline_at,paid_at
                FROM sales_order WHERE id=?""", clones);
        List<Long> ids = new ArrayList<>();
        ids.add(good.orderId());
        ids.addAll(f.jdbc().queryForList(
                "SELECT id FROM sales_order WHERE merchant_id=? AND order_no LIKE 'EXSKIP%' ORDER BY id",
                Long.class, f.merchantId()));
        assertEquals(1000, ids.size());

        var controller = new AdminOrderExportController(f.exports());
        var principal = new StaffPrincipal(f.actorId(), f.merchantId(), "actor", "actor",
                List.of(), List.of("ORDER_EXPORT"));
        var response = controller.export(principal,
                new AdminOrderExportController.ExportRequest(null, null, "CSV", ids, false));
        assertEquals("1", response.getHeaders().getFirst("X-Export-Order-Count"));
        assertEquals("999", response.getHeaders().getFirst("X-Export-Skipped-Count"));
        assertEquals("1", response.getHeaders().getFirst("X-Export-Skipped-Truncated"));
        String header = response.getHeaders().getFirst("X-Export-Skipped");
        assertNotNull(header);
        int headerBytes = header.getBytes(StandardCharsets.UTF_8).length;
        System.out.println("EXPORT-IT skipped header bytes=" + headerBytes + " value=" + header);
        assertTrue(headerBytes <= 1024,
                "X-Export-Skipped must stay within the 1024-byte cap, was " + headerBytes);
        assertTrue(header.contains("total=999"), header);
        assertTrue(header.contains("ALREADY_SHIPPED=999"), header);
        assertTrue(header.contains("truncated=1"), header);
        assertEquals(1, batchCount(f));
        assertEquals(1, itemCount(f, good.orderId()));
        String description = f.jdbc().queryForObject("""
                SELECT description FROM sys_operation_log
                WHERE merchant_id=? AND module='ORDER_EXPORT' ORDER BY id DESC LIMIT 1""",
                String.class, f.merchantId());
        System.out.println("EXPORT-IT skipped log chars=" + description.length()
                + " value=" + description);
        assertTrue(description.length() <= 255, description);
        assertTrue(description.contains("跳过999单"), description);
        // v3: the log carries short reason names, never the long codes, so
        // the per-reason counts cannot be hard-cut inside a code name.
        assertTrue(description.contains("已发货×999"), description);
        assertFalse(description.contains("ALREADY_SHIPPED"), description);
        assertTrue(description.contains("截断"), description);
    }

    @Test
    void normalSplit60Plus40ExcludedShareTopUpRetained() {
        Fixture f = fixture();
        // Normal channel 60 + 40: two SUCCESS payments, neither equals the
        // payable. The strict guard (exactly one SUCCESS = payable) blocks
        // fulfilment, so the export pool stays 0 for it (Issue #94 combo:
        // do not relax the normal-order guard to make split payments pass).
        var normal = paidOrder(f, "ex-order-00000018");
        f.jdbc().update("UPDATE payment_transaction SET amount=60.00 WHERE order_id=?",
                normal.orderId());
        f.jdbc().update("""
                INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,
                  attempt_no,out_trade_no,amount,currency,status,transaction_id)
                VALUES(?,?,?,'WECHAT',2,?,40.00,'CNY','SUCCESS',?)""",
                f.merchantId(), normal.orderId(), f.customerId(),
                String.format("EXSPLIT%025d", normal.orderId()),
                String.format("4200000000000000000000008%07d", normal.orderId()));
        assertEquals(0, f.exports().pool(f.merchantId(), null, null, false, 1, 20).total(),
                "normal 60+40 split payment must stay out of the pool");
        assertExportEmpty(f, new OrderExportService.ExportCommand(
                null, null, "CSV", List.of(normal.orderId()), true));
        assertTrue(guardResult(f, normal.orderNo()).startsWith("BLOCKED"));

        // Share channel 60 prepaid + 40 PRICE_DIFF top-up is the legitimate
        // split: net covers the payable and the order stays exportable.
        var share = paidOrder(f, "ex-order-00000019");
        convertToShare(f, share, "EXCODE000019", "60.00", null, null);
        long shareOrderId = f.jdbc().queryForObject(
                "SELECT id FROM share_order WHERE merchant_id=? AND sales_order_id=?",
                Long.class, f.merchantId(), share.orderId());
        f.jdbc().update("""
                INSERT INTO share_payment_transaction(merchant_id,share_order_id,customer_id,
                  purpose,attempt_no,out_trade_no,amount,status,transaction_id)
                VALUES(?,?,?,'PRICE_DIFF',2,?,40.00,'SUCCESS',?)""",
                f.merchantId(), shareOrderId, f.customerId(),
                "EXSHARETOPUP00000000000000000019",
                "42000000000000000000000010000019");
        assertEquals(1, f.exports().pool(f.merchantId(), null, "SHARE", false, 1, 20).total());
        var file = f.exports().export(f.merchantId(), f.actorId(),
                new OrderExportService.ExportCommand(null, null, "CSV",
                        List.of(share.orderId()), false));
        assertEquals(1, file.orderCount());
        assertTrue(csv(file).contains(share.orderNo()));
        assertEquals("PASS", guardResult(f, share.orderNo()));
    }

    // ---------------- v3: multi-reason skipped log must not hard-cut counts ----------------

    /** All 13 skip codes the export can actually produce, in cycle order. */
    private static final List<String> ALL_SKIP_CODES = List.of(
            "ORDER_NOT_FOUND", "MULTI_WAREHOUSE", "ORDER_NOT_PAID", "ALREADY_SHIPPED",
            "PAYMENT_REVIEW", "PAYMENT_AMOUNT_MISMATCH", "ACTIVE_AFTERSALE",
            "SHARE_AFTERSALE_REFUND", "SHARE_PAYMENT_NOT_COVERED",
            "DUPLICATE_OR_UNCERTAIN_PAYMENT", "REFUND_EXISTS",
            "RESERVATION_INCOMPLETE", "ALREADY_EXPORTED");

    /** Short log names for the codes above (must match OrderExportService). */
    private static final Map<String, String> SKIP_SHORT_NAMES = Map.ofEntries(
            Map.entry("ORDER_NOT_FOUND", "不存在"),
            Map.entry("MULTI_WAREHOUSE", "多仓"),
            Map.entry("ORDER_NOT_PAID", "未付款"),
            Map.entry("ALREADY_SHIPPED", "已发货"),
            Map.entry("PAYMENT_REVIEW", "待核实"),
            Map.entry("PAYMENT_AMOUNT_MISMATCH", "金额不符"),
            Map.entry("ACTIVE_AFTERSALE", "有效售后"),
            Map.entry("SHARE_AFTERSALE_REFUND", "分享售后退"),
            Map.entry("SHARE_PAYMENT_NOT_COVERED", "分享未覆盖"),
            Map.entry("DUPLICATE_OR_UNCERTAIN_PAYMENT", "重复收款"),
            Map.entry("REFUND_EXISTS", "有退款"),
            Map.entry("RESERVATION_INCOMPLETE", "扣减不全"),
            Map.entry("ALREADY_EXPORTED", "已导出"));

    private record MixedBatch(Fixture f, long goodId, List<Long> ids,
                              Map<String, Integer> expected) {}

    /**
     * One claimable order plus 999 skipped orders cycling through
     * {@code codes}. Each clone is mutated into exactly the state that
     * produces its code in the locked revalidation, so the expected
     * per-reason counts are known before the export runs.
     */
    private MixedBatch mixedBatch(List<String> codes, String key) {
        Fixture f = fixture();
        var good = paidOrder(f, key);
        Map<String, Integer> expected = new LinkedHashMap<>();
        Map<String, List<long[]>> byCode = new LinkedHashMap<>(); // code -> {cloneId, i}
        List<Object[]> clones = new ArrayList<>();
        for (int i = 0; i < 999; i++) {
            String code = codes.get(i % codes.size());
            expected.merge(code, 1, Integer::sum);
            byCode.computeIfAbsent(code, c -> new ArrayList<>());
            if (!"ORDER_NOT_FOUND".equals(code))
                clones.add(new Object[]{String.format("EXMIX%06d", i), "ex-mix-" + i,
                        good.orderId()});
        }
        f.jdbc().batchUpdate("""
                INSERT INTO sales_order(merchant_id,order_no,customer_id,address_id,warehouse_id,
                  idempotency_key,order_status,payment_status,fulfillment_status,fulfillment_mode,
                  source,item_amount,shipping_fee,payable_amount,paid_amount,
                  recipient_name_snapshot,recipient_phone_snapshot,address_snapshot,
                  created_at,payment_deadline_at,paid_at)
                SELECT merchant_id,?,customer_id,address_id,warehouse_id,?,
                  'PAID','PAID','UNFULFILLED','SINGLE',source,item_amount,shipping_fee,
                  payable_amount,paid_amount,recipient_name_snapshot,recipient_phone_snapshot,
                  address_snapshot,created_at,payment_deadline_at,paid_at
                FROM sales_order WHERE id=?""", clones);
        Map<String, Long> idByOrderNo = new LinkedHashMap<>();
        f.jdbc().query("SELECT id,order_no FROM sales_order WHERE merchant_id=? "
                        + "AND order_no LIKE 'EXMIX%'",
                (org.springframework.jdbc.core.RowCallbackHandler) r ->
                        idByOrderNo.put(r.getString(2), r.getLong(1)), f.merchantId());
        List<Long> ids = new ArrayList<>();
        ids.add(good.orderId());
        for (int i = 0; i < 999; i++) {
            String code = codes.get(i % codes.size());
            long id = "ORDER_NOT_FOUND".equals(code)
                    ? 900_000_000L + i
                    : idByOrderNo.get(String.format("EXMIX%06d", i));
            ids.add(id);
            byCode.get(code).add(new long[]{id, i});
        }
        assertEquals(1000, ids.size());

        // Sales-order-field-only reasons.
        updateClones(f, byCode.get("MULTI_WAREHOUSE"),
                "UPDATE sales_order SET fulfillment_mode='MULTI' WHERE id IN (%s)");
        updateClones(f, byCode.get("ORDER_NOT_PAID"),
                "UPDATE sales_order SET order_status='PENDING_PAYMENT',"
                        + "payment_status='UNPAID' WHERE id IN (%s)");
        updateClones(f, byCode.get("ALREADY_SHIPPED"),
                "UPDATE sales_order SET fulfillment_status='SHIPPED' WHERE id IN (%s)");
        updateClones(f, byCode.get("PAYMENT_REVIEW"),
                "UPDATE sales_order SET payment_review_reason='收款待核实' WHERE id IN (%s)");
        updateClones(f, byCode.get("PAYMENT_AMOUNT_MISMATCH"),
                "UPDATE sales_order SET paid_amount=200.00 WHERE id IN (%s)");

        // Active aftersale rows.
        if (byCode.containsKey("ACTIVE_AFTERSALE")) {
            List<Object[]> rows = new ArrayList<>();
            for (long[] e : byCode.get("ACTIVE_AFTERSALE"))
                rows.add(new Object[]{f.merchantId(), e[0], f.customerId()});
            f.jdbc().batchUpdate("""
                    INSERT INTO aftersale_case(merchant_id,order_id,customer_id,case_type,status,reason,amount)
                    VALUES(?,?,?,'REFUND_ONLY','PENDING','导出测试售后',100.00)""", rows);
        }

        // Share aftersale refund: share order + prepayment + AFTERSALE refund.
        if (byCode.containsKey("SHARE_AFTERSALE_REFUND")) {
            f.jdbc().update("INSERT INTO share_link(merchant_id,product_id,share_code,created_by) "
                    + "VALUES(?,?,?,?)", f.merchantId(), f.productId(), "EXMIXLINK000", f.actorId());
            long linkId = f.jdbc().queryForObject(
                    "SELECT id FROM share_link WHERE share_code='EXMIXLINK000'", Long.class);
            List<Object[]> shareOrders = new ArrayList<>();
            for (long[] e : byCode.get("SHARE_AFTERSALE_REFUND"))
                shareOrders.add(new Object[]{f.merchantId(), linkId, f.customerId(),
                        f.productId(), f.skuId(), "ex-mix-share-" + e[1], e[0],
                        String.format("EXMIX%06d", e[1])});
            f.jdbc().batchUpdate("""
                    INSERT INTO share_order(merchant_id,share_link_id,customer_id,product_id,sku_id,quantity,
                      amount_input,amount_approved,freight,address_snapshot,status,idempotency_key,
                      sales_order_id,sales_order_no)
                    VALUES(?,?,?,?,?,1,100.00,100.00,0.00,'{}','PAID',?,?,?)""", shareOrders);
            Map<Long, Long> shareIdBySales = new LinkedHashMap<>();
            f.jdbc().query("SELECT id,sales_order_id FROM share_order WHERE merchant_id=?",
                    (org.springframework.jdbc.core.RowCallbackHandler) r ->
                            shareIdBySales.put(r.getLong(2), r.getLong(1)), f.merchantId());
            List<Object[]> sharePays = new ArrayList<>();
            for (long[] e : byCode.get("SHARE_AFTERSALE_REFUND"))
                sharePays.add(new Object[]{f.merchantId(), shareIdBySales.get(e[0]),
                        f.customerId(), String.format("EXMIXSP%025d", e[1]),
                        String.format("4200000000000000000000001%07d", e[1])});
            f.jdbc().batchUpdate("""
                    INSERT INTO share_payment_transaction(merchant_id,share_order_id,customer_id,purpose,
                      attempt_no,out_trade_no,amount,status,transaction_id)
                    VALUES(?,?,?,'INITIAL',1,?,200.00,'SUCCESS',?)""", sharePays);
            Map<Long, Long> sharePayIdByShare = new LinkedHashMap<>();
            f.jdbc().query("SELECT id,share_order_id FROM share_payment_transaction "
                            + "WHERE merchant_id=?",
                    (org.springframework.jdbc.core.RowCallbackHandler) r ->
                            sharePayIdByShare.put(r.getLong(2), r.getLong(1)), f.merchantId());
            List<Object[]> shareRefunds = new ArrayList<>();
            for (long[] e : byCode.get("SHARE_AFTERSALE_REFUND")) {
                long shareId = shareIdBySales.get(e[0]);
                shareRefunds.add(new Object[]{f.merchantId(), shareId,
                        sharePayIdByShare.get(shareId),
                        String.format("EXMIXSR%025d", e[1])});
            }
            f.jdbc().batchUpdate("""
                    INSERT INTO share_payment_refund(merchant_id,share_order_id,share_payment_id,
                      out_refund_no,amount,reason,status,refund_type)
                    VALUES(?,?,?,?,100.00,'分享售后退款','SUCCESS','AFTERSALE')""", shareRefunds);
        }

        // SHARE_PAYMENT_NOT_COVERED clones need nothing: no payment rows and
        // no share order, so the share-coverage check fails as designed.

        // Payment-row reasons. DUPLICATE: one SUCCESS of 60 != payable 100.
        // The rest get exactly one SUCCESS of 100 so they pass the payment
        // check and fail on their own later check.
        List<Object[]> payments = new ArrayList<>();
        for (Map.Entry<String, String> spec : Map.of(
                "DUPLICATE_OR_UNCERTAIN_PAYMENT", "60.00",
                "REFUND_EXISTS", "100.00",
                "RESERVATION_INCOMPLETE", "100.00",
                "ALREADY_EXPORTED", "100.00").entrySet()) {
            if (!byCode.containsKey(spec.getKey())) continue;
            for (long[] e : byCode.get(spec.getKey()))
                payments.add(new Object[]{f.merchantId(), e[0], f.customerId(),
                        String.format("EXMIXPT%025d", e[1]),
                        new BigDecimal(spec.getValue())});
        }
        if (!payments.isEmpty())
            f.jdbc().batchUpdate("""
                    INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,
                      attempt_no,out_trade_no,amount,currency,status)
                    VALUES(?,?,?,'WECHAT',1,?,?,'CNY','SUCCESS')""", payments);

        if (byCode.containsKey("REFUND_EXISTS")) {
            Map<Long, Long> paymentIdByOrder = new LinkedHashMap<>();
            f.jdbc().query("SELECT id,order_id FROM payment_transaction WHERE merchant_id=?",
                    (org.springframework.jdbc.core.RowCallbackHandler) r ->
                            paymentIdByOrder.put(r.getLong(2), r.getLong(1)), f.merchantId());
            List<Object[]> refunds = new ArrayList<>();
            for (long[] e : byCode.get("REFUND_EXISTS"))
                refunds.add(new Object[]{f.merchantId(), paymentIdByOrder.get(e[0]),
                        f.actorId(), "ex-mix-refund-" + e[1],
                        String.format("EXMIXRF%025d", e[1])});
            f.jdbc().batchUpdate("""
                    INSERT INTO payment_refund(merchant_id,payment_id,operator_id,idempotency_key,
                      out_refund_no,amount,reason,status)
                    VALUES(?,?,?,?,?,5.00,'导出测试退款','SUCCESS')""", refunds);
        }

        // RESERVATION_INCOMPLETE clones have no items/reservations at all.

        // ALREADY_EXPORTED clones are fully eligible (item + DEDUCTED
        // reservation copied from the good order) but already in a batch.
        if (byCode.containsKey("ALREADY_EXPORTED")) {
            List<Object[]> items = new ArrayList<>();
            for (long[] e : byCode.get("ALREADY_EXPORTED"))
                items.add(new Object[]{e[0], good.orderId()});
            f.jdbc().batchUpdate("""
                    INSERT INTO sales_order_item(merchant_id,order_id,product_id,sku_id,
                      product_name_snapshot,style_code_snapshot,sku_code_snapshot,
                      specification_snapshot,unit_price,quantity,line_amount,
                      price_source_snapshot,price_quote_snapshot)
                    SELECT merchant_id,?,product_id,sku_id,product_name_snapshot,
                      style_code_snapshot,sku_code_snapshot,specification_snapshot,
                      unit_price,quantity,line_amount,price_source_snapshot,
                      price_quote_snapshot
                    FROM sales_order_item WHERE order_id=?""", items);
            Map<Long, Long> itemIdByOrder = new LinkedHashMap<>();
            f.jdbc().query("SELECT id,order_id FROM sales_order_item WHERE merchant_id=?",
                    (org.springframework.jdbc.core.RowCallbackHandler) r ->
                            itemIdByOrder.put(r.getLong(2), r.getLong(1)), f.merchantId());
            List<Object[]> reservations = new ArrayList<>();
            for (long[] e : byCode.get("ALREADY_EXPORTED"))
                reservations.add(new Object[]{f.merchantId(), e[0],
                        itemIdByOrder.get(e[0]), f.warehouseId(), f.skuId()});
            f.jdbc().batchUpdate("""
                    INSERT INTO sales_order_item_reservation(merchant_id,order_id,order_item_id,
                      warehouse_id,sku_id,quantity,status)
                    VALUES(?,?,?,?,?,2,'DEDUCTED')""", reservations);
            f.jdbc().update("""
                    INSERT INTO order_export_batch(merchant_id,batch_no,file_format,order_count,
                      reexport,created_by) VALUES(?,'EXMIXPRIOR01','CSV',?,0,?)""",
                    f.merchantId(), byCode.get("ALREADY_EXPORTED").size(), f.actorId());
            long priorBatchId = f.jdbc().queryForObject(
                    "SELECT id FROM order_export_batch WHERE merchant_id=? AND batch_no='EXMIXPRIOR01'",
                    Long.class, f.merchantId());
            List<Object[]> priorItems = new ArrayList<>();
            for (long[] e : byCode.get("ALREADY_EXPORTED"))
                priorItems.add(new Object[]{f.merchantId(), priorBatchId, e[0],
                        String.format("EXMIX%06d", e[1])});
            f.jdbc().batchUpdate("""
                    INSERT INTO order_export_item(merchant_id,batch_id,sales_order_id,order_no)
                    VALUES(?,?,?,?)""", priorItems);
        }
        return new MixedBatch(f, good.orderId(), ids, expected);
    }

    private void updateClones(Fixture f, List<long[]> entries, String sqlTemplate) {
        if (entries == null || entries.isEmpty()) return;
        String placeholders = String.join(",",
                java.util.Collections.nCopies(entries.size(), "?"));
        f.jdbc().update(String.format(sqlTemplate, placeholders),
                entries.stream().map(e -> (Object) e[0]).toArray());
    }

    private void assertMixedExport(MixedBatch b, String format, boolean reexport,
                                   String label) {
        Fixture f = b.f();
        var controller = new AdminOrderExportController(f.exports());
        var principal = new StaffPrincipal(f.actorId(), f.merchantId(), "actor", "actor",
                List.of(), List.of("ORDER_EXPORT"));
        var response = controller.export(principal,
                new AdminOrderExportController.ExportRequest(null, null, format,
                        b.ids(), reexport));
        assertEquals("1", response.getHeaders().getFirst("X-Export-Order-Count"));
        assertEquals("999", response.getHeaders().getFirst("X-Export-Skipped-Count"));
        assertEquals("1", response.getHeaders().getFirst("X-Export-Skipped-Truncated"));
        String header = response.getHeaders().getFirst("X-Export-Skipped");
        assertNotNull(header);
        int headerBytes = header.getBytes(StandardCharsets.UTF_8).length;
        assertTrue(headerBytes <= 1024,
                "X-Export-Skipped must stay within 1024 bytes, was " + headerBytes);
        // Header counts are exact per full code, with explicit truncation.
        String[] segments = header.split(";", -1);
        assertEquals("total=999", segments[0], header);
        Map<String, Integer> headerCounts = new LinkedHashMap<>();
        for (String pair : segments[1].split(","))
            headerCounts.put(pair.substring(0, pair.indexOf('=')),
                    Integer.valueOf(pair.substring(pair.indexOf('=') + 1)));
        assertEquals(b.expected(), headerCounts, header);
        assertEquals("truncated=1", segments[2], header);
        assertEquals(1, itemCount(f, b.goodId()));

        String description = f.jdbc().queryForObject("""
                SELECT description FROM sys_operation_log
                WHERE merchant_id=? AND module='ORDER_EXPORT' ORDER BY id DESC LIMIT 1""",
                String.class, f.merchantId());
        System.out.println("EXPORT-IT " + label + " headerBytes=" + headerBytes
                + " logChars=" + description.length() + " log=" + description);
        assertTrue(description.length() <= 255,
                "log description must fit 255 chars, was " + description.length()
                        + ": " + description);
        assertTrue(description.contains("跳过999单"), description);
        assertTrue(description.contains("共999单"), description);
        assertTrue(description.contains("明细已截断"), description);
        // Every reason's exact count survives under its short name, and no
        // long code (which the old summary hard-cut mid-name) appears.
        b.expected().forEach((code, count) -> {
            assertTrue(description.contains(SKIP_SHORT_NAMES.get(code) + "×" + count),
                    "log must keep " + code + " count " + count + ": " + description);
            assertFalse(description.contains(code),
                    "log must use short names, not " + code + ": " + description);
        });
        // Detail after the truncation marker is whole items only.
        int marker = description.indexOf("明细已截断：");
        if (marker >= 0) {
            String detail = description.substring(marker + "明细已截断：".length());
            assertFalse(detail.isBlank(), description);
            for (String item : detail.split("；"))
                assertTrue(item.matches("(#\\d+|EXMIX\\d+)：\\S+"),
                        "detail item must be whole, not hard-cut: '" + item
                                + "' in " + description);
        }
    }

    @Test
    void oneSuccess999SkippedAll13ReasonsLogCountsIntact() {
        // Codex #95 v3 case: 1 success + 999 skipped cycling all 13 actual
        // skip codes, CSV non-reexport. The log prefix leaves 211 chars;
        // the v2 summary spent them on long code names and substring-cut
        // the counts at DUPLICATE_, losing later counts and the marker.
        MixedBatch b = mixedBatch(ALL_SKIP_CODES, "ex-order-00000020");
        assertEquals(13, b.expected().size());
        assertMixedExport(b, "CSV", false, "13reasons-csv");
        // Prior batch (already-exported clones) + the new 1-order batch.
        assertEquals(2, batchCount(b.f()));
    }

    @Test
    void oneSuccess999SkippedLongestLogPrefixCountsIntact() {
        // Longest log prefix: XLSX + reexport leaves only 204 of the 255
        // chars for the summary. ALREADY_EXPORTED cannot skip under
        // reexport, so the 999 cycle the other 12 codes.
        List<String> codes = ALL_SKIP_CODES.stream()
                .filter(c -> !"ALREADY_EXPORTED".equals(c)).toList();
        MixedBatch b = mixedBatch(codes, "ex-order-00000021");
        assertEquals(12, b.expected().size());
        assertMixedExport(b, "XLSX", true, "12reasons-xlsx-reexport");
        assertEquals(1, batchCount(b.f()));
    }
}
