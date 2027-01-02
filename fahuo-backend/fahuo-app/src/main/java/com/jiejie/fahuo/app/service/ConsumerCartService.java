package com.jiejie.fahuo.app.service;

import com.fasterxml.jackson.annotation.JsonIgnore;

import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService.QuoteItemCommand;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService.QuoteLine;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService.QuoteResult;
import com.jiejie.fahuo.product.StockLevel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
public class ConsumerCartService {
    private static final int MAX_ITEMS = 50;
    private static final int MAX_QUANTITY = 999;

    private final JdbcTemplate jdbc;
    private final ConsumerPriceQuoteService quotes;
    private final String merchantCode;
    // Same switch ConsumerOrderService allocates by: OFF keeps the
    // single-warehouse rule, ON sums actual availability across active
    // warehouses. Keep disabled until multi-warehouse checkout is enabled.
    @Value("${fahuo.consumer.multi-warehouse-checkout-enabled:false}")
    private boolean multiWarehouseCheckoutEnabled;

    public ConsumerCartService(
            JdbcTemplate jdbc,
            ConsumerPriceQuoteService quotes,
            @Value("${fahuo.consumer.merchant-code:fahuo}") String merchantCode
    ) {
        this.jdbc = jdbc;
        this.quotes = quotes;
        this.merchantCode = merchantCode;
    }

    @Transactional(readOnly = true)
    public CartView getCart(ConsumerPrincipal principal) {
        requireActiveCustomer(principal);
        List<Long> ids = jdbc.queryForList("""
                SELECT id FROM consumer_cart
                WHERE merchant_id=? AND customer_id=?
                """, Long.class, principal.merchantId(), principal.customerId());
        if (ids.isEmpty()) return emptyCart();
        return loadCart(ids.get(0), principal);
    }

    /**
     * Adding the same SKU under the same livestream context increments its quantity.
     * A different activity context remains a separate line because it may have a
     * different effective price.
     */
    @Transactional
    public CartView addItemOnce(ConsumerPrincipal principal,long skuId,int quantity,Long activityId,String key){
        if(key==null||!key.matches("[A-Za-z0-9_-]{16,64}"))
            throw BusinessException.badRequest("CART_REQUEST_KEY_INVALID","加购请求编号无效");
        validateQuantity(quantity);requireActiveCustomer(principal);
        long m=principal.merchantId();
        jdbc.update("INSERT IGNORE INTO consumer_cart(merchant_id,customer_id) VALUES(?,?)",m,principal.customerId());
        long cart=lockCart(principal);
        var old=jdbc.query("SELECT sku_id,quantity,livestream_activity_id FROM consumer_cart_add_request WHERE merchant_id=? AND cart_id=? AND request_key=? FOR UPDATE",
            (r,n)->new AddRequest(r.getLong(1),r.getInt(2),r.getObject(3,Long.class)),m,cart,key);
        if(!old.isEmpty()){
            if(!old.get(0).equals(new AddRequest(skuId,quantity,activityId)))
                throw BusinessException.conflict("CART_REQUEST_KEY_CONFLICT","加购请求编号与原操作不一致");
            return loadCart(cart,principal);
        }
        CartView result=addItem(principal,skuId,quantity,activityId);
        jdbc.update("INSERT INTO consumer_cart_add_request(merchant_id,cart_id,request_key,sku_id,quantity,livestream_activity_id) VALUES(?,?,?,?,?,?)",m,cart,key,skuId,quantity,activityId);
        return result;
    }
    private record AddRequest(long skuId,int quantity,Long activityId){}

