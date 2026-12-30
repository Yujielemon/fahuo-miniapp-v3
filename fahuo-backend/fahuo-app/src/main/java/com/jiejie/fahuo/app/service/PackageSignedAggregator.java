package com.jiejie.fahuo.app.service;

import com.jiejie.fahuo.common.exception.BusinessException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/**
 * Shared signed-state aggregation for MULTI package logistics (V50-P0-2).
 *
 * Both the Kuaidi100 tracking callback (AdminLogisticsService) and the manual
 * track sync (PackageWaybillService.syncTrack) funnel a "signed" observation
 * (any track entry with actionType 300003, the same predicate the V49 signed
 * SMS uses) through here so the two paths can never diverge.
 *
 * Caller contract: an active transaction holding locks in the shared order
 * order -> fulfillment task -> package. This component only writes the
 * package/task/order status rows; it never opens its own transaction.
 *
 * Failure contract: inconsistent state raises BusinessException after
 * validating under the locks and before writing anything, so a failure can
 * never leave a half-advanced package/task behind. User-action callers let
 * it propagate (rollback); callback callers keep the track data, leave the
 * event UNMATCHED, and answer 503 so the provider redelivers after the
 * inconsistent state is repaired.
 */
@Component
public class PackageSignedAggregator {
    private static final Logger log = LoggerFactory.getLogger(PackageSignedAggregator.class);
    private final JdbcTemplate jdbc;

