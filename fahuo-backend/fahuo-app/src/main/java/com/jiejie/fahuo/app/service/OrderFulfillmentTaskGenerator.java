package com.jiejie.fahuo.app.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.List;

/**
 * Creates one warehouse fulfillment task per original stock-allocation warehouse.
 * Must run inside the same transaction that settles the verified payment.
 */
final class OrderFulfillmentTaskGenerator {
    private OrderFulfillmentTaskGenerator() {}

    static int ensureMultiWarehouseTasks(JdbcTemplate jdbc,long merchantId,long orderId) {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("自动生成履约任务必须与支付结算处于同一事务");

        Order order=SalesOrderLock.byId(jdbc,merchantId,orderId,
                "fulfillment_mode,order_status,payment_status,fulfillment_status,payment_review_reason",
                r->r.next()?new Order(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5)):null);
        if(order==null)throw new IllegalStateException("支付订单不存在");
        // V50: every payment-settlement path (first settlement, duplicate
        // callback, PAYMENT_REVIEW repair) calls this method inside the
        // settlement transaction with the order verified PAID/PAID, so this
        // is the single hook that completes a linked share order and
        // formalises the temporary customer number. Idempotent; SINGLE
        // orders (all share orders) return right after it.
        if("PAID".equals(order.orderStatus())&&"PAID".equals(order.paymentStatus()))
            ShareOrderHooks.onOrderPaid(jdbc,merchantId,orderId);
        if(!"MULTI".equals(order.mode()))return 0;
        // Duplicate payment callbacks may arrive after fulfillment has advanced.
        // Only the freshly paid, not-yet-fulfilled state is eligible for task creation.
        if(!"PAID".equals(order.orderStatus())||!"PAID".equals(order.paymentStatus())
                ||!"UNFULFILLED".equals(order.fulfillmentStatus())||order.reviewReason()!=null)
            return 0;
        if(!OrderReservationIntegrity.matches(jdbc,merchantId,orderId,"DEDUCTED"))
            throw new IllegalStateException("多仓订单扣减库存与订单商品明细不一致，禁止生成履约任务");

