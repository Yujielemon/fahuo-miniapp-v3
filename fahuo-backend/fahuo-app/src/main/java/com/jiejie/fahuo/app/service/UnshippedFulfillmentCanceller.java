package com.jiejie.fahuo.app.service;

import com.jiejie.fahuo.common.exception.BusinessException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Cancels every still-unshipped fulfilment artefact of an order (SINGLE
 * shipping task, MULTI packages and warehouse tasks) so nothing can ship
 * after a whole-order refund. Caller must already hold the sales_order row
 * lock (canonical order-first lock order) and must have verified there are
 * no unresolved/ACTIVE electronic labels. Inventory is never touched here:
 * restocking stays the separate manual refund-restock flow.
 */
final class UnshippedFulfillmentCanceller {
    private static final Logger log = LoggerFactory.getLogger(UnshippedFulfillmentCanceller.class);

    private UnshippedFulfillmentCanceller() {}

    /**
     * @param caseId aftersale case to link cancelled packages to (V56), or 0
     * @param packageNote note template with one %s for the package number
     * @param failOnShipped true for approval-time cancellation (a shipped
     *        artefact aborts the refund approval); false when the refund is
     *        already confirmed SUCCESS (shipped artefacts are left alone and
     *        logged, never roll back the recorded money movement)
     */
    static void cancel(JdbcTemplate jdbc, long merchantId, long orderId, String orderNo,
                       long actor, long caseId, String packageNote, String taskNote,
                       boolean failOnShipped) {
        var tasks = jdbc.query("SELECT id,status FROM shipping_task WHERE merchant_id=? AND order_id=? FOR UPDATE",
                (r, k) -> new Object[]{r.getLong(1), r.getString(2)}, merchantId, orderId);
        for (Object[] task : tasks) {
            if ("CANCELLED".equals(task[1])) continue;
            if ("SHIPPED".equals(task[1])) {
                if (failOnShipped)
                    throw BusinessException.conflict("ORDER_CANCEL_SHIPPED",
                            "订单已发货，不能直接取消，请申请售后退货退款");
                log.warn("[{}] full refund confirmed but shipping task {} already SHIPPED; left untouched",
                        orderNo, task[0]);
                continue;
            }
            jdbc.update("UPDATE shipping_task SET status='CANCELLED' WHERE merchant_id=? AND id=?",
                    merchantId, task[0]);
            log.info("[{}] cancelled unshipped shipping task {} (was {})", orderNo, task[0], task[1]);
        }
        var packages = jdbc.query("""
                SELECT id,fulfillment_id,warehouse_id,status,package_no FROM logistics_package
                WHERE merchant_id=? AND order_id=? AND status IN ('DRAFT','PACKED')
                ORDER BY fulfillment_id,id FOR UPDATE
                """, (r, n) -> new Object[]{r.getLong(1), r.getLong(2), r.getLong(3),
                r.getString(4), r.getString(5)}, merchantId, orderId);
        for (Object[] parcel : packages) {
            if (jdbc.update("UPDATE logistics_package SET status='CANCELLED',cancelled_by=?,cancelled_at=NOW(3) WHERE merchant_id=? AND fulfillment_id=? AND id=? AND status=?",
                    actor == 0 ? null : actor, merchantId, parcel[1], parcel[0], parcel[3]) != 1)
                throw new IllegalStateException("取消未发货包裹时包裹状态发生变化");
            jdbc.update("""
                    INSERT INTO order_fulfillment_event
                        (merchant_id,fulfillment_id,order_id,warehouse_id,operator_id,actor_type,action,note)
                    VALUES(?,?,?,?,?,?,'PACKAGE_CANCEL',?)
                    """, merchantId, parcel[1], orderId, parcel[2], actor == 0 ? null : actor,
                    actor == 0 ? "SYSTEM" : "STAFF", String.format(packageNote, parcel[4]));
            if (caseId > 0) {
                // V56 structured link: a package is claimable by exactly one case.
                jdbc.update("""
                        INSERT INTO aftersale_cancelled_package
                            (merchant_id,case_id,package_id,fulfillment_id,order_id,warehouse_id)
                        VALUES(?,?,?,?,?,?)
                        """, merchantId, caseId, parcel[0], parcel[1], orderId, parcel[2]);
            }
            log.info("[{}/{}] cancelled unshipped package", orderNo, parcel[4]);
        }
        var fulfillments = jdbc.query("""
                SELECT id,warehouse_id,status FROM order_fulfillment
                WHERE merchant_id=? AND order_id=? AND status<>'CANCELLED'
                ORDER BY id FOR UPDATE
                """, (r, n) -> new Object[]{r.getLong(1), r.getLong(2), r.getString(3)},
                merchantId, orderId);
        for (Object[] task : fulfillments) {
            long shippedPkgs = java.util.Objects.requireNonNull(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM logistics_package
                    WHERE merchant_id=? AND fulfillment_id=? AND status IN ('SHIPPED','SIGNED')
                    """, Long.class, merchantId, task[0]));
            if (shippedPkgs > 0) {
                if (failOnShipped)
                    throw BusinessException.conflict("ORDER_CANCEL_SHIPPED",
                            "订单已有包裹发货，不能直接取消，请申请售后退货退款");
                log.warn("[{}] full refund confirmed but fulfillment task {} has {} shipped packages; left untouched",
                        orderNo, task[0], shippedPkgs);
                continue;
            }
            if (jdbc.update("UPDATE order_fulfillment SET status='CANCELLED' WHERE merchant_id=? AND id=? AND status=?",
                    merchantId, task[0], task[2]) != 1)
                throw new IllegalStateException("取消未发货任务时履约任务状态发生变化");
            jdbc.update("""
                    INSERT INTO order_fulfillment_event
                        (merchant_id,fulfillment_id,order_id,warehouse_id,operator_id,actor_type,action,note)
                    VALUES(?,?,?,?,?,?,'CANCEL_REFUND',?)
                    """, merchantId, task[0], orderId, task[1], actor == 0 ? null : actor,
                    actor == 0 ? "SYSTEM" : "STAFF", taskNote);
            log.info("[{}] cancelled unshipped fulfillment task {} (was {})", orderNo, task[0], task[2]);
        }
    }
}
