package com.jiejie.fahuo.app.service;

import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.system.service.OperationLogService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Service
public class AdminFulfillmentService {
    private static final Logger log=LoggerFactory.getLogger(AdminFulfillmentService.class);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final AdminOrderService orders;
    private final OperationLogService logs;
    private final PackageWaybillService packageWaybills;

    public AdminFulfillmentService(JdbcTemplate jdbc,PlatformTransactionManager manager,
                                   AdminOrderService orders,OperationLogService logs) {
        this(jdbc,manager,orders,logs,null);
    }

    @Autowired
    public AdminFulfillmentService(JdbcTemplate jdbc,PlatformTransactionManager manager,
                                   AdminOrderService orders,OperationLogService logs,
                                   PackageWaybillService packageWaybills) {
        this.jdbc=jdbc;
        this.tx=new TransactionTemplate(manager);
        // Each statement must see the latest committed state after waiting for the order lock.
        // READ_COMMITTED avoids retaining a snapshot created by the initial task-to-order lookup.
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.orders=orders;
        this.logs=logs;
        this.packageWaybills=packageWaybills;
    }

    // Auto label runs after the packing transaction commits, sequentially per
    // package; failures are logged inside autoApplyForPackage and never fail packing.
    private void autoApplyAfterPack(long merchantId,long actor,long fulfillmentId,List<Long> packageIds) {
        if(packageWaybills==null||packageIds==null||packageIds.isEmpty())return;
        packageWaybills.autoApplyForTask(merchantId,actor,fulfillmentId,packageIds);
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
               (SELECT COUNT(*) FROM logistics_package p
                WHERE p.merchant_id=f.merchant_id AND p.fulfillment_id=f.id AND p.status<>'CANCELLED') AS package_count,
               (SELECT COUNT(*) FROM logistics_package p
                WHERE p.merchant_id=f.merchant_id AND p.fulfillment_id=f.id AND p.status IN ('PACKED','SHIPPED','SIGNED')) AS packed_package_count,
               -- P1 B2: refund/aftersale block flag so the admin UI can hide
               -- picking/packing actions while the order still reads PAID.
               -- Share price-difference refunds do not block.
               (EXISTS(SELECT 1 FROM aftersale_case c
                        WHERE c.merchant_id=o.merchant_id AND c.order_id=o.id
                          AND c.active_order_id IS NOT NULL)
                OR EXISTS(SELECT 1 FROM payment_refund r
                        JOIN payment_transaction p ON p.merchant_id=r.merchant_id AND p.id=r.payment_id
                        WHERE p.merchant_id=o.merchant_id AND p.order_id=o.id)
                OR EXISTS(SELECT 1 FROM share_payment_refund r
                        JOIN share_order so ON so.merchant_id=r.merchant_id AND so.id=r.share_order_id
                        WHERE so.merchant_id=o.merchant_id AND so.sales_order_id=o.id
                          AND r.refund_type='AFTERSALE' AND r.superseded=0)) AS fulfillment_blocked,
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
        if(!Set.of("WAITING","PICKING","PACKED","PARTIALLY_SHIPPED","SHIPPED","PARTIALLY_SIGNED","SIGNED","CANCELLED","ALL").contains(state))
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

    /**
     * Compatibility endpoint: package the complete warehouse allocation as one parcel.
     * New V40 clients should use create/update/packPackage to split a task into parcels.
     */
    public TaskRow pack(long merchantId,long fulfillmentId,long actor,List<CheckItem> checks) {
        java.util.concurrent.atomic.AtomicReference<List<Long>> autoApply=new java.util.concurrent.atomic.AtomicReference<>(List.of());
        TaskRow result=tx.execute(status->{
            LockedTask locked=lockTask(merchantId,fulfillmentId);
            orders.requireMultiWarehouseFulfillable(merchantId,locked.orderNo());
            requireWarehouseExists(merchantId,locked.warehouseId());
            List<TaskItem> expected=items(merchantId,fulfillmentId,locked.orderId(),locked.warehouseId());
            assertTaskAllocation(merchantId,fulfillmentId,locked.orderId(),locked.warehouseId(),expected);
            validateLegacyChecks(expected,checks);
            if("PACKED".equals(locked.status()))return require(merchantId,fulfillmentId);
            if(!"PICKING".equals(locked.status()))
                bad("FULFILLMENT_STATE","仅拣货中的任务可以打包");
            Integer existing=jdbc.queryForObject("""
                    SELECT COUNT(*) FROM logistics_package
                    WHERE merchant_id=? AND fulfillment_id=? AND status<>'CANCELLED'
                    """,Integer.class,merchantId,fulfillmentId);
            if(existing!=null&&existing>0)
                bad("FULFILLMENT_PACKAGE_EXISTS","已创建包裹，请逐个包裹完成打包，不能再使用整仓一键打包");

            String packageNo=nextPackageNo();
            String requestKey="legacy-api-"+java.util.UUID.randomUUID().toString().replace("-","");
            jdbc.update("""
                    INSERT INTO logistics_package
                        (merchant_id,fulfillment_id,order_id,warehouse_id,package_no,request_key,status,selection_mode)
                    VALUES(?,?,?,?,?,?,'DRAFT','AUTO')
                    """,merchantId,fulfillmentId,locked.orderId(),locked.warehouseId(),packageNo,requestKey);
            long packageId=packageId(merchantId,fulfillmentId,packageNo);
            for(TaskItem item:expected) {
                jdbc.update("""
                        INSERT INTO logistics_package_item
                            (merchant_id,fulfillment_id,package_id,order_item_id,quantity)
                        VALUES(?,?,?,?,?)
                        """,merchantId,fulfillmentId,packageId,item.orderItemId(),item.quantity());
            }
            event(merchantId,locked,actor,"PACKAGE_CREATE","兼容整仓打包接口自动创建单包裹");
            int updated=jdbc.update("""
                    UPDATE logistics_package SET status='PACKED',packed_by=?,packed_at=NOW(3)
                    WHERE merchant_id=? AND fulfillment_id=? AND id=? AND status='DRAFT'
                    """,actor,merchantId,fulfillmentId,packageId);
            if(updated!=1)
                bad("FULFILLMENT_PACKAGE_STATE_CHANGED","包裹状态已变化，打包未生效");
            event(merchantId,locked,actor,"PACKAGE_PACK","单包裹已完成数量核对及打包");
            autoApply.set(completeTaskIfAllPackagesPacked(merchantId,locked,actor));
            logs.record(merchantId,actor,"SHIPPING","FULFILLMENT_PACK",
                    "ORDER_FULFILLMENT",fulfillmentId,
                    "["+locked.orderNo()+"] 多仓履约任务以单包裹方式完成打包",null,null);
            return require(merchantId,fulfillmentId);
        });
        autoApplyAfterPack(merchantId,actor,fulfillmentId,autoApply.get());
        return result;
    }

    public PackageWorkspace packageWorkspace(long merchantId,long fulfillmentId) {
        TaskRow task=require(merchantId,fulfillmentId);
        List<TaskItem> taskItems=items(merchantId,fulfillmentId,task.orderId(),task.warehouseId());
        Map<Long,Long> assigned=packageQuantityTotals(merchantId,fulfillmentId,false);
        Map<Long,Long> packed=packageQuantityTotals(merchantId,fulfillmentId,true);

        List<PackageItem> packageItems=jdbc.query("""
                SELECT pi.package_id,i.id,i.product_name_snapshot,i.style_code_snapshot,
                       i.sku_code_snapshot,CAST(i.specification_snapshot AS CHAR),pi.quantity
                FROM logistics_package_item pi
                JOIN sales_order_item i
                  ON i.merchant_id=pi.merchant_id AND i.order_id=?
                 AND i.id=pi.order_item_id
                WHERE pi.merchant_id=? AND pi.fulfillment_id=?
                ORDER BY pi.package_id,pi.order_item_id
                """,(r,n)->new PackageItem(r.getLong(1),r.getLong(2),r.getString(3),r.getString(4),
                r.getString(5),r.getString(6),r.getLong(7)),task.orderId(),merchantId,fulfillmentId);
        Map<Long,List<PackageItem>> itemsByPackage=new HashMap<>();
        for(PackageItem item:packageItems)
            itemsByPackage.computeIfAbsent(item.packageId(),key->new ArrayList<>()).add(item);

        List<PackageRow> packages=jdbc.query("""
                SELECT p.id,p.package_no,p.status,p.weight_kg,p.created_at,p.packed_at,p.cancelled_at,
                       COUNT(pi.order_item_id) AS item_count,COALESCE(SUM(pi.quantity),0) AS total_quantity
                FROM logistics_package p
                LEFT JOIN logistics_package_item pi
                  ON pi.merchant_id=p.merchant_id AND pi.fulfillment_id=p.fulfillment_id
                 AND pi.package_id=p.id
                WHERE p.merchant_id=? AND p.fulfillment_id=?
                GROUP BY p.id,p.package_no,p.status,p.weight_kg,p.created_at,p.packed_at,p.cancelled_at
                ORDER BY p.id
                """,(r,n)->{
                    long id=r.getLong("id");
                    return new PackageRow(id,r.getString("package_no"),r.getString("status"),
                            r.getBigDecimal("weight_kg"),r.getObject("created_at",LocalDateTime.class),
                            r.getObject("packed_at",LocalDateTime.class),r.getObject("cancelled_at",LocalDateTime.class),
                            r.getLong("item_count"),r.getLong("total_quantity"),
                            itemsByPackage.getOrDefault(id,List.of()));
                },merchantId,fulfillmentId);

        List<PackageAllocation> allocations=taskItems.stream().map(item->{
            long assignedQty=assigned.getOrDefault(item.orderItemId(),0L);
            long packedQty=packed.getOrDefault(item.orderItemId(),0L);
            return new PackageAllocation(item.orderItemId(),item.productName(),item.styleCode(),item.skuCode(),
                    item.specification(),item.quantity(),assignedQty,packedQty,item.quantity()-assignedQty);
        }).toList();
        return new PackageWorkspace(allocations,packages);
    }

    public PackageWorkspace createPackage(long merchantId,long fulfillmentId,long actor,CreatePackageCommand command) {
        if(command==null||command.requestKey()==null||!command.requestKey().matches("[A-Za-z0-9_-]{16,64}"))
            bad("FULFILLMENT_PACKAGE_REQUEST_KEY","包裹创建请求编号无效");
        return tx.execute(status->{
            LockedTask locked=lockTask(merchantId,fulfillmentId);
            List<TaskItem> expected=items(merchantId,fulfillmentId,locked.orderId(),locked.warehouseId());
            assertTaskAllocation(merchantId,fulfillmentId,locked.orderId(),locked.warehouseId(),expected);
            validateWeight(command.weightKg());
            Map<Long,Long> quantities=normalizePackageItems(expected,command.items());
            IdempotentPackage existing=jdbc.query("""
                    SELECT id,package_no,status,weight_kg FROM logistics_package
                    WHERE merchant_id=? AND fulfillment_id=? AND request_key=? FOR UPDATE
                    """,r->r.next()?new IdempotentPackage(r.getLong(1),r.getString(2),r.getString(3),r.getBigDecimal(4)):null,
                    merchantId,fulfillmentId,command.requestKey());
            if(existing!=null) {
                Map<Long,Long> stored=new HashMap<>();
                for(PackageItemCommand line:packageItemCommands(merchantId,fulfillmentId,existing.id()))
                    stored.put(line.orderItemId(),line.quantity());
                boolean sameWeight=existing.weightKg()==null?command.weightKg()==null:
                        command.weightKg()!=null&&existing.weightKg().compareTo(command.weightKg())==0;
                if(!stored.equals(quantities)||!sameWeight)
                    bad("FULFILLMENT_PACKAGE_REQUEST_KEY_REUSED","包裹创建请求编号已用于不同内容");
                return packageWorkspace(merchantId,fulfillmentId);
            }
            requirePackageEditingTask(merchantId,locked);
            if(!"PICKING".equals(locked.status()))
                bad("FULFILLMENT_STATE","只有拣货中的仓库任务可以新增包裹");
            quantities=validatePackageQuantities(merchantId,fulfillmentId,expected,0L,quantities);
            String packageNo=nextPackageNo();
            jdbc.update("""
                    INSERT INTO logistics_package
                        (merchant_id,fulfillment_id,order_id,warehouse_id,package_no,request_key,status,selection_mode,weight_kg)
                    VALUES(?,?,?,?,?,?,'DRAFT','AUTO',?)
                    """,merchantId,fulfillmentId,locked.orderId(),locked.warehouseId(),packageNo,command.requestKey(),
                    command.weightKg());
            long id=packageId(merchantId,fulfillmentId,packageNo);
            insertPackageItems(merchantId,fulfillmentId,id,quantities);
            event(merchantId,locked,actor,"PACKAGE_CREATE","新增包裹 "+packageNo);
            logs.record(merchantId,actor,"SHIPPING","FULFILLMENT_PACKAGE_CREATE",
                    "LOGISTICS_PACKAGE",id,"新增仓库履约包裹 "+packageNo,null,null);
            return packageWorkspace(merchantId,fulfillmentId);
        });
    }

    public PackageWorkspace updatePackage(long merchantId,long fulfillmentId,long packageId,long actor,
                                          PackageCommand command) {
        if(command==null)
            bad("FULFILLMENT_PACKAGE_COMMAND_INVALID","包裹修改请求不能为空");
        return tx.execute(status->{
            LockedTask locked=lockTask(merchantId,fulfillmentId);
            requirePackageEditingTask(merchantId,locked);
            if(!"PICKING".equals(locked.status()))
                bad("FULFILLMENT_STATE","当前仓库任务不能修改包裹");
            PackageLock parcel=lockPackage(merchantId,fulfillmentId,packageId);
            if(!"DRAFT".equals(parcel.status()))
                bad("FULFILLMENT_PACKAGE_STATE","只有草稿包裹可以修改");
            validateWeight(command.weightKg());
            List<TaskItem> expected=items(merchantId,fulfillmentId,locked.orderId(),locked.warehouseId());
            assertTaskAllocation(merchantId,fulfillmentId,locked.orderId(),locked.warehouseId(),expected);
            List<PackageItemCommand> lines=command.items();
            Map<Long,Long> quantities=validatePackageItems(merchantId,fulfillmentId,expected,packageId,lines);
            jdbc.update("DELETE FROM logistics_package_item WHERE merchant_id=? AND fulfillment_id=? AND package_id=?",
                    merchantId,fulfillmentId,packageId);
            insertPackageItems(merchantId,fulfillmentId,packageId,quantities);
            int updated=jdbc.update("""
                    UPDATE logistics_package SET weight_kg=?
                    WHERE merchant_id=? AND fulfillment_id=? AND id=? AND status='DRAFT'
                    """,command.weightKg(),merchantId,fulfillmentId,packageId);
            if(updated!=1)
                bad("FULFILLMENT_PACKAGE_STATE_CHANGED","包裹状态已变化，修改未生效");
            event(merchantId,locked,actor,"PACKAGE_UPDATE","修改包裹 "+parcel.packageNo()+" 商品及数量");
            logs.record(merchantId,actor,"SHIPPING","FULFILLMENT_PACKAGE_UPDATE",
                    "LOGISTICS_PACKAGE",packageId,"修改仓库履约包裹 "+parcel.packageNo(),null,null);
            return packageWorkspace(merchantId,fulfillmentId);
        });
    }

    public PackageWorkspace packPackage(long merchantId,long fulfillmentId,long packageId,long actor) {
        java.util.concurrent.atomic.AtomicReference<List<Long>> autoApply=new java.util.concurrent.atomic.AtomicReference<>(List.of());
        PackageWorkspace result=tx.execute(status->{
            LockedTask locked=lockTask(merchantId,fulfillmentId);
            orders.requireMultiWarehouseFulfillable(merchantId,locked.orderNo());
            requireWarehouseExists(merchantId,locked.warehouseId());
            PackageLock parcel=lockPackage(merchantId,fulfillmentId,packageId);
            if("PACKED".equals(parcel.status()))return packageWorkspace(merchantId,fulfillmentId);
            if(!"PICKING".equals(locked.status())||!"DRAFT".equals(parcel.status()))
                bad("FULFILLMENT_PACKAGE_STATE","只有拣货中的仓库任务下的草稿包裹可以打包");
            List<TaskItem> expected=items(merchantId,fulfillmentId,locked.orderId(),locked.warehouseId());
            assertTaskAllocation(merchantId,fulfillmentId,locked.orderId(),locked.warehouseId(),expected);
            List<PackageItemCommand> lines=packageItemCommands(merchantId,fulfillmentId,packageId);
            if(lines.isEmpty())bad("FULFILLMENT_PACKAGE_EMPTY","空包裹不能完成打包");
            validatePackageItems(merchantId,fulfillmentId,expected,packageId,lines);
            int updated=jdbc.update("""
                    UPDATE logistics_package SET status='PACKED',packed_by=?,packed_at=NOW(3)
                    WHERE merchant_id=? AND fulfillment_id=? AND id=? AND status='DRAFT'
                    """,actor,merchantId,fulfillmentId,packageId);
            if(updated!=1)
                bad("FULFILLMENT_PACKAGE_STATE_CHANGED","包裹状态已变化，打包未生效");
            event(merchantId,locked,actor,"PACKAGE_PACK","包裹 "+parcel.packageNo()+" 已完成打包");
            logs.record(merchantId,actor,"SHIPPING","FULFILLMENT_PACKAGE_PACK",
                    "LOGISTICS_PACKAGE",packageId,
                    "["+locked.orderNo()+"/"+parcel.packageNo()+"] 包裹完成打包",null,null);
            autoApply.set(completeTaskIfAllPackagesPacked(merchantId,locked,actor));
            return packageWorkspace(merchantId,fulfillmentId);
        });
        autoApplyAfterPack(merchantId,actor,fulfillmentId,autoApply.get());
        return result;
    }

    public PackageWorkspace cancelPackage(long merchantId,long fulfillmentId,long packageId,long actor) {
        java.util.concurrent.atomic.AtomicReference<List<Long>> autoApply=new java.util.concurrent.atomic.AtomicReference<>(List.of());
        PackageWorkspace result=tx.execute(status->{
            LockedTask locked=lockTask(merchantId,fulfillmentId);
            PackageLock parcel=lockPackage(merchantId,fulfillmentId,packageId);
            if("CANCELLED".equals(parcel.status()))return packageWorkspace(merchantId,fulfillmentId);
            requirePackageEditingTask(merchantId,locked);
            if(!"PICKING".equals(locked.status()))
                bad("FULFILLMENT_STATE","当前仓库任务不能取消包裹");
            if(!"DRAFT".equals(parcel.status()))
                bad("FULFILLMENT_PACKAGE_STATE","只能取消尚未打包的草稿包裹");
            int updated=jdbc.update("""
                    UPDATE logistics_package SET status='CANCELLED',cancelled_by=?,cancelled_at=NOW(3)
                    WHERE merchant_id=? AND fulfillment_id=? AND id=? AND status='DRAFT'
                    """,actor,merchantId,fulfillmentId,packageId);
            if(updated!=1)
                bad("FULFILLMENT_PACKAGE_STATE_CHANGED","包裹状态已变化，取消未生效");
            event(merchantId,locked,actor,"PACKAGE_CANCEL","取消草稿包裹 "+parcel.packageNo()+"，释放商品数量分配");
            logs.record(merchantId,actor,"SHIPPING","FULFILLMENT_PACKAGE_CANCEL",
                    "LOGISTICS_PACKAGE",packageId,
                    "["+locked.orderNo()+"/"+parcel.packageNo()+"] 取消草稿包裹，释放商品数量分配",null,null);
            autoApply.set(completeTaskIfAllPackagesPacked(merchantId,locked,actor));
            return packageWorkspace(merchantId,fulfillmentId);
        });
        autoApplyAfterPack(merchantId,actor,fulfillmentId,autoApply.get());
        return result;
    }

    private void requirePackageEditingTask(long merchantId,LockedTask locked) {
        orders.requireMultiWarehouseFulfillable(merchantId,locked.orderNo());
        requireWarehouseExists(merchantId,locked.warehouseId());
    }

    private PackageLock lockPackage(long merchantId,long fulfillmentId,long packageId) {
        PackageLock parcel=jdbc.query("""
                SELECT id,package_no,status FROM logistics_package
                WHERE merchant_id=? AND fulfillment_id=? AND id=? FOR UPDATE
                """,r->r.next()?new PackageLock(r.getLong(1),r.getString(2),r.getString(3)):null,
                merchantId,fulfillmentId,packageId);
        if(parcel==null)throw BusinessException.notFound("FULFILLMENT_PACKAGE_NOT_FOUND","包裹不存在");
        return parcel;
    }

    private Map<Long,Long> normalizePackageItems(List<TaskItem> expected,List<PackageItemCommand> lines) {
        if(lines==null||lines.isEmpty()||lines.size()>1000)
            bad("FULFILLMENT_PACKAGE_ITEMS_INVALID","包裹商品明细无效");
        Set<Long> allocated=new java.util.HashSet<>();
        for(TaskItem item:expected)allocated.add(item.orderItemId());
        Map<Long,Long> requested=new HashMap<>();
        for(PackageItemCommand line:lines) {
            if(line==null||line.orderItemId()==null||line.quantity()==null||line.quantity()<=0
                    ||line.quantity()>1_000_000_000L
                    ||requested.putIfAbsent(line.orderItemId(),line.quantity())!=null)
                bad("FULFILLMENT_PACKAGE_ITEMS_INVALID","包裹商品或数量无效，商品不能重复提交");
            if(!allocated.contains(line.orderItemId()))
                bad("FULFILLMENT_PACKAGE_ITEM_SCOPE","包裹商品必须属于当前仓库履约任务");
        }
        return requested;
    }

    private Map<Long,Long> validatePackageItems(long merchantId,long fulfillmentId,List<TaskItem> expected,
                                                long excludePackageId,List<PackageItemCommand> lines) {
        Map<Long,Long> requested=normalizePackageItems(expected,lines);
        return validatePackageQuantities(merchantId,fulfillmentId,expected,excludePackageId,requested);
    }

    private Map<Long,Long> validatePackageQuantities(long merchantId,long fulfillmentId,List<TaskItem> expected,
                                                      long excludePackageId,Map<Long,Long> requested) {
        Map<Long,Long> allocated=new HashMap<>();
        for(TaskItem item:expected)allocated.put(item.orderItemId(),(long)item.quantity());
        // Use a locking/current read and deterministic row order. The task lock
        // serializes package writes for this fulfillment; READ_COMMITTED ensures any
        // non-locking reads made after waiting for the order lock also see committed state.
        List<PackageItemCommand> assignedLines=jdbc.query("""
                SELECT pi.order_item_id,pi.quantity
                FROM logistics_package_item pi
                JOIN logistics_package p
                  ON p.merchant_id=pi.merchant_id AND p.fulfillment_id=pi.fulfillment_id
                 AND p.id=pi.package_id
                WHERE pi.merchant_id=? AND pi.fulfillment_id=?
                  AND p.status<>'CANCELLED' AND p.id<>?
                ORDER BY pi.order_item_id,p.id
                FOR UPDATE
                """,(rs,n)->new PackageItemCommand(rs.getLong(1),rs.getLong(2)),
                merchantId,fulfillmentId,excludePackageId);
        Map<Long,Long> assignedElsewhere=new HashMap<>();
        for(PackageItemCommand line:assignedLines)
            assignedElsewhere.merge(line.orderItemId(),line.quantity(),Math::addExact);
        for(var entry:requested.entrySet()) {
            long other=assignedElsewhere.getOrDefault(entry.getKey(),0L);
            if(Math.addExact(other,entry.getValue())>allocated.get(entry.getKey()))
                bad("FULFILLMENT_PACKAGE_OVER_ALLOCATED","包裹商品数量超过本仓库原分配数量");
        }
        return requested;
    }

    private void insertPackageItems(long merchantId,long fulfillmentId,long packageId,Map<Long,Long> quantities) {
        for(var entry:quantities.entrySet())jdbc.update("""
                INSERT INTO logistics_package_item
                    (merchant_id,fulfillment_id,package_id,order_item_id,quantity)
                VALUES(?,?,?,?,?)
                """,merchantId,fulfillmentId,packageId,entry.getKey(),entry.getValue());
    }

    private List<PackageItemCommand> packageItemCommands(long merchantId,long fulfillmentId,long packageId) {
        return jdbc.query("""
                SELECT order_item_id,quantity FROM logistics_package_item
                WHERE merchant_id=? AND fulfillment_id=? AND package_id=? ORDER BY order_item_id
                """,(r,n)->new PackageItemCommand(r.getLong(1),r.getLong(2)),
                merchantId,fulfillmentId,packageId);
    }

    private Map<Long,Long> packageQuantityTotals(long merchantId,long fulfillmentId,boolean packedOnly) {
        String packageState=packedOnly?"p.status IN ('PACKED','SHIPPED','SIGNED')":"p.status<>'CANCELLED'";
        String sql="""
                SELECT pi.order_item_id,SUM(pi.quantity)
                FROM logistics_package_item pi
                JOIN logistics_package p
                  ON p.merchant_id=pi.merchant_id AND p.fulfillment_id=pi.fulfillment_id
                 AND p.id=pi.package_id
                WHERE pi.merchant_id=? AND pi.fulfillment_id=? AND %s
                GROUP BY pi.order_item_id
                """.formatted(packageState);
        return jdbc.query(sql,rs->{Map<Long,Long> result=new HashMap<>();while(rs.next())
            result.put(rs.getLong(1),rs.getLong(2));return result;},merchantId,fulfillmentId);
    }

    /**
     * Returns the package ids to auto-apply labels for when this call performs
     * the task PICKING -> PACKED transition; empty otherwise. Also aggregates
     * the order to PACKED once every non-cancelled task is exactly PACKED
     * (never pulls PARTIALLY_SHIPPED back: that state implies a task beyond
     * PACKED, so the all-PACKED condition cannot hold).
     */
    private List<Long> completeTaskIfAllPackagesPacked(long merchantId,LockedTask task,long actor) {
        List<TaskItem> expected=items(merchantId,task.id(),task.orderId(),task.warehouseId());
        Map<Long,Long> assigned=packageQuantityTotals(merchantId,task.id(),false);
        Map<Long,Long> packed=packageQuantityTotals(merchantId,task.id(),true);
        Integer drafts=jdbc.queryForObject("""
                SELECT COUNT(*) FROM logistics_package
                WHERE merchant_id=? AND fulfillment_id=? AND status='DRAFT'
                """,Integer.class,merchantId,task.id());
        Integer active=jdbc.queryForObject("""
                SELECT COUNT(*) FROM logistics_package
                WHERE merchant_id=? AND fulfillment_id=? AND status<>'CANCELLED'
                """,Integer.class,merchantId,task.id());
        boolean complete=!expected.isEmpty()&&drafts!=null&&drafts==0&&active!=null&&active>0
                &&expected.stream().allMatch(item->
                    assigned.getOrDefault(item.orderItemId(),0L)==item.quantity()
                    &&packed.getOrDefault(item.orderItemId(),0L)==item.quantity());
        List<Long> autoApply=List.of();
        if(complete&&"PICKING".equals(task.status())) {
            int changed=jdbc.update("""
                    UPDATE order_fulfillment SET status='PACKED',packed_by=?,packed_at=NOW(3)
                    WHERE merchant_id=? AND id=? AND status='PICKING'
                    """,actor,merchantId,task.id());
            if(changed!=1) {
                log.error("[{}] task PACKED transition matched 0 rows fulfillmentId={}",
                        task.orderNo(),task.id());
                throw new IllegalStateException("履约任务状态已变化，打包完成未生效");
            }
            event(merchantId,task,actor,"PACK","本仓库所有包裹均已打包，且商品数量完整覆盖仓库分配");
            logs.record(merchantId,actor,"SHIPPING","FULFILLMENT_ALL_PACKAGES_PACKED",
                    "ORDER_FULFILLMENT",task.id(),
                    "["+task.orderNo()+"] 本仓库全部包裹打包完成",null,null);
            log.info("[{}] fulfillment task PACKED fulfillmentId={} warehouseId={}",
                    task.orderNo(),task.id(),task.warehouseId());
            autoApply=jdbc.query("""
                    SELECT id FROM logistics_package
                    WHERE merchant_id=? AND fulfillment_id=? AND status='PACKED'
                    ORDER BY id
                    """,(r,n)->r.getLong(1),merchantId,task.id());
        }
        if(complete)aggregateOrderPacked(merchantId,task,actor);
        return autoApply;
    }

    private void aggregateOrderPacked(long merchantId,LockedTask task,long actor) {
        List<String> taskStates=jdbc.query("""
                SELECT status FROM order_fulfillment
                WHERE merchant_id=? AND order_id=? AND status<>'CANCELLED'
                ORDER BY id FOR UPDATE
                """,(r,n)->r.getString(1),merchantId,task.orderId());
        if(taskStates.isEmpty()||!taskStates.stream().allMatch("PACKED"::equals))return;
        String current=jdbc.query("""
                SELECT fulfillment_status FROM sales_order WHERE merchant_id=? AND id=? FOR UPDATE
                """,r->r.next()?r.getString(1):null,merchantId,task.orderId());
        if("PACKED".equals(current))return;
        if(!"UNFULFILLED".equals(current)) {
            log.error("[{}] all tasks PACKED but order fulfillment_status={}; not rewriting",
                    task.orderNo(),current);
            return;
        }
        int changed=jdbc.update("""
                UPDATE sales_order SET fulfillment_status='PACKED'
                WHERE merchant_id=? AND id=? AND order_status='PAID' AND fulfillment_status='UNFULFILLED'
                """,merchantId,task.orderId());
        if(changed!=1) {
            log.error("[{}] order PACKED transition matched 0 rows",task.orderNo());
            throw new IllegalStateException("订单状态已变化，打包聚合未生效");
        }
        logs.record(merchantId,actor,"SHIPPING","MULTI_ORDER_PACKED","SALES_ORDER",task.orderId(),
                "["+task.orderNo()+"] 全部仓库任务打包完成，订单进入已打包",null,null);
        log.info("[{}] order fulfillment PACKED (all warehouse tasks packed)",task.orderNo());
    }

    private void validateWeight(java.math.BigDecimal weight) {
        if(weight!=null&&(weight.signum()<=0||weight.scale()>3||weight.precision()>10))
            bad("FULFILLMENT_PACKAGE_WEIGHT_INVALID","包裹重量必须大于0，最多3位小数且不超过数据库范围");
    }

    private void validateLegacyChecks(List<TaskItem> expected,List<CheckItem> checks) {
        if(checks==null||checks.size()!=expected.size()||checks.size()>1000)
            bad("FULFILLMENT_CHECK_INVALID","必须核对本仓库全部商品");
        Map<Long,Integer> actual=new HashMap<>();
        for(CheckItem check:checks) {
            if(check==null||check.orderItemId()==null||check.quantity()==null||check.quantity()<=0
                    ||actual.putIfAbsent(check.orderItemId(),check.quantity())!=null)
                bad("FULFILLMENT_CHECK_INVALID","商品或实际数量无效，不能重复提交商品");
        }
        for(TaskItem item:expected)if(!Objects.equals(actual.get(item.orderItemId()),item.quantity()))
            bad("FULFILLMENT_CHECK_INVALID","实际拣货数量与本仓库分配数量不一致");
    }

    private String nextPackageNo() { return "PKG"+java.util.UUID.randomUUID().toString().replace("-","").toUpperCase(); }

    private long packageId(long merchantId,long fulfillmentId,String packageNo) {
        Long id=jdbc.query("""
                SELECT id FROM logistics_package
                WHERE merchant_id=? AND fulfillment_id=? AND package_no=? FOR UPDATE
                """,r->r.next()?r.getLong(1):null,merchantId,fulfillmentId,packageNo);
        if(id==null)throw new IllegalStateException("包裹创建后无法读取主键");
        return id;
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
        // Resolve immutable order identifiers without locking. READ_COMMITTED prevents
        // this lookup from pinning a snapshot while the transaction waits for the order.
        TaskLocator locator=jdbc.query("""
                SELECT f.order_id,o.order_no
                FROM order_fulfillment f
                JOIN sales_order o
                  ON o.merchant_id=f.merchant_id AND o.id=f.order_id
                WHERE f.merchant_id=? AND f.id=?
                """,r->r.next()?new TaskLocator(r.getLong("order_id"),r.getString("order_no")):null,
                merchantId,fulfillmentId);
        if(locator==null)
            throw BusinessException.notFound("FULFILLMENT_NOT_FOUND","仓库履约任务不存在");

        // Use uk_sales_order_merchant_no, the same merchant + order_no unique index
        // as AdminOrderService and AdminRefundRestockService. Locking by id first would
        // invert primary/secondary index acquisition when the shared guard later locks by order_no.
        Long lockedOrderId=SalesOrderLock.idByNumber(jdbc,merchantId,locator.orderNo());
        if(lockedOrderId==null||lockedOrderId.longValue()!=locator.orderId())
            throw new IllegalStateException("仓库履约任务关联的订单不存在或已变化");

        LockedTask task=jdbc.query("""
                SELECT id,order_id,warehouse_id,status
                FROM order_fulfillment
                WHERE merchant_id=? AND id=? AND order_id=? FOR UPDATE
                """,r->r.next()?new LockedTask(r.getLong("id"),r.getLong("order_id"),
                        r.getLong("warehouse_id"),r.getString("status"),locator.orderNo()):null,
                merchantId,fulfillmentId,locator.orderId());
        if(task==null)
            throw BusinessException.notFound("FULFILLMENT_NOT_FOUND","仓库履约任务不存在");
        return task;
    }

    private void requireWarehouseExists(long merchantId,long warehouseId) {
        var existing=WarehouseStockLocks.warehouseShared(jdbc,merchantId,warehouseId);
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
                r.getLong("item_count"),r.getLong("total_quantity"),r.getLong("package_count"),
                r.getLong("packed_package_count"),r.getBoolean("fulfillment_blocked"),
                r.getObject("created_at",LocalDateTime.class),
                r.getObject("started_at",LocalDateTime.class),r.getObject("packed_at",LocalDateTime.class));
    }