        List<Allocation> allocations=jdbc.query("""
                SELECT warehouse_id,order_item_id,sku_id,quantity
                FROM sales_order_item_reservation
                WHERE merchant_id=? AND order_id=? AND status='DEDUCTED'
                ORDER BY warehouse_id,order_item_id FOR UPDATE
                """,(r,n)->new Allocation(r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4)),merchantId,orderId);
        if(allocations.isEmpty())throw new IllegalStateException("多仓订单缺少已扣减库存明细");

        java.util.Map<StockKey,Long> reservedByStock=new java.util.HashMap<>();
        for(Allocation allocation:allocations)
            reservedByStock.merge(new StockKey(allocation.warehouseId(),allocation.skuId()),
                    allocation.quantity(),Math::addExact);
        List<Deduction> deductions=jdbc.query("""
                SELECT warehouse_id,sku_id,on_hand_delta,reserved_delta
                FROM inventory_txn
                WHERE merchant_id=? AND reference_type='SALES_ORDER' AND reference_id=? AND txn_type='DEDUCT'
                ORDER BY warehouse_id,sku_id
                """,(r,n)->new Deduction(r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4)),merchantId,orderId);
        java.util.Map<StockKey,Long> deductedByStock=new java.util.HashMap<>();
        for(Deduction deduction:deductions) {
            if(deduction.onHandDelta()>=0||deduction.onHandDelta()!=deduction.reservedDelta()
                    ||deductedByStock.putIfAbsent(new StockKey(deduction.warehouseId(),deduction.skuId()),
                    -deduction.onHandDelta())!=null)
                throw new IllegalStateException("订单原库存扣减流水异常，禁止生成履约任务");
        }
        if(!reservedByStock.equals(deductedByStock))
            throw new IllegalStateException("订单预占明细与库存扣减流水不一致，禁止生成履约任务");

        List<Long> warehouses=allocations.stream().map(Allocation::warehouseId).distinct().toList();
        if(warehouses.size()<2)throw new IllegalStateException("MULTI订单必须至少包含两个实际发货仓库");

        List<Task> existing=jdbc.query("""
                SELECT id,warehouse_id,status FROM order_fulfillment
                WHERE merchant_id=? AND order_id=? ORDER BY warehouse_id,id FOR UPDATE
                """,(r,n)->new Task(r.getLong(1),r.getLong(2),r.getString(3)),merchantId,orderId);

        if(existing.isEmpty()) {
            for(long warehouseId:warehouses) {
                jdbc.update("""
                        INSERT INTO order_fulfillment(merchant_id,order_id,warehouse_id,status)
                        VALUES(?,?,?,'WAITING')
                        """,merchantId,orderId,warehouseId);
                long fulfillmentId=jdbc.queryForObject("""
                        SELECT id FROM order_fulfillment
                        WHERE merchant_id=? AND order_id=? AND warehouse_id=? FOR UPDATE
                        """,Long.class,merchantId,orderId,warehouseId);
                jdbc.update("""
                        INSERT INTO order_fulfillment_item
                            (merchant_id,fulfillment_id,order_id,warehouse_id,order_item_id)
                        SELECT r.merchant_id,?,?,?,r.order_item_id
                        FROM sales_order_item_reservation r
                        WHERE r.merchant_id=? AND r.order_id=? AND r.warehouse_id=? AND r.status='DEDUCTED'
                        ORDER BY r.order_item_id
                        """,fulfillmentId,orderId,warehouseId,merchantId,orderId,warehouseId);
                jdbc.update("""
                        INSERT INTO order_fulfillment_event
                            (merchant_id,fulfillment_id,order_id,warehouse_id,actor_type,action,note)
                        VALUES(?,?,?,?, 'SYSTEM','AUTO_CREATE','微信支付核实成功，按原库存扣减仓库自动生成履约任务')
                        """,merchantId,fulfillmentId,orderId,warehouseId);
            }
            existing=jdbc.query("""
                    SELECT id,warehouse_id,status FROM order_fulfillment
                    WHERE merchant_id=? AND order_id=? ORDER BY warehouse_id,id FOR UPDATE
                    """,(r,n)->new Task(r.getLong(1),r.getLong(2),r.getString(3)),merchantId,orderId);
        }

        if(existing.size()!=warehouses.size())
            throw new IllegalStateException("已存在的仓库履约任务数量与库存分配不一致");
        for(int i=0;i<existing.size();i++) {
            Task task=existing.get(i);
            long warehouseId=warehouses.get(i);
            if(task.warehouseId()!=warehouseId)
                throw new IllegalStateException("已存在的仓库履约任务与原库存分配不一致");
            List<Long> expected=allocations.stream().filter(a->a.warehouseId()==warehouseId)
                    .map(Allocation::orderItemId).toList();
            List<Long> actual=jdbc.query("""
                    SELECT order_item_id FROM order_fulfillment_item
                    WHERE merchant_id=? AND fulfillment_id=? AND order_id=? AND warehouse_id=?
                    ORDER BY order_item_id FOR UPDATE
                    """,(r,n)->r.getLong(1),merchantId,task.id(),orderId,warehouseId);
            if(!expected.equals(actual))
                throw new IllegalStateException("仓库履约任务商品明细与已扣减库存分配不一致");
        }
        return existing.size();
    }

    private record Order(String mode,String orderStatus,String paymentStatus,String fulfillmentStatus,String reviewReason) {}
    private record Allocation(long warehouseId,long orderItemId,long skuId,long quantity) {}
    private record StockKey(long warehouseId,long skuId) {}
    private record Deduction(long warehouseId,long skuId,long onHandDelta,long reservedDelta) {}
    private record Task(long id,long warehouseId,String status) {}
}