    @Transactional
    public CartView addItem(
            ConsumerPrincipal principal,
            long skuId,
            int quantity,
            Long livestreamActivityId
    ) {
        validateQuantity(quantity);
        requireActiveCustomer(principal);
        long productId = requireSellableProductId(principal.merchantId(), skuId);
        if (livestreamActivityId != null) {
            validateActiveLivestreamItem(principal.merchantId(), livestreamActivityId, productId, skuId);
        }

        jdbc.update("""
                INSERT IGNORE INTO consumer_cart (merchant_id, customer_id)
                VALUES (?, ?)
                """, principal.merchantId(), principal.customerId());

        long cartId = lockCart(principal);
        List<ExistingItem> existing = jdbc.query("""
                SELECT id, quantity
                FROM consumer_cart_item
                WHERE merchant_id=? AND cart_id=? AND sku_id=?
                  AND livestream_activity_id <=> ?
                LIMIT 1
                FOR UPDATE
                """, (rs, rowNum) -> new ExistingItem(
                rs.getLong("id"), rs.getInt("quantity")),
                principal.merchantId(), cartId, skuId, livestreamActivityId);

        if (!existing.isEmpty()) {
            ExistingItem item = existing.get(0);
            int nextQuantity = item.quantity() + quantity;
            validateQuantity(nextQuantity);
            jdbc.update("""
                    UPDATE consumer_cart_item
                    SET quantity=?, is_selected=1, updated_at=NOW(3)
                    WHERE merchant_id=? AND cart_id=? AND id=?
                    """, nextQuantity, principal.merchantId(), cartId, item.id());
        } else {
            Integer itemCount = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM consumer_cart_item
                    WHERE merchant_id=? AND cart_id=?
                    """, Integer.class, principal.merchantId(), cartId);
            if (itemCount != null && itemCount >= MAX_ITEMS) {
                throw BusinessException.conflict(
                        "CART_ITEM_LIMIT_REACHED", "购物车最多保存50种商品规格，请先删除部分商品");
            }
            jdbc.update("""
                    INSERT INTO consumer_cart_item
                        (merchant_id, cart_id, sku_id, livestream_activity_id, quantity, is_selected)
                    VALUES (?, ?, ?, ?, ?, 1)
                    """, principal.merchantId(), cartId, skuId, livestreamActivityId, quantity);
        }

        touchCart(principal.merchantId(), cartId);
        return loadCart(cartId, principal);
    }

    /**
     * Prepare one exact cart line for checkout in a single transaction. Existing
     * quantities are never silently incremented or overwritten by buy-now.
     * This is not a reservation; checkout still verifies the whole order.
     */
    @Transactional
    public CartView prepareBuyNow(ConsumerPrincipal principal,long skuId,int quantity,Long activityId){
        validateQuantity(quantity);
        requireActiveCustomer(principal);
        long m=principal.merchantId();
        long productId=requireSellableProductId(m,skuId);
        if(activityId!=null)validateActiveLivestreamItem(m,activityId,productId,skuId);
        jdbc.update("INSERT IGNORE INTO consumer_cart(merchant_id,customer_id) VALUES(?,?)",m,principal.customerId());
        long cartId=lockCart(principal);
        List<ExistingItem> existing=jdbc.query("""
            SELECT id,quantity FROM consumer_cart_item WHERE merchant_id=? AND cart_id=? AND sku_id=?
            AND livestream_activity_id <=> ? FOR UPDATE
            """,(r,n)->new ExistingItem(r.getLong(1),r.getInt(2)),m,cartId,skuId,activityId);
        if(!existing.isEmpty()&&existing.get(0).quantity()!=quantity)
            throw BusinessException.conflict("BUY_NOW_CART_QUANTITY_CONFLICT","购物车已有此规格且数量不同，请在购物车确认购买数量");
        Long available=sellableQuantity(m,skuId);
        if(available==null||available<quantity)
            throw BusinessException.conflict("BUY_NOW_STOCK_INSUFFICIENT","当前可售库存不足，请刷新商品");
        if(existing.isEmpty())addItem(principal,skuId,quantity,activityId);
        jdbc.update("""
            UPDATE consumer_cart_item SET is_selected=CASE WHEN sku_id=? AND livestream_activity_id <=> ? THEN 1 ELSE 0 END,
            updated_at=NOW(3) WHERE merchant_id=? AND cart_id=?
            """,skuId,activityId,m,cartId);
        touchCart(m,cartId);
        CartView result=loadCart(cartId,principal);
        if(result.selectedItemCount()!=1||result.selectedQuantity()!=quantity||!result.selectedPriceAvailable())
            throw BusinessException.conflict("BUY_NOW_PRICE_UNAVAILABLE","当前商品无法结算，请重新核实价格及规格");
        return result;
    }

    @Transactional
    public CartView replaceSku(ConsumerPrincipal p,long itemId,long expectedSku,int expectedQuantity,Long expectedActivity,long skuId,boolean removeActivity){
        long cart=lockExistingCart(p),m=p.merchantId();
        var rows=jdbc.query("""
            SELECT ci.sku_id,ci.quantity,ci.livestream_activity_id,s.product_id FROM consumer_cart_item ci
            JOIN product_sku s ON s.merchant_id=ci.merchant_id AND s.id=ci.sku_id
            WHERE ci.merchant_id=? AND ci.cart_id=? AND ci.id=? FOR UPDATE
            """,(r,n)->new ReplaceRow(r.getLong(1),r.getInt(2),r.getObject(3,Long.class),r.getLong(4)),m,cart,itemId);
        if(rows.isEmpty())throw BusinessException.notFound("CART_ITEM_NOT_FOUND","购物车商品不存在");
        var row=rows.get(0);
        if(row.sku()!=expectedSku||row.quantity()!=expectedQuantity||!java.util.Objects.equals(row.activity(),expectedActivity))
            throw BusinessException.conflict("CART_ITEM_CHANGED","购物车商品已变化，请刷新后重试");
        if(requireSellableProductId(m,skuId)!=row.product())
            throw BusinessException.badRequest("CART_REPLACE_PRODUCT","只允许修改同款商品规格");
        Long activity=removeActivity?null:row.activity();
        if(activity!=null)validateActiveLivestreamItem(m,activity,row.product(),skuId);
        if(jdbc.queryForObject("SELECT COUNT(*) FROM consumer_cart_item WHERE merchant_id=? AND cart_id=? AND sku_id=? AND livestream_activity_id <=> ? AND id<>?",Long.class,m,cart,skuId,activity,itemId)>0)
            throw BusinessException.conflict("CART_REPLACE_DUPLICATE","购物车已有目标规格，请分别调整数量，系统不会自动合并");
        Long available=sellableQuantity(m,skuId);
        if(available==null||available<row.quantity())throw BusinessException.conflict("CART_STOCK_INSUFFICIENT","目标规格库存不足，请先减少数量");
        var quote=quotes.quote(List.of(new QuoteItemCommand(skuId,row.quantity(),activity)),p.customerId(),m);
        if(quote.items().size()!=1||!quote.items().get(0).priceAvailable())throw BusinessException.conflict("CART_PRICE_UNAVAILABLE","目标规格暂不可报价");
        jdbc.update("UPDATE consumer_cart_item SET sku_id=?,livestream_activity_id=?,updated_at=NOW(3) WHERE merchant_id=? AND cart_id=? AND id=?",skuId,activity,m,cart,itemId);
        touchCart(m,cart);return loadCart(cart,p);
    }
    private record ReplaceRow(long sku,int quantity,Long activity,long product){}

    @Transactional
    public CartView removeItems(ConsumerPrincipal p,List<Long> ids){
        if(ids==null||ids.isEmpty()||ids.size()>50||ids.stream().anyMatch(x->x==null||x<1)||new java.util.HashSet<>(ids).size()!=ids.size())
            throw BusinessException.badRequest("CART_DELETE_ITEMS_INVALID","请选择有效的购物车商品");
        long cart=lockExistingCart(p),m=p.merchantId();
        String marks=String.join(",",java.util.Collections.nCopies(ids.size(),"?"));
        List<Object> args=new ArrayList<>(List.of(m,cart));args.addAll(ids);
        if(jdbc.update("DELETE FROM consumer_cart_item WHERE merchant_id=? AND cart_id=? AND id IN ("+marks+")",args.toArray())!=ids.size())
            throw BusinessException.conflict("CART_ITEM_CHANGED","购物车商品已变化，请刷新后重试");
        touchCart(m,cart);return loadCart(cart,p);
    }

    @Transactional
    public CartView setQuantity(ConsumerPrincipal principal, long itemId, int quantity) {
        validateQuantity(quantity);
        long cartId = lockExistingCart(principal);
        int changed = jdbc.update("""
                UPDATE consumer_cart_item
                SET quantity=?, updated_at=NOW(3)
                WHERE merchant_id=? AND cart_id=? AND id=?
                """, quantity, principal.merchantId(), cartId, itemId);
        if (changed != 1) {
            throw BusinessException.notFound("CART_ITEM_NOT_FOUND", "购物车商品不存在");
        }
        touchCart(principal.merchantId(), cartId);
        return loadCart(cartId, principal);
    }

    @Transactional
    public CartView setItemSelected(
            ConsumerPrincipal principal, long itemId, boolean selected) {
        long cartId = lockExistingCart(principal);
        int changed = jdbc.update("""
                UPDATE consumer_cart_item
                SET is_selected=?, updated_at=NOW(3)
                WHERE merchant_id=? AND cart_id=? AND id=?
                """, selected ? 1 : 0, principal.merchantId(), cartId, itemId);
        if (changed != 1) {
            throw BusinessException.notFound("CART_ITEM_NOT_FOUND", "购物车商品不存在");
        }
        touchCart(principal.merchantId(), cartId);
        return loadCart(cartId, principal);
    }

    @Transactional
    public CartView setAllSelected(ConsumerPrincipal principal, boolean selected) {
        requireActiveCustomer(principal);
        List<Long> ids = jdbc.queryForList("""
                SELECT id FROM consumer_cart
                WHERE merchant_id=? AND customer_id=?
                FOR UPDATE
                """, Long.class, principal.merchantId(), principal.customerId());
        if (ids.isEmpty()) return emptyCart();
        long cartId = ids.get(0);
        jdbc.update("""
                UPDATE consumer_cart_item
                SET is_selected=?, updated_at=NOW(3)
                WHERE merchant_id=? AND cart_id=?
                """, selected ? 1 : 0, principal.merchantId(), cartId);
        touchCart(principal.merchantId(), cartId);
        return loadCart(cartId, principal);
    }

    @Transactional
    public CartView removeItem(ConsumerPrincipal principal, long itemId) {
        long cartId = lockExistingCart(principal);
        int deleted = jdbc.update("""
                DELETE FROM consumer_cart_item
                WHERE merchant_id=? AND cart_id=? AND id=?
                """, principal.merchantId(), cartId, itemId);
        if (deleted != 1) {
            throw BusinessException.notFound("CART_ITEM_NOT_FOUND", "购物车商品不存在");
        }
        touchCart(principal.merchantId(), cartId);
        return loadCart(cartId, principal);
    }

    @Transactional
    public CartView clear(ConsumerPrincipal principal) {
        requireActiveCustomer(principal);
        List<Long> ids = jdbc.queryForList("""
                SELECT id FROM consumer_cart
                WHERE merchant_id=? AND customer_id=?
                FOR UPDATE
                """, Long.class, principal.merchantId(), principal.customerId());
        if (ids.isEmpty()) return emptyCart();
        long cartId = ids.get(0);
        jdbc.update("""
                DELETE FROM consumer_cart_item
                WHERE merchant_id=? AND cart_id=?
                """, principal.merchantId(), cartId);
        touchCart(principal.merchantId(), cartId);
        return loadCart(cartId, principal);
    }

    /**
     * Sellable quantity of one SKU under the checkout switch: the largest
     * single active warehouse while multi-warehouse checkout is off, the sum
     * of actual availability (on-hand minus reserved, clamped at zero) over
     * active warehouses while it is on. This is a display/pre-check only;
     * order creation re-validates inside its inventory locks.
     */
    private long sellableQuantity(long merchantId, long skuId) {
        String aggregate = multiWarehouseCheckoutEnabled
                ? "SUM(GREATEST(i.on_hand_qty-i.reserved_qty,0))"
                : "MAX(GREATEST(i.on_hand_qty-i.reserved_qty,0))";
        Long available = jdbc.queryForObject("""
                SELECT COALESCE(%s,0) FROM inventory i
                JOIN warehouse w ON w.merchant_id=i.merchant_id AND w.id=i.warehouse_id AND w.status=1
                WHERE i.merchant_id=? AND i.sku_id=?
                """.formatted(aggregate), Long.class, merchantId, skuId);
        return available == null ? 0 : available;
    }

    private void requireActiveCustomer(ConsumerPrincipal principal) {
        if (principal == null) {
            throw BusinessException.unauthorized("CONSUMER_AUTH_REQUIRED", "请先登录后使用购物车");
        }
        if (principal.customerId() < 1 || principal.merchantId() < 1) {
            throw BusinessException.unauthorized("CONSUMER_IDENTITY_INVALID", "消费者身份无效，请重新登录");
        }
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM customer c
                JOIN sys_merchant m ON m.id=c.merchant_id
                WHERE c.merchant_id=? AND c.id=? AND c.status=1
                  AND m.status=1 AND m.merchant_code=?
                """, Integer.class, principal.merchantId(), principal.customerId(), merchantCode);
        if (count == null || count != 1) {
            throw BusinessException.forbidden(
                    "CUSTOMER_ACCOUNT_UNAVAILABLE", "当前客户账户不可用，请联系商家");
        }
    }

