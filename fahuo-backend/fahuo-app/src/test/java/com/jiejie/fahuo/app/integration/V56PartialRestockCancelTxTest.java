package com.jiejie.fahuo.app.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.service.AdminAftersaleService;
import com.jiejie.fahuo.app.service.AdminRefundRestockService;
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
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * B batch (audit #2 + #4):
 * #2 partial-refund restock aggregates only the packages structurally
 *    linked to the case at approval (aftersale_cancelled_package, V56) —
 *    two cancelled packages under one task, two shipped pieces of the same
 *    SKU and a historical manually-cancelled draft restore exactly the
 *    two unshipped pieces, once. Legacy cases without a unique link are
 *    routed to manual verification; the V56 backfill only links packages
 *    it can uniquely prove.
 * #4 consumer cancel is one READ_COMMITTED transaction: cancelling
 *    fulfillment, creating the case, finance approval and writing the
 *    local refund obligation commit or roll back together; duplicate /
 *    concurrent cancels write one refund; a shipment that wins the order
 *    lock first makes the cancel reject without side effects.
 * Provider boundaries are faked; Docker is mandatory.
 */
@Testcontainers
class V56PartialRestockCancelTxTest {
    private static final String MERCHANT_CODE = "v56-b-it";

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_v56_b_it")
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
    private AdminRefundRestockService restocks;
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
        AdminWarehouseService warehouses = new AdminWarehouseService(jdbc, tm, logs);
        aftersale = new AdminAftersaleService(jdbc, tm, logs, warehouses);
        refunds = new AdminRefundService(jdbc, refundGateway, tm, logs);
        restocks = new AdminRefundRestockService(jdbc, tm, warehouses, logs);
        payments = new ConsumerPaymentService(jdbc, new FakePayGateway(), orders,
                new ObjectMapper(), tm, MERCHANT_CODE, aftersale, refunds);
    }

    private void seed() {
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name,status) VALUES(?, 'V56B 测试商家',1)",
                MERCHANT_CODE);
        merchantId = jdbc.queryForObject("SELECT id FROM sys_merchant WHERE merchant_code=?",
                Long.class, MERCHANT_CODE);
        for (String name : List.of("v56b-admin-1", "v56b-admin-2")) {
            jdbc.update("""
                    INSERT INTO sys_staff(merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                    VALUES(?,?,'test-only-hash',?,1,0,NOW(3))
                    """, merchantId, name, name);
        }
        staff1 = jdbc.queryForObject("SELECT id FROM sys_staff WHERE merchant_id=? AND username='v56b-admin-1'",
                Long.class, merchantId);
        staff2 = jdbc.queryForObject("SELECT id FROM sys_staff WHERE merchant_id=? AND username='v56b-admin-2'",
                Long.class, merchantId);
        jdbc.update("INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status) VALUES(?,'V56B-CUSTOMER','v56b-openid','V56B 测试客户',1)",
                merchantId);
        customerId = jdbc.queryForObject("SELECT id FROM customer WHERE merchant_id=? AND wx_openid='v56b-openid'",
                Long.class, merchantId);
        principal = new ConsumerPrincipal(customerId, merchantId, "V56B 测试客户");
        jdbc.update("INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price) VALUES(?,'V56B-STYLE','V56B 测试商品',1,0,50.00)",
                merchantId);
        long productId = jdbc.queryForObject("SELECT id FROM product WHERE merchant_id=? AND style_code='V56B-STYLE'",
                Long.class, merchantId);
        jdbc.update("INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status) VALUES(?,?,'V56B-SKU','蓝色','XL',1)",
                merchantId, productId);
        skuId = jdbc.queryForObject("SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='V56B-SKU'",
                Long.class, merchantId);
        jdbc.update("INSERT INTO warehouse(merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order) VALUES(?,'V56B-WH','V56B 主仓',1,1,0),(?,'V56B-WH2','V56B 第二仓',1,0,1)",
                merchantId, merchantId);
        warehouseId = jdbc.queryForObject("SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='V56B-WH'",
                Long.class, merchantId);
        warehouse2Id = jdbc.queryForObject("SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='V56B-WH2'",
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
                "v56b-order-request-" + n, "", confirmation.confirmationFingerprint()));
    }

    private void settle(ConsumerOrderService.OrderView order) {
        int n = sequence.incrementAndGet();
        String tradeNo = String.format("V56B%028d", n);
        jdbc.update("""
                INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,attempt_no,out_trade_no,amount,currency,status)
                VALUES(?,?,?,'WECHAT',1,?,?,'CNY','PREPAY')
                """, merchantId, order.orderId(), customerId, tradeNo, order.payableAmount());
        Transaction settled = new Transaction();
        settled.setAppid("wx-v56b-it");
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
        payer.setOpenid("v56b-openid");
        settled.setPayer(payer);
        settled.setSuccessTime(OffsetDateTime.now(ZoneOffset.ofHours(8)).toString());
        payments.handleVerifiedNotification(settled);
        refundGateway.tradeNo = tradeNo;
        refundGateway.transactionId = settled.getTransactionId();
    }

    private long itemId(ConsumerOrderService.OrderView order) {
        return jdbc.queryForObject(
                "SELECT id FROM sales_order_item WHERE merchant_id=? AND order_id=?",
                Long.class, merchantId, order.orderId());
    }

    private long onHand(long warehouse) {
        return jdbc.queryForObject(
                "SELECT on_hand_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                Long.class, merchantId, warehouse, skuId);
    }

    private record PartialScenario(ConsumerOrderService.OrderView order, long caseId,
                                   long shippedPackage, long packedA, long packedB,
                                   long historicalPackage) {
    }

    /**
     * Acceptance shape for #2: one warehouse-2 task holding a SHIPPED
     * package of 2, two PACKED packages of 1 each and a historical
     * manually-cancelled draft of 1 (same SKU). Partial-refund approval
     * cancels the two packed packages; refund executes SUCCESS.
     */
    private PartialScenario partialScenario() {
        var order = createOrder(5); // 5*50 + 10 shipping = 260
        settle(order);
        long item = itemId(order);
        // MULTI order: warehouse 2 deducted 4 (shipped 2 + unshipped 2),
        // warehouse 1 deducted the remaining shipped piece.
        jdbc.update("""
                UPDATE sales_order SET fulfillment_mode='MULTI',warehouse_id=?,
                    fulfillment_status='PARTIALLY_SHIPPED'
                WHERE merchant_id=? AND id=?
                """, warehouse2Id, merchantId, order.orderId());
        jdbc.update("""
                UPDATE sales_order_item_reservation SET warehouse_id=?,quantity=4
                WHERE merchant_id=? AND order_id=?
                """, warehouse2Id, merchantId, order.orderId());
        jdbc.update("""
                INSERT INTO sales_order_item_reservation(merchant_id,order_id,order_item_id,warehouse_id,sku_id,quantity,status)
                VALUES(?,?,?,?,?,1,'DEDUCTED')
                """, merchantId, order.orderId(), item, warehouseId, skuId);
        jdbc.update("""
                UPDATE inventory_txn SET warehouse_id=?,on_hand_delta=-4,reserved_delta=-4
                WHERE merchant_id=? AND reference_type='SALES_ORDER' AND reference_id=? AND txn_type='DEDUCT'
                """, warehouse2Id, merchantId, order.orderId());
        jdbc.update("""
                INSERT INTO inventory_txn(merchant_id,warehouse_id,sku_id,txn_type,on_hand_delta,reserved_delta,
                    reference_type,reference_id,remark)
                VALUES(?,?,?,'DEDUCT',-1,-1,'SALES_ORDER',?,'V56B fixture split deduction')
                """, merchantId, warehouseId, skuId, order.orderId());
        jdbc.update("UPDATE inventory SET on_hand_qty=99,reserved_qty=0 WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                merchantId, warehouseId, skuId);
        jdbc.update("UPDATE inventory SET on_hand_qty=96,reserved_qty=0 WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                merchantId, warehouse2Id, skuId);
        jdbc.update("""
                UPDATE shipping_task SET status='SHIPPED',warehouse_id=?,carrier_code='zhongtong',
                    tracking_no='V56BTRACK001',shipped_by=?,shipped_at=NOW(3)
                WHERE merchant_id=? AND order_id=?
                """, warehouse2Id, staff1, merchantId, order.orderId());

        jdbc.update("INSERT INTO order_fulfillment(merchant_id,order_id,warehouse_id,status) VALUES(?,?,?,'PARTIALLY_SHIPPED')",
                merchantId, order.orderId(), warehouse2Id);
        long fulfillmentId = jdbc.queryForObject(
                "SELECT id FROM order_fulfillment WHERE merchant_id=? AND order_id=?",
                Long.class, merchantId, order.orderId());
        jdbc.update("""
                INSERT INTO order_fulfillment_item(merchant_id,fulfillment_id,order_id,warehouse_id,order_item_id)
                VALUES(?,?,?,?,?)
                """, merchantId, fulfillmentId, order.orderId(), warehouse2Id, item);
        long shipped = insertPackage(order, fulfillmentId, item, "V56B-PKG-SHIPPED", "SHIPPED", 2);
        long packedA = insertPackage(order, fulfillmentId, item, "V56B-PKG-A", "PACKED", 1);
        long packedB = insertPackage(order, fulfillmentId, item, "V56B-PKG-B", "PACKED", 1);
        long historical = insertPackage(order, fulfillmentId, item, "V56B-PKG-HIST", "CANCELLED", 1);
        jdbc.update("""
                INSERT INTO order_fulfillment_event
                    (merchant_id,fulfillment_id,order_id,warehouse_id,operator_id,actor_type,action,note)
                VALUES(?,?,?,?,?,'STAFF','PACKAGE_CANCEL',?)
                """, merchantId, fulfillmentId, order.orderId(), warehouse2Id, staff1,
                "[" + order.orderNo() + "/V56B-PKG-HIST] 取消草稿包裹，释放商品数量分配");

        var view = aftersale.submit(principal, order.orderNo(), "部分发货退未发部分");
        assertEquals("PARTIAL_REFUND", view.type());
        assertEquals(0, new BigDecimal("100.00").compareTo(view.amount()));
        aftersale.review(merchantId, view.id(), staff1, true, "同意退未发部分", null);
        var approved = aftersale.approve(merchantId, view.id(), staff2, "资金审批通过");
        assertNotNull(approved.refundNo());
        refundGateway.createStatus = "SUCCESS";
        assertEquals("SUCCESS", refunds.executeApproved(merchantId, view.id()).status());
        return new PartialScenario(order, view.id(), shipped, packedA, packedB, historical);
    }

    private long insertPackage(ConsumerOrderService.OrderView order, long fulfillmentId,
                               long item, String packageNo, String status, int qty) {
        jdbc.update("""
                INSERT INTO logistics_package(merchant_id,fulfillment_id,order_id,warehouse_id,
                    package_no,request_key,selection_mode,status)
                VALUES(?,?,?,?,?,?,'AUTO',?)
                """, merchantId, fulfillmentId, order.orderId(), warehouse2Id,
                packageNo, "v56b-" + packageNo, status);
        long packageId = jdbc.queryForObject(
                "SELECT id FROM logistics_package WHERE merchant_id=? AND package_no=?",
                Long.class, merchantId, packageNo);
        jdbc.update("""
                INSERT INTO logistics_package_item(merchant_id,fulfillment_id,package_id,order_item_id,quantity)
                VALUES(?,?,?,?,?)
                """, merchantId, fulfillmentId, packageId, item, qty);
        return packageId;
    }

    // ---- #2 ----

    @Test
    void partialRestockRestoresExactlyTheTwoLinkedPackagesOnce() {
        var s = partialScenario();

        // Approval linked exactly the two packages it cancelled — not the
        // shipped package, not the historical manual cancel.
        var linked = jdbc.queryForList("""
                SELECT package_id FROM aftersale_cancelled_package
                WHERE merchant_id=? AND case_id=? ORDER BY package_id
                """, Long.class, merchantId, s.caseId());
        assertEquals(List.of(Math.min(s.packedA(), s.packedB()), Math.max(s.packedA(), s.packedB())), linked);
        assertEquals(96L, onHand(warehouse2Id));

        var pending = restocks.submit(merchantId, staff1,
                new AdminRefundRestockService.Command(s.order().orderNo(),
                        "v56b-restock-key-0001", "未发两件已回原仓核实可售", true));
        var approved = restocks.review(merchantId, pending.id(), staff2, true, true, "复核通过");
        assertEquals("APPROVED", approved.status());
        // Exactly 2 restored (old event-join SQL computed (1+1+1)*2=6 and
        // was blocked by the deduction of 4, or over-restored when a
        // shipped package made the deduction large enough).
        assertEquals(98L, onHand(warehouse2Id));
        assertEquals(99L, onHand(warehouseId));

        // Repeat approval by the same reviewer/note is an idempotent
        // replay; a different reviewer is rejected; neither restocks again.
        assertEquals("APPROVED",
                restocks.review(merchantId, pending.id(), staff2, true, true, "复核通过").status());
        assertThrows(BusinessException.class,
                () -> restocks.review(merchantId, pending.id(), staff1, true, true, "再次审批"));
        assertThrows(BusinessException.class, () -> restocks.submit(merchantId, staff1,
                new AdminRefundRestockService.Command(s.order().orderNo(),
                        "v56b-restock-key-0002", "重复提交恢复", true)));
        assertEquals(98L, onHand(warehouse2Id));
    }

    @Test
    void legacyPartialCaseWithoutUniqueLinkGoesToManualVerification() {
        var s = partialScenario();
        // Simulate a pre-V56 case whose backfill could not prove the link.
        jdbc.update("DELETE FROM aftersale_cancelled_package WHERE merchant_id=? AND case_id=?",
                merchantId, s.caseId());

        BusinessException ex = assertThrows(BusinessException.class, () ->
                restocks.submit(merchantId, staff1,
                        new AdminRefundRestockService.Command(s.order().orderNo(),
                                "v56b-restock-key-0003", "历史单恢复库存", true)));
        assertEquals("RESTOCK_ITEMS", ex.getCode());
        assertTrue(ex.getMessage().contains("人工核实"), ex.getMessage());
        assertEquals(96L, onHand(warehouse2Id));
    }

    @Test
    void v56BackfillLinksOnlyUniquelyProvablePackages() throws Exception {
        var s = partialScenario();
        jdbc.update("DELETE FROM aftersale_cancelled_package WHERE merchant_id=?",
                merchantId);
        // A second PARTIAL_REFUND case also claims package A in its legacy
        // event note: A becomes ambiguous and must stay unlinked, while B
        // remains uniquely provable. The historical manual cancel and the
        // shipped package must never be linked.
        jdbc.update("""
                INSERT INTO aftersale_case(merchant_id,order_id,customer_id,case_type,status,reason,amount)
                VALUES(?,?,?,'PARTIAL_REFUND','APPROVED','另一部分退款',50.00)
                """, merchantId, s.order().orderId(), customerId);
        long otherCase = jdbc.queryForObject(
                "SELECT MAX(id) FROM aftersale_case WHERE merchant_id=?", Long.class, merchantId);
        long fulfillmentId = jdbc.queryForObject(
                "SELECT fulfillment_id FROM logistics_package WHERE merchant_id=? AND id=?",
                Long.class, merchantId, s.packedA());
        jdbc.update("""
                INSERT INTO order_fulfillment_event
                    (merchant_id,fulfillment_id,order_id,warehouse_id,operator_id,actor_type,action,note)
                VALUES(?,?,?,?,?,'STAFF','PACKAGE_CANCEL',?)
                """, merchantId, fulfillmentId, s.order().orderId(), warehouse2Id, staff1,
                "[" + s.order().orderNo() + "/V56B-PKG-A] 部分发货退未发部分，售后单 #"
                        + otherCase + " 资金审批取消未发货包裹");

        // Execute the actual backfill INSERT shipped in the V56 migration.
        String migration = new ClassPathResource(
                "db/migration/V56__aftersale_cancelled_package_link.sql")
                .getContentAsString(StandardCharsets.UTF_8);
        String backfill = migration.substring(migration.indexOf("INSERT INTO aftersale_cancelled_package"));
        jdbc.execute(backfill);

        var linked = jdbc.queryForList("""
                SELECT package_id FROM aftersale_cancelled_package WHERE merchant_id=?
                """, Long.class, merchantId);
        assertEquals(List.of(s.packedB()), linked);
    }

    // ---- #4 ----

    @Test
    void aftersaleTransactionsUseReadCommitted() throws Exception {
        var field = AdminAftersaleService.class.getDeclaredField("tx");
        field.setAccessible(true);
        TransactionTemplate tx = (TransactionTemplate) field.get(aftersale);
        assertEquals(TransactionDefinition.ISOLATION_READ_COMMITTED, tx.getIsolationLevel());
    }

    @Test
    void cancelApprovalFailureRollsBackFulfillmentCancellation() {
        var order = createOrder(2); // payable 110, PAID / UNFULFILLED
        settle(order);
        jdbc.update("INSERT INTO shipping_task(merchant_id,order_id,warehouse_id,status,created_by,packed_by,packed_at) VALUES(?,?,?,'PACKED',?,?,NOW(3))",
                merchantId, order.orderId(), warehouseId, staff1, staff1);
        // Fault injection: a legacy PENDING REFUND_ONLY case whose amount
        // exceeds the payable. The pre-cancel payment check (want=payable)
        // passes, fulfillment gets cancelled, then finance approval fails
        // the refund cap — the whole transaction must roll back.
        jdbc.update("""
                INSERT INTO aftersale_case(merchant_id,order_id,customer_id,case_type,status,reason,amount)
                VALUES(?,?,?,'REFUND_ONLY','PENDING','历史取消申请',999.00)
                """, merchantId, order.orderId(), customerId);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> aftersale.autoApproveCancelRefund(merchantId, order.orderNo(), customerId));
        assertEquals("AFTERSALE_REFUND_EXCEEDED", ex.getCode());

        // Nothing committed: task still PACKED, case still PENDING, no
        // refund obligation, no package links.
        assertEquals("PACKED", jdbc.queryForObject(
                "SELECT status FROM shipping_task WHERE merchant_id=? AND order_id=?",
                String.class, merchantId, order.orderId()));
        assertEquals("PENDING", jdbc.queryForObject(
                "SELECT status FROM aftersale_case WHERE merchant_id=? AND order_id=?",
                String.class, merchantId, order.orderId()));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM payment_refund WHERE merchant_id=?", Integer.class, merchantId));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM aftersale_cancelled_package WHERE merchant_id=?",
                Integer.class, merchantId));
    }

    @Test
    void concurrentDuplicateCancelWritesOneRefundObligation() throws Exception {
        var order = createOrder(2);
        settle(order);
        jdbc.update("INSERT INTO shipping_task(merchant_id,order_id,warehouse_id,status,created_by,packed_by,packed_at) VALUES(?,?,?,'PACKED',?,?,NOW(3))",
                merchantId, order.orderId(), warehouseId, staff1, staff1);

        Callable<Long> cancel = () -> aftersale
                .autoApproveCancelRefund(merchantId, order.orderNo(), customerId).id();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(cancel);
            var second = pool.submit(cancel);
            assertEquals(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS));
        }
        // Sequential repeat is also idempotent.
        aftersale.autoApproveCancelRefund(merchantId, order.orderNo(), customerId);

        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM aftersale_case WHERE merchant_id=? AND order_id=?",
                Integer.class, merchantId, order.orderId()));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM payment_refund WHERE merchant_id=?", Integer.class, merchantId));
        assertEquals("APPROVED", jdbc.queryForObject(
                "SELECT status FROM aftersale_case WHERE merchant_id=? AND order_id=?",
                String.class, merchantId, order.orderId()));
        assertEquals("CANCELLED", jdbc.queryForObject(
                "SELECT status FROM shipping_task WHERE merchant_id=? AND order_id=?",
                String.class, merchantId, order.orderId()));
    }

    @Test
    void shipmentWinningOrderLockMakesCancelRejectWithoutSideEffects() throws Exception {
        var order = createOrder(2);
        settle(order);
        jdbc.update("INSERT INTO shipping_task(merchant_id,order_id,warehouse_id,status,created_by) VALUES(?,?,?,'PACKED',?)",
                merchantId, order.orderId(), warehouseId, staff1);

        // Simulate the ship path: it locks sales_order first and commits
        // SHIPPED while the cancel waits on the same row lock. Under
        // READ_COMMITTED the cancel then re-reads the shipped state and
        // rejects; it must not cancel anything or create a refund.
        TransactionTemplate shipTx = new TransactionTemplate(tm);
        shipTx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var ship = pool.submit(() -> shipTx.executeWithoutResult(s -> {
                jdbc.queryForObject(
                        "SELECT id FROM sales_order WHERE merchant_id=? AND id=? FOR UPDATE",
                        Long.class, merchantId, order.orderId());
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                jdbc.update("""
                        UPDATE sales_order SET order_status='SHIPPED',fulfillment_status='SHIPPED'
                        WHERE merchant_id=? AND id=?
                        """, merchantId, order.orderId());
                jdbc.update("""
                        UPDATE shipping_task SET status='SHIPPED',carrier_code='zhongtong',
                            tracking_no='V56BTRACK002',shipped_by=?,shipped_at=NOW(3)
                        WHERE merchant_id=? AND order_id=?
                        """, staff1, merchantId, order.orderId());
            }));
            Thread.sleep(150); // let the ship transaction take the lock first
            var cancel = pool.submit(() -> {
                try {
                    aftersale.autoApproveCancelRefund(merchantId, order.orderNo(), customerId);
                    return "APPROVED";
                } catch (BusinessException e) {
                    return e.getCode();
                }
            });
            ship.get(30, TimeUnit.SECONDS);
            assertEquals("ORDER_CANCEL_SHIPPED", cancel.get(30, TimeUnit.SECONDS));
        }
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM aftersale_case WHERE merchant_id=? AND order_id=?",
                Integer.class, merchantId, order.orderId()));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM payment_refund WHERE merchant_id=?", Integer.class, merchantId));
        assertEquals("SHIPPED", jdbc.queryForObject(
                "SELECT status FROM shipping_task WHERE merchant_id=? AND order_id=?",
                String.class, merchantId, order.orderId()));
    }

    private static final class FakePayGateway implements WechatPayGateway {
        @Override public boolean isEnabled() { return true; }
        @Override public String appId() { return "wx-v56b-it"; }
        @Override public String merchantId() { return "1900000001"; }
        @Override public PaymentInvocation createPrepay(String outTradeNo, int totalFen,
                String openid, String description, String timeExpire) {
            throw new UnsupportedOperationException();
        }
        @Override public Transaction query(String outTradeNo) {
            Transaction tx = new Transaction();
            tx.setAppid("wx-v56b-it");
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
                    "rf-" + outRefundNo, "SUCCESS", 0L, 0L, "CNY");
        }
        @Override public String parseRefundNotification(String serial, String nonce,
                String signature, String timestamp, String signType, String body) {
            throw new UnsupportedOperationException();
        }
    }
}