    private void bad(String code,String message) { throw BusinessException.conflict(code,message); }

    private record TaskLocator(long orderId,String orderNo) {}
    private record LockedTask(long id,long orderId,long warehouseId,String status,String orderNo) {}
    public record TaskRow(long fulfillmentId,long orderId,String orderNo,long warehouseId,String warehouseName,
            String orderStatus,String paymentStatus,String orderFulfillmentStatus,String status,
            long itemCount,long totalQuantity,long packageCount,long packedPackageCount,
            boolean fulfillmentBlocked,
            LocalDateTime createdAt,LocalDateTime startedAt,LocalDateTime packedAt) {}
    public record TaskItem(long orderItemId,String productName,String styleCode,String skuCode,
            String specification,int quantity) {}
    public record Event(String actorType,Long operatorId,String action,String note,LocalDateTime createdAt) {}
    public record CheckItem(Long orderItemId,Integer quantity) {}
    public record PackageItemCommand(Long orderItemId,Long quantity) {}
    public record CreatePackageCommand(String requestKey,List<PackageItemCommand> items,BigDecimal weightKg) {}
    public record PackageCommand(List<PackageItemCommand> items,BigDecimal weightKg) {}
    private record PackageLock(long id,String packageNo,String status) {}
    private record IdempotentPackage(long id,String packageNo,String status,BigDecimal weightKg) {}
    public record PackageItem(long packageId,long orderItemId,String productName,String styleCode,
            String skuCode,String specification,long quantity) {}
    public record PackageAllocation(long orderItemId,String productName,String styleCode,String skuCode,
            String specification,long allocatedQuantity,long assignedQuantity,long packedQuantity,long remainingQuantity) {}
    public record PackageRow(long packageId,String packageNo,String status,BigDecimal weightKg,
            LocalDateTime createdAt,LocalDateTime packedAt,LocalDateTime cancelledAt,
            long itemCount,long totalQuantity,List<PackageItem> items) {}
    public record PackageWorkspace(List<PackageAllocation> allocations,List<PackageRow> packages) {}
    public record Detail(TaskRow task,List<TaskItem> items,List<Event> events) {}
    public record Page(List<TaskRow> items,long total,int page,int pageSize) {}
}