    public PackageSignedAggregator(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Result(boolean packageSigned, boolean taskSigned, boolean orderCompleted) {}

    /**
     * Advance package -> task -> order after a signed observation.
     * Idempotent: an already-SIGNED package re-runs the aggregation harmlessly.
     */
    public Result aggregateSigned(long merchantId, long fulfillmentId, long orderId,
                                  String orderNo, long packageId, String packageNo, String source) {
        String parcelStatus = jdbc.query("""
                SELECT status FROM logistics_package
                WHERE merchant_id=? AND fulfillment_id=? AND id=? FOR UPDATE
                """, r -> r.next() ? r.getString(1) : null, merchantId, fulfillmentId, packageId);
        if (parcelStatus == null)
            throw BusinessException.notFound("FULFILLMENT_PACKAGE_NOT_FOUND", "包裹不存在");
        if (!Set.of("SHIPPED", "SIGNED").contains(parcelStatus)) {
            log.error("[{}/{}] signed aggregation rejected: package status {} via {}",
                    orderNo, packageNo, parcelStatus, source);
            throw BusinessException.conflict("PACKAGE_SIGNED_STATE",
                    "包裹尚未发货，不能推进签收状态");
        }
        // Pre-validate the whole package -> task -> order chain under the
        // locks BEFORE writing anything. The previous write-then-validate
        // order could persist package/task SIGNED and then fail the order
        // completion, leaving a half-advanced state that a redelivered
        // callback could no longer repair.
        // This package counts as SIGNED for the derivation below.
        List<String> derivedPackageStates = jdbc.query("""
                SELECT id,status FROM logistics_package
                WHERE merchant_id=? AND fulfillment_id=? AND status<>'CANCELLED'
                ORDER BY id FOR UPDATE
                """, (r, n) -> r.getLong(1) == packageId ? "SIGNED" : r.getString(2),
                merchantId, fulfillmentId);
        boolean allSigned = !derivedPackageStates.isEmpty()
                && derivedPackageStates.stream().allMatch("SIGNED"::equals);
        boolean allShippedOrSigned = !derivedPackageStates.isEmpty()
                && derivedPackageStates.stream().allMatch(s -> Set.of("SHIPPED", "SIGNED").contains(s));
        boolean anySigned = true;
        String taskStatus = jdbc.query("""
                SELECT status FROM order_fulfillment
                WHERE merchant_id=? AND id=? AND order_id=? FOR UPDATE
                """, r -> r.next() ? r.getString(1) : null, merchantId, fulfillmentId, orderId);
        // This task counts as SIGNED when all its packages will be signed.
        List<String> derivedTaskStates = jdbc.query("""
                SELECT id,status FROM order_fulfillment
                WHERE merchant_id=? AND order_id=? AND status<>'CANCELLED'
                ORDER BY id FOR UPDATE
                """, (r, n) -> r.getLong(1) == fulfillmentId && allSigned ? "SIGNED" : r.getString(2),
                merchantId, orderId);
        boolean allTasksSigned = !derivedTaskStates.isEmpty()
                && derivedTaskStates.stream().allMatch("SIGNED"::equals);
        String[] orderState = null;
        if (allTasksSigned) {
            // Canonical order lock (merchant fence + order-number index);
            // callers already hold it, so this re-locks the same row.
            orderState = SalesOrderLock.byId(jdbc, merchantId, orderId,
                    "order_status,fulfillment_status",
                    r -> r.next() ? new String[]{r.getString(1), r.getString(2)} : null);
            boolean completable = orderState != null
                    && ("COMPLETED".equals(orderState[0])
                        || (Set.of("PAID", "SHIPPED").contains(orderState[0])
                            && Set.of("PARTIALLY_SHIPPED", "SHIPPED").contains(orderState[1])));
            if (!completable) {
                log.error("[{}/{}] signed aggregation pre-validation failed: all tasks signed "
                                + "but order not completable (order_status={}, fulfillment_status={}) via {}",
                        orderNo, packageNo,
                        orderState == null ? null : orderState[0],
                        orderState == null ? null : orderState[1], source);
                throw BusinessException.conflict("PACKAGE_SIGNED_ORDER_STATE",
                        "订单状态已变化，签收完成推进未生效");
            }
        }
        if (allSigned && !"SIGNED".equals(taskStatus)
                && !Set.of("SHIPPED", "PARTIALLY_SHIPPED", "PARTIALLY_SIGNED").contains(taskStatus)) {
            log.error("[{}/{}] signed aggregation pre-validation failed: task status {} via {}",
                    orderNo, packageNo, taskStatus, source);
            throw BusinessException.conflict("PACKAGE_SIGNED_TASK_STATE",
                    "履约任务状态已变化，签收推进未生效");
        }

        boolean packageSigned = false;
        if ("SHIPPED".equals(parcelStatus)) {
            int changed = jdbc.update("""
                    UPDATE logistics_package SET status='SIGNED'
                    WHERE merchant_id=? AND fulfillment_id=? AND id=? AND status='SHIPPED'
                    """, merchantId, fulfillmentId, packageId);
            if (changed != 1) {
                log.error("[{}/{}] signed aggregation lost package transition via {}",
                        orderNo, packageNo, source);
                throw BusinessException.conflict("PACKAGE_SIGNED_STATE_CHANGED",
                        "包裹状态已变化，签收推进未生效");
            }
            packageSigned = true;
        }

        boolean taskSigned = false;
        if (allSigned) {
            if (!"SIGNED".equals(taskStatus)) {
                int changed = jdbc.update("""
                        UPDATE order_fulfillment SET status='SIGNED'
                        WHERE merchant_id=? AND id=? AND order_id=?
                          AND status IN ('SHIPPED','PARTIALLY_SHIPPED','PARTIALLY_SIGNED')
                        """, merchantId, fulfillmentId, orderId);
                if (changed != 1) {
                    log.error("[{}/{}] signed aggregation lost task transition from {} via {}",
                            orderNo, packageNo, taskStatus, source);
                    throw BusinessException.conflict("PACKAGE_SIGNED_TASK_STATE",
                            "履约任务状态已变化，签收推进未生效");
                }
                taskSigned = true;
            }
        } else if (allShippedOrSigned && anySigned && "SHIPPED".equals(taskStatus)) {
            int changed = jdbc.update("""
                    UPDATE order_fulfillment SET status='PARTIALLY_SIGNED'
                    WHERE merchant_id=? AND id=? AND order_id=? AND status='SHIPPED'
                    """, merchantId, fulfillmentId, orderId);
            if (changed != 1) {
                log.error("[{}/{}] signed aggregation lost partial-signed transition via {}",
                        orderNo, packageNo, source);
                throw BusinessException.conflict("PACKAGE_SIGNED_TASK_STATE",
                        "履约任务状态已变化，签收推进未生效");
            }
        }

        boolean orderCompleted = false;
        if (allTasksSigned) {
            if (orderState != null && "COMPLETED".equals(orderState[0])) {
                orderCompleted = true;
            } else {
                int changed = jdbc.update("""
                        UPDATE sales_order SET order_status='COMPLETED',fulfillment_status='SIGNED',
                        completed_at=COALESCE(completed_at,NOW(3)),updated_at=NOW(3)
                        WHERE merchant_id=? AND id=? AND order_status IN ('PAID','SHIPPED')
                          AND fulfillment_status IN ('PARTIALLY_SHIPPED','SHIPPED')
                        """, merchantId, orderId);
                if (changed != 1) {
                    log.error("[{}/{}] all tasks signed but order completion update matched 0 rows "
                                    + "(order_status={}, fulfillment_status={}) via {}",
                            orderNo, packageNo,
                            orderState == null ? null : orderState[0],
                            orderState == null ? null : orderState[1], source);
                    throw BusinessException.conflict("PACKAGE_SIGNED_ORDER_STATE",
                            "订单状态已变化，签收完成推进未生效");
                }
                orderCompleted = true;
            }
        }
        log.info("[{}/{}] signed aggregation via {}: packageSigned={} taskSigned={} orderCompleted={}",
                orderNo, packageNo, source, packageSigned, taskSigned, orderCompleted);
        return new Result(packageSigned, taskSigned, orderCompleted);
    }

    /**
     * V45-6 W04: SINGLE (legacy shipping_task/logistics_waybill) orders had
     * no signed completion at all — a 300003 track only refreshed track_json
     * (and the signed SMS), so the order stayed SHIPPED forever, completed_at
     * was never set and the 7-day return window had no anchor, while MULTI
     * orders completed through aggregateSigned above. Complete the order
     * here so callback, admin sync and consumer refresh share one rule.
     *
     * shipping_task deliberately keeps status SHIPPED: its CHECK constraint
     * has no SIGNED value and consumer/admin logistics queries key off
     * SHIPPED. Only the order advances, exactly like the MULTI end state
     * (COMPLETED/SIGNED + completed_at), so aftersale sees one model.
     *
     * Caller contract: an active transaction holding no task/waybill
     * locks yet (or already holding the order lock); the order row is
     * locked here through SalesOrderLock.
     * Idempotent: an already-completed order is a no-op returning false.
     * Returns true only when this call performed the transition.
     */
    public boolean completeSingleOrderOnSigned(long merchantId, long orderId, String source) {
        // P0-5: lock the order main row through the canonical
        // SalesOrderLock (merchant fence + uk_sales_order_merchant_no),
        // never a bare PK FOR UPDATE that bypasses the shared fence.
        // Callers must not hold task/package/waybill locks before this
        // point; the unified order is order -> task -> package/waybill.
        String[] state = SalesOrderLock.byId(jdbc, merchantId, orderId,
                "order_no,fulfillment_mode,order_status,fulfillment_status",
                r -> r.next() ? new String[]{r.getString(1), r.getString(2),
                        r.getString(3), r.getString(4)} : null);
        if (state == null) {
            log.error("single signed completion: order {} not found via {}", orderId, source);
            return false;
        }
        if (!"SINGLE".equals(state[1])) {
            log.warn("[{}] single signed completion skipped: fulfillment_mode={} via {}",
                    state[0], state[1], source);
            return false;
        }
        if ("COMPLETED".equals(state[2]) && "SIGNED".equals(state[3])) return false;
        if (!"SHIPPED".equals(state[2]) || !"SHIPPED".equals(state[3])) {
            // Refunded/closed/review orders must not be resurrected by a late
            // signed track; the track data itself is already persisted.
            log.warn("[{}] single signed completion skipped: order_status={} fulfillment_status={} via {}",
                    state[0], state[2], state[3], source);
            return false;
        }
        int changed = jdbc.update("""
                UPDATE sales_order SET order_status='COMPLETED',fulfillment_status='SIGNED',
                completed_at=COALESCE(completed_at,NOW(3)),updated_at=NOW(3)
                WHERE merchant_id=? AND id=? AND fulfillment_mode='SINGLE'
                  AND order_status='SHIPPED' AND fulfillment_status='SHIPPED'
                """, merchantId, orderId);
        if (changed != 1) {
            log.error("[{}] single signed completion lost transition via {}", state[0], source);
            return false;
        }
        log.info("[{}] single order signed and completed via {}", state[0], source);
        return true;
    }
}
