package com.jiejie.fahuo.app.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.product.StockLevel;
import com.jiejie.fahuo.system.service.OperationLogService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * V50 share-card ordering.
 *
 * A share link binds one product (often SHARE_ONLY / unpriced) to a
 * 12-character code. Consumers select an available variant, enter an
 * amount, remark and address. Reference prices and counts stay private.
 *
 * V52 pay-first: submission lands in PENDING_PAYMENT (15-minute window);
 * the consumer pays the entered amount first (SharePaymentService), and
 * only a verified payment moves the order to PENDING_REVIEW. Review then
 * fixes SKU + amount + freight against the amount already paid: equal
 * converts to a PAID sales order, lower converts and refunds the
 * difference, higher parks in PRICE_CONFIRMING until the consumer
 * confirms and pays the difference, reject refunds everything paid.
 * Conversion reuses ConsumerOrderService.createShareOrder in its prepaid
 * form, so the sales order is born PAID and never payable again.
 * APPROVED remains only for legacy rows converted before V52.
 *
 * Every transition writes share_order_log; staff actions also write
 * sys_operation_log. Amount changes always log before/after values.
 */
@Service
public class ShareOrderService {
    private static final Logger log = LoggerFactory.getLogger(ShareOrderService.class);
    // Unambiguous alphabet (no 0/O/1/l/I) for codes read aloud / typed.
    private static final char[] CODE_ALPHABET =
            "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789".toCharArray();
    private static final int CODE_LENGTH = 12;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ConsumerOrderService orders;
    private final OperationLogService logs;
    private final WechatSubscribeMessageService subscribeNotify;
    private final ObjectMapper json = new ObjectMapper();

