package com.jiejie.fahuo.app.service;

import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.system.service.OperationLogService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.LocalDateTime;
import java.util.*;

@Service
public class AdminWarehouseService {
    private static final Logger log = LoggerFactory.getLogger(AdminWarehouseService.class);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final OperationLogService logs;
    public AdminWarehouseService(JdbcTemplate jdbc,PlatformTransactionManager manager,OperationLogService logs){
        this.jdbc=jdbc;this.tx=new TransactionTemplate(manager);this.logs=logs;
        this.tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
    }
    private static final long MAX_QTY=1_000_000_000L;
    public List<Warehouse> warehouses(long m){
        return jdbc.query("""
                SELECT id,warehouse_code,warehouse_name,address,status,is_default,sort_order FROM warehouse
                WHERE merchant_id=? ORDER BY is_default DESC,sort_order,id
                """,(r,n)->new Warehouse(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),r.getInt(5),r.getBoolean(6),r.getInt(7)),m);
    }
    public Warehouse saveWarehouse(long m,Long id,long actor,WarehouseCommand c){
        if(c==null||c.code()==null||!c.code().matches("[A-Za-z0-9_-]{1,48}")||c.name()==null||c.name().isBlank()||c.name().length()>128
            ||(c.address()!=null&&c.address().length()>255)||c.status()==null||(c.status()!=0&&c.status()!=1)
            ||c.isDefault()==null||c.sortOrder()==null||c.sortOrder()<0||c.sortOrder()>100000||c.status()==0&&c.isDefault())
            throw BusinessException.badRequest("WAREHOUSE_INVALID","仓库参数无效");
        return tx.execute(s->{
            // Only changing the merchant-wide default selection needs the exclusive merchant fence.
            // Ordinary edits hold a compatible shared merchant lock plus one warehouse row lock.
            String merchantMode=c.isDefault()?"FOR UPDATE":"FOR SHARE";
            Long merchant=jdbc.query("SELECT id FROM sys_merchant WHERE id=? "+merchantMode,
                    r->r.next()?r.getLong(1):null,m);
            if(merchant==null)throw BusinessException.notFound("WAREHOUSE_NOT_FOUND","商家不存在");
            if(c.isDefault()){
                // Switching the default clears other rows, so serialize this rare global configuration change.
                var locked=WarehouseStockLocks.warehousesExclusive(jdbc,m,jdbc.queryForList(
                        "SELECT id FROM warehouse WHERE merchant_id=?",Long.class,m));
                if(id!=null&&locked.stream().noneMatch(w->w.id()==id))
                    throw BusinessException.notFound("WAREHOUSE_NOT_FOUND","仓库不存在");
            }else if(id!=null){
                lockWarehouseExclusive(m,id);
            }
            Long duplicate=jdbc.queryForObject("SELECT COUNT(*) FROM warehouse WHERE merchant_id=? AND warehouse_code=? AND (? IS NULL OR id<>?)",Long.class,m,c.code(),id,id);
            if(duplicate!=null&&duplicate>0)throw BusinessException.conflict("WAREHOUSE_CODE_EXISTS","仓库编码已存在");
            if(id!=null&&c.status()==0){
                // Current reads under warehouse lock. A paid but unshipped order also prevents deactivation.
                var stock=jdbc.query("SELECT id FROM inventory FORCE INDEX (uk_inventory_warehouse_sku) WHERE merchant_id=? AND warehouse_id=? AND (on_hand_qty>0 OR reserved_qty>0) ORDER BY sku_id FOR UPDATE",(r,n)->r.getLong(1),m,id);
                // Do not lock order rows here: checkout locks inventory and may lock warehouse rows.
                // The warehouse lock prevents new allocations; existing orders are conservatively checked.
                Long active=jdbc.queryForObject("""
                    SELECT COUNT(*) FROM sales_order o WHERE o.merchant_id=?
                    AND (o.warehouse_id=? OR EXISTS(
                        SELECT 1 FROM order_fulfillment f
                        WHERE f.merchant_id=o.merchant_id AND f.order_id=o.id AND f.warehouse_id=?
                    ))
                    AND o.order_status NOT IN ('CLOSED','COMPLETED','REFUNDED')
                    """,Long.class,m,id,id);
                Long pending=jdbc.queryForObject("""
                    SELECT COUNT(*) FROM inventory_operation WHERE merchant_id=? AND status='PENDING'
                    AND (warehouse_id=? OR target_warehouse_id=?)
                    """,Long.class,m,id,id);
                Long purchasing=jdbc.queryForObject("""
                    SELECT COUNT(*) FROM purchase_order o WHERE o.merchant_id=? AND o.warehouse_id=?
                    AND (o.status IN ('PENDING','APPROVED') OR EXISTS(SELECT 1 FROM purchase_movement p WHERE p.merchant_id=o.merchant_id AND p.order_id=o.id AND p.status='PENDING'))
                    """,Long.class,m,id);
                // V45-4 W06: a COMPLETED/REFUNDED order is excluded from the
                // active-order check above, but its pending refund-restock or
                // aftersale return still has to land back in this warehouse;
                // restock approval requires the warehouse enabled, so
                // deactivating now would strand it until re-enabled.
                Long pendingRestock=jdbc.queryForObject("""
                    SELECT COUNT(*) FROM refund_restock r JOIN sales_order o
                      ON o.merchant_id=r.merchant_id AND o.id=r.order_id
                    WHERE r.merchant_id=? AND r.status='PENDING'
                    AND (o.warehouse_id=? OR EXISTS(
                        SELECT 1 FROM order_fulfillment f
                        WHERE f.merchant_id=o.merchant_id AND f.order_id=o.id AND f.warehouse_id=?
                    ))
                    """,Long.class,m,id,id);
                Long pendingAftersale=jdbc.queryForObject("""
                    SELECT COUNT(*) FROM aftersale_case c JOIN sales_order o
                      ON o.merchant_id=c.merchant_id AND o.id=c.order_id
                    WHERE c.merchant_id=? AND c.status IN ('PENDING','ACCEPTED','RETURN_SENT','INSPECTED')
                    AND (o.warehouse_id=? OR EXISTS(
                        SELECT 1 FROM order_fulfillment f
                        WHERE f.merchant_id=o.merchant_id AND f.order_id=o.id AND f.warehouse_id=?
                    ))
                    """,Long.class,m,id,id);
                if(!stock.isEmpty()||!Objects.equals(active,0L)||!Objects.equals(pending,0L)||!Objects.equals(purchasing,0L)
                        ||!Objects.equals(pendingRestock,0L)||!Objects.equals(pendingAftersale,0L))
                    throw BusinessException.conflict("WAREHOUSE_IN_USE","存在库存、未结订单、采购单、待复核库存单或待回库售后，不能停用仓库");
            }
            if(c.isDefault())jdbc.update("UPDATE warehouse SET is_default=0 WHERE merchant_id=? AND is_default=1",m);
            long key;
            try{
                if(id==null){
                    jdbc.update("INSERT INTO warehouse(merchant_id,warehouse_code,warehouse_name,address,status,is_default,sort_order) VALUES(?,?,?,?,?,?,?)",m,c.code(),c.name().trim(),c.address(),c.status(),c.isDefault(),c.sortOrder());
                    key=Objects.requireNonNull(jdbc.queryForObject("SELECT LAST_INSERT_ID()",Long.class));
                }else{
                    jdbc.update("UPDATE warehouse SET warehouse_code=?,warehouse_name=?,address=?,status=?,is_default=?,sort_order=? WHERE merchant_id=? AND id=?",c.code(),c.name().trim(),c.address(),c.status(),c.isDefault(),c.sortOrder(),m,id);
                    key=id;
                }
            }catch(DuplicateKeyException duplicateKey){
                throw BusinessException.conflict("WAREHOUSE_CODE_EXISTS","仓库编码已存在");
            }
            logs.record(m,actor,"WAREHOUSE",id==null?"CREATE":"UPDATE","WAREHOUSE",key,"保存仓库资料",null,null);
            return warehouses(m).stream().filter(w->w.id()==key).findFirst().orElseThrow();
        });
    }
    private void lockWarehouse(long m,long id,boolean active){
        var row=WarehouseStockLocks.warehouseShared(jdbc,m,id);
        Integer status=row==null?null:row.status();
        if(status==null)throw BusinessException.notFound("WAREHOUSE_NOT_FOUND","仓库不存在");
        if(active&&status!=1)throw BusinessException.conflict("WAREHOUSE_DISABLED","仓库已停用");
    }
    private void lockWarehouseExclusive(long m,long id){
        var row=WarehouseStockLocks.warehouseExclusive(jdbc,m,id);
        if(row==null)throw BusinessException.notFound("WAREHOUSE_NOT_FOUND","仓库不存在");
    }
    public Page<SkuOption> skuOptions(long m,String rawKeyword,int page,int size){
        validatePage(page,size);
        String keyword=rawKeyword==null?"":rawKeyword.trim();
        if(keyword.length()>128)throw BusinessException.badRequest("INVENTORY_SKU_QUERY_INVALID","SKU搜索内容过长");
        String from=" FROM product_sku s JOIN product p ON p.merchant_id=s.merchant_id AND p.id=s.product_id";
        String where=" WHERE s.merchant_id=? AND s.deleted=0";
        List<Object> args=new ArrayList<>();args.add(m);
        if(!keyword.isEmpty()){
            String like="%"+keyword+"%";
            where+=" AND (s.sku_code LIKE ? OR p.product_name LIKE ? OR p.style_code LIKE ? OR COALESCE(s.color_name,'') LIKE ? OR COALESCE(s.size_name,'') LIKE ?)";
            args.add(like);args.add(like);args.add(like);args.add(like);args.add(like);
        }
        long total=count("SELECT COUNT(*)"+from+where,args);
        args.add(size);args.add((long)(page-1)*size);
        var rows=jdbc.query("""
            SELECT s.id,s.sku_code,p.product_name,p.style_code,s.color_name,s.size_name,s.status,p.status
            """+from+where+" ORDER BY p.sort_order DESC,p.id DESC,s.sort_order,s.id LIMIT ? OFFSET ?",
            (r,n)->new SkuOption(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),
                    r.getString(5),r.getString(6),r.getInt(7),r.getInt(8)),args.toArray());
        return new Page<>(rows,total);
    }
    public Page<Stock> stocks(long m,Long warehouseId,Long skuId,boolean warningOnly,int page,int size){
        validatePage(page,size);
        String from=" FROM inventory i JOIN warehouse w ON w.merchant_id=i.merchant_id AND w.id=i.warehouse_id JOIN product_sku s ON s.merchant_id=i.merchant_id AND s.id=i.sku_id JOIN product p ON p.merchant_id=s.merchant_id AND p.id=s.product_id";
        String where=" WHERE i.merchant_id=?";List<Object> args=new ArrayList<>();args.add(m);
        if(warehouseId!=null){where+=" AND i.warehouse_id=?";args.add(warehouseId);}
        if(skuId!=null){where+=" AND i.sku_id=?";args.add(skuId);}
        if(warningOnly)where+=" AND i.warning_qty IS NOT NULL AND i.on_hand_qty-i.reserved_qty<=i.warning_qty AND w.status=1";
        long total=count("SELECT COUNT(*)"+from+where,args);
        args.add(size);args.add((long)(page-1)*size);
        var rows=jdbc.query("""
            SELECT i.warehouse_id,w.warehouse_name,i.sku_id,s.sku_code,p.product_name,s.color_name,s.size_name,
                   i.on_hand_qty,i.reserved_qty,i.warning_qty,i.updated_at
            """+from+where+" ORDER BY i.warehouse_id,i.sku_id LIMIT ? OFFSET ?",
            (r,n)->new Stock(r.getLong(1),r.getString(2),r.getLong(3),r.getString(4),r.getString(5),
                    r.getString(6),r.getString(7),r.getLong(8),r.getLong(9),r.getLong(8)-r.getLong(9),
                    r.getObject(10,Long.class),r.getObject(11,LocalDateTime.class)),args.toArray());
        return new Page<>(rows,total);
    }
    public void warning(long m,long warehouse,long sku,long actor,Long qty){
        if(qty!=null&&(qty<0||qty>MAX_QTY))throw BusinessException.badRequest("INVENTORY_QTY_INVALID","预警值无效");
        tx.executeWithoutResult(s->{
            lockWarehouse(m,warehouse,true);requireSku(m,sku);
            if(jdbc.update("UPDATE inventory SET warning_qty=? WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",qty,m,warehouse,sku)!=1)
                throw BusinessException.notFound("INVENTORY_NOT_FOUND","库存记录不存在");
            logs.record(m,actor,"INVENTORY","WARNING","WAREHOUSE",warehouse,"更新SKU库存预警",null,null);
        });
    }
    public Operation submit(long m,long actor,OperationCommand c){
        if(c==null||c.requestKey()==null||!c.requestKey().matches("[A-Za-z0-9_-]{16,64}")||c.type()==null
            ||!Set.of("INBOUND","OUTBOUND","TRANSFER","STOCKTAKE").contains(c.type())||c.warehouseId()==null||c.skuId()==null
            ||c.quantity()==null||c.quantity()<0||c.quantity()>MAX_QTY||(!"STOCKTAKE".equals(c.type())&&c.quantity()==0)
            ||c.reason()==null||c.reason().isBlank()||c.reason().length()>255
            ||("TRANSFER".equals(c.type())?(c.targetWarehouseId()==null||c.targetWarehouseId().equals(c.warehouseId())):c.targetWarehouseId()!=null))
            throw BusinessException.badRequest("INVENTORY_OPERATION_INVALID","库存操作参数无效");
        return tx.execute(s->{
            // The unique request-key index arbitrates duplicate submissions; a shared merchant
            // fence is enough to keep merchant existence stable without blocking checkout.
            if(WarehouseStockLocks.merchantShared(jdbc,m)==null)
                throw BusinessException.notFound("WAREHOUSE_NOT_FOUND","商家不存在");
            Operation existing=jdbc.query(OP_SELECT+" WHERE merchant_id=? AND request_key=? FOR UPDATE",r->r.next()?mapOp(r):null,m,c.requestKey());
            if(existing!=null){
                validateSameOperation(existing,actor,c);
                return existing;
            }
            lockPair(m,c.warehouseId(),c.targetWarehouseId());requireSku(m,c.skuId());
            Balance expected=null;
            Long expectedFlowId=null;
            if("STOCKTAKE".equals(c.type())){
                expected=balance(m,c.warehouseId(),c.skuId());
                if(expected==null)throw BusinessException.notFound("INVENTORY_NOT_FOUND","盘点须针对已有库存记录");
                if(c.quantity()<expected.reserved())throw BusinessException.conflict("INVENTORY_RESERVED","盘点数量不能低于预占库存");
                expectedFlowId=lastFlowId(m,c.warehouseId(),c.skuId());
            }
            try{
                jdbc.update("""
                    INSERT INTO inventory_operation(merchant_id,request_key,operation_type,warehouse_id,target_warehouse_id,sku_id,quantity,reason,submitter_id,expected_on_hand,expected_reserved,expected_updated_at,expected_flow_id)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """,m,c.requestKey(),c.type(),c.warehouseId(),c.targetWarehouseId(),c.skuId(),c.quantity(),c.reason().trim(),actor,
                    expected==null?null:expected.onHand(),expected==null?null:expected.reserved(),expected==null?null:expected.updatedAt(),expectedFlowId);
            }catch(DuplicateKeyException duplicateKey){
                // A concurrent identical request can win after the initial non-existent-key lookup.
                Operation raced=jdbc.query(OP_SELECT+" WHERE merchant_id=? AND request_key=? FOR UPDATE",
                        r->r.next()?mapOp(r):null,m,c.requestKey());
                if(raced==null)throw duplicateKey;
                validateSameOperation(raced,actor,c);
                return raced;
            }
            long id=Objects.requireNonNull(jdbc.queryForObject("SELECT LAST_INSERT_ID()",Long.class));
            logs.record(m,actor,"INVENTORY","SUBMIT","INVENTORY_OPERATION",id,"提交库存操作",null,null);
            return requireOperation(m,id,false);
        });
    }
    public Operation review(long m,long id,long actor,boolean approve,String note){
        return review(m,id,actor,approve,note,false);
    }
    public Operation review(long m,long id,long actor,boolean approve,String note,boolean allowSelfReview){
        if(note==null||note.isBlank()||note.length()>255)throw BusinessException.badRequest("INVENTORY_NOTE_INVALID","请输入审批说明");
        return tx.execute(s->{
            WarehouseStockLocks.merchantShared(jdbc,m);
            Operation o=requireOperation(m,id,true);
            if(o.submitterId()==actor&&!allowSelfReview)throw BusinessException.forbidden("INVENTORY_SELF_REVIEW","当前账号不能审批自己提交的库存单");
            if(!"PENDING".equals(o.status())){
                if(Objects.equals(o.reviewerId(),actor)&&o.status().equals(approve?"APPROVED":"REJECTED")&&note.trim().equals(o.reviewNote()))return o;
                throw BusinessException.conflict("INVENTORY_OPERATION_STATE","库存单已处理");
            }
            if(approve){
                lockPair(m,o.warehouseId(),o.targetWarehouseId());requireSku(m,o.skuId());
                switch(o.type()){
                    case "INBOUND" -> change(m,o.warehouseId(),o.skuId(),o.quantity(),"INBOUND",o.id(),actor);
                    case "OUTBOUND" -> change(m,o.warehouseId(),o.skuId(),-o.quantity(),"OUTBOUND",o.id(),actor);
                    case "TRANSFER" -> {
                        WarehouseStockLocks.stockRows(jdbc,m,List.of(
                                new WarehouseStockLocks.StockKey(o.warehouseId(),o.skuId()),
                                new WarehouseStockLocks.StockKey(o.targetWarehouseId(),o.skuId())));
                        change(m,o.warehouseId(),o.skuId(),-o.quantity(),"TRANSFER_OUT",o.id(),actor);
                        change(m,o.targetWarehouseId(),o.skuId(),o.quantity(),"TRANSFER_IN",o.id(),actor);
                    }
                    case "STOCKTAKE" -> {
                        Balance now=balance(m,o.warehouseId(),o.skuId());
                        if(now==null||!Objects.equals(o.expectedOnHand(),now.onHand())||!Objects.equals(o.expectedReserved(),now.reserved())
                            ||!Objects.equals(o.expectedUpdatedAt(),now.updatedAt())
                            ||!Objects.equals(o.expectedFlowId(),lastFlowId(m,o.warehouseId(),o.skuId())))
                            throw BusinessException.conflict("INVENTORY_STOCKTAKE_STALE","盘点期间库存已变化，请重新盘点提交");
                        change(m,o.warehouseId(),o.skuId(),o.quantity()-now.onHand(),"ADJUST",o.id(),actor);
                    }
                    default -> throw new IllegalStateException("库存操作类型异常");
                }
            }
            jdbc.update("UPDATE inventory_operation SET status=?,reviewer_id=?,review_note=?,reviewed_at=NOW(3) WHERE merchant_id=? AND id=?",approve?"APPROVED":"REJECTED",actor,note.trim(),m,id);
            logs.record(m,actor,"INVENTORY",approve?"APPROVE":"REJECT","INVENTORY_OPERATION",id,"审批库存操作",null,null);
            return requireOperation(m,id,false);
        });
    }
    private void validateSameOperation(Operation existing,long actor,OperationCommand c){
        if(existing.submitterId()!=actor||!existing.type().equals(c.type())||existing.warehouseId()!=c.warehouseId()
                ||!Objects.equals(existing.targetWarehouseId(),c.targetWarehouseId())||existing.skuId()!=c.skuId()
                ||existing.quantity()!=c.quantity()||!existing.reason().equals(c.reason().trim()))
            throw BusinessException.conflict("INVENTORY_REQUEST_CONFLICT","请求编号已被使用");
    }
    private void lockPair(long m,long source,Long target){
        if(target==null){lockWarehouse(m,source,true);return;}
        lockWarehouse(m,Math.min(source,target),true);lockWarehouse(m,Math.max(source,target),true);
    }
    private void requireSku(long m,long sku){
        if(jdbc.query("SELECT id FROM product_sku WHERE merchant_id=? AND id=? AND deleted=0",r->r.next()?r.getLong(1):null,m,sku)==null)
            throw BusinessException.notFound("INVENTORY_SKU_NOT_FOUND","SKU不存在");
    }
    private Balance balance(long m,long warehouse,long sku){
        return WarehouseStockLocks.stock(jdbc,m,warehouse,sku,"on_hand_qty,reserved_qty,updated_at",
                r->r.next()?new Balance(r.getLong(1),r.getLong(2),r.getObject(3,LocalDateTime.class)):null);
    }
    private long lastFlowId(long m,long warehouse,long sku){
        Long id=jdbc.query("""
                SELECT id FROM inventory_txn WHERE merchant_id=? AND warehouse_id=? AND sku_id=? ORDER BY id DESC LIMIT 1 FOR UPDATE
                """,r->r.next()?r.getLong(1):null,m,warehouse,sku);
        return id==null?0L:id;
    }
    private void change(long m,long warehouse,long sku,long delta,String type,long operation,long actor){
        change(m,warehouse,sku,delta,type,"INVENTORY_OPERATION",operation,"经审批的库存操作",actor);
    }
    // Purchase calls this only in the same transaction as the locked movement approval.
    public void applyPurchaseMovement(long m,long warehouse,long sku,long delta,long movement,long actor){
        if(!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()||delta==0)
            throw new IllegalStateException("采购库存变动必须在审批事务内执行");
        lockWarehouse(m,warehouse,true);requireSku(m,sku);
        change(m,warehouse,sku,delta,delta>0?"PURCHASE_IN":"PURCHASE_RETURN","PURCHASE_MOVEMENT",movement,"经复核的采购收退货",actor);
    }
    void applyRefundRestock(long m,long warehouse,long sku,long qty,long restock,long actor){
        if(!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()||qty<=0)
            throw new IllegalStateException("退款库存恢复必须在审批事务内执行");
        lockWarehouse(m,warehouse,true);requireSku(m,sku);
        change(m,warehouse,sku,qty,"REFUND_RESTOCK","REFUND_RESTOCK",restock,"全额退款未发货商品经实物复核恢复库存",actor);
    }
    // V45-3 partial-return restock: same stock/cost path as refund restock,
    // but the inventory_txn reference is the aftersale case so repeat
    // approvals and later partial returns can net against it.
    void applyAftersaleRestock(long m,long warehouse,long sku,long qty,long caseId,long actor){
        if(!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()||qty<=0)
            throw new IllegalStateException("部分退货回库必须在资金审批事务内执行");
        lockWarehouse(m,warehouse,true);requireSku(m,sku);
        change(m,warehouse,sku,qty,"REFUND_RESTOCK","AFTERSALE_CASE",caseId,"部分退货验收可售商品回原仓",actor);
    }
    private void change(long m,long warehouse,long sku,long delta,String type,String reference,long operation,String remark,long actor){
        // Positive movements may be the first stock row for this warehouse/SKU.
        // Upsert first so concurrent first-inbound transactions serialize on the unique
        // inventory key instead of both taking a missing-row read and racing to INSERT.
        if(delta>0){
            jdbc.update("""
                INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty)
                VALUES(?,?,?,0,0)
                ON DUPLICATE KEY UPDATE id=id
                """,m,warehouse,sku);
        }
        Balance b=balance(m,warehouse,sku);
        if(b==null){
            if(delta<=0)throw BusinessException.conflict("INVENTORY_INSUFFICIENT","没有可用库存");
            throw new IllegalStateException("库存初始化后仍不存在库存记录");
        }
        long next=Math.addExact(b.onHand(),delta);
        if(next<b.reserved()||next<0||next>MAX_QTY)throw BusinessException.conflict("INVENTORY_INSUFFICIENT","库存不足、存在订单预占或超过数量上限");
        // V45-4 W08: a zero-delta stocktake approval must still leave a
        // trace (updated_at + ADJUST flow row). Returning early here left
        // the fence unchanged, so a second pending stocktake taken from
        // the same snapshot could still approve afterwards and silently
        // override the first conclusion.
        if(delta==0&&!"ADJUST".equals(type))return;
        jdbc.update("UPDATE inventory SET on_hand_qty=?,updated_at=NOW(3) WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",next,m,warehouse,sku);
        InventoryTxnAudit.record(jdbc,m,warehouse,sku,type,delta,0,reference,operation,remark,"STAFF",actor,false);
        InventoryCostAccounting.record(jdbc,m,warehouse,sku,reference,operation,type,delta);
    }
    private static final String OP_SELECT="""
        SELECT id,operation_type,warehouse_id,target_warehouse_id,sku_id,quantity,reason,status,submitter_id,reviewer_id,review_note,
               expected_on_hand,expected_reserved,expected_updated_at,created_at,reviewed_at,expected_flow_id FROM inventory_operation
        """;
    private Operation requireOperation(long m,long id,boolean lock){
        Operation o=jdbc.query(OP_SELECT+" WHERE merchant_id=? AND id=?"+(lock?" FOR UPDATE":""),r->r.next()?mapOp(r):null,m,id);
        if(o==null)throw BusinessException.notFound("INVENTORY_OPERATION_NOT_FOUND","库存单不存在");return o;
    }
    public Page<Operation> operations(long m,String status,int page,int size){
        validatePage(page,size);List<Object> args=new ArrayList<>();args.add(m);String where=" WHERE merchant_id=?";
        if(status!=null&&!status.isBlank()){
            if(!Set.of("PENDING","APPROVED","REJECTED").contains(status))throw BusinessException.badRequest("INVENTORY_QUERY_INVALID","库存单状态无效");
            where+=" AND status=?";args.add(status);
        }
        long total=count("SELECT COUNT(*) FROM inventory_operation"+where,args);args.add(size);args.add((long)(page-1)*size);
        return new Page<>(jdbc.query(OP_SELECT+where+" ORDER BY id DESC LIMIT ? OFFSET ?",(r,n)->mapOp(r),args.toArray()),total);
    }
    /**
     * V6-21 inventory patrol (read-only): verify each inventory row from a
     * baseline balance plus the summed ledger deltas.
     *
     * Baseline is the before-balance of the earliest inventory_txn row for
     * the warehouse/SKU (it captures any stock seeded before ledger
     * recording); expected = baseline + SUM(delta) over all ledger rows.
     * Merged ledger rows are safe here because their delta is the summed
     * movement and their before stays the first movement's before (V6-20);
     * after-before of a merged row is never used.
     *
     * Rows that cannot be verified are reported as UNVERIFIABLE instead of
     * guessed: stock with no ledger at all, or any ledger row with NULL
     * before/after balances (pre-V48 historical rows, or a merged row whose
     * historical before is unknowable). Ledger rows whose inventory row is
     * missing are reported as ORPHAN_LEDGER.
     *
     * Differences only alert: a WARN log line per differing row, an
     * operation-log entry when an actor runs the patrol, and the returned
     * report. Stock quantities are never auto-corrected; fixing a
     * difference stays a reviewed STOCKTAKE/ADJUST operation.
     */
    public PatrolReport inventoryPatrol(long m,long actor){
        record Raw(long warehouseId,long skuId,long onHand,long reserved,long txnCount,
                   long onHandDeltaSum,long reservedDeltaSum,long unknownBalanceCount,
                   Long firstOnHandBefore,Long firstReservedBefore){}
        List<Raw> rows=jdbc.query("""
                SELECT i.warehouse_id,i.sku_id,i.on_hand_qty,i.reserved_qty,
                       COUNT(t.id),COALESCE(SUM(t.on_hand_delta),0),
                       COALESCE(SUM(t.reserved_delta),0),
                       COALESCE(SUM(CASE WHEN t.id IS NOT NULL AND
                           (t.on_hand_before IS NULL OR t.on_hand_after IS NULL
                            OR t.reserved_before IS NULL OR t.reserved_after IS NULL)
                           THEN 1 ELSE 0 END),0),
                       (SELECT t2.on_hand_before FROM inventory_txn t2
                        WHERE t2.merchant_id=i.merchant_id AND t2.warehouse_id=i.warehouse_id
                          AND t2.sku_id=i.sku_id ORDER BY t2.id LIMIT 1),
                       (SELECT t3.reserved_before FROM inventory_txn t3
                        WHERE t3.merchant_id=i.merchant_id AND t3.warehouse_id=i.warehouse_id
                          AND t3.sku_id=i.sku_id ORDER BY t3.id LIMIT 1)
                FROM inventory i
                LEFT JOIN inventory_txn t
                  ON t.merchant_id=i.merchant_id AND t.warehouse_id=i.warehouse_id
                 AND t.sku_id=i.sku_id
                WHERE i.merchant_id=?
                GROUP BY i.warehouse_id,i.sku_id,i.on_hand_qty,i.reserved_qty
                ORDER BY i.warehouse_id,i.sku_id
                """,(r,n)->new Raw(r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4),
                        r.getLong(5),r.getLong(6),r.getLong(7),r.getLong(8),
                        r.getObject(9,Long.class),r.getObject(10,Long.class)),m);
        List<PatrolRow> problems=new ArrayList<>();
        long ok=0,diff=0,unverifiable=0;
        for(Raw row:rows){
            if(row.txnCount()==0){
                if(row.onHand()==0&&row.reserved()==0){ok++;continue;}
                unverifiable++;
                problems.add(new PatrolRow(row.warehouseId(),row.skuId(),"UNVERIFIABLE_NO_LEDGER",
                        null,null,row.onHand(),row.reserved(),null,null,row.txnCount()));
                continue;
            }
            if(row.unknownBalanceCount()>0||row.firstOnHandBefore()==null||row.firstReservedBefore()==null){
                unverifiable++;
                problems.add(new PatrolRow(row.warehouseId(),row.skuId(),"UNVERIFIABLE_HISTORICAL_BALANCE",
                        null,null,row.onHand(),row.reserved(),null,null,row.txnCount()));
                continue;
            }
            long expectedOnHand=row.firstOnHandBefore()+row.onHandDeltaSum();
            long expectedReserved=row.firstReservedBefore()+row.reservedDeltaSum();
            if(expectedOnHand==row.onHand()&&expectedReserved==row.reserved()){ok++;continue;}
            diff++;
            problems.add(new PatrolRow(row.warehouseId(),row.skuId(),"DIFF",
                    expectedOnHand,expectedReserved,row.onHand(),row.reserved(),
                    row.onHand()-expectedOnHand,row.reserved()-expectedReserved,row.txnCount()));
            log.warn("[库存巡检] 库存与流水不一致，只告警不自动改数 merchantId={} warehouseId={} skuId={} "
                            +"expectedOnHand={} actualOnHand={} expectedReserved={} actualReserved={}",
                    m,row.warehouseId(),row.skuId(),expectedOnHand,row.onHand(),
                    expectedReserved,row.reserved());
        }
        List<PatrolRow> orphans=jdbc.query("""
                SELECT t.warehouse_id,t.sku_id,COUNT(*)
                FROM inventory_txn t
                LEFT JOIN inventory i
                  ON i.merchant_id=t.merchant_id AND i.warehouse_id=t.warehouse_id
                 AND i.sku_id=t.sku_id
                WHERE t.merchant_id=? AND i.id IS NULL
                GROUP BY t.warehouse_id,t.sku_id
                ORDER BY t.warehouse_id,t.sku_id
                """,(r,n)->new PatrolRow(r.getLong(1),r.getLong(2),"ORPHAN_LEDGER",
                        null,null,null,null,null,null,r.getLong(3)),m);
        for(PatrolRow orphan:orphans){
            unverifiable++;
            problems.add(orphan);
            log.warn("[库存巡检] 流水无对应库存行，只告警不自动改数 merchantId={} warehouseId={} skuId={} txnCount={}",
                    m,orphan.warehouseId(),orphan.skuId(),orphan.txnCount());
        }
        long checked=rows.size()+orphans.size();
        log.info("[库存巡检] 完成 merchantId={} checked={} ok={} diff={} unverifiable={}",
                m,checked,ok,diff,unverifiable);
        if(actor>0&&(diff>0||unverifiable>0)){
            long diffCount=diff,unverifiableCount=unverifiable;
            tx.executeWithoutResult(s->logs.record(m,actor,"INVENTORY","PATROL_DIFF","INVENTORY",null,
                    "库存巡检差异告警：核对"+checked+"行，差异"+diffCount+"行，不可核实"
                            +unverifiableCount+"行，只告警未自动改数",null,null));
        }
        boolean truncated=problems.size()>1000;
        return new PatrolReport(checked,ok,diff,unverifiable,truncated,
                truncated?List.copyOf(problems.subList(0,1000)):List.copyOf(problems));
    }
    public Page<Flow> flows(long m,Long warehouse,Long sku,int page,int size){
        return flows(m,warehouse,sku,null,null,page,size);
    }
    // V45-6: reference filter so one order/case/operation's stock movements
    // are traceable without scanning the whole ledger (log-first principle).
    // V55: rows also carry operator and before/after balances (NULL on
    // historical rows written before V48).
    public Page<Flow> flows(long m,Long warehouse,Long sku,String referenceType,Long referenceId,int page,int size){
        validatePage(page,size);List<Object> args=new ArrayList<>();args.add(m);String where=" WHERE merchant_id=?";
        if(warehouse!=null){where+=" AND warehouse_id=?";args.add(warehouse);}
        if(sku!=null){where+=" AND sku_id=?";args.add(sku);}
        if(referenceType!=null&&!referenceType.isBlank()){
            if(!referenceType.matches("[A-Z][A-Z0-9_]{0,31}"))
                throw BusinessException.badRequest("INVENTORY_QUERY_INVALID","流水引用类型无效");
            where+=" AND reference_type=?";args.add(referenceType);
        }
        if(referenceId!=null){
            if(referenceId<=0)throw BusinessException.badRequest("INVENTORY_QUERY_INVALID","流水引用编号无效");
            where+=" AND reference_id=?";args.add(referenceId);
        }
        long total=count("SELECT COUNT(*) FROM inventory_txn"+where,args);args.add(size);args.add((long)(page-1)*size);
        return new Page<>(jdbc.query("""
            SELECT id,warehouse_id,sku_id,txn_type,on_hand_delta,reserved_delta,reference_type,reference_id,remark,created_at,
                   operator_type,operator_id,on_hand_before,on_hand_after,reserved_before,reserved_after FROM inventory_txn
            """+where+" ORDER BY id DESC LIMIT ? OFFSET ?",(r,n)->new Flow(r.getLong(1),r.getLong(2),r.getLong(3),r.getString(4),r.getLong(5),r.getLong(6),r.getString(7),r.getLong(8),r.getString(9),r.getObject(10,LocalDateTime.class),r.getString(11),r.getObject(12,Long.class),r.getObject(13,Long.class),r.getObject(14,Long.class),r.getObject(15,Long.class),r.getObject(16,Long.class)),args.toArray()),total);
    }
    private long count(String sql,List<Object> args){return Objects.requireNonNull(jdbc.queryForObject(sql,Long.class,args.toArray()));}
    private void validatePage(int page,int size){if(page<1||page>100000||size<1||size>100)throw BusinessException.badRequest("INVENTORY_PAGE_INVALID","分页参数无效");}
    private Operation mapOp(java.sql.ResultSet r)throws java.sql.SQLException{
        return new Operation(r.getLong(1),r.getString(2),r.getLong(3),r.getObject(4,Long.class),r.getLong(5),r.getLong(6),r.getString(7),r.getString(8),r.getLong(9),r.getObject(10,Long.class),r.getString(11),r.getObject(12,Long.class),r.getObject(13,Long.class),r.getObject(14,LocalDateTime.class),r.getObject(15,LocalDateTime.class),r.getObject(16,LocalDateTime.class),r.getObject(17,Long.class));
    }
    public record Warehouse(long id,String code,String name,String address,int status,boolean isDefault,int sortOrder){}
    public record WarehouseCommand(String code,String name,String address,Integer status,Boolean isDefault,Integer sortOrder){}
    public record SkuOption(long skuId,String skuCode,String productName,String styleCode,String colorName,String sizeName,int skuStatus,int productStatus){}
    public record Stock(long warehouseId,String warehouseName,long skuId,String skuCode,String productName,String colorName,String sizeName,long onHand,long reserved,long available,Long warningQty,LocalDateTime updatedAt){}
    private record Balance(long onHand,long reserved,LocalDateTime updatedAt){}
    public record OperationCommand(String requestKey,String type,Long warehouseId,Long targetWarehouseId,Long skuId,Long quantity,String reason){}
    public record Operation(long id,String type,long warehouseId,Long targetWarehouseId,long skuId,long quantity,String reason,String status,long submitterId,Long reviewerId,String reviewNote,Long expectedOnHand,Long expectedReserved,LocalDateTime expectedUpdatedAt,LocalDateTime createdAt,LocalDateTime reviewedAt,Long expectedFlowId){}
    public record Flow(long id,long warehouseId,long skuId,String type,long onHandDelta,long reservedDelta,String referenceType,long referenceId,String remark,LocalDateTime createdAt,String operatorType,Long operatorId,Long onHandBefore,Long onHandAfter,Long reservedBefore,Long reservedAfter){}
    public record Page<T>(List<T> items,long total){}
    /** V6-21 patrol result; rows lists only non-OK rows (capped at 1000). */
    public record PatrolReport(long checked,long ok,long diff,long unverifiable,
                               boolean truncated,List<PatrolRow> rows){}
    public record PatrolRow(long warehouseId,long skuId,String status,
                            Long expectedOnHand,Long expectedReserved,
                            Long actualOnHand,Long actualReserved,
                            Long onHandDiff,Long reservedDiff,long txnCount){}
}
