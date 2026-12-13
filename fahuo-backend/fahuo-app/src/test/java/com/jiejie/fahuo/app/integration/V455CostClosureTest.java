package com.jiejie.fahuo.app.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.service.AdminAftersaleService;
import com.jiejie.fahuo.app.service.AdminCostService;
import com.jiejie.fahuo.app.service.AdminPurchaseService;
import com.jiejie.fahuo.app.service.AdminWarehouseService;
import com.jiejie.fahuo.app.service.ConsumerAddressService;
import com.jiejie.fahuo.app.service.ConsumerCartService;
import com.jiejie.fahuo.app.service.ConsumerOrderService;
import com.jiejie.fahuo.app.service.ConsumerPaymentService;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V45-5 cost-accounting closure:
 * a) multi-warehouse sale cost is the sum of each warehouse's own cost;
 * b) unknown-cost stock excludes the order (MISSING_COST), never zero;
 * c) cost adjustment needs an independent reviewer and a current version
 *    (COST_SELF_REVIEW / COST_STALE);
 * d) purchase returns leave at the purchase unit cost (PURCHASE_COST),
 *    not at the warehouse weighted average;
 * e) a partial return restocks at the original sale cost even after the
 *    current average moved, and the order report nets it
 *    (netCost = saleCost - restoredCost) instead of excluding the order;
 * f) repeated partial restocks never restore more than the original sale
 *    cost; the last one absorbs the rounding remainder;
 * g) transfer cost follows the goods to the target warehouse;
 * h) per warehouse, cost_value reconciles with SUM(inventory_cost_flow
 *    .cost_delta) and cost_qty with on_hand_qty after mixed movements.
 *
 * Assembly mirrors V454ConcurrencyClosureTest (Testcontainers MySQL 8.4,
 * Flyway clean+migrate, hand-assembled services, stock built through
 * approved warehouse/purchase operations) plus the fake-WeChat settlement
 * of V45PackageWaybillServiceIntegrationTest. Partial returns go through
 * the real AdminAftersaleService chain (submitPartialItems -> review ->
 * sendReturn -> inspectItems -> approve), which restocks through
 * AdminWarehouseService.applyAftersaleRestock; only the shipped/signed
 * order state and the refund SUCCESS outcome are fixtures, as in
 * V453PartialReturnClosureTest. Selling price is 50, shipping fee 0, so
 * paid_amount == payable_amount and no order is payment-excluded.
 * Docker is mandatory.
 */
@Testcontainers
class V455CostClosureTest {
    private static final String MERCHANT_CODE = "v455-it";
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_v455_it")
            .withUsername("test")
            .withPassword("test")
            .withEnv("MYSQL_ROOT_HOST", "%");