    public ShareOrderService(JdbcTemplate jdbc, PlatformTransactionManager manager,
                             ConsumerOrderService orders, OperationLogService logs,
                             WechatSubscribeMessageService subscribeNotify) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(manager);
        this.orders = orders;
        this.logs = logs;
        this.subscribeNotify = subscribeNotify;
    }

    // ------------------------------------------------------------------
    // Share links (admin)
    // ------------------------------------------------------------------

    public LinkView createLink(long merchantId, long actorId, LinkCommand command) {
        if (command == null || command.productId() == null || command.productId() <= 0
                || length(command.title()) > 128 || length(command.imageUrl()) > 512)
            throw BusinessException.badRequest("SHARE_LINK_INVALID", "分享链接参数无效");
        return tx.execute(s -> {
            var product = jdbc.query("""
                    SELECT product_name, cover_image_url, visibility FROM product
                    WHERE merchant_id=? AND id=? AND deleted=0 FOR UPDATE
                    """, r -> r.next() ? new String[]{r.getString(1), r.getString(2), r.getString(3)}
                            : null, merchantId, command.productId());
            if (product == null)
                throw BusinessException.notFound("PRODUCT_NOT_FOUND", "商品不存在");
            if (Boolean.TRUE.equals(command.markShareOnly())
                    && !"SHARE_ONLY".equals(product[2])) {
                jdbc.update("UPDATE product SET visibility='SHARE_ONLY' WHERE merchant_id=? AND id=?",
                        merchantId, command.productId());
                logs.record(merchantId, actorId, "SHARE", "PRODUCT_VISIBILITY", "PRODUCT",
                        command.productId(), "商品设为仅分享卡片可见", null, null);
            }
            String code = null;
            for (int attempt = 0; attempt < 10 && code == null; attempt++) {
                String candidate = randomCode();
                Integer exists = jdbc.queryForObject(
                        "SELECT COUNT(*) FROM share_link WHERE share_code=?",
                        Integer.class, candidate);
                if (exists == null || exists == 0) code = candidate;
            }
            if (code == null) throw new IllegalStateException("分享短码生成失败");
            jdbc.update("""
                    INSERT INTO share_link
                        (merchant_id, product_id, share_code, title, image_url, status,
                         expire_at, created_by)
                    VALUES (?,?,?,?,?,'ENABLED',?,?)
                    """, merchantId, command.productId(), code,
                    blankToNull(command.title()) == null ? product[0] : command.title().trim(),
                    blankToNull(command.imageUrl()) == null ? product[1] : command.imageUrl().trim(),
                    command.expireAt(), actorId);
            Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            ShareOrderHooks.log(jdbc, merchantId, null, id, null, "STAFF", actorId,
                    "LINK_CREATED", "生成分享卡片 code=" + code + " 商品ID=" + command.productId());
            logs.record(merchantId, actorId, "SHARE", "LINK_CREATED", "SHARE_LINK", id,
                    "生成分享卡片 " + code, null, null);
            return linkView(merchantId, id);
        });
    }

    public Page<LinkView> listLinks(long merchantId, Long productId, String status,
                                    int page, int size) {
        paging(page, size);
        StringBuilder where = new StringBuilder(" WHERE l.merchant_id=?");
        List<Object> args = new ArrayList<>();
        args.add(merchantId);
        if (productId != null) { where.append(" AND l.product_id=?"); args.add(productId); }
        if (status != null && !status.isBlank()) {
            if (!List.of("ENABLED", "DISABLED").contains(status))
                throw BusinessException.badRequest("SHARE_LINK_STATUS_INVALID", "链接状态无效");
            where.append(" AND l.status=?"); args.add(status);
        }
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM share_link l" + where,
                Long.class, args.toArray());
        args.add(size); args.add((long) (page - 1) * size);
        List<LinkView> items = jdbc.query(LINK_SELECT + where
                + " ORDER BY l.id DESC LIMIT ? OFFSET ?", (r, n) -> mapLink(r), args.toArray());
        return new Page<>(items, total == null ? 0 : total);
    }

    public LinkView updateLink(long merchantId, long actorId, long linkId, LinkCommand command) {
        if (command == null || length(command.title()) > 128 || length(command.imageUrl()) > 512
                || (command.status() != null
                    && !List.of("ENABLED", "DISABLED").contains(command.status())))
            throw BusinessException.badRequest("SHARE_LINK_INVALID", "分享链接参数无效");
        return tx.execute(s -> {
            LinkView before = linkViewForUpdate(merchantId, linkId);
            jdbc.update("""
                    UPDATE share_link
                    SET title=COALESCE(?,title), image_url=COALESCE(?,image_url),
                        status=COALESCE(?,status), expire_at=?, updated_at=NOW(3)
                    WHERE merchant_id=? AND id=?
                    """, blankToNull(command.title()), blankToNull(command.imageUrl()),
                    command.status(), command.expireAt(), merchantId, linkId);
            ShareOrderHooks.log(jdbc, merchantId, null, linkId, null, "STAFF", actorId,
                    "LINK_UPDATED", "分享链接 " + before.shareCode() + " 状态 "
                            + before.status() + "->" + (command.status() == null
                                    ? before.status() : command.status()));
            logs.record(merchantId, actorId, "SHARE", "LINK_UPDATED", "SHARE_LINK", linkId,
                    "更新分享链接 " + before.shareCode(), null, null);
            return linkView(merchantId, linkId);
        });
    }

    /** Toggles product visibility without going through product editing. */
    public void setProductVisibility(long merchantId, long actorId, long productId,
                                     String visibility) {
        if (productId <= 0 || !List.of("PUBLIC", "SHARE_ONLY").contains(visibility))
            throw BusinessException.badRequest("PRODUCT_VISIBILITY_INVALID", "商品可见性无效");
        tx.executeWithoutResult(s -> {
            String before = jdbc.query("""
                    SELECT visibility FROM product
                    WHERE merchant_id=? AND id=? AND deleted=0 FOR UPDATE
                    """, r -> r.next() ? r.getString(1) : null, merchantId, productId);
            if (before == null)
                throw BusinessException.notFound("PRODUCT_NOT_FOUND", "商品不存在");
            jdbc.update("UPDATE product SET visibility=? WHERE merchant_id=? AND id=?",
                    visibility, merchantId, productId);
            ShareOrderHooks.log(jdbc, merchantId, null, null, null, "STAFF", actorId,
                    "PRODUCT_VISIBILITY", "商品ID=" + productId + " 可见性 "
                            + before + "->" + visibility);
            logs.record(merchantId, actorId, "SHARE", "PRODUCT_VISIBILITY", "PRODUCT",
                    productId, "商品可见性 " + before + "->" + visibility, null, null);
        });
    }

    // ------------------------------------------------------------------
    // Consumer landing + submission
    // ------------------------------------------------------------------

    public LandingView landing(ConsumerPrincipal principal, String code) {
        requireConsumer(principal);
        var row = jdbc.query("""
                SELECT l.status, l.expire_at, l.title, l.image_url,
                       p.product_name, p.cover_image_url, p.id
                FROM share_link l
                JOIN product p ON p.merchant_id=l.merchant_id AND p.id=l.product_id
                WHERE l.merchant_id=? AND l.share_code=? AND p.deleted=0
                """, r -> r.next() ? new Object[]{r.getString(1),
                        r.getObject(2, LocalDateTime.class), r.getString(3), r.getString(4),
                        r.getString(5), r.getString(6), r.getLong(7)} : null,
                principal.merchantId(), code == null ? "" : code.trim());
        if (row == null)
            throw BusinessException.notFound("SHARE_LINK_NOT_FOUND", "链接已失效，请联系客服");
        boolean enabled = "ENABLED".equals(row[0])
                && (row[1] == null || ((LocalDateTime) row[1]).isAfter(LocalDateTime.now()));
        if (!enabled)
            return new LandingView(code, "DISABLED", null, null, List.of(), null);
        long merchantId = principal.merchantId();
        var options = productOptions(merchantId, (Long) row[6]).stream()
                .map(v -> new Variant(v.skuId(), v.colorName(), v.sizeName(),
                        v.availableQuantity() > 0,
                        StockLevel.of(v.availableQuantity(), v.stockThreshold())))
                .toList();
        return new LandingView(code, "ENABLED",
                row[2] != null ? (String) row[2] : (String) row[4],
                row[3] != null ? (String) row[3] : (String) row[5], options, null);
    }

    /**
     * Submits a share order into PENDING_PAYMENT. Idempotent on
     * idempotencyKey. Each new key may create another order on the same link.
     * Address: an existing addressId, or inline fields saved to the address
     * book with source WECHAT_IMPORT (chooseAddress) / MANUAL (typed).
     */
    public SubmitResult submit(ConsumerPrincipal principal, SubmitCommand command) {
        requireConsumer(principal);
        if (command == null || command.shareCode() == null || command.shareCode().isBlank()
                || command.idempotencyKey() == null
                || !command.idempotencyKey().matches("[A-Za-z0-9._:-]{8,64}")
                || length(command.remark()) > 500
                || command.skuId() == null || command.skuId() <= 0)
            throw BusinessException.badRequest("SHARE_ORDER_INVALID", "分享单提交参数无效");
        if (command.units() < 1 || command.units() > 999)
            throw BusinessException.badRequest("SHARE_QUANTITY_INVALID", "数量须为1至999件");
        BigDecimal amount = validateAmount(command.amount());
        long merchantId = principal.merchantId();
        long customerId = principal.customerId();
        // Concurrent submissions for the last unit contend on the same
        // inventory row and address/order index gap locks; InnoDB may pick
        // a deadlock victim even though the stock update itself is atomic.
        // The idempotency key makes a whole-transaction
        // retry safe, so retry instead of surfacing a 500 to the consumer.
        for (int attempt = 1; ; attempt++) {
            try {
                return submitOnce(principal, command, amount, merchantId, customerId);
            } catch (org.springframework.dao.CannotAcquireLockException e) {
                if (attempt >= 3) throw e;
                log.warn("share submit deadlock, retrying attempt={} customer={}",
                        attempt, customerId);
                try {
                    Thread.sleep(30L * attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    private SubmitResult submitOnce(ConsumerPrincipal principal, SubmitCommand command,
                                    BigDecimal amount, long merchantId, long customerId) {
        return tx.execute(s -> {
            // Serialize only this customer's submissions before the first consistent read.
            jdbc.queryForList("SELECT id FROM customer WHERE merchant_id=? AND id=? FOR UPDATE",
                    Long.class, merchantId, customerId);
            requireActiveCustomer(merchantId, customerId);
            // Idempotent replay first: the key is scoped to (merchant,
            // customer) only, so the same key replayed against another
            // link or with different parameters is a conflict, never a
            // silent second order or the wrong original. Only an exact
            // replay (link, SKU, amount, remark, address) returns the
            // original as duplicate.
            var replay = jdbc.query("""
                    SELECT so.id, l.share_code, so.sku_id, so.amount_input, so.remark,
                           so.address_id, CAST(so.address_snapshot AS CHAR), so.quantity
                    FROM share_order so
                    JOIN share_link l ON l.merchant_id=so.merchant_id AND l.id=so.share_link_id
                    WHERE so.merchant_id=? AND so.customer_id=? AND so.idempotency_key=?
                    """, r -> r.next() ? new Object[]{r.getLong(1), r.getString(2),
                            r.getObject(3, Long.class), r.getBigDecimal(4), r.getString(5),
                            r.getObject(6, Long.class), r.getString(7), r.getInt(8)} : null,
                    merchantId, customerId, command.idempotencyKey());
            if (replay != null) {
                if (!sameReplayRequest(replay, command, amount))
                    throw BusinessException.conflict("SHARE_ORDER_REQUEST_CONFLICT",
                            "提交参数已变化，请刷新后重新提交");
                return new SubmitResult(consumerView(merchantId, (Long) replay[0]), true);
            }

            var link = jdbc.query("""
                    SELECT l.id, l.product_id, l.status, l.expire_at
                    FROM share_link l
                    JOIN product p ON p.merchant_id=l.merchant_id AND p.id=l.product_id
                    WHERE l.merchant_id=? AND l.share_code=? AND p.deleted=0
                    FOR SHARE
                    """, r -> r.next() ? new Object[]{r.getLong(1), r.getLong(2), r.getString(3),
                            r.getObject(4, LocalDateTime.class)} : null,
                    merchantId, command.shareCode().trim());
            if (link == null || !"ENABLED".equals(link[2])
                    || (link[3] != null && !((LocalDateTime) link[3]).isAfter(LocalDateTime.now())))
                throw BusinessException.notFound("SHARE_LINK_NOT_FOUND", "链接已失效，请联系客服");
            long linkId = (Long) link[0];
            long productId = (Long) link[1];

            SkuOption selected = requireOption(merchantId, productId, command.skuId());
            String color = selected.colorName() == null ? "无" : selected.colorName();
            String size = selected.sizeName() == null ? "均码" : selected.sizeName();
            // Temporary number: allocated at login; reallocated here when a
            // previous one was voided. WeChat-import and manual addresses
            // follow the same pay-to-formalise rule (Q8).
            String customerNo = ShareOrderHooks.ensureLiveCustomerCode(
                    jdbc, merchantId, customerId);

            AddressSnapshot address = resolveAddress(merchantId, customerId, command);
            String snapshotJson;
            try {
                snapshotJson = json.writeValueAsString(address.toMap());
            } catch (Exception e) {
                throw new IllegalStateException("地址快照序列化失败", e);
            }
            jdbc.update("""
                    INSERT INTO share_order
                        (merchant_id, share_link_id, customer_id, product_id, sku_id, quantity,
                         requested_color, requested_size,
                         amount_input, remark, address_id, address_source,
                         address_snapshot, status, idempotency_key, payment_deadline_at)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,'PENDING_PAYMENT',?,
                            DATE_ADD(NOW(3), INTERVAL 15 MINUTE))
                    """, merchantId, linkId, customerId, productId, selected.skuId(),
                    command.units(), color, size, amount,
                    blankToNull(command.remark()), address.addressId(), address.source(),
                    snapshotJson, command.idempotencyKey());
            Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            // V54: reserve the selected SKU in the same transaction. Stock
            // shortage rolls the whole submission back - no share order is
            // left behind and no other consumer's unit is promised twice.
            ShareStockReservation.ensureReserved(jdbc, merchantId, id, productId,
                    selected.skuId(), command.units(), "CUSTOMER", customerId);
            ShareOrderHooks.log(jdbc, merchantId, id, linkId, customerId, "CUSTOMER",
                    customerId, "SUBMITTED", "提交分享单待付款 金额" + amount
                            + " 颜色" + color
                            + " 尺码" + size
                            + (blankToNull(command.remark()) == null ? "" : " 备注" + command.remark().trim())
                            + " 地址来源" + address.source() + " 客户编号" + customerNo);
            log.info("share order {} submitted merchant {} customer {} amount {}",
                    id, merchantId, customerId, amount);
            return new SubmitResult(consumerView(merchantId, id), false);
        });
    }

    /** Exact-replay check for P2-5; see submitOnce. */
    private boolean sameReplayRequest(Object[] original, SubmitCommand command,
                                      BigDecimal amount) {
        if (!command.shareCode().trim().equals(original[1])) return false;
        if (command.units() != (int) original[7]) return false;
        if (!command.skuId().equals(original[2])) return false;
        if (amount.compareTo((BigDecimal) original[3]) != 0) return false;
        String remark = blankToNull(command.remark());
        if (remark == null ? original[4] != null : !remark.equals(original[4])) return false;
        // Address: an existing-address replay must name the same address
        // row; an inline replay must match the stored snapshot field by
        // field (the snapshot, not the address book, is what was ordered).
        if (command.addressId() != null) {
            if (!command.addressId().equals(original[5])) return false;
            if (!command.hasAddressSnapshot()) return true; // legacy ID-only request
        }
        JsonNode snapshot;
        try {
            snapshot = json.readTree((String) original[6]);
        } catch (Exception e) {
            throw new IllegalStateException("分享单地址快照损坏", e);
        }
        return sameText(command.recipientName(), text(snapshot, "recipientName"))
                && sameText(command.phone(), text(snapshot, "phone"))
                && sameText(command.province(), text(snapshot, "province"))
                && sameText(command.city(), text(snapshot, "city"))
                && sameText(command.district(), text(snapshot, "district"))
                && sameText(command.detailAddress(), text(snapshot, "detailAddress"))
                && sameText(command.postalCode(), text(snapshot, "postalCode"));
    }

    private static boolean sameText(String requested, String stored) {
        String a = blankToNull(requested);
        String b = blankToNull(stored);
        return a == null ? b == null : a.equals(b);
    }

    public List<ConsumerShareOrderView> mine(ConsumerPrincipal principal) {
        return mine(principal, null, 50);
    }

    /**
     * Own share orders, newest first. No cursor keeps the legacy
     * latest-50 response for old clients; beforeId/size page through the
     * whole history so entries past 50 stay reachable (F11). Merchant
     * and customer isolation are in the WHERE clause; the formal-order
     * join in CONSUMER_SELECT is scoped the same way.
     */
    public List<ConsumerShareOrderView> mine(ConsumerPrincipal principal,
                                             Long beforeId, int size) {
        requireConsumer(principal);
        if (size < 1 || size > 50 || (beforeId != null && beforeId < 1))
            throw BusinessException.badRequest("SHARE_ORDER_LIST_INVALID", "分享单查询参数无效");
        return jdbc.query(CONSUMER_SELECT + """
                 WHERE so.merchant_id=? AND so.customer_id=?
                """ + (beforeId == null ? "" : " AND so.id<?") + """
                 ORDER BY so.id DESC LIMIT ?
                """, (r, n) -> mapConsumer(r),
                beforeId == null
                        ? new Object[]{principal.merchantId(), principal.customerId(), size}
                        : new Object[]{principal.merchantId(), principal.customerId(), beforeId, size});
    }

    /**
     * One of the consumer's own share orders by id (P2-3). mine() is
     * capped at the latest 50, so the detail page must not look the
     * order up in that list. Missing and someone else's orders are the
     * same 404, so ids cannot be probed.
     */
    public ConsumerShareOrderView detailForConsumer(ConsumerPrincipal principal,
                                                    long shareOrderId) {
        requireConsumer(principal);
        var rows = jdbc.query(CONSUMER_SELECT
                        + " WHERE so.merchant_id=? AND so.customer_id=? AND so.id=?",
                (r, n) -> mapConsumer(r),
                principal.merchantId(), principal.customerId(), shareOrderId);
        if (rows.isEmpty())
            throw BusinessException.notFound("SHARE_ORDER_NOT_FOUND", "分享单不存在");
        return rows.get(0);
    }

    /**
     * Consumer confirms a raised reviewed total. V52: confirmation opens a
     * 15-minute window to pay the difference (total - already paid); the
     * conversion happens when that payment settles. Legacy unpaid rows
     * (pre-V52) keep the old convert-to-unpaid-sales-order behaviour.
     */
    public ConsumerShareOrderView confirmPrice(ConsumerPrincipal principal, long shareOrderId) {
        requireConsumer(principal);
        long merchantId = principal.merchantId();
        return tx.execute(s -> {
            ShareRow row = lockShareOrder(merchantId, shareOrderId);
            requireOwned(row, principal);
            if (!"PRICE_CONFIRMING".equals(row.status()))
                throw BusinessException.conflict("SHARE_ORDER_STATE", "当前状态无需确认改价");
            if (row.priceConfirmedAt() != null) return consumerView(merchantId, shareOrderId);
            // The reservation taken at submission is held through price
            // confirmation; historical orders reserve here instead. Do not
            // re-check sellable quantity - our own hold makes it zero when
            // the last unit is ours.
            if (row.skuId() != null)
                ShareStockReservation.ensureReserved(jdbc, merchantId, shareOrderId,
                        row.productId(), row.skuId(), row.quantity(),
                        "CUSTOMER", principal.customerId());
            ShareOrderHooks.log(jdbc, merchantId, shareOrderId, row.shareLinkId(),
                    row.customerId(), "CUSTOMER", principal.customerId(), "PRICE_CONFIRMED",
                    "消费者确认改价后金额" + row.amountApproved() + " 运费" + row.freight()
                            + (row.paidAmount() == null ? "（存量未预付单，转正式订单付款）"
                                    : " 已付" + row.paidAmount() + " 待补差"
                                            + row.amountApproved().add(row.freight())
                                                    .subtract(row.paidAmount())));
            if (row.paidAmount() == null) {
                convert(merchantId, row, "CUSTOMER", principal.customerId());
            } else {
                jdbc.update("""
                        UPDATE share_order
                        SET price_confirmed_at=NOW(3),
                            payment_deadline_at=DATE_ADD(NOW(3), INTERVAL 15 MINUTE),
                            updated_at=NOW(3)
                        WHERE merchant_id=? AND id=?
                        """, merchantId, shareOrderId);
            }
            return consumerView(merchantId, shareOrderId);
        });
    }

    /**
     * Consumer cancels before paying (PENDING_PAYMENT; the controller first
     * verifies/closes remote payment attempts) or rejects a raised price
     * (PRICE_CONFIRMING; everything already paid is queued for refund).
     * A paid order already in PENDING_REVIEW cannot be withdrawn here;
     * the merchant reject path refunds it.
     */
    public ConsumerShareOrderView cancel(ConsumerPrincipal principal, long shareOrderId) {
        requireConsumer(principal);
        long merchantId = principal.merchantId();
        return tx.execute(s -> {
            ShareRow row = lockShareOrder(merchantId, shareOrderId);
            requireOwned(row, principal);
            if (!List.of("PENDING_PAYMENT", "PRICE_CONFIRMING").contains(row.status()))
                throw BusinessException.conflict("SHARE_ORDER_STATE",
                        "PENDING_REVIEW".equals(row.status())
                                ? "已付款待审核，不能直接取消，请联系商家处理"
                                : "当前状态不可取消");
            // Recheck after acquiring the order lock: payment may have started during remote verification.
            if (ShareOrderHooks.hasOpenAttempt(jdbc, merchantId, shareOrderId)
                    || (row.paidAmount() != null && row.amountApproved() != null
                        && row.paidAmount().compareTo(row.amountApproved().add(row.freight())) >= 0))
                throw BusinessException.conflict("SHARE_PAYMENT_BUSY", "支付结果核实中，请稍后刷新订单");
            jdbc.update("""
                    UPDATE share_order SET status='CANCELLED', updated_at=NOW(3)
                    WHERE merchant_id=? AND id=?
                    """, merchantId, shareOrderId);
            ShareOrderHooks.log(jdbc, merchantId, shareOrderId, row.shareLinkId(),
                    row.customerId(), "CUSTOMER", principal.customerId(), "CANCELLED",
                    "PRICE_CONFIRMING".equals(row.status())
                            ? "消费者拒绝改价，分享单取消，已付金额退回"
                            : "消费者取消待付款分享单");
            ShareStockReservation.release(jdbc, merchantId, shareOrderId,
                    "PRICE_CONFIRMING".equals(row.status())
                            ? "消费者拒绝改价释放预占" : "消费者取消分享单释放预占",
                    "CUSTOMER", principal.customerId());
            if (row.paidAmount() != null)
                ShareOrderHooks.queueRefund(jdbc, merchantId, shareOrderId, row.customerId(),
                        row.paidAmount(), "消费者拒绝改价全额退款", "PRICE_REJECTED");
            ShareOrderHooks.voidCustomerCodeIfOrphaned(jdbc, merchantId, row.customerId());
            return consumerView(merchantId, shareOrderId);
        });
    }

    // ------------------------------------------------------------------
    // Admin review
    // ------------------------------------------------------------------

    public Page<AdminShareOrderView> listForReview(long merchantId, String status,
                                                   int page, int size) {
        paging(page, size);
        StringBuilder where = new StringBuilder(" WHERE so.merchant_id=?");
        List<Object> args = new ArrayList<>();
        args.add(merchantId);
        if (status != null && !status.isBlank()) {
            if (!STATUSES.contains(status))
                throw BusinessException.badRequest("SHARE_ORDER_STATUS_INVALID", "分享单状态无效");
            where.append(" AND so.status=?"); args.add(status);
            // V52: the review queue only ever shows paid orders.
            if ("PENDING_REVIEW".equals(status))
                where.append(" AND so.paid_amount IS NOT NULL AND so.paid_amount>0");
        }
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM share_order so" + where,
                Long.class, args.toArray());
        args.add(size); args.add((long) (page - 1) * size);
        List<AdminShareOrderView> items = jdbc.query(ADMIN_SELECT + where
                + " ORDER BY so.id DESC LIMIT ? OFFSET ?",
                (r, n) -> mapAdmin(r), args.toArray());
        return new Page<>(items, total == null ? 0 : total);
    }

    public AdminShareOrderView detail(long merchantId, long shareOrderId) {
        var rows = jdbc.query(ADMIN_SELECT + " WHERE so.merchant_id=? AND so.id=?",
                (r, n) -> mapAdmin(r), merchantId, shareOrderId);
        if (rows.isEmpty())
            throw BusinessException.notFound("SHARE_ORDER_NOT_FOUND", "分享单不存在");
        return rows.get(0);
    }

    /** SKUs the reviewer can pick for this share order's product. */
    public List<SkuOption> skuOptions(long merchantId, long shareOrderId) {
        Long productId = jdbc.query(
                "SELECT product_id FROM share_order WHERE merchant_id=? AND id=?",
                r -> r.next() ? r.getLong(1) : null, merchantId, shareOrderId);
        if (productId == null)
            throw BusinessException.notFound("SHARE_ORDER_NOT_FOUND", "分享单不存在");
        // V54: this order's own hold is already out of the sellable pool;
        // add it back so the review page does not report the last unit -
        // the one reserved for this very order - as out of stock.
        Map<Long, Long> held = new LinkedHashMap<>();
        jdbc.query("""
                SELECT sku_id, SUM(quantity) FROM share_order_reservation
                WHERE merchant_id=? AND share_order_id=? AND status='RESERVED'
                GROUP BY sku_id
                """, (r, n) -> held.put(r.getLong(1), r.getLong(2)),
                merchantId, shareOrderId);
        return productOptions(merchantId, productId).stream()
                .map(v -> new SkuOption(v.skuId(), v.skuCode(), v.colorName(),
                        v.sizeName(),
                        v.availableQuantity() + held.getOrDefault(v.skuId(), 0L),
                        v.referencePrice(), v.stockThreshold()))
                .toList();
    }

    void checkPaymentStock(long merchantId, long id) {
        ShareRow row = lockShareOrder(merchantId, id);
        // Historical orders created before SKU selection have no bound
        // variant. Orders with a SKU must hold their reservation before
        // money is taken; checking sellable quantity instead would block
        // payment for the last unit, which our own hold already removed
        // from the sellable pool.
        if (row.skuId() != null)
            ShareStockReservation.ensureReserved(jdbc, merchantId, id,
                    row.productId(), row.skuId(), row.quantity(),
                    "CUSTOMER", row.customerId());
    }

    private SkuOption requireOption(long merchantId, long productId, long skuId) {
        var selected = productOptions(merchantId, productId).stream()
                .filter(v -> v.skuId() == skuId).findFirst()
                .orElseThrow(() -> BusinessException.conflict("SHARE_ORDER_SKU_UNAVAILABLE", "规格已失效，请重新选择"));
        if (selected.availableQuantity() < 1)
            throw BusinessException.conflict("ORDER_STOCK_NOT_ENOUGH", "该规格暂时缺货");
        return selected;
    }

    private List<SkuOption> productOptions(long merchantId, long productId) {
        return jdbc.query("""
                SELECT s.id, s.sku_code, s.color_name, s.size_name,
                       COALESCE((SELECT MAX(i.on_hand_qty-i.reserved_qty)
                         FROM inventory i
                         JOIN warehouse w ON w.merchant_id=i.merchant_id
                           AND w.id=i.warehouse_id AND w.status=1
                         WHERE i.merchant_id=s.merchant_id AND i.sku_id=s.id),0),
                       COALESCE(s.base_price,p.base_price),
                       (SELECT MIN(i.warning_qty)
                         FROM inventory i
                         JOIN warehouse w ON w.merchant_id=i.merchant_id
                           AND w.id=i.warehouse_id AND w.status=1
                         WHERE i.merchant_id=s.merchant_id AND i.sku_id=s.id)
                FROM product_sku s
                JOIN product p ON p.merchant_id=s.merchant_id AND p.id=s.product_id AND p.deleted=0
                WHERE s.merchant_id=? AND s.product_id=? AND s.deleted=0 AND s.status=1
                ORDER BY s.sort_order ASC, s.id ASC
                """, (r, n) -> new SkuOption(r.getLong(1), r.getString(2), r.getString(3),
                        r.getString(4), r.getLong(5), r.getBigDecimal(6),
                        r.getObject(7, Long.class)), merchantId, productId);
    }

    /**
     * Review decision, paid orders only (V52). Approve requires a SKU
     * (Q11: no SKU mapping, no conversion), the reviewed amount and
     * freight, compared against the amount already paid: higher parks in
     * PRICE_CONFIRMING for confirmation + difference payment, equal
     * converts to a PAID sales order, lower converts and refunds the
     * difference. Reject refunds everything paid. Stock shortage rolls
     * back to PENDING_REVIEW with a logged todo.
     */
    public AdminShareOrderView review(long merchantId, long actorId, long shareOrderId,
                                      ReviewCommand command) {
        if (command == null || command.action() == null)
            throw BusinessException.badRequest("SHARE_ORDER_REVIEW_INVALID", "审核动作不能为空");
        // Set inside the transaction; subscribe push fires once after commit.
        var notice = new java.util.concurrent.atomic.AtomicReference<Object[]>();
        try {
            AdminShareOrderView result = tx.execute(s -> {
                ShareRow row = lockShareOrder(merchantId, shareOrderId);
                if (!"PENDING_REVIEW".equals(row.status()))
                    throw BusinessException.conflict("SHARE_ORDER_STATE",
                            "仅已付款待审核分享单可审核，当前状态" + row.status());
                if (row.paidAmount() == null || row.paidAmount().signum() <= 0)
                    throw BusinessException.conflict("SHARE_ORDER_UNPAID",
                            "分享单尚未付款，不能进入审核");
                switch (command.action()) {
                    case "REJECT" -> {
                        if (command.reviewRemark() == null || command.reviewRemark().isBlank()
                                || command.reviewRemark().length() > 500)
                            throw BusinessException.badRequest("SHARE_ORDER_REJECT_REASON",
                                    "驳回必须填写原因");
                        jdbc.update("""
                                UPDATE share_order
                                SET status='REJECTED', review_remark=?, reviewer_id=?,
                                    reviewed_at=NOW(3), updated_at=NOW(3)
                                WHERE merchant_id=? AND id=?
                                """, command.reviewRemark().trim(), actorId,
                                merchantId, shareOrderId);
                        ShareOrderHooks.log(jdbc, merchantId, shareOrderId, row.shareLinkId(),
                                row.customerId(), "STAFF", actorId, "REJECTED",
                                "审核驳回 原因：" + command.reviewRemark().trim());
                        logs.record(merchantId, actorId, "SHARE", "REJECTED", "SHARE_ORDER",
                                shareOrderId, "驳回分享单，已付" + row.paidAmount() + "退回",
                                null, null);
                        ShareStockReservation.release(jdbc, merchantId, shareOrderId,
                                "审核驳回释放预占", "STAFF", actorId);
                        ShareOrderHooks.queueRefund(jdbc, merchantId, shareOrderId,
                                row.customerId(), row.paidAmount(), "审核驳回全额退款", "REJECT");
                        ShareOrderHooks.voidCustomerCodeIfOrphaned(
                                jdbc, merchantId, row.customerId());
                        notice.set(new Object[]{"REJECTED", row.customerId(), "审核未通过",
                                command.reviewRemark().trim(), row.paidAmount()});
                    }
                    case "APPROVE" -> {
                        if (command.skuId() == null || command.skuId() <= 0)
                            throw BusinessException.badRequest("SHARE_ORDER_SKU_REQUIRED",
                                    "审核通过前必须选定发货规格（无规格请先补齐商品规格）");
                        if (row.skuId() != null && !row.skuId().equals(command.skuId()))
                            throw BusinessException.conflict("SHARE_ORDER_SKU_MISMATCH", "不能更改已选规格，请驳回退款后重新下单");
                        // Held since submission (or reserved now for a
                        // historical order whose SKU is picked at review).
                        // Shortage rolls back to PENDING_REVIEW as before.
                        ShareStockReservation.ensureReserved(jdbc, merchantId,
                                shareOrderId, row.productId(), command.skuId(),
                                row.quantity(), "STAFF", actorId);
                        BigDecimal approved = validateAmount(command.amountApproved());
                        // Formal order lines and partial returns use a single cent-denominated unit price.
                        if (approved.movePointRight(2).longValueExact() % row.quantity() != 0)
                            throw BusinessException.badRequest("SHARE_UNIT_PRICE_INVALID",
                                    "审核商品总额须能按件均分到分，请核对单价和数量");
                        BigDecimal freight = command.freight() == null
                                ? BigDecimal.ZERO : validateFreight(command.freight());
                        if (length(command.reviewRemark()) > 500)
                            throw BusinessException.badRequest("SHARE_ORDER_REVIEW_INVALID",
                                    "审核备注过长");
                        BigDecimal total = approved.add(freight);
                        validateAmount(total);
                        boolean raised = total.compareTo(row.paidAmount()) > 0;
                        if (raised && blankToNull(command.reviewRemark()) == null)
                            throw BusinessException.badRequest("SHARE_ORDER_REVIEW_REASON", "需要补差时请填写原因");
                        jdbc.update("""
                                UPDATE share_order
                                SET sku_id=?, amount_approved=?, freight=?, review_remark=?,
                                    reviewer_id=?, reviewed_at=NOW(3),
                                    price_confirmed_at=NULL,
                                    payment_deadline_at=NULL,
                                    status=?, updated_at=NOW(3)
                                WHERE merchant_id=? AND id=?
                                """, command.skuId(), approved, freight,
                                blankToNull(command.reviewRemark()), actorId,
                                raised ? "PRICE_CONFIRMING" : "APPROVED",
                                merchantId, shareOrderId);
                        ShareOrderHooks.log(jdbc, merchantId, shareOrderId, row.shareLinkId(),
                                row.customerId(), "STAFF", actorId,
                                raised ? "PRICE_RAISED" : "APPROVED",
                                "审核定价 消费者金额" + row.amountInput()
                                        + " 已付" + row.paidAmount()
                                        + " -> 商品金额" + approved + " 运费" + freight
                                        + " 应付" + total + " 消费者颜色" + row.requestedColor()
                                        + " 尺码" + row.requestedSize() + " SKU=" + command.skuId()
                                        + (raised ? " 高于已付，待消费者确认补差"
                                                : total.compareTo(row.paidAmount()) < 0
                                                        ? " 低于已付，转单并退差额"
                                                        : " 与已付一致直接转单"));
                        logs.record(merchantId, actorId, "SHARE",
                                raised ? "PRICE_RAISED" : "APPROVED", "SHARE_ORDER",
                                shareOrderId, "审核分享单 应付" + total, null, null);
                        if (!raised) {
                            ShareRow updated = lockShareOrder(merchantId, shareOrderId);
                            convertPaid(merchantId, updated, "STAFF", actorId);
                            if (total.compareTo(row.paidAmount()) < 0)
                                ShareOrderHooks.queueRefund(jdbc, merchantId, shareOrderId,
                                        row.customerId(),
                                        row.paidAmount().subtract(total), "审核下调退差额",
                                        "PRICE_DIFF");
                        }
                        notice.set(raised
                                ? new Object[]{"PRICE_DIFF", row.customerId(), "待补差价",
                                        "应付" + total + "，已付" + row.paidAmount(),
                                        total.subtract(row.paidAmount())}
                                : new Object[]{"APPROVED", row.customerId(), "审核通过",
                                        "商家已审核，等待发货", total});
                    }
                    default -> throw BusinessException.badRequest(
                            "SHARE_ORDER_REVIEW_INVALID", "审核动作无效");
                }
                return detail(merchantId, shareOrderId);
            });
            Object[] n = notice.get();
            if (n != null)
                subscribeNotify.notify((String) n[0], merchantId, shareOrderId,
                        (Long) n[1], (String) n[2], (String) n[3],
                        (java.math.BigDecimal) n[4], String.valueOf(shareOrderId));
            return result;
        } catch (BusinessException e) {
            if ("ORDER_STOCK_NOT_ENOUGH".equals(e.getCode())) {
                // The review transaction rolled back; the share order is
                // PENDING_REVIEW again. Record the todo in its own
                // transaction so the shortage is visible, not silent.
                tx.executeWithoutResult(s -> {
                    ShareRow row = lockShareOrder(merchantId, shareOrderId);
                    ShareOrderHooks.log(jdbc, merchantId, shareOrderId, row.shareLinkId(),
                            row.customerId(), "STAFF", actorId, "STOCK_SHORTAGE",
                            "审核转单库存不足，分享单回退待审核，补货后重新审核");
                    logs.record(merchantId, actorId, "SHARE", "STOCK_SHORTAGE",
                            "SHARE_ORDER", shareOrderId, "分享单转单库存不足待处理", null, null);
                });
                log.warn("share order {} review conversion blocked by stock", shareOrderId);
            }
            throw e;
        }
    }

    /** Converts an APPROVED share order; caller holds its row lock. */
    private void convert(long merchantId, ShareRow row, String actorType, Long actorId) {
        if (row.salesOrderId() != null) return; // already converted, unique fence
        JsonNode address;
        try {
            address = json.readTree(row.addressSnapshot());
        } catch (Exception e) {
            throw new IllegalStateException("分享单地址快照损坏", e);
        }
        var created = orders.createShareOrder(new ConsumerOrderService.ShareOrderCommand(
                merchantId, row.customerId(), row.id(), row.productId(), row.skuId(),
                row.quantity(), row.amountInput(), row.amountApproved(), row.freight(),
                row.addressId(),
                text(address, "recipientName"), text(address, "phone"),
                text(address, "province"), text(address, "city"),
                text(address, "district"), text(address, "detailAddress"),
                text(address, "postalCode"), row.remark(),
                "share-order-" + row.id(), null, null));
        jdbc.update("""
                UPDATE share_order
                SET status='APPROVED', sales_order_id=?, sales_order_no=?,
                    payment_deadline_at=?, updated_at=NOW(3)
                WHERE merchant_id=? AND id=? AND sales_order_id IS NULL
                """, created.orderId(), created.orderNo(), created.paymentDeadlineAt(),
                merchantId, row.id());
        ShareOrderHooks.log(jdbc, merchantId, row.id(), row.shareLinkId(), row.customerId(),
                actorType, actorId, "CONVERTED",
                "转正式订单 " + created.orderNo() + " 应付"
                        + row.amountApproved().add(row.freight())
                        + " 付款截止" + created.paymentDeadlineAt());
        log.info("share order {} converted to {} by {} {}", row.id(), created.orderNo(),
                actorType, actorId);
    }

    /**
     * V52 conversion of a fully-paid share order: the sales order is born
     * PAID (prepaidAmount = reviewed total), the share order completes as
     * PAID. Caller holds the share-order row lock inside a transaction.
     */
    private void convertPaid(long merchantId, ShareRow row, String actorType, Long actorId) {
        if (row.salesOrderId() != null) return;
        JsonNode address;
        try {
            address = json.readTree(row.addressSnapshot());
        } catch (Exception e) {
            throw new IllegalStateException("分享单地址快照损坏", e);
        }
        BigDecimal total = row.amountApproved().add(row.freight());
        var created = orders.createShareOrder(new ConsumerOrderService.ShareOrderCommand(
                merchantId, row.customerId(), row.id(), row.productId(), row.skuId(),
                row.quantity(), row.amountInput(), row.amountApproved(), row.freight(),
                row.addressId(),
                text(address, "recipientName"), text(address, "phone"),
                text(address, "province"), text(address, "city"),
                text(address, "district"), text(address, "detailAddress"),
                text(address, "postalCode"), row.remark(),
                "share-order-" + row.id(), total, row.paidAt()));
        jdbc.update("""
                UPDATE share_order
                SET status='PAID', sales_order_id=?, sales_order_no=?, updated_at=NOW(3)
                WHERE merchant_id=? AND id=? AND sales_order_id IS NULL
                """, created.orderId(), created.orderNo(), merchantId, row.id());
        ShareOrderHooks.log(jdbc, merchantId, row.id(), row.shareLinkId(), row.customerId(),
                actorType, actorId, "CONVERTED_PAID",
                "已预付转正式订单 " + created.orderNo() + " 应付" + total
                        + " 已付" + row.paidAmount() + "，正式订单已付款待发货");
        log.info("paid share order {} converted to {} by {} {}", row.id(), created.orderNo(),
                actorType, actorId);
    }

    /**
     * Called by SharePaymentService after a price-difference payment has
     * settled (its own transaction, so a stock shortage here never rolls
     * back the recorded payment). On shortage the order returns to
     * PENDING_REVIEW fully paid; re-approving at the same total converts.
     */
    public void convertAfterPriceDiff(long merchantId, long shareOrderId) {
        var converted = new java.util.concurrent.atomic.AtomicReference<Object[]>();
        try {
            tx.executeWithoutResult(s -> {
                ShareRow row = lockShareOrder(merchantId, shareOrderId);
                if (row.salesOrderId() != null || !"PRICE_CONFIRMING".equals(row.status()) || row.priceConfirmedAt() == null)
                    return;
                BigDecimal total = row.amountApproved().add(row.freight());
                if (row.paidAmount() == null || row.paidAmount().compareTo(total) != 0)
                    return;
                convertPaid(merchantId, row, "SYSTEM", null);
                converted.set(new Object[]{row.customerId(), total});
            });
            Object[] c = converted.get();
            if (c != null)
                subscribeNotify.notify("APPROVED", merchantId, shareOrderId,
                        (Long) c[0], "审核通过", "补差已付，商家已审核，等待发货",
                        (BigDecimal) c[1], String.valueOf(shareOrderId));
        } catch (BusinessException e) {
            if (!List.of("ORDER_STOCK_NOT_ENOUGH", "SHARE_ORDER_SKU_UNAVAILABLE",
                    "SHARE_ORDER_SKU_MISMATCH").contains(e.getCode())) throw e;
            tx.executeWithoutResult(s -> {
                ShareRow row = lockShareOrder(merchantId, shareOrderId);
                jdbc.update("""
                        UPDATE share_order SET status='PENDING_REVIEW', price_confirmed_at=NULL, updated_at=NOW(3)
                        WHERE merchant_id=? AND id=? AND status='PRICE_CONFIRMING'
                        """, merchantId, shareOrderId);
                ShareOrderHooks.log(jdbc, merchantId, shareOrderId, row.shareLinkId(),
                        row.customerId(), "SYSTEM", null, "STOCK_SHORTAGE",
                        "补差已付，规格失效或库存不足，请重新审核或退款");
            });
            log.warn("share order {} price-diff conversion blocked by stock", shareOrderId);
        }
    }

    // ------------------------------------------------------------------
    // Stock reservation reconciliation / recovery
    // ------------------------------------------------------------------

    /**
     * V54 recovery sweep. Normal transitions release or consume the
     * reservation in the same transaction as the status change, so a
     * RESERVED detail on a terminal share order means an interrupted or
     * manual state change; release it back to the sellable pool. Then
     * verify the ledger per warehouse/SKU: reserved_qty must equal the
     * RESERVED detail sums of sales and share orders together. A mismatch
     * is logged for manual handling, never auto-corrected - the gap
     * cannot be attributed to one order, and guessing would corrupt the
     * others (same principle as payment-review reservation repair).
     * Returns how many orphaned reservations were released.
     */
    @Scheduled(cron = "${fahuo.share.stock-reconcile-cron:0 15 * * * *}",
            zone = "Asia/Shanghai")
    public int reconcileShareReservations() {
        List<Object[]> orphans = jdbc.query("""
                SELECT DISTINCT r.merchant_id, r.share_order_id
                FROM share_order_reservation r
                JOIN share_order so ON so.merchant_id=r.merchant_id
                  AND so.id=r.share_order_id
                WHERE r.status='RESERVED'
                  AND so.status IN ('EXPIRED','CANCELLED','REJECTED')
                ORDER BY r.merchant_id, r.share_order_id LIMIT 100
                """, (r, n) -> new Object[]{r.getLong(1), r.getLong(2)});
        int released = 0;
        for (Object[] orphan : orphans) {
            long merchantId = (Long) orphan[0];
            long shareOrderId = (Long) orphan[1];
            try {
                Integer done = tx.execute(s -> {
                    ShareRow row = lockShareOrder(merchantId, shareOrderId);
                    if (!List.of("EXPIRED", "CANCELLED", "REJECTED").contains(row.status()))
                        return 0;
                    return ShareStockReservation.release(jdbc, merchantId, shareOrderId,
                            "对账恢复：终态分享单释放残留预占", "SYSTEM", null);
                });
                if (done != null && done > 0) released++;
            } catch (RuntimeException e) {
                log.error("share reservation reconcile failed for share order {}",
                        shareOrderId, e);
            }
        }
        List<Object[]> mismatches = jdbc.query("""
                SELECT i.merchant_id, i.warehouse_id, i.sku_id, i.reserved_qty,
                       COALESCE((SELECT SUM(r.quantity) FROM sales_order_item_reservation r
                                 WHERE r.merchant_id=i.merchant_id
                                   AND r.warehouse_id=i.warehouse_id
                                   AND r.sku_id=i.sku_id AND r.status='RESERVED'),0)
                     + COALESCE((SELECT SUM(r.quantity) FROM share_order_reservation r
                                 WHERE r.merchant_id=i.merchant_id
                                   AND r.warehouse_id=i.warehouse_id
                                   AND r.sku_id=i.sku_id AND r.status='RESERVED'),0)
                FROM inventory i
                WHERE i.reserved_qty <>
                       COALESCE((SELECT SUM(r.quantity) FROM sales_order_item_reservation r
                                 WHERE r.merchant_id=i.merchant_id
                                   AND r.warehouse_id=i.warehouse_id
                                   AND r.sku_id=i.sku_id AND r.status='RESERVED'),0)
                     + COALESCE((SELECT SUM(r.quantity) FROM share_order_reservation r
                                 WHERE r.merchant_id=i.merchant_id
                                   AND r.warehouse_id=i.warehouse_id
                                   AND r.sku_id=i.sku_id AND r.status='RESERVED'),0)
                ORDER BY i.merchant_id, i.warehouse_id, i.sku_id LIMIT 100
                """, (r, n) -> new Object[]{r.getLong(1), r.getLong(2), r.getLong(3),
                r.getLong(4), r.getLong(5)});
        for (Object[] m : mismatches)
            log.error("inventory reserved ledger mismatch merchant={} warehouse={} "
                            + "sku={} reserved_qty={} detail_sum={} - manual handling required",
                    m[0], m[1], m[2], m[3], m[4]);
        if (released > 0)
            log.info("share reservation reconcile released {} orphaned holds", released);
        return released;
    }

    // ------------------------------------------------------------------
    // Daily cleanup of orphaned temporary customers
    // ------------------------------------------------------------------

    /**
     * Marks temporary customers whose share orders all ended without payment
     * as VOIDED (never physically deleted). Runs daily; also safe to invoke
     * manually. Returns how many numbers were voided.
     */
    @Scheduled(cron = "${fahuo.share.temporary-customer-cleanup-cron:0 30 3 * * *}", zone = "Asia/Shanghai")
    public int cleanupTemporaryCustomers() {
        List<Object[]> candidates = jdbc.query("""
                SELECT DISTINCT merchant_id, customer_id FROM share_order
                WHERE status IN ('REJECTED','EXPIRED','CANCELLED')
                """, (r, n) -> new Object[]{r.getLong(1), r.getLong(2)});
        int voided = 0;
        for (Object[] candidate : candidates) {
            Boolean done = tx.execute(s -> ShareOrderHooks.voidCustomerCodeIfOrphaned(
                    jdbc, (Long) candidate[0], (Long) candidate[1]));
            if (Boolean.TRUE.equals(done)) voided++;
        }
        if (voided > 0) log.info("temporary customer cleanup voided {} numbers", voided);
        return voided;
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static final List<String> STATUSES = List.of("PENDING_PAYMENT", "PENDING_REVIEW", "PRICE_CONFIRMING",
            "APPROVED", "PAID", "REJECTED", "EXPIRED", "CANCELLED");

    /** WeChat gateway uses signed integer cents. */
    static BigDecimal validateAmount(BigDecimal amount) {
        if (amount == null || amount.signum() <= 0 || amount.scale() > 2
                || amount.compareTo(new BigDecimal("21474836.47")) > 0)
            throw BusinessException.badRequest("SHARE_ORDER_AMOUNT_INVALID",
                    "金额须为0.01至21474836.47元，最多两位小数");
        return amount.setScale(2);
    }

    private static BigDecimal validateFreight(BigDecimal freight) {
        if (freight.signum() < 0 || freight.scale() > 2
                || freight.compareTo(new BigDecimal("9999999999.99")) > 0)
            throw BusinessException.badRequest("SHARE_ORDER_FREIGHT_INVALID",
                    "运费须不小于0且最多两位小数");
        return freight.setScale(2);
    }

    private AddressSnapshot resolveAddress(long merchantId, long customerId,
                                           SubmitCommand command) {
        if (command.addressId() != null) {
            var row = jdbc.query("""
                    SELECT id, recipient_name, phone, province, city, district,
                           detail_address, postal_code, source
                    FROM customer_address
                    WHERE merchant_id=? AND customer_id=? AND id=? FOR UPDATE
                    """, r -> r.next() ? new AddressSnapshot(r.getLong(1), "EXISTING",
                            r.getString(2), r.getString(3), r.getString(4), r.getString(5),
                            r.getString(6), r.getString(7), r.getString(8)) : null,
                    merchantId, customerId, command.addressId());
            // Compare the confirmed fields while holding the address row lock.
            if (command.hasAddressSnapshot() && (row == null
                    || !sameText(command.recipientName(), row.recipientName())
                    || !sameText(command.phone(), row.phone())
                    || !sameText(command.province(), row.province())
                    || !sameText(command.city(), row.city())
                    || !sameText(command.district(), row.district())
                    || !sameText(command.detailAddress(), row.detailAddress())
                    || !sameText(command.postalCode(), row.postalCode())))
                throw BusinessException.conflict("SHARE_ADDRESS_CHANGED", "地址已变更，请重新选择并确认");
            if (row == null)
                throw BusinessException.notFound("ADDRESS_NOT_FOUND", "收货地址不存在");
            return row;
        }
        String source = command.addressSource();
        if (!List.of("WECHAT_IMPORT", "MANUAL").contains(source == null ? "" : source))
            throw BusinessException.badRequest("SHARE_ORDER_ADDRESS_INVALID",
                    "请选择已有地址，或填写手输/微信导入地址");
        requireText(command.recipientName(), 64, "收件人姓名");
        requireText(command.phone(), 24, "收件人电话");
        requireText(command.province(), 64, "省");
        requireText(command.city(), 64, "市");
        requireText(command.district(), 64, "区");
        requireText(command.detailAddress(), 255, "详细地址");
        if (length(command.postalCode()) > 16)
            throw BusinessException.badRequest("SHARE_ORDER_ADDRESS_INVALID", "邮编过长");
        // Save to the address book (provenance recorded); reuse an identical
        // existing row instead of piling up duplicates on resubmission.
        Long existing = jdbc.query("""
                SELECT id FROM customer_address
                WHERE merchant_id=? AND customer_id=? AND recipient_name=? AND phone=?
                  AND province=? AND city=? AND district=? AND detail_address=?
                ORDER BY id DESC LIMIT 1 FOR UPDATE
                """, r -> r.next() ? r.getLong(1) : null, merchantId, customerId,
                command.recipientName().trim(), command.phone().trim(),
                command.province().trim(), command.city().trim(),
                command.district().trim(), command.detailAddress().trim());
        long addressId;
        if (existing != null) {
            addressId = existing;
        } else {
            Integer count = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM customer_address
                    WHERE merchant_id=? AND customer_id=?
                    """, Integer.class, merchantId, customerId);
            jdbc.update("""
                    INSERT INTO customer_address
                        (merchant_id, customer_id, recipient_name, phone, province, city,
                         district, detail_address, postal_code, is_default, source)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?)
                    """, merchantId, customerId, command.recipientName().trim(),
                    command.phone().trim(), command.province().trim(), command.city().trim(),
                    command.district().trim(), command.detailAddress().trim(),
                    blankToNull(command.postalCode()), count == null || count == 0 ? 1 : 0,
                    source);
            addressId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        }
        return new AddressSnapshot(addressId, source, command.recipientName().trim(),
                command.phone().trim(), command.province().trim(), command.city().trim(),
                command.district().trim(), command.detailAddress().trim(),
                blankToNull(command.postalCode()));
    }

    private record AddressSnapshot(long addressId, String source, String recipientName,
                                   String phone, String province, String city, String district,
                                   String detailAddress, String postalCode) {
        Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("recipientName", recipientName);
            map.put("phone", phone);
            map.put("province", province);
            map.put("city", city);
            map.put("district", district);
            map.put("detailAddress", detailAddress);
            map.put("postalCode", postalCode);
            return map;
        }
    }

    private ShareRow lockShareOrder(long merchantId, long shareOrderId) {
        var row = jdbc.query("""
                SELECT id, share_link_id, customer_id, product_id, sku_id, quantity,
                       requested_color, requested_size,
                       amount_input, amount_approved, freight, remark, address_id,
                       CAST(address_snapshot AS CHAR), status, sales_order_id,
                       paid_amount, paid_at, price_confirmed_at
                FROM share_order WHERE merchant_id=? AND id=? FOR UPDATE
                """, r -> r.next() ? new ShareRow(r.getLong(1), r.getLong(2), r.getLong(3),
                        r.getLong(4), r.getObject(5, Long.class), r.getInt(6),
                        r.getString(7), r.getString(8),
                        r.getBigDecimal(9), r.getBigDecimal(10), r.getBigDecimal(11),
                        r.getString(12), r.getObject(13, Long.class), r.getString(14),
                        r.getString(15), r.getObject(16, Long.class),
                        r.getBigDecimal(17), r.getObject(18, LocalDateTime.class),
                        r.getObject(19, LocalDateTime.class)) : null,
                merchantId, shareOrderId);
        if (row == null)
            throw BusinessException.notFound("SHARE_ORDER_NOT_FOUND", "分享单不存在");
        return row;
    }

    private record ShareRow(long id, long shareLinkId, long customerId, long productId,
                            Long skuId, int quantity, String requestedColor, String requestedSize,
                            BigDecimal amountInput,
                            BigDecimal amountApproved, BigDecimal freight, String remark,
                            Long addressId, String addressSnapshot, String status,
                            Long salesOrderId, BigDecimal paidAmount, LocalDateTime paidAt,
                            LocalDateTime priceConfirmedAt) {}

    private void requireOwned(ShareRow row, ConsumerPrincipal principal) {
        if (row.customerId() != principal.customerId())
            throw BusinessException.notFound("SHARE_ORDER_NOT_FOUND", "分享单不存在");
    }

    private void requireConsumer(ConsumerPrincipal principal) {
        if (principal == null || principal.customerId() <= 0 || principal.merchantId() <= 0)
            throw BusinessException.unauthorized("CONSUMER_AUTH_REQUIRED", "请先登录");
    }

    private void requireActiveCustomer(long merchantId, long customerId) {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM customer c
                JOIN sys_merchant m ON m.id=c.merchant_id AND m.status=1
                WHERE c.merchant_id=? AND c.id=? AND c.status=1
                """, Integer.class, merchantId, customerId);
        if (count == null || count != 1)
            throw BusinessException.forbidden("CUSTOMER_ACCOUNT_UNAVAILABLE",
                    "当前客户账户不可用，请联系商家");
    }

    private String randomCode() {
        StringBuilder code = new StringBuilder(CODE_LENGTH);
        for (int i = 0; i < CODE_LENGTH; i++)
            code.append(CODE_ALPHABET[RANDOM.nextInt(CODE_ALPHABET.length)]);
        return code.toString();
    }

    private void paging(int page, int size) {
        if (page < 1 || page > 100000 || size < 1 || size > 100)
            throw BusinessException.badRequest("SHARE_PAGE_INVALID", "分页参数无效");
    }

    private static int length(String s) { return s == null ? 0 : s.length(); }
    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
    private static void requireText(String value, int max, String label) {
        if (value == null || value.isBlank() || value.trim().length() > max)
            throw BusinessException.badRequest("SHARE_ORDER_ADDRESS_INVALID",
                    label + "不能为空且长度须在" + max + "字以内");
    }
    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    // ------------------------------------------------------------------
    // Views
    // ------------------------------------------------------------------

    private static final String LINK_SELECT = """
            SELECT l.id, l.product_id, p.product_name, p.visibility, l.share_code,
                   l.title, l.image_url, l.status, l.expire_at, l.created_at,
                   (SELECT COUNT(*) FROM share_order so
                     WHERE so.merchant_id=l.merchant_id AND so.share_link_id=l.id)
                       AS order_count,
                   (SELECT COUNT(*) FROM share_order so
                     WHERE so.merchant_id=l.merchant_id AND so.share_link_id=l.id
                       AND so.status='PENDING_REVIEW' AND so.paid_amount IS NOT NULL) AS pending_count
            FROM share_link l
            JOIN product p ON p.merchant_id=l.merchant_id AND p.id=l.product_id
            """;

    private LinkView linkView(long merchantId, long linkId) {
        var rows = jdbc.query(LINK_SELECT + " WHERE l.merchant_id=? AND l.id=?",
                (r, n) -> mapLink(r), merchantId, linkId);
        if (rows.isEmpty())
            throw BusinessException.notFound("SHARE_LINK_NOT_FOUND", "分享链接不存在");
        return rows.get(0);
    }

    private LinkView linkViewForUpdate(long merchantId, long linkId) {
        Long id = jdbc.query("SELECT id FROM share_link WHERE merchant_id=? AND id=? FOR UPDATE",
                r -> r.next() ? r.getLong(1) : null, merchantId, linkId);
        if (id == null)
            throw BusinessException.notFound("SHARE_LINK_NOT_FOUND", "分享链接不存在");
        return linkView(merchantId, linkId);
    }

    private LinkView mapLink(java.sql.ResultSet r) throws java.sql.SQLException {
        String code = r.getString("share_code");
        return new LinkView(r.getLong("id"), r.getLong("product_id"),
                r.getString("product_name"), r.getString("visibility"), code,
                r.getString("title"), r.getString("image_url"), r.getString("status"),
                r.getObject("expire_at", LocalDateTime.class),
                "/pages/share-order/index?code=" + code,
                r.getLong("order_count"), r.getLong("pending_count"),
                r.getObject("created_at", LocalDateTime.class));
    }

    // The LEFT JOIN brings the converted formal order's real state in the
    // same query (no per-row lookup): a shipped/cancelled/refunded formal
    // order must not be presented as wait-ship (F06). The join is scoped
    // to the share order's own merchant and customer.
    private static final String CONSUMER_SELECT = """
            SELECT so.id, so.status, so.quantity, so.requested_color, so.requested_size,
                   so.amount_input, so.amount_approved, so.freight,
                   so.paid_amount, so.paid_at, so.price_confirmed_at,
                   so.remark, so.review_remark, so.sales_order_no,
                   so.payment_deadline_at, so.created_at,
                   l.title, l.image_url, p.product_name, p.cover_image_url,
                   c.customer_no, c.code_status,
                   (SELECT COALESCE(SUM(r.amount),0) FROM share_payment_refund r
                     WHERE r.merchant_id=so.merchant_id AND r.share_order_id=so.id
                       AND r.superseded=0) AS refund_amount,
                   (SELECT CASE
                      WHEN SUM(r.status='ABNORMAL')>0 THEN 'ABNORMAL'
                      WHEN SUM(r.status='CLOSED')>0 THEN 'CLOSED'
                      WHEN SUM(r.status IN ('PENDING','PROCESSING'))>0 THEN 'PROCESSING'
                      WHEN SUM(r.status='SUCCESS')>0 THEN 'SUCCESS' ELSE NULL END
                    FROM share_payment_refund r
                    WHERE r.merchant_id=so.merchant_id AND r.share_order_id=so.id
                      AND r.superseded=0) AS refund_status,
                   o.order_status AS formal_order_status,
                   o.payment_status AS formal_payment_status,
                   o.fulfillment_status AS formal_fulfillment_status,
                   o.created_at AS formal_created_at,
                   CASE WHEN o.id IS NULL THEN NULL ELSE
            """ + ConsumerOrderService.ORDER_CATEGORY + """
                   END AS formal_category
            FROM share_order so
            JOIN share_link l ON l.merchant_id=so.merchant_id AND l.id=so.share_link_id
            JOIN product p ON p.merchant_id=so.merchant_id AND p.id=so.product_id
            JOIN customer c ON c.merchant_id=so.merchant_id AND c.id=so.customer_id
            LEFT JOIN sales_order o ON o.merchant_id=so.merchant_id
                   AND o.customer_id=so.customer_id AND o.id=so.sales_order_id
            """;

    private ConsumerShareOrderView consumerView(long merchantId, long shareOrderId) {
        var rows = jdbc.query(CONSUMER_SELECT + " WHERE so.merchant_id=? AND so.id=?",
                (r, n) -> mapConsumer(r), merchantId, shareOrderId);
        if (rows.isEmpty())
            throw BusinessException.notFound("SHARE_ORDER_NOT_FOUND", "分享单不存在");
        return rows.get(0);
    }

    private ConsumerShareOrderView mapConsumer(java.sql.ResultSet r)
            throws java.sql.SQLException {
        BigDecimal approved = r.getBigDecimal("amount_approved");
        BigDecimal freight = r.getBigDecimal("freight");
        return new ConsumerShareOrderView(r.getLong("id"), r.getString("status"), r.getInt("quantity"),
                r.getString("title") != null ? r.getString("title") : r.getString("product_name"),
                r.getString("image_url") != null ? r.getString("image_url")
                        : r.getString("cover_image_url"),
                r.getString("requested_color"), r.getString("requested_size"),
                r.getBigDecimal("amount_input"), approved, freight,
                approved == null ? null : approved.add(freight == null ? BigDecimal.ZERO : freight),
                r.getBigDecimal("paid_amount"), r.getObject("paid_at", LocalDateTime.class),
                r.getObject("price_confirmed_at", LocalDateTime.class),
                r.getString("remark"), r.getString("review_remark"),
                r.getString("sales_order_no"),
                r.getObject("payment_deadline_at", LocalDateTime.class),
                r.getString("customer_no"), r.getString("code_status"),
                r.getBigDecimal("refund_amount"), r.getString("refund_status"),
                r.getObject("created_at", LocalDateTime.class),
                r.getString("formal_category"), r.getString("formal_order_status"),
                r.getString("formal_payment_status"),
                r.getString("formal_fulfillment_status"),
                r.getObject("formal_created_at", LocalDateTime.class));
    }

    private static final String ADMIN_SELECT = """
            SELECT so.id, so.status, so.share_link_id, l.share_code,
                   so.product_id, p.product_name, p.style_code, p.cover_image_url,
                   p.visibility, so.sku_id, s.sku_code, s.color_name, s.size_name,
                   so.customer_id, c.customer_no, c.code_status, c.display_name,
                   so.quantity, so.requested_color, so.requested_size,
                   so.amount_input, so.amount_approved, so.freight,
                   so.paid_amount, so.paid_at,
                   so.remark, so.review_remark, so.address_source,
                   CAST(so.address_snapshot AS CHAR) AS address_snapshot,
                   so.sales_order_id, so.sales_order_no, so.payment_deadline_at,
                   so.reviewer_id, so.reviewed_at, so.created_at,
                   (SELECT COALESCE(SUM(r.amount),0) FROM share_payment_refund r
                     WHERE r.merchant_id=so.merchant_id AND r.share_order_id=so.id
                       AND r.superseded=0) AS refund_amount,
                   (SELECT CASE
                      WHEN SUM(r.status='ABNORMAL')>0 THEN 'ABNORMAL'
                      WHEN SUM(r.status='CLOSED')>0 THEN 'CLOSED'
                      WHEN SUM(r.status IN ('PENDING','PROCESSING'))>0 THEN 'PROCESSING'
                      WHEN SUM(r.status='SUCCESS')>0 THEN 'SUCCESS' ELSE NULL END
                    FROM share_payment_refund r
                    WHERE r.merchant_id=so.merchant_id AND r.share_order_id=so.id
                      AND r.superseded=0) AS refund_status
            FROM share_order so
            JOIN share_link l ON l.merchant_id=so.merchant_id AND l.id=so.share_link_id
            JOIN product p ON p.merchant_id=so.merchant_id AND p.id=so.product_id
            LEFT JOIN product_sku s ON s.merchant_id=so.merchant_id AND s.id=so.sku_id
            JOIN customer c ON c.merchant_id=so.merchant_id AND c.id=so.customer_id
            """;

    private AdminShareOrderView mapAdmin(java.sql.ResultSet r) throws java.sql.SQLException {
        JsonNode address = null;
        try {
            String raw = r.getString("address_snapshot");
            if (raw != null) address = json.readTree(raw);
        } catch (Exception ignored) {
            // Address snapshot is written by this service; a parse failure
            // surfaces as a null address rather than breaking the list.
        }
        BigDecimal approved = r.getBigDecimal("amount_approved");
        BigDecimal freight = r.getBigDecimal("freight");
        return new AdminShareOrderView(r.getLong("id"), r.getString("status"),
                r.getLong("share_link_id"), r.getString("share_code"),
                r.getLong("product_id"), r.getString("product_name"),
                r.getString("style_code"), r.getString("cover_image_url"),
                r.getString("visibility"), r.getObject("sku_id", Long.class),
                r.getString("sku_code"), r.getString("color_name"), r.getString("size_name"),
                r.getLong("customer_id"), r.getString("customer_no"),
                r.getString("code_status"), r.getString("display_name"),
                r.getInt("quantity"), r.getString("requested_color"), r.getString("requested_size"),
                r.getBigDecimal("amount_input"), approved, freight,
                approved == null ? null : approved.add(freight == null ? BigDecimal.ZERO : freight),
                r.getBigDecimal("paid_amount"), r.getObject("paid_at", LocalDateTime.class),
                r.getString("remark"), r.getString("review_remark"),
                r.getString("address_source"), address,
                r.getObject("sales_order_id", Long.class), r.getString("sales_order_no"),
                r.getObject("payment_deadline_at", LocalDateTime.class),
                r.getObject("reviewer_id", Long.class),
                r.getObject("reviewed_at", LocalDateTime.class),
                r.getBigDecimal("refund_amount"), r.getString("refund_status"),
                r.getObject("created_at", LocalDateTime.class));
    }

    public record LinkCommand(Long productId, String title, String imageUrl, String status,
                              LocalDateTime expireAt, Boolean markShareOnly) {}
    public record LinkView(long id, long productId, String productName, String visibility,
                           String shareCode, String title, String imageUrl, String status,
                           LocalDateTime expireAt, String sharePath, long orderCount,
                           long pendingCount, LocalDateTime createdAt) {}
    // Consumer variant: availability boolean for selection plus the
    // display tier (V7-028); never the exact sellable quantity.
    public record Variant(long skuId, String colorName, String sizeName, boolean available,
                          StockLevel stockLevel) {}
    /**
     * Landing payload. {@code existingOrder} is a retained contract
     * field that is always {@code null}: reopening a share link always
     * starts a new order, and no in-repo caller reads the field
     * (the mini program's linkView ignores it). It stays until a
     * caller/compatibility review approves removing it from the API
     * response shape; do not start populating it (that would leak a
     * previous order into the landing page).
     */
    public record LandingView(String shareCode, String status, String productName,
                              String imageUrl, List<Variant> variants, ConsumerShareOrderView existingOrder) {
        @com.fasterxml.jackson.annotation.JsonProperty("maxQuantity")
        public int maxQuantity() { return 999; }
    }
    public record SubmitCommand(String shareCode, BigDecimal amount,
                                Long skuId, String remark,
                                String idempotencyKey, Long addressId, String addressSource,
                                String recipientName, String phone, String province,
                                String city, String district, String detailAddress,
                                String postalCode, Integer quantity) {
        public SubmitCommand(String code, BigDecimal amount, Long skuId, String remark,
                             String key, Long addressId, String source, String name, String phone,
                             String province, String city, String district, String detail, String postal) {
            this(code, amount, skuId, remark, key, addressId, source, name, phone,
                    province, city, district, detail, postal, null);
        }
        int units() { return quantity == null ? 1 : quantity; }
        boolean hasAddressSnapshot() { return quantity != null || recipientName != null; }
    }
    public record SubmitResult(ConsumerShareOrderView order, boolean duplicate) {}
    public record ConsumerShareOrderView(long id, String status, int quantity, String productName,
                                         String imageUrl, String requestedColor, String requestedSize,
                                         BigDecimal amountInput,
                                         BigDecimal amountApproved, BigDecimal freight,
                                         BigDecimal payableAmount, BigDecimal paidAmount,
                                         LocalDateTime paidAt, LocalDateTime priceConfirmedAt,
                                         String remark,
                                         String reviewRemark, String salesOrderNo,
                                         LocalDateTime paymentDeadlineAt, String customerNo,
                                         String codeStatus, BigDecimal refundAmount,
                                         String refundStatus, LocalDateTime createdAt,
                                         String formalCategory, String formalOrderStatus,
                                         String formalPaymentStatus,
                                         String formalFulfillmentStatus,
                                         LocalDateTime formalCreatedAt) {
        // Server-computed remaining payment window (V7-032): the client
        // must not compare the deadline against a possibly skewed or
        // differently-zoned device clock. Null when no deadline applies.
        public Long paymentRemainingSeconds() {
            if (paymentDeadlineAt == null) return null;
            return java.time.Duration.between(LocalDateTime.now(), paymentDeadlineAt).getSeconds();
        }
    }
    public record ReviewCommand(String action, Long skuId, BigDecimal amountApproved,
                                BigDecimal freight, String reviewRemark) {}
    // Admin review option (exact quantity is staff-facing); the manual
    // display threshold only feeds the consumer Variant tier.
    public record SkuOption(long skuId, String skuCode, String colorName, String sizeName,
                            long availableQuantity, BigDecimal referencePrice,
                            @com.fasterxml.jackson.annotation.JsonIgnore Long stockThreshold) {}
    public record AdminShareOrderView(long id, String status, long shareLinkId, String shareCode,
                                      long productId, String productName, String styleCode,
                                      String coverImageUrl, String visibility, Long skuId,
                                      String skuCode, String colorName, String sizeName,
                                      long customerId, String customerNo, String codeStatus,
                                      String customerName, int quantity,
                                      String requestedColor, String requestedSize,
                                      BigDecimal amountInput, BigDecimal amountApproved,
                                      BigDecimal freight, BigDecimal payableAmount,
                                      BigDecimal paidAmount, LocalDateTime paidAt,
                                      String remark, String reviewRemark, String addressSource,
                                      JsonNode address, Long salesOrderId, String salesOrderNo,
                                      LocalDateTime paymentDeadlineAt, Long reviewerId,
                                      LocalDateTime reviewedAt, BigDecimal refundAmount,
                                      String refundStatus, LocalDateTime createdAt) {}
    public record Page<T>(List<T> items, long total) {}
}
