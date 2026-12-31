package com.jiejie.fahuo.app.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.service.AdminOrderService;
import com.jiejie.fahuo.app.service.AdminShippingService;
import com.jiejie.fahuo.app.service.ConsumerAddressService;
import com.jiejie.fahuo.app.service.ConsumerOrderService;
import com.jiejie.fahuo.app.service.ConsumerPaymentService;
import com.jiejie.fahuo.app.service.OrderExportService;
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
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V5 D (Issue #99, R09-R12): export skip-code isolation and normal
 * multi-warehouse task recovery against real MySQL 8.4.
 *
 * The pre-existing export tests proved exclusion (pool = 0) but not WHICH
 * rule excluded the order: the duplicate-payment case also tripped the
 * paid/payable amount mismatch, and the share-aftersale case would also
 * fail the share net-coverage check. Here each scenario is constructed so
 * only the named rule can produce the asserted skip code, a clean control
 * order in the same batch still exports, and deleting the named branch
 * would change the code (or export the order) and fail the test.
 *
 * Synthetic data, mock WeChat gateway, isolated Testcontainers MySQL only.
 * Multi-warehouse checkout stays disabled in configuration; the one MULTI
 * order flips the service field in-test, exactly like the F12 suite.
 */
@Testcontainers
class V5DExportAndRecoveryMysqlTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_v5d_it").withUsername("test").withPassword("test")
            .withEnv("MYSQL_ROOT_HOST", "%")
            // Root password is defined by this fixture (not guessed) so the
            // R12 scoped lock-wait probe can read performance_schema.
            .withEnv("MYSQL_ROOT_PASSWORD", "v5d-root-fixture");

    private record Fixture(JdbcTemplate jdbc, long merchantId, long actorId, long customerId,
                           long productId, long skuId, long sku2Id,
                           long warehouseId, long warehouse2Id,
                           ConsumerPrincipal principal, long addressId, long cartId,
                           ConsumerOrderService orders, ConsumerPaymentService payments,
                           OrderExportService exports, TransactionTemplate tx) {}

    private Fixture fixture() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()));
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration")
                .cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration")
                .load().migrate();

        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('v5d-test','V5D测试商家')");
        long merchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code='v5d-test'", Long.class);
        jdbc.update("""
                INSERT INTO sys_staff(merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                VALUES(?,'actor','test-only-hash','actor',1,0,NOW(3))""", merchantId);
        long actorId = jdbc.queryForObject(
                "SELECT id FROM sys_staff WHERE merchant_id=? AND username='actor'", Long.class, merchantId);
        jdbc.update("""
                INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)
                VALUES(?,'KHV5D001','v5d-test-openid','V5D测试客户',1)""", merchantId);
        long customerId = jdbc.queryForObject(
                "SELECT id FROM customer WHERE merchant_id=? AND wx_openid='v5d-test-openid'",
                Long.class, merchantId);
        ConsumerPrincipal principal = new ConsumerPrincipal(customerId, merchantId, "V5D测试客户");
        jdbc.update("""
                INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price,visibility)
                VALUES(?,'V5D-STYLE','V5D测试商品',1,0,50.00,'PUBLIC')""", merchantId);
        long productId = jdbc.queryForObject(
                "SELECT id FROM product WHERE merchant_id=? AND style_code='V5D-STYLE'", Long.class, merchantId);
        jdbc.update("INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status) VALUES(?,?,'V5D-SKU','黑色','M',1)",
                merchantId, productId);
        long skuId = jdbc.queryForObject(
                "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='V5D-SKU'", Long.class, merchantId);
        jdbc.update("INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status) VALUES(?,?,'V5D-SKU2','白色','L',1)",
                merchantId, productId);
        long sku2Id = jdbc.queryForObject(
                "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='V5D-SKU2'", Long.class, merchantId);
        jdbc.update("INSERT INTO warehouse(merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order) VALUES(?,'V5D-WH','V5D一仓',1,1,0)",
                merchantId);
        long warehouseId = jdbc.queryForObject(
                "SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='V5D-WH'", Long.class, merchantId);
        jdbc.update("INSERT INTO warehouse(merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order) VALUES(?,'V5D-WH2','V5D二仓',1,0,1)",
                merchantId);
        long warehouse2Id = jdbc.queryForObject(
                "SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='V5D-WH2'", Long.class, merchantId);
        // SKU only in warehouse 1, SKU2 only in warehouse 2 (MULTI-capable).
        jdbc.update("INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty) VALUES(?,?,?,100,0)",
                merchantId, warehouseId, skuId);
        jdbc.update("INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty) VALUES(?,?,?,0,0)",
                merchantId, warehouse2Id, skuId);
        jdbc.update("INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty) VALUES(?,?,?,0,0)",
                merchantId, warehouseId, sku2Id);
        jdbc.update("INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty) VALUES(?,?,?,100,0)",
                merchantId, warehouse2Id, sku2Id);
        jdbc.update("INSERT INTO merchant_shipping_config(merchant_id,flat_shipping_fee,status) VALUES(?,0.00,1)",
                merchantId);
        jdbc.update("INSERT INTO consumer_cart(merchant_id,customer_id) VALUES(?,?)", merchantId, customerId);
        long cartId = jdbc.queryForObject(
                "SELECT id FROM consumer_cart WHERE merchant_id=? AND customer_id=?", Long.class, merchantId, customerId);

        var manager = new DataSourceTransactionManager(jdbc.getDataSource());
        TransactionTemplate tx = new TransactionTemplate(manager);
        ConsumerAddressService addresses = new ConsumerAddressService(jdbc, "v5d-test");
        var address = tx.execute(s -> addresses.create(principal,
                new ConsumerAddressService.AddressCommand(
                        "李四", "13800138001", "浙江省", "杭州市", "西湖区", "V5D路1号", null, true)));
        ConsumerOrderService orders = new ConsumerOrderService(jdbc,
                new ConsumerPriceQuoteService(jdbc, new SchemeEPricingService(jdbc), "v5d-test"),
                addresses, "v5d-test");
        OperationLogService logs = new OperationLogService(jdbc);
        AdminOrderService adminOrders = new AdminOrderService(jdbc, manager, orders, logs);
        OrderExportService exports = new OrderExportService(jdbc, manager,
                new AdminShippingService(jdbc, manager, adminOrders), logs);
        WechatPayGateway gateway = new WechatPayGateway() {
            @Override public boolean isEnabled() { return true; }
            @Override public String appId() { return "wx-v5d-test"; }
            @Override public String merchantId() { return "1900000001"; }
            @Override public PaymentInvocation createPrepay(String n, int v, String o, String d, String t) {
                throw new UnsupportedOperationException();
            }
            @Override public Transaction query(String n) { throw new UnsupportedOperationException(); }
            @Override public void close(String n) { throw new UnsupportedOperationException(); }
            @Override public Transaction parseNotification(String a, String b, String c, String d, String e, String body) {
                throw new UnsupportedOperationException();
            }
        };
        ConsumerPaymentService payments = new ConsumerPaymentService(
                jdbc, gateway, orders, new ObjectMapper(), manager, "v5d-test");
        return new Fixture(jdbc, merchantId, actorId, customerId, productId, skuId, sku2Id,
                warehouseId, warehouse2Id, principal, address.id(), cartId,
                orders, payments, exports, tx);
    }

    private void setCart(Fixture f, long[][] skuQty) {
        f.jdbc().update("DELETE FROM consumer_cart_item WHERE merchant_id=? AND cart_id=?",
                f.merchantId(), f.cartId());
        for (long[] row : skuQty) {
            f.jdbc().update("INSERT INTO consumer_cart_item(merchant_id,cart_id,sku_id,quantity,is_selected) VALUES(?,?,?,?,1)",
                    f.merchantId(), f.cartId(), row[0], row[1]);
        }
    }

    /** Pending SINGLE order: qty 2 @50 = payable 100.00. */
    private ConsumerOrderService.OrderView createOrder(Fixture f, String key) {
        setCart(f, new long[][]{{f.skuId(), 2}});
        return f.tx().execute(s -> f.orders().createOrder(f.principal(), f.addressId(), key, ""));
    }

    private void insertAttempt(Fixture f, long orderId, int attemptNo, String outTradeNo, String amount) {
        f.jdbc().update("""
                INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,attempt_no,out_trade_no,amount,currency,status)
                VALUES(?,?,?,'WECHAT',?,?,?,'CNY','PREPAY')""",
                f.merchantId(), orderId, f.customerId(), attemptNo, outTradeNo, new BigDecimal(amount));
    }

    private Transaction paidTxn(String outTradeNo, String txnId, int fen) {
        TransactionAmount amount = new TransactionAmount();
        amount.setCurrency("CNY");
        amount.setTotal(fen);
        TransactionPayer payer = new TransactionPayer();
        payer.setOpenid("v5d-test-openid");
        Transaction t = new Transaction();
        t.setAppid("wx-v5d-test");
        t.setMchid("1900000001");
        t.setOutTradeNo(outTradeNo);
        t.setTransactionId(txnId);
        t.setTradeState(Transaction.TradeStateEnum.SUCCESS);
        t.setTradeType(Transaction.TradeTypeEnum.JSAPI);
        t.setAmount(amount);
        t.setPayer(payer);
        t.setSuccessTime(OffsetDateTime.now(ZoneOffset.ofHours(8)).toString());
        return t;
    }

    /** Paid SINGLE order (payable/paid 100.00, deducted), via verified notification. */
    private ConsumerOrderService.OrderView paidOrder(Fixture f, String key, String outTradeNo, String txnId) {
        var order = createOrder(f, key);
        insertAttempt(f, order.orderId(), 1, outTradeNo, "100.00");
        f.payments().handleVerifiedNotification(paidTxn(outTradeNo, txnId, 10000));
        assertEquals("PAID", f.jdbc().queryForObject(
                "SELECT order_status FROM sales_order WHERE id=?", String.class, order.orderId()));
        return order;
    }

    private void insertSuccess(Fixture f, long orderId, int attemptNo, String outTradeNo,
                               String amount, String txnId) {
        f.jdbc().update("""
                INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,attempt_no,out_trade_no,amount,currency,status,transaction_id)
                VALUES(?,?,?,'WECHAT',?,?,?,'CNY','SUCCESS',?)""",
                f.merchantId(), orderId, f.customerId(), attemptNo, outTradeNo,
                new BigDecimal(amount), txnId);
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
                "v5d-share-" + tag, order.orderId(), order.orderNo());
        long shareOrderId = f.jdbc().queryForObject(
                "SELECT id FROM share_order WHERE merchant_id=? AND sales_order_id=?",
                Long.class, f.merchantId(), order.orderId());
        f.jdbc().update("""
                INSERT INTO share_payment_transaction(merchant_id,share_order_id,customer_id,purpose,attempt_no,out_trade_no,amount,status,transaction_id)
                VALUES(?,?,?,'INITIAL',1,?,?,'SUCCESS',?)""",
                f.merchantId(), shareOrderId, f.customerId(),
                ("V5DSHAREPAY" + tag + "000000000000000000").substring(0, 32),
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
                    ("V5DSHAREREFUND" + tag + "0000000000000").substring(0, 32),
                    new BigDecimal(refundAmount), "分享退款", refundType);
        }
    }

    private OrderExportService.SkippedOrder skippedFor(OrderExportService.ExportFile file, long orderId) {
        return file.skipped().stream().filter(s -> s.orderId() == orderId).findFirst()
                .orElseThrow(() -> new AssertionError("order " + orderId + " not in skipped " + file.skipped()));
    }

    private List<String> ledger(Fixture f, long orderId) {
        return f.jdbc().query("""
                SELECT status,amount FROM payment_transaction
                WHERE merchant_id=? AND order_id=? ORDER BY id""",
                (r, n) -> r.getString(1) + ":" + r.getBigDecimal(2).toPlainString(),
                f.merchantId(), orderId);
    }

    // ---------------- R09: ordinary duplicate流水 ----------------

    @Test
    void duplicateTwoFullSuccessesSkipCodeIsDuplicateNotAmountMismatch() {
        Fixture f = fixture();
        var dup = paidOrder(f, "v5d-order-00000001",
                "V5D00000000000000000000000000011", "42000000000000000000000000000111");
        var good = paidOrder(f, "v5d-order-00000002",
                "V5D00000000000000000000000000021", "42000000000000000000000000000121");
        // Second full success in the ledger, but paid_amount stays at the
        // payable: the amount-mismatch rule cannot fire, only the
        // duplicate/uncertain-payment rule can exclude this order.
        insertSuccess(f, dup.orderId(), 2, "V5D00000000000000000000000000012",
                "100.00", "42000000000000000000000000000112");
        assertEquals(new BigDecimal("100.00"), f.jdbc().queryForObject(
                "SELECT paid_amount FROM sales_order WHERE id=?", BigDecimal.class, dup.orderId()));
        assertEquals(List.of("SUCCESS:100.00", "SUCCESS:100.00"), ledger(f, dup.orderId()));
        assertEquals(1, f.exports().pool(f.merchantId(), null, null, false, 1, 20).total(),
                "only the clean control order is in the pool");

        var file = f.exports().export(f.merchantId(), f.actorId(),
                new OrderExportService.ExportCommand(null, null, "CSV",
                        List.of(dup.orderId(), good.orderId()), false));
        assertEquals(1, file.orderCount(), "clean control still exports");
        var skipped = skippedFor(file, dup.orderId());
        assertEquals("DUPLICATE_OR_UNCERTAIN_PAYMENT", skipped.code(),
                "duplicate流水 must be named by its own skip code");
        assertEquals(dup.orderNo(), skipped.orderNo());
        // Re-export does not bypass the duplicate rule either.
        BusinessException e = assertThrows(BusinessException.class, () -> f.exports().export(
                f.merchantId(), f.actorId(), new OrderExportService.ExportCommand(
                        null, null, "CSV", List.of(dup.orderId()), true)));
        assertEquals("ORDER_EXPORT_EMPTY", e.getCode());
        assertTrue(e.getMessage().contains("重复收款"), e.getMessage());
    }

    // ---------------- R11: split vs uncertain shapes distinguished ----------------

    @Test
    void splitAndUncertainShapesBothDuplicateCodeWithDistinctLedgers() {
        Fixture f = fixture();
        var split = paidOrder(f, "v5d-order-00000003",
                "V5D00000000000000000000000000031", "42000000000000000000000000000131");
        var uncertain = paidOrder(f, "v5d-order-00000004",
                "V5D00000000000000000000000000041", "42000000000000000000000000000141");
        var good = paidOrder(f, "v5d-order-00000005",
                "V5D00000000000000000000000000051", "42000000000000000000000000000151");
        // Split shape: replace the single full success with 60 + 40.
        f.jdbc().update("DELETE FROM payment_transaction WHERE order_id=?", split.orderId());
        insertSuccess(f, split.orderId(), 1, "V5D00000000000000000000000000032",
                "60.00", "42000000000000000000000000000132");
        insertSuccess(f, split.orderId(), 2, "V5D00000000000000000000000000033",
                "40.00", "42000000000000000000000000000133");
        // Uncertain shape: one full success plus a still-open attempt.
        insertAttempt(f, uncertain.orderId(), 2, "V5D00000000000000000000000000042", "100.00");
        // Both keep paid_amount == payable, so neither is an amount mismatch.
        assertEquals(List.of("SUCCESS:60.00", "SUCCESS:40.00"), ledger(f, split.orderId()));
        assertEquals(List.of("SUCCESS:100.00", "PREPAY:100.00"), ledger(f, uncertain.orderId()));

        var file = f.exports().export(f.merchantId(), f.actorId(),
                new OrderExportService.ExportCommand(null, null, "CSV",
                        List.of(split.orderId(), uncertain.orderId(), good.orderId()), false));
        assertEquals(1, file.orderCount());
        assertEquals(2, file.skipped().size());
        assertEquals("DUPLICATE_OR_UNCERTAIN_PAYMENT", skippedFor(file, split.orderId()).code(),
                "60+40 split is not a legal normal funding shape");
        assertEquals("DUPLICATE_OR_UNCERTAIN_PAYMENT", skippedFor(file, uncertain.orderId()).code(),
                "open second attempt is uncertain collection");
        assertEquals(0, f.exports().pool(f.merchantId(), null, null, false, 1, 20).total());
    }

    // ---------------- R10: share aftersale dedicated skip code ----------------

    @Test
    void shareAftersaleSkipCodeIsDedicatedNotNetCoverage() {
        Fixture f = fixture();
        var aftersale = paidOrder(f, "v5d-order-00000006",
                "V5D00000000000000000000000000061", "42000000000000000000000000000161");
        var priceDiff = paidOrder(f, "v5d-order-00000007",
                "V5D00000000000000000000000000071", "42000000000000000000000000000171");
        // Net 200 - 100 AFTERSALE = 100 = payable. Without the dedicated
        // share-aftersale branch this order would fall through to the
        // share net-coverage check and report SHARE_PAYMENT_NOT_COVERED;
        // asserting the exact code proves the dedicated rule fired.
        convertToShare(f, aftersale, "V5DCODE00006", "200.00", "100.00", "AFTERSALE");
        // Control: identical net shape with a PRICE_DIFF refund exports.
        convertToShare(f, priceDiff, "V5DCODE00007", "105.00", "5.00", "PRICE_DIFF");
        assertEquals(1, f.exports().pool(f.merchantId(), null, "SHARE", false, 1, 20).total());

        var file = f.exports().export(f.merchantId(), f.actorId(),
                new OrderExportService.ExportCommand(null, null, "CSV",
                        List.of(aftersale.orderId(), priceDiff.orderId()), false));
        assertEquals(1, file.orderCount(), "price-diff control still exports");
        var skipped = skippedFor(file, aftersale.orderId());
        assertEquals("SHARE_AFTERSALE_REFUND", skipped.code());
        assertNotEquals("SHARE_PAYMENT_NOT_COVERED", skipped.code());
    }

    // ---------------- R11: normal MULTI task recovery (positive) ----------------

    @Test
    void normalMultiWarehouseMissingTasksRecoveredOnce() throws Exception {
        Fixture f = fixture();
        var field = ConsumerOrderService.class.getDeclaredField("multiWarehouseCheckoutEnabled");
        field.setAccessible(true);
        field.setBoolean(f.orders(), true);
        setCart(f, new long[][]{{f.skuId(), 1}, {f.sku2Id(), 1}});
        var order = f.tx().execute(s -> f.orders().createOrder(
                f.principal(), f.addressId(), "v5d-order-00000008", ""));
        assertEquals("MULTI", f.jdbc().queryForObject(
                "SELECT fulfillment_mode FROM sales_order WHERE id=?", String.class, order.orderId()));
        insertAttempt(f, order.orderId(), 1, "V5D00000000000000000000000000081", "100.00");
        Transaction txn = paidTxn("V5D00000000000000000000000000081",
                "42000000000000000000000000000181", 10000);
        f.payments().handleVerifiedNotification(txn);
        assertEquals("PAID", f.jdbc().queryForObject(
                "SELECT order_status FROM sales_order WHERE id=?", String.class, order.orderId()));
        assertEquals(2L, taskCount(f, order.orderId()), "one task per warehouse on payment");
        assertEquals(List.of(f.warehouseId(), f.warehouse2Id()), f.jdbc().query("""
                SELECT warehouse_id FROM order_fulfillment
                WHERE merchant_id=? AND order_id=? ORDER BY warehouse_id""",
                (r, n) -> r.getLong(1), f.merchantId(), order.orderId()));

        // Simulate lost tasks (crash/manual cleanup): recovery must rebuild
        // exactly the two warehouse tasks with their items and events.
        deleteTasks(f, order.orderId());
        assertEquals(0L, taskCount(f, order.orderId()));
        assertEquals(1, f.payments().repairMissingFulfillmentTasks(),
                "sweep recovers the one normal MULTI order");
        assertEquals(2L, taskCount(f, order.orderId()));
        assertEquals(2L, f.jdbc().queryForObject("""
                SELECT COUNT(*) FROM order_fulfillment_item i
                JOIN order_fulfillment t ON t.merchant_id=i.merchant_id AND t.id=i.fulfillment_id
                WHERE i.merchant_id=? AND t.order_id=?""", Long.class, f.merchantId(), order.orderId()));
        assertEquals(2L, f.jdbc().queryForObject("""
                SELECT COUNT(*) FROM order_fulfillment WHERE merchant_id=? AND order_id=? AND status='WAITING'""",
                Long.class, f.merchantId(), order.orderId()));
        // Idempotent: a second sweep and a payment replay create nothing new
        // and never re-deduct stock.
        assertEquals(0, f.payments().repairMissingFulfillmentTasks());
        f.payments().handleVerifiedNotification(txn);
        assertEquals(2L, taskCount(f, order.orderId()));
        assertEquals("PAID", f.jdbc().queryForObject(
                "SELECT order_status FROM sales_order WHERE id=?", String.class, order.orderId()));
        assertArrayEquals(new long[]{99L, 0L}, stock(f, f.warehouseId(), f.skuId()));
        assertArrayEquals(new long[]{99L, 0L}, stock(f, f.warehouse2Id(), f.sku2Id()));
    }

    private long taskCount(Fixture f, long orderId) {
        return f.jdbc().queryForObject(
                "SELECT COUNT(*) FROM order_fulfillment WHERE merchant_id=? AND order_id=?",
                Long.class, f.merchantId(), orderId);
    }

    private void deleteTasks(Fixture f, long orderId) {
        f.jdbc().update("""
                DELETE e FROM order_fulfillment_event e
                JOIN order_fulfillment t ON t.merchant_id=e.merchant_id AND t.id=e.fulfillment_id
                WHERE e.merchant_id=? AND t.order_id=?""", f.merchantId(), orderId);
        f.jdbc().update("""
                DELETE i FROM order_fulfillment_item i
                JOIN order_fulfillment t ON t.merchant_id=i.merchant_id AND t.id=i.fulfillment_id
                WHERE i.merchant_id=? AND t.order_id=?""", f.merchantId(), orderId);
        f.jdbc().update("DELETE FROM order_fulfillment WHERE merchant_id=? AND order_id=?",
                f.merchantId(), orderId);
    }

    private long[] stock(Fixture f, long warehouseId, long skuId) {
        return f.jdbc().queryForObject("""
                SELECT on_hand_qty,reserved_qty FROM inventory
                WHERE merchant_id=? AND warehouse_id=? AND sku_id=?""",
                (rs, n) -> new long[]{rs.getLong(1), rs.getLong(2)},
                f.merchantId(), warehouseId, skuId);
    }

    // ---------------- R11: split vs mixed held, distinguished by ledger ----------------

    @Test
    void splitNormalAndMixedShareNormalHeldWithDistinctLedgers() {
        Fixture f = fixture();
        // Normal split 60 + 40: sums to payable, still manual review.
        var split = createOrder(f, "v5d-order-00000009");
        insertAttempt(f, split.orderId(), 1, "V5D00000000000000000000000000091", "60.00");
        f.payments().handleVerifiedNotification(paidTxn(
                "V5D00000000000000000000000000091", "42000000000000000000000000000191", 6000));
        insertAttempt(f, split.orderId(), 2, "V5D00000000000000000000000000092", "40.00");
        f.payments().handleVerifiedNotification(paidTxn(
                "V5D00000000000000000000000000092", "42000000000000000000000000000192", 4000));
        // Mixed: recognised share prepay 80 + normal success 20.
        var mixed = createOrder(f, "v5d-order-00000010");
        f.jdbc().update("INSERT INTO share_link(merchant_id,product_id,share_code,created_by) VALUES(?,?,?,?)",
                f.merchantId(), f.productId(), "V5DCODE00010", f.actorId());
        long linkId = f.jdbc().queryForObject(
                "SELECT id FROM share_link WHERE share_code='V5DCODE00010'", Long.class);
        f.jdbc().update("""
                INSERT INTO share_order(merchant_id,share_link_id,customer_id,product_id,sku_id,quantity,
                    amount_input,amount_approved,address_snapshot,status,idempotency_key,
                    sales_order_id,paid_amount)
                VALUES(?,?,?,?,?,1,80.00,100.00,'{}','PAID','v5d-cross-1',?,80.00)""",
                f.merchantId(), linkId, f.customerId(), f.productId(), f.skuId(), mixed.orderId());
        long shareOrderId = f.jdbc().queryForObject(
                "SELECT id FROM share_order WHERE merchant_id=? AND sales_order_id=?",
                Long.class, f.merchantId(), mixed.orderId());
        f.jdbc().update("""
                INSERT INTO share_payment_transaction(merchant_id,share_order_id,customer_id,purpose,
                    attempt_no,out_trade_no,transaction_id,amount,status,success_time)
                VALUES(?,?,?,'INITIAL',1,'V5DSHARE0000000000000000000001',
                    '42000000000000000000000000000193',80.00,'SUCCESS',NOW(3))""",
                f.merchantId(), shareOrderId, f.customerId());
        insertAttempt(f, mixed.orderId(), 1, "V5D00000000000000000000000000101", "20.00");
        f.payments().handleVerifiedNotification(paidTxn(
                "V5D00000000000000000000000000101", "42000000000000000000000000000194", 2000));

        for (var order : List.of(split, mixed)) {
            assertEquals("PAYMENT_REVIEW", f.jdbc().queryForObject(
                    "SELECT order_status FROM sales_order WHERE id=?", String.class, order.orderId()));
            assertEquals(new BigDecimal("100.00"), f.jdbc().queryForObject(
                    "SELECT paid_amount FROM sales_order WHERE id=?", BigDecimal.class, order.orderId()));
            assertEquals(0L, taskCount(f, order.orderId()));
            String reason = f.jdbc().queryForObject(
                    "SELECT payment_review_reason FROM sales_order WHERE id=?", String.class, order.orderId());
            assertNotNull(reason);
            // Production wording is shared ("分笔或与分享预付混合"); the two
            // sub-scenarios are distinguished by their ledgers below, so a
            // future wording split must update these assertions deliberately.
            assertTrue(reason.contains("分笔") && reason.contains("混合"), reason);
        }
        assertEquals(List.of("SUCCESS:60.00", "SUCCESS:40.00"), ledger(f, split.orderId()));
        assertEquals(List.of("SUCCESS:20.00"), ledger(f, mixed.orderId()));
        assertEquals(new BigDecimal("80.00"), f.jdbc().queryForObject("""
                SELECT COALESCE(SUM(amount),0) FROM share_payment_transaction
                WHERE share_order_id=? AND status='SUCCESS'""", BigDecimal.class, shareOrderId));
        assertEquals(0, f.exports().pool(f.merchantId(), null, null, false, 1, 20).total(),
                "neither held order enters the export pool");
        assertArrayEquals(new long[]{100L, 4L}, stock(f, f.warehouseId(), f.skuId()),
                "both orders stay reserved, nothing deducted");
    }

    // ---------------- R12: scoped concurrent-export synchronisation ----------------

    @Test
    void concurrentExportsOnlyOneClaimsScopedLockWait() throws Exception {
        Fixture f = fixture();
        var order = paidOrder(f, "v5d-order-00000011",
                "V5D00000000000000000000000000111", "42000000000000000000000000000211");
        // Holder locks the order row; both exports queue behind THIS
        // connection. The wait probe counts only lock waits blocked by the
        // holder's own thread id, so unrelated background locks on the same
        // MySQL cannot satisfy the synchronisation point.
        try (Connection holder = DriverManager.getConnection(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())) {
            holder.setAutoCommit(false);
            long holderThread;
            try (var st = holder.createStatement();
                 var rs = st.executeQuery("SELECT CONNECTION_ID()")) {
                assertTrue(rs.next());
                holderThread = rs.getLong(1);
            }
            try (var ps = holder.prepareStatement("SELECT id FROM sales_order WHERE id=? FOR UPDATE")) {
                ps.setLong(1, order.orderId());
                try (var rs = ps.executeQuery()) { assertTrue(rs.next()); }
            }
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
            awaitWaitsBlockedBy(holderThread, 2);
            holder.commit();
            List<String> results = List.of(a.get(), b.get());
            pool.shutdownNow();
            assertEquals(1, results.stream().filter(r -> r.startsWith("OK")).count(),
                    "exactly one concurrent non-reexport may claim the order: " + results);
            assertEquals(1, results.stream().filter(r -> r.equals("ERR:ORDER_EXPORT_EMPTY")).count());
        }
        assertEquals(1, f.jdbc().queryForObject(
                "SELECT COUNT(*) FROM order_export_batch WHERE merchant_id=?", Integer.class, f.merchantId()));
        assertEquals(1, f.jdbc().queryForObject(
                "SELECT COUNT(*) FROM order_export_item WHERE merchant_id=? AND sales_order_id=?",
                Integer.class, f.merchantId(), order.orderId()));
    }

    private void awaitWaitsBlockedBy(long holderThreadId, int expected) throws Exception {
        String rootPassword = MYSQL.getEnvMap().get("MYSQL_ROOT_PASSWORD");
        assertNotNull(rootPassword, "fixture must define the container root password");
        int blockedByHolder = -1, exportLockWaits = -1;
        try (Connection root = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", rootPassword)) {
            long deadline = System.currentTimeMillis() + 30_000;
            while (System.currentTimeMillis() < deadline) {
                try (var ps = root.prepareStatement("""
                        SELECT COUNT(*) FROM performance_schema.data_lock_waits w
                        JOIN information_schema.innodb_trx bt
                          ON bt.trx_id = w.BLOCKING_ENGINE_TRANSACTION_ID
                        WHERE bt.trx_mysql_thread_id = ?""")) {
                    ps.setLong(1, holderThreadId);
                    try (var rs = ps.executeQuery()) {
                        rs.next();
                        blockedByHolder = rs.getInt(1);
                    }
                }
                // Scoped fallback: only waits whose waiting query is the
                // export order-row lock (distinctive index hint) count, so
                // unrelated background lock waits cannot satisfy this either.
                try (var ps = root.prepareStatement("""
                        SELECT COUNT(*) FROM information_schema.innodb_trx
                        WHERE trx_state='LOCK WAIT' AND trx_mysql_thread_id <> ?
                          AND trx_query LIKE '%uk_sales_order_merchant_no%'""")) {
                    ps.setLong(1, holderThreadId);
                    try (var rs = ps.executeQuery()) {
                        rs.next();
                        exportLockWaits = rs.getInt(1);
                    }
                }
                if (blockedByHolder >= expected || exportLockWaits >= expected) return;
                Thread.sleep(100);
            }
        }
        fail("export transactions never queued behind holder thread " + holderThreadId
                + " (blockedByHolder=" + blockedByHolder
                + ", exportLockWaits=" + exportLockWaits + ")");
    }
}
