package com.jiejie.fahuo.app.service;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.system.service.OperationLogService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;

@Service
public class AdminRefundRestockService {
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(AdminRefundRestockService.class);
    private final JdbcTemplate jdbc;private final TransactionTemplate tx;private final AdminWarehouseService warehouse;private final OperationLogService logs;
    public AdminRefundRestockService(JdbcTemplate jdbc,PlatformTransactionManager manager,AdminWarehouseService warehouse,OperationLogService logs){
        this.jdbc=jdbc;
        this.tx=new TransactionTemplate(manager);
        // The request-key lookup may precede the order lock. READ_COMMITTED prevents that
        // lookup from pinning a stale REPEATABLE READ snapshot while waiting for the order.
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.warehouse=warehouse;
        this.logs=logs;
    }
    private static final String SELECT="""
        SELECT r.id,r.order_id,o.order_no,r.reason,r.status,r.created_by,r.reviewed_by,r.review_note,r.created_at
        FROM refund_restock r JOIN sales_order o ON o.merchant_id=r.merchant_id AND o.id=r.order_id
        """;
    // V55: a case's refund is fully successful on either channel — the single
    // payment_refund row, or every live AFTERSALE share leg.
    private static final String CASE_REFUND_SUCCESS="""
        (EXISTS (SELECT 1 FROM payment_refund r WHERE r.merchant_id=c.merchant_id
                   AND r.out_refund_no=c.refund_no AND r.status='SUCCESS')
         OR (c.refund_channel='SHARE'
             AND EXISTS (SELECT 1 FROM share_payment_refund sr WHERE sr.merchant_id=c.merchant_id
                           AND sr.aftersale_case_id=c.id AND sr.refund_type='AFTERSALE' AND sr.superseded=0)
             AND NOT EXISTS (SELECT 1 FROM share_payment_refund sr WHERE sr.merchant_id=c.merchant_id
                           AND sr.aftersale_case_id=c.id AND sr.refund_type='AFTERSALE' AND sr.superseded=0
                           AND sr.status<>'SUCCESS')))
        """;
    public Page list(long m,String status,int page,int size){
        if(page<1||page>100000||size<1||size>100)bad("RESTOCK_PAGE","分页无效");
        String q=" WHERE r.merchant_id=?";List<Object>a=new ArrayList<>();a.add(m);
        if(status!=null&&!status.isBlank()){if(!Set.of("PENDING","APPROVED","REJECTED").contains(status))bad("RESTOCK_STATUS","状态无效");q+=" AND r.status=?";a.add(status);}
        long total=Objects.requireNonNull(jdbc.queryForObject("SELECT COUNT(*) FROM refund_restock r"+q,Long.class,a.toArray()));a.add(size);a.add((long)(page-1)*size);
        return new Page(jdbc.query(SELECT+q+" ORDER BY r.id DESC LIMIT ? OFFSET ?",(r,n)->map(r),a.toArray()),total);
    }
    public Restock submit(long m,long actor,Command c){
        if(c==null||c.orderNo()==null||c.orderNo().isBlank()||c.orderNo().length()>32||c.requestKey()==null||!c.requestKey().matches("[A-Za-z0-9_-]{16,64}")||!Boolean.TRUE.equals(c.physicalChecked()))bad("RESTOCK_INVALID","须核实未发货商品全部可重新销售");
        String reason=note(c.reason());
        return tx.execute(s->{
            Order o=lockOrder(m,c.orderNo());
            Restock existing=jdbc.query(SELECT+" WHERE r.merchant_id=? AND r.request_key=? FOR UPDATE OF r",r->r.next()?map(r):null,m,c.requestKey());
            if(existing!=null){if(existing.orderId()==o.id()&&existing.createdBy()==actor&&existing.reason().equals(reason))return existing;bad("RESTOCK_KEY","请求编号已使用");}
            if(!jdbc.query("SELECT id FROM refund_restock WHERE merchant_id=? AND order_id=? AND status IN ('PENDING','APPROVED') FOR UPDATE",(r,n)->r.getLong(1),m,o.id()).isEmpty())bad("RESTOCK_EXISTS","已有库存恢复记录");
            validate(m,o);
            jdbc.update("INSERT INTO refund_restock(merchant_id,order_id,request_key,reason,created_by) VALUES(?,?,?,?,?)",m,o.id(),c.requestKey(),reason,actor);
            long id=Objects.requireNonNull(jdbc.queryForObject("SELECT LAST_INSERT_ID()",Long.class));
            log(m,actor,"SUBMIT",id);return require(m,id,false);
        });
    }
    public Restock review(long m,long id,long actor,boolean approve,boolean physicalChecked,String note){
        String n=note(note);
        if(approve&&!physicalChecked)bad("RESTOCK_PHYSICAL","复核人须确认全部实物已回到原仓且可售");
        return tx.execute(s->{
            // Lock sales_order first, then this refund_restock row, then fulfillment
            // tasks/packages and inventory rows. Package writers also lock sales_order first.
            // READ_COMMITTED keeps the preliminary non-locking lookup from pinning a stale snapshot.
            Restock before=require(m,id,false);Order o=lockOrder(m,before.orderNo());Restock r=require(m,id,true);
            if(r.createdBy()==actor)bad("RESTOCK_SELF_REVIEW","提交人与复核人不能相同");
            String result=approve?"APPROVED":"REJECTED";
            if(!"PENDING".equals(r.status())){if(result.equals(r.status())&&Objects.equals(r.reviewedBy(),actor)&&n.equals(r.reviewNote()))return r;bad("RESTOCK_STATE","恢复单已处理");}
            if(approve){
                Plan plan=validate(m,o);Map<StockKey,Long> quantities=plan.quantities();
                if(plan.cancelUnshippedMulti())cancelMultiFulfillmentTasks(m,o.id(),actor,id);
                // All warehouses before any stock; original allocations are ordered by warehouse/SKU.
                var warehouseIds=WarehouseStockLocks.orderedIds(quantities.keySet().stream().map(StockKey::warehouseId).toList());
                var locked=WarehouseStockLocks.warehousesShared(jdbc,m,warehouseIds);
                if(locked.size()!=warehouseIds.size())bad("WAREHOUSE_NOT_FOUND","原仓库不存在");
                if(locked.stream().anyMatch(w->w.status()!=1))bad("WAREHOUSE_DISABLED","原仓库已停用");
                WarehouseStockLocks.stockRows(jdbc,m,quantities.keySet().stream()
                        .map(k->new WarehouseStockLocks.StockKey(k.warehouseId(),k.skuId())).toList());
                for(var item:quantities.entrySet())warehouse.applyRefundRestock(m,item.getKey().warehouseId(),item.getKey().skuId(),item.getValue(),id,actor);
                if(plan.partial()){
                    // Shipped part stays live; only the unshipped part is
                    // refunded/restocked, the order is not closed.
                    log.info("[{}] partial restock approved restockId={} quantities={}",o.orderNo(),id,quantities);
                }else{
                    // Preserve historical PAID amount/status; order business status records refund closure.
                    if(jdbc.update("UPDATE sales_order SET order_status='REFUNDED',closed_at=NOW(3) WHERE merchant_id=? AND id=? AND order_status IN ('PAID','SHIPPED','COMPLETED')",m,o.id())!=1)throw new IllegalStateException("订单状态发生变化");
                }
            }
            jdbc.update("UPDATE refund_restock SET status=?,reviewed_by=?,review_note=?,reviewed_at=NOW(3) WHERE merchant_id=? AND id=?",result,actor,n,m,id);
            log(m,actor,approve?"APPROVE":"REJECT",id);return require(m,id,false);
        });
    }
    private Plan validate(long m,Order o){
        // V51 return P0: shipped/signed MULTI whole-order returns restock per
        // original warehouse; partially shipped orders restock only the
        // cancelled unshipped packages. Idempotency: one active restock row
        // per order (uk_restock_order) plus APPROVED replay short-circuit.
        boolean shipped=Set.of("SHIPPED","SIGNED").contains(o.fulfillment());
        boolean partial="PARTIALLY_SHIPPED".equals(o.fulfillment());
        boolean multi="MULTI".equals(o.fulfillmentMode());
        // V45-3: preparePartialRefund recomputes a partially shipped order
        // to SHIPPED/SIGNED once the unshipped part is refunded, so the
        // unshipped-part restock must also be recognised from the approved
        // PARTIAL_REFUND case itself — unless a whole-order sellable return
        // already refunded, which keeps the shipped full-restock path.
        boolean partialRestock=partial||(shipped&&multi
            &&jdbc.query("""
                SELECT c.id FROM aftersale_case c
                WHERE c.merchant_id=? AND c.order_id=? AND c.case_type='PARTIAL_REFUND'
                    AND c.status='APPROVED' AND """+CASE_REFUND_SUCCESS,r->r.next()?r.getLong(1):null,m,o.id())!=null
            &&jdbc.query("""
                SELECT c.id FROM aftersale_case c
                WHERE c.merchant_id=? AND c.order_id=? AND c.case_type='RETURN_REFUND'
                    AND c.status='APPROVED' AND c.disposition='SELLABLE' AND """+CASE_REFUND_SUCCESS,r->r.next()?r.getLong(1):null,m,o.id())==null);
        if(multi&&!shipped&&!partial){
            List<MultiTask> fulfillmentTasks=jdbc.query("""
                SELECT id,warehouse_id,status FROM order_fulfillment
                WHERE merchant_id=? AND order_id=? ORDER BY warehouse_id,id FOR UPDATE
                """,(r,n)->new MultiTask(r.getLong(1),r.getLong(2),r.getString(3)),m,o.id());
            // P1 B2: consumer cancel / aftersale approval / confirmed full
            // refund already cancel the tasks; restock must accept that
            // state (it is the safest one) instead of demanding WAITING.
            if(fulfillmentTasks.stream().anyMatch(t->!Set.of("WAITING","PICKING","PACKED","CANCELLED").contains(t.status()))) {
                log.warn("[{}] restock blocked: MULTI task beyond PACKED {}",o.orderNo(),
                        fulfillmentTasks.stream().map(t->t.id()+":"+t.status()).toList());
                bad("RESTOCK_MULTI_FULFILLMENT","多仓任务已进入发货阶段，不能按未发货流程恢复库存");
            }
            List<PackageState> packages=jdbc.query("""
                SELECT id,status FROM logistics_package
                WHERE merchant_id=? AND order_id=? ORDER BY fulfillment_id,id FOR UPDATE
                """,(r,n)->new PackageState(r.getLong(1),r.getString(2)),m,o.id());
            if(packages.stream().anyMatch(p->!Set.of("DRAFT","PACKED","CANCELLED").contains(p.status()))) {
                log.warn("[{}] restock blocked: package beyond PACKED {}",o.orderNo(),
                        packages.stream().map(p->p.id()+":"+p.status()).toList());
                bad("RESTOCK_MULTI_PACKAGE","订单包裹已进入发货或签收阶段，不能按未发货流程恢复库存");
            }
            List<Long> unresolvedPackageLabels=jdbc.query("""
                SELECT l.id FROM logistics_package_label_order l
                JOIN logistics_package p ON p.merchant_id=l.merchant_id
                  AND p.fulfillment_id=l.fulfillment_id AND p.id=l.package_id
                WHERE l.merchant_id=? AND p.order_id=? AND l.status IN ('PENDING','UNKNOWN')
                ORDER BY l.fulfillment_id,l.package_id,l.id FOR UPDATE
                """,(r,n)->r.getLong(1),m,o.id());
            if(!unresolvedPackageLabels.isEmpty()) {
                log.warn("[{}] restock blocked: unresolved package labels {}",o.orderNo(),unresolvedPackageLabels);
                bad("RESTOCK_PACKAGE_LABEL_RESULT_UNKNOWN","包裹电子面单申请仍在处理中或结果未知，须先核对外部运单");
            }
            List<Long> activePackageWaybills=jdbc.query("""
                SELECT w.id FROM logistics_package_waybill w
                JOIN logistics_package p ON p.merchant_id=w.merchant_id
                  AND p.fulfillment_id=w.fulfillment_id AND p.id=w.package_id
                WHERE w.merchant_id=? AND p.order_id=? AND w.status='ACTIVE'
                ORDER BY w.fulfillment_id,w.package_id,w.id FOR UPDATE
                """,(r,n)->r.getLong(1),m,o.id());
            if(!activePackageWaybills.isEmpty()) {
                log.warn("[{}] restock blocked: active package waybills {}",o.orderNo(),activePackageWaybills);
                bad("RESTOCK_PACKAGE_WAYBILL_ACTIVE","仍有有效包裹电子面单，须先取消并核实所有包裹运单后才能恢复库存");
            }
        }
        if(!OrderReservationIntegrity.matches(jdbc,m,o.id(),"DEDUCTED"))
            bad("RESTOCK_ITEMS","订单商品与原仓扣减明细不一致");
        // P0-4: fully packed but unshipped MULTI orders (fulfillment PACKED)
        // still restore through the unshipped flow.
        boolean fulfillmentOk=shipped||partial
            ||"UNFULFILLED".equals(o.fulfillment())||(multi&&"PACKED".equals(o.fulfillment()));
        boolean statusOk=partial?"PAID".equals(o.status())
            :shipped?Set.of("SHIPPED","COMPLETED").contains(o.status()):"PAID".equals(o.status());
        if(!statusOk||!"PAID".equals(o.payment())||!fulfillmentOk||o.reason()!=null||o.paid().compareTo(o.payable())!=0||o.payable().signum()<=0) {
            log.warn("[{}] restock blocked: order state status={} fulfillment={} mode={}",
                    o.orderNo(),o.status(),o.fulfillment(),o.fulfillmentMode());
            bad("RESTOCK_ORDER","仅正常全额付款且符合售后条件的订单可恢复");
        }
        BigDecimal expectedRefund=o.payable();long partialCaseId=0;
        // V6-01: only a REFUSAL whole-order case may total payable-minus-
        // shipping (the deducted original shipping fee); intercept, signed
        // and consumer returns still require the full payable, and the
        // case's own refund must already be SUCCESS on its channel
        // (CASE_REFUND_SUCCESS) with no in-flight/abnormal live refund
        // (checked below). This is not a global relaxation of the
        // full-refund condition.
        BigDecimal expectedRefundAlt=null;
        if(shipped&&!partialRestock){
            var wholeCase=jdbc.query("""
                SELECT c.id,c.amount,c.source FROM aftersale_case c
                WHERE c.merchant_id=? AND c.order_id=? AND c.case_type='RETURN_REFUND' AND c.status='APPROVED'
                    AND c.disposition='SELLABLE' AND """+CASE_REFUND_SUCCESS+" FOR UPDATE OF c",
                r->r.next()?new Object[]{r.getLong(1),r.getBigDecimal(2),r.getString(3)}:null,m,o.id());
            if(wholeCase==null)bad("RESTOCK_RETURN","已发货订单须完成整单可售退货验收及退款成功");
            if("REFUSAL".equals(wholeCase[2])&&o.shippingFee().signum()>0)
                expectedRefundAlt=o.payable().subtract(o.shippingFee());
            log.info("[{}] restock whole-order case id={} source={} amount={} expectedRefund={} alt={}",
                    o.orderNo(),wholeCase[0],wholeCase[2],wholeCase[1],expectedRefund,expectedRefundAlt);
        }
        if(partialRestock){
            var partialCase=jdbc.query("""
                SELECT c.id,c.amount FROM aftersale_case c
                WHERE c.merchant_id=? AND c.order_id=? AND c.case_type='PARTIAL_REFUND' AND c.status='APPROVED'
                    AND """+CASE_REFUND_SUCCESS+" FOR UPDATE OF c",r->r.next()?new Object[]{r.getLong(1),r.getBigDecimal(2)}:null,m,o.id());
            if(partialCase==null)bad("RESTOCK_RETURN","部分发货订单须完成未发部分退款审批及退款成功");
            partialCaseId=(Long)partialCase[0];expectedRefund=(BigDecimal)partialCase[1];
            // Unshipped packages must already be cancelled by finance
            // approval; a still-live unshipped package could ship later.
            var liveUnshipped=jdbc.query("""
                SELECT id FROM logistics_package
                WHERE merchant_id=? AND order_id=? AND status IN ('DRAFT','PACKED')
                ORDER BY fulfillment_id,id FOR UPDATE
                """,(r,n)->r.getLong(1),m,o.id());
            if(!liveUnshipped.isEmpty())bad("RESTOCK_MULTI_PACKAGE","未发货包裹尚未取消，不能恢复库存");
        }
        var payments=jdbc.query("SELECT id,status,amount FROM payment_transaction WHERE merchant_id=? AND order_id=? ORDER BY id FOR UPDATE",(r,n)->new Payment(r.getLong(1),r.getString(2),r.getBigDecimal(3)),m,o.id());
        var success=payments.stream().filter(p->"SUCCESS".equals(p.status())).toList();
        // V55 funding channel, mirroring AdminAftersaleService.validatePayment:
        // exactly one side may hold SUCCESS money.
        var shareLegs=jdbc.query("""
            SELECT p.id,p.status,p.amount FROM share_payment_transaction p
            JOIN share_order so ON so.merchant_id=p.merchant_id AND so.id=p.share_order_id
            WHERE p.merchant_id=? AND so.sales_order_id=? AND so.status='PAID'
            ORDER BY p.id FOR UPDATE OF p
            """,(r,n)->new Payment(r.getLong(1),r.getString(2),r.getBigDecimal(3)),m,o.id());
        var shareSuccess=shareLegs.stream().filter(p->"SUCCESS".equals(p.status())).toList();
        if(!success.isEmpty()&&!shareSuccess.isEmpty()){
            log.error("[{}] restock blocked: both normal and share SUCCESS funding",o.orderNo());
            bad("RESTOCK_PAYMENT","订单同时存在普通支付与分享预付成功记录，资金来源冲突，须人工核实");
        }
        BigDecimal refunded=BigDecimal.ZERO;
        if(!shareSuccess.isEmpty()){
            if(shareLegs.stream().anyMatch(p->Set.of("CREATING","PREPAY","UNKNOWN").contains(p.status())))
                bad("RESTOCK_PAYMENT","分享预付存在未终结支付尝试，须人工核实");
            BigDecimal gross=shareSuccess.stream().map(Payment::amount).reduce(BigDecimal.ZERO,BigDecimal::add);
            BigDecimal nonAftersale=BigDecimal.ZERO;
            for(Payment p:shareLegs){
                var refunds=jdbc.query("SELECT status,amount,refund_type FROM share_payment_refund WHERE merchant_id=? AND share_payment_id=? AND superseded=0 FOR UPDATE",(r,n)->new Object[]{r.getString(1),r.getBigDecimal(2),r.getString(3)},m,p.id());
                for(Object[] refund:refunds){
                    if(!"SUCCESS".equals(refund[0]))bad("RESTOCK_REFUND","存在未经确认退款");
                    if("AFTERSALE".equals(refund[2]))refunded=refunded.add((BigDecimal)refund[1]);
                    else nonAftersale=nonAftersale.add((BigDecimal)refund[1]);
                }
            }
            // Gross minus price-difference/reject/duplicate refunds is the
            // payable the aftersale refund is measured against.
            if(gross.subtract(nonAftersale).compareTo(o.payable())!=0)
                bad("RESTOCK_PAYMENT","分享预付净额与订单应付不一致，须人工核实");
        }else{
            if(success.size()!=1||success.get(0).amount().compareTo(o.payable())!=0||payments.stream().anyMatch(p->!Set.of("SUCCESS","CLOSED","FAILED").contains(p.status())))bad("RESTOCK_PAYMENT","支付存在异常或未知结果");
            for(Payment p:payments){
                // Superseded rows are replaced refund attempts kept for audit;
                // only the live (superseded=0) refund counts toward restock.
                var refunds=jdbc.query("SELECT status,amount FROM payment_refund WHERE merchant_id=? AND payment_id=? AND superseded=0 FOR UPDATE",(r,n)->new Refund(r.getString(1),r.getBigDecimal(2)),m,p.id());
                for(Refund refund:refunds){if(p.id()!=success.get(0).id()||!"SUCCESS".equals(refund.status()))bad("RESTOCK_REFUND","存在未经确认退款");refunded=refunded.add(refund.amount());}
            }
        }
        if(refunded.compareTo(expectedRefund)!=0
                &&(expectedRefundAlt==null||refunded.compareTo(expectedRefundAlt)!=0)){
            log.warn("[{}] restock blocked: successful refund total={} expected={} alt={} partial={}",
                    o.orderNo(),refunded,expectedRefund,expectedRefundAlt,partialRestock);
            bad("RESTOCK_REFUND",partialRestock?"须已核实未发部分退款成功":"须已核实全额退款成功（拒收扣寄出运费的以扣费后金额为准）");
        }
        // A provider order may already exist remotely while its response is still
        // pending/unknown locally. Do not cancel the shipping task or restore stock
        // until that external side effect has been reconciled.
        Integer unresolvedLabels=jdbc.queryForObject("""
                SELECT COUNT(*) FROM logistics_label_order l
                JOIN shipping_task t ON t.merchant_id=l.merchant_id AND t.id=l.task_id
                WHERE l.merchant_id=? AND t.order_id=? AND l.status IN ('PENDING','UNKNOWN')
                """,Integer.class,m,o.id());
        if(unresolvedLabels!=null&&unresolvedLabels>0)
            bad("RESTOCK_LABEL_RESULT_UNKNOWN","快递100电子面单申请仍在处理中或结果未知，须先核对外部运单后再审批库存恢复");
        var tasks=jdbc.query("SELECT id,status FROM shipping_task WHERE merchant_id=? AND order_id=? FOR UPDATE",(r,n)->new Task(r.getLong(1),r.getString(2)),m,o.id());
        if(shipped&&!multi&&tasks.size()!=1)bad("RESTOCK_SHIPPING","发货记录不完整");
        for(Task t:tasks){
            if(shipped||partial){if(!"SHIPPED".equals(t.status()))bad("RESTOCK_SHIPPING","发货记录不一致");continue;}
            if(!"CANCELLED".equals(t.status()))bad("RESTOCK_SHIPPING","须先取消未发货任务并核实实物");
            if(!jdbc.query("SELECT id FROM logistics_waybill WHERE merchant_id=? AND task_id=? AND status='ACTIVE' FOR UPDATE",(r,n)->r.getLong(1),m,t.id()).isEmpty())bad("RESTOCK_WAYBILL","仍有有效运单");
        }
        var items=jdbc.query("SELECT id,sku_id,quantity FROM sales_order_item WHERE merchant_id=? AND order_id=? ORDER BY id FOR UPDATE",(r,n)->new Item(r.getLong(1),r.getLong(2),r.getLong(3)),m,o.id());
        var reservations=jdbc.query("SELECT order_item_id,sku_id,warehouse_id,quantity,status FROM sales_order_item_reservation WHERE merchant_id=? AND order_id=? ORDER BY id FOR UPDATE",(r,n)->new Reservation(r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4),r.getString(5)),m,o.id());
        if(items.isEmpty())bad("RESTOCK_ITEMS","库存扣减记录缺失");
        Map<Long,Item> byId=new HashMap<>();Map<Long,Long> counts=new HashMap<>();
        Map<StockKey,Long> quantities=new TreeMap<>(Comparator.comparingLong(StockKey::warehouseId).thenComparingLong(StockKey::skuId));
        for(Item i:items)byId.put(i.id(),i);
        for(Reservation r:reservations){Item i=byId.get(r.itemId());if(i==null||i.sku()!=r.sku()||(!multi&&r.warehouse()!=o.warehouseId())||!"DEDUCTED".equals(r.status()))bad("RESTOCK_ITEMS","库存扣减记录异常");counts.merge(r.itemId(),r.qty(),Math::addExact);quantities.merge(new StockKey(r.warehouse(),r.sku()),r.qty(),Math::addExact);}
        for(Item i:items){if(counts.getOrDefault(i.id(),0L)!=i.qty())bad("RESTOCK_ITEMS","库存扣减数量不匹配");}
        // Legacy prepaid share conversion (pre-reservation) deducted on-hand
        // only: DEDUCT on_hand=-q, reserved=0, remark below. Accept that shape
        // ONLY with full share provenance (converted PAID share order, SUCCESS
        // share payment, SHARE_ORDER_REVIEW items) — normal orders keep the
        // strict on_hand==reserved rule. Sellable acceptance and successful
        // refund are already enforced above (physicalChecked + refunded sum).
        boolean legacyShareDeduction=jdbc.query("""
            SELECT so.id FROM share_order so
            JOIN share_payment_transaction sp ON sp.merchant_id=so.merchant_id
              AND sp.share_order_id=so.id AND sp.status='SUCCESS'
            WHERE so.merchant_id=? AND so.sales_order_id=? AND so.status='PAID'
              AND NOT EXISTS (SELECT 1 FROM sales_order_item i
                              WHERE i.merchant_id=so.merchant_id AND i.order_id=so.sales_order_id
                                AND i.price_source_snapshot<>'SHARE_ORDER_REVIEW')
            LIMIT 1
            """,r->r.next()?r.getLong(1):null,m,o.id())!=null;
        var deductions=jdbc.query("""
            SELECT warehouse_id,sku_id,on_hand_delta,reserved_delta,remark FROM inventory_txn
            WHERE merchant_id=? AND reference_type='SALES_ORDER' AND reference_id=? AND txn_type='DEDUCT'
            ORDER BY warehouse_id,sku_id
            """,(r,n)->new Deduction(r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4),r.getString(5)),m,o.id());
        Map<StockKey,Long> deducted=new HashMap<>();
        for(Deduction d:deductions){
            boolean legacyShape=legacyShareDeduction&&d.reserved()==0
                &&"分享单已预付，审核转单库存实物扣减".equals(d.remark());
            if((!multi&&d.warehouse()!=o.warehouseId())||d.onHand()>=0
                    ||(d.onHand()!=d.reserved()&&!legacyShape)
                    ||deducted.putIfAbsent(new StockKey(d.warehouse(),d.sku()),-d.onHand())!=null)bad("RESTOCK_DEDUCTION","原库存扣减流水异常");
        }
        if(partialRestock){
            // B batch #2: only the packages structurally linked to this
            // case at approval time (aftersale_cancelled_package, V56)
            // come back, per original warehouse; shipped packages keep
            // their deduction. The old aggregation joined
            // order_fulfillment_event on fulfillment_id + note LIKE, so K
            // cancelled packages under one task matched all K events and
            // quantities were multiplied by K, and historical manually
            // cancelled draft packages under the same task were swept in.
            Map<StockKey,Long> unshipped=new TreeMap<>(Comparator.comparingLong(StockKey::warehouseId).thenComparingLong(StockKey::skuId));
            var linked=jdbc.query("""
                SELECT cp.package_id,p.status,p.order_id,p.warehouse_id,cp.warehouse_id
                FROM aftersale_cancelled_package cp
                JOIN logistics_package p ON p.merchant_id=cp.merchant_id AND p.id=cp.package_id
                WHERE cp.merchant_id=? AND cp.case_id=? ORDER BY cp.package_id FOR UPDATE OF cp,p
                """,(r,n)->new Object[]{r.getLong(1),r.getString(2),r.getLong(3),r.getLong(4),r.getLong(5)},
                m,partialCaseId);
            if(linked.isEmpty()){
                // No structured link: either this case never cancelled a
                // package, or it predates V56 and the migration backfill
                // could not uniquely prove which packages it cancelled.
                // Legacy PACKAGE_CANCEL events naming this case mean the
                // latter — never guess from task-level events.
                long legacyEvents=Objects.requireNonNull(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM order_fulfillment_event
                    WHERE merchant_id=? AND order_id=? AND action='PACKAGE_CANCEL'
                      AND note LIKE ?
                    """,Long.class,m,o.id(),"%售后单 #"+partialCaseId+" %"));
                if(legacyEvents>0){
                    log.warn("[{}] partial restock blocked: case {} has {} legacy cancel events but no unique package link",
                            o.orderNo(),partialCaseId,legacyEvents);
                    bad("RESTOCK_ITEMS","历史部分退款取消包裹无法唯一还原，须人工核实后再恢复库存");
                }
                bad("RESTOCK_ITEMS","没有已取消的未发货包裹可恢复");
            }
            for(Object[] row:linked){
                if(!"CANCELLED".equals(row[1])||(Long)row[2]!=o.id()||!row[3].equals(row[4])){
                    log.warn("[{}] partial restock blocked: linked package {} status={} order={} warehouse={}/{}",
                            o.orderNo(),row[0],row[1],row[2],row[3],row[4]);
                    bad("RESTOCK_ITEMS","售后取消包裹关联与包裹状态不一致，须人工核实");
                }
            }
            var rows=jdbc.query("""
                SELECT p.warehouse_id,i.sku_id,SUM(pi.quantity)
                FROM aftersale_cancelled_package cp
                JOIN logistics_package p ON p.merchant_id=cp.merchant_id AND p.id=cp.package_id
                JOIN logistics_package_item pi ON pi.merchant_id=p.merchant_id AND pi.package_id=p.id
                JOIN sales_order_item i ON i.merchant_id=p.merchant_id AND i.id=pi.order_item_id
                WHERE cp.merchant_id=? AND cp.case_id=? AND p.order_id=? AND p.status='CANCELLED'
                GROUP BY p.warehouse_id,i.sku_id ORDER BY p.warehouse_id,i.sku_id
                """,(r,n)->new Object[]{r.getLong(1),r.getLong(2),r.getLong(3)},
                m,partialCaseId,o.id());
            for(Object[] row:rows)unshipped.merge(new StockKey((Long)row[0],(Long)row[1]),(Long)row[2],Math::addExact);
            if(unshipped.isEmpty())bad("RESTOCK_ITEMS","没有已取消的未发货包裹可恢复");
            // Cross-check against the quantity occupation written at
            // approval: linked package contents per order line must equal
            // aftersale_item for this case, so a tampered/partial link set
            // cannot restock more (or less) than was refunded.
            var occupation=jdbc.query("""
                SELECT order_item_id,quantity FROM aftersale_item
                WHERE merchant_id=? AND case_id=? ORDER BY order_item_id FOR UPDATE
                """,(r,n)->new Object[]{r.getLong(1),r.getLong(2)},m,partialCaseId);
            var linkedByLine=jdbc.query("""
                SELECT pi.order_item_id,SUM(pi.quantity)
                FROM aftersale_cancelled_package cp
                JOIN logistics_package_item pi ON pi.merchant_id=cp.merchant_id AND pi.package_id=cp.package_id
                WHERE cp.merchant_id=? AND cp.case_id=?
                GROUP BY pi.order_item_id ORDER BY pi.order_item_id
                """,(r,n)->new Object[]{r.getLong(1),r.getLong(2)},m,partialCaseId);
            Map<Long,Long> occupied=new TreeMap<>(),linkedQty=new TreeMap<>();
            for(Object[] row:occupation)occupied.merge((Long)row[0],(Long)row[1],Math::addExact);
            for(Object[] row:linkedByLine)linkedQty.merge((Long)row[0],(Long)row[1],Math::addExact);
            if(!occupied.equals(linkedQty)){
                log.warn("[{}] partial restock blocked: occupation {} != linked package quantities {} caseId={}",
                        o.orderNo(),occupied,linkedQty,partialCaseId);
                bad("RESTOCK_ITEMS","售后取消包裹数量与退款占用数量不一致，须人工核实");
            }
            for(var e:unshipped.entrySet())
                if(deducted.getOrDefault(e.getKey(),0L)<e.getValue())
                    bad("RESTOCK_DEDUCTION","原库存扣减流水与未发包裹不一致");
            // V6-19: cumulative restock (partial-return flows plus approved
            // whole-order restocks) plus this plan may never exceed the
            // original deduction per warehouse/SKU. The unshipped plan is a
            // subset of the deduction, so an excess means overlap or bad
            // history — manual review, never a guessed reduction.
            Map<StockKey,Long> alreadyPartial=alreadyRestocked(m,o.id());
            for(var e:unshipped.entrySet()){
                long alreadyQty=alreadyPartial.getOrDefault(e.getKey(),0L);
                if(alreadyQty+e.getValue()>deducted.getOrDefault(e.getKey(),0L)){
                    log.warn("[{}] partial restock blocked: cumulative exceeds deduction key={} already={} plan={} deducted={}",
                            o.orderNo(),e.getKey(),alreadyQty,e.getValue(),deducted.get(e.getKey()));
                    bad("RESTOCK_DEDUCTION","累计回库数量超过原仓扣减数量，须人工核实库存");
                }
            }
            log.info("[{}] partial restock quantities={} linkedPackages={}",o.orderNo(),unshipped,linked.size());
            return new Plan(unshipped,true,false);
        }
        if(!deducted.equals(quantities))bad("RESTOCK_DEDUCTION","原库存扣减流水与订单不一致");
        // V6-19: whole-order restock brings back only what earlier partial
        // returns / approved restocks have not already restored, per
        // warehouse/SKU, so cumulative restock never exceeds the deduction.
        Map<StockKey,Long> already=alreadyRestocked(m,o.id());
        Map<StockKey,Long> remainder=new TreeMap<>(Comparator.comparingLong(StockKey::warehouseId).thenComparingLong(StockKey::skuId));
        for(var e:quantities.entrySet()){
            long alreadyQty=already.getOrDefault(e.getKey(),0L);
            if(alreadyQty>e.getValue()){
                log.warn("[{}] restock blocked: already restocked {} exceeds deducted {} key={}",
                        o.orderNo(),alreadyQty,e.getValue(),e.getKey());
                bad("RESTOCK_DEDUCTION","累计回库数量超过原仓扣减数量，须人工核实库存");
            }
            if(e.getValue()-alreadyQty>0)remainder.put(e.getKey(),e.getValue()-alreadyQty);
        }
        if(remainder.isEmpty())bad("RESTOCK_EXISTS","该订单商品已全部回库，不能重复恢复");
        if(!already.isEmpty())
            log.info("[{}] restock net of prior restocks already={} remainder={}",o.orderNo(),already,remainder);
        return new Plan(remainder,false,multi&&!shipped);
    }
    // Prior sellable restocks of this order per warehouse/SKU: partial-return
    // AFTERSALE_CASE flows plus approved whole-order REFUND_RESTOCK flows.
    private Map<StockKey,Long> alreadyRestocked(long m,long orderId){
        Map<StockKey,Long> already=new HashMap<>();
        for(Object[] row:jdbc.query("""
                SELECT t.warehouse_id,t.sku_id,COALESCE(SUM(t.on_hand_delta),0) FROM inventory_txn t
                WHERE t.merchant_id=? AND t.txn_type='REFUND_RESTOCK'
                  AND ((t.reference_type='AFTERSALE_CASE' AND t.reference_id IN
                        (SELECT ac.id FROM aftersale_case ac
                         WHERE ac.merchant_id=t.merchant_id AND ac.order_id=?))
                    OR (t.reference_type='REFUND_RESTOCK' AND t.reference_id IN
                        (SELECT r.id FROM refund_restock r
                         WHERE r.merchant_id=t.merchant_id AND r.order_id=? AND r.status='APPROVED')))
                GROUP BY t.warehouse_id,t.sku_id
                """,(r,n)->new Object[]{r.getLong(1),r.getLong(2),r.getLong(3)},m,orderId,orderId))
            already.put(new StockKey((Long)row[0],(Long)row[1]),(Long)row[2]);
        return already;
    }
    private void cancelMultiFulfillmentTasks(long m,long orderId,long actor,long restockId){
        var packages=jdbc.query("""
            SELECT id,fulfillment_id,warehouse_id,status,package_no FROM logistics_package
            WHERE merchant_id=? AND order_id=? AND status IN ('DRAFT','PACKED')
            ORDER BY fulfillment_id,id FOR UPDATE
            """,(r,n)->new RefundPackage(r.getLong(1),r.getLong(2),r.getLong(3),r.getString(4),r.getString(5)),m,orderId);
        for(RefundPackage parcel:packages){
            if(jdbc.update("""
                UPDATE logistics_package SET status='CANCELLED',cancelled_by=?,cancelled_at=NOW(3)
                WHERE merchant_id=? AND fulfillment_id=? AND id=? AND status=?
                """,actor,m,parcel.fulfillmentId(),parcel.id(),parcel.status())!=1)
                throw new IllegalStateException("退款审批时包裹状态发生变化");
            jdbc.update("""
                INSERT INTO order_fulfillment_event
                    (merchant_id,fulfillment_id,order_id,warehouse_id,operator_id,actor_type,action,note)
                VALUES(?,?,?,?,?,'STAFF','PACKAGE_CANCEL',?)
                """,m,parcel.fulfillmentId(),orderId,parcel.warehouseId(),actor,
                    "全额退款库存恢复单 #"+restockId+" 审批通过，取消未发货包裹 "+parcel.packageNo());
        }
        var tasks=jdbc.query("""
            SELECT id,warehouse_id,status FROM order_fulfillment
            WHERE merchant_id=? AND order_id=? ORDER BY warehouse_id,id FOR UPDATE
            """,(r,n)->new MultiTask(r.getLong(1),r.getLong(2),r.getString(3)),m,orderId);
        for(MultiTask task:tasks){
            // P1 B2: already cancelled by the refund flow; nothing to do.
            if("CANCELLED".equals(task.status()))continue;
            if(!Set.of("WAITING","PICKING","PACKED").contains(task.status()))
                bad("RESTOCK_MULTI_FULFILLMENT","履约任务状态已变化，请重新核实");
            if(jdbc.update("""
                UPDATE order_fulfillment SET status='CANCELLED'
                WHERE merchant_id=? AND id=? AND status=?
                """,m,task.id(),task.status())!=1)throw new IllegalStateException("多仓履约任务状态发生变化");
            jdbc.update("""
                INSERT INTO order_fulfillment_event
                    (merchant_id,fulfillment_id,order_id,warehouse_id,operator_id,actor_type,action,note)
                VALUES(?,?,?,?,?,'STAFF','CANCEL_REFUND',?)
                """,m,task.id(),orderId,task.warehouseId(),actor,"全额退款库存恢复单 #"+restockId+" 审批通过，取消未发货任务");
        }
    }
    private Order lockOrder(long m,String no){
        Order o=SalesOrderLock.byNumber(jdbc,m,no,"id,warehouse_id,order_status,payment_status,fulfillment_status,paid_amount,payable_amount,payment_review_reason,fulfillment_mode,order_no,shipping_fee",r->r.next()?new Order(r.getLong(1),r.getLong(2),r.getString(3),r.getString(4),r.getString(5),r.getBigDecimal(6),r.getBigDecimal(7),r.getString(8),r.getString(9),r.getString(10),r.getBigDecimal(11)):null);
        if(o==null)missing();return o;
    }
    private Restock require(long m,long id,boolean lock){Restock r=jdbc.query(SELECT+" WHERE r.merchant_id=? AND r.id=?"+(lock?" FOR UPDATE OF r":""),rs->rs.next()?map(rs):null,m,id);if(r==null)missing();return r;}
    private Restock map(java.sql.ResultSet r)throws java.sql.SQLException{return new Restock(r.getLong(1),r.getLong(2),r.getString(3),r.getString(4),r.getString(5),r.getLong(6),r.getObject(7,Long.class),r.getString(8),r.getObject(9,LocalDateTime.class));}
    private String note(String s){if(s==null||s.isBlank()||s.length()>255)bad("RESTOCK_NOTE","请输入实物核实凭证及说明（1至255字）");return s.trim();}
    private void log(long m,long actor,String action,long id){logs.record(m,actor,"AFTERSALE",action,"REFUND_RESTOCK",id,"全额退款库存恢复复核",null,null);}
    private void bad(String code,String message){throw BusinessException.conflict(code,message);}
    private void missing(){throw BusinessException.notFound("RESTOCK_NOT_FOUND","售后记录不存在");}
    private record Plan(Map<StockKey,Long> quantities,boolean partial,boolean cancelUnshippedMulti){}
    private record Order(long id,long warehouseId,String status,String payment,String fulfillment,BigDecimal paid,BigDecimal payable,String reason,String fulfillmentMode,String orderNo,BigDecimal shippingFee){}
    private record StockKey(long warehouseId,long skuId){}
    private record Payment(long id,String status,BigDecimal amount){}
    private record Refund(String status,BigDecimal amount){}
    private record Deduction(long warehouse,long sku,long onHand,long reserved,String remark){}
    private record Task(long id,String status){}
    private record MultiTask(long id,long warehouseId,String status){}
    private record PackageState(long id,String status){}
    private record RefundPackage(long id,long fulfillmentId,long warehouseId,String status,String packageNo){}
    private record Item(long id,long sku,long qty){}
    private record Reservation(long itemId,long sku,long warehouse,long qty,String status){}
    public record Command(String orderNo,String requestKey,String reason,Boolean physicalChecked){}
    public record Restock(long id,long orderId,String orderNo,String reason,String status,long createdBy,Long reviewedBy,String reviewNote,LocalDateTime createdAt){}
    public record Page(List<Restock> items,long total){}
}
