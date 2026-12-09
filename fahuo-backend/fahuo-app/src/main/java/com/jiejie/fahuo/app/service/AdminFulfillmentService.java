package com.jiejie.fahuo.app.service;

import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.system.service.OperationLogService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Service
public class AdminFulfillmentService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final AdminOrderService orders;
    private final OperationLogService logs;

    public AdminFulfillmentService(JdbcTemplate jdbc,PlatformTransactionManager manager,
                                   AdminOrderService orders,OperationLogService logs) {
        this.jdbc=jdbc;
        this.tx=new TransactionTemplate(manager);
        this.orders=orders;
        this.logs=logs;
    }

    private static final String SELECT="""
        SELECT f.id,f.order_id,o.order_no,f.warehouse_id,w.warehouse_name,
               o.order_status,o.payment_status,o.fulfillment_status,f.status,
               (SELECT COUNT(*) FROM order_fulfillment_item fi
                WHERE fi.merchant_id=f.merchant_id AND fi.fulfillment_id=f.id) AS item_count,
               (SELECT COALESCE(SUM(r.quantity),0) FROM order_fulfillment_item fi
                JOIN sales_order_item_reservation r
                  ON r.merchant_id=fi.merchant_id AND r.order_id=fi.order_id
                 AND r.warehouse_id=f.warehouse_id AND r.order_item_id=fi.order_item_id
                 AND r.status='DEDUCTED'
                WHERE fi.merchant_id=f.merchant_id AND fi.fulfillment_id=f.id) AS total_quantity,
               f.created_at,f.started_at,f.packed_at
        FROM order_fulfillment f
        JOIN sales_order o ON o.merchant_id=f.merchant_id AND o.id=f.order_id
        JOIN warehouse w ON w.merchant_id=f.merchant_id AND w.id=f.warehouse_id
        """;

    public Page list(long merchantId,String state,String orderNo,Long warehouseId,int page,int pageSize) {
        if(page<1||page>100000||pageSize<1||pageSize>100
                ||(orderNo!=null&&orderNo.length()>32)||(warehouseId!=null&&warehouseId<=0))
            bad("FULFILLMENT_QUERY_INVALID","筛选参数无效");
        if(state==null||state.isBlank())state="WAITING";
        if(!Set.of("WAITING","PICKING","PACKED","CANCELLED","ALL").contains(state))
            bad("FULFILLMENT_QUERY_INVALID","履约任务状态无效");
        StringBuilder where=new StringBuilder(" WHERE f.merchant_id=? AND o.fulfillment_mode='MULTI'");
        List<Object> args=new ArrayList<>();args.add(merchantId);
        if(!"ALL".equals(state)){where.append(" AND f.status=?");args.add(state);}
        if(orderNo!=null&&!orderNo.isBlank()){where.append(" AND o.order_no=?");args.add(orderNo.trim());}
        if(warehouseId!=null){where.append(" AND f.warehouse_id=?");args.add(warehouseId);}
        Long total=jdbc.queryForObject("SELECT COUNT(*) FROM order_fulfillment f JOIN sales_order o"
                +" ON o.merchant_id=f.merchant_id AND o.id=f.order_id"+where,Long.class,args.toArray());
        args.add(pageSize);args.add((long)(page-1)*pageSize);
        List<TaskRow> rows=jdbc.query(SELECT+where+" ORDER BY f.created_at DESC,f.id DESC LIMIT ? OFFSET ?",
                (r,n)->map(r),args.toArray());
        return new Page(rows,total==null?0:total,page,pageSize);
    }

    public Detail detail(long merchantId,long fulfillmentId) {
        TaskRow task=require(merchantId,fulfillmentId);
        List<TaskItem> items=items(merchantId,fulfillmentId,task.orderId(),task.warehouseId());
        List<Event> events=jdbc.query("""
                SELECT actor_type,operator_id,action,note,created_at
                FROM order_fulfillment_event
                WHERE merchant_id=? AND fulfillment_id=? ORDER BY id DESC LIMIT 200
                """,(r,n)->new Event(r.getString(1),r.getObject(2,Long.class),r.getString(3),
                r.getString(4),r.getObject(5,LocalDateTime.class)),merchantId,fulfillmentId);
        return new Detail(task,items,events);
    }

    public TaskRow startPicking(long merchantId,long fulfillmentId,long actor) {
        return tx.execute(status->{
            LockedTask locked=lockTask(merchantId,fulfillmentId);
            orders.requireMultiWarehouseFulfillable(merchantId,locked.orderNo());
            requireWarehouseExists(merchantId,locked.warehouseId());
            List<TaskItem> allocatedItems=items(merchantId,fulfillmentId,locked.orderId(),locked.warehouseId());
            assertTaskAllocation(merchantId,fulfillmentId,locked.orderId(),locked.warehouseId(),allocatedItems);
            if("PICKING".equals(locked.status())||"PACKED".equals(locked.status()))
                return require(merchantId,fulfillmentId);
            if(!"WAITING".equals(locked.status()))
                bad("FULFILLMENT_STATE","当前任务状态不能开始拣货");
            jdbc.update("""
                    UPDATE order_fulfillment SET status='PICKING',started_by=?,started_at=NOW(3)
                    WHERE merchant_id=? AND id=? AND status='WAITING'
                    """,actor,merchantId,fulfillmentId);
            event(merchantId,locked,actor,"START_PICKING","仓库开始拣货");
            logs.record(merchantId,actor,"SHIPPING","FULFILLMENT_START_PICKING",
                    "ORDER_FULFILLMENT",fulfillmentId,"多仓履约任务开始拣货",null,null);
            return require(merchantId,fulfillmentId);
        });
    }

    public TaskRow pack(long merchantId,long fulfillmentId,long actor,List<CheckItem> checks) {
        return tx.execute(status->{
            LockedTask locked=lockTask(merchantId,fulfillmentId);
            orders.requireMultiWarehouseFulfillable(merchantId,locked.orderNo());
            activeWarehouse(merchantId,locked.warehouseId());
            List<TaskItem> expected=items(merchantId,fulfillmentId,locked.orderId(),locked.warehouseId());
            assertTaskAllocation(merchantId,fulfillmentId,locked.orderId(),locked.warehouseId(),expected);
            if(!Set.of("PICKING","PACKED").contains(locked.status()))
                bad("FULFILLMENT_STATE","仅拣货中的任务可以确认打包");
            if(checks==null||checks.size()!=expected.size()||checks.size()>1000)
                bad("FULFILLMENT_CHECK_INVALID","必须核对本仓库全部商品");
            Map<Long,Integer> actual=new HashMap<>();
            for(CheckItem check:checks) {
                if(check==null||check.orderItemId()==null||check.quantity()==null||check.quantity()<=0
                        ||actual.putIfAbsent(check.orderItemId(),check.quantity())!=null)
                    bad("FULFILLMENT_CHECK_INVALID","商品或实际数量无效，不能重复提交商品");
            }
            for(TaskItem item:expected) {
                if(!Objects.equals(actual.get(item.orderItemId()),item.quantity()))
                    bad("FULFILLMENT_CHECK_INVALID","实际拣货数量与本仓库分配数量不一致");
            }
            if("PACKED".equals(locked.status()))return require(merchantId,fulfillmentId);
            jdbc.update("""
                    UPDATE order_fulfillment SET status='PACKED',packed_by=?,packed_at=NOW(3)
                    WHERE merchant_id=? AND id=? AND status='PICKING'
                    """,actor,merchantId,fulfillmentId);
            event(merchantId,locked,actor,"PACK","本仓库商品数量已逐项人工核对并打包");
            logs.record(merchantId,actor,"SHIPPING","FULFILLMENT_PACK",
                    "ORDER_FULFILLMENT",fulfillmentId,"多仓履约任务完成拣货核对及打包",null,null);
            return require(merchantId,fulfillmentId);
        });
    }

    private void assertTaskAllocation(long merchantId,long fulfillmentId,long orderId,long warehouseId,List<TaskItem> items) {
        List<Long> reservationItems=jdbc.query("""
                SELECT order_item_id FROM sales_order_item_reservation
                WHERE merchant_id=? AND order_id=? AND warehouse_id=? AND status='DEDUCTED'
                ORDER BY order_item_id FOR UPDATE
                """,(r,n)->r.getLong(1),merchantId,orderId,warehouseId);
        List<Long> taskItems=jdbc.query("""
                SELECT order_item_id FROM order_fulfillment_item
                WHERE merchant_id=? AND fulfillment_id=? AND order_id=? AND warehouse_id=?
                ORDER BY order_item_id FOR UPDATE
                """,(r,n)->r.getLong(1),merchantId,fulfillmentId,orderId,warehouseId);
        if(items.isEmpty()||!reservationItems.equals(taskItems)
                ||items.size()!=reservationItems.size()||items.stream().anyMatch(i->i.quantity()<=0))
            bad("FULFILLMENT_ALLOCATION_INVALID","本仓库履约任务商品明细与原库存扣减分配不一致");
    }

    private LockedTask lockTask(long merchantId,long fulfillmentId) {
        Long orderId=jdbc.query("""
                SELECT order_id FROM order_fulfillment
                WHERE merchant_id=? AND id=?
                """,r->r.next()?r.getLong(1):null,merchantId,fulfillmentId);
        if(orderId==null)throw BusinessException.notFound("FULFILLMENT_NOT_FOUND","仓库履约任务不存在");
        String orderNo=jdbc.query("""
                SELECT order_no FROM sales_order WHERE merchant_id=? AND id=? FOR UPDATE
                """,r->r.next()?r.getString(1):null,merchantId,orderId);
        if(orderNo==null)throw BusinessException.notFound("ORDER_NOT_FOUND","关联订单不存在");
        LockedTask task=jdbc.query("""
                SELECT id,order_id,warehouse_id,status FROM order_fulfillment
                WHERE merchant_id=? AND id=? FOR UPDATE
                """,r->r.next()?new LockedTask(r.getLong(1),r.getLong(2),r.getLong(3),r.getString(4),orderNo):null,
                merchantId,fulfillmentId);
        if(task==null||task.orderId()!=orderId)throw BusinessException.notFound("FULFILLMENT_NOT_FOUND","仓库履约任务不存在");
        return task;
    }

    private void requireWarehouseExists(long merchantId,long warehouseId) {
        Long existing=jdbc.query("""
                SELECT id FROM warehouse WHERE merchant_id=? AND id=? FOR UPDATE
                """,r->r.next()?r.getLong(1):null,merchantId,warehouseId);
        // Disabling a warehouse prevents new allocations; it must not strand
        // already-paid orders whose inventory was deducted from this warehouse.
        if(existing==null)bad("FULFILLMENT_WAREHOUSE_MISSING","原分配仓库不存在，需管理员核实履约数据");
    }

    private TaskRow require(long merchantId,long fulfillmentId) {
        TaskRow row=jdbc.query(SELECT+" WHERE f.merchant_id=? AND f.id=? AND o.fulfillment_mode='MULTI'",
                r->r.next()?map(r):null,merchantId,fulfillmentId);
        if(row==null)throw BusinessException.notFound("FULFILLMENT_NOT_FOUND","仓库履约任务不存在");
        return row;
    }

    private List<TaskItem> items(long merchantId,long fulfillmentId,long orderId,long warehouseId) {
        return jdbc.query("""
                SELECT i.id,i.product_name_snapshot,i.style_code_snapshot,i.sku_code_snapshot,
                       CAST(i.specification_snapshot AS CHAR),a.quantity
                FROM order_fulfillment_item fi
                JOIN sales_order_item i ON i.merchant_id=fi.merchant_id AND i.order_id=fi.order_id AND i.id=fi.order_item_id
                JOIN (
                    SELECT merchant_id,order_id,warehouse_id,order_item_id,SUM(quantity) AS quantity
                    FROM sales_order_item_reservation WHERE status='DEDUCTED'
                    GROUP BY merchant_id,order_id,warehouse_id,order_item_id
                ) a ON a.merchant_id=fi.merchant_id AND a.order_id=fi.order_id
                   AND a.warehouse_id=fi.warehouse_id AND a.order_item_id=fi.order_item_id
                WHERE fi.merchant_id=? AND fi.fulfillment_id=? AND fi.order_id=? AND fi.warehouse_id=?
                ORDER BY i.id
                """,(r,n)->new TaskItem(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),
                r.getString(5),r.getInt(6)),merchantId,fulfillmentId,orderId,warehouseId);
    }

    private void event(long merchantId,LockedTask task,long actor,String action,String note) {
        jdbc.update("""
                INSERT INTO order_fulfillment_event
                    (merchant_id,fulfillment_id,order_id,warehouse_id,operator_id,actor_type,action,note)
                VALUES(?,?,?,?,?,'STAFF',?,?)
                """,merchantId,task.id(),task.orderId(),task.warehouseId(),actor,action,note);
    }

    private TaskRow map(java.sql.ResultSet r)throws java.sql.SQLException {
        return new TaskRow(r.getLong("id"),r.getLong("order_id"),r.getString("order_no"),
                r.getLong("warehouse_id"),r.getString("warehouse_name"),r.getString("order_status"),
                r.getString("payment_status"),r.getString("fulfillment_status"),r.getString("status"),
                r.getLong("item_count"),r.getLong("total_quantity"),
                r.getObject("created_at",LocalDateTime.class),r.getObject("started_at",LocalDateTime.class),
                r.getObject("packed_at",LocalDateTime.class));
    }

    private void bad(String code,String message) { throw BusinessException.conflict(code,message); }

    private record LockedTask(long id,long orderId,long warehouseId,String status,String orderNo) {}
    public record TaskRow(long fulfillmentId,long orderId,String orderNo,long warehouseId,String warehouseName,
            String orderStatus,String paymentStatus,String orderFulfillmentStatus,String status,
            long itemCount,long totalQuantity,LocalDateTime createdAt,LocalDateTime startedAt,LocalDateTime packedAt) {}
    public record TaskItem(long orderItemId,String productName,String styleCode,String skuCode,
            String specification,int quantity) {}
    public record Event(String actorType,Long operatorId,String action,String note,LocalDateTime createdAt) {}
    public record CheckItem(Long orderItemId,Integer quantity) {}
    public record Detail(TaskRow task,List<TaskItem> items,List<Event> events) {}
    public record Page(List<TaskRow> items,long total,int page,int pageSize) {}
}