    private JdbcTemplate jdbc;
    private DataSourceTransactionManager tm;
    private AdminWarehouseService warehouses;
    private AdminPurchaseService purchases;
    private AdminCostService costs;
    private AdminAftersaleService aftersale;
    private ConsumerOrderService orders;
    private ConsumerCartService carts;
    private ConsumerPaymentService payments;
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
        costs = new AdminCostService(jdbc, tm, logs);
        aftersale = new AdminAftersaleService(jdbc, tm, logs, warehouses);
        seed();
        payments = new ConsumerPaymentService(jdbc, new FakePayGateway(), orders,
                new ObjectMapper(), tm, MERCHANT_CODE);
    }

    private void seed() {
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name,status) VALUES(?, 'V455 测试商家',1)",
                MERCHANT_CODE);
        merchantId = jdbc.queryForObject("SELECT id FROM sys_merchant WHERE merchant_code=?",
                Long.class, MERCHANT_CODE);
        for (String name : List.of("v455-admin-1", "v455-admin-2")) {
            jdbc.update("""
                    INSERT INTO sys_staff(merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                    VALUES(?,?,'test-only-hash',?,1,0,NOW(3))
                    """, merchantId, name, name);
        }
        staff1 = jdbc.queryForObject("SELECT id FROM sys_staff WHERE merchant_id=? AND username='v455-admin-1'",
                Long.class, merchantId);
        staff2 = jdbc.queryForObject("SELECT id FROM sys_staff WHERE merchant_id=? AND username='v455-admin-2'",
                Long.class, merchantId);
        jdbc.update("INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status) VALUES(?,'V455-CUSTOMER','v455-openid','V455 测试客户',1)",
                merchantId);
        customerId = jdbc.queryForObject("SELECT id FROM customer WHERE merchant_id=? AND wx_openid='v455-openid'",
                Long.class, merchantId);
        principal = new ConsumerPrincipal(customerId, merchantId, "V455 测试客户");
        jdbc.update("INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price) VALUES(?,'V455-STYLE','V455-STYLE',1,0,50.00)",
                merchantId);
        long productId = jdbc.queryForObject("SELECT id FROM product WHERE merchant_id=? AND style_code='V455-STYLE'",
                Long.class, merchantId);
        jdbc.update("INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status) VALUES(?,?,'V455-SKU','蓝色','XL',1)",
                merchantId, productId);
        skuId = jdbc.queryForObject("SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='V455-SKU'",
                Long.class, merchantId);
        warehouseId = warehouses.saveWarehouse(merchantId, null, staff1,
                new AdminWarehouseService.WarehouseCommand("V455-WH", "V455 主仓", null, 1, true, 0)).id();
        warehouse2Id = warehouses.saveWarehouse(merchantId, null, staff1,
                new AdminWarehouseService.WarehouseCommand("V455-WH2", "V455 第二仓", null, 1, false, 1)).id();
        jdbc.update("INSERT INTO merchant_shipping_config(merchant_id,flat_shipping_fee,status) VALUES(?,0.00,1)",
                merchantId);
        ConsumerAddressService addresses = new ConsumerAddressService(jdbc, MERCHANT_CODE);
        ConsumerPriceQuoteService quotes = new ConsumerPriceQuoteService(
                jdbc, new SchemeEPricingService(jdbc), MERCHANT_CODE);
        carts = new ConsumerCartService(jdbc, quotes, MERCHANT_CODE);
        orders = new ConsumerOrderService(jdbc, quotes, addresses, MERCHANT_CODE);
        ReflectionTestUtils.setField(orders, "multiWarehouseCheckoutEnabled", true);
        var address = tx().execute(s -> addresses.create(principal,
                new ConsumerAddressService.AddressCommand("张三", "13800138000", "浙江省", "杭州市",
                        "余杭区", "文一西路100号", null, true)));
        addressId = address.id();
    }

    // ---- helpers ----

    private TransactionTemplate tx() {
        TransactionTemplate template = new TransactionTemplate(tm);
        template.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return template;
    }

    /** Request keys must match [A-Za-z0-9_-]{16,64} in every service. */
    private String key(String prefix) {
        return "v455-" + prefix + "-" + String.format("%04d", sequence.incrementAndGet());
    }

    private void assertMoney(String expected, BigDecimal actual) {
        assertNotNull(actual, "expected money " + expected + " but was null");
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                "expected " + expected + " but was " + actual);
    }

    private void assertBusiness(String code, Executable executable) {
        BusinessException ex = assertThrows(BusinessException.class, executable);
        assertEquals(code, ex.getCode());
    }

    private Map<String, Object> inventory(long warehouse) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT on_hand_qty,reserved_qty,cost_qty,cost_value FROM inventory
                WHERE merchant_id=? AND warehouse_id=? AND sku_id=?
                """, merchantId, warehouse, skuId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private long onHand(long warehouse) {
        Map<String, Object> row = inventory(warehouse);
        return row == null ? 0 : ((Number) row.get("on_hand_qty")).longValue();
    }

    private BigDecimal costValue(long warehouse) {
        Map<String, Object> row = inventory(warehouse);
        return row == null ? null : (BigDecimal) row.get("cost_value");
    }

    private void inbound(long warehouse, long quantity) {
        var operation = warehouses.submit(merchantId, staff1,
                new AdminWarehouseService.OperationCommand(
                        key("op-inbound"), "INBOUND", warehouse, null, skuId, quantity,
                        "V455 手工入库（无成本）"));
        assertEquals("APPROVED",
                warehouses.review(merchantId, operation.id(), staff2, true, "通过").status());
    }

    private void transfer(long source, long target, long quantity) {
        var operation = warehouses.submit(merchantId, staff1,
                new AdminWarehouseService.OperationCommand(
                        key("op-transfer"), "TRANSFER", source, target, skuId, quantity,
                        "V455 调拨"));
        assertEquals("APPROVED",
                warehouses.review(merchantId, operation.id(), staff2, true, "通过").status());
    }

    private record PurchaseFixture(long orderId, long itemId) {}

    /** Approved purchase order, not yet received. */
    private PurchaseFixture createPurchase(long warehouse, long quantity, String unitCost) {
        var supplier = purchases.saveSupplier(merchantId, null, staff1,
                new AdminPurchaseService.SupplierCommand(key("SUP"), "V455 供货商",
                        "联系人", "13800138000", null, null, 1));
        var order = purchases.create(merchantId, staff1, new AdminPurchaseService.Create(
                key("purchase"), supplier.id(), warehouse, null,
                List.of(new AdminPurchaseService.Line(skuId, quantity, new BigDecimal(unitCost)))));
        purchases.reviewOrder(merchantId, order.id(), staff2, true, "确认采购");
        long itemId = purchases.detail(merchantId, order.id()).items().get(0).id();
        return new PurchaseFixture(order.id(), itemId);
    }

    /** Submit + approve one purchase movement; returns the movement id. */
    private long purchaseMove(PurchaseFixture purchase, String type, long quantity) {
        var movement = purchases.submitMove(merchantId, purchase.orderId(), staff1,
                new AdminPurchaseService.MoveCommand(key("move-" + type.toLowerCase()),
                        purchase.itemId(), type, quantity, "V455 " + type));
        assertEquals("APPROVED", purchases.reviewMove(
                merchantId, purchase.orderId(), movement.id(), staff2, true, "核实通过").status());
        return movement.id();
    }

    /** Purchase and fully receive; stock carries the purchase cost. */
    private PurchaseFixture purchaseReceive(long warehouse, long quantity, String unitCost) {
        PurchaseFixture purchase = createPurchase(warehouse, quantity, unitCost);
        purchaseMove(purchase, "RECEIVE", quantity);
        return purchase;
    }

    private ConsumerOrderService.OrderView paidOrder(int quantity) {
        tx().executeWithoutResult(s -> carts.addItem(principal, skuId, quantity, null));
        var confirmation = orders.getConfirmation(principal, addressId);
        assertTrue(confirmation.canCreateOrder(),
                "confirmation blocked: " + confirmation.blockingReasons());
        var order = tx().execute(s -> orders.createOrder(principal, addressId,
                key("order-request"), "", confirmation.confirmationFingerprint()));
        settle(order);
        return order;
    }

    private void settle(ConsumerOrderService.OrderView order) {
        int n = sequence.incrementAndGet();
        String tradeNo = String.format("V455IT%026d", n);
        jdbc.update("""
                INSERT INTO payment_transaction
                    (merchant_id,order_id,customer_id,payment_channel,attempt_no,out_trade_no,amount,currency,status)
                VALUES(?,?,?,'WECHAT',1,?,?,'CNY','PREPAY')
                """, merchantId, order.orderId(), customerId, tradeNo, order.payableAmount());
        Transaction settled = new Transaction();
        settled.setAppid("wx-v455-it");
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
        payer.setOpenid("v455-openid");
        settled.setPayer(payer);
        settled.setSuccessTime(OffsetDateTime.now(ZoneOffset.ofHours(8)).toString());
        payments.handleVerifiedNotification(settled);
        assertEquals(0, order.payableAmount().compareTo(jdbc.queryForObject(
                "SELECT paid_amount FROM sales_order WHERE merchant_id=? AND id=?",
                BigDecimal.class, merchantId, order.orderId())),
                "paid_amount must equal payable_amount (shipping fee 0)");
    }

    private LocalDate today() {
        return LocalDate.now(SHANGHAI);
    }

    private AdminCostService.OrderCost orderCost(long orderId) {
        return costs.orders(merchantId, today().minusDays(1), today(), 1, 100).items().stream()
                .filter(o -> o.id() == orderId).findFirst()
                .orElseThrow(() -> new AssertionError("order " + orderId + " missing from cost cohort"));
    }

    private AdminCostService.Report report() {
        return costs.report(merchantId, today().minusDays(1), today());
    }

    /**
     * One real partial return of {@code quantity} sellable pieces through
     * AdminAftersaleService; the signed state and the refund SUCCESS are
     * fixtures (no WeChat refund call), everything else is the real chain
     * including the applyAftersaleRestock cost flow. Returns the case id.
     */
    private long partialReturn(ConsumerOrderService.OrderView order, int quantity) {
        jdbc.update("""
                UPDATE sales_order SET order_status='COMPLETED',fulfillment_status='SIGNED',
                    completed_at=NOW(3)
                WHERE merchant_id=? AND id=?
                """, merchantId, order.orderId());
        long itemId = jdbc.queryForObject(
                "SELECT id FROM sales_order_item WHERE merchant_id=? AND order_id=? AND sku_id=?",
                Long.class, merchantId, order.orderId(), skuId);
        var submitted = aftersale.submitPartialItems(principal, order.orderNo(), "部分退货",
                List.of(new AdminAftersaleService.ItemQty(itemId, quantity)));
        aftersale.review(merchantId, submitted.id(), staff1, true, "同意退货", "寄回原仓，退货运费自付");
        aftersale.sendReturn(principal, order.orderNo(), submitted.id(), "SF",
                "V455RETURN" + String.format("%04d", sequence.incrementAndGet()));
        aftersale.inspectItems(merchantId, submitted.id(), staff1,
                List.of(new AdminAftersaleService.ItemInspection(itemId, quantity, quantity, 0)),
                "实收可售，回原仓");
        var approved = aftersale.approve(merchantId, submitted.id(), staff2, "资金审批通过");
        assertEquals("APPROVED", approved.status());
        assertNotNull(approved.refundNo());
        jdbc.update("UPDATE payment_refund SET status='SUCCESS' WHERE merchant_id=? AND out_refund_no=?",
                merchantId, approved.refundNo());
        return submitted.id();
    }

    /** Cost-flow row of one inventory_txn reference, e.g. AFTERSALE_CASE/<id>. */
    private Map<String, Object> costFlow(String referenceType, long referenceId, long warehouse) {
        return jdbc.queryForMap("""
                SELECT c.cost_delta,c.basis FROM inventory_txn t
                JOIN inventory_cost_flow c ON c.merchant_id=t.merchant_id AND c.flow_id=t.id
                WHERE t.merchant_id=? AND t.reference_type=? AND t.reference_id=?
                  AND t.warehouse_id=? AND t.sku_id=?
                """, merchantId, referenceType, referenceId, warehouse, skuId);
    }

    // ---- a) multi-warehouse sale cost ----

    @Test
    void multiWarehouseSaleCostSumsEachWarehouseOwnCost() {
        purchaseReceive(warehouseId, 10, "20.00");
        purchaseReceive(warehouse2Id, 10, "30.00");
        assertMoney("200", costValue(warehouseId));
        assertMoney("300", costValue(warehouse2Id));

        // Neither warehouse alone can fulfil 11, so the split is A10 + B1.
        var order = paidOrder(11);
        assertMoney("550", order.payableAmount());
        assertEquals(0, onHand(warehouseId));
        assertEquals(9, onHand(warehouse2Id));
        assertMoney("0", costValue(warehouseId));
        assertMoney("270", costValue(warehouse2Id));

        var row = orderCost(order.orderId());
        assertNull(row.excludedReason());
        assertMoney("230", row.saleCost()); // 10*20 + 1*30
        assertMoney("0", row.restoredCost());
        assertMoney("230", row.netCost());
        assertMoney("320", row.contribution()); // 550 - 230

        var report = report();
        assertEquals(1, report.orders());
        assertEquals(1, report.knownOrders());
        assertEquals(0, report.excludedOrders());
        assertMoney("230", report.knownNetCost());
        assertMoney("320", report.knownContribution());
    }

    // ---- b) unknown cost excludes, never zero ----

    @Test
    void unknownCostStockExcludesOrderInsteadOfCountingZero() {
        inbound(warehouseId, 5);
        assertNull(costValue(warehouseId), "manual inbound must not invent a cost");
        assertEquals(1, costs.stocks(merchantId, warehouseId, skuId, true, 1, 20).total());

        var order = paidOrder(2);
        assertEquals(3, onHand(warehouseId));
        assertNull(costValue(warehouseId), "unknown cost stays unknown after deduction");
        var stock = costs.stocks(merchantId, warehouseId, skuId, false, 1, 20).items().get(0);
        assertNull(stock.value());
        assertNull(stock.averageCost());

        var row = orderCost(order.orderId());
        assertEquals("MISSING_COST", row.excludedReason());
        assertNull(row.saleCost());
        assertNull(row.netCost());
        assertNull(row.contribution());

        var report = report();
        assertEquals(1, report.orders());
        assertEquals(0, report.knownOrders());
        assertEquals(1, report.excludedOrders());
        assertMoney("0", report.knownNetCost());
        assertMoney("0", report.knownContribution());
    }

    // ---- c) cost adjustment review ----

    @Test
    void costAdjustmentNeedsIndependentReviewerAndCurrentVersion() {
        inbound(warehouseId, 10);
        long inventoryId = costs.stocks(merchantId, warehouseId, skuId, true, 1, 20)
                .items().get(0).id();

        var adjustment = costs.submit(merchantId, staff1, new AdminCostService.Command(
                inventoryId, key("cost-adjust"), new BigDecimal("200.00"), "期初成本凭证"));
        assertBusiness("COST_SELF_REVIEW",
                () -> costs.review(merchantId, adjustment.id(), staff1, true, "自审"));
        assertEquals("APPROVED",
                costs.review(merchantId, adjustment.id(), staff2, true, "凭证核实").status());
        var stock = costs.stocks(merchantId, warehouseId, skuId, false, 1, 20).items().get(0);
        assertMoney("200", stock.value());
        assertMoney("20", stock.averageCost());
        assertEquals(0, costs.stocks(merchantId, warehouseId, skuId, true, 1, 20).total());

        // Two pending adjustments on the same version: approving the second
        // makes the first stale, and its approval must be refused.
        var stale = costs.submit(merchantId, staff1, new AdminCostService.Command(
                inventoryId, key("cost-adjust"), new BigDecimal("110.00"), "旧版本调整"));
        var fresh = costs.submit(merchantId, staff1, new AdminCostService.Command(
                inventoryId, key("cost-adjust"), new BigDecimal("120.00"), "新版本调整"));
        costs.review(merchantId, fresh.id(), staff2, true, "核实");
        assertMoney("120", costValue(warehouseId));
        assertBusiness("COST_STALE",
                () -> costs.review(merchantId, stale.id(), staff2, true, "旧版本"));
        assertMoney("120", costValue(warehouseId));
        assertEquals("PENDING", jdbc.queryForObject(
                "SELECT status FROM inventory_cost_adjustment WHERE merchant_id=? AND id=?",
                String.class, merchantId, stale.id()));
    }

    // ---- d) purchase return at purchase cost ----

    @Test
    void purchaseReturnLeavesAtPurchaseCostNotWeightedAverage() {
        PurchaseFixture first = purchaseReceive(warehouseId, 10, "20.00");
        purchaseReceive(warehouseId, 10, "40.00");
        assertEquals(20, onHand(warehouseId));
        assertMoney("600", costValue(warehouseId)); // weighted average 30

        long movementId = purchaseMove(first, "RETURN", 5);
        assertEquals(15, onHand(warehouseId));
        // 600 - 5*20 = 500 at the purchase price; the weighted average
        // would give 600 - 5*30 = 450.
        assertMoney("500", costValue(warehouseId));

        Map<String, Object> flow = costFlow("PURCHASE_MOVEMENT", movementId, warehouseId);
        assertMoney("-100", (BigDecimal) flow.get("cost_delta"));
        assertEquals("PURCHASE_COST", flow.get("basis"));
    }

    // ---- e) partial return restores original sale cost ----

    @Test
    void partialReturnRestoresOriginalSaleCostAndReportNetsIt() {
        purchaseReceive(warehouseId, 10, "20.00");
        var order = paidOrder(4);
        assertMoney("80", orderCost(order.orderId()).saleCost());
        assertEquals(6, onHand(warehouseId));
        assertMoney("120", costValue(warehouseId));

        // Move the current average well away from the original 20/piece:
        // 16 pieces, cost 620, average 38.75.
        purchaseReceive(warehouseId, 10, "50.00");
        assertEquals(16, onHand(warehouseId));
        assertMoney("620", costValue(warehouseId));

        long caseId = partialReturn(order, 2);
        assertEquals(18, onHand(warehouseId));
        // Restored at the original 20/piece, not the current 38.75 average.
        assertMoney("660", costValue(warehouseId));
        Map<String, Object> flow = costFlow("AFTERSALE_CASE", caseId, warehouseId);
        assertMoney("40", (BigDecimal) flow.get("cost_delta"));
        assertEquals("ORIGINAL_SALE_COST", flow.get("basis"));

        // The partially returned order stays in the report, netted.
        var row = orderCost(order.orderId());
        assertNull(row.excludedReason());
        assertMoney("80", row.saleCost());
        assertMoney("40", row.restoredCost());
        assertMoney("40", row.netCost());
        assertMoney("100", row.refunded()); // 2 * 50, shipping fee 0
        assertMoney("60", row.contribution()); // 200 paid - 100 refunded - 40 net cost

        var report = report();
        assertEquals(1, report.knownOrders());
        assertEquals(0, report.excludedOrders());
        assertMoney("40", report.knownNetCost());
        assertMoney("60", report.knownContribution());
    }

    // ---- f) repeated partial restocks cap at original sale cost ----

    @Test
    void repeatedPartialRestocksNeverExceedOriginalSaleCost() {
        // 3 pieces carrying a total cost of exactly 100 (33.33333333 each):
        // pro-rata restores of 1 piece round to 33.33333333, so three of
        // them would total 99.99999999 without a final rounding top-up.
        inbound(warehouseId, 3);
        long inventoryId = costs.stocks(merchantId, warehouseId, skuId, true, 1, 20)
                .items().get(0).id();
        var adjustment = costs.submit(merchantId, staff1, new AdminCostService.Command(
                inventoryId, key("cost-adjust"), new BigDecimal("100.00"), "期初成本凭证"));
        costs.review(merchantId, adjustment.id(), staff2, true, "凭证核实");

        var order = paidOrder(3);
        assertMoney("100", orderCost(order.orderId()).saleCost());
        assertEquals(0, onHand(warehouseId));
        assertMoney("0", costValue(warehouseId));

        BigDecimal restoredTotal = BigDecimal.ZERO;
        for (int i = 0; i < 3; i++) {
            long caseId = partialReturn(order, 1);
            BigDecimal delta = (BigDecimal) costFlow("AFTERSALE_CASE", caseId, warehouseId)
                    .get("cost_delta");
            assertTrue(delta.signum() > 0, "restock " + i + " restored nothing");
            restoredTotal = restoredTotal.add(delta);
            assertTrue(restoredTotal.compareTo(new BigDecimal("100")) <= 0,
                    "cumulative restored cost exceeded the original sale cost: " + restoredTotal);
        }
        assertMoney("100", restoredTotal);
        assertEquals(3, onHand(warehouseId));
        assertMoney("100", costValue(warehouseId));

        var row = orderCost(order.orderId());
        assertNull(row.excludedReason());
        assertMoney("100", row.saleCost());
        assertMoney("100", row.restoredCost());
        assertMoney("0", row.netCost());
        assertMoney("150", row.refunded());
        assertMoney("0", row.contribution()); // 150 paid - 150 refunded - 0 net cost
    }

    // ---- g) transfer cost follows the goods ----

    @Test
    void transferCostFollowsGoodsToTargetWarehouse() {
        purchaseReceive(warehouseId, 10, "20.00");
        transfer(warehouseId, warehouse2Id, 4);

        assertEquals(6, onHand(warehouseId));
        assertMoney("120", costValue(warehouseId));
        assertEquals(4, onHand(warehouse2Id));
        assertMoney("80", costValue(warehouse2Id));

        Map<String, Object> in = jdbc.queryForMap("""
                SELECT c.cost_delta,c.basis FROM inventory_txn t
                JOIN inventory_cost_flow c ON c.merchant_id=t.merchant_id AND c.flow_id=t.id
                WHERE t.merchant_id=? AND t.warehouse_id=? AND t.sku_id=? AND t.txn_type='TRANSFER_IN'
                """, merchantId, warehouse2Id, skuId);
        assertMoney("80", (BigDecimal) in.get("cost_delta"));
        assertEquals("TRANSFER_COST", in.get("basis"));
    }

    // ---- h) cost ledger reconciliation ----

    @Test
    void mixedMovementsReconcileCostLedgerPerWarehouse() {
        purchaseReceive(warehouseId, 10, "20.00");          // A: 10 / 200
        transfer(warehouseId, warehouse2Id, 4);             // A: 6 / 120, B: 4 / 80
        PurchaseFixture second = purchaseReceive(warehouse2Id, 6, "50.00"); // B: 10 / 380
        purchaseMove(second, "RETURN", 2);                  // B: 8 / 280 at purchase cost
        // 9 pieces: neither A6 nor B8 alone can fulfil, so split A6 + B3
        // (single-warehouse-first would take all 7 from B for a 7 order).
        var order = paidOrder(9);
        assertMoney("225", orderCost(order.orderId()).saleCost()); // 6*20 + 3*(280/8)
        assertEquals(0, onHand(warehouseId));
        assertEquals(5, onHand(warehouse2Id));
        assertMoney("0", costValue(warehouseId));
        assertMoney("175", costValue(warehouse2Id));

        for (long warehouse : List.of(warehouseId, warehouse2Id)) {
            Map<String, Object> row = inventory(warehouse);
            assertNotNull(row, "inventory row missing, warehouse " + warehouse);
            assertEquals(((Number) row.get("on_hand_qty")).longValue(),
                    ((Number) row.get("cost_qty")).longValue(),
                    "cost_qty != on_hand_qty, warehouse " + warehouse);
            BigDecimal flowSum = jdbc.queryForObject("""
                    SELECT COALESCE(SUM(c.cost_delta),0) FROM inventory_txn t
                    JOIN inventory_cost_flow c ON c.merchant_id=t.merchant_id AND c.flow_id=t.id
                    WHERE t.merchant_id=? AND t.warehouse_id=? AND t.sku_id=?
                    """, BigDecimal.class, merchantId, warehouse, skuId);
            assertEquals(0, ((BigDecimal) row.get("cost_value")).compareTo(flowSum),
                    "cost_value != SUM(cost_delta), warehouse " + warehouse);
            // Every physical movement of a known-cost warehouse is valued.
            assertEquals(0, jdbc.queryForObject("""
                    SELECT COUNT(*) FROM inventory_txn t
                    LEFT JOIN inventory_cost_flow c ON c.merchant_id=t.merchant_id AND c.flow_id=t.id
                    WHERE t.merchant_id=? AND t.warehouse_id=? AND t.sku_id=?
                      AND t.on_hand_delta<>0 AND (c.cost_delta IS NULL OR c.basis='UNKNOWN')
                    """, Long.class, merchantId, warehouse, skuId),
                    "unvalued movement, warehouse " + warehouse);
        }
    }

    private static final class FakePayGateway implements WechatPayGateway {
        @Override public boolean isEnabled() { return true; }
        @Override public String appId() { return "wx-v455-it"; }
        @Override public String merchantId() { return "1900000001"; }
        @Override public PaymentInvocation createPrepay(String outTradeNo, int totalFen,
                String openid, String description, String timeExpire) {
            throw new UnsupportedOperationException("V455 must not call WeChat");
        }
        @Override public Transaction query(String outTradeNo) {
            throw new UnsupportedOperationException("V455 must not query WeChat");
        }
        @Override public void close(String outTradeNo) {
            throw new UnsupportedOperationException("V455 must not close WeChat orders");
        }
        @Override public Transaction parseNotification(String serial, String nonce,
                String signature, String timestamp, String signatureType, String rawBody) {
            throw new UnsupportedOperationException("V455 supplies a verified notification fixture");
        }
    }
}
