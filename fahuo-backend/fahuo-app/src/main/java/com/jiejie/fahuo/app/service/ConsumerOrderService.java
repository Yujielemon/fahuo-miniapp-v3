package com.jiejie.fahuo.app.service;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsGateway;
import com.jiejie.fahuo.app.service.ConsumerAddressService.AddressView;
import com.jiejie.fahuo.app.wechat.WechatLogisticsGateway;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService.QuoteItemCommand;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService.QuoteLine;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService.QuoteResult;
import com.jiejie.fahuo.product.StockLevel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class ConsumerOrderService {
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(ConsumerOrderService.class);
    private static final int MAX_ORDER_LINES = 50;
    private static final int PAYMENT_TIMEOUT_MINUTES = 15;
    private static final BigDecimal ZERO = new BigDecimal("0.00");
    private static final DateTimeFormatter ORDER_TIME = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    private final JdbcTemplate jdbc;
    private final ConsumerPriceQuoteService quotes;
    private final ConsumerAddressService addresses;
    private final ObjectMapper objectMapper;
    private final String merchantCode;
    private final WechatLogisticsGateway wechatLogistics;
    private final Kuaidi100LogisticsGateway kuaidi100;
    // Experimental checkout only. Keep disabled until package-level fulfillment is ready.
    @Value("${fahuo.consumer.multi-warehouse-checkout-enabled:false}")
    private boolean multiWarehouseCheckoutEnabled;

    public ConsumerOrderService(
            JdbcTemplate jdbc,
            ConsumerPriceQuoteService quotes,
            ConsumerAddressService addresses,
            @Value("${fahuo.consumer.merchant-code:fahuo}") String merchantCode
    ) {
        this(jdbc, quotes, addresses, new ObjectMapper(), merchantCode, null, null);
    }

    public ConsumerOrderService(
            JdbcTemplate jdbc,
            ConsumerPriceQuoteService quotes,
            ConsumerAddressService addresses,
            ObjectMapper objectMapper,
            @Value("${fahuo.consumer.merchant-code:fahuo}") String merchantCode
    ) {
        this(jdbc, quotes, addresses, objectMapper, merchantCode, null, null);
    }

    @Autowired
    public ConsumerOrderService(
            JdbcTemplate jdbc,
            ConsumerPriceQuoteService quotes,
            ConsumerAddressService addresses,
            ObjectMapper objectMapper,
            @Value("${fahuo.consumer.merchant-code:fahuo}") String merchantCode,
            WechatLogisticsGateway wechatLogistics,
            Kuaidi100LogisticsGateway kuaidi100
    ) {
        this.jdbc = jdbc;
        this.quotes = quotes;
        this.addresses = addresses;
        this.objectMapper = objectMapper;
        this.merchantCode = merchantCode;
        this.wechatLogistics = wechatLogistics;
        this.kuaidi100 = kuaidi100;
    }

    @Transactional(readOnly = true)
    public ConfirmationView getConfirmation(ConsumerPrincipal principal, Long addressId) {
        requireActiveCustomer(principal, false);
        List<CartLine> lines = findSelectedCartLines(principal, false);
        List<AddressView> addressList = addresses.list(principal);
        AddressView selectedAddress = selectAddress(addressList, addressId);

        Map<String, QuoteLine> quoteByScope = quoteLines(principal, lines);
        boolean allPricesAvailable = !lines.isEmpty();
        BigDecimal itemAmount = ZERO;
        int totalQuantity = 0;
        for (CartLine line : lines) {
            totalQuantity += line.quantity();
            QuoteLine quote = line.sellable()
                    ? quoteByScope.get(scopeKey(line.skuId(), line.livestreamActivityId()))
                    : null;
            if (quote == null || !quote.priceAvailable()) {
                allPricesAvailable = false;
            } else {
                itemAmount = itemAmount.add(quote.lineAmount());
            }
        }
        if (!allPricesAvailable) itemAmount = null;

        StockSnapshot stock = stockSnapshot(principal.merchantId(), lines, null);
        BigDecimal shippingFee = findShippingFee(principal.merchantId(), false);
        boolean shippingConfigured = shippingFee != null;
        BigDecimal payableAmount = allPricesAvailable && shippingConfigured
                ? itemAmount.add(shippingFee) : null;

        List<String> blockingReasons = new ArrayList<>();
        if (lines.isEmpty()) blockingReasons.add("CART_EMPTY");
        if (lines.size() > MAX_ORDER_LINES) blockingReasons.add("ORDER_ITEM_LIMIT_REACHED");
        if (lines.stream().anyMatch(line -> !line.sellable())) blockingReasons.add("SKU_UNAVAILABLE");
        if (!allPricesAvailable) blockingReasons.add("PRICE_UNAVAILABLE");
        if (!canAllocate(stock)) blockingReasons.add("ORDER_STOCK_NOT_ENOUGH");
        if (selectedAddress == null) blockingReasons.add("ADDRESS_REQUIRED");
        if (!shippingConfigured) blockingReasons.add("SHIPPING_FEE_NOT_CONFIGURED");

        List<ConfirmationItem> items = lines.stream().map(line -> {
            QuoteLine quote = line.sellable()
                    ? quoteByScope.get(scopeKey(line.skuId(), line.livestreamActivityId()))
                    : null;
            StockItem stockItem = stock.items().getOrDefault(
                    line.skuId(), new StockItem(0, 0, false, StockLevel.SOLD_OUT));
            boolean priceAvailable = quote != null && quote.priceAvailable();
            return new ConfirmationItem(
                    line.cartItemId(), line.productId(), line.skuId(),
                    line.productName(), line.styleCode(), line.skuCode(),
                    line.colorName(), line.sizeName(), line.imageUrl(),
                    line.quantity(), line.livestreamActivityId(),
                    priceAvailable ? quote.unitPrice() : null,
                    priceAvailable ? quote.lineAmount() : null,
                    quote == null ? null : quote.priceSource(),
                    priceAvailable,
                    line.sellable(),
                    stockItem.totalAvailable(),
                    stockItem.maxSingleWarehouseAvailable(),
                    // Per-item flag is this SKU's own availability only
                    // (V7-011): when no single warehouse can fulfil the
                    // whole order, sufficient SKUs must not be labelled
                    // out of stock. The whole-order judgement remains in
                    // blockingReasons / canCreateOrder.
                    multiWarehouseCheckoutEnabled
                            ? stockItem.totalAvailable() >= aggregateQuantity(lines).get(line.skuId())
                            : stockItem.stockAvailable(),
                    stockItem.stockLevel(),
                    line.sellable()
                            ? (priceAvailable ? null : "PRICE_UNAVAILABLE")
                            : "SKU_UNAVAILABLE",
                    specificationSnapshot(line)
            );
        }).toList();

        return new ConfirmationView(
                List.copyOf(items),
                List.copyOf(addressList),
                selectedAddress,
                items.size(),
                totalQuantity,
                itemAmount,
                shippingFee,
                payableAmount,
                allPricesAvailable,
                canAllocate(stock),
                shippingConfigured,
                !blockingReasons.isEmpty() ? false : true,
                stock.warehouseId(),
                stock.warehouseName(),
                List.copyOf(blockingReasons),
                blockingReasons.isEmpty()?fingerprint(principal,lines,quoteByScope,selectedAddress,shippingFee):null,
                principal.merchantId()+":"+principal.customerId(),
                stock.multiWarehouseStockAvailable()
        );
    }

    /**
     * Creates one pending-payment order from the currently selected cart rows.
     * All amounts are server-derived. A customer-row lock serializes checkout
     * submissions and makes same-key retries return the original order.
     */
    @Transactional(isolation=org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public OrderView createOrder(
            ConsumerPrincipal principal,
            long addressId,
            String idempotencyKey,
            String remark
    ) {
        // Legacy internal callers only; the HTTP endpoint always requires a fingerprint.
        return createOrder(principal,addressId,idempotencyKey,remark,null);
    }

    @Transactional(isolation=org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public OrderView createOrder(ConsumerPrincipal principal,long addressId,String idempotencyKey,String remark,String expectedFingerprint){
        // Merchant -> customer -> new-order resources. Replay does not lock an existing order.
        if(principal!=null&&principal.merchantId()>0)WarehouseStockLocks.merchantShared(jdbc,principal.merchantId());
        requireActiveCustomer(principal, true);
        validateIdempotencyKey(idempotencyKey);

        if(expectedFingerprint!=null&&!expectedFingerprint.matches("[0-9a-f]{64}"))
            throw BusinessException.badRequest("ORDER_CONFIRMATION_REQUIRED","请重新确认订单");
        String safeRemark=remark==null||remark.isBlank()?null:remark.trim();
        if(safeRemark!=null&&safeRemark.length()>500)throw BusinessException.badRequest("ORDER_REMARK_INVALID","备注最多500字符");
        // Customer lock serializes checkout; READ_COMMITTED sees the preceding commit.
        // The unique idempotency constraint remains the final database fence.
        // Do not lock the existing order while holding customer (payment may need its FK).
        var previousOrders=jdbc.query("""
                SELECT id,confirmation_fingerprint,remark FROM sales_order
                WHERE merchant_id=? AND customer_id=? AND idempotency_key=? LIMIT 1
                """,(r,n)->new ExistingOrder(r.getLong(1),r.getString(2),r.getString(3)),principal.merchantId(),principal.customerId(),idempotencyKey);
        if(!previousOrders.isEmpty()){
            var prior=previousOrders.get(0);
            if(!java.util.Objects.equals(prior.fingerprint(),expectedFingerprint)||!java.util.Objects.equals(prior.remark(),safeRemark))
                throw BusinessException.conflict("ORDER_REQUEST_CONFLICT","此提交编号已对应其他确认内容，请查询原订单");
            return loadOrder(principal,prior.id());
        }

        // Discover SKU IDs without row locks first, so the warehouse parent rows remain
        // ahead of cart/product/SKU locks in the business lock order.
        List<CartLine> candidateLines=findSelectedCartLines(principal,false);
        if(candidateLines.isEmpty())
            throw BusinessException.badRequest("ORDER_CART_EMPTY","购物车中没有已选商品");
        if(candidateLines.size()>MAX_ORDER_LINES)
            throw BusinessException.badRequest("ORDER_ITEM_LIMIT_REACHED","一次订单最多购买50种商品规格");
        List<Long> candidateSkuIds=candidateLines.stream().map(CartLine::skuId).distinct().sorted().toList();

        // Fence only warehouses which currently hold inventory for the discovered cart SKUs.
        // Parent rows use FOR SHARE; the exact inventory rows below remain FOR UPDATE.
        var lockedWarehouses=WarehouseStockLocks.checkoutWarehouses(jdbc,principal.merchantId(),candidateSkuIds);

        lockCart(principal);
        List<CartLine> lines=findSelectedCartLines(principal,true);
        if(lines.isEmpty())
            throw BusinessException.badRequest("ORDER_CART_EMPTY","购物车中没有已选商品");
        if(lines.size()>MAX_ORDER_LINES)
            throw BusinessException.badRequest("ORDER_ITEM_LIMIT_REACHED","一次订单最多购买50种商品规格");
        if(lines.stream().anyMatch(line->!line.sellable()))
            throw BusinessException.conflict("SKU_UNAVAILABLE","所选商品中存在已下架或停用规格，请返回购物车检查");
        List<Long> lockedSkuIds=lines.stream().map(CartLine::skuId).distinct().sorted().toList();
        if(!candidateSkuIds.equals(lockedSkuIds))
            throw BusinessException.conflict("ORDER_CART_CHANGED","购物车商品已变化，请重新确认后再提交");

        AddressView address = findAndLockAddress(principal, addressId);
        Map<String, QuoteLine> quoteByScope = quoteLines(principal, lines);
        BigDecimal itemAmount = ZERO;
        for (CartLine line : lines) {
            QuoteLine quote = quoteByScope.get(scopeKey(line.skuId(), line.livestreamActivityId()));
            if (quote == null || !quote.priceAvailable() || quote.unitPrice() == null) {
                throw BusinessException.conflict("PRICE_UNAVAILABLE", "部分商品尚未配置有效价格，暂时不能创建订单");
            }
            itemAmount = itemAmount.add(quote.lineAmount());
        }

        BigDecimal shippingFee = findShippingFee(principal.merchantId(), true);
        if (shippingFee == null) {
            throw BusinessException.conflict(
                    "SHIPPING_FEE_NOT_CONFIGURED",
                    "商家尚未配置正式运费规则，暂不能创建待付款订单");
        }

        String actualFingerprint=fingerprint(principal,lines,quoteByScope,address,shippingFee);
        if(expectedFingerprint!=null&&!actualFingerprint.equals(expectedFingerprint))
            throw BusinessException.conflict("ORDER_CONFIRMATION_CHANGED","商品、价格、运费或收货地址已变化，请重新确认");
        StockSnapshot stock = stockSnapshot(principal.merchantId(), lines, lockedWarehouses);
        if (!canAllocate(stock) || stock.allocations().isEmpty()) {
            throw BusinessException.conflict("ORDER_STOCK_NOT_ENOUGH",
                    stock.multiWarehouseStockAvailable()
                        ? "当前库存须跨仓分配，但跨仓下单尚未启用"
                        : "可用库存不足，请刷新订单确认页");
        }

        var allocations = stock.allocations().stream().sorted(java.util.Comparator
                .comparingLong(WarehouseAllocationPlanner.Allocation::warehouseId)
                .thenComparingLong(WarehouseAllocationPlanner.Allocation::skuId)).toList();
        long primaryWarehouseId = stock.allocations().getFirst().warehouseId();
        String fulfillmentMode = stock.singleWarehouseFulfillable() ? "SINGLE" : "MULTI";
        Map<Long, Map<Long, Long>> remainingBySku = new HashMap<>();
        for (var allocation : allocations) {
            remainingBySku.computeIfAbsent(allocation.skuId(), ignored -> new LinkedHashMap<>())
                    .put(allocation.warehouseId(), allocation.quantity());
            int changed = jdbc.update("""
                    UPDATE inventory
                    SET reserved_qty=reserved_qty+?, updated_at=NOW(3)
                    WHERE merchant_id=? AND warehouse_id=? AND sku_id=?
                      AND on_hand_qty-reserved_qty>=?
                    """, allocation.quantity(), principal.merchantId(),
                    allocation.warehouseId(), allocation.skuId(), allocation.quantity());
            if (changed != 1) {
                throw BusinessException.conflict(
                        "ORDER_STOCK_NOT_ENOUGH", "商品库存刚刚发生变化，请刷新订单确认页");
            }
        }

        LocalDateTime createdAt = jdbc.queryForObject(
                "SELECT NOW(3)", (rs, rowNum) -> rs.getTimestamp(1).toLocalDateTime());
        LocalDateTime paymentDeadlineAt = createdAt.plusMinutes(PAYMENT_TIMEOUT_MINUTES);
        String orderNo = generateOrderNo(createdAt);
        String addressSnapshot = writeJson(addressSnapshot(address));
        BigDecimal payableAmount = itemAmount.add(shippingFee);
        jdbc.update("""
                INSERT INTO sales_order
                    (merchant_id, order_no, customer_id, address_id, warehouse_id, fulfillment_mode,
                     idempotency_key, confirmation_fingerprint, order_status, payment_status, fulfillment_status,
                     currency, item_amount, discount_amount, shipping_fee, payable_amount,
                     paid_amount, recipient_name_snapshot, recipient_phone_snapshot,
                     address_snapshot, remark, created_at, payment_deadline_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'PENDING_PAYMENT', 'UNPAID', 'UNFULFILLED',
                        'CNY', ?, 0.00, ?, ?, 0.00, ?, ?, ?, ?, ?, ?)
                """,
                principal.merchantId(), orderNo, principal.customerId(), addressId,
                primaryWarehouseId, fulfillmentMode, idempotencyKey,expectedFingerprint,
                itemAmount, shippingFee, payableAmount,
                address.recipientName(), address.phone(), addressSnapshot,
                safeRemark, Timestamp.valueOf(createdAt), Timestamp.valueOf(paymentDeadlineAt));
        Long orderId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);

        for (CartLine line : lines) {
            QuoteLine quote = quoteByScope.get(scopeKey(line.skuId(), line.livestreamActivityId()));
            String specificationSnapshot = writeJson(specificationSnapshot(line));
            String priceSnapshot = writeJson(priceSnapshot(principal, quote));
            jdbc.update("""
                    INSERT INTO sales_order_item
                        (merchant_id, order_id, product_id, sku_id,
                         product_name_snapshot, style_code_snapshot, sku_code_snapshot,
                         specification_snapshot, unit_price, quantity, line_amount,
                         price_source_snapshot, price_quote_snapshot)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    principal.merchantId(), orderId, line.productId(), line.skuId(),
                    line.productName(), line.styleCode(), line.skuCode(),
                    specificationSnapshot, quote.unitPrice(), line.quantity(),
                    quote.lineAmount(), quote.priceSource(), priceSnapshot);
            Long orderItemId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            long remaining = line.quantity();
            for (var entry : remainingBySku.get(line.skuId()).entrySet()) {
                long quantity = Math.min(remaining, entry.getValue());
                if (quantity == 0) continue;
                jdbc.update("""
                        INSERT INTO sales_order_item_reservation
                            (merchant_id, order_id, order_item_id, warehouse_id, sku_id, quantity, status)
                        VALUES (?, ?, ?, ?, ?, ?, 'RESERVED')
                        """, principal.merchantId(), orderId, orderItemId,
                        entry.getKey(), line.skuId(), quantity);
                entry.setValue(entry.getValue() - quantity);
                remaining -= quantity;
                if (remaining == 0) break;
            }
            if (remaining != 0) throw new IllegalStateException("订单商品分配数量不足，回滚整单");
        }
        if (remainingBySku.values().stream().flatMap(m -> m.values().stream()).anyMatch(q -> q != 0))
            throw new IllegalStateException("仓库分配存在剩余数量，回滚整单");

        for (var allocation : allocations) {
            InventoryTxnAudit.record(jdbc, principal.merchantId(), allocation.warehouseId(),
                    allocation.skuId(), "RESERVE", 0, allocation.quantity(),
                    "SALES_ORDER", orderId, "消费者下单库存预占",
                    "CUSTOMER", principal.customerId(), false);
        }

        List<Long> cartItemIds = lines.stream().map(CartLine::cartItemId).toList();
        String placeholders = String.join(",", java.util.Collections.nCopies(cartItemIds.size(), "?"));
        List<Object> deleteArgs = new ArrayList<>();
        deleteArgs.add(principal.merchantId());
        deleteArgs.addAll(cartItemIds);
        jdbc.update("""
                DELETE FROM consumer_cart_item
                WHERE merchant_id=? AND id IN (""" + placeholders + ")", deleteArgs.toArray());

        return loadOrder(principal, orderId);
    }


    /**
     * V50: converts an approved share order into a normal sales order at the
     * reviewed amount. This is the internal, non-cart creation path: it
     * deliberately bypasses the price centre (the consumer-entered amount,
     * fixed by review, IS the price) and the product on-shelf/visibility
     * gates (share-only products may be unlisted), but reuses the same
     * single-warehouse reservation, inventory audit, order-number and
     * 15-minute payment-deadline rules as checkout, so payment settlement,
     * expiry close and fulfilment need no share-specific branches.
     * Must run inside the caller's transaction (share-order review /
     * price confirmation), which already holds the share_order row lock.
     * Stock shortage raises ORDER_STOCK_NOT_ENOUGH and rolls the review
     * back to PENDING_REVIEW; the caller records the todo.
     *
     * V52 pay-first: when prepaidAmount is set the consumer has already
     * paid the reviewed total on the share order, so the sales order is
     * born PAID/PAID with inventory deducted (never payable again);
     * prepaidAmount must equal amountApproved + freight (any excess is
     * refunded by the caller, never parked on the sales order).
     */
    public ShareCreatedOrder createShareOrder(ShareOrderCommand command) {
        if (command == null || command.merchantId() <= 0 || command.customerId() <= 0
                || command.skuId() <= 0 || command.quantity() < 1 || command.quantity() > 999
                || command.amountApproved() == null || command.amountApproved().signum() <= 0
                || command.freight() == null || command.freight().signum() < 0
                || (command.prepaidAmount() != null
                    && command.prepaidAmount().compareTo(
                        command.amountApproved().add(command.freight())) != 0)
                || command.idempotencyKey() == null || command.idempotencyKey().isBlank())
            throw BusinessException.badRequest("SHARE_ORDER_CONVERT_INVALID", "分享单转单参数无效");
        long merchantId = command.merchantId();
        WarehouseStockLocks.merchantShared(jdbc, merchantId);
        // Idempotent replay: the same share order converting twice returns
        // the original sales order (uk_share_order_sales_order is the fence
        // on the share side, uk_sales_order_idempotency on this side).
        var previous = jdbc.query("""
                SELECT id, order_no, payment_deadline_at FROM sales_order
                WHERE merchant_id=? AND customer_id=? AND idempotency_key=? LIMIT 1
                """, (r, n) -> new ShareCreatedOrder(r.getLong(1), r.getString(2),
                        r.getTimestamp(3).toLocalDateTime()),
                merchantId, command.customerId(), command.idempotencyKey());
        if (!previous.isEmpty()) return previous.get(0);

        // Real product/SKU behind the card; SKU must be enabled and belong to
        // the reviewed product. Product status/visibility are not gates here.
        var skuRows = jdbc.query("""
                SELECT p.id, p.product_name, p.style_code, s.sku_code,
                       s.color_name, s.size_name, s.specification_json
                FROM product_sku s
                JOIN product p ON p.merchant_id=s.merchant_id AND p.id=s.product_id
                WHERE s.merchant_id=? AND s.id=? AND s.deleted=0 AND s.status=1 AND p.deleted=0
                FOR SHARE
                """, (r, n) -> new ShareSkuRow(r.getLong(1), r.getString(2), r.getString(3),
                        r.getString(4), r.getString(5), r.getString(6), r.getString(7)),
                merchantId, command.skuId());
        if (skuRows.isEmpty())
            throw BusinessException.conflict("SHARE_ORDER_SKU_UNAVAILABLE",
                    "审核选定的规格不存在或已停用，请补齐规格后重新审核");
        ShareSkuRow sku = skuRows.get(0);
        if (command.productId() > 0 && sku.productId() != command.productId())
            throw BusinessException.conflict("SHARE_ORDER_SKU_MISMATCH",
                    "审核选定的规格不属于分享商品");

        // V54: a live share reservation already holds this quantity in
        // reserved_qty, so conversion consumes it in its own warehouse -
        // prepaid deducts on_hand and reserved together, legacy unpaid
        // transfers the hold to the sales reservation row with no quantity
        // change. Either way the unit is never counted twice and never
        // re-competes for availability. Historical orders without a
        // reservation keep the original allocate-at-conversion path.
        var shareReservation = ShareStockReservation.liveReservation(
                jdbc, merchantId, command.shareOrderId());
        if (shareReservation != null && (shareReservation.skuId() != command.skuId()
                || shareReservation.quantity() != command.quantity()))
            throw BusinessException.conflict("SHARE_ORDER_STOCK_CONFLICT",
                    "分享单预占规格与审核规格不一致，请联系商家处理");
        boolean prepaid = command.prepaidAmount() != null;
        long warehouseId;
        if (shareReservation != null) {
            warehouseId = shareReservation.warehouseId();
            WarehouseStockLocks.warehousesShared(jdbc, merchantId, List.of(warehouseId));
            if (prepaid) {
                int deducted = jdbc.update("""
                        UPDATE inventory
                        SET on_hand_qty=on_hand_qty-?, reserved_qty=reserved_qty-?,
                            updated_at=NOW(3)
                        WHERE merchant_id=? AND warehouse_id=? AND sku_id=?
                          AND on_hand_qty>=? AND reserved_qty>=?
                        """, command.quantity(), command.quantity(), merchantId,
                        warehouseId, command.skuId(), command.quantity(),
                        command.quantity());
                if (deducted != 1)
                    throw new IllegalStateException(
                            "分享单预占转扣减失败，分享单ID=" + command.shareOrderId());
            }
        } else {
            // Single warehouse that can fulfil the whole quantity, default
            // warehouse first (cross-warehouse rule: prefer one warehouse).
            WarehouseStockLocks.checkoutWarehouses(jdbc, merchantId, List.of(command.skuId()));
            List<Long> warehouseIds = jdbc.queryForList("""
                    SELECT i.warehouse_id
                    FROM inventory i
                    JOIN warehouse w ON w.merchant_id=i.merchant_id AND w.id=i.warehouse_id AND w.status=1
                    WHERE i.merchant_id=? AND i.sku_id=? AND i.on_hand_qty-i.reserved_qty>=?
                    ORDER BY w.is_default DESC, w.sort_order ASC, w.id ASC
                    """, Long.class, merchantId, command.skuId(), command.quantity());
            if (warehouseIds.isEmpty())
                throw BusinessException.conflict("ORDER_STOCK_NOT_ENOUGH",
                        "分享单库存不足，待补货后重新审核");
            warehouseId = warehouseIds.get(0);
            int reserved = prepaid ? jdbc.update("""
                    UPDATE inventory
                    SET on_hand_qty=on_hand_qty-?, updated_at=NOW(3)
                    WHERE merchant_id=? AND warehouse_id=? AND sku_id=?
                      AND on_hand_qty-reserved_qty>=?
                    """, command.quantity(), merchantId, warehouseId, command.skuId(),
                    command.quantity())
                : jdbc.update("""
                    UPDATE inventory
                    SET reserved_qty=reserved_qty+?, updated_at=NOW(3)
                    WHERE merchant_id=? AND warehouse_id=? AND sku_id=?
                      AND on_hand_qty-reserved_qty>=?
                    """, command.quantity(), merchantId, warehouseId, command.skuId(),
                    command.quantity());
            if (reserved != 1)
                throw BusinessException.conflict("ORDER_STOCK_NOT_ENOUGH",
                        "分享单库存刚刚发生变化，请重新审核");
        }

        LocalDateTime createdAt = jdbc.queryForObject(
                "SELECT NOW(3)", (rs, rowNum) -> rs.getTimestamp(1).toLocalDateTime());
        LocalDateTime paymentDeadlineAt = createdAt.plusMinutes(PAYMENT_TIMEOUT_MINUTES);
        String orderNo = generateOrderNo(createdAt);
        BigDecimal itemAmount = command.amountApproved();
        BigDecimal payableAmount = itemAmount.add(command.freight());
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("recipientName", command.recipientName());
        snapshot.put("phone", command.phone());
        snapshot.put("province", command.province());
        snapshot.put("city", command.city());
        snapshot.put("district", command.district());
        snapshot.put("detailAddress", command.detailAddress());
        snapshot.put("postalCode", command.postalCode());
        jdbc.update("""
                INSERT INTO sales_order
                    (merchant_id, order_no, customer_id, address_id, warehouse_id, fulfillment_mode,
                     idempotency_key, confirmation_fingerprint, order_status, payment_status,
                     fulfillment_status, source, currency, item_amount, discount_amount,
                     shipping_fee, payable_amount, paid_amount, recipient_name_snapshot,
                     recipient_phone_snapshot, address_snapshot, remark, created_at,
                     payment_deadline_at, paid_at)
                VALUES (?, ?, ?, ?, ?, 'SINGLE', ?, NULL, ?, ?,
                        'UNFULFILLED', 'SHARE', 'CNY', ?, 0.00, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                merchantId, orderNo, command.customerId(), command.addressId(), warehouseId,
                command.idempotencyKey(),
                prepaid ? "PAID" : "PENDING_PAYMENT", prepaid ? "PAID" : "UNPAID",
                itemAmount, command.freight(), payableAmount,
                prepaid ? payableAmount : ZERO,
                command.recipientName(), command.phone(), writeJson(snapshot),
                command.remark(), Timestamp.valueOf(createdAt),
                Timestamp.valueOf(paymentDeadlineAt),
                prepaid ? Timestamp.valueOf(command.paidAt() == null ? createdAt : command.paidAt())
                        : null);
        Long orderId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);

        Map<String, Object> specification = new LinkedHashMap<>();
        specification.put("colorName", sku.colorName());
        specification.put("sizeName", sku.sizeName());
        try {
            specification.put("specification", sku.specificationJson() == null
                    ? objectMapper.createObjectNode()
                    : objectMapper.readTree(sku.specificationJson()));
        } catch (JsonProcessingException exception) {
            specification.put("specification", sku.specificationJson());
        }
        Map<String, Object> priceSnapshot = new LinkedHashMap<>();
        priceSnapshot.put("source", "SHARE_ORDER_REVIEW");
        priceSnapshot.put("shareOrderId", command.shareOrderId());
        priceSnapshot.put("amountInput", command.amountInput());
        priceSnapshot.put("amountApproved", itemAmount);
        priceSnapshot.put("freight", command.freight());
        BigDecimal unitPrice = itemAmount.divide(
                BigDecimal.valueOf(command.quantity()), 2, java.math.RoundingMode.HALF_UP);
        jdbc.update("""
                INSERT INTO sales_order_item
                    (merchant_id, order_id, product_id, sku_id,
                     product_name_snapshot, style_code_snapshot, sku_code_snapshot,
                     specification_snapshot, unit_price, quantity, line_amount,
                     price_source_snapshot, price_quote_snapshot)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'SHARE_ORDER_REVIEW', ?)
                """,
                merchantId, orderId, sku.productId(), command.skuId(),
                sku.productName(), sku.styleCode(), sku.skuCode(),
                writeJson(specification), unitPrice, command.quantity(), itemAmount,
                writeJson(priceSnapshot));
        Long orderItemId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        jdbc.update("""
                INSERT INTO sales_order_item_reservation
                    (merchant_id, order_id, order_item_id, warehouse_id, sku_id, quantity, status)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, merchantId, orderId, orderItemId, warehouseId, command.skuId(),
                command.quantity(), prepaid ? "DEDUCTED" : "RESERVED");
        if (shareReservation != null)
            ShareStockReservation.markConverted(jdbc, merchantId, shareReservation,
                    orderId, prepaid);
        if (prepaid) {
            InventoryTxnAudit.record(jdbc, merchantId, warehouseId, command.skuId(),
                    "DEDUCT", -command.quantity(),
                    shareReservation != null ? -command.quantity() : 0,
                    "SALES_ORDER", orderId,
                    shareReservation != null
                            ? "分享单预占转正式订单扣减"
                            : "分享单已预付，审核转单库存实物扣减",
                    "SYSTEM", null, false);
            InventoryCostAccounting.record(jdbc, merchantId, warehouseId, command.skuId(),
                    "SALES_ORDER", orderId, "DEDUCT", -command.quantity());
        } else if (shareReservation == null) {
            InventoryTxnAudit.record(jdbc, merchantId, warehouseId, command.skuId(),
                    "RESERVE", 0, command.quantity(), "SALES_ORDER", orderId,
                    "分享单审核转单库存预占", "SYSTEM", null, false);
        }
        // Legacy unpaid transfer: reserved total is unchanged, so no
        // inventory_txn row (zero-delta rows are reserved for ADJUST);
        // the share detail's CONVERTED status + sales_order_id and the
        // sales reservation row are the audit trail.
        log.info("share order {} converted to sales order {} payable {}",
                command.shareOrderId(), orderNo, payableAmount);
        return new ShareCreatedOrder(orderId, orderNo, paymentDeadlineAt);
    }

    private record ShareSkuRow(long productId, String productName, String styleCode,
                               String skuCode, String colorName, String sizeName,
                               String specificationJson) {}

    public record ShareOrderCommand(long merchantId, long customerId, long shareOrderId,
                                    long productId, long skuId, int quantity,
                                    BigDecimal amountInput, BigDecimal amountApproved,
                                    BigDecimal freight, Long addressId,
                                    String recipientName, String phone, String province,
                                    String city, String district, String detailAddress,
                                    String postalCode, String remark,
                                    String idempotencyKey,
                                    BigDecimal prepaidAmount, LocalDateTime paidAt) {}

    public record ShareCreatedOrder(long orderId, String orderNo,
                                    LocalDateTime paymentDeadlineAt) {}

    private record ExistingOrder(long id,String fingerprint,String remark){}
    // Stable digest of exactly the data used to create an order. Not an authorization token.
    private String fingerprint(ConsumerPrincipal p,List<CartLine> lines,Map<String,QuoteLine> prices,AddressView address,BigDecimal shipping){
        var rows=new ArrayList<Object>();
        for(CartLine line:lines){
            QuoteLine q=prices.get(scopeKey(line.skuId(),line.livestreamActivityId()));
            rows.add(java.util.Arrays.asList(line.cartItemId(),line.productId(),line.skuId(),line.productName(),
                line.styleCode(),line.skuCode(),line.quantity(),line.livestreamActivityId(),specificationSnapshot(line),
                q.unitPrice().stripTrailingZeros().toPlainString(),q.lineAmount().stripTrailingZeros().toPlainString(),q.priceSource()));
        }
        String canonical=writeJson(java.util.Arrays.asList("checkout-v1",p.merchantId(),p.customerId(),address.id(),addressSnapshot(address),rows,shipping.stripTrailingZeros().toPlainString()));
        try{return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(java.nio.charset.StandardCharsets.UTF_8)));}
        catch(java.security.NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }

    @Transactional(readOnly=true)
    public OrderView findByRequest(ConsumerPrincipal p,String key){
        requireActiveCustomer(p,false);validateIdempotencyKey(key);
        List<Long> ids=jdbc.queryForList("SELECT id FROM sales_order WHERE merchant_id=? AND customer_id=? AND idempotency_key=?",Long.class,p.merchantId(),p.customerId(),key);
        if(ids.isEmpty())throw BusinessException.notFound("ORDER_REQUEST_NOT_FOUND","尚未查到该提交编号对应订单");
        return loadOrder(p,ids.get(0));
    }

    // The two AFTERSALE probes, shared by ORDER_CATEGORY, the category
    // predicates in listOrders and the summary overlap count so the
    // three can never drift apart. active_order_id is the generated
    // column that equals order_id exactly while a case is active and
    // NULL otherwise (V44), so probing it directly is the same test
    // as order_id=o.id AND active_order_id IS NOT NULL, but it is
    // served index-only by uk_aftersale_active(merchant_id,
    // active_order_id) instead of an order-index probe plus a table
    // lookup for the generated column.
    private static final String ACTIVE_AFTERSALE_EXISTS =
        "EXISTS(SELECT 1 FROM aftersale_case a WHERE a.merchant_id=o.merchant_id AND a.active_order_id=o.id)";
    private static final String REFUND_EXISTS =
        "EXISTS(SELECT 1 FROM payment_refund r JOIN payment_transaction p"
        +" ON p.merchant_id=r.merchant_id AND p.id=r.payment_id"
        +" WHERE p.merchant_id=o.merchant_id AND p.order_id=o.id)";
    // Negated probes for the category predicates, written as scalar
    // subqueries on purpose: plain NOT EXISTS lets MySQL rewrite the
    // pair into anti-joins that materialise the merchant's whole
    // active-aftersale and refund order sets on every page query
    // (measured on synthetic 20k-order history: materialise 700+700
    // rows before the first candidate). The scalar form stays a
    // per-candidate index probe and the LIMIT still stops the scan.
    private static final String NO_ACTIVE_AFTERSALE =
        "(SELECT 1 FROM aftersale_case a WHERE a.merchant_id=o.merchant_id AND a.active_order_id=o.id LIMIT 1) IS NULL";
    private static final String NO_REFUND =
        "(SELECT 1 FROM payment_refund r JOIN payment_transaction p"
        +" ON p.merchant_id=r.merchant_id AND p.id=r.payment_id"
        +" WHERE p.merchant_id=o.merchant_id AND p.order_id=o.id LIMIT 1) IS NULL";
    // Order ids an EXISTS branch claims, as a derived set: active
    // aftersale orders UNION refunded-payment orders, merchant-wide.
    // Joining this set to the customer's orders (PK lookup per claimed
    // id, then customer/status filter) is exact -- same merchant+order
    // join as the probes, no customer_id assumption on aftersale or
    // payment rows -- and costs in proportion to claimed orders
    // instead of probing every historical order. Measured synthetic
    // (20k orders for the customer, 700+700 claimed merchant-wide):
    // summary overlap 55ms by probes vs 3.4ms by this set.
    private static final String AFTERSALE_CLAIMED_IDS =
        "(SELECT a.active_order_id AS oid FROM aftersale_case a"
        +" WHERE a.merchant_id=? AND a.active_order_id IS NOT NULL"
        +" UNION SELECT p.order_id FROM payment_transaction p"
        +" JOIN payment_refund r ON r.merchant_id=p.merchant_id AND r.payment_id=p.id"
        +" WHERE p.merchant_id=?)";
    // Mutually exclusive presentation categories; never advance an order state here.
    // Package-private: ShareOrderService reuses the exact same category
    // expression (alias o) for a converted share order's formal order.
    static final String ORDER_CATEGORY =
        "CASE WHEN o.order_status='PAYMENT_REVIEW' THEN 'REVIEW'"
        +" WHEN o.order_status='REFUNDED' THEN 'AFTERSALE'"
        +" WHEN o.order_status='CLOSED' THEN 'CLOSED'"
        +" WHEN "+ACTIVE_AFTERSALE_EXISTS+" THEN 'AFTERSALE'"
        +" WHEN "+REFUND_EXISTS+" THEN 'AFTERSALE'"
        +" WHEN o.order_status='PENDING_PAYMENT' THEN 'UNPAID'"
        +" WHEN o.order_status='COMPLETED' THEN 'COMPLETED'"
        +" WHEN o.order_status='SHIPPED' THEN 'SHIPPED'"
        +" WHEN o.order_status='PAID' AND o.fulfillment_status IN ('UNFULFILLED','PACKED') THEN 'WAIT_SHIP'"
        +" WHEN o.order_status='PAID' AND o.fulfillment_status='PARTIALLY_SHIPPED' THEN 'SHIPPED'"
        +" ELSE 'OTHER' END";
    // ORDER_CATEGORY with the two EXISTS branches removed: the bucket
    // an order lands in from status/fulfillment alone. The summary
    // counts these buckets index-only, then moves the overlap (orders
    // an EXISTS branch would have claimed) into AFTERSALE.
    private static String baseCategory(String orderStatus,String fulfillmentStatus){
        return switch(orderStatus){
            case "PAYMENT_REVIEW"->"REVIEW";
            case "REFUNDED"->"AFTERSALE";
            case "CLOSED"->"CLOSED";
            case "PENDING_PAYMENT"->"UNPAID";
            case "COMPLETED"->"COMPLETED";
            case "SHIPPED"->"SHIPPED";
            case "PAID"->switch(fulfillmentStatus){
                case "UNFULFILLED","PACKED"->"WAIT_SHIP";
                case "PARTIALLY_SHIPPED"->"SHIPPED";
                default->"OTHER";
            };
            default->"OTHER";
        };
    }
    private static final java.util.Set<String> ORDER_FILTERS=java.util.Set.of("ALL","UNPAID","WAIT_SHIP","SHIPPED","AFTERSALE","COMPLETED","CLOSED","REVIEW","OTHER");
    @Transactional(readOnly=true)
    public OrderSummary orderSummary(ConsumerPrincipal principal){
        requireActiveCustomer(principal,false);
        Map<String,Long> counts=new LinkedHashMap<>();
        for(String key:ORDER_FILTERS)counts.put(key,0L);
        // V7-020: the old summary evaluated ORDER_CATEGORY (two EXISTS
        // probes) for every order the customer ever placed, on every
        // account-page show. Split it exactly: (1) status/fulfillment
        // buckets are an index-only GROUP BY on
        // idx_sales_order_customer_status_id; (2) the overlap -- orders
        // an EXISTS branch claims outside PAYMENT_REVIEW/REFUNDED/
        // CLOSED precedence -- is counted by joining the claimed-id
        // set to this customer's orders and moved from its base
        // bucket into AFTERSALE. Same totals (synthetic 20k-order
        // history: 66ms old vs ~8ms split, EXPLAIN ANALYZE).
        jdbc.query("SELECT o.order_status,o.fulfillment_status,COUNT(*) FROM sales_order o"
            +" WHERE o.merchant_id=? AND o.customer_id=? GROUP BY o.order_status,o.fulfillment_status",
            (org.springframework.jdbc.core.RowCallbackHandler)r->
                counts.merge(baseCategory(r.getString(1),r.getString(2)),r.getLong(3),Long::sum),
            principal.merchantId(),principal.customerId());
        jdbc.query("SELECT o.order_status,o.fulfillment_status,COUNT(*) FROM "+AFTERSALE_CLAIMED_IDS+" x"
            +" JOIN sales_order o ON o.merchant_id=? AND o.id=x.oid"
            +" WHERE o.customer_id=?"
            +" AND o.order_status NOT IN ('PAYMENT_REVIEW','REFUNDED','CLOSED')"
            +" GROUP BY o.order_status,o.fulfillment_status",
            (org.springframework.jdbc.core.RowCallbackHandler)r->{
                long overlap=r.getLong(3);
                counts.merge(baseCategory(r.getString(1),r.getString(2)),-overlap,Long::sum);
                counts.merge("AFTERSALE",overlap,Long::sum);
            },principal.merchantId(),principal.merchantId(),
            principal.merchantId(),principal.customerId());
        counts.put("ALL",counts.values().stream().mapToLong(Long::longValue).sum());
        // Share orders awaiting the consumer (V7-040): not yet converted
        // to a formal order, so the formal counts above never show them.
        // SHARE_UNPAID = prepay outstanding; SHARE_ACTION_REQUIRED =
        // price change awaiting confirmation. Converted shares are
        // counted through their formal order instead.
        jdbc.query("""
                SELECT status,COUNT(*) FROM share_order
                WHERE merchant_id=? AND customer_id=? AND sales_order_id IS NULL
                  AND (status='PENDING_PAYMENT'
                       OR (status='PRICE_CONFIRMING' AND price_confirmed_at IS NULL))
                GROUP BY status
                """,(org.springframework.jdbc.core.RowCallbackHandler)r->
                counts.put("PENDING_PAYMENT".equals(r.getString(1))?"SHARE_UNPAID":"SHARE_ACTION_REQUIRED",
                        r.getLong(2)),principal.merchantId(),principal.customerId());
        counts.putIfAbsent("SHARE_UNPAID",0L);
        counts.putIfAbsent("SHARE_ACTION_REQUIRED",0L);
        return new OrderSummary(Map.copyOf(counts));
    }
    @Transactional(readOnly=true)
    public OrderPage listOrders(ConsumerPrincipal principal,String filter,Long beforeId,int size){
        requireActiveCustomer(principal,false);
        if(filter==null||!ORDER_FILTERS.contains(filter)||size<1||size>20||(beforeId!=null&&beforeId<1))
            throw BusinessException.badRequest("ORDER_LIST_INVALID","订单查询参数无效");
        // V7-020: ORDER_CATEGORY carries two EXISTS probes. For ALL,
        // page first (cursor + LIMIT inside) and compute the category
        // only for the page rows. For a category filter, expand
        // (ORDER_CATEGORY = filter) into a direct predicate on the
        // order row -- status precedence first (REVIEW/REFUNDED/
        // CLOSED), then the EXISTS branches, then the status buckets
        // -- so cursor + predicate + ORDER BY id + LIMIT all sit in
        // one scan and the page stops as soon as it is full. The old
        // shape computed the category for every prefiltered order
        // before the outer LIMIT could apply, so a deep history paid
        // two probes per historical order on every page. Equivalence
        // per filter: a status bucket below is reachable only when
        // neither EXISTS branch fired (NOT EXISTS pair), AFTERSALE is
        // REFUNDED or either branch outside REVIEW/CLOSED precedence,
        // and OTHER is every remaining status/fulfillment pair with
        // neither branch. order_status/fulfillment_status are NOT
        // NULL, so NOT IN cannot go UNKNOWN here.
        boolean all="ALL".equals(filter);
        String noAftersale=" AND "+NO_ACTIVE_AFTERSALE+" AND "+NO_REFUND;
        String predicate=switch(filter){
            case "UNPAID"->" AND o.order_status='PENDING_PAYMENT'"+noAftersale;
            case "WAIT_SHIP"->" AND o.order_status='PAID' AND o.fulfillment_status IN ('UNFULFILLED','PACKED')"+noAftersale;
            case "SHIPPED"->" AND (o.order_status='SHIPPED' OR (o.order_status='PAID' AND o.fulfillment_status='PARTIALLY_SHIPPED'))"+noAftersale;
            case "COMPLETED"->" AND o.order_status='COMPLETED'"+noAftersale;
            case "CLOSED"->" AND o.order_status='CLOSED'";
            case "REVIEW"->" AND o.order_status='PAYMENT_REVIEW'";
            case "OTHER"->" AND o.order_status NOT IN ('PAYMENT_REVIEW','REFUNDED','CLOSED','PENDING_PAYMENT','COMPLETED','SHIPPED')"
                +" AND NOT (o.order_status='PAID' AND o.fulfillment_status IN ('UNFULFILLED','PACKED','PARTIALLY_SHIPPED'))"
                +noAftersale;
            default->"";
        };
        String innerColumns="o.id,o.merchant_id,o.order_no,o.order_status,o.payment_status,o.fulfillment_status,o.payable_amount,o.paid_amount,"
            +"o.created_at,CASE WHEN o.payment_deadline_at<=NOW(3) THEN 1 ELSE 0 END AS deadline_elapsed";
        String sql;
        List<Object> args=new ArrayList<>(List.of(principal.merchantId(),principal.customerId()));
        if(beforeId!=null)args.add(beforeId);
        if(all){
            sql="SELECT q.*, i.product_name_snapshot,i.style_code_snapshot,i.sku_code_snapshot,"
              +"(SELECT COALESCE(SUM(x.quantity),0) FROM sales_order_item x WHERE x.merchant_id=q.merchant_id AND x.order_id=q.id) AS total_qty,"
              +"(SELECT COUNT(*) FROM sales_order_item x WHERE x.merchant_id=q.merchant_id AND x.order_id=q.id) AS line_count"
              +" FROM (SELECT o.id,o.merchant_id,o.order_no,o.order_status,o.payment_status,o.fulfillment_status,o.payable_amount,o.paid_amount,o.created_at,o.deadline_elapsed,"+ORDER_CATEGORY+" AS category FROM (SELECT "+innerColumns+" FROM sales_order o"
              +" WHERE o.merchant_id=? AND o.customer_id=?"+(beforeId==null?"":" AND o.id<?")
              +" ORDER BY o.id DESC LIMIT ?) o) q"
              +" LEFT JOIN sales_order_item i ON i.id=(SELECT MIN(x.id) FROM sales_order_item x WHERE x.merchant_id=q.merchant_id AND x.order_id=q.id) AND i.merchant_id=q.merchant_id AND i.order_id=q.id"
              +" ORDER BY q.id DESC";
            args.add(size+1);
        }else if("AFTERSALE".equals(filter)){
            // AFTERSALE is the one category with no status bucket to
            // scan: a predicate scan walks the customer's whole
            // history probing each order (synthetic 20k: 17ms, old
            // shape 64ms). Drive it from the claimed-id set instead --
            // active-aftersale UNION refunded-payment UNION this
            // customer's REFUNDED orders, deduplicated by UNION --
            // joined back to the order rows, then customer/cursor/
            // precedence filter, newest first, LIMIT in the same scan
            // (synthetic: 3.1ms). Args are rebuilt for this shape.
            args.clear();
            args.add(principal.merchantId());args.add(principal.merchantId());
            args.add(principal.merchantId());args.add(principal.customerId());
            args.add(principal.merchantId());args.add(principal.customerId());
            if(beforeId!=null)args.add(beforeId);
            args.add(size+1);
            sql="SELECT q.*, i.product_name_snapshot,i.style_code_snapshot,i.sku_code_snapshot,"
              +"(SELECT COALESCE(SUM(x.quantity),0) FROM sales_order_item x WHERE x.merchant_id=q.merchant_id AND x.order_id=q.id) AS total_qty,"
              +"(SELECT COUNT(*) FROM sales_order_item x WHERE x.merchant_id=q.merchant_id AND x.order_id=q.id) AS line_count"
              +" FROM (SELECT "+innerColumns+",'AFTERSALE' AS category FROM ("
              +"SELECT a.active_order_id AS oid FROM aftersale_case a"
              +" WHERE a.merchant_id=? AND a.active_order_id IS NOT NULL"
              +" UNION SELECT p.order_id FROM payment_transaction p"
              +" JOIN payment_refund r ON r.merchant_id=p.merchant_id AND r.payment_id=p.id"
              +" WHERE p.merchant_id=?"
              +" UNION SELECT o2.id FROM sales_order o2"
              +" WHERE o2.merchant_id=? AND o2.customer_id=? AND o2.order_status='REFUNDED'"
              +") x JOIN sales_order o ON o.merchant_id=? AND o.id=x.oid"
              +" WHERE o.customer_id=? AND o.order_status NOT IN ('PAYMENT_REVIEW','CLOSED')"
              +(beforeId==null?"":" AND o.id<?")
              +" ORDER BY o.id DESC LIMIT ?) q"
              +" LEFT JOIN sales_order_item i ON i.id=(SELECT MIN(x.id) FROM sales_order_item x WHERE x.merchant_id=q.merchant_id AND x.order_id=q.id) AND i.merchant_id=q.merchant_id AND i.order_id=q.id"
              +" ORDER BY q.id DESC";
        }else{
            // filter is whitelist-validated above, so embedding it as
            // the category literal cannot inject SQL; every returned
            // row is in that category by the predicate equivalence.
            sql="SELECT q.*, i.product_name_snapshot,i.style_code_snapshot,i.sku_code_snapshot,"
              +"(SELECT COALESCE(SUM(x.quantity),0) FROM sales_order_item x WHERE x.merchant_id=q.merchant_id AND x.order_id=q.id) AS total_qty,"
              +"(SELECT COUNT(*) FROM sales_order_item x WHERE x.merchant_id=q.merchant_id AND x.order_id=q.id) AS line_count"
              +" FROM (SELECT "+innerColumns+",'"+filter+"' AS category FROM sales_order o"
              +" WHERE o.merchant_id=? AND o.customer_id=?"+(beforeId==null?"":" AND o.id<?")+predicate
              +" ORDER BY o.id DESC LIMIT ?) q"
              +" LEFT JOIN sales_order_item i ON i.id=(SELECT MIN(x.id) FROM sales_order_item x WHERE x.merchant_id=q.merchant_id AND x.order_id=q.id) AND i.merchant_id=q.merchant_id AND i.order_id=q.id"
              +" ORDER BY q.id DESC";
            args.add(size+1);
        }
        List<OrderListItem> rows=jdbc.query(sql,(r,n)->new OrderListItem(String.valueOf(r.getLong("id")),r.getString("order_no"),r.getString("category"),
            r.getString("order_status"),r.getString("payment_status"),r.getString("fulfillment_status"),r.getBigDecimal("payable_amount"),r.getBigDecimal("paid_amount"),
            r.getObject("created_at",LocalDateTime.class),r.getBoolean("deadline_elapsed"),r.getString("product_name_snapshot"),r.getString("style_code_snapshot"),r.getString("sku_code_snapshot"),r.getLong("total_qty"),r.getLong("line_count")),args.toArray());
        boolean more=rows.size()>size;List<OrderListItem> items=List.copyOf(rows.subList(0,Math.min(size,rows.size())));
        return new OrderPage(items,more,more?items.get(items.size()-1).cursor():null);
    }
    public record OrderSummary(Map<String,Long> counts){}
    public record OrderListItem(String cursor,String orderNo,String category,String orderStatus,String paymentStatus,String fulfillmentStatus,
         BigDecimal payableAmount,BigDecimal paidAmount,LocalDateTime createdAt,boolean deadlineElapsed,String productName,String styleCode,String skuCode,long totalQuantity,long lineCount){}
    public record OrderPage(List<OrderListItem> items,boolean hasMore,String nextCursor){}

    @Transactional(readOnly = true)
    public OrderView getOrder(ConsumerPrincipal principal, String orderNo) {
        requireActiveCustomer(principal, false);
        List<Long> ids = jdbc.queryForList("""
                SELECT id FROM sales_order
                WHERE merchant_id=? AND customer_id=? AND order_no=?
                """, Long.class, principal.merchantId(), principal.customerId(), orderNo);
        if (ids.isEmpty()) {
            throw BusinessException.notFound("ORDER_NOT_FOUND", "订单不存在");
        }
        return loadOrder(principal, ids.get(0));
    }

    /**
     * Called by the scheduled expiry job. Order status and reservation release
     * happen in the same database transaction and are safe to run repeatedly.
     */
    @Transactional(isolation=org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public int closeExpiredOrders() {
        // Candidate discovery must not lock the expiry index before the canonical order lock.
        List<ExpiryCandidate> expired = jdbc.query("""
                SELECT id, merchant_id, order_no
                FROM sales_order
                WHERE order_status='PENDING_PAYMENT'
                  AND payment_deadline_at<=NOW(3)
                ORDER BY payment_deadline_at, id
                LIMIT 100
                """, (rs, rowNum) -> new ExpiryCandidate(
                rs.getLong("id"), rs.getLong("merchant_id"),rs.getString("order_no")));

        List<ExpiredOrder> lockedOrders=new ArrayList<>();
        for (ExpiryCandidate candidate : expired) {
            ExpiredOrder order=SalesOrderLock.byNumberSkipLocked(jdbc,candidate.merchantId(),candidate.orderNo(),
                    "id,merchant_id,order_status,payment_deadline_at<=NOW(3)",
                    rs->rs.next()&&rs.getLong(1)==candidate.orderId()
                            &&"PENDING_PAYMENT".equals(rs.getString(3))&&rs.getBoolean(4)
                            ?new ExpiredOrder(rs.getLong(1),rs.getLong(2)):null);
            if(order!=null)lockedOrders.add(order);
        }
        // Batch compatibility path: lock the union of warehouses and stock keys once,
        // rather than acquiring another order/warehouse while holding prior stock.
        var warehouseIds=new java.util.TreeMap<Long,java.util.Set<Long>>();
        var stockKeys=new java.util.TreeMap<Long,java.util.Set<WarehouseStockLocks.StockKey>>();
        for(ExpiredOrder order:lockedOrders){
            var keys=jdbc.query("""
                    SELECT warehouse_id,sku_id FROM sales_order_item_reservation
                    WHERE merchant_id=? AND order_id=? ORDER BY id FOR UPDATE
                    """,(r,n)->new WarehouseStockLocks.StockKey(r.getLong(1),r.getLong(2)),order.merchantId(),order.orderId());
            for(var key:keys){
                warehouseIds.computeIfAbsent(order.merchantId(),m->new java.util.TreeSet<>()).add(key.warehouse());
                stockKeys.computeIfAbsent(order.merchantId(),m->new java.util.HashSet<>()).add(key);
            }
        }
        warehouseIds.forEach((m,ids)->WarehouseStockLocks.warehousesShared(jdbc,m,ids));
        stockKeys.forEach((m,keys)->WarehouseStockLocks.stockRows(jdbc,m,keys));
        int closedCount=0;
        for(ExpiredOrder order:lockedOrders)if(closeExpiredOrderInternal(order))closedCount++;
        return closedCount;
    }

    /**
     * Closes one expired order after the payment layer has confirmed that the
     * corresponding remote payment can no longer succeed.
     */
    @Transactional(isolation=org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public boolean closeExpiredOrder(long orderId) {
        ExpiryCandidate candidate=jdbc.query("SELECT id,merchant_id,order_no FROM sales_order WHERE id=?",
                rs->rs.next()?new ExpiryCandidate(rs.getLong(1),rs.getLong(2),rs.getString(3)):null,orderId);
        if(candidate==null)return false;
        ExpiredOrder order=SalesOrderLock.byNumber(jdbc,candidate.merchantId(),candidate.orderNo(),
                "id,merchant_id,order_status,payment_deadline_at<=NOW(3)",
                rs->rs.next()&&rs.getLong(1)==candidate.orderId()
                        &&"PENDING_PAYMENT".equals(rs.getString(3))&&rs.getBoolean(4)
                        ?new ExpiredOrder(rs.getLong(1),rs.getLong(2)):null);
        return order!=null&&closeExpiredOrderInternal(order,true);
    }

    /**
     * V51 P1: consumer-initiated cancel of an unpaid order before its payment
     * deadline. The payment layer must already have closed/verified every
     * remote WeChat attempt; this only releases reservations and closes.
     */
    @Transactional(isolation=org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public boolean closeUnpaidOrder(long orderId) {
        ExpiryCandidate candidate=jdbc.query("SELECT id,merchant_id,order_no FROM sales_order WHERE id=?",
                rs->rs.next()?new ExpiryCandidate(rs.getLong(1),rs.getLong(2),rs.getString(3)):null,orderId);
        if(candidate==null)return false;
        ExpiredOrder order=SalesOrderLock.byNumber(jdbc,candidate.merchantId(),candidate.orderNo(),
                "id,merchant_id,order_status",
                rs->rs.next()&&rs.getLong(1)==candidate.orderId()
                        &&"PENDING_PAYMENT".equals(rs.getString(3))
                        ?new ExpiredOrder(rs.getLong(1),rs.getLong(2)):null);
        boolean closed=order!=null&&closeExpiredOrderInternal(order,false);
        if(closed)log.info("[{}] unpaid order cancelled by consumer, reservations released",candidate.orderNo());
        return closed;
    }

    private boolean closeExpiredOrderInternal(ExpiredOrder order) {
        return closeExpiredOrderInternal(order,true);
    }

    private boolean closeExpiredOrderInternal(ExpiredOrder order,boolean requireExpired) {
        // The order row is already locked. All attempts, not just the latest,
        // must be terminal and unpaid before inventory may be released.
        List<String> states = jdbc.query("""
                SELECT status FROM payment_transaction WHERE merchant_id=? AND order_id=? ORDER BY id FOR UPDATE
                """, (rs,n)->rs.getString(1),order.merchantId(),order.orderId());
        if (states.stream().anyMatch(s -> !"CLOSED".equals(s) && !"FAILED".equals(s))) return false;
        if (!OrderReservationIntegrity.matches(jdbc,order.merchantId(),order.orderId(),"RESERVED"))
            return false;
        int changed = jdbc.update("""
                UPDATE sales_order
                SET order_status='CLOSED', closed_at=NOW(3), updated_at=NOW(3)
                WHERE id=? AND merchant_id=?
                  AND order_status='PENDING_PAYMENT' AND payment_status='UNPAID'
                  AND paid_amount=0 AND fulfillment_status='UNFULFILLED'
                """+(requireExpired?" AND payment_deadline_at<=NOW(3)":""),
                order.orderId(), order.merchantId());
        if (changed != 1) return false;

        List<ReservationAggregate> reservations = OrderReservationIntegrity
                .reservedAggregates(jdbc,order.merchantId(),order.orderId()).stream()
                .map(r->new ReservationAggregate(r.warehouseId(),r.skuId(),r.quantity())).toList();

        WarehouseStockLocks.warehousesShared(jdbc,order.merchantId(),reservations.stream().map(ReservationAggregate::warehouseId).toList());
        WarehouseStockLocks.stockRows(jdbc,order.merchantId(),reservations.stream()
                .map(r->new WarehouseStockLocks.StockKey(r.warehouseId(),r.skuId())).toList());
        for (ReservationAggregate reservation : reservations) {
            int released = jdbc.update("""
                    UPDATE inventory
                    SET reserved_qty=reserved_qty-?, updated_at=NOW(3)
                    WHERE merchant_id=? AND warehouse_id=? AND sku_id=?
                      AND reserved_qty>=?
                    """, reservation.quantity(), order.merchantId(),
                    reservation.warehouseId(), reservation.skuId(), reservation.quantity());
            if (released != 1) {
                throw new IllegalStateException(
                        "订单超时释放库存失败，订单ID=" + order.orderId()
                                + "，SKU=" + reservation.skuId());
            }
            InventoryTxnAudit.record(jdbc, order.merchantId(), reservation.warehouseId(),
                    reservation.skuId(), "RELEASE", 0, -reservation.quantity(),
                    "SALES_ORDER", order.orderId(),
                    requireExpired?"未付款订单超时释放库存":"未付款订单取消释放库存",
                    "SYSTEM", null, false);
        }

        jdbc.update("""
                UPDATE sales_order_item_reservation
                SET status='RELEASED', updated_at=NOW(3)
                WHERE merchant_id=? AND order_id=? AND status='RESERVED'
                """, order.merchantId(), order.orderId());
        // V50: a share order behind this sales order ends EXPIRED (deadline)
        // or CANCELLED (consumer cancel), and its temporary customer number
        // is voided when nothing else keeps it alive. Same transaction.
        ShareOrderHooks.onOrderClosedUnpaid(jdbc, order.merchantId(), order.orderId(), requireExpired);
        return true;
    }

    private List<CartLine> findSelectedCartLines(ConsumerPrincipal principal, boolean lock) {
        List<Long> cartIds = jdbc.queryForList("""
                SELECT id FROM consumer_cart
                WHERE merchant_id=? AND customer_id=?
                LIMIT 1
                """ + (lock ? " FOR UPDATE" : ""),
                Long.class, principal.merchantId(), principal.customerId());
        if (cartIds.isEmpty()) return List.of();
        // The cart parent row is already held FOR UPDATE by lockCart(), which serializes
        // all cart mutations. Use shared locks for the joined product/SKU rows so different
        // SKUs of the same product can check sellability concurrently while product/SKU
        // administration still waits for checkout to finish.
        return jdbc.query("""
                SELECT ci.id AS cart_item_id, ci.sku_id, ci.quantity, ci.livestream_activity_id,
                       p.id AS product_id, p.product_name, p.style_code,
                       p.status AS product_status, p.deleted AS product_deleted,
                       p.visibility AS product_visibility,
                       s.sku_code, s.color_name, s.size_name, s.specification_json,
                       s.status AS sku_status, s.deleted AS sku_deleted,
                       COALESCE(NULLIF(s.image_url, ''), p.cover_image_url) AS image_url
                FROM consumer_cart_item ci
                JOIN product_sku s
                  ON s.merchant_id=ci.merchant_id AND s.id=ci.sku_id
                JOIN product p
                  ON p.merchant_id=s.merchant_id AND p.id=s.product_id
                WHERE ci.merchant_id=? AND ci.cart_id=? AND ci.is_selected=1
                ORDER BY ci.id
                """ + (lock ? " FOR SHARE" : ""),
                (rs, rowNum) -> {
                    long activityValue = rs.getLong("livestream_activity_id");
                    Long activityId = rs.wasNull() ? null : activityValue;
                    return new CartLine(
                            rs.getLong("cart_item_id"),
                            rs.getLong("product_id"),
                            rs.getLong("sku_id"),
                            rs.getString("product_name"),
                            rs.getString("style_code"),
                            rs.getString("sku_code"),
                            rs.getString("color_name"),
                            rs.getString("size_name"),
                            rs.getString("specification_json"),
                            rs.getString("image_url"),
                            rs.getInt("quantity"),
                            activityId,
                            rs.getInt("product_status") == 1
                                    && rs.getInt("product_deleted") == 0
                                    && "PUBLIC".equals(rs.getString("product_visibility"))
                                    && rs.getInt("sku_deleted") == 0
                                    && rs.getInt("sku_status") == 1
                    );
                }, principal.merchantId(), cartIds.get(0));
    }

    private Map<String, QuoteLine> quoteLines(
            ConsumerPrincipal principal, List<CartLine> lines) {
        List<QuoteItemCommand> commands = lines.stream()
                .filter(CartLine::sellable)
                .map(line -> new QuoteItemCommand(
                        line.skuId(), line.quantity(), line.livestreamActivityId()))
                .toList();
        if (commands.isEmpty()) return Map.of();
        QuoteResult result = quotes.quote(
                commands, principal.customerId(), principal.merchantId());
        Map<String, QuoteLine> resultMap = new HashMap<>();
        for (QuoteLine line : result.items()) {
            resultMap.put(scopeKey(line.skuId(), line.livestreamActivityId()), line);
        }
        return resultMap;
    }

    private StockSnapshot stockSnapshot(
            long merchantId, List<CartLine> lines, List<WarehouseStockLocks.Warehouse> lockedWarehouses) {
        Map<Long, Long> required = aggregateQuantity(lines);
        if (required.isEmpty()) {
            return new StockSnapshot(null, null, false, Map.of(), false, List.of());
        }
        List<Long> skuIds = required.keySet().stream().sorted().toList();
        String placeholders = String.join(",", java.util.Collections.nCopies(skuIds.size(), "?"));
        List<Object> args = new ArrayList<>();
        args.add(merchantId);
        args.addAll(skuIds);
        String sql = """
                SELECT w.id AS warehouse_id, w.warehouse_name, w.is_default, w.sort_order,
                       i.sku_id, i.on_hand_qty, i.reserved_qty, i.warning_qty
                FROM warehouse w
                JOIN inventory i
                  ON i.merchant_id=w.merchant_id AND i.warehouse_id=w.id
                WHERE w.merchant_id=? AND w.status=1 AND i.sku_id IN (""" + placeholders + """
                )
                ORDER BY w.is_default DESC, w.sort_order ASC, w.id ASC, i.sku_id
                """;

        List<WarehouseStockRow> rows;
        if(lockedWarehouses!=null){
            // Current point reads in warehouse/SKU order; restore configured priority only
            // after acquiring the locks, so fulfillment policy is unchanged.
            Map<Long,List<WarehouseStockRow>> lockedRows=new HashMap<>();
            for(var w:lockedWarehouses){
                List<WarehouseStockRow> current=new ArrayList<>();
                for(long sku:skuIds){
                    WarehouseStockRow row=WarehouseStockLocks.stock(jdbc,merchantId,w.id(),sku,
                            "on_hand_qty,reserved_qty,warning_qty",r->r.next()?new WarehouseStockRow(
                                    w.id(),w.name(),sku,Math.max(0L,r.getLong(1)-r.getLong(2)),
                                    r.getObject(3,Long.class)):null);
                    if(row!=null)current.add(row);
                }
                lockedRows.put(w.id(),current);
            }
            rows=lockedWarehouses.stream().sorted(java.util.Comparator
                    .comparing(WarehouseStockLocks.Warehouse::preferred).reversed()
                    .thenComparingInt(WarehouseStockLocks.Warehouse::sortOrder)
                    .thenComparingLong(WarehouseStockLocks.Warehouse::id))
                    .flatMap(w->lockedRows.get(w.id()).stream()).toList();
        }else rows = jdbc.query(sql, (rs, rowNum) -> {
            long onHand = rs.getLong("on_hand_qty");
            long reserved = rs.getLong("reserved_qty");
            return new WarehouseStockRow(
                    rs.getLong("warehouse_id"), rs.getString("warehouse_name"),
                    rs.getLong("sku_id"), Math.max(0L, onHand - reserved),
                    rs.getObject("warning_qty", Long.class));
        }, args.toArray());

        Map<Long, Map<Long, Long>> byWarehouse = new LinkedHashMap<>();
        Map<Long, String> warehouseNames = new HashMap<>();
        for (WarehouseStockRow row : rows) {
            byWarehouse.computeIfAbsent(row.warehouseId(), ignored -> new HashMap<>())
                    .put(row.skuId(), row.available());
            warehouseNames.put(row.warehouseId(), row.warehouseName());
        }

        WarehouseAllocationPlanner.Plan allocationPlan = WarehouseAllocationPlanner.plan(
                required, rows.stream().map(row -> new WarehouseAllocationPlanner.Stock(
                        row.warehouseId(), row.skuId(), row.available())).toList());

        // Expose the primary warehouse only when an actual checkout is allowed.
        Long selectedWarehouseId = allocationPlan.fulfillable()
                && (allocationPlan.singleWarehouse() || multiWarehouseCheckoutEnabled)
                ? allocationPlan.allocations().getFirst().warehouseId() : null;
        String selectedWarehouseName = selectedWarehouseId == null
                ? null : warehouseNames.get(selectedWarehouseId);

        Map<Long, StockItem> stockItems = new HashMap<>();
        for (Long skuId : skuIds) {
            long totalAvailable = 0;
            long maxSingleWarehouseAvailable = 0;
            for (Map<Long, Long> warehouseStock : byWarehouse.values()) {
                long available = warehouseStock.getOrDefault(skuId, 0L);
                totalAvailable += available;
                maxSingleWarehouseAvailable = Math.max(maxSingleWarehouseAvailable, available);
            }
            // Display tier (V7-028) follows the same sellable basis as
            // the catalog/cart; the manual threshold is the smallest set
            // warning_qty among enabled warehouses for this SKU.
            Long threshold = null;
            for (WarehouseStockRow row : rows) {
                if (row.skuId() == skuId && row.warningQty() != null) {
                    threshold = threshold == null ? row.warningQty()
                            : Math.min(threshold, row.warningQty());
                }
            }
            stockItems.put(skuId, new StockItem(
                    totalAvailable,
                    maxSingleWarehouseAvailable,
                    maxSingleWarehouseAvailable >= required.get(skuId),
                    StockLevel.of(multiWarehouseCheckoutEnabled
                            ? totalAvailable : maxSingleWarehouseAvailable, threshold)));
        }

        return new StockSnapshot(
                selectedWarehouseId, selectedWarehouseName,
                allocationPlan.singleWarehouse(), Map.copyOf(stockItems), allocationPlan.fulfillable(), allocationPlan.allocations());
    }

    private boolean canAllocate(StockSnapshot stock) {
        return stock.singleWarehouseFulfillable()
                || (multiWarehouseCheckoutEnabled && stock.multiWarehouseStockAvailable());
    }

    private Map<Long, Long> aggregateQuantity(List<CartLine> lines) {
        Map<Long, Long> result = new LinkedHashMap<>();
        for (CartLine line : lines) {
            result.merge(line.skuId(), (long) line.quantity(), Long::sum);
        }
        return result;
    }

    private AddressView selectAddress(List<AddressView> addresses, Long addressId) {
        if (addressId != null) {
            return addresses.stream().filter(address -> address.id() == addressId)
                    .findFirst()
                    .orElseThrow(() -> BusinessException.notFound(
                            "CUSTOMER_ADDRESS_NOT_FOUND", "所选收货地址不存在"));
        }
        return addresses.stream().filter(AddressView::isDefault).findFirst().orElse(null);
    }

    private AddressView findAndLockAddress(ConsumerPrincipal principal, long addressId) {
        List<AddressView> rows = jdbc.query("""
                SELECT id, recipient_name, phone, province, city, district,
                       detail_address, postal_code, is_default, created_at, updated_at
                FROM customer_address
                WHERE merchant_id=? AND customer_id=? AND id=?
                FOR UPDATE
                """, (rs, rowNum) -> new AddressView(
                rs.getLong("id"), rs.getString("recipient_name"), rs.getString("phone"),
                rs.getString("province"), rs.getString("city"), rs.getString("district"),
                rs.getString("detail_address"), rs.getString("postal_code"),
                rs.getBoolean("is_default"),
                rs.getTimestamp("created_at").toLocalDateTime(),
                rs.getTimestamp("updated_at").toLocalDateTime()
        ), principal.merchantId(), principal.customerId(), addressId);
        if (rows.isEmpty()) {
            throw BusinessException.notFound("CUSTOMER_ADDRESS_NOT_FOUND", "所选收货地址不存在");
        }
        return rows.get(0);
    }

    private BigDecimal findShippingFee(long merchantId, boolean lockShared) {
        List<BigDecimal> fees = jdbc.query("""
                SELECT flat_shipping_fee
                FROM merchant_shipping_config
                WHERE merchant_id=? AND status=1 AND flat_shipping_fee IS NOT NULL
                """ + (lockShared ? " FOR SHARE" : ""),
                (rs, rowNum) -> rs.getBigDecimal("flat_shipping_fee"), merchantId);
        return fees.isEmpty() ? null : fees.get(0);
    }

    private void lockCart(ConsumerPrincipal principal) {
        List<Long> ids = jdbc.queryForList("""
                SELECT id FROM consumer_cart
                WHERE merchant_id=? AND customer_id=?
                LIMIT 1
                FOR UPDATE
                """, Long.class, principal.merchantId(), principal.customerId());
        if (ids.isEmpty()) {
            throw BusinessException.badRequest("ORDER_CART_EMPTY", "购物车不存在或没有已选商品");
        }
    }

    private void requireActiveCustomer(ConsumerPrincipal principal, boolean lock) {
        if (principal == null || principal.customerId() < 1 || principal.merchantId() < 1) {
            throw BusinessException.unauthorized("CONSUMER_AUTH_REQUIRED", "请先登录后创建订单");
        }
        if(lock&&jdbc.query("SELECT id FROM customer WHERE merchant_id=? AND id=? AND status=1 FOR UPDATE",
                r->r.next()?r.getLong(1):null,principal.merchantId(),principal.customerId())==null)
            throw BusinessException.forbidden("CUSTOMER_ACCOUNT_UNAVAILABLE","当前客户账户不可用");
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM customer c
                JOIN sys_merchant m ON m.id=c.merchant_id
                WHERE c.merchant_id=? AND c.id=? AND c.status=1
                  AND m.status=1 AND m.merchant_code=?
                """, Integer.class, principal.merchantId(), principal.customerId(), merchantCode);
        if (count == null || count != 1) {
            throw BusinessException.forbidden("CUSTOMER_ACCOUNT_UNAVAILABLE", "当前客户账户不可用");
        }

    }

    private void validateIdempotencyKey(String key) {
        if (key == null || !key.matches("[A-Za-z0-9._:-]{8,64}")) {
            throw BusinessException.badRequest(
                    "IDEMPOTENCY_KEY_INVALID", "请提供8至64位有效幂等键");
        }
    }

    private String generateOrderNo(LocalDateTime createdAt) {
        return "FH" + createdAt.format(ORDER_TIME)
                + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase();
    }

    private String scopeKey(long skuId, Long activityId) {
        return skuId + ":" + (activityId == null ? "0" : activityId);
    }

    private Map<String, Object> addressSnapshot(AddressView address) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("recipientName", address.recipientName());
        snapshot.put("phone", address.phone());
        snapshot.put("province", address.province());
        snapshot.put("city", address.city());
        snapshot.put("district", address.district());
        snapshot.put("detailAddress", address.detailAddress());
        snapshot.put("postalCode", address.postalCode());
        return snapshot;
    }

    private Map<String, Object> specificationSnapshot(CartLine line) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("colorName", line.colorName());
        snapshot.put("sizeName", line.sizeName());
        try {
            JsonNode specification = line.specificationJson() == null
                    ? objectMapper.createObjectNode()
                    : objectMapper.readTree(line.specificationJson());
            snapshot.put("specification", specification);
        } catch (JsonProcessingException exception) {
            snapshot.put("specification", line.specificationJson());
        }
        return snapshot;
    }

    private Map<String, Object> priceSnapshot(ConsumerPrincipal principal, QuoteLine quote) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("customerId", principal.customerId());
        snapshot.put("livestreamActivityId", quote.livestreamActivityId());
        snapshot.put("productBasePrice", quote.productBasePrice());
        snapshot.put("skuBasePrice", quote.skuBasePrice());
        snapshot.put("customerPrice", quote.customerPrice());
        snapshot.put("livestreamPrice", quote.livestreamPrice());
        snapshot.put("unitPrice", quote.unitPrice());
        snapshot.put("lineAmount", quote.lineAmount());
        snapshot.put("priceSource", quote.priceSource());
        snapshot.put("quotedAt", LocalDateTime.now().toString());
        return snapshot;
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("订单快照序列化失败", exception);
        }
    }

    private OrderView loadOrder(ConsumerPrincipal principal, long orderId) {
        List<OrderRow> orders = jdbc.query("""
                SELECT o.id, o.order_no, o.order_status, o.payment_status,
                       o.fulfillment_status, o.currency, o.item_amount, o.discount_amount,
                       o.shipping_fee, o.payable_amount, o.paid_amount, o.warehouse_id,
                       w.warehouse_name, o.recipient_name_snapshot, o.recipient_phone_snapshot,
                       CAST(o.address_snapshot AS CHAR) AS address_snapshot,
                       o.remark, o.created_at, o.payment_deadline_at, o.paid_at, o.closed_at
                FROM sales_order o
                JOIN warehouse w ON w.merchant_id=o.merchant_id AND w.id=o.warehouse_id
                WHERE o.merchant_id=? AND o.customer_id=? AND o.id=?
                """, (rs, rowNum) -> new OrderRow(
                rs.getLong("id"), rs.getString("order_no"), rs.getString("order_status"),
                rs.getString("payment_status"), rs.getString("fulfillment_status"),
                rs.getString("currency"), rs.getBigDecimal("item_amount"),
                rs.getBigDecimal("discount_amount"), rs.getBigDecimal("shipping_fee"),
                rs.getBigDecimal("payable_amount"), rs.getBigDecimal("paid_amount"),
                rs.getLong("warehouse_id"), rs.getString("warehouse_name"),
                rs.getString("recipient_name_snapshot"), rs.getString("recipient_phone_snapshot"),
                rs.getString("address_snapshot"), rs.getString("remark"),
                rs.getTimestamp("created_at").toLocalDateTime(),
                rs.getTimestamp("payment_deadline_at").toLocalDateTime(),
                rs.getTimestamp("paid_at") == null ? null : rs.getTimestamp("paid_at").toLocalDateTime(),
                rs.getTimestamp("closed_at") == null ? null : rs.getTimestamp("closed_at").toLocalDateTime()
        ), principal.merchantId(), principal.customerId(), orderId);
        if (orders.isEmpty()) {
            throw BusinessException.notFound("ORDER_NOT_FOUND", "订单不存在");
        }
        OrderRow order = orders.get(0);
        List<OrderItemView> items = jdbc.query("""
                SELECT id, product_id, sku_id, product_name_snapshot, style_code_snapshot, sku_code_snapshot,
                       CAST(specification_snapshot AS CHAR) AS specification_snapshot,
                       unit_price, quantity, line_amount, price_source_snapshot
                FROM sales_order_item
                WHERE merchant_id=? AND order_id=?
                ORDER BY id
                """, (rs, rowNum) -> new OrderItemView(
                rs.getLong("id"), rs.getLong("product_id"), rs.getLong("sku_id"),
                rs.getString("product_name_snapshot"),
                rs.getString("style_code_snapshot"), rs.getString("sku_code_snapshot"),
                readJsonMap(rs.getString("specification_snapshot")),
                rs.getBigDecimal("unit_price"), rs.getInt("quantity"),
                rs.getBigDecimal("line_amount"), rs.getString("price_source_snapshot")
        ), principal.merchantId(), orderId);

        ShipmentView shipment=jdbc.query("""
                SELECT t.carrier_code,t.tracking_no,t.shipped_at,CAST(l.track_json AS CHAR),l.track_at,
                       l.provider,l.sync_status,
                       GREATEST(0,COALESCE(TIMESTAMPDIFF(SECOND,NOW(3),DATE_ADD(l.sync_at,INTERVAL 60 SECOND)),0)) AS refresh_remaining_seconds
                FROM shipping_task t
                LEFT JOIN logistics_waybill l ON l.merchant_id=t.merchant_id AND l.task_id=t.id AND l.status='ACTIVE'
                    AND l.carrier_code=t.carrier_code AND l.tracking_no=t.tracking_no
                WHERE t.merchant_id=? AND t.order_id=? AND t.status='SHIPPED'
                """,r->{
                    if(!r.next())return null;
                    String provider=r.getString(6);
                    boolean refreshSupported=(kuaidi100!=null&&kuaidi100.enabled())
                        ||(wechatLogistics!=null&&wechatLogistics.enabled()&&"WECHAT".equals(provider));
                    return new ShipmentView(
                        AdminShippingService.CARRIERS.getOrDefault(r.getString(1),r.getString(1)),
                        r.getString(2),r.getObject(3,LocalDateTime.class),readTracks(r.getString(4)),r.getObject(5,LocalDateTime.class),
                        provider,r.getString(7),r.getInt(8),refreshSupported);
                },principal.merchantId(),orderId);

                 List<PackageShipmentView> packageShipments=jdbc.query("""
                 SELECT p.id AS package_id,p.fulfillment_id,w.id AS waybill_id,p.package_no,p.status,
                        wh.warehouse_name,
                        COALESCE(c.carrier_name,w.carrier_code) AS carrier_name,w.tracking_no,w.shipped_at,
                        CAST(w.track_json AS CHAR) AS track_json,w.track_at,w.sync_status,
                        GREATEST(0,COALESCE(TIMESTAMPDIFF(SECOND,NOW(3),DATE_ADD(w.sync_at,INTERVAL 60 SECOND)),0)) AS refresh_remaining_seconds
                 FROM logistics_package p
                 JOIN order_fulfillment f ON f.merchant_id=p.merchant_id AND f.id=p.fulfillment_id
                 JOIN warehouse wh ON wh.merchant_id=p.merchant_id AND wh.id=p.warehouse_id
                 LEFT JOIN logistics_package_waybill w ON w.merchant_id=p.merchant_id
                   AND w.fulfillment_id=p.fulfillment_id AND w.package_id=p.id AND w.status='ACTIVE'
                 LEFT JOIN logistics_carrier c ON c.carrier_code=w.carrier_code
                 WHERE p.merchant_id=? AND p.order_id=? AND p.status<>'CANCELLED'
                 ORDER BY f.warehouse_id,p.id
                 """,(rs,rowNum)->{
                 String status=rs.getString("status");
                 String trackingNo=rs.getString("tracking_no");
                 // V45-3 W02: mirror the SINGLE refresh gate per package so the
                 // mini program can render a working per-package refresh button
                 // instead of a dead end on MULTI orders.
                 boolean refreshSupported=kuaidi100!=null&&kuaidi100.enabled()
                     &&("SHIPPED".equals(status)||"SIGNED".equals(status))
                     &&trackingNo!=null&&!trackingNo.isBlank();
                 return new PackageShipmentView(
                 rs.getLong("package_id"),rs.getLong("fulfillment_id"),rs.getObject("waybill_id",Long.class),
                 rs.getString("package_no"),status,
                 rs.getString("warehouse_name"),rs.getString("carrier_name"),trackingNo,
                 rs.getObject("shipped_at",LocalDateTime.class),readTracks(rs.getString("track_json")),
                 rs.getObject("track_at",LocalDateTime.class),rs.getString("sync_status"),
                 rs.getInt("refresh_remaining_seconds"),refreshSupported);
                 },principal.merchantId(),orderId);

return new OrderView(
                order.id(), order.orderNo(), order.orderStatus(), order.paymentStatus(),
                order.fulfillmentStatus(), order.currency(), order.itemAmount(),
                order.discountAmount(), order.shippingFee(), order.payableAmount(),
                order.paidAmount(), order.warehouseId(), order.warehouseName(),
                order.recipientName(), order.recipientPhone(),
                readJsonMap(order.addressSnapshot()), order.remark(),
                order.createdAt(), order.paymentDeadlineAt(), order.paidAt(),
                order.closedAt(), List.copyOf(items),shipment,packageShipments);
    }

    private Map<String, Object> readJsonMap(String json) {
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (JsonProcessingException exception) {
            return Map.of();
        }
    }

    private record CartLine(
            long cartItemId,
            long productId,
            long skuId,
            String productName,
            String styleCode,
            String skuCode,
            String colorName,
            String sizeName,
            String specificationJson,
            String imageUrl,
            int quantity,
            Long livestreamActivityId,
            boolean sellable
    ) {}

    private record WarehouseStockRow(
            long warehouseId, String warehouseName, long skuId, long available,
            Long warningQty) {}

    private record StockItem(
            long totalAvailable, long maxSingleWarehouseAvailable, boolean stockAvailable,
            StockLevel stockLevel) {}

    private record StockSnapshot(
            Long warehouseId, String warehouseName, boolean singleWarehouseFulfillable,
            Map<Long, StockItem> items, boolean multiWarehouseStockAvailable,
            List<WarehouseAllocationPlanner.Allocation> allocations) {}

    private record ExpiredOrder(long orderId, long merchantId) {}
    private record ExpiryCandidate(long orderId,long merchantId,String orderNo) {}

    private record ReservationAggregate(long warehouseId, long skuId, long quantity) {}

    private record OrderRow(
            long id, String orderNo, String orderStatus, String paymentStatus,
            String fulfillmentStatus, String currency, BigDecimal itemAmount,
            BigDecimal discountAmount, BigDecimal shippingFee, BigDecimal payableAmount,
            BigDecimal paidAmount, @JsonIgnore long warehouseId, @JsonIgnore String warehouseName,
            String recipientName, String recipientPhone, String addressSnapshot,
            String remark, LocalDateTime createdAt, LocalDateTime paymentDeadlineAt,
            LocalDateTime paidAt, LocalDateTime closedAt) {}

    public record ConfirmationItem(
            long cartItemId, long productId, long skuId,
            String productName, String styleCode, String skuCode,
            String colorName, String sizeName, String imageUrl,
            int quantity, Long livestreamActivityId,
            BigDecimal unitPrice, BigDecimal lineAmount, String priceSource,
            boolean priceAvailable, boolean sellable,
            @JsonIgnore long totalAvailableQuantity, @JsonIgnore long maxSingleWarehouseAvailableQuantity,
            boolean stockAvailable, StockLevel stockLevel,
            String unavailableReason,Map<String,Object> specificationSnapshot) {}

    public record ConfirmationView(
            List<ConfirmationItem> items,
            List<AddressView> addresses,
            AddressView selectedAddress,
            int itemCount,
            int totalQuantity,
            BigDecimal itemAmount,
            BigDecimal shippingFee,
            BigDecimal payableAmount,
            boolean priceAvailable,
            boolean stockAvailable,
            boolean shippingFeeConfigured,
            boolean canCreateOrder,
            @JsonIgnore Long warehouseId,
            @JsonIgnore String warehouseName,
            List<String> blockingReasons,String confirmationFingerprint,String checkoutOwner,
            boolean multiWarehouseStockAvailable) {
        public ConfirmationView {
            items = List.copyOf(items);
            addresses = List.copyOf(addresses);
            blockingReasons = List.copyOf(blockingReasons);
        }
    }

    public record OrderItemView(
            long itemId, long productId, long skuId,
            String productName, String styleCode, String skuCode,
            Map<String, Object> specificationSnapshot,
            BigDecimal unitPrice, int quantity, BigDecimal lineAmount, String priceSource) {}

    // Damaged track JSON must degrade to an empty track list, never
    // fail the whole order detail (V7-019). Covers malformed JSON, a
    // JSON null, and null elements inside the array.
    private List<com.jiejie.fahuo.app.wechat.WechatLogisticsGateway.Track> readTracks(String data){
        if(data==null||data.isBlank())return List.of();
        try{
            List<com.jiejie.fahuo.app.wechat.WechatLogisticsGateway.Track> tracks=
                objectMapper.readValue(data,new TypeReference<>(){});
            if(tracks==null)return List.of();
            return tracks.stream().filter(java.util.Objects::nonNull).toList();
        }catch(Exception e){
            log.warn("物流轨迹 JSON 损坏，已降级为空轨迹: {}", e.getClass().getSimpleName());
            return List.of();
        }
    }
    public record ShipmentView(String carrierName,String trackingNo,LocalDateTime shippedAt,
        List<com.jiejie.fahuo.app.wechat.WechatLogisticsGateway.Track> tracks,LocalDateTime trackAt,
        String provider,String syncStatus,int refreshRemainingSeconds,boolean refreshSupported){
        public ShipmentView { tracks=tracks==null?List.of():List.copyOf(tracks); }
    }

    public record PackageShipmentView(long packageId,@JsonIgnore long fulfillmentId,@JsonIgnore Long waybillId,
            String packageNo,String status,String warehouseName,
            String carrierName,String trackingNo,LocalDateTime shippedAt,
            List<com.jiejie.fahuo.app.wechat.WechatLogisticsGateway.Track> tracks,LocalDateTime trackAt,
            String syncStatus,int refreshRemainingSeconds,boolean refreshSupported) {
        public PackageShipmentView { tracks=tracks==null?List.of():List.copyOf(tracks); }
    }

    public record OrderView(
            long orderId, String orderNo, String orderStatus, String paymentStatus,
            String fulfillmentStatus, String currency, BigDecimal itemAmount,
            BigDecimal discountAmount, BigDecimal shippingFee, BigDecimal payableAmount,
            BigDecimal paidAmount, long warehouseId, String warehouseName,
            String recipientName, String recipientPhone, Map<String, Object> addressSnapshot,
            String remark, LocalDateTime createdAt, LocalDateTime paymentDeadlineAt,
            LocalDateTime paidAt, LocalDateTime closedAt, List<OrderItemView> items,ShipmentView shipment,
            List<PackageShipmentView> packageShipments) {
        public OrderView {
            addressSnapshot = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(addressSnapshot));
            items = List.copyOf(items);
            packageShipments = List.copyOf(packageShipments);
        }
    }
}
