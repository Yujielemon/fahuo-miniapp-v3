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
 * validating under the locks and before writing. User-action callers let it
 * propagate (rollback); callback callers catch it, log error, and still
 * acknowledge the callback so track data is not lost.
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

        // Derive the task state from its packages so a package signing while a
        // sibling is still unshipped keeps PARTIALLY_SHIPPED, and PARTIALLY_SIGNED
        // only appears once every package has shipped and at least one signed.
        List<String> packageStates = jdbc.query("""
                SELECT status FROM logistics_package
                WHERE merchant_id=? AND fulfillment_id=? AND status<>'CANCELLED'
                ORDER BY id FOR UPDATE
                """, (r, n) -> r.getString(1), merchantId, fulfillmentId);
        boolean allSigned = !packageStates.isEmpty()
                && packageStates.stream().allMatch("SIGNED"::equals);
        boolean allShippedOrSigned = !packageStates.isEmpty()
                && packageStates.stream().allMatch(s -> Set.of("SHIPPED", "SIGNED").contains(s));
        boolean anySigned = packageStates.stream().anyMatch("SIGNED"::equals);
        String taskStatus = jdbc.query("""
                SELECT status FROM order_fulfillment
                WHERE merchant_id=? AND id=? AND order_id=? FOR UPDATE
                """, r -> r.next() ? r.getString(1) : null, merchantId, fulfillmentId, orderId);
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
        List<String> taskStates = jdbc.query("""
                SELECT status FROM order_fulfillment
                WHERE merchant_id=? AND order_id=? AND status<>'CANCELLED'
                ORDER BY id FOR UPDATE
                """, (r, n) -> r.getString(1), merchantId, orderId);
        if (!taskStates.isEmpty() && taskStates.stream().allMatch("SIGNED"::equals)) {
            String[] orderState = jdbc.query("""
                    SELECT order_status,fulfillment_status FROM sales_order
                    WHERE merchant_id=? AND id=? FOR UPDATE
                    """, r -> r.next() ? new String[]{r.getString(1), r.getString(2)} : null,
                    merchantId, orderId);
            if (orderState != null && "COMPLETED".equals(orderState[0])) {
                orderCompleted = true;
            } else {
                int changed = jdbc.update("""
                        UPDATE sales_order SET order_status='COMPLETED',fulfillment_status='SIGNED',
                        updated_at=NOW(3)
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
}
