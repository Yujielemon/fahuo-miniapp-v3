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
 * V45-3 partial return inspection closure (W05/W13): a per-SKU partial
 * refund on a shipped/signed order returns goods — merchant review with a
 * return instruction, consumer ships back, per-line inspection
 * (received/sellable/quarantine), finance approval refunds the received
 * quantity at the paid allocation (original shipping fee kept) and restocks
 * only the sellable part to the original warehouse. Unshipped per-SKU
 * partial refunds are rejected (V45-3). Assembly mirrors V51ReturnP1IntegrationTest;
 * provider boundaries are faked, Docker is mandatory.
 */
@Testcontainers
class V453PartialReturnClosureTest {
    private static final String MERCHANT_CODE = "v453-it";

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_v453_it")
            .withUsername("test")
            .withPassword("test")
            .withEnv("MYSQL_ROOT_HOST", "%");

    private JdbcTemplate jdbc;
    private DataSourceTransactionManager tm;
    private OperationLogService logs;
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
    private long sku2Id;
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
        refundGateway = new FakeRefundGateway();
        aftersale = new AdminAftersaleService(jdbc, tm, logs,
                new AdminWarehouseService(jdbc, tm, logs));
        refunds = new AdminRefundService(jdbc, refundGateway, tm, logs);
        payments = new ConsumerPaymentService(jdbc, new FakePayGateway(), orders,
                new ObjectMapper(), tm, MERCHANT_CODE, aftersale, refunds);
    }

    private void seed() {
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name,status) VALUES(?, 'V453 测试商家',1)",
                MERCHANT_CODE);
        merchantId = jdbc.queryForObject("SELECT id FROM sys_merchant WHERE merchant_code=?",
                Long.class, MERCHANT_CODE);
        for (String name : List.of("v453-admin-1", "v453-admin-2")) {
            jdbc.update("""
                    INSERT INTO sys_staff(merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                    VALUES(?,?,'test-only-hash',?,1,0,NOW(3))
                    """, merchantId, name, name);
        }
        staff1 = jdbc.queryForObject("SELECT id FROM sys_staff WHERE merchant_id=? AND username='v453-admin-1'",
                Long.class, merchantId);
        staff2 = jdbc.queryForObject("SELECT id FROM sys_staff WHERE merchant_id=? AND username='v453-admin-2'",
                Long.class, merchantId);
        jdbc.update("INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status) VALUES(?,'V453-CUSTOMER','v453-openid','V453 测试客户',1)",
                merchantId);
        customerId = jdbc.queryForObject("SELECT id FROM customer WHERE merchant_id=? AND wx_openid='v453-openid'",
                Long.class, merchantId);
        principal = new ConsumerPrincipal(customerId, merchantId, "V453 测试客户");
        skuId = seedSku("V453-STYLE", "V453-SKU", "50.00");
        sku2Id = seedSku("V453-STYLE-2", "V453-SKU-2", "30.00");
        jdbc.update("INSERT INTO warehouse(merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order) VALUES(?,'V453-WH','V453 主仓',1,1,0),(?,'V453-WH2','V453 第二仓',1,0,1)",
                merchantId, merchantId);
        warehouseId = jdbc.queryForObject("SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='V453-WH'",
                Long.class, merchantId);
        warehouse2Id = jdbc.queryForObject("SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='V453-WH2'",
                Long.class, merchantId);
        for (long wh : List.of(warehouseId, warehouse2Id))
            for (long sku : List.of(skuId, sku2Id))
                jdbc.update("INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty) VALUES(?,?,?,100,0)",
                        merchantId, wh, sku);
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

    private long seedSku(String style, String code, String price) {
        jdbc.update("INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price) VALUES(?,?,?,1,0,?)",
                merchantId, style, style, new BigDecimal(price));
        long productId = jdbc.queryForObject("SELECT id FROM product WHERE merchant_id=? AND style_code=?",
                Long.class, merchantId, style);
        jdbc.update("INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status) VALUES(?,?,?,'蓝色','XL',1)",
                merchantId, productId, code);
        return jdbc.queryForObject("SELECT id FROM product_sku WHERE merchant_id=? AND sku_code=?",
                Long.class, merchantId, code);
    }

    private ConsumerOrderService.OrderView createOrder(long sku, int quantity) {
        return createOrder(List.of(new long[]{sku, quantity}));
    }

    private ConsumerOrderService.OrderView createOrder(List<long[]> lines) {
        int n = sequence.incrementAndGet();
        TransactionTemplate tx = new TransactionTemplate(tm);
        tx.executeWithoutResult(s -> {
            for (long[] line : lines) carts.addItem(principal, line[0], (int) line[1], null);
        });
        var confirmation = orders.getConfirmation(principal, addressId);
        assertTrue(confirmation.canCreateOrder());
        return tx.execute(s -> orders.createOrder(principal, addressId,
                "v453-order-request-" + n, "", confirmation.confirmationFingerprint()));
    }

    private void settle(ConsumerOrderService.OrderView order) {
        int n = sequence.incrementAndGet();
        String tradeNo = String.format("V453IT%026d", n);
        jdbc.update("""
                INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,attempt_no,out_trade_no,amount,currency,status)
                VALUES(?,?,?,'WECHAT',1,?,?,'CNY','PREPAY')
                """, merchantId, order.orderId(), customerId, tradeNo, order.payableAmount());
        Transaction settled = new Transaction();
        settled.setAppid("wx-v453-it");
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
        payer.setOpenid("v453-openid");
        settled.setPayer(payer);
        settled.setSuccessTime(OffsetDateTime.now(ZoneOffset.ofHours(8)).toString());
        payments.handleVerifiedNotification(settled);
        refundGateway.tradeNo = tradeNo;
        refundGateway.transactionId = settled.getTransactionId();
    }

    private void markSigned(ConsumerOrderService.OrderView order) {
        jdbc.update("""
                UPDATE sales_order SET order_status='COMPLETED',fulfillment_status='SIGNED',completed_at=NOW(3)
                WHERE merchant_id=? AND id=?
                """, merchantId, order.orderId());
    }

    private long itemId(ConsumerOrderService.OrderView order, long sku) {
        return jdbc.queryForObject(
                "SELECT id FROM sales_order_item WHERE merchant_id=? AND order_id=? AND sku_id=?",
                Long.class, merchantId, order.orderId(), sku);
    }

    private long onHand(long warehouse, long sku) {
        return jdbc.queryForObject(
                "SELECT on_hand_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                Long.class, merchantId, warehouse, sku);
    }

    private long submitAndSendReturn(ConsumerOrderService.OrderView order, long item, int qty) {
        var view = aftersale.submitPartialItems(principal, order.orderNo(), "部分退货",
                List.of(new AdminAftersaleService.ItemQty(item, qty)));
        aftersale.review(merchantId, view.id(), staff1, true, "同意退货", "寄回主仓，退货运费自付");
        aftersale.sendReturn(principal, order.orderNo(), view.id(), "SF", "RETURN12345");
        return view.id();
    }

    @Test
    void partialQuantityInspectionRecomputesAmountAndRestocks() {
        var order = createOrder(skuId, 4); // 4*50 + 10 shipping = 210
        settle(order);
        markSigned(order);
        assertEquals(96L, onHand(warehouseId, skuId));
        long item = itemId(order, skuId);

        var view = aftersale.submitPartialItems(principal, order.orderNo(), "退两件",
                List.of(new AdminAftersaleService.ItemQty(item, 2)));
        assertEquals(0, new BigDecimal("100.00").compareTo(view.amount())); // shipping kept
        aftersale.review(merchantId, view.id(), staff1, true, "同意退货", "寄回主仓，退货运费自付");
        aftersale.sendReturn(principal, order.orderNo(), view.id(), "SF", "RETURN12345");

        // Only one of the two claimed pieces actually came back.
        var inspected = aftersale.inspectItems(merchantId, view.id(), staff1,
                List.of(new AdminAftersaleService.ItemInspection(item, 1, 1, 0)), "实收一件可售");
        assertEquals("INSPECTED", inspected.status());
        assertEquals(0, new BigDecimal("50.00").compareTo(inspected.amount()));

        var approved = aftersale.approve(merchantId, view.id(), staff2, "验收后退款");
        assertEquals("APPROVED", approved.status());
        refundGateway.createStatus = "SUCCESS";
        var refund = refunds.executeApproved(merchantId, view.id());
        assertEquals("SUCCESS", refund.status());
        assertEquals(0, new BigDecimal("50.00").compareTo(refund.amount()));
        assertEquals(97L, onHand(warehouseId, skuId)); // sellable 1 back to original warehouse
        var row = jdbc.queryForMap("""
                SELECT quantity,received_quantity,sellable_quantity,quarantine_quantity,amount
                FROM aftersale_item WHERE merchant_id=? AND case_id=?
                """, merchantId, view.id());
        assertEquals(2, ((Number) row.get("quantity")).intValue());
        assertEquals(1, ((Number) row.get("received_quantity")).intValue());
        assertEquals(1, ((Number) row.get("sellable_quantity")).intValue());
        assertEquals(0, ((Number) row.get("quarantine_quantity")).intValue());
        assertEquals(0, new BigDecimal("50.00").compareTo((BigDecimal) row.get("amount")));
    }

    @Test
    void multiSkuOrderReturnsOnlyOneLine() {
        var order = createOrder(List.of(new long[]{skuId, 2}, new long[]{sku2Id, 2}));
        settle(order); // 2*50 + 2*30 + 10 = 170
        markSigned(order);
        long item2 = itemId(order, sku2Id);

        long caseId = submitAndSendReturn(order, item2, 1);
        var inspected = aftersale.inspectItems(merchantId, caseId, staff1,
                List.of(new AdminAftersaleService.ItemInspection(item2, 1, 1, 0)), "实收一件");
        assertEquals(0, new BigDecimal("30.00").compareTo(inspected.amount()));
        aftersale.approve(merchantId, caseId, staff2, "验收后退款");
        refundGateway.createStatus = "SUCCESS";
        assertEquals(0, new BigDecimal("30.00").compareTo(
                refunds.executeApproved(merchantId, caseId).amount()));
        assertEquals(99L, onHand(warehouseId, sku2Id)); // returned line restocked
        assertEquals(98L, onHand(warehouseId, skuId));  // untouched line unchanged
    }

    @Test
    void sellableAndQuarantineSplitRestocksSellableOnly() {
        var order = createOrder(skuId, 4);
        settle(order);
        markSigned(order);
        long item = itemId(order, skuId);

        long caseId = submitAndSendReturn(order, item, 3);
        // Received 3: 2 sellable, 1 quarantine. Amount follows received qty.
        var inspected = aftersale.inspectItems(merchantId, caseId, staff1,
                List.of(new AdminAftersaleService.ItemInspection(item, 3, 2, 1)), "两件可售一件隔离");
        assertEquals(0, new BigDecimal("150.00").compareTo(inspected.amount()));
        aftersale.approve(merchantId, caseId, staff2, "验收后退款");
        assertEquals(98L, onHand(warehouseId, skuId)); // 96 + sellable 2; quarantine not in stock
        assertEquals(2L, jdbc.queryForObject("""
                SELECT COALESCE(SUM(on_hand_delta),0) FROM inventory_txn
                WHERE merchant_id=? AND reference_type='AFTERSALE_CASE' AND reference_id=?
                """, Long.class, merchantId, caseId));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM aftersale_event
                WHERE merchant_id=? AND case_id=? AND action='QUARANTINE_HOLD'
                """, Integer.class, merchantId, caseId));
    }

    @Test
    void restockReturnsToOriginalWarehouses() {
        var order = createOrder(skuId, 4);
        settle(order);
        markSigned(order);
        long item = itemId(order, skuId);
        // Simulate a cross-warehouse deduction: 3 from WH1, 1 from WH2.
        jdbc.update("""
                UPDATE sales_order_item_reservation SET quantity=3
                WHERE merchant_id=? AND order_item_id=? AND warehouse_id=?
                """, merchantId, item, warehouseId);
        jdbc.update("""
                INSERT INTO sales_order_item_reservation(merchant_id,order_id,order_item_id,warehouse_id,sku_id,quantity,status)
                VALUES(?,?,?,?,?,1,'DEDUCTED')
                """, merchantId, order.orderId(), item, warehouse2Id, skuId);
        jdbc.update("UPDATE inventory SET on_hand_qty=97 WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                merchantId, warehouseId, skuId);
        jdbc.update("UPDATE inventory SET on_hand_qty=99 WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                merchantId, warehouse2Id, skuId);

        long caseId = submitAndSendReturn(order, item, 4);
        aftersale.inspectItems(merchantId, caseId, staff1,
                List.of(new AdminAftersaleService.ItemInspection(item, 4, 4, 0)), "四件全可售");
        aftersale.approve(merchantId, caseId, staff2, "验收后退款");
        assertEquals(100L, onHand(warehouseId, skuId));  // 97 + 3 back to WH1
        assertEquals(100L, onHand(warehouse2Id, skuId)); // 99 + 1 back to WH2
        assertEquals(2, jdbc.queryForObject("""
                SELECT COUNT(*) FROM inventory_txn
                WHERE merchant_id=? AND reference_type='AFTERSALE_CASE' AND reference_id=?
                """, Integer.class, merchantId, caseId));
    }

    @Test
    void repeatInspectAndApproveDoNotDoubleRestock() {
        var order = createOrder(skuId, 4);
        settle(order);
        markSigned(order);
        long item = itemId(order, skuId);

        long caseId = submitAndSendReturn(order, item, 2);
        var inspection = List.of(new AdminAftersaleService.ItemInspection(item, 2, 2, 0));
        aftersale.inspectItems(merchantId, caseId, staff1, inspection, "两件可售");
        // Identical replay is a no-op; a different inspection is rejected.
        assertEquals("INSPECTED",
                aftersale.inspectItems(merchantId, caseId, staff1, inspection, "两件可售").status());
        assertThrows(BusinessException.class, () -> aftersale.inspectItems(
                merchantId, caseId, staff1,
                List.of(new AdminAftersaleService.ItemInspection(item, 1, 1, 0)), "改验收"));
        aftersale.approve(merchantId, caseId, staff2, "验收后退款");
        assertEquals(98L, onHand(warehouseId, skuId));
        // Replayed approve and inspection after approval change nothing.
        assertEquals("APPROVED", aftersale.approve(merchantId, caseId, staff2, "验收后退款").status());
        assertEquals("APPROVED",
                aftersale.inspectItems(merchantId, caseId, staff1, inspection, "两件可售").status());
        assertEquals(98L, onHand(warehouseId, skuId));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM inventory_txn
                WHERE merchant_id=? AND reference_type='AFTERSALE_CASE' AND reference_id=?
                """, Integer.class, merchantId, caseId));
    }

    @Test
    void uninspectedPartialReturnCannotApprove() {
        var order = createOrder(skuId, 4);
        settle(order);
        jdbc.update("UPDATE sales_order SET order_status='SHIPPED',fulfillment_status='SHIPPED' WHERE merchant_id=? AND id=?",
                merchantId, order.orderId());
        long item = itemId(order, skuId);

        var view = aftersale.submitPartialItems(principal, order.orderNo(), "退两件",
                List.of(new AdminAftersaleService.ItemQty(item, 2)));
        // No return before merchant review, and review needs an instruction.
        assertThrows(BusinessException.class, () ->
                aftersale.sendReturn(principal, order.orderNo(), view.id(), "SF", "RETURN12345"));
        assertThrows(BusinessException.class, () ->
                aftersale.review(merchantId, view.id(), staff1, true, "同意退货", null));
        aftersale.review(merchantId, view.id(), staff1, true, "同意退货", "寄回主仓，退货运费自付");
        assertThrows(BusinessException.class, () ->
                aftersale.approve(merchantId, view.id(), staff2, "未验收退款"));
        aftersale.sendReturn(principal, order.orderNo(), view.id(), "SF", "RETURN12345");
        assertThrows(BusinessException.class, () ->
                aftersale.approve(merchantId, view.id(), staff2, "未验收退款"));
        // Received may not exceed claimed; sellable + quarantine may not
        // exceed received.
        assertThrows(BusinessException.class, () -> aftersale.inspectItems(
                merchantId, view.id(), staff1,
                List.of(new AdminAftersaleService.ItemInspection(item, 3, 3, 0)), "超量"));
        assertThrows(BusinessException.class, () -> aftersale.inspectItems(
                merchantId, view.id(), staff1,
                List.of(new AdminAftersaleService.ItemInspection(item, 2, 2, 1)), "处置超实收"));
        aftersale.inspectItems(merchantId, view.id(), staff1,
                List.of(new AdminAftersaleService.ItemInspection(item, 2, 2, 0)), "两件可售");
        assertEquals("APPROVED", aftersale.approve(merchantId, view.id(), staff2, "验收后退款").status());
    }

    @Test
    void zeroReceivedApprovesWithoutRefundRow() {
        var order = createOrder(skuId, 4);
        settle(order);
        markSigned(order);
        long item = itemId(order, skuId);

        long caseId = submitAndSendReturn(order, item, 2);
        var inspected = aftersale.inspectItems(merchantId, caseId, staff1,
                List.of(new AdminAftersaleService.ItemInspection(item, 0, 0, 0)), "包裹为空，未收到商品");
        assertEquals(0, BigDecimal.ZERO.compareTo(inspected.amount()));
        var approved = aftersale.approve(merchantId, caseId, staff2, "未收到商品，不退款");
        assertEquals("APPROVED", approved.status());
        assertNull(approved.refundNo());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM payment_refund WHERE merchant_id=?", Integer.class, merchantId));
        assertEquals(96L, onHand(warehouseId, skuId)); // nothing restocked
    }

    @Test
    void repeatPartialReturnsCapClaimedAndRestock() {
        var order = createOrder(skuId, 4);
        settle(order);
        markSigned(order);
        long item = itemId(order, skuId);

        long first = submitAndSendReturn(order, item, 3);
        aftersale.inspectItems(merchantId, first, staff1,
                List.of(new AdminAftersaleService.ItemInspection(item, 3, 3, 0)), "三件可售");
        aftersale.approve(merchantId, first, staff2, "验收后退款");
        assertEquals(99L, onHand(warehouseId, skuId));
        // Only one piece remains claimable.
        assertThrows(BusinessException.class, () -> aftersale.submitPartialItems(
                principal, order.orderNo(), "再退两件",
                List.of(new AdminAftersaleService.ItemQty(item, 2))));
        long second = submitAndSendReturn(order, item, 1);
        aftersale.inspectItems(merchantId, second, staff1,
                List.of(new AdminAftersaleService.ItemInspection(item, 1, 1, 0)), "一件可售");
        aftersale.approve(merchantId, second, staff2, "验收后退款");
        // Total restock equals the original deduction, never more.
        assertEquals(100L, onHand(warehouseId, skuId));
        assertEquals(4L, jdbc.queryForObject("""
                SELECT COALESCE(SUM(on_hand_delta),0) FROM inventory_txn
                WHERE merchant_id=? AND reference_type='AFTERSALE_CASE'
                """, Long.class, merchantId));
    }

    @Test
    void unshippedPartialRefundIsRejected() {
        var order = createOrder(skuId, 4);
        settle(order); // PAID / UNFULFILLED
        long item = itemId(order, skuId);

        // V45-3: money-only per-SKU refund while unshipped would leave the
        // packages/reservations live to ship after refunding. Reject and
        // guide to whole-order cancel or return after shipment.
        BusinessException ex = assertThrows(BusinessException.class, () ->
                aftersale.submitPartialItems(principal, order.orderNo(), "未发货退一件",
                        List.of(new AdminAftersaleService.ItemQty(item, 1))));
        assertEquals("AFTERSALE_UNSHIPPED_PARTIAL", ex.getCode());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM aftersale_case WHERE merchant_id=?", Integer.class, merchantId));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM payment_refund WHERE merchant_id=?", Integer.class, merchantId));
    }

    private static final class FakePayGateway implements WechatPayGateway {
        @Override public boolean isEnabled() { return true; }
        @Override public String appId() { return "wx-v453-it"; }
        @Override public String merchantId() { return "1900000001"; }
        @Override public PaymentInvocation createPrepay(String outTradeNo, int totalFen,
                String openid, String description, String timeExpire) {
            throw new UnsupportedOperationException();
        }
        @Override public Transaction query(String outTradeNo) {
            Transaction tx = new Transaction();
            tx.setAppid("wx-v453-it");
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
        @Override public boolean refundCreationEnabled() { return true; }
        @Override public boolean isEnabled() { return true; }
        @Override public RefundResult createRefund(String transactionId, String outRefundNo,
                long refundFen, long totalFen, String reason) {
            return new RefundResult(outRefundNo, tradeNo, transactionId,
                    "rf-" + outRefundNo, createStatus, refundFen, totalFen, "CNY");
        }
        @Override public RefundResult queryRefund(String outRefundNo) {
            return new RefundResult(outRefundNo, tradeNo, transactionId,
                    "rf-" + outRefundNo, "ABNORMAL", 21000L, 21000L, "CNY");
        }
        @Override public String parseRefundNotification(String serial, String nonce,
                String signature, String timestamp, String signType, String body) {
            throw new UnsupportedOperationException();
        }
    }
}
