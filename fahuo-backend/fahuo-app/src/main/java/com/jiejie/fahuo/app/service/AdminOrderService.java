package com.jiejie.fahuo.app.service;

import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.system.service.OperationLogService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

@Service
public class AdminOrderService {
    private static final Logger log = LoggerFactory.getLogger(AdminOrderService.class);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ConsumerOrderService orders;
    private final OperationLogService logs;
    private final ConsumerPaymentService payments;
    private final ObjectMapper json = new ObjectMapper();
    @Autowired
    public AdminOrderService(JdbcTemplate jdbc,PlatformTransactionManager manager,ConsumerOrderService orders,OperationLogService logs,ConsumerPaymentService payments){
        this.jdbc=jdbc;this.tx=new TransactionTemplate(manager);this.orders=orders;this.logs=logs;this.payments=payments;
    }
    // Kept for existing service-level tests that construct this service
    // directly; the pending-payment repair scenario needs ConsumerPaymentService
    // and is only reachable through the Spring-wired constructor above.
    public AdminOrderService(JdbcTemplate jdbc,PlatformTransactionManager manager,ConsumerOrderService orders,OperationLogService logs){
        this(jdbc,manager,orders,logs,null);
    }
    private static final String SELECT="""
        SELECT o.id,o.order_no,o.customer_id,o.warehouse_id,w.warehouse_name,o.order_status,o.payment_status,o.fulfillment_status,
        o.currency,o.item_amount,o.discount_amount,o.shipping_fee,o.payable_amount,o.paid_amount,o.payment_review_reason,
        o.merchant_remark,o.created_at,o.payment_deadline_at,o.paid_at,o.closed_at,o.remark,
        ((SELECT COALESCE(SUM(r.amount),0) FROM payment_refund r JOIN payment_transaction p ON p.id=r.payment_id AND p.merchant_id=r.merchant_id
          WHERE p.merchant_id=o.merchant_id AND p.order_id=o.id AND r.status='SUCCESS')
         + (SELECT COALESCE(SUM(r.amount),0) FROM share_payment_refund r
              JOIN share_order so ON so.merchant_id=r.merchant_id AND so.id=r.share_order_id
             WHERE so.sales_order_id=o.id AND r.refund_type='AFTERSALE'
               AND r.status='SUCCESS' AND r.superseded=0)) AS refunded_amount,
        ((SELECT COUNT(*) FROM payment_refund r JOIN payment_transaction p ON p.id=r.payment_id AND p.merchant_id=r.merchant_id
          WHERE p.merchant_id=o.merchant_id AND p.order_id=o.id)
         + (SELECT COUNT(*) FROM share_payment_refund r
              JOIN share_order so ON so.merchant_id=r.merchant_id AND so.id=r.share_order_id
             WHERE so.sales_order_id=o.id AND r.superseded=0)) AS refund_count
        FROM sales_order o JOIN warehouse w ON w.merchant_id=o.merchant_id AND w.id=o.warehouse_id
        """;
    public Page list(long m,String no,String orderStatus,String paymentStatus,String fulfillmentStatus,Long warehouseId,Long customerId,LocalDate from,LocalDate to,int page,int size){
        if(page<1||page>100000||size<1||size>100||(no!=null&&no.length()>32)||(warehouseId!=null&&warehouseId<=0)||(customerId!=null&&customerId<=0)
            ||(from!=null&&to!=null&&from.isAfter(to))||(to!=null&&to.isAfter(LocalDate.of(9999,12,30))))
            throw BusinessException.badRequest("ORDER_QUERY_INVALID","订单筛选参数无效");
        StringBuilder where=new StringBuilder(" WHERE o.merchant_id=?");List<Object> args=new ArrayList<>();args.add(m);
        eq(where,args,"o.order_no",no);eq(where,args,"o.order_status",orderStatus);eq(where,args,"o.payment_status",paymentStatus);
        eq(where,args,"o.fulfillment_status",fulfillmentStatus);
        if(warehouseId!=null){where.append(" AND o.warehouse_id=?");args.add(warehouseId);}
        if(customerId!=null){where.append(" AND o.customer_id=?");args.add(customerId);}
        if(from!=null){where.append(" AND o.created_at>=?");args.add(from.atStartOfDay());}
        if(to!=null){where.append(" AND o.created_at<?");args.add(to.plusDays(1).atStartOfDay());}
        Long total=jdbc.queryForObject("SELECT COUNT(*) FROM sales_order o"+where,Long.class,args.toArray());
        args.add(size);args.add((long)(page-1)*size);
        List<Summary> rows=jdbc.query(SELECT+where+" ORDER BY o.created_at DESC,o.id DESC LIMIT ? OFFSET ?",(rs,n)->map(rs),args.toArray());
        return new Page(rows,total==null?0:total,page,size);
    }
    private void eq(StringBuilder where,List<Object> args,String column,String value){
        if(value==null||value.isBlank())return;
        if(!value.matches("[A-Za-z0-9_-]{1,32}"))throw BusinessException.badRequest("ORDER_QUERY_INVALID","订单筛选参数无效");
        where.append(" AND ").append(column).append("=?");args.add(value);
    }
    public Detail detail(long m,String no){
        return tx.execute(s->{
            Summary order=require(m,no);
            long id=order.id();
            List<Item> items=jdbc.query("""
                SELECT id,product_name_snapshot,style_code_snapshot,sku_code_snapshot,CAST(specification_snapshot AS CHAR),
                unit_price,quantity,line_amount,price_source_snapshot FROM sales_order_item WHERE merchant_id=? AND order_id=? ORDER BY id
                """,(rs,n)->new Item(rs.getLong(1),rs.getString(2),rs.getString(3),rs.getString(4),readJson(rs.getString(5)),
                rs.getBigDecimal(6),rs.getInt(7),rs.getBigDecimal(8),rs.getString(9)),m,id);
            List<Payment> payments=jdbc.query("""
                SELECT out_trade_no,attempt_no,amount,status,success_time FROM payment_transaction
                WHERE merchant_id=? AND order_id=?
                UNION ALL
                SELECT p.out_trade_no,p.attempt_no,p.amount,p.status,p.success_time
                FROM share_payment_transaction p
                JOIN share_order so ON so.merchant_id=p.merchant_id AND so.id=p.share_order_id
                WHERE p.merchant_id=? AND so.sales_order_id=?
                ORDER BY attempt_no
                """,(rs,n)->new Payment(rs.getString(1),rs.getInt(2),rs.getBigDecimal(3),rs.getString(4),rs.getObject(5,LocalDateTime.class)),m,id,m,id);
            // purpose separates refund progress display from fulfilment
            // permission: normal-channel refunds are always AFTERSALE, share
            // refunds carry their refund_type (AFTERSALE blocks fulfilment,
            // PRICE_DIFF never does, whatever the status).
            List<Refund> refunds=jdbc.query("""
                SELECT r.out_refund_no,p.out_trade_no,r.amount,r.status,r.created_at,'AFTERSALE' AS purpose
                FROM payment_refund r
                JOIN payment_transaction p ON p.id=r.payment_id AND p.merchant_id=r.merchant_id
                WHERE p.merchant_id=? AND p.order_id=?
                UNION ALL
                SELECT r.out_refund_no,p.out_trade_no,r.amount,r.status,r.created_at,r.refund_type AS purpose
                FROM share_payment_refund r
                JOIN share_payment_transaction p ON p.id=r.share_payment_id AND p.merchant_id=r.merchant_id
                JOIN share_order so ON so.merchant_id=r.merchant_id AND so.id=r.share_order_id
                WHERE r.merchant_id=? AND so.sales_order_id=? AND r.superseded=0
                ORDER BY created_at
                """,(rs,n)->new Refund(rs.getString(1),rs.getString(2),rs.getBigDecimal(3),rs.getString(4),rs.getObject(5,LocalDateTime.class),rs.getString(6)),m,id,m,id);
            String fulfillmentMode=jdbc.queryForObject(
                "SELECT fulfillment_mode FROM sales_order WHERE merchant_id=? AND id=?",String.class,m,id);
            Long taskCount=jdbc.queryForObject(
                "SELECT COUNT(*) FROM order_fulfillment WHERE merchant_id=? AND order_id=?",Long.class,m,id);
            Long deductedWarehouses=jdbc.queryForObject("""
                SELECT COUNT(DISTINCT warehouse_id) FROM sales_order_item_reservation
                WHERE merchant_id=? AND order_id=? AND status='DEDUCTED'
                """,Long.class,m,id);
            int tasks=taskCount==null?0:taskCount.intValue();
            int deducted=deductedWarehouses==null?0:deductedWarehouses.intValue();
            RegenerateAvailability regenerate=regenerateAvailability(m,order,fulfillmentMode,tasks,deducted);
            return new Detail(order,items,payments,refunds,fulfillmentBlock(m,order),fulfillmentMode,
                tasks,deducted,regenerate.available(),regenerate.reason());
        });
    }
    private record RegenerateAvailability(boolean available,String reason){}
    /**
     * P1 B2 v2: server-side verdict for the paid MULTI missing-task repair
     * button, using exactly the manual regenerate rule (regeneratePaidOrder
     * + ensureMultiWarehouseTasks): MULTI/PAID/PAID/UNFULFILLED with no
     * review reason, no active aftersale, no normal-channel refund row in
     * any status (CLOSED/FAILED included: money state must be verified by
     * hand, there is no automatic recovery), no share AFTERSALE refund
     * (share PRICE_DIFF never blocks), and no cancelled fulfilment task.
     * Available only when tasks are actually missing; a complete task set
     * needs no repair. This is a read snapshot without row locks: the
     * manual entry still re-checks under the order lock before writing, so
     * a refund landing after this read is refused there, never generated.
     * regenerateBlockReason is null exactly when regenerateAvailable.
     */
    private RegenerateAvailability regenerateAvailability(long m,Summary order,String mode,
            int taskCount,int deductedWarehouses){
        if(!"MULTI".equals(mode)||!"PAID".equals(order.orderStatus())
                ||!"PAID".equals(order.paymentStatus())||!"UNFULFILLED".equals(order.fulfillmentStatus())
                ||order.reviewReason()!=null)
            return new RegenerateAvailability(false,
                "订单当前状态不适用补生成履约任务，状态="+mode+"/"+order.orderStatus()
                +"/"+order.paymentStatus()+"/"+order.fulfillmentStatus()
                +(order.reviewReason()!=null?"/PAYMENT_REVIEW":""));
        String refundBlock=OrderFulfillmentTaskGenerator.refundBlockReason(jdbc,m,order.id(),false);
        if(refundBlock!=null)
            return new RegenerateAvailability(false,"订单"+refundBlock+"，禁止补生成履约任务");
        Long cancelled=jdbc.queryForObject("""
            SELECT COUNT(*) FROM order_fulfillment
            WHERE merchant_id=? AND order_id=? AND status='CANCELLED'
            """,Long.class,m,order.id());
        if(cancelled!=null&&cancelled>0)
            return new RegenerateAvailability(false,"订单履约任务已被取消，禁止补生成履约任务");
        if(taskCount>0&&taskCount==deductedWarehouses)
            return new RegenerateAvailability(false,"履约任务已完整，无需补生成");
        if(taskCount>0)
            return new RegenerateAvailability(false,
                "已存在的仓库履约任务数量与库存分配不一致，禁止补生成履约任务");
        if(deductedWarehouses<2)
            return new RegenerateAvailability(false,
                "多仓订单缺少已扣减库存明细，禁止补生成履约任务");
        return new RegenerateAvailability(true,null);
    }
    public JsonNode address(long m,String no,long actor){
        return tx.execute(s->{
            Summary o=require(m,no);
            String snapshot=jdbc.queryForObject("SELECT CAST(address_snapshot AS CHAR) FROM sales_order WHERE merchant_id=? AND id=?",String.class,m,o.id());
            logs.record(m,actor,"ORDER","VIEW_ADDRESS","SALES_ORDER",o.id(),"查看历史收货地址",null,null);
            return readJson(snapshot);
        });
    }
    public Summary remark(long m,String no,long actor,String note){
        if(note==null||note.length()>500)throw BusinessException.badRequest("ORDER_REMARK_INVALID","商家备注不得超过500字");
        return tx.execute(s->{
            long id=lock(m,no);
            jdbc.update("UPDATE sales_order SET merchant_remark=? WHERE merchant_id=? AND id=?",note.isBlank()?null:note.trim(),m,id);
            logs.record(m,actor,"ORDER","UPDATE_REMARK","SALES_ORDER",id,"更新商家内部备注",null,null);
            return require(m,no);
        });
    }
    public Summary close(long m,String no,long actor){
        return tx.execute(s->{
            long id=lock(m,no);
            Summary current=require(m,no);
            if("CLOSED".equals(current.orderStatus())&&"UNPAID".equals(current.paymentStatus()))return current;
            if(!orders.closeExpiredOrder(id))
                throw BusinessException.conflict("ORDER_CLOSE_BLOCKED","仅超期未付款且所有支付尝试已终止的订单可关闭，请等待微信关单核实");
            logs.record(m,actor,"ORDER","CLOSE_EXPIRED","SALES_ORDER",id,"关闭超期未付款订单",null,null);
            return require(m,no);
        });
    }
    /**
     * V47: assign an unpaid order to one specific warehouse.
     * Only PENDING_PAYMENT + UNPAID orders with intact RESERVED reservations may be
     * reassigned, and only to a warehouse that can fulfil the whole order on its own
     * (single-warehouse check via WarehouseAllocationPlanner; no cross-warehouse fallback).
     * Runs in one transaction under the canonical order lock (order -> reservation rows
     * -> warehouse shared rows -> inventory rows), the same order closeExpiredOrderInternal
     * uses. Total quantities never change. V6-15: one order item may be split
     * across warehouses (one RESERVED row per warehouse); moving every row to
     * the target with a bulk warehouse_id update collides on the V11 unique
     * key uk_order_item_reservation_scope (merchant_id, order_item_id,
     * warehouse_id). The rows of each item are therefore merged into a
     * single target row with the summed quantity and the superseded rows are
     * deleted, keeping the unique constraint. An unpaid order has no
     * fulfilment items yet; if one somehow references a reservation, the
     * assign is refused instead of breaking that reference.
     */
    public Summary assignWarehouse(long m,String no,long actor,Long targetWarehouseId){
        if(targetWarehouseId==null||targetWarehouseId<=0)
            throw BusinessException.badRequest("ORDER_WAREHOUSE_INVALID","请选择目标仓库");
        return tx.execute(s->{
            AssignOrder order=SalesOrderLock.byNumber(jdbc,m,no,
                    "id,warehouse_id,order_status,payment_status,fulfillment_status",
                    rs->rs.next()?new AssignOrder(rs.getLong(1),rs.getLong(2),rs.getString(3),rs.getString(4),rs.getString(5)):null);
            if(order==null)throw BusinessException.notFound("ORDER_NOT_FOUND","订单不存在");
            if(!"PENDING_PAYMENT".equals(order.orderStatus())||!"UNPAID".equals(order.paymentStatus())
                    ||!"UNFULFILLED".equals(order.fulfillmentStatus()))
                throw BusinessException.conflict("ORDER_ASSIGN_WAREHOUSE_BLOCKED","仅未付款订单可以指定发货仓库");
            if(!OrderReservationIntegrity.matches(jdbc,m,order.id(),"RESERVED"))
                throw BusinessException.conflict("ORDER_ASSIGN_WAREHOUSE_BLOCKED","订单库存预占不完整，无法指定仓库，请先核对预占");
            List<OrderReservationIntegrity.Aggregate> oldReservations=
                    OrderReservationIntegrity.reservedAggregates(jdbc,m,order.id());
            // V45-4 W09: assigning a MULTI order to its primary warehouse
            // must consolidate the reservations there, not silently no-op.
            // Only an order already fully reserved at the target is a no-op.
            if(targetWarehouseId==order.warehouseId()
                    &&oldReservations.stream().allMatch(r->r.warehouseId()==targetWarehouseId))
                return require(m,no);
            if(oldReservations.isEmpty())
                throw BusinessException.conflict("ORDER_ASSIGN_WAREHOUSE_BLOCKED","订单没有库存预占，无法指定仓库");
            Map<Long,Long> demand=new LinkedHashMap<>();
            for(var item:jdbc.query("""
                    SELECT sku_id,quantity FROM sales_order_item
                    WHERE merchant_id=? AND order_id=? ORDER BY id FOR UPDATE
                    """,(rs,n)->new long[]{rs.getLong(1),rs.getLong(2)},m,order.id()))
                demand.merge(item[0],item[1],Long::sum);
            // Shared-lock every warehouse and inventory row this move touches, in
            // warehouse/SKU order, before reading available stock.
            Set<Long> warehouseIds=new TreeSet<>();
            oldReservations.forEach(r->warehouseIds.add(r.warehouseId()));
            warehouseIds.add(targetWarehouseId);
            List<WarehouseStockLocks.Warehouse> warehouses=
                    WarehouseStockLocks.warehousesShared(jdbc,m,warehouseIds);
            WarehouseStockLocks.Warehouse target=warehouses.stream()
                    .filter(w->w.id()==targetWarehouseId).findFirst().orElse(null);
            if(target==null||target.status()!=1)
                throw BusinessException.badRequest("ORDER_WAREHOUSE_INVALID","目标仓库不存在或未启用");
            Set<WarehouseStockLocks.StockKey> stockKeys=new HashSet<>();
            oldReservations.forEach(r->stockKeys.add(new WarehouseStockLocks.StockKey(r.warehouseId(),r.skuId())));
            demand.keySet().forEach(sku->stockKeys.add(new WarehouseStockLocks.StockKey(targetWarehouseId,sku)));
            WarehouseStockLocks.stockRows(jdbc,m,stockKeys);
            // Available at the target warehouse, counting this order's own reservations
            // already held there (a MULTI order may already reserve part of a SKU there).
            Map<Long,Long> ownAtTarget=new HashMap<>();
            oldReservations.stream().filter(r->r.warehouseId()==targetWarehouseId)
                    .forEach(r->ownAtTarget.merge(r.skuId(),r.quantity(),Long::sum));
            List<WarehouseAllocationPlanner.Stock> targetStock=new ArrayList<>();
            for(Long sku:demand.keySet()){
                long[] row=WarehouseStockLocks.stock(jdbc,m,targetWarehouseId,sku,"on_hand_qty,reserved_qty",
                        rs->rs.next()?new long[]{rs.getLong(1),rs.getLong(2)}:null);
                long available=row==null?0L:Math.max(0L,row[0]-row[1]+ownAtTarget.getOrDefault(sku,0L));
                targetStock.add(new WarehouseAllocationPlanner.Stock(targetWarehouseId,sku,available));
            }
            WarehouseAllocationPlanner.Plan plan=WarehouseAllocationPlanner.plan(demand,targetStock);
            if(!plan.fulfillable()||!plan.singleWarehouse())
                throw BusinessException.conflict("ORDER_WAREHOUSE_STOCK","目标仓库无法满足整单全部商品，不能指定该仓库发货");
            // Release the old reservations, then reserve the same quantities at the target.
            // inventory_txn has one row per (order, warehouse, SKU, type), so repeated
            // assigns accumulate with ON DUPLICATE KEY UPDATE instead of plain INSERT.
            for(var reservation:oldReservations){
                int released=jdbc.update("""
                        UPDATE inventory SET reserved_qty=reserved_qty-?, updated_at=NOW(3)
                        WHERE merchant_id=? AND warehouse_id=? AND sku_id=? AND reserved_qty>=?
                        """,reservation.quantity(),m,reservation.warehouseId(),reservation.skuId(),reservation.quantity());
                if(released!=1)throw new IllegalStateException("指定仓库释放旧预占失败，订单ID="+order.id()+"，SKU="+reservation.skuId());
                insertInventoryTxn(m,reservation.warehouseId(),reservation.skuId(),"RELEASE",0,-reservation.quantity(),order.id(),"后台指定仓库释放旧预占",actor);
            }
            mergeReservationsToWarehouse(m,order.id(),targetWarehouseId);
            for(var allocation:plan.allocations()){
                int reserved=jdbc.update("""
                        UPDATE inventory SET reserved_qty=reserved_qty+?, updated_at=NOW(3)
                        WHERE merchant_id=? AND warehouse_id=? AND sku_id=? AND on_hand_qty-reserved_qty>=?
                        """,allocation.quantity(),m,allocation.warehouseId(),allocation.skuId(),allocation.quantity());
                if(reserved!=1)throw new IllegalStateException("指定仓库重做预占失败，订单ID="+order.id()+"，SKU="+allocation.skuId());
                insertInventoryTxn(m,allocation.warehouseId(),allocation.skuId(),"RESERVE",0,allocation.quantity(),order.id(),"后台指定仓库重新预占",actor);
            }
            jdbc.update("UPDATE sales_order SET warehouse_id=?, fulfillment_mode='SINGLE' WHERE merchant_id=? AND id=?",
                    targetWarehouseId,m,order.id());
            if(!OrderReservationIntegrity.matches(jdbc,m,order.id(),"RESERVED"))
                throw new IllegalStateException("指定仓库后预占校验失败，订单ID="+order.id());
            logs.record(m,actor,"ORDER","ASSIGN_WAREHOUSE","SALES_ORDER",order.id(),
                    "指定发货仓库："+order.warehouseId()+" → "+targetWarehouseId,null,null);
            return require(m,no);
        });
    }
    /**
     * V6-15: collapse each order item's RESERVED rows into one row at the
     * target warehouse with the summed quantity. The kept row is the one
     * already at the target when present, otherwise the first row; the
     * superseded rows are deleted first so the kept row can move without
     * colliding on uk_order_item_reservation_scope. Caller holds the order
     * lock and the reservation rows are locked FOR UPDATE here (they were
     * already locked by the integrity check in this transaction).
     */
    private void mergeReservationsToWarehouse(long m,long orderId,long targetWarehouseId){
        Long referenced=jdbc.queryForObject("""
                SELECT COUNT(*) FROM order_fulfillment_item
                WHERE merchant_id=? AND order_id=?
                """,Long.class,m,orderId);
        if(referenced!=null&&referenced>0)
            throw BusinessException.conflict("ORDER_ASSIGN_WAREHOUSE_BLOCKED",
                    "订单已生成履约任务明细，不能指定仓库，请先核对履约任务");
        record Row(long id,long itemId,long warehouseId,long quantity){}
        List<Row> rows=jdbc.query("""
                SELECT id,order_item_id,warehouse_id,quantity
                FROM sales_order_item_reservation
                WHERE merchant_id=? AND order_id=? AND status='RESERVED'
                ORDER BY order_item_id,id FOR UPDATE
                """,(rs,n)->new Row(rs.getLong(1),rs.getLong(2),rs.getLong(3),rs.getLong(4)),m,orderId);
        Map<Long,List<Row>> byItem=new LinkedHashMap<>();
        rows.forEach(r->byItem.computeIfAbsent(r.itemId(),k->new ArrayList<>()).add(r));
        for(List<Row> itemRows:byItem.values()){
            long total=itemRows.stream().mapToLong(Row::quantity).reduce(0L,Math::addExact);
            Row kept=itemRows.stream().filter(r->r.warehouseId()==targetWarehouseId)
                    .findFirst().orElse(itemRows.getFirst());
            for(Row row:itemRows){
                if(row.id()==kept.id())continue;
                int deleted=jdbc.update("""
                        DELETE FROM sales_order_item_reservation
                        WHERE merchant_id=? AND id=? AND order_id=? AND status='RESERVED'
                        """,m,row.id(),orderId);
                if(deleted!=1)throw new IllegalStateException(
                        "指定仓库合并预占删除失败，订单ID="+orderId+"，预占ID="+row.id());
            }
            int moved=jdbc.update("""
                    UPDATE sales_order_item_reservation
                    SET warehouse_id=?,quantity=?,updated_at=NOW(3)
                    WHERE merchant_id=? AND id=? AND order_id=? AND status='RESERVED'
                    """,targetWarehouseId,total,m,kept.id(),orderId);
            if(moved!=1)throw new IllegalStateException(
                    "指定仓库合并预占失败，订单ID="+orderId+"，预占ID="+kept.id());
        }
    }
    private void insertInventoryTxn(long m,long warehouseId,long skuId,String txnType,
            long onHandDelta,long reservedDelta,long orderId,String remark,long actor){
        InventoryTxnAudit.record(jdbc,m,warehouseId,skuId,txnType,onHandDelta,reservedDelta,
                "SALES_ORDER",orderId,remark,"STAFF",actor,true);
    }
    private record AssignOrder(long id,long warehouseId,String orderStatus,String paymentStatus,String fulfillmentStatus){}
    /**
     * P0-3: manual compensation entry for multi-warehouse fulfillment tasks.
     * Two scenarios are repairable here; everything else is a 409 that names
     * the current state. Every call is logged (operator, order number,
     * scenario, outcome) and audited in sys_operation_log, success and
     * failure alike, because operators work from the log.
     * Scenario PAID_REPAIR: MULTI order already PAID/PAID/UNFULFILLED with no
     * review reason — regenerate the warehouse tasks directly (idempotent).
     * Scenario PENDING_SETTLE: order still PENDING_PAYMENT with a
     * non-terminal payment attempt — re-query WeChat and re-run settlement
     * on SUCCESS, which generates the tasks inside the settlement.
     */
    public RegenerateResult regenerateFulfillmentTasks(long m,String no,long actor){
        log.info("手动补生成履约任务开始，操作人={}，订单号={}",actor,no);
        if(no==null||no.length()>32){
            log.warn("手动补生成履约任务失败，操作人={}，订单号={}，情形=参数无效，原因=订单号无效",actor,no);
            throw BusinessException.badRequest("ORDER_NO_INVALID","订单号无效");
        }
        RepairOrder order=jdbc.query("""
            SELECT id,fulfillment_mode,order_status,payment_status,fulfillment_status,payment_review_reason
            FROM sales_order WHERE merchant_id=? AND order_no=?
            """,rs->rs.next()?new RepairOrder(rs.getLong(1),rs.getString(2),rs.getString(3),
                rs.getString(4),rs.getString(5),rs.getString(6)):null,m,no);
        if(order==null){
            log.warn("手动补生成履约任务失败，操作人={}，订单号={}，情形=订单不存在，原因=订单不存在",actor,no);
            throw BusinessException.notFound("ORDER_NOT_FOUND","订单不存在");
        }
        if("MULTI".equals(order.mode())&&"PAID".equals(order.orderStatus())
                &&"PAID".equals(order.paymentStatus())&&"UNFULFILLED".equals(order.fulfillmentStatus())
                &&order.reviewReason()==null)
            return regeneratePaidOrder(m,no,actor,order.id());
        if("PENDING_PAYMENT".equals(order.orderStatus()))
            return regeneratePendingOrder(m,no,actor,order);
        String state=order.mode()+"/"+order.orderStatus()+"/"+order.paymentStatus()+"/"+order.fulfillmentStatus()
                +(order.reviewReason()!=null?"/PAYMENT_REVIEW":"");
        log.warn("手动补生成履约任务失败，操作人={}，订单号={}，情形=不适用，原因=订单当前状态不适用补生成，状态={}",
                actor,no,state);
        auditRegenerate(m,actor,order.id(),no,"不适用","失败，订单当前状态不适用补生成，状态="+state);
        throw BusinessException.conflict("FULFILLMENT_TASK_REPAIR_NOT_APPLICABLE",
                "订单当前状态不适用补生成履约任务，状态="+state);
    }
    private RegenerateResult regeneratePaidOrder(long m,String no,long actor,long orderId){
        try{
            Integer tasks=tx.execute(s->{
                RepairOrder locked=SalesOrderLock.byNumber(jdbc,m,no,
                    "id,fulfillment_mode,order_status,payment_status,fulfillment_status,payment_review_reason",
                    rs->rs.next()?new RepairOrder(rs.getLong(1),rs.getString(2),rs.getString(3),
                        rs.getString(4),rs.getString(5),rs.getString(6)):null);
                if(locked==null)throw BusinessException.notFound("ORDER_NOT_FOUND","订单不存在");
                if(!"MULTI".equals(locked.mode())||!"PAID".equals(locked.orderStatus())
                        ||!"PAID".equals(locked.paymentStatus())||!"UNFULFILLED".equals(locked.fulfillmentStatus())
                        ||locked.reviewReason()!=null)
                    throw BusinessException.conflict("FULFILLMENT_TASK_REPAIR_NOT_APPLICABLE",
                        "订单状态已变化，不再适用补生成履约任务，状态="+locked.mode()+"/"+locked.orderStatus()
                        +"/"+locked.paymentStatus()+"/"+locked.fulfillmentStatus());
                // P1 B2: re-check the latest aftersale/refund state under the
                // order lock before writing anything. A refunded/cancelled
                // order still reads PAID/UNFULFILLED until manual restock
                // closes it, so the state check above cannot see the refund.
                String refundBlock=OrderFulfillmentTaskGenerator.refundBlockReason(jdbc,m,orderId);
                if(refundBlock!=null)
                    throw BusinessException.conflict("FULFILLMENT_TASK_REPAIR_REFUNDED",
                        "订单"+refundBlock+"，禁止补生成履约任务");
                int generated=OrderFulfillmentTaskGenerator.ensureMultiWarehouseTasks(jdbc,m,orderId);
                if(generated==0)
                    throw BusinessException.conflict("FULFILLMENT_TASK_REPAIR_REFUNDED",
                        "订单履约任务已被取消或存在售后/退款，禁止补生成履约任务");
                logs.record(m,actor,"ORDER","REGENERATE_FULFILLMENT_TASKS","SALES_ORDER",orderId,
                    "手动补生成履约任务成功，订单号="+no+"，情形=已付款补生成，任务数="+generated,null,null);
                return generated;
            });
            log.info("手动补生成履约任务成功，操作人={}，订单号={}，情形=已付款补生成，任务数={}",actor,no,tasks);
            return new RegenerateResult(no,"PAID_REPAIR",tasks,"PAID");
        }catch(BusinessException e){
            log.warn("手动补生成履约任务失败，操作人={}，订单号={}，情形=已付款补生成，错误码={}，原因={}",
                    actor,no,e.getCode(),e.getMessage());
            auditRegenerate(m,actor,orderId,no,"已付款补生成","失败，错误码="+e.getCode()+"，原因="+e.getMessage());
            throw e;
        }catch(IllegalStateException e){
            log.error("手动补生成履约任务失败，操作人={}，订单号={}，情形=已付款补生成，原因={}",
                    actor,no,e.getMessage(),e);
            auditRegenerate(m,actor,orderId,no,"已付款补生成","失败，原因="+e.getMessage());
            throw BusinessException.conflict("FULFILLMENT_TASK_REPAIR_FAILED",
                    "履约任务补生成失败："+e.getMessage());
        }
    }
    private RegenerateResult regeneratePendingOrder(long m,String no,long actor,RepairOrder order){
        RepairAttempt attempt=jdbc.query("""
            SELECT out_trade_no,status FROM payment_transaction
            WHERE merchant_id=? AND order_id=? AND payment_channel='WECHAT'
            ORDER BY attempt_no DESC LIMIT 1
            """,rs->rs.next()?new RepairAttempt(rs.getString(1),rs.getString(2)):null,m,order.id());
        if(attempt==null||"CLOSED".equals(attempt.status())||"FAILED".equals(attempt.status())
                ||"SUCCESS".equals(attempt.status())){
            String attemptState=attempt==null?"无支付单":attempt.status();
            log.warn("手动补生成履约任务失败，操作人={}，订单号={}，情形=待付款查单结算，原因=最新支付单已终态或不存在，支付单状态={}",
                    actor,no,attemptState);
            auditRegenerate(m,actor,order.id(),no,"待付款查单结算",
                "失败，最新支付单已终态或不存在，支付单状态="+attemptState);
            throw BusinessException.conflict("FULFILLMENT_TASK_REPAIR_NOT_APPLICABLE",
                "订单待付款但最新支付单已终态或不存在，支付单状态="+attemptState+"，无法补生成履约任务");
        }
        if(payments==null){
            log.error("手动补生成履约任务失败，操作人={}，订单号={}，情形=待付款查单结算，原因=支付服务未注入",actor,no);
            auditRegenerate(m,actor,order.id(),no,"待付款查单结算","失败，支付服务未注入");
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"支付服务不可用，无法查单结算");
        }
        String verified;
        try{
            verified=payments.verifyExceptionPayment(m,attempt.outTradeNo());
        }catch(ResponseStatusException e){
            log.warn("手动补生成履约任务失败，操作人={}，订单号={}，情形=待付款查单结算，支付单号={}，原因={}",
                    actor,no,attempt.outTradeNo(),e.getReason());
            auditRegenerate(m,actor,order.id(),no,"待付款查单结算",
                "失败，支付单号="+attempt.outTradeNo()+"，原因="+e.getReason());
            throw e;
        }catch(RuntimeException e){
            log.error("手动补生成履约任务失败，操作人={}，订单号={}，情形=待付款查单结算，支付单号={}，原因={}",
                    actor,no,attempt.outTradeNo(),e.getMessage(),e);
            auditRegenerate(m,actor,order.id(),no,"待付款查单结算",
                "失败，支付单号="+attempt.outTradeNo()+"，原因="+e.getMessage());
            throw BusinessException.conflict("FULFILLMENT_TASK_REPAIR_FAILED",
                "微信查单结算失败："+e.getMessage());
        }
        String[] parts=verified.split(":",2);
        String tradeState=parts[0];
        String orderState=parts.length>1?parts[1]:"UNKNOWN";
        if(!"SUCCESS".equals(tradeState)){
            log.warn("手动补生成履约任务失败，操作人={}，订单号={}，情形=待付款查单结算，支付单号={}，微信状态={}，原因=微信订单尚未付款成功",
                    actor,no,attempt.outTradeNo(),tradeState);
            auditRegenerate(m,actor,order.id(),no,"待付款查单结算",
                "失败，支付单号="+attempt.outTradeNo()+"，微信状态="+tradeState+"，订单尚未付款成功");
            throw BusinessException.conflict("FULFILLMENT_TASK_REPAIR_NOT_APPLICABLE",
                "微信订单尚未付款成功，微信状态="+tradeState+"，无法补生成履约任务");
        }
        Long taskCount=jdbc.queryForObject(
            "SELECT COUNT(*) FROM order_fulfillment WHERE merchant_id=? AND order_id=?",Long.class,m,order.id());
        int tasks=taskCount==null?0:taskCount.intValue();
        auditRegenerate(m,actor,order.id(),no,"待付款查单结算",
            "成功，支付单号="+attempt.outTradeNo()+"，订单状态="+orderState+"，任务数="+tasks);
        log.info("手动补生成履约任务成功，操作人={}，订单号={}，情形=待付款查单结算，支付单号={}，订单状态={}，任务数={}",
                actor,no,attempt.outTradeNo(),orderState,tasks);
        return new RegenerateResult(no,"PENDING_SETTLE",tasks,orderState);
    }
    // Failure audit runs in its own transaction: the repair transaction has
    // already rolled back, and the audit row must survive it. An audit-write
    // failure is itself logged and never masks the original outcome.
    private void auditRegenerate(long m,long actor,long orderId,String no,String scenario,String outcome){
        try{
            tx.executeWithoutResult(s->logs.record(m,actor,"ORDER","REGENERATE_FULFILLMENT_TASKS",
                "SALES_ORDER",orderId,"手动补生成履约任务"+outcome+"，订单号="+no+"，情形="+scenario,null,null));
        }catch(RuntimeException auditFailure){
            log.error("手动补生成履约任务审计日志写入失败，操作人={}，订单号={}，情形={}，原因={}",
                    actor,no,scenario,auditFailure.getMessage(),auditFailure);
        }
    }
    private record RepairOrder(long id,String mode,String orderStatus,String paymentStatus,
            String fulfillmentStatus,String reviewReason){}
    private record RepairAttempt(String outTradeNo,String status){}

    // This is a reusable guard, not a shipment reservation. Future shipment mutations
    // must invoke it inside the same order-locking transaction as their state change.
    public void requireFulfillable(long m,String no){
        requireFulfillableMode(m,no,"SINGLE");
    }
    public void requireMultiWarehouseFulfillable(long m,String no){
        requireFulfillableMode(m,no,"MULTI");
    }
    private void requireFulfillableMode(long m,String no,String expectedMode){
        if(!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("履约校验必须在业务事务内调用");
        long id=lock(m,no);
        // Current locking reads are mandatory even if the caller previously opened
        // a repeatable-read snapshot. Refund creation and payment settlement also lock the order first.
        GuardOrder o=SalesOrderLock.byNumber(jdbc,m,no,
                "order_status,payment_status,fulfillment_status,paid_amount,payable_amount,payment_review_reason,warehouse_id,fulfillment_mode",
                rs->rs.next()?new GuardOrder(rs.getString(1),rs.getString(2),rs.getString(3),rs.getBigDecimal(4),rs.getBigDecimal(5),rs.getString(6),rs.getLong(7),rs.getString(8)):null);
        // P0-4: MULTI orders advance UNFULFILLED -> PACKED -> PARTIALLY_SHIPPED while
        // remaining warehouses still pack/label/ship, so the MULTI guard must accept
        // those states (order_status stays PAID until every task ships). SINGLE orders
        // never write PACKED/PARTIALLY_SHIPPED and keep the strict UNFULFILLED gate.
        boolean fulfillmentOk=o!=null&&("MULTI".equals(expectedMode)
            ?java.util.Set.of("UNFULFILLED","PACKED","PARTIALLY_SHIPPED").contains(o.fulfillmentStatus())
            :"UNFULFILLED".equals(o.fulfillmentStatus()));
        if(o==null||!"PAID".equals(o.orderStatus())||!"PAID".equals(o.paymentStatus())||!fulfillmentOk
            ||o.paid().compareTo(o.payable())!=0||o.payable().signum()<=0||o.reason()!=null)blocked("订单、支付或履约状态不允许发货");
        if(!expectedMode.equals(o.fulfillmentMode()))blocked("订单履约模式与当前发货入口不匹配");
        if(!jdbc.query("SELECT id FROM aftersale_case WHERE merchant_id=? AND order_id=? AND active_order_id IS NOT NULL FOR UPDATE",(rs,n)->rs.getLong(1),m,id).isEmpty())
            blocked("存在有效售后申请，禁止发货");
        // P1 B2: a share AFTERSALE refund blocks shipment on either funding
        // channel. Price-difference/reject/duplicate share refunds do not:
        // sharePrepaidCovers already nets them against the payable.
        if(!jdbc.query("""
                SELECT r.id FROM share_payment_refund r
                JOIN share_order so ON so.merchant_id=r.merchant_id AND so.id=r.share_order_id
                WHERE so.merchant_id=? AND so.sales_order_id=?
                  AND r.refund_type='AFTERSALE' AND r.superseded=0 FOR UPDATE OF r
                """,(rs,n)->rs.getLong(1),m,id).isEmpty())
            blocked("存在分享售后退款，需核实售后后才能发货");
        List<GuardPayment> ps=jdbc.query("""
                SELECT id,status,amount FROM payment_transaction WHERE merchant_id=? AND order_id=? ORDER BY id FOR UPDATE
                """,(rs,n)->new GuardPayment(rs.getLong(1),rs.getString(2),rs.getBigDecimal(3)),m,id);
        // V52 share pay-first orders are born PAID with the money in
        // share_payment_transaction (no sales order existed at prepay
        // time), so they legitimately have no payment_transaction row;
        // verify the share prepayments cover the payable instead.
        boolean paymentOk=ps.isEmpty()
            ? sharePrepaidCovers(m,id,o.payable())
            : ps.stream().filter(p->"SUCCESS".equals(p.status())&&p.amount().compareTo(o.payable())==0).count()==1
                &&ps.stream().filter(p->!"CLOSED".equals(p.status())&&!"FAILED".equals(p.status())).count()==1;
        if(!paymentOk)
            blocked("支付交易存在不确定或重复收款");
        for(GuardPayment p:ps){
            if(!jdbc.query("SELECT id FROM payment_refund WHERE merchant_id=? AND payment_id=? FOR UPDATE",(rs,n)->rs.getLong(1),m,p.id()).isEmpty())
                blocked("存在退款记录，需核实售后后才能发货");
        }
        if(!OrderReservationIntegrity.matches(jdbc,m,id,"DEDUCTED"))
            blocked("订单商品与仓库库存扣减明细不完整或不一致");
    }
    /**
     * V52 share pay-first fulfilment gate: the linked share order must be
     * PAID and its successful prepayments, net of queued/executed refunds
     * (review lowered the total), must exactly cover the sales-order
     * payable, with no unresolved payment attempt or abnormal refund.
     */
    private boolean sharePrepaidCovers(long m,long orderId,BigDecimal payable){
        Long shareOrderId=jdbc.query("""
                SELECT id FROM share_order
                WHERE merchant_id=? AND sales_order_id=? AND status='PAID'
                """,rs->rs.next()?rs.getLong(1):null,m,orderId);
        if(shareOrderId==null)return false;
        BigDecimal paid=jdbc.queryForObject("""
                SELECT COALESCE(SUM(amount),0) FROM share_payment_transaction
                WHERE merchant_id=? AND share_order_id=? AND status='SUCCESS'
                """,BigDecimal.class,m,shareOrderId);
        BigDecimal refunded=jdbc.queryForObject("""
                SELECT COALESCE(SUM(amount),0) FROM share_payment_refund
                WHERE merchant_id=? AND share_order_id=? AND superseded=0
                """,BigDecimal.class,m,shareOrderId);
        Long uncertain=jdbc.queryForObject("""
                SELECT (SELECT COUNT(*) FROM share_payment_transaction
                          WHERE merchant_id=? AND share_order_id=?
                            AND status IN ('CREATING','PREPAY','UNKNOWN'))
                     + (SELECT COUNT(*) FROM share_payment_refund
                          WHERE merchant_id=? AND share_order_id=? AND superseded=0
                            AND (status IN ('ABNORMAL','CLOSED') OR manual_required=1))
                """,Long.class,m,shareOrderId,m,shareOrderId);
        return paid!=null&&refunded!=null&&Objects.equals(uncertain,0L)
            &&paid.subtract(refunded).compareTo(payable)==0;
    }
    private void blocked(String reason){throw BusinessException.conflict("ORDER_FULFILLMENT_BLOCKED",reason);}
    private record GuardOrder(String orderStatus,String paymentStatus,String fulfillmentStatus,BigDecimal paid,BigDecimal payable,String reason,long warehouseId,String fulfillmentMode){}
    private record GuardPayment(long id,String status,BigDecimal amount){}
    private String fulfillmentBlock(long m,Summary o){
        if(!"PAID".equals(o.orderStatus())||!"PAID".equals(o.paymentStatus())||!"UNFULFILLED".equals(o.fulfillmentStatus())
            ||o.paidAmount().compareTo(o.payableAmount())!=0||o.payableAmount().signum()<=0||o.reviewReason()!=null)
            return "订单、支付或履约状态不允许发货";
        String mode=jdbc.queryForObject("SELECT fulfillment_mode FROM sales_order WHERE merchant_id=? AND id=?",String.class,m,o.id());
        if(!"SINGLE".equals(mode))return "多仓订单须通过包裹级履约流程，禁止使用旧单仓发货入口";
        if(!jdbc.query("SELECT id FROM aftersale_case WHERE merchant_id=? AND order_id=? AND active_order_id IS NOT NULL",(rs,n)->rs.getLong(1),m,o.id()).isEmpty())return "存在有效售后申请，禁止发货";
        // P1 B2: refund_count also counts share price-difference refunds,
        // which must not block shipment (the guard nets them against the
        // payable). Only a normal-channel refund row or a share AFTERSALE
        // refund blocks, matching requireFulfillableMode.
        if(!jdbc.query("""
                SELECT r.id FROM payment_refund r
                JOIN payment_transaction p ON p.merchant_id=r.merchant_id AND p.id=r.payment_id
                WHERE p.merchant_id=? AND p.order_id=? LIMIT 1
                """,(rs,n)->rs.getLong(1),m,o.id()).isEmpty()
            ||!jdbc.query("""
                SELECT r.id FROM share_payment_refund r
                JOIN share_order so ON so.merchant_id=r.merchant_id AND so.id=r.share_order_id
                WHERE so.merchant_id=? AND so.sales_order_id=?
                  AND r.refund_type='AFTERSALE' AND r.superseded=0 LIMIT 1
                """,(rs,n)->rs.getLong(1),m,o.id()).isEmpty())
            return "存在退款记录，需核实售后后才能发货";
        Long success=jdbc.queryForObject("SELECT COUNT(*) FROM payment_transaction WHERE merchant_id=? AND order_id=? AND status='SUCCESS' AND amount=?",Long.class,m,o.id(),o.payableAmount());
        Long unsafe=jdbc.queryForObject("SELECT COUNT(*) FROM payment_transaction WHERE merchant_id=? AND order_id=? AND status NOT IN ('CLOSED','FAILED')",Long.class,m,o.id());
        // V52 share pay-first: no payment_transaction row, verify share prepayments.
        boolean paymentOk=Objects.equals(unsafe,0L)
            ? sharePrepaidCovers(m,o.id(),o.payableAmount())
            : Objects.equals(success,1L)&&Objects.equals(unsafe,1L);
        if(!paymentOk)return "支付交易存在不确定或重复收款";
        Long mismatch=jdbc.queryForObject("""
                SELECT COUNT(*) FROM sales_order_item i WHERE i.merchant_id=? AND i.order_id=?
                AND (SELECT COALESCE(SUM(r.quantity),0) FROM sales_order_item_reservation r
                     WHERE r.merchant_id=i.merchant_id AND r.order_id=i.order_id AND r.order_item_id=i.id AND r.status='DEDUCTED'
                       AND r.sku_id=i.sku_id AND r.warehouse_id=?)<>i.quantity
                """,Long.class,m,o.id(),o.warehouseId());
        Long items=jdbc.queryForObject("SELECT COUNT(*) FROM sales_order_item WHERE merchant_id=? AND order_id=?",Long.class,m,o.id());
        Long bad=jdbc.queryForObject("""
                SELECT COUNT(*) FROM sales_order_item_reservation r LEFT JOIN sales_order_item i
                ON i.merchant_id=r.merchant_id AND i.order_id=r.order_id AND i.id=r.order_item_id
                WHERE r.merchant_id=? AND r.order_id=? AND (i.id IS NULL OR r.sku_id<>i.sku_id OR r.warehouse_id<>? OR r.status<>'DEDUCTED')
                """,Long.class,m,o.id(),o.warehouseId());
        if(items==null||items==0||!Objects.equals(mismatch,0L)||!Objects.equals(bad,0L))return "库存扣减记录不完整";
        return null;
    }
    private long lock(long m,String no){
        Long id=SalesOrderLock.idByNumber(jdbc,m,no);
        if(id==null)throw BusinessException.notFound("ORDER_NOT_FOUND","订单不存在");return id;
    }
    private Summary require(long m,String no){
        if(no==null||no.length()>32)throw BusinessException.badRequest("ORDER_NO_INVALID","订单号无效");
        Summary v=jdbc.query(SELECT+" WHERE o.merchant_id=? AND o.order_no=?",rs->rs.next()?map(rs):null,m,no);
        if(v==null)throw BusinessException.notFound("ORDER_NOT_FOUND","订单不存在");return v;
    }
    private JsonNode readJson(String v){try{return json.readTree(v);}catch(Exception e){throw new IllegalStateException("订单快照无法解析");}}
    private Summary map(java.sql.ResultSet r)throws java.sql.SQLException{
        return new Summary(r.getLong("id"),r.getString("order_no"),r.getLong("customer_id"),r.getLong("warehouse_id"),r.getString("warehouse_name"),
                r.getString("order_status"),r.getString("payment_status"),r.getString("fulfillment_status"),r.getString("currency"),
                r.getBigDecimal("item_amount"),r.getBigDecimal("discount_amount"),r.getBigDecimal("shipping_fee"),r.getBigDecimal("payable_amount"),
                r.getBigDecimal("paid_amount"),r.getBigDecimal("refunded_amount"),r.getLong("refund_count"),r.getString("payment_review_reason"),
                r.getString("merchant_remark"),r.getString("remark"),r.getObject("created_at",LocalDateTime.class),r.getObject("payment_deadline_at",LocalDateTime.class),
                r.getObject("paid_at",LocalDateTime.class),r.getObject("closed_at",LocalDateTime.class));
    }
    public record Summary(long id,String orderNo,long customerId,long warehouseId,String warehouseName,String orderStatus,String paymentStatus,String fulfillmentStatus,
            String currency,BigDecimal itemAmount,BigDecimal discountAmount,BigDecimal shippingFee,BigDecimal payableAmount,BigDecimal paidAmount,BigDecimal refundedAmount,
            long refundCount,String reviewReason,String merchantRemark,String customerRemark,LocalDateTime createdAt,LocalDateTime paymentDeadlineAt,LocalDateTime paidAt,LocalDateTime closedAt){}
    public record Page(List<Summary> items,long total,int page,int pageSize){}
    public record Item(long id,String productName,String styleCode,String skuCode,JsonNode specification,BigDecimal unitPrice,int quantity,BigDecimal lineAmount,String priceSource){}
    public record Payment(String outTradeNo,int attemptNo,BigDecimal amount,String status,LocalDateTime successTime){}
    public record Refund(String outRefundNo,String outTradeNo,BigDecimal amount,String status,LocalDateTime createdAt,String purpose){}
    public record Detail(Summary order,List<Item> items,List<Payment> payments,List<Refund> refunds,String fulfillmentBlockReason,
            String fulfillmentMode,int fulfillmentTaskCount,int deductedWarehouseCount,
            boolean regenerateAvailable,String regenerateBlockReason){}
    public record RegenerateResult(String orderNo,String scenario,int taskCount,String orderStatus){}
}