    private long requireSellableProductId(long merchantId, long skuId) {
        List<Long> ids = jdbc.queryForList("""
                SELECT p.id
                FROM product_sku s
                JOIN product p ON p.merchant_id=s.merchant_id AND p.id=s.product_id
                JOIN sys_merchant m ON m.id=s.merchant_id AND m.status=1
                WHERE s.merchant_id=? AND s.id=? AND s.deleted=0 AND s.status=1
                  AND p.status=1 AND p.deleted=0 AND p.visibility='PUBLIC' AND m.merchant_code=?
                """, Long.class, merchantId, skuId, merchantCode);
        if (ids.isEmpty()) {
            throw BusinessException.notFound("SKU_NOT_SELLABLE", "商品规格不存在、已停用或商品已下架");
        }
        return ids.get(0);
    }

    private void validateActiveLivestreamItem(
            long merchantId, long activityId, long productId, long skuId) {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM livestream_price_activity a
                JOIN livestream_price_activity_item ai
                  ON ai.merchant_id=a.merchant_id AND ai.activity_id=a.id
                WHERE a.merchant_id=? AND a.id=? AND a.status=1
                  AND a.starts_at<=NOW(3) AND a.ends_at>NOW(3)
                  AND ai.product_id=? AND (ai.sku_id=? OR ai.sku_id IS NULL)
                """, Integer.class, merchantId, activityId, productId, skuId);
        if (count == null || count < 1) {
            throw BusinessException.badRequest(
                    "CART_LIVESTREAM_CONTEXT_INVALID", "直播活动未生效或当前规格不属于该活动");
        }
    }

    private long lockCart(ConsumerPrincipal principal) {
        List<Long> ids = jdbc.queryForList("""
                SELECT id FROM consumer_cart
                WHERE merchant_id=? AND customer_id=?
                LIMIT 1
                FOR UPDATE
                """, Long.class, principal.merchantId(), principal.customerId());
        if (ids.isEmpty()) {
            throw new IllegalStateException("创建购物车后未能读取购物车记录");
        }
        return ids.get(0);
    }

    private long lockExistingCart(ConsumerPrincipal principal) {
        requireActiveCustomer(principal);
        List<Long> ids = jdbc.queryForList("""
                SELECT id FROM consumer_cart
                WHERE merchant_id=? AND customer_id=?
                LIMIT 1
                FOR UPDATE
                """, Long.class, principal.merchantId(), principal.customerId());
        if (ids.isEmpty()) {
            throw BusinessException.notFound("CART_NOT_FOUND", "购物车不存在");
        }
        return ids.get(0);
    }

    private void validateQuantity(int quantity) {
        if (quantity < 1 || quantity > MAX_QUANTITY) {
            throw BusinessException.badRequest(
                    "CART_QUANTITY_INVALID", "购物车商品数量必须为1至999");
        }
    }

    private void touchCart(long merchantId, long cartId) {
        jdbc.update("""
                UPDATE consumer_cart SET updated_at=NOW(3)
                WHERE merchant_id=? AND id=?
                """, merchantId, cartId);
    }

    private CartView loadCart(long cartId, ConsumerPrincipal principal) {
        List<CartItemRow> rows = jdbc.query("""
                SELECT ci.id AS item_id, ci.sku_id, ci.quantity, ci.is_selected,
                       ci.livestream_activity_id,
                       p.id AS product_id, p.product_name, p.style_code, p.status AS product_status,
                       p.deleted AS product_deleted, p.visibility AS product_visibility,
                       s.sku_code, s.color_name, s.size_name, s.status AS sku_status, s.deleted AS sku_deleted,
                       COALESCE(NULLIF(s.image_url, ''), p.cover_image_url) AS image_url
                FROM consumer_cart_item ci
                JOIN product_sku s
                  ON s.merchant_id=ci.merchant_id AND s.id=ci.sku_id
                JOIN product p
                  ON p.merchant_id=s.merchant_id AND p.id=s.product_id
                WHERE ci.merchant_id=? AND ci.cart_id=?
                ORDER BY ci.created_at DESC, ci.id DESC
                """, (rs, rowNum) -> {
            long activityValue = rs.getLong("livestream_activity_id");
            Long activityId = rs.wasNull() ? null : activityValue;
            return new CartItemRow(
                    rs.getLong("item_id"),
                    rs.getLong("product_id"),
                    rs.getLong("sku_id"),
                    rs.getString("product_name"),
                    rs.getString("style_code"),
                    rs.getString("sku_code"),
                    rs.getString("color_name"),
                    rs.getString("size_name"),
                    rs.getString("image_url"),
                    rs.getInt("quantity"),
                    rs.getBoolean("is_selected"),
                    activityId,
                    rs.getInt("sku_status") == 1
                            && rs.getInt("sku_deleted") == 0
                            && rs.getInt("product_status") == 1
                            && rs.getInt("product_deleted") == 0
                            && "PUBLIC".equals(rs.getString("product_visibility")));
        }, principal.merchantId(), cartId);

        List<QuoteItemCommand> commands = rows.stream()
                .filter(CartItemRow::sellable)
                .map(row -> new QuoteItemCommand(row.skuId(), row.quantity(), row.livestreamActivityId()))
                .toList();

        Map<String, QuoteLine> priceByScope = new HashMap<>();
        if (!commands.isEmpty()) {
            QuoteResult result = quotes.quote(
                    commands, principal.customerId(), principal.merchantId());
            for (QuoteLine line : result.items()) {
                priceByScope.put(scopeKey(line.skuId(), line.livestreamActivityId()), line);
            }
        }

        Map<Long,Long> maximum=new HashMap<>();
        Map<Long,Long> total=new HashMap<>();
        Map<Long,Long> threshold=new HashMap<>();
        Map<Long,Map<Long,Long>> byWarehouse=new HashMap<>();
        Map<Long,Long> required=new HashMap<>();
        for(var row:rows)if(row.selected())required.merge(row.skuId(),(long)row.quantity(),Long::sum);
        if(!rows.isEmpty()){
            List<Long> ids=rows.stream().map(CartItemRow::skuId).distinct().toList();
            List<Object> args=new ArrayList<>();args.add(principal.merchantId());args.addAll(ids);
            jdbc.query("""
                SELECT i.warehouse_id,i.sku_id,i.on_hand_qty-i.reserved_qty,i.warning_qty FROM inventory i
                JOIN warehouse w ON w.merchant_id=i.merchant_id AND w.id=i.warehouse_id AND w.status=1
                WHERE i.merchant_id=? AND i.sku_id IN (
                """+String.join(",",java.util.Collections.nCopies(ids.size(),"?"))+")",
                (org.springframework.jdbc.core.RowCallbackHandler)r->{long sku=r.getLong(2),qty=Math.max(0L,r.getLong(3));
                    maximum.merge(sku,qty,Math::max);
                    total.merge(sku,qty,Long::sum);
                    // Manual display threshold (V7-028): smallest set
                    // warning_qty among enabled warehouses; unset rows
                    // leave the default of 20 in StockLevel.of.
                    Long warning=r.getObject(4,Long.class);
                    if(warning!=null)threshold.merge(sku,warning,Math::min);
                    byWarehouse.computeIfAbsent(r.getLong(1),k->new HashMap<>()).put(sku,qty);
                },args.toArray());
        }
        // Same rule order creation allocates by: one warehouse must hold the
        // whole selection while the switch is off; actual availability is
        // summed across active warehouses while it is on.
        boolean selectedStockAvailable=required.isEmpty()||(multiWarehouseCheckoutEnabled
            ? required.entrySet().stream().allMatch(e->total.getOrDefault(e.getKey(),0L)>=e.getValue())
            : byWarehouse.values().stream().anyMatch(w->required.entrySet().stream().allMatch(e->w.getOrDefault(e.getKey(),0L)>=e.getValue())));
        List<CartItemView> items = new ArrayList<>();
        int totalQuantity = 0;
        int selectedItemCount = 0;
        int selectedQuantity = 0;
        BigDecimal selectedAmount = new BigDecimal("0.00");
        boolean selectedPriceAvailable = true;

        for (CartItemRow row : rows) {
            totalQuantity += row.quantity();
            QuoteLine quote = row.sellable()
                    ? priceByScope.get(scopeKey(row.skuId(), row.livestreamActivityId()))
                    : null;
            boolean priceAvailable = quote != null && quote.priceAvailable();
            BigDecimal unitPrice = priceAvailable ? quote.unitPrice() : null;
            BigDecimal lineAmount = priceAvailable ? quote.lineAmount() : null;
            String priceSource = quote == null ? null : quote.priceSource();
            String unavailableReason = row.sellable()
                    ? (quote == null ? "PRICE_QUOTE_UNAVAILABLE" : quote.unavailableReason())
                    : "SKU_OR_PRODUCT_UNAVAILABLE";

            if (row.selected()) {
                selectedItemCount++;
                selectedQuantity += row.quantity();
                if (!priceAvailable) {
                    selectedPriceAvailable = false;
                } else {
                    selectedAmount = selectedAmount.add(lineAmount);
                }
            }

            items.add(new CartItemView(
                    row.itemId(), row.productId(), row.skuId(),
                    row.productName(), row.styleCode(), row.skuCode(),
                    row.colorName(), row.sizeName(), row.imageUrl(),
                    row.quantity(), row.selected(), row.livestreamActivityId(),
                    unitPrice, lineAmount, priceSource, priceAvailable, unavailableReason,
                    row.sellable(),Math.min(999,(multiWarehouseCheckoutEnabled?total:maximum).getOrDefault(row.skuId(),0L)),
                    StockLevel.of((multiWarehouseCheckoutEnabled?total:maximum).getOrDefault(row.skuId(),0L),threshold.get(row.skuId())),
                    (multiWarehouseCheckoutEnabled?total:maximum).getOrDefault(row.skuId(),0L)>=row.quantity(),
                    row.livestreamActivityId()!=null && jdbc.queryForObject("""
                        SELECT COUNT(*) FROM livestream_price_activity a JOIN livestream_price_activity_item ai
                        ON ai.merchant_id=a.merchant_id AND ai.activity_id=a.id
                        WHERE a.merchant_id=? AND a.id=? AND a.status=1 AND a.starts_at<=NOW(3) AND a.ends_at>NOW(3)
                        AND ai.product_id=? AND (ai.sku_id=? OR ai.sku_id IS NULL)
                        """,Long.class,principal.merchantId(),row.livestreamActivityId(),row.productId(),row.skuId())==0));
        }

        LocalDateTime updatedAt = jdbc.query("""
                SELECT updated_at FROM consumer_cart
                WHERE merchant_id=? AND id=?
                """, rs -> rs.next() ? rs.getTimestamp(1).toLocalDateTime() : null,
                principal.merchantId(), cartId);

        return new CartView(
                cartId,
                List.copyOf(items),
                items.size(),
                selectedItemCount,
                totalQuantity,
                selectedQuantity,
                selectedPriceAvailable ? selectedAmount : null,
                selectedPriceAvailable,
                selectedPriceAvailable ? "READY" : "PRICE_UNAVAILABLE",
                updatedAt, selectedStockAvailable);
    }

    private String scopeKey(long skuId, Long activityId) {
        return skuId + ":" + (activityId == null ? "0" : activityId);
    }

    private CartView emptyCart() {
        return new CartView(
                null, List.of(), 0, 0, 0, 0,
                new BigDecimal("0.00"), true, "READY", null,true);
    }

    private record ExistingItem(long id, int quantity) {}

    private record CartItemRow(
            long itemId,
            long productId,
            long skuId,
            String productName,
            String styleCode,
            String skuCode,
            String colorName,
            String sizeName,
            String imageUrl,
            int quantity,
            boolean selected,
            Long livestreamActivityId,
            boolean sellable
    ) {}

    public record CartView(
            @JsonIgnore Long cartId,
            List<CartItemView> items,
            int itemCount,
            int selectedItemCount,
            int totalQuantity,
            int selectedQuantity,
            BigDecimal selectedAmount,
            boolean selectedPriceAvailable,
            String pricingStatus,
            LocalDateTime updatedAt,
            boolean selectedStockAvailable
    ) {
        public CartView {
            items = List.copyOf(items);
        }
    }

    public record CartItemView(
            long itemId,
            long productId,
            long skuId,
            String productName,
            String styleCode,
            String skuCode,
            String colorName,
            String sizeName,
            String imageUrl,
            int quantity,
            boolean selected,
            Long livestreamActivityId,
            BigDecimal unitPrice,
            BigDecimal lineAmount,
            String priceSource,
            boolean priceAvailable,
            String unavailableReason,
            boolean sellable,
            // Exact sellable quantity stays internal (V7-028): the cart
            // shows stockLevel and validates quantity via stockAvailable
            // (this line's own quantity) plus selectedStockAvailable
            // (the whole selection in one warehouse / summed).
            @JsonIgnore long availableQuantity,
            StockLevel stockLevel,
            boolean stockAvailable,
            boolean activityUnavailable
    ) {}
}
