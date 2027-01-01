package com.jiejie.fahuo.app.service;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;

@Service
public class AdminAftersaleService {
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(AdminAftersaleService.class);
    private final JdbcTemplate jdbc;private final TransactionTemplate tx;
    private final com.jiejie.fahuo.system.service.OperationLogService logs;
    // V45-3: sellable partial-return quantity restocks to the original
    // warehouse through AdminWarehouseService (inventory_txn + cost flow).
    private final AdminWarehouseService warehouse;
    // V51 return P0 defaults, pending user confirmation: signed orders may
    // apply for return within this many days after completion.
    @org.springframework.beans.factory.annotation.Value("${fahuo.aftersale.return-window-days:7}")
    private int returnWindowDays=7;
    // Partial-shipment refund of the unshipped part: original shipping fee is
    // not refunded by default; enable to refund it pro-rata by quantity.
    @org.springframework.beans.factory.annotation.Value("${fahuo.aftersale.partial-refund-shipping-fee:false}")
    private boolean partialRefundShippingFee=false;
    public AdminAftersaleService(JdbcTemplate jdbc,PlatformTransactionManager manager){this(jdbc,manager,null,null);}
    public AdminAftersaleService(JdbcTemplate jdbc,PlatformTransactionManager manager,
            com.jiejie.fahuo.system.service.OperationLogService logs){this(jdbc,manager,logs,null);}
    @org.springframework.beans.factory.annotation.Autowired
    public AdminAftersaleService(JdbcTemplate jdbc,PlatformTransactionManager manager,
            com.jiejie.fahuo.system.service.OperationLogService logs,AdminWarehouseService warehouse){
        this.jdbc=jdbc;this.tx=new TransactionTemplate(manager);this.logs=logs;this.warehouse=warehouse;
        // B batch #4: lockCaseOrder()/createSystemReturnCase() do a plain
        // SELECT before locking sales_order. Under MySQL's default
        // REPEATABLE READ that pins an MVCC snapshot, so later non-locking
        // reads (claimedQty, package counts, restockSellable) can see stale
        // state while a concurrent ship/aftersale commits. READ_COMMITTED
        // (as in AdminFulfillmentService/AdminRefundService) makes every
        // statement read the latest committed data; row locks still
        // serialize writers in sales_order -> case -> task/package order.
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }
    // Staff actions land in sys_operation_log (operator FK needs a real staff
    // id); system actions (actor 0) land in aftersale_event + slf4j instead.
    private void opLog(long m,long actor,String action,long caseId,String desc){
        if(logs!=null&&actor>0)logs.record(m,actor,"AFTERSALE",action,"AFTERSALE_CASE",caseId,desc,null,null);
    }
    // V55: refund_status aggregates the live share legs for SHARE cases
    // (all SUCCESS -> SUCCESS; any ABNORMAL/manual -> ABNORMAL; any CLOSED
    // -> CLOSED; any PENDING/PROCESSING -> PROCESSING); refund_nos lists the
    // live leg numbers. PAYMENT cases keep the single payment_refund status.
    private static final String SELECT="""
        SELECT c.id,c.order_id,o.order_no,c.customer_id,c.case_type,c.status,c.reason,c.amount,c.reviewed_by,c.review_note,c.return_instruction,
        c.return_carrier,c.return_tracking,c.inspected_by,c.inspection_note,c.disposition,c.finance_by,c.finance_note,c.refund_no,
        CASE WHEN c.refund_channel='SHARE' THEN (SELECT CASE
            WHEN COUNT(*)=0 THEN NULL
            WHEN SUM(sr.manual_required=1 OR sr.status='ABNORMAL')>0 THEN 'ABNORMAL'
            WHEN SUM(sr.status='CLOSED')>0 THEN 'CLOSED'
            WHEN SUM(sr.status IN ('PENDING','PROCESSING'))>0 THEN 'PROCESSING'
            WHEN SUM(sr.status='SUCCESS')=COUNT(*) THEN 'SUCCESS'
            ELSE 'PROCESSING' END
          FROM share_payment_refund sr WHERE sr.merchant_id=c.merchant_id
            AND sr.aftersale_case_id=c.id AND sr.refund_type='AFTERSALE' AND sr.superseded=0)
        ELSE r.status END AS refund_status,c.created_at,o.order_status,
        c.exchange_sku_id,c.exchange_diff_amount,c.supplement_status,c.source,c.refund_channel,
        (SELECT GROUP_CONCAT(sr.out_refund_no ORDER BY sr.id SEPARATOR ',')
          FROM share_payment_refund sr WHERE sr.merchant_id=c.merchant_id
            AND sr.aftersale_case_id=c.id AND sr.refund_type='AFTERSALE' AND sr.superseded=0) AS refund_nos,
        c.merchant_id,o.fulfillment_status
        FROM aftersale_case c JOIN sales_order o ON o.merchant_id=c.merchant_id AND o.id=c.order_id
        LEFT JOIN payment_refund r ON r.merchant_id=c.merchant_id AND r.out_refund_no=c.refund_no
        """;
    public ConsumerView consumerGet(ConsumerPrincipal p,String no){
        Case c=jdbc.query(SELECT+" WHERE c.merchant_id=? AND o.order_no=? AND c.customer_id=? ORDER BY c.id DESC LIMIT 1",r->r.next()?map(r):null,p.merchantId(),no,p.customerId());
        return c==null?null:consumer(c);
    }
    /**
     * V7-015/016/025: server-computed apply gate for the consumer page.
     * Read-only mirror of the submit rules (active-case slot, shipped-only
     * per-line partial, partially-shipped exchange block, signed return
     * window, whole-order block after a successful refund, cumulative
     * refund cap) so the client never offers an apply that is certain to
     * be rejected, and can show the remaining refundable quota. Submit
     * paths re-validate everything; this changes no refund/stock rule.
     */
    public Eligibility consumerEligibility(ConsumerPrincipal p,String no){
        long m=p.merchantId();
        return tx.execute(status->{
            Order o=lockOrder(m,no);
            if(o.customer()!=p.customerId())missing();
            Case active=priorActive(m,o.id());
            boolean unshipped="PAID".equals(o.status())&&Set.of("UNFULFILLED","PACKED").contains(o.fulfillment());
            boolean inTransit="SHIPPED".equals(o.status())&&"SHIPPED".equals(o.fulfillment());
            boolean signed="COMPLETED".equals(o.status())&&"SIGNED".equals(o.fulfillment());
            boolean partiallyShipped="PAID".equals(o.status())&&"PARTIALLY_SHIPPED".equals(o.fulfillment());
            boolean paidOk="PAID".equals(o.payment())&&o.reviewReason()==null
                &&o.payable().signum()>0&&o.paid().compareTo(o.payable())==0;
            LocalDateTime signedAt=signed?(o.completedAt()!=null?o.completedAt():o.updatedAt()):null;
            LocalDateTime windowEnds=signedAt==null?null:signedAt.plusDays(Math.max(0,returnWindowDays));
            boolean windowExpired=signed&&(windowEnds==null||LocalDateTime.now().isAfter(windowEnds));
            BigDecimal occupied=sum("""
                SELECT COALESCE(SUM(r.amount),0) FROM payment_refund r
                JOIN payment_transaction t ON t.merchant_id=r.merchant_id AND t.id=r.payment_id
                WHERE r.merchant_id=? AND t.order_id=? AND r.superseded=0""",m,o.id())
                .add(sum("""
                SELECT COALESCE(SUM(sr.amount),0) FROM share_payment_refund sr
                JOIN share_order so ON so.merchant_id=sr.merchant_id AND so.id=sr.share_order_id
                WHERE sr.merchant_id=? AND so.sales_order_id=? AND sr.superseded=0
                  AND sr.refund_type='AFTERSALE'""",m,o.id()));
            BigDecimal success=sum("""
                SELECT COALESCE(SUM(r.amount),0) FROM payment_refund r
                JOIN payment_transaction t ON t.merchant_id=r.merchant_id AND t.id=r.payment_id
                WHERE r.merchant_id=? AND t.order_id=? AND r.superseded=0 AND r.status='SUCCESS'""",m,o.id())
                .add(sum("""
                SELECT COALESCE(SUM(sr.amount),0) FROM share_payment_refund sr
                JOIN share_order so ON so.merchant_id=sr.merchant_id AND so.id=sr.share_order_id
                WHERE sr.merchant_id=? AND so.sales_order_id=? AND sr.superseded=0
                  AND sr.refund_type='AFTERSALE' AND sr.status='SUCCESS'""",m,o.id()));
            BigDecimal remaining=o.payable().subtract(occupied);
            if(remaining.signum()<0)remaining=BigDecimal.ZERO;
            List<EligibilityLine> lines=jdbc.query("""
                SELECT id,quantity FROM sales_order_item
                WHERE merchant_id=? AND order_id=? ORDER BY id""",
                (r,n)->{long itemId=r.getLong(1);int qty=r.getInt(2);long claimed=claimedQty(m,itemId);
                    return new EligibilityLine(itemId,claimed,Math.max(0,qty-claimed));},m,o.id());
            boolean anyReturnable=lines.stream().anyMatch(l->l.returnableQuantity()>0);
            BigDecimal unshippedAmt=null;
            if(partiallyShipped){
                try{unshippedAmt=unshippedAmount(m,o);}
                catch(BusinessException e){unshippedAmt=BigDecimal.ZERO;}
            }
            boolean slotFree=active==null;
            BigDecimal wholeWant=partiallyShipped?(unshippedAmt==null?BigDecimal.ZERO:unshippedAmt):o.payable();
            boolean canWhole=paidOk&&slotFree&&(unshipped||inTransit||signed||partiallyShipped)
                &&!windowExpired&&success.signum()==0
                &&wholeWant.signum()>0&&occupied.add(wholeWant).compareTo(o.payable())<=0;
            boolean canPartial=paidOk&&slotFree&&(inTransit||signed)&&!windowExpired
                &&remaining.signum()>0&&anyReturnable;
            boolean canExchange=paidOk&&slotFree&&(unshipped||inTransit||signed)
                &&!windowExpired&&anyReturnable;
            String reason="";
            if(!canWhole){
                if(!slotFree)reason="已有售后申请处理中";
                else if(o.reviewReason()!=null)reason="订单待商家人工核实，暂不能在线申请售后，请联系商家处理";
                else if(!paidOk)reason="仅正常全额已付款订单支持售后";
                else if(windowExpired)reason="已超过签收后"+Math.max(0,returnWindowDays)+"天退货申请期限，请联系商家处理";
                else if(success.signum()>0)reason="已有成功售后退款记录，整单售后请走人工核实";
                else if(remaining.signum()<=0)reason="累计退款已达订单实付金额，无剩余可退额度";
                else if(partiallyShipped&&wholeWant.signum()<=0)reason="没有可退的未发货包裹";
            }
            return new Eligibility(canWhole,canPartial,canExchange,reason,remaining,
                unshippedAmt,windowEnds,windowExpired,lines);
        });
    }
    private BigDecimal sum(String sql,long m,long orderId){
        BigDecimal v=jdbc.queryForObject(sql,BigDecimal.class,m,orderId);
        return v==null?BigDecimal.ZERO:v;
    }
    public List<ConsumerEvent> consumerEvents(ConsumerPrincipal p,String no,long caseId){
        if(p==null)throw BusinessException.unauthorized("CONSUMER_AUTH_REQUIRED","请先登录");
        Integer owned=jdbc.queryForObject("""
            SELECT COUNT(*) FROM aftersale_case c
            JOIN sales_order o ON o.merchant_id=c.merchant_id AND o.id=c.order_id
            JOIN customer cu ON cu.merchant_id=c.merchant_id AND cu.id=c.customer_id AND cu.status=1
            JOIN sys_merchant m ON m.id=c.merchant_id AND m.status=1
            WHERE c.merchant_id=? AND c.id=? AND c.customer_id=? AND o.customer_id=? AND o.order_no=?
            """,Integer.class,p.merchantId(),caseId,p.customerId(),p.customerId(),no);
        if(owned==null||owned!=1)missing();
        return jdbc.query("""
            SELECT actor_type,action,created_at FROM aftersale_event
            WHERE merchant_id=? AND case_id=? ORDER BY id ASC LIMIT 100
            """,(r,n)->new ConsumerEvent(r.getString(1),r.getString(2),r.getObject(3,LocalDateTime.class)),p.merchantId(),caseId);
    }
    public ConsumerView submit(ConsumerPrincipal p,String no,String reason){
        String n=note(reason,255);long m=p.merchantId();
        return tx.execute(s->{
            Order o=lockOrder(m,no);
            if(o.customer()!=p.customerId())missing();
            Case prior=jdbc.query(SELECT+" WHERE c.merchant_id=? AND c.order_id=? AND c.active_order_id IS NOT NULL FOR UPDATE OF c",r->r.next()?map(r):null,m,o.id());
            if(prior!=null){if(prior.reason().equals(n))return consumer(prior);bad("AFTERSALE_EXISTS","已有售后申请");}
            // V51 return P0: partially shipped orders refund only the
            // unshipped part; signed/completed orders enter return-refund
            // within the configured window. Whole-order refund of a
            // partially shipped order stays blocked (validatePayment).
            String type;BigDecimal amount;
            if("PARTIALLY_SHIPPED".equals(o.fulfillment())){type="PARTIAL_REFUND";amount=unshippedAmount(m,o);}
            else if(Set.of("SHIPPED","SIGNED").contains(o.fulfillment())){
                type="RETURN_REFUND";amount=o.payable();
                if("SIGNED".equals(o.fulfillment()))requireWithinReturnWindow(o);
            }
            else{type="REFUND_ONLY";amount=o.payable();}
            validatePayment(m,o,type,amount);
            jdbc.update("INSERT INTO aftersale_case(merchant_id,order_id,customer_id,case_type,reason,amount) VALUES(?,?,?,?,?,?)",m,o.id(),p.customerId(),type,n,amount);
            long id=Objects.requireNonNull(jdbc.queryForObject("SELECT LAST_INSERT_ID()",Long.class));
            event(m,id,"CONSUMER",p.customerId(),"SUBMIT");
            log.info("[{}] aftersale submitted caseId={} type={}",o.orderNo(),id,type);
            return consumer(require(m,id,false));
        });
    }
    public ConsumerView cancel(ConsumerPrincipal p,String no,long id){
        return tx.execute(s->{
            Order o=lockOrder(p.merchantId(),no);Case c=require(p.merchantId(),id,true);own(p,o,c);
            if("CANCELLED".equals(c.status()))return consumer(c);
            if(!"PENDING".equals(c.status()))bad("AFTERSALE_STATE","仅待审核申请可撤销");
            jdbc.update("UPDATE aftersale_case SET status='CANCELLED' WHERE merchant_id=? AND id=?",p.merchantId(),id);
            event(p.merchantId(),id,"CONSUMER",p.customerId(),"CANCEL");
            // V6-14: an offline supplement collected before the cancel stays
            // PAID and leaves a disposition record for finance to settle
            // (refund/offset rule pending business decision); it is never
            // silently cleared with the case.
            recordSupplementDisposition(p.merchantId(),o,c,"CONSUMER",p.customerId(),"消费者撤销");
            return consumer(require(p.merchantId(),id,false));
        });
    }
    public ConsumerView sendReturn(ConsumerPrincipal p,String no,long id,String carrier,String tracking){
        if(carrier==null||!AdminShippingService.CARRIERS.containsKey(carrier)||tracking==null||!tracking.trim().matches("[A-Za-z0-9-]{5,64}"))bad("AFTERSALE_TRACKING","退货物流信息无效");
        String t=tracking.trim().toUpperCase(Locale.ROOT);
        return tx.execute(s->{
            long m=p.merchantId();Order o=lockOrder(m,no);Case c=require(m,id,true);own(p,o,c);
            if("RETURN_SENT".equals(c.status())&&carrier.equals(c.returnCarrier())&&t.equals(c.returnTracking()))return consumer(c);
            // V45-3: a shipped/signed per-SKU partial refund returns goods
            // too, after merchant review (review requires a return
            // instruction when the order is already shipped; return
            // shipping is paid by the consumer). A case accepted money-only
            // while unshipped whose order then shipped has no instruction:
            // still let the goods come back and gate money on inspection
            // instead of deadlocking the case.
            boolean returnable=Set.of("RETURN_REFUND","EXCHANGE").contains(c.type())
                ||partialReturnFlow(m,o,c);
            if(!"ACCEPTED".equals(c.status())||!returnable)bad("AFTERSALE_STATE","请先取得商家退货确认");
            if(partialReturnFlow(m,o,c)&&c.returnInstruction()==null)
                log.warn("[{}] partial return sent without return instruction caseId={} (accepted before shipment)",
                        o.orderNo(),id);
            jdbc.update("UPDATE aftersale_case SET status='RETURN_SENT',return_carrier=?,return_tracking=? WHERE merchant_id=? AND id=?",carrier,t,m,id);
            event(m,id,"CONSUMER",p.customerId(),"RETURN_SENT");
            log.info("[{}] aftersale return sent caseId={} type={} carrier={} tracking={}",o.orderNo(),id,c.type(),carrier,t);
            return consumer(require(m,id,false));
        });
    }
    public Page list(long m,String status,int page,int size){
        if(page<1||page>100000||size<1||size>100)bad("AFTERSALE_PAGE","分页无效");
        String q=" WHERE c.merchant_id=?";List<Object>a=new ArrayList<>();a.add(m);
        if(status!=null&&!status.isBlank()){if(!Set.of("PENDING","ACCEPTED","RETURN_SENT","INSPECTED","APPROVED","REJECTED","CANCELLED").contains(status))bad("AFTERSALE_STATE","状态无效");q+=" AND c.status=?";a.add(status);}
        long total=Objects.requireNonNull(jdbc.queryForObject("SELECT COUNT(*) FROM aftersale_case c"+q,Long.class,a.toArray()));a.add(size);a.add((long)(page-1)*size);
        return new Page(jdbc.query(SELECT+q+" ORDER BY c.id DESC LIMIT ? OFFSET ?",(r,n)->map(r),a.toArray()),total);
    }
    public Case detail(long m,long id){return require(m,id,false);}
    public List<Event> events(long m,long id){
        require(m,id,false);
        return jdbc.query("SELECT actor_type,actor_id,action,created_at FROM aftersale_event WHERE merchant_id=? AND case_id=? ORDER BY id DESC LIMIT 100",
            (r,n)->new Event(r.getString(1),r.getLong(2),r.getString(3),r.getObject(4,LocalDateTime.class)),m,id);
    }
    public String approvedRefundNo(long m,long id){
        List<String> nos=approvedRefundNos(m,id);
        return nos.get(0);
    }
    /** Live refund numbers of an approved case (one PAYMENT row or SHARE legs). */
    public List<String> approvedRefundNos(long m,long id){
        Case c=require(m,id,false);
        if(!"APPROVED".equals(c.status())||c.refundNos().isEmpty())bad("REFUND_APPROVAL_REQUIRED","尚未批准退款");
        return c.refundNos();
    }
    public Case review(long m,long id,long actor,boolean approve,String note,String instruction){
        String n=note(note,255);
        return tx.execute(s->{
            Order o=lockCaseOrder(m,id);Case c=require(m,id,true);
            String state=approve?"ACCEPTED":"REJECTED";
            // V6-02 legacy recovery: a pre-fix system return case
            // (REFUSAL/INTERCEPT, RETURN_SENT) whose order already carries a
            // historical refund can never pass inspection (whole-order
            // validation rejects it), so it would occupy the active-case
            // slot forever. Staff may audited-reject exactly that shape
            // after manual refund/restock handling; the note, event and
            // operation log keep the closure traceable. Consumer cases and
            // approvals are unchanged.
            boolean legacySystemReturn=!approve&&"RETURN_SENT".equals(c.status())
                &&"RETURN_REFUND".equals(c.type())
                &&Set.of("REFUSAL","INTERCEPT").contains(c.source());
            if(legacySystemReturn)
                log.warn("[{}] staff rejecting system return case caseId={} source={} amount={} note={}",
                        o.orderNo(),id,c.source(),c.amount(),n);
            if(!"PENDING".equals(c.status())&&!legacySystemReturn){if(state.equals(c.status())&&Objects.equals(c.reviewedBy(),actor)&&n.equals(c.reviewNote()))return c;bad("AFTERSALE_STATE","售后申请已处理");}
            String instructions=null;
            if(approve){
                validatePayment(m,o,c.type(),c.amount());
                if((Set.of("RETURN_REFUND","EXCHANGE").contains(c.type())
                    &&!Set.of("UNFULFILLED","PACKED").contains(o.fulfillment()))
                    ||partialReturnFlow(m,o,c))instructions=note(instruction,500);
            }
            jdbc.update("UPDATE aftersale_case SET status=?,reviewed_by=?,review_note=?,return_instruction=? WHERE merchant_id=? AND id=?",state,actor,n,instructions,m,id);
            event(m,id,actor==0?"SYSTEM":"STAFF",actor,approve?"ACCEPT":"REJECT");
            opLog(m,actor,approve?"REVIEW_ACCEPT":"REVIEW_REJECT",id,"["+o.orderNo()+"] 售后审核 "+c.type()+" 金额"+c.amount());
            // V6-14: rejecting after the offline supplement was collected
            // leaves the same checkable disposition record as a consumer
            // cancel. The replay branch above returns before this point, so
            // a repeated reject never duplicates the record.
            if(!approve)recordSupplementDisposition(m,o,c,actor==0?"SYSTEM":"STAFF",actor,"商家驳回");
            log.info("[{}] aftersale reviewed caseId={} approve={} actor={}",o.orderNo(),id,approve,actor);
            return require(m,id,false);
        });
    }
    public Case inspect(long m,long id,long actor,String disposition,boolean allReceived,String note){
        if(!allReceived||disposition==null||!Set.of("SELLABLE","QUARANTINE").contains(disposition))bad("AFTERSALE_INSPECTION","须确认整单实物已收到并确定全部可售或隔离");
        String n=note(note,255);
        return tx.execute(s->{
            Order o=lockCaseOrder(m,id);Case c=require(m,id,true);
            if("INSPECTED".equals(c.status())&&Objects.equals(c.inspectedBy(),actor)&&disposition.equals(c.disposition())&&n.equals(c.inspectionNote()))return c;
            if(!"RETURN_SENT".equals(c.status())||!Set.of("RETURN_REFUND","EXCHANGE").contains(c.type()))bad("AFTERSALE_STATE","退货尚未登记");
            validatePayment(m,o,c.type(),c.amount());
            jdbc.update("UPDATE aftersale_case SET status='INSPECTED',inspected_by=?,inspection_note=?,disposition=? WHERE merchant_id=? AND id=?",actor,n,disposition,m,id);
            event(m,id,"STAFF",actor,"INSPECT");
            opLog(m,actor,"INSPECT",id,"["+o.orderNo()+"] 退货验收 "+disposition);
            log.info("[{}] aftersale inspected caseId={} disposition={} actor={}",o.orderNo(),id,disposition,actor);
            return require(m,id,false);
        });
    }
    public record ItemInspection(long orderItemId,int receivedQuantity,int sellableQuantity,int quarantineQuantity){}
    private record AftersaleLine(long id,long orderItemId,long skuId,int quantity,BigDecimal amount,
            Integer received,Integer sellable,Integer quarantine,BigDecimal unitPrice){}
    private List<AftersaleLine> caseItems(long m,long caseId){
        return jdbc.query("""
            SELECT ai.id,ai.order_item_id,ai.sku_id,ai.quantity,ai.amount,
                   ai.received_quantity,ai.sellable_quantity,ai.quarantine_quantity,i.unit_price
            FROM aftersale_item ai
            JOIN sales_order_item i ON i.merchant_id=ai.merchant_id AND i.id=ai.order_item_id
            WHERE ai.merchant_id=? AND ai.case_id=? ORDER BY ai.id FOR UPDATE OF ai
            """,(r,n)->new AftersaleLine(r.getLong(1),r.getLong(2),r.getLong(3),r.getInt(4),
                r.getBigDecimal(5),r.getObject(6,Integer.class),r.getObject(7,Integer.class),
                r.getObject(8,Integer.class),r.getBigDecimal(9)),m,caseId);
    }
    // V45-3: a per-SKU PARTIAL_REFUND (aftersale_item rows) on a shipped or
    // signed order is a physical partial return: merchant review with a
    // return instruction, consumer ships back at their own cost, per-line
    // inspection, then finance approval refunds the received quantity and
    // restocks the sellable part. Unshipped per-SKU partials are rejected
    // (money would move while packages can still ship); the unshipped-part
    // partial of a partially shipped order (no item rows at submit) is
    // separate and cancels the unshipped packages.
    private boolean partialReturnFlow(long m,Order o,Case c){
        return "PARTIAL_REFUND".equals(c.type())
            &&Set.of("SHIPPED","SIGNED").contains(o.fulfillment())&&hasItems(m,c.id());
    }
    /**
     * V45-3 per-line inspection of a partial return. Every claimed line must
     * be inspected (received may be 0); sellable + quarantine may not exceed
     * received, and received may not exceed the claimed quantity, so repeat
     * returns of the same line stay capped by claimedQty at submit time and
     * by the claimed quantity here. The case amount is recomputed from the
     * received quantity at the paid allocation (discount pro-rata, original
     * shipping fee kept); a total of 0 approves without a refund row.
     * Replaying the identical inspection returns the case unchanged.
     */
    public Case inspectItems(long m,long id,long actor,List<ItemInspection> items,String note){
        String n=note(note,255);
        if(items==null||items.isEmpty()||items.size()>100)bad("AFTERSALE_INSPECTION","请逐行填写验收数量");
        Map<Long,ItemInspection> wanted=new LinkedHashMap<>();
        for(ItemInspection item:items){
            if(item==null||item.receivedQuantity()<0||item.sellableQuantity()<0||item.quarantineQuantity()<0
                ||item.sellableQuantity()+item.quarantineQuantity()>item.receivedQuantity()
                ||wanted.putIfAbsent(item.orderItemId(),item)!=null)
                bad("AFTERSALE_INSPECTION","验收数量无效：可售加隔离不得超过实收数量");
        }
        return tx.execute(s->{
            Order o=lockCaseOrder(m,id);Case c=require(m,id,true);
            var lines=caseItems(m,id);
            if(Set.of("INSPECTED","APPROVED").contains(c.status())
                &&Objects.equals(c.inspectedBy(),actor)&&n.equals(c.inspectionNote())
                &&lines.size()==wanted.size()
                &&lines.stream().allMatch(l->{ItemInspection in=wanted.get(l.orderItemId());
                    return in!=null&&Objects.equals(l.received(),in.receivedQuantity())
                        &&Objects.equals(l.sellable(),in.sellableQuantity())
                        &&Objects.equals(l.quarantine(),in.quarantineQuantity());}))
                return c;
            if(!"RETURN_SENT".equals(c.status())||!partialReturnFlow(m,o,c))
                bad("AFTERSALE_STATE","部分退货尚未登记寄回，不能验收");
            if(lines.size()!=wanted.size()
                ||lines.stream().anyMatch(l->!wanted.containsKey(l.orderItemId())))
                bad("AFTERSALE_INSPECTION","须逐行验收全部退货明细");
            BigDecimal total=BigDecimal.ZERO;
            for(AftersaleLine line:lines){
                ItemInspection in=wanted.get(line.orderItemId());
                if(in.receivedQuantity()>line.quantity()){
                    log.warn("[{}] partial return received exceeds claimed caseId={} orderItem={} received={} claimed={}",
                            o.orderNo(),id,line.orderItemId(),in.receivedQuantity(),line.quantity());
                    bad("AFTERSALE_INSPECTION","实收数量超过申请退货数量");
                }
                BigDecimal amount=in.receivedQuantity()==0?BigDecimal.ZERO.setScale(2)
                    :allocated(o,line.unitPrice().multiply(BigDecimal.valueOf(in.receivedQuantity())));
                total=total.add(amount);
                jdbc.update("""
                    UPDATE aftersale_item SET received_quantity=?,sellable_quantity=?,quarantine_quantity=?,amount=?
                    WHERE merchant_id=? AND id=?
                    """,in.receivedQuantity(),in.sellableQuantity(),in.quarantineQuantity(),amount,m,line.id());
                log.info("[{}] partial return line inspected caseId={} orderItem={} claimed={} received={} sellable={} quarantine={} amount={}",
                        o.orderNo(),id,line.orderItemId(),line.quantity(),in.receivedQuantity(),
                        in.sellableQuantity(),in.quarantineQuantity(),amount);
                if(in.quarantineQuantity()>0)
                    log.warn("[{}] partial return quarantine caseId={} orderItem={} qty={} not restocked, manual disposition required",
                            o.orderNo(),id,line.orderItemId(),in.quarantineQuantity());
            }
            validatePayment(m,o,c.type(),total);
            // Per-line disposition lives on aftersale_item; the case-level
            // disposition column stays NULL for partial returns.
            jdbc.update("UPDATE aftersale_case SET status='INSPECTED',amount=?,inspected_by=?,inspection_note=? WHERE merchant_id=? AND id=?",
                    total,actor,n,m,id);
            event(m,id,"STAFF",actor,"INSPECT_ITEMS");
            opLog(m,actor,"INSPECT_ITEMS",id,"["+o.orderNo()+"] 部分退货逐行验收 金额"+total+" "+n);
            log.info("[{}] partial return inspected caseId={} amount={} actor={}",o.orderNo(),id,total,actor);
            return require(m,id,false);
        });
    }
    // V45-3 restock on finance approval: sellable quantity goes back to the
    // original warehouse(s) from the DEDUCTED reservations of this order,
    // filled in warehouse order with capacity net of earlier partial-return
    // restocks of the same order/SKU, so repeat returns can never restock
    // more than was deducted. Quarantine never enters sellable stock; it is
    // logged and evented for manual disposition. Idempotency: an APPROVED
    // replay short-circuits in approve(), the inventory_txn reference
    // AFTERSALE_CASE/<caseId> is unique per warehouse/SKU, and this guard
    // skips a case that already restocked.
    private void restockSellable(long m,Order o,Case c,long actor){
        Map<Long,Long> sellableBySku=new LinkedHashMap<>();long quarantine=0;
        for(AftersaleLine line:caseItems(m,c.id())){
            if(line.sellable()!=null&&line.sellable()>0)
                sellableBySku.merge(line.skuId(),(long)line.sellable(),Long::sum);
            if(line.quarantine()!=null)quarantine+=line.quarantine();
        }
        if(quarantine>0){
            log.warn("[{}] partial return quarantine held caseId={} qty={} not in sellable stock, manual disposition required",
                    o.orderNo(),c.id(),quarantine);
            event(m,c.id(),"STAFF",actor,"QUARANTINE_HOLD");
        }
        if(sellableBySku.isEmpty()){
            log.info("[{}] partial return nothing sellable to restock caseId={}",o.orderNo(),c.id());
            return;
        }
        if(warehouse==null)throw new IllegalStateException("部分退货回库需要仓库服务");
        long already=Objects.requireNonNull(jdbc.queryForObject("""
            SELECT COUNT(*) FROM inventory_txn
            WHERE merchant_id=? AND reference_type='AFTERSALE_CASE' AND reference_id=?
            """,Long.class,m,c.id()));
        if(already>0){
            log.warn("[{}] partial return restock already recorded caseId={} txnRows={}, skipping duplicate restock",
                    o.orderNo(),c.id(),already);
            return;
        }
        // V6-13/19: plan every allocation first (capacity net of ALL prior
        // restocks of this order — partial-return AFTERSALE_CASE flows and
        // approved whole-order REFUND_RESTOCK flows — per warehouse/SKU
        // against the original deduction), then apply in the global
        // warehouse-then-SKU lock order shared with AdminRefundRestockService.
        // Applying in case-line order let two partial returns claiming the
        // same SKUs in opposite order take inventory locks in opposite
        // order. Planning first also fails before any stock moves.
        List<long[]> allocations=new ArrayList<>();
        for(var entry:sellableBySku.entrySet().stream()
                .sorted(Map.Entry.comparingByKey()).toList()){
            long sku=entry.getKey();long remaining=entry.getValue();
            Map<Long,Long> deducted=new TreeMap<>();
            for(Object[] row:jdbc.query("""
                    SELECT warehouse_id,quantity FROM sales_order_item_reservation
                    WHERE merchant_id=? AND order_id=? AND sku_id=? AND status='DEDUCTED'
                    ORDER BY warehouse_id,id FOR UPDATE
                    """,(r,n)->new Object[]{r.getLong(1),r.getLong(2)},m,o.id(),sku))
                deducted.merge((Long)row[0],(Long)row[1],Long::sum);
            Map<Long,Long> restocked=new HashMap<>();
            for(Object[] row:jdbc.query("""
                    SELECT t.warehouse_id,COALESCE(SUM(t.on_hand_delta),0) FROM inventory_txn t
                    WHERE t.merchant_id=? AND t.txn_type='REFUND_RESTOCK' AND t.sku_id=?
                      AND ((t.reference_type='AFTERSALE_CASE' AND t.reference_id IN
                            (SELECT ac.id FROM aftersale_case ac
                             WHERE ac.merchant_id=t.merchant_id AND ac.order_id=?))
                        OR (t.reference_type='REFUND_RESTOCK' AND t.reference_id IN
                            (SELECT r.id FROM refund_restock r
                             WHERE r.merchant_id=t.merchant_id AND r.order_id=? AND r.status='APPROVED')))
                    GROUP BY t.warehouse_id
                    """,(r,n)->new Object[]{r.getLong(1),r.getLong(2)},m,sku,o.id(),o.id()))
                restocked.put((Long)row[0],(Long)row[1]);
            for(var alloc:deducted.entrySet()){
                if(remaining<=0)break;
                long capacity=alloc.getValue()-restocked.getOrDefault(alloc.getKey(),0L);
                if(capacity<=0)continue;
                long qty=Math.min(capacity,remaining);
                allocations.add(new long[]{alloc.getKey(),sku,qty});
                remaining-=qty;
            }
            if(remaining>0){
                log.warn("[{}] partial return restock exceeds original deduction caseId={} sku={} remaining={} deducted={} restocked={}",
                        o.orderNo(),c.id(),sku,remaining,deducted,restocked);
                bad("AFTERSALE_RESTOCK","可售回库数量超过原仓扣减数量，须人工核实库存");
            }
        }
        allocations.sort(Comparator.comparingLong((long[] a)->a[0]).thenComparingLong(a->a[1]));
        var warehouseIds=WarehouseStockLocks.orderedIds(
                allocations.stream().map(a->a[0]).toList());
        var locked=WarehouseStockLocks.warehousesShared(jdbc,m,warehouseIds);
        if(locked.size()!=warehouseIds.size())bad("WAREHOUSE_NOT_FOUND","原仓库不存在");
        if(locked.stream().anyMatch(w->w.status()!=1))bad("WAREHOUSE_DISABLED","原仓库已停用");
        WarehouseStockLocks.stockRows(jdbc,m,allocations.stream()
                .map(a->new WarehouseStockLocks.StockKey(a[0],a[1])).toList());
        for(long[] alloc:allocations){
            warehouse.applyAftersaleRestock(m,alloc[0],alloc[1],alloc[2],c.id(),actor);
            log.info("[{}] partial return restocked caseId={} warehouse={} sku={} qty={}",
                    o.orderNo(),c.id(),alloc[0],alloc[1],alloc[2]);
            opLog(m,actor,"RESTOCK",c.id(),"["+o.orderNo()+"] 部分退货可售回原仓 仓"+alloc[0]+" SKU"+alloc[1]+" 数量"+alloc[2]);
        }
        event(m,c.id(),"STAFF",actor,"RESTOCK");
    }
    public Case approve(long m,long id,long actor,String note){
        String n=note(note,255);
        return tx.execute(s->approveInTx(m,id,actor,n));
    }
    // Finance approval body; caller must already hold a transaction. Split
    // out so consumer cancel (autoApproveCancelRefund) can cancel
    // fulfillment, create the case and write the local refund obligation in
    // ONE transaction instead of committing the cancellation first.
    private Case approveInTx(long m,long id,long actor,String n){
            Order o=lockCaseOrder(m,id);Case c=require(m,id,true);
            if("APPROVED".equals(c.status())){if(actor==0||(Objects.equals(c.financeBy(),actor)&&n.equals(c.financeNote())))return c;bad("AFTERSALE_STATE","资金已审批");}
            // System auto-approval (consumer cancel, actor 0) bypasses the
            // independence rule by design; staff approval never does.
            if(actor!=0&&(Objects.equals(c.reviewedBy(),actor)||Objects.equals(c.inspectedBy(),actor)))bad("AFTERSALE_SELF_REVIEW","资金审批人与商家审核及验收人必须独立");
            // V45-3: shipped/signed per-SKU partial refunds must be inspected
            // per line before money moves; unshipped ones are rejected below.
            boolean partialReturn=partialReturnFlow(m,o,c);
            boolean needsInspection="RETURN_REFUND".equals(c.type())||partialReturn
                ||("EXCHANGE".equals(c.type())&&!Set.of("UNFULFILLED","PACKED").contains(o.fulfillment()));
            if(needsInspection?!"INSPECTED".equals(c.status()):!"ACCEPTED".equals(c.status()))bad("AFTERSALE_STATE","尚未完成售后审核或退货验收");
            // V45-3 defense in depth: a per-SKU partial case created before
            // the submit guard (or against a since-regressed order) must
            // never approve money-only while the order is still unshipped.
            boolean perSkuPartial="PARTIAL_REFUND".equals(c.type())&&hasItems(m,id);
            if(perSkuPartial&&Set.of("UNFULFILLED","PACKED").contains(o.fulfillment())){
                log.error("[{}] unshipped per-SKU partial approve blocked caseId={} fulfillment={}",
                        o.orderNo(),id,o.fulfillment());
                bad("AFTERSALE_UNSHIPPED_PARTIAL","订单尚未发货，不能按商品部分退款；请整单取消退款，或发货后申请退货退款");
            }
            Funding funding=validatePayment(m,o,c.type(),c.amount());
            // Per-SKU partial refunds carry aftersale_item rows; the
            // unshipped-part partial (no item rows yet) cancels packages and
            // writes the quantity occupation itself.
            if("PARTIAL_REFUND".equals(c.type())&&!perSkuPartial)preparePartialRefund(m,o,c,actor);
            if(partialReturn)restockSellable(m,o,c,actor);
            if("REFUND_ONLY".equals(c.type())){
                var tasks=jdbc.query("SELECT id,status FROM shipping_task WHERE merchant_id=? AND order_id=? FOR UPDATE",(r,k)->new Task(r.getLong(1),r.getString(2)),m,o.id());
                for(Task t:tasks){
                    if(!"CANCELLED".equals(t.status())||!jdbc.query("SELECT id FROM logistics_waybill WHERE merchant_id=? AND task_id=? AND status='ACTIVE' FOR UPDATE",(r,k)->r.getLong(1),m,t.id()).isEmpty())bad("AFTERSALE_SHIPPING","先取消未发货任务并核实外部运单");
                }
                if("MULTI".equals(o.fulfillmentMode())){
                    requireNoShippedPackage(m,o);
                    // Unshipped MULTI: unresolved package labels / ACTIVE package
                    // waybills must be reconciled/cancelled before money moves,
                    // mirroring the SINGLE shipping_task check above.
                    var unresolved=jdbc.query("""
                        SELECT l.id FROM logistics_package_label_order l
                        JOIN logistics_package p ON p.merchant_id=l.merchant_id
                          AND p.fulfillment_id=l.fulfillment_id AND p.id=l.package_id
                        WHERE l.merchant_id=? AND p.order_id=? AND l.status IN ('PENDING','UNKNOWN')
                        ORDER BY l.fulfillment_id,l.package_id,l.id FOR UPDATE
                        """,(r,k)->r.getLong(1),m,o.id());
                    if(!unresolved.isEmpty()){
                        log.warn("[{}] aftersale approve blocked: unresolved package labels {}",o.orderNo(),unresolved);
                        bad("AFTERSALE_PACKAGE_LABEL_UNKNOWN","包裹电子面单申请仍在处理中或结果未知，须先核对外部运单");
                    }
                    var activeWaybills=jdbc.query("""
                        SELECT w.id FROM logistics_package_waybill w
                        JOIN logistics_package p ON p.merchant_id=w.merchant_id
                          AND p.fulfillment_id=w.fulfillment_id AND p.id=w.package_id
                        WHERE w.merchant_id=? AND p.order_id=? AND w.status='ACTIVE'
                        ORDER BY w.fulfillment_id,w.package_id,w.id FOR UPDATE
                        """,(r,k)->r.getLong(1),m,o.id());
                    if(!activeWaybills.isEmpty()){
                        log.warn("[{}] aftersale approve blocked: active package waybills {}",o.orderNo(),activeWaybills);
                        bad("AFTERSALE_PACKAGE_WAYBILL_ACTIVE","仍有有效包裹电子面单，须先取消并核实所有包裹运单");
                    }
                }
                // P1 B2: mirror consumer cancel — a whole-order refund
                // approval cancels the unshipped packages/tasks in the same
                // transaction, so no WAITING task survives the refund
                // obligation. Idempotent when consumer cancel already did
                // it. Inventory is untouched; manual restock restores it.
                UnshippedFulfillmentCanceller.cancel(jdbc,m,o.id(),o.orderNo(),actor,id,
                    "["+o.orderNo()+"/%s] 整单售后退款资金审批，取消未发货包裹",
                    "["+o.orderNo()+"] 整单售后退款资金审批，取消未发货任务",true);
            }
String refund=null;
            List<String> refundNos=new ArrayList<>();
            if(c.amount().signum()>0){
                String refundReason=switch(c.type()){
                    case "PARTIAL_REFUND"->"部分退款";
                    case "EXCHANGE"->"换货差价退款";
                    default->"整单售后退款";
                };
                if("SHARE".equals(funding.channel())){
                    // V55: split across the original share payments, latest
                    // leg first, each capped at its refundable amount. The
                    // idempotency key is per (case, leg) so a replayed
                    // approval can never enqueue a leg twice.
                    BigDecimal remaining=c.amount();
                    for(ShareLeg leg:funding.legs()){
                        if(remaining.signum()<=0)break;
                        if(leg.refundable().signum()<=0)continue;
                        BigDecimal part=remaining.min(leg.refundable());
                        refundNos.add(ShareOrderHooks.enqueueAftersaleRefund(jdbc,m,
                            funding.shareOrderId(),funding.customerId(),leg.paymentId(),part,
                            refundReason,id,actor,"aftersale-"+id+"-"+leg.paymentId()));
                        remaining=remaining.subtract(part);
                    }
                    if(remaining.signum()>0){
                        log.error("[{}] aftersale approve blocked: share legs refundable shortfall {} caseId={}",o.orderNo(),remaining,id);
                        bad("AFTERSALE_REFUND_EXCEEDED","分享预付可退金额不足，须人工核实");
                    }
                }else{
                    refund=UUID.randomUUID().toString().replace("-","");
                    jdbc.update("INSERT INTO payment_refund(merchant_id,payment_id,operator_id,idempotency_key,out_refund_no,amount,reason) VALUES(?,?,?,?,?,?,?)",m,funding.payment().id(),actor,"aftersale-"+refund,refund,c.amount(),refundReason);
                    refundNos.add(refund);
                }
            }
            jdbc.update("UPDATE aftersale_case SET status='APPROVED',finance_by=?,finance_note=?,refund_no=?,refund_channel=? WHERE merchant_id=? AND id=?",actor,n,refund,funding.channel(),m,id);
            event(m,id,actor==0?"SYSTEM":"STAFF",actor,"FINANCE_APPROVE");
            opLog(m,actor,"FINANCE_APPROVE",id,"["+o.orderNo()+"] 售后资金审批 "+c.type()+" 金额"+c.amount()+" 通道"+funding.channel()+" 退款单"+refundNos);
            log.info("[{}] aftersale finance approved caseId={} type={} channel={} refundNos={}",o.orderNo(),id,c.type(),funding.channel(),refundNos);
            return require(m,id,false);
    }
    public record ItemQty(long orderItemId,int quantity){}
    private boolean hasItems(long m,long caseId){
        return !jdbc.query("SELECT id FROM aftersale_item WHERE merchant_id=? AND case_id=? LIMIT 1",
                (r,n)->r.getLong(1),m,caseId).isEmpty();
    }
    // Quantity already claimed by earlier cases of this order line (rejected /
    // cancelled cases free their quantity again).
    private long claimedQty(long m,long orderItemId){
        Long q=jdbc.queryForObject("""
            SELECT COALESCE(SUM(ai.quantity),0) FROM aftersale_item ai
            JOIN aftersale_case c ON c.merchant_id=ai.merchant_id AND c.id=ai.case_id
            WHERE ai.merchant_id=? AND ai.order_item_id=? AND c.status NOT IN ('REJECTED','CANCELLED')
            """,Long.class,m,orderItemId);
        return q==null?0:q;
    }
    private record OrderLine(long id,long skuId,long productId,BigDecimal unitPrice,int quantity){}
    private OrderLine orderLine(long m,long orderId,long orderItemId){
        return jdbc.query("""
            SELECT id,sku_id,product_id,unit_price,quantity FROM sales_order_item
            WHERE merchant_id=? AND order_id=? AND id=? FOR UPDATE
            """,r->r.next()?new OrderLine(r.getLong(1),r.getLong(2),r.getLong(3),r.getBigDecimal(4),r.getInt(5)):null,
            m,orderId,orderItemId);
    }
    // Line amount with the order discount allocated pro-rata by item amount;
    // original shipping fee is never refunded on a partial refund.
    private BigDecimal allocated(Order o,BigDecimal lineAmount){
        BigDecimal amount=lineAmount;
        if(o.itemAmount().signum()>0&&o.discountAmount().signum()>0)
            amount=lineAmount.multiply(o.itemAmount().subtract(o.discountAmount()))
                .divide(o.itemAmount(),2,java.math.RoundingMode.HALF_UP);
        return amount.setScale(2,java.math.RoundingMode.HALF_UP);
    }
    private Case priorActive(long m,long orderId){
        return jdbc.query(SELECT+" WHERE c.merchant_id=? AND c.order_id=? AND c.active_order_id IS NOT NULL FOR UPDATE OF c",
            r->r.next()?map(r):null,m,orderId);
    }
    /**
     * V51 P1 per-SKU partial refund: selected lines refunded at their paid
     * allocation (discount pro-rata, shipping fee kept). Quantity claimed by
     * earlier cases cannot be refunded again, and validatePayment caps the
     * cumulative SUCCESS + in-flight refunds at the paid amount.
     */
    public ConsumerView submitPartialItems(ConsumerPrincipal p,String no,String reason,List<ItemQty> items){
        String n=note(reason,255);long m=p.merchantId();
        if(items==null||items.isEmpty()||items.size()>100)bad("AFTERSALE_ITEMS","请选择要退的商品");
        return tx.execute(s->{
            Order o=lockOrder(m,no);
            if(o.customer()!=p.customerId())missing();
            if(priorActive(m,o.id())!=null)bad("AFTERSALE_EXISTS","已有售后申请处理中");
            // Partially shipped: the unshipped part refunds through submit()
            // PARTIAL_REFUND, which cancels the unshipped packages first.
            if("PARTIALLY_SHIPPED".equals(o.fulfillment()))
                bad("AFTERSALE_PARTIAL_SHIPMENT","订单已部分发货，未发部分请走整单售后申请退未发部分");
            // V45-3: an unshipped per-SKU partial refund would pay money
            // while the packages/reservations stay live and can still ship
            // (refund + goods). Cancelling only the claimed SKUs out of
            // packed packages/reservations is not supported, so reject and
            // guide to whole-order cancel refund, or return after shipment.
            if(Set.of("UNFULFILLED","PACKED").contains(o.fulfillment())){
                log.warn("[{}] unshipped per-SKU partial refund rejected fulfillment={}",o.orderNo(),o.fulfillment());
                bad("AFTERSALE_UNSHIPPED_PARTIAL","订单尚未发货，不能按商品部分退款；请整单取消退款，或发货后申请退货退款");
            }
            if("SIGNED".equals(o.fulfillment()))requireWithinReturnWindow(o);
            Map<Long,Integer> wanted=new LinkedHashMap<>();
            for(ItemQty item:items){
                if(item==null||item.quantity()<=0||wanted.putIfAbsent(item.orderItemId(),item.quantity())!=null)
                    bad("AFTERSALE_ITEMS","退货商品或数量无效");
            }
            BigDecimal total=BigDecimal.ZERO;
            List<Object[]> rows=new ArrayList<>();
            for(var entry:wanted.entrySet()){
                OrderLine line=orderLine(m,o.id(),entry.getKey());
                if(line==null)bad("AFTERSALE_ITEMS","退货商品不属于该订单");
                long claimed=claimedQty(m,line.id());
                if(entry.getValue()>line.quantity()-claimed){
                    log.warn("[{}] partial refund qty exceeded line={} want={} ordered={} claimed={}",
                            o.orderNo(),line.id(),entry.getValue(),line.quantity(),claimed);
                    bad("AFTERSALE_ITEMS","退货数量超过可退数量");
                }
                BigDecimal amount=allocated(o,line.unitPrice().multiply(BigDecimal.valueOf(entry.getValue())));
                if(amount.signum()<=0)bad("AFTERSALE_ITEMS","退货金额异常，请联系商家核实");
                total=total.add(amount);
                rows.add(new Object[]{line.id(),line.skuId(),entry.getValue(),amount});
            }
            validatePayment(m,o,"PARTIAL_REFUND",total);
            jdbc.update("INSERT INTO aftersale_case(merchant_id,order_id,customer_id,case_type,reason,amount,source) VALUES(?,?,?,?,?,?,'CONSUMER')",
                m,o.id(),p.customerId(),"PARTIAL_REFUND",n,total);
            long id=Objects.requireNonNull(jdbc.queryForObject("SELECT LAST_INSERT_ID()",Long.class));
            for(Object[] row:rows)
                jdbc.update("INSERT INTO aftersale_item(merchant_id,case_id,order_item_id,sku_id,quantity,amount) VALUES(?,?,?,?,?,?)",
                    m,id,row[0],row[1],row[2],row[3]);
            event(m,id,"CONSUMER",p.customerId(),"SUBMIT_PARTIAL");
            // Shipped/signed only: physical partial return (review
            // instruction -> consumer ships back -> per-line inspection ->
            // refund/restock). Original shipping fee is never refunded.
            log.info("[{}] partial refund submitted caseId={} amount={} lines={} returnFlow={}",
                    o.orderNo(),id,total,rows.size(),Set.of("SHIPPED","SIGNED").contains(o.fulfillment()));
            return consumer(require(m,id,false));
        });
    }
    // Customer exclusive price carries over to the exchange SKU (SKU-specific
    // row wins over product-level); otherwise the SKU/product base price.
    private BigDecimal exchangePrice(long m,long customerId,long productId,long skuId){
        BigDecimal price=jdbc.query("""
            SELECT price FROM customer_product_price
            WHERE merchant_id=? AND customer_id=? AND product_id=? AND status=1
              AND (sku_id=? OR sku_id IS NULL)
              AND (effective_from IS NULL OR effective_from<=NOW(3))
              AND (effective_to IS NULL OR effective_to>NOW(3))
            ORDER BY (sku_id IS NULL) ASC,id DESC LIMIT 1
            """,r->r.next()?r.getBigDecimal(1):null,m,customerId,productId,skuId);
        if(price!=null)return price;
        return jdbc.query("""
            SELECT COALESCE(s.base_price,p.base_price) FROM product_sku s
            JOIN product p ON p.merchant_id=s.merchant_id AND p.id=s.product_id
            WHERE s.merchant_id=? AND s.id=? AND s.deleted=0
            """,r->r.next()?r.getBigDecimal(1):null,m,skuId);
    }
    /**
     * V51 P1 exchange (多退少补): difference = new SKU exclusive price minus
     * the original line's paid allocation. A negative difference refunds
     * through the normal finance approval; a positive difference is recorded
     * supplement_status=PENDING for manual collection confirmation.
     * Shipped/signed orders return the goods first (review -> return ->
     * inspection -> approve). Unshipped orders are NOT rewritten in place
     * (reservation/package rewrite is out of scope): the case records the
     * exchange and exclusive-price carry-over, staff cancel and re-order
     * manually, and only the difference moves through this case.
     */
    public ConsumerView submitExchange(ConsumerPrincipal p,String no,String reason,
            long orderItemId,long exchangeSkuId,int quantity){
        String n=note(reason,255);long m=p.merchantId();
        if(quantity<=0||exchangeSkuId<=0)bad("AFTERSALE_EXCHANGE","换货商品或数量无效");
        return tx.execute(s->{
            Order o=lockOrder(m,no);
            if(o.customer()!=p.customerId())missing();
            if(priorActive(m,o.id())!=null)bad("AFTERSALE_EXISTS","已有售后申请处理中");
            if("SIGNED".equals(o.fulfillment()))requireWithinReturnWindow(o);
            OrderLine line=orderLine(m,o.id(),orderItemId);
            if(line==null)bad("AFTERSALE_EXCHANGE","换货商品不属于该订单");
            if(quantity>line.quantity()-claimedQty(m,line.id()))
                bad("AFTERSALE_EXCHANGE","换货数量超过可换数量");
            var sku=jdbc.query("""
                SELECT s.product_id,s.status FROM product_sku s
                JOIN product p ON p.merchant_id=s.merchant_id AND p.id=s.product_id
                WHERE s.merchant_id=? AND s.id=? AND s.deleted=0 AND p.status=1 AND p.deleted=0
                """,r->r.next()?new long[]{r.getLong(1),r.getLong(2)}:null,m,exchangeSkuId);
            if(sku==null||sku[1]!=1)bad("AFTERSALE_EXCHANGE","换入商品不可用");
            BigDecimal newPrice=exchangePrice(m,p.customerId(),sku[0],exchangeSkuId);
            if(newPrice==null||newPrice.signum()<=0)bad("AFTERSALE_EXCHANGE","换入商品未配置价格，请联系商家处理");
            BigDecimal original=allocated(o,line.unitPrice().multiply(BigDecimal.valueOf(quantity)));
            BigDecimal diff=newPrice.multiply(BigDecimal.valueOf(quantity)).subtract(original)
                .setScale(2,java.math.RoundingMode.HALF_UP);
            BigDecimal refundAmount=diff.signum()<0?diff.negate():BigDecimal.ZERO;
            String supplement=diff.signum()>0?"PENDING":diff.signum()<0?"REFUND":"NONE";
            validatePayment(m,o,"EXCHANGE",refundAmount);
            jdbc.update("""
                INSERT INTO aftersale_case(merchant_id,order_id,customer_id,case_type,reason,amount,
                    exchange_sku_id,exchange_diff_amount,supplement_status,source)
                VALUES(?,?,?,?,?,?,?,?,?,'CONSUMER')
                """,m,o.id(),p.customerId(),"EXCHANGE",n,refundAmount,exchangeSkuId,diff,supplement);
            long id=Objects.requireNonNull(jdbc.queryForObject("SELECT LAST_INSERT_ID()",Long.class));
            jdbc.update("INSERT INTO aftersale_item(merchant_id,case_id,order_item_id,sku_id,quantity,amount) VALUES(?,?,?,?,?,?)",
                m,id,line.id(),line.skuId(),quantity,original);
            event(m,id,"CONSUMER",p.customerId(),"SUBMIT_EXCHANGE");
            boolean unshipped=Set.of("UNFULFILLED","PACKED").contains(o.fulfillment());
            log.info("[{}] exchange submitted caseId={} sku={} diff={} supplement={} unshipped={}",
                    o.orderNo(),id,exchangeSkuId,diff,supplement,unshipped);
            if(unshipped)log.warn("[{}] unshipped exchange caseId={} needs manual cancel-and-reorder with exclusive price carried over",
                    o.orderNo(),id);
            return consumer(require(m,id,false));
        });
    }
    // V6-14: CANCELLED / REJECTED are terminal for supplement collection.
    // APPROVED is not: the established flow finance-approves the exchange
    // first and confirms the offline supplement afterwards.
    private static boolean supplementTerminal(Case c){
        return Set.of("CANCELLED","REJECTED").contains(c.status());
    }
    // V6-14: a case that reaches a terminal state after its offline
    // supplement was collected keeps supplement_status=PAID (the money was
    // really taken offline) and gains exactly one disposition record:
    // a SUPPLEMENT_DISPOSITION aftersale_event, plus a staff operation log
    // with the amount when a staff actor is involved. Finance settles the
    // pending disposition offline (refund vs offset is a pending business
    // decision, not decided here). Pending queue:
    //   SELECT ... FROM aftersale_case
    //   WHERE case_type='EXCHANGE' AND supplement_status='PAID'
    //     AND status IN ('CANCELLED','REJECTED')
    // Callers invoke this only on the actual terminal transition, inside
    // the same transaction, so replays never duplicate the record.
    private void recordSupplementDisposition(long m,Order o,Case c,String actorType,long actor,String how){
        if(!"EXCHANGE".equals(c.type())||!"PAID".equals(c.supplementStatus()))return;
        event(m,c.id(),actorType,actor,"SUPPLEMENT_DISPOSITION");
        // sys_operation_log.operator_id references staff; a consumer cancel
        // is recorded by the event above (actor_type=CONSUMER) only.
        if("STAFF".equals(actorType))opLog(m,actor,"SUPPLEMENT_DISPOSITION",c.id(),
            "["+o.orderNo()+"] 换货补差价线下已收款 "+c.exchangeDiffAmount()+"，"+how+"后待财务处置（退还/抵扣待业务确认）");
        log.warn("[{}] exchange supplement disposition pending caseId={} diff={} how={} actorType={} actor={}",
                o.orderNo(),c.id(),c.exchangeDiffAmount(),how,actorType,actor);
    }
    // Manual confirmation that the exchange supplement was collected
    // offline. This is an offline registration only: no WeChat payment is
    // created or deducted, and no payment_transaction / payment_refund row
    // is written for the supplement. Terminal cases (cancelled/rejected)
    // must not gain a new collection record, even as an idempotent replay
    // of an earlier collection; a repeat confirmation on a live case is
    // idempotent and writes no second record. Confirmation, cancel and
    // reject all serialize on the sales_order + case row locks, so a race
    // resolves to exactly one of: collected-then-terminal (disposition
    // record) or terminal-then-blocked (no collection record).
    public Case confirmSupplement(long m,long id,long actor,String note){
        String n=note(note,255);
        return tx.execute(s->{
            Order o=lockCaseOrder(m,id);Case c=require(m,id,true);
            if(supplementTerminal(c))
                bad("AFTERSALE_SUPPLEMENT_STATE","售后单已撤销或驳回，不能再确认线下补差收款");
            if("PAID".equals(c.supplementStatus()))return c;
            if(!"EXCHANGE".equals(c.type())||!"PENDING".equals(c.supplementStatus())
                    ||c.exchangeDiffAmount()==null||c.exchangeDiffAmount().signum()<=0)
                bad("AFTERSALE_SUPPLEMENT","该售后单没有待补差价");
            int changed=jdbc.update("""
                UPDATE aftersale_case SET supplement_status='PAID'
                WHERE merchant_id=? AND id=? AND supplement_status='PENDING'
                  AND status NOT IN ('CANCELLED','REJECTED')
                """,m,id);
            if(changed!=1)bad("AFTERSALE_SUPPLEMENT_STATE","售后单状态已变化，不能确认线下补差收款");
            event(m,id,"STAFF",actor,"SUPPLEMENT_PAID");
            opLog(m,actor,"SUPPLEMENT_PAID",id,"["+o.orderNo()+"] 换货补差价线下收款登记确认 "
                    +c.exchangeDiffAmount()+"（线下登记，非微信扣款）"+n);
            log.info("[{}] exchange supplement offline collection registered caseId={} diff={} actor={}",
                    o.orderNo(),id,c.exchangeDiffAmount(),actor);
            return require(m,id,false);
        });
    }
    /**
     * V51 P1 consumer cancel of a paid-but-unshipped order (PACKED included,
     * free of charge): create/reuse the REFUND_ONLY case, cancel shipping
     * tasks and unshipped packages, then system review + system finance
     * approval (actor 0). Unresolved/ACTIVE labels block with an explicit
     * error instead of refunding against a live waybill. The caller executes
     * the approved refund remotely AFTER this returns, i.e. after commit.
     * Returns the APPROVED case.
     *
     * B batch #4: cancelling fulfillment, creating/reusing the case, system
     * review, finance approval and writing the local refund obligation
     * (payment_refund / share legs) all commit or roll back together in one
     * READ_COMMITTED transaction under the sales_order row lock. Previously
     * the cancellation committed first and approve() ran in a second
     * transaction, so an approval failure or process crash in between left
     * a permanently CANCELLED fulfillment with no refund obligation.
     * Re-entry is idempotent: a duplicate/concurrent cancel serializes on
     * the order lock, then sees the APPROVED REFUND_ONLY case and returns
     * it without writing a second refund.
     */
    public Case autoApproveCancelRefund(long m,String orderNo,long customerId){
        return tx.execute(s->{
            Order o=lockOrder(m,orderNo);
            if(o.customer()!=customerId)missing();
            if(!"PAID".equals(o.status())||!Set.of("UNFULFILLED","PACKED").contains(o.fulfillment())){
                if(Set.of("PARTIALLY_SHIPPED","SHIPPED","SIGNED").contains(o.fulfillment())
                        ||Set.of("SHIPPED","COMPLETED").contains(o.status()))
                    bad("ORDER_CANCEL_SHIPPED","订单已发货，不能直接取消，请申请售后退货退款");
                bad("ORDER_CANCEL_STATE","当前订单状态不能取消");
            }
            Case prior=priorActive(m,o.id());
            if(prior!=null){
                if("APPROVED".equals(prior.status())&&"REFUND_ONLY".equals(prior.type()))
                    return approveInTx(m,prior.id(),0,"系统自动资金审批");
                if(!"REFUND_ONLY".equals(prior.type())||!"PENDING".equals(prior.status()))
                    bad("AFTERSALE_EXISTS","已有售后申请处理中，不能直接取消");
            }
            validatePayment(m,o,"REFUND_ONLY",o.payable());
            requireNoUnresolvedLabels(m,o);
            // Create/reuse the case BEFORE cancelling packages so every
            // cancelled package can be linked to this case in the same
            // transaction (aftersale_cancelled_package, V56).
            long id;
            if(prior==null){
                jdbc.update("""
                    INSERT INTO aftersale_case(merchant_id,order_id,customer_id,case_type,status,reason,amount,
                        reviewed_by,review_note,source)
                    VALUES(?,?,?,'REFUND_ONLY','ACCEPTED','消费者取消订单自动退款',?,0,'系统自动审核','CANCEL')
                    """,m,o.id(),customerId,o.payable());
                id=Objects.requireNonNull(jdbc.queryForObject("SELECT LAST_INSERT_ID()",Long.class));
                event(m,id,"SYSTEM",0,"AUTO_CANCEL");
            }else{
                id=prior.id();
                jdbc.update("""
                    UPDATE aftersale_case SET status='ACCEPTED',reviewed_by=0,review_note='系统自动审核',source='CANCEL'
                    WHERE merchant_id=? AND id=?
                    """,m,id);
                event(m,id,"SYSTEM",0,"AUTO_CANCEL");
            }
            cancelUnshippedFulfillment(m,o,0,id);
            Case approved=approveInTx(m,id,0,"系统自动资金审批");
            log.info("[{}] consumer cancel auto-approved aftersale caseId={} amount={}",o.orderNo(),id,o.payable());
            return approved;
        });
    }
    // V56 structured link: record that this case cancelled this package.
    // Written in the approval transaction; the (merchant,package) primary
    // key makes a package claimable by exactly one case, so partial-refund
    // restock aggregates exactly these packages and nothing else.
    private void linkCancelledPackage(long m,long caseId,long packageId,long fulfillmentId,
            long orderId,long warehouseId){
        if(caseId<=0)return;
        jdbc.update("""
            INSERT INTO aftersale_cancelled_package
                (merchant_id,case_id,package_id,fulfillment_id,order_id,warehouse_id)
            VALUES(?,?,?,?,?,?)
            """,m,caseId,packageId,fulfillmentId,orderId,warehouseId);
    }
    // Unresolved (PENDING/UNKNOWN) labels and ACTIVE waybills, SINGLE and
    // MULTI, must be reconciled/cancelled before a cancel refund moves money.
    private void requireNoUnresolvedLabels(long m,Order o){
        var labels=new ArrayList<Long>();
        labels.addAll(jdbc.query("""
            SELECT l.id FROM logistics_label_order l
            JOIN shipping_task t ON t.merchant_id=l.merchant_id AND t.id=l.task_id
            WHERE l.merchant_id=? AND t.order_id=? AND l.status IN ('PENDING','UNKNOWN')
            ORDER BY l.task_id,l.id FOR UPDATE
            """,(r,k)->r.getLong(1),m,o.id()));
        labels.addAll(jdbc.query("""
            SELECT l.id FROM logistics_package_label_order l
            JOIN logistics_package p ON p.merchant_id=l.merchant_id
              AND p.fulfillment_id=l.fulfillment_id AND p.id=l.package_id
            WHERE l.merchant_id=? AND p.order_id=? AND l.status IN ('PENDING','UNKNOWN')
            ORDER BY l.fulfillment_id,l.package_id,l.id FOR UPDATE
            """,(r,k)->r.getLong(1),m,o.id()));
        if(!labels.isEmpty()){
            log.warn("[{}] cancel blocked: unresolved labels {}",o.orderNo(),labels);
            bad("ORDER_CANCEL_LABEL_UNKNOWN","电子面单申请仍在处理中或结果未知，须先核对外部运单后才能取消退款");
        }
        var waybills=new ArrayList<Long>();
        waybills.addAll(jdbc.query("""
            SELECT w.id FROM logistics_waybill w
            JOIN shipping_task t ON t.merchant_id=w.merchant_id AND t.id=w.task_id
            WHERE w.merchant_id=? AND t.order_id=? AND w.status='ACTIVE'
            ORDER BY w.task_id,w.id FOR UPDATE
            """,(r,k)->r.getLong(1),m,o.id()));
        waybills.addAll(jdbc.query("""
            SELECT w.id FROM logistics_package_waybill w
            JOIN logistics_package p ON p.merchant_id=w.merchant_id
              AND p.fulfillment_id=w.fulfillment_id AND p.id=w.package_id
            WHERE w.merchant_id=? AND p.order_id=? AND w.status='ACTIVE'
            ORDER BY w.fulfillment_id,w.package_id,w.id FOR UPDATE
            """,(r,k)->r.getLong(1),m,o.id()));
        if(!waybills.isEmpty()){
            log.warn("[{}] cancel blocked: active waybills {}",o.orderNo(),waybills);
            bad("ORDER_CANCEL_WAYBILL_ACTIVE","仍有有效电子面单，须先取消面单后才能取消退款");
        }
    }
    // Cancels SINGLE shipping tasks and MULTI unshipped packages/tasks so
    // nothing can ship after the cancel refund. Caller holds the order lock
    // and has already verified no unresolved/ACTIVE labels.
    private void cancelUnshippedFulfillment(long m,Order o,long actor,long caseId){
        UnshippedFulfillmentCanceller.cancel(jdbc,m,o.id(),o.orderNo(),actor,caseId,
            "["+o.orderNo()+"/%s] 消费者取消订单自动退款，取消未发货包裹",
            "["+o.orderNo()+"] 消费者取消订单自动退款，取消未发货任务",true);
    }
    /**
     * V51 P1 system-created return case for intercept returns and refusals:
     * goods are already on their way back, so the case starts RETURN_SENT
     * and refunds only after inspection + finance approval. Refusals deduct
     * the original shipping fee; intercept returns refund in full.
     *
     * V6-02/22: the order must still fit whole-order case creation BEFORE
     * the case exists. The old flow capped the amount at the refundable
     * remainder after historical refunds and created a RETURN_SENT case
     * that inspection then always rejected (whole-order validation refuses
     * any historical successful refund), leaving a stuck case occupying
     * the active slot. The remainder's shipping-fee composition is also
     * undecided (paid 100, shipping 10, already refunded 30: refund 70, or
     * 60 if the first refund never returned the shipping fee), so any
     * historical refund occupation — successful or in flight, either
     * channel — routes to a traceable manual-review record instead of a
     * case or a silently dropped return event. Share price-difference
     * refunds are not aftersale occupation and do not block creation.
     * An existing active RETURN_REFUND case from the same source is the
     * idempotent reuse; any other active case is never reported as the
     * linked case. Returns the case id, or null when manual handling is
     * required (recorded in aftersale_manual_review) or nothing applies.
     */
    public Long createSystemReturnCase(long m,long orderId,String source,String returnCarrier,
            String returnTracking,String reason){
        return tx.execute(s->{
            String orderNo=jdbc.query("SELECT order_no FROM sales_order WHERE merchant_id=? AND id=?",
                r->r.next()?r.getString(1):null,m,orderId);
            if(orderNo==null)return null;
            Order o=lockOrder(m,orderNo);
            String tracking=returnTracking==null||returnTracking.isBlank()?null
                :returnTracking.trim().toUpperCase(Locale.ROOT);
            if(tracking!=null&&tracking.length()>64)tracking=tracking.substring(0,64);
            Case prior=priorActive(m,o.id());
            if(prior!=null){
                if("RETURN_REFUND".equals(prior.type())&&source.equals(prior.source())){
                    log.info("[{}] system return case reused: active case {} source={}",
                            o.orderNo(),prior.id(),source);
                    return prior.id();
                }
                log.warn("[{}] system return event needs manual review: active case {} type={} status={} caseSource={} eventSource={}",
                        o.orderNo(),prior.id(),prior.type(),prior.status(),prior.source(),source);
                recordManualReview(m,o,source,"ACTIVE_CASE_OTHER",
                    "退回事件到达时已有其他类型活动售后单 #"+prior.id()+"（"+prior.type()+"/"+prior.status()
                        +"/"+prior.source()+"），未自动关联；请核实退回实物与该单处理结果后人工退款/回库",
                    returnCarrier,tracking);
                return null;
            }
            if(!Set.of("SHIPPED","COMPLETED").contains(o.status())
                    ||!"PAID".equals(o.payment())||o.reviewReason()!=null){
                // Already closed/refunded orders need no case and no noise;
                // anything else is a return event staff must see.
                if(Set.of("REFUNDED","CLOSED").contains(o.status())){
                    log.info("[{}] system return case skipped: order already {} source={}",
                            o.orderNo(),o.status(),source);
                    return null;
                }
                log.warn("[{}] system return event needs manual review: status={} payment={} source={}",
                        o.orderNo(),o.status(),o.payment(),source);
                recordManualReview(m,o,source,"ORDER_STATE",
                    "退回事件到达时订单状态 "+o.status()+"/"+o.fulfillment()+" 付款 "+o.payment()
                        +" 不符合整单退货建案条件，请人工核实实物与退款",
                    returnCarrier,tracking);
                return null;
            }
            BigDecimal amount=o.payable();
            if("REFUSAL".equals(source))amount=amount.subtract(o.shippingFee());
            amount=amount.setScale(2,java.math.RoundingMode.HALF_UP);
            if(amount.signum()<=0){
                log.warn("[{}] system return event needs manual review: amount={} payable={} shipping={} source={}",
                        o.orderNo(),amount,o.payable(),o.shippingFee(),source);
                recordManualReview(m,o,source,"AMOUNT_NONPOSITIVE",
                    "应付 "+o.payable()+" 扣运费 "+o.shippingFee()+" 后可退金额不为正，请人工核实",
                    returnCarrier,tracking);
                return null;
            }
            // Full pre-validation with the same rules inspection/approval
            // will apply (funding channel, abnormal/in-flight payment,
            // historical successful refund, cumulative cap). A failure here
            // must not become a stuck RETURN_SENT case.
            try{
                validatePayment(m,o,"RETURN_REFUND",amount);
            }catch(BusinessException ex){
                log.warn("[{}] system return event needs manual review: validation {} {} source={}",
                        o.orderNo(),ex.getCode(),ex.getMessage(),source);
                BigDecimal[] occupation=refundOccupation(m,o);
                recordManualReview(m,o,source,"VALIDATION_"+ex.getCode(),
                    "建案前校验未通过（"+ex.getCode()+"："+ex.getMessage()+"），应付 "+o.payable()
                        +" 运费 "+o.shippingFee()+" 历史退款占用 "+occupation[0]
                        +"（其中成功 "+occupation[1]+"）；未自动建案，请核对前次款项构成与运费规则后人工处理",
                    returnCarrier,tracking);
                return null;
            }
            // validatePayment caps cumulative refunds but still admits an
            // in-flight/abnormal occupation under the cap; its final
            // outcome and shipping-fee composition are undecided, so any
            // live occupation routes to manual review. Superseded attempts
            // are replaced rows and never count.
            BigDecimal[] occupation=refundOccupation(m,o);
            if(occupation[0].signum()>0){
                log.warn("[{}] system return event needs manual review: historical refund occupation={} success={} source={} payable={} shipping={}",
                        o.orderNo(),occupation[0],occupation[1],source,o.payable(),o.shippingFee());
                recordManualReview(m,o,source,"HISTORICAL_REFUND",
                    "已有历史退款占用 "+occupation[0]+"（其中成功 "+occupation[1]+"），应付 "+o.payable()
                        +" 运费 "+o.shippingFee()+"；前次退款是否含运费未决，未自动按余额建案，"
                        +"请核对前次款项构成与运费规则后人工退款/回库",
                    returnCarrier,tracking);
                return null;
            }
            jdbc.update("""
                INSERT INTO aftersale_case(merchant_id,order_id,customer_id,case_type,status,reason,amount,
                    reviewed_by,review_note,return_instruction,return_carrier,return_tracking,source)
                VALUES(?,?,?,'RETURN_REFUND','RETURN_SENT',?,?,0,'系统自动受理','系统自动建案，等待退回验收后退款',?,?,?)
                """,m,o.id(),o.customer(),note(reason,255),amount,returnCarrier,tracking,source);
            long id=Objects.requireNonNull(jdbc.queryForObject("SELECT LAST_INSERT_ID()",Long.class));
            event(m,id,"SYSTEM",0,"SYSTEM_CREATE");
            log.info("[{}] system return case created caseId={} source={} amount={} returnTracking={}",
                    o.orderNo(),id,source,amount,tracking);
            return id;
        });
    }
    // Live refund occupation by funding channel: {total, successful}.
    // SHARE counts only AFTERSALE legs (price-difference/reject/duplicate
    // refunds are separate money); PAYMENT counts every live payment_refund.
    // Superseded rows are excluded on both channels.
    private BigDecimal[] refundOccupation(long m,Order o){
        Long shareSuccess=jdbc.queryForObject("""
            SELECT COUNT(*) FROM share_payment_transaction p
            JOIN share_order so ON so.merchant_id=p.merchant_id AND so.id=p.share_order_id
            WHERE p.merchant_id=? AND so.sales_order_id=? AND so.status='PAID'
              AND p.status='SUCCESS'
            """,Long.class,m,o.id());
        if(shareSuccess!=null&&shareSuccess>0){
            return jdbc.query("""
                SELECT COALESCE(SUM(r.amount),0),
                       COALESCE(SUM(CASE WHEN r.status='SUCCESS' THEN r.amount ELSE 0 END),0)
                FROM share_payment_refund r
                JOIN share_order so ON so.merchant_id=r.merchant_id AND so.id=r.share_order_id
                WHERE r.merchant_id=? AND so.sales_order_id=? AND so.status='PAID'
                  AND r.refund_type='AFTERSALE' AND r.superseded=0
                """,r->r.next()?new BigDecimal[]{r.getBigDecimal(1),r.getBigDecimal(2)}
                    :new BigDecimal[]{BigDecimal.ZERO,BigDecimal.ZERO},m,o.id());
        }
        return jdbc.query("""
            SELECT COALESCE(SUM(r.amount),0),
                   COALESCE(SUM(CASE WHEN r.status='SUCCESS' THEN r.amount ELSE 0 END),0)
            FROM payment_refund r
            JOIN payment_transaction p ON p.merchant_id=r.merchant_id AND p.id=r.payment_id
            WHERE r.merchant_id=? AND p.order_id=? AND r.superseded=0
            """,r->r.next()?new BigDecimal[]{r.getBigDecimal(1),r.getBigDecimal(2)}
                :new BigDecimal[]{BigDecimal.ZERO,BigDecimal.ZERO},m,o.id());
    }
    // Traceable manual-review record (V57). Upsert on the unique
    // (merchant, order, source, reason) key: callback redelivery refreshes
    // the detail instead of duplicating, and a DONE row reopens if the same
    // event recurs after staff handled it.
    private void recordManualReview(long m,Order o,String source,String reasonCode,String detail,
            String returnCarrier,String returnTracking){
        String safeDetail=detail.length()>500?detail.substring(0,500):detail;
        jdbc.update("""
            INSERT INTO aftersale_manual_review
                (merchant_id,order_id,source,reason_code,detail,return_carrier,return_tracking,status)
            VALUES(?,?,?,?,?,?,?,'PENDING')
            ON DUPLICATE KEY UPDATE detail=VALUES(detail),
                return_carrier=VALUES(return_carrier),return_tracking=VALUES(return_tracking),
                status='PENDING',resolved_at=NULL,updated_at=NOW(3)
            """,m,o.id(),source,reasonCode,safeDetail,returnCarrier,returnTracking);
        log.error("[{}] aftersale manual review recorded source={} reason={} detail={}",
                o.orderNo(),source,reasonCode,safeDetail);
    }
    // Quarantine is a recorded physical disposition, not available inventory.
    public Case closeQuarantine(long m,long id,long actor){
        return tx.execute(s->{
            Order o=lockCaseOrder(m,id);Case c=require(m,id,true);
            if(!"APPROVED".equals(c.status())||!"QUARANTINE".equals(c.disposition())||!"SUCCESS".equals(c.refundStatus()))bad("AFTERSALE_QUARANTINE","须确认隔离商品及退款成功");
            if("REFUNDED".equals(o.status()))return c;
            if(Objects.equals(c.inspectedBy(),actor))bad("AFTERSALE_SELF_REVIEW","隔离结案须独立复核");
            boolean signedOrder="COMPLETED".equals(o.status())&&"SIGNED".equals(o.fulfillment());
            // V6-01: a refusal case legitimately refunds paid-minus-shipping;
            // only that exact deduction (by case source) or a full refund
            // closes quarantine. Any other shortfall stays manual. Closing
            // never touches sellable inventory.
            BigDecimal successful=refundOccupation(m,o)[1];
            boolean fullRefund=successful.compareTo(o.paid())==0;
            boolean refusalDeduction="REFUSAL".equals(c.source())&&o.shippingFee().signum()>0
                &&successful.compareTo(o.paid().subtract(o.shippingFee()))==0;
            if((!"SHIPPED".equals(o.status())||!"SHIPPED".equals(o.fulfillment()))&&!signedOrder
                    ||o.reviewReason()!=null||(!fullRefund&&!refusalDeduction)){
                log.warn("[{}] quarantine close blocked caseId={} source={} successfulRefund={} paid={} shipping={}",
                        o.orderNo(),id,c.source(),successful,o.paid(),o.shippingFee());
                bad("AFTERSALE_ORDER","订单存在异常，须人工核实");
            }
            jdbc.update("UPDATE sales_order SET order_status='REFUNDED',closed_at=NOW(3) WHERE merchant_id=? AND id=?",m,o.id());
            event(m,id,"STAFF",actor,"QUARANTINE_CLOSE");
            opLog(m,actor,"QUARANTINE_CLOSE",id,"["+o.orderNo()+"] 隔离结案 退款"+successful);
            return require(m,id,false);
        });
    }
    // V55 funding source of an order: exactly one channel may fund it.
    // PAYMENT: one normal SUCCESS == payable and no share SUCCESS.
    // SHARE: no normal SUCCESS, the converted share order is PAID, share
    // SUCCESS gross minus non-aftersale refund occupation == payable, and no
    // open (CREATING/PREPAY/UNKNOWN) share attempt. Both sides funded, a net
    // mismatch, or an open share attempt is a conflict for manual handling —
    // never guess which money to refund. Aftersale quota counts only
    // refund_type='AFTERSALE' non-superseded rows (price-difference refunds
    // do not consume it); each leg's refundable amount is the leg amount
    // minus ALL its non-superseded refunds. Whole-order types additionally
    // require zero successful aftersale refunds. A zero-amount exchange only
    // verifies the channel.
    private record ShareLeg(long paymentId,BigDecimal amount,BigDecimal refundable){}
    private record Funding(String channel,Payment payment,long shareOrderId,long customerId,List<ShareLeg> legs){}
    private Funding validatePayment(long m,Order o,String type,BigDecimal amount){
        boolean shipped="RETURN_REFUND".equals(type);
        boolean partial="PARTIAL_REFUND".equals(type);
        boolean exchange="EXCHANGE".equals(type);
        // P0-4: a fully packed MULTI order (fulfillment PACKED, nothing shipped)
        // is still an unshipped whole-order refund. PARTIALLY_SHIPPED never is;
        // it only supports PARTIAL_REFUND of the unshipped part (V51 return P0).
        // Signed/completed orders stay in RETURN_REFUND so an in-flight case
        // submitted before signing does not deadlock when signing lands.
        // V51 P1: per-SKU PARTIAL_REFUND and EXCHANGE are valid before shipment
        // (PAID), in transit and after signing; staff review gates the return.
        boolean unshipped="PAID".equals(o.status())&&Set.of("UNFULFILLED","PACKED").contains(o.fulfillment());
        boolean inTransit="SHIPPED".equals(o.status())&&"SHIPPED".equals(o.fulfillment());
        boolean signed="COMPLETED".equals(o.status())&&"SIGNED".equals(o.fulfillment());
        boolean stateOk;
        if(shipped)stateOk=inTransit||signed;
        else if(partial)stateOk=unshipped||inTransit||signed
            ||("PAID".equals(o.status())&&"PARTIALLY_SHIPPED".equals(o.fulfillment()));
        else if(exchange)stateOk=unshipped||inTransit||signed;
        else stateOk=unshipped;
        if(!stateOk||!"PAID".equals(o.payment())||o.reviewReason()!=null||o.payable().signum()<=0||o.paid().compareTo(o.payable())!=0) {
            if(!partial&&"PARTIALLY_SHIPPED".equals(o.fulfillment())) {
                log.warn("[{}] aftersale blocked: MULTI order partially shipped type={}",o.orderNo(),type);
                bad("AFTERSALE_PARTIAL_SHIPMENT","多仓订单已部分发货，不能按未发货整单售后退款；请联系商家走退货退款审批");
            }
            bad("AFTERSALE_ORDER","仅正常全额已付款订单支持售后");
        }
        if(!shipped&&!partial&&!exchange&&"MULTI".equals(o.fulfillmentMode()))requireNoShippedPackage(m,o);
        BigDecimal want=amount==null?BigDecimal.ZERO:amount;
        boolean whole=!partial&&!exchange;
        boolean channelOnly=exchange&&want.signum()==0;
        var payments=jdbc.query("SELECT id,status,amount,currency,payment_channel,transaction_id FROM payment_transaction WHERE merchant_id=? AND order_id=? ORDER BY id FOR UPDATE",
            (r,n)->new Payment(r.getLong(1),r.getString(2),r.getBigDecimal(3),r.getString(4),r.getString(5),r.getString(6)),m,o.id());
        var successful=payments.stream().filter(x->"SUCCESS".equals(x.status())).toList();
        // Share side: the (unique) share order converted into this order.
        var shareRow=jdbc.query("SELECT id,customer_id,status FROM share_order WHERE merchant_id=? AND sales_order_id=? FOR UPDATE",
            r->r.next()?new Object[]{r.getLong(1),r.getLong(2),r.getString(3)}:null,m,o.id());
        List<ShareLeg> legs=new ArrayList<>();
        BigDecimal shareGross=BigDecimal.ZERO,shareOccupied=BigDecimal.ZERO;
        BigDecimal aftersaleSuccess=BigDecimal.ZERO,aftersaleOccupied=BigDecimal.ZERO;
        boolean openShareAttempt=false;
        long shareOrderId=0,shareCustomerId=0;String shareStatus=null;
        if(shareRow!=null){
            shareOrderId=(Long)shareRow[0];shareCustomerId=(Long)shareRow[1];shareStatus=(String)shareRow[2];
            var attempts=jdbc.query("SELECT id,status,amount,currency,payment_channel,transaction_id FROM share_payment_transaction WHERE merchant_id=? AND share_order_id=? ORDER BY id FOR UPDATE",
                (r,n)->new Payment(r.getLong(1),r.getString(2),r.getBigDecimal(3),r.getString(4),r.getString(5),r.getString(6)),m,shareOrderId);
            for(Payment leg:attempts){
                if(Set.of("CREATING","PREPAY","UNKNOWN").contains(leg.status())){openShareAttempt=true;continue;}
                if(!"SUCCESS".equals(leg.status()))continue;
                if(!"CNY".equals(leg.currency())||!Set.of("WECHAT","MOCK").contains(leg.channel())
                        ||leg.transaction()==null||leg.transaction().isBlank()){
                    log.error("[{}] aftersale blocked: share leg {} identity abnormal channel={}",o.orderNo(),leg.id(),leg.channel());
                    bad("AFTERSALE_PAYMENT_CONFLICT","分享预付支付记录异常，资金来源须人工核实");
                }
                shareGross=shareGross.add(leg.amount());
                BigDecimal legOccupied=BigDecimal.ZERO;
                var rows=jdbc.query("""
                    SELECT amount,status,refund_type FROM share_payment_refund
                    WHERE merchant_id=? AND share_payment_id=? AND superseded=0 FOR UPDATE
                    """,(r,n)->new Object[]{r.getBigDecimal(1),r.getString(2),r.getString(3)},m,leg.id());
                for(Object[] row:rows){
                    legOccupied=legOccupied.add((BigDecimal)row[0]);
                    if("AFTERSALE".equals(row[2])){
                        aftersaleOccupied=aftersaleOccupied.add((BigDecimal)row[0]);
                        if("SUCCESS".equals(row[1]))aftersaleSuccess=aftersaleSuccess.add((BigDecimal)row[0]);
                    }
                }
                shareOccupied=shareOccupied.add(legOccupied);
                BigDecimal refundable=leg.amount().subtract(legOccupied);
                if(refundable.signum()<0){
                    log.error("[{}] aftersale blocked: share leg {} over-refunded amount={} occupied={}",o.orderNo(),leg.id(),leg.amount(),legOccupied);
                    bad("AFTERSALE_PAYMENT_CONFLICT","分享预付退款占用超过原支付金额，须人工核实");
                }
                legs.add(new ShareLeg(leg.id(),leg.amount(),refundable));
            }
        }
        boolean hasNormalSuccess=!successful.isEmpty();
        boolean hasShareSuccess=shareGross.signum()>0;
        if(hasNormalSuccess&&hasShareSuccess){
            log.error("[{}] aftersale blocked: both normal payment and share prepayment SUCCESS gross={} payable={}",o.orderNo(),shareGross,o.payable());
            bad("AFTERSALE_PAYMENT_CONFLICT","订单同时存在普通支付与分享预付成功记录，资金来源冲突，须人工核实");
        }
        if(hasShareSuccess){
            // Net of non-aftersale occupation (price difference / reject /
            // duplicate) must equal the payable; aftersale occupation is the
            // quota checked below, so partial-then-partial stays possible.
            BigDecimal net=shareGross.subtract(shareOccupied.subtract(aftersaleOccupied));
            if(!"PAID".equals(shareStatus)||openShareAttempt||shareCustomerId!=o.customer()
                    ||net.compareTo(o.payable())!=0){
                log.error("[{}] aftersale blocked: share funding conflict status={} openAttempt={} gross={} occupied={} net={} payable={}",
                    o.orderNo(),shareStatus,openShareAttempt,shareGross,shareOccupied,net,o.payable());
                bad("AFTERSALE_PAYMENT_CONFLICT","分享预付金额与订单应付不一致或存在未终结支付尝试，须人工核实");
            }
            if(!channelOnly){
                if(whole&&aftersaleSuccess.signum()>0){
                    log.warn("[{}] aftersale blocked: whole-order type={} with successful aftersale refund {}",o.orderNo(),type,aftersaleSuccess);
                    bad("AFTERSALE_REFUND_EXISTS","已有成功售后退款记录，整单售后请走人工核实");
                }
                if(aftersaleOccupied.add(want).compareTo(o.payable())>0){
                    log.warn("[{}] aftersale blocked: share refund cap occupied={} want={} payable={}",o.orderNo(),aftersaleOccupied,want,o.payable());
                    bad("AFTERSALE_REFUND_EXCEEDED","累计售后退款金额超过订单应付金额");
                }
            }
            // Latest leg first when splitting the refund in approve().
            legs.sort(Comparator.comparingLong(ShareLeg::paymentId).reversed());
            return new Funding("SHARE",null,shareOrderId,shareCustomerId,legs);
        }
        if(!hasNormalSuccess){
            if(shareRow!=null||openShareAttempt){
                log.error("[{}] aftersale blocked: share order {} status={} without SUCCESS funding openAttempt={}",o.orderNo(),shareOrderId,shareStatus,openShareAttempt);
                bad("AFTERSALE_PAYMENT_CONFLICT","分享预付未完成或存在未终结支付尝试，资金来源须人工核实");
            }
            bad("AFTERSALE_PAYMENT","存在异常或未知支付");
        }
        if(successful.size()!=1||payments.stream().anyMatch(x->!Set.of("SUCCESS","CLOSED","FAILED").contains(x.status())))bad("AFTERSALE_PAYMENT","存在异常或未知支付");
        Payment p=successful.get(0);
        if(p.amount().compareTo(o.payable())!=0||!"CNY".equals(p.currency())||!"WECHAT".equals(p.channel())||p.transaction()==null||p.transaction().isBlank())bad("AFTERSALE_PAYMENT","支付金额或身份异常");
        // V51 P1: existing refunds no longer blanket-block aftersale. The cap
        // is cumulative reserved refunds + this amount <= paid amount.
        // Whole-order types additionally require no successful refund at all.
        // V45-3: reserved means every non-superseded row, ABNORMAL/CLOSED
        // included, exactly like AdminRefundService.create — an abnormal or
        // closed refund may still be rebuilt or turn out SUCCESS at WeChat,
        // so freeing its amount here would allow over-refunding. Superseded
        // rows are excluded because the replacement row carries the amount.
        BigDecimal success=BigDecimal.ZERO,inFlight=BigDecimal.ZERO;
        for(Payment x:payments){
            var rows=jdbc.query("""
                SELECT amount,status FROM payment_refund
                WHERE merchant_id=? AND payment_id=? AND superseded=0 FOR UPDATE
                """,(r,n)->new Object[]{r.getBigDecimal(1),r.getString(2)},m,x.id());
            for(Object[] row:rows){
                if("SUCCESS".equals(row[1]))success=success.add((BigDecimal)row[0]);
                else inFlight=inFlight.add((BigDecimal)row[0]);
            }
        }
        if(!channelOnly){
            if(whole&&success.signum()>0){
                log.warn("[{}] aftersale blocked: whole-order type={} with successful refund {}",o.orderNo(),type,success);
                bad("AFTERSALE_REFUND_EXISTS","已有成功退款记录，整单售后请走人工核实");
            }
            if(success.add(inFlight).add(want).compareTo(o.paid())>0){
                log.warn("[{}] aftersale blocked: refund cap success={} inFlight={} want={} paid={}",
                        o.orderNo(),success,inFlight,want,o.paid());
                bad("AFTERSALE_REFUND_EXCEEDED","累计退款金额超过订单实付金额");
            }
        }
        return new Funding("PAYMENT",p,0,o.customer(),List.of());
    }
    private void requireWithinReturnWindow(Order o){
        LocalDateTime signedAt=o.completedAt()!=null?o.completedAt():o.updatedAt();
        if(signedAt==null||LocalDateTime.now().isAfter(signedAt.plusDays(Math.max(0,returnWindowDays)))) {
            log.warn("[{}] aftersale return window expired signedAt={} windowDays={}",o.orderNo(),signedAt,returnWindowDays);
            bad("AFTERSALE_RETURN_WINDOW_EXPIRED","已超过签收后"+Math.max(0,returnWindowDays)+"天退货申请期限，请联系商家处理");
        }
    }
    // Unshipped part amount: package items of DRAFT/PACKED packages at order
    // unit prices, discount allocated pro-rata; original shipping fee only
    // when configured (default: not refunded, pending user confirmation).
    private BigDecimal unshippedAmount(long m,Order o){
        var rows=jdbc.query("""
            SELECT COALESCE(SUM(pi.quantity*i.unit_price),0),COALESCE(SUM(pi.quantity),0)
            FROM logistics_package p
            JOIN logistics_package_item pi ON pi.merchant_id=p.merchant_id AND pi.package_id=p.id
            JOIN sales_order_item i ON i.merchant_id=p.merchant_id AND i.id=pi.order_item_id
            WHERE p.merchant_id=? AND p.order_id=? AND p.status IN ('DRAFT','PACKED')
            """,(r,n)->new BigDecimal[]{r.getBigDecimal(1),BigDecimal.valueOf(r.getLong(2))},m,o.id());
        BigDecimal line=rows.get(0)[0];long qty=rows.get(0)[1].longValue();
        if(line.signum()<=0||qty<=0)bad("AFTERSALE_PARTIAL_EMPTY","没有可退的未发货包裹");
        BigDecimal amount=line;
        if(o.itemAmount().signum()>0&&o.discountAmount().signum()>0)
            amount=line.multiply(o.itemAmount().subtract(o.discountAmount()))
                .divide(o.itemAmount(),2,java.math.RoundingMode.HALF_UP);
        if(partialRefundShippingFee&&o.shippingFee().signum()>0){
            long totalQty=Objects.requireNonNull(jdbc.queryForObject(
                "SELECT COALESCE(SUM(quantity),0) FROM sales_order_item WHERE merchant_id=? AND order_id=?",
                Long.class,m,o.id()));
            if(totalQty>0)amount=amount.add(o.shippingFee().multiply(BigDecimal.valueOf(qty))
                .divide(BigDecimal.valueOf(totalQty),2,java.math.RoundingMode.HALF_UP));
        }
        amount=amount.setScale(2,java.math.RoundingMode.HALF_UP);
        if(amount.signum()<=0||amount.compareTo(o.payable())>=0)
            bad("AFTERSALE_PARTIAL_AMOUNT","未发部分退款金额异常，请联系商家核实");
        log.info("[{}] partial refund amount={} unshippedQty={} shippingRefunded={}",
                o.orderNo(),amount,qty,partialRefundShippingFee);
        return amount;
    }
    // Finance approval of a partial refund first cancels the unshipped
    // packages/tasks so nothing can ship after money moves; unresolved or
    // ACTIVE package labels block, mirroring the whole-order path.
    private void preparePartialRefund(long m,Order o,Case c,long actor){
        BigDecimal expected=unshippedAmount(m,o);
        if(expected.compareTo(c.amount())!=0) {
            log.warn("[{}] partial refund amount changed case={} expected={}",o.orderNo(),c.amount(),expected);
            bad("AFTERSALE_PARTIAL_AMOUNT","未发部分金额已变化，请重新核实售后申请");
        }
        var unresolved=jdbc.query("""
            SELECT l.id FROM logistics_package_label_order l
            JOIN logistics_package p ON p.merchant_id=l.merchant_id
              AND p.fulfillment_id=l.fulfillment_id AND p.id=l.package_id
            WHERE l.merchant_id=? AND p.order_id=? AND p.status IN ('DRAFT','PACKED')
              AND l.status IN ('PENDING','UNKNOWN')
            ORDER BY l.fulfillment_id,l.package_id,l.id FOR UPDATE
            """,(r,k)->r.getLong(1),m,o.id());
        if(!unresolved.isEmpty())bad("AFTERSALE_PACKAGE_LABEL_UNKNOWN","未发货包裹电子面单结果未知，须先核对外部运单");
        var active=jdbc.query("""
            SELECT w.id FROM logistics_package_waybill w
            JOIN logistics_package p ON p.merchant_id=w.merchant_id
              AND p.fulfillment_id=w.fulfillment_id AND p.id=w.package_id
            WHERE w.merchant_id=? AND p.order_id=? AND p.status IN ('DRAFT','PACKED') AND w.status='ACTIVE'
            ORDER BY w.fulfillment_id,w.package_id,w.id FOR UPDATE
            """,(r,k)->r.getLong(1),m,o.id());
        if(!active.isEmpty())bad("AFTERSALE_PACKAGE_WAYBILL_ACTIVE","未发货包裹仍有有效电子面单，须先取消并核实");
        // V45-3 quantity occupation: record the refunded unshipped quantity
        // per order line on this case, so claimedQty caps later per-SKU
        // partial returns / exchanges and the same pieces cannot be
        // refunded twice (once as unshipped part, once as returned goods).
        var occupation=jdbc.query("""
            SELECT pi.order_item_id,i.sku_id,SUM(pi.quantity),i.unit_price
            FROM logistics_package p
            JOIN logistics_package_item pi ON pi.merchant_id=p.merchant_id AND pi.package_id=p.id
            JOIN sales_order_item i ON i.merchant_id=p.merchant_id AND i.id=pi.order_item_id
            WHERE p.merchant_id=? AND p.order_id=? AND p.status IN ('DRAFT','PACKED')
            GROUP BY pi.order_item_id,i.sku_id,i.unit_price ORDER BY pi.order_item_id
            """,(r,n)->new Object[]{r.getLong(1),r.getLong(2),r.getLong(3),r.getBigDecimal(4)},m,o.id());
        for(Object[] line:occupation){
            BigDecimal lineAmount=allocated(o,((BigDecimal)line[3])
                .multiply(BigDecimal.valueOf((Long)line[2])));
            jdbc.update("INSERT INTO aftersale_item(merchant_id,case_id,order_item_id,sku_id,quantity,amount) VALUES(?,?,?,?,?,?)",
                m,c.id(),line[0],line[1],line[2],lineAmount);
            log.info("[{}] partial refund quantity occupation caseId={} orderItem={} qty={} amount={}",
                    o.orderNo(),c.id(),line[0],line[2],lineAmount);
        }
        var packages=jdbc.query("""
            SELECT id,fulfillment_id,warehouse_id,status,package_no FROM logistics_package
            WHERE merchant_id=? AND order_id=? AND status IN ('DRAFT','PACKED')
            ORDER BY fulfillment_id,id FOR UPDATE
            """,(r,n)->new Object[]{r.getLong(1),r.getLong(2),r.getLong(3),r.getString(4),r.getString(5)},m,o.id());
        for(Object[] parcel:packages){
            if(jdbc.update("UPDATE logistics_package SET status='CANCELLED',cancelled_by=?,cancelled_at=NOW(3) WHERE merchant_id=? AND fulfillment_id=? AND id=? AND status=?",
                    actor,m,parcel[1],parcel[0],parcel[3])!=1)
                throw new IllegalStateException("部分退款审批时包裹状态发生变化");
            jdbc.update("""
                INSERT INTO order_fulfillment_event
                    (merchant_id,fulfillment_id,order_id,warehouse_id,operator_id,actor_type,action,note)
                VALUES(?,?,?,?,?,'STAFF','PACKAGE_CANCEL',?)
                """,m,parcel[1],o.id(),parcel[2],actor,
                    "["+o.orderNo()+"/"+parcel[4]+"] 部分发货退未发部分，售后单 #"+c.id()+" 资金审批取消未发货包裹");
            linkCancelledPackage(m,c.id(),(Long)parcel[0],(Long)parcel[1],o.id(),(Long)parcel[2]);
            log.info("[{}/{}] partial refund cancelled unshipped package caseId={}",o.orderNo(),parcel[4],c.id());
        }
        // Tasks whose packages are now all cancelled/shipped keep shipped
        // state; a task with no shipped package is cancelled outright.
        var tasks=jdbc.query("""
            SELECT id,warehouse_id,status FROM order_fulfillment
            WHERE merchant_id=? AND order_id=? AND status<>'CANCELLED'
            ORDER BY id FOR UPDATE
            """,(r,n)->new Object[]{r.getLong(1),r.getLong(2),r.getString(3)},m,o.id());
        for(Object[] task:tasks){
            long shippedPkgs=Objects.requireNonNull(jdbc.queryForObject("""
                SELECT COUNT(*) FROM logistics_package
                WHERE merchant_id=? AND fulfillment_id=? AND status IN ('SHIPPED','SIGNED')
                """,Long.class,m,task[0]));
            if(shippedPkgs>0)continue;
            if(jdbc.update("UPDATE order_fulfillment SET status='CANCELLED' WHERE merchant_id=? AND id=? AND status=?",
                    m,task[0],task[2])!=1)throw new IllegalStateException("部分退款审批时履约任务状态发生变化");
            jdbc.update("""
                INSERT INTO order_fulfillment_event
                    (merchant_id,fulfillment_id,order_id,warehouse_id,operator_id,actor_type,action,note)
                VALUES(?,?,?,?,?,'STAFF','CANCEL_REFUND',?)
                """,m,task[0],o.id(),task[1],actor,
                    "["+o.orderNo()+"] 部分发货退未发部分，售后单 #"+c.id()+" 资金审批取消未发货任务");
        }
        recomputeFulfillmentAfterPartialRefund(m,o,c,actor);
    }
    // V45-3: after the unshipped part is refunded and its packages/tasks are
    // cancelled, the order must not stay PARTIALLY_SHIPPED forever (that
    // blocked any later return of the shipped part). Recompute task and
    // order fulfillment from the remaining live packages: all signed ->
    // COMPLETED/SIGNED so the shipped part can enter return-refund; some
    // still in transit -> SHIPPED (PARTIALLY_SIGNED per task when mixed).
    private void recomputeFulfillmentAfterPartialRefund(long m,Order o,Case c,long actor){
        var liveTasks=jdbc.query("""
            SELECT id,warehouse_id,status FROM order_fulfillment
            WHERE merchant_id=? AND order_id=? AND status<>'CANCELLED'
            ORDER BY id FOR UPDATE
            """,(r,n)->new Object[]{r.getLong(1),r.getLong(2),r.getString(3)},m,o.id());
        long shippedPkgs=0,signedPkgs=0;
        for(Object[] task:liveTasks){
            long[] counts=jdbc.query("""
                SELECT COALESCE(SUM(status='SHIPPED'),0),COALESCE(SUM(status='SIGNED'),0),
                       COALESCE(SUM(status IN ('DRAFT','PACKED')),0)
                FROM logistics_package WHERE merchant_id=? AND fulfillment_id=?
                """,r->r.next()?new long[]{r.getLong(1),r.getLong(2),r.getLong(3)}:new long[3],
                m,task[0]);
            shippedPkgs+=counts[0];signedPkgs+=counts[1];
            if(counts[2]>0){
                log.warn("[{}] partial refund recompute: task {} still has {} unshipped packages",
                        o.orderNo(),task[0],counts[2]);
                continue;
            }
            String derived=counts[1]>0&&counts[0]==0?"SIGNED"
                :counts[1]>0?"PARTIALLY_SIGNED":counts[0]>0?"SHIPPED":null;
            if(derived!=null&&!derived.equals(task[2])){
                jdbc.update("UPDATE order_fulfillment SET status=? WHERE merchant_id=? AND id=? AND status=?",
                        derived,m,task[0],task[2]);
                log.info("[{}] partial refund recompute task {} {} -> {} caseId={}",
                        o.orderNo(),task[0],task[2],derived,c.id());
            }
        }
        if(shippedPkgs==0&&signedPkgs==0){
            log.warn("[{}] partial refund recompute: no shipped/signed packages remain caseId={}",
                    o.orderNo(),c.id());
            return;
        }
        String fulfillment=shippedPkgs==0?"SIGNED":"SHIPPED";
        String orderStatus=shippedPkgs==0?"COMPLETED":"SHIPPED";
        int changed=jdbc.update("""
            UPDATE sales_order SET order_status=?,fulfillment_status=?,
                completed_at=CASE WHEN ?='COMPLETED' THEN COALESCE(completed_at,NOW(3)) ELSE completed_at END,
                updated_at=NOW(3)
            WHERE merchant_id=? AND id=? AND fulfillment_status='PARTIALLY_SHIPPED'
            """,orderStatus,fulfillment,orderStatus,m,o.id());
        if(changed==1){
            event(m,c.id(),actor==0?"SYSTEM":"STAFF",actor,"FULFILLMENT_RECOMPUTED");
            log.info("[{}] partial refund recompute order -> {}/{} shippedPkgs={} signedPkgs={} caseId={}",
                    o.orderNo(),orderStatus,fulfillment,shippedPkgs,signedPkgs,c.id());
            opLog(m,actor,"FULFILLMENT_RECOMPUTED",c.id(),
                "["+o.orderNo()+"] 退未发部分后重算履约状态 "+orderStatus+"/"+fulfillment);
        }else{
            log.warn("[{}] partial refund recompute: order no longer PARTIALLY_SHIPPED caseId={}",
                    o.orderNo(),c.id());
        }
    }
    // Defense in depth for REFUND_ONLY on MULTI: even if order-level status
    // lags, any shipped/signed task or package blocks a whole-order refund.
    private void requireNoShippedPackage(long m,Order o){
        var shippedTasks=jdbc.query("""
            SELECT id FROM order_fulfillment
            WHERE merchant_id=? AND order_id=?
              AND status IN ('PARTIALLY_SHIPPED','SHIPPED','PARTIALLY_SIGNED','SIGNED')
            ORDER BY id FOR UPDATE
            """,(r,k)->r.getLong(1),m,o.id());
        var shippedPackages=jdbc.query("""
            SELECT id FROM logistics_package
            WHERE merchant_id=? AND order_id=? AND status IN ('SHIPPED','SIGNED')
            ORDER BY fulfillment_id,id FOR UPDATE
            """,(r,k)->r.getLong(1),m,o.id());
        if(!shippedTasks.isEmpty()||!shippedPackages.isEmpty()){
            log.warn("[{}] aftersale blocked: shipped tasks={} shipped packages={}",
                    o.orderNo(),shippedTasks,shippedPackages);
            bad("AFTERSALE_PARTIAL_SHIPMENT","多仓订单已有包裹发货，不能按未发货整单售后退款；请走退货退款审批");
        }
    }
    private Order lockCaseOrder(long m,long id){
        String no=jdbc.query("SELECT o.order_no FROM aftersale_case c JOIN sales_order o ON o.merchant_id=c.merchant_id AND o.id=c.order_id WHERE c.merchant_id=? AND c.id=?",r->r.next()?r.getString(1):null,m,id);
        if(no==null)missing();return lockOrder(m,no);
    }
    private Order lockOrder(long m,String no){
        if(no==null||no.isBlank()||no.length()>32)missing();
        Order o=SalesOrderLock.byNumber(jdbc,m,no,"id,customer_id,order_status,payment_status,fulfillment_status,paid_amount,payable_amount,payment_review_reason,fulfillment_mode,order_no,completed_at,updated_at,item_amount,discount_amount,shipping_fee",
            r->r.next()?new Order(r.getLong(1),r.getLong(2),r.getString(3),r.getString(4),r.getString(5),r.getBigDecimal(6),r.getBigDecimal(7),r.getString(8),r.getString(9),r.getString(10),r.getObject(11,LocalDateTime.class),r.getObject(12,LocalDateTime.class),r.getBigDecimal(13),r.getBigDecimal(14),r.getBigDecimal(15)):null);
        if(o==null)missing();return o;
    }
    private void own(ConsumerPrincipal p,Order o,Case c){if(o.customer()!=p.customerId()||c.customerId()!=p.customerId()||c.orderId()!=o.id())missing();}
    private Case require(long m,long id,boolean lock){
        if(lock&&jdbc.query("SELECT id FROM aftersale_case WHERE merchant_id=? AND id=? FOR UPDATE",r->r.next()?r.getLong(1):null,m,id)==null)missing();
        Case c=jdbc.query(SELECT+" WHERE c.merchant_id=? AND c.id=?"+(lock?" FOR UPDATE OF c":""),r->r.next()?map(r):null,m,id);
        if(c==null)missing();return c;
    }
    private Case map(java.sql.ResultSet r)throws java.sql.SQLException{
        String refundNo=r.getString(19),refundNos=r.getString(28);
        List<String> nos=refundNos!=null&&!refundNos.isBlank()?List.of(refundNos.split(","))
            :refundNo!=null?List.of(refundNo):List.of();
        return new Case(r.getLong(1),r.getLong(2),r.getString(3),r.getLong(4),r.getString(5),r.getString(6),r.getString(7),r.getBigDecimal(8),r.getObject(9,Long.class),r.getString(10),r.getString(11),r.getString(12),r.getString(13),r.getObject(14,Long.class),r.getString(15),r.getString(16),r.getObject(17,Long.class),r.getString(18),refundNo,r.getString(20),r.getObject(21,LocalDateTime.class),r.getString(22),r.getObject(23,Long.class),r.getBigDecimal(24),r.getString(25),r.getString(26),r.getString(27),nos,r.getLong(29),r.getString(30));}
    private ConsumerView consumer(Case c){
        // V7-015: the client must not guess return registration from type
        // alone (an unshipped-part PARTIAL_REFUND has no item rows and the
        // backend rejects its return). Mirror sendReturn's predicate here.
        boolean hasItems=Set.of("PARTIAL_REFUND","EXCHANGE").contains(c.type())&&hasItems(c.merchantId(),c.id());
        boolean returnable=Set.of("RETURN_REFUND","EXCHANGE").contains(c.type())
            ||("PARTIAL_REFUND".equals(c.type())
                &&Set.of("SHIPPED","SIGNED").contains(c.fulfillmentStatus())&&hasItems);
        boolean canSendReturn="ACCEPTED".equals(c.status())&&returnable;
        return new ConsumerView(c.id(),c.type(),c.status(),c.amount(),c.reason(),c.reviewNote(),c.returnInstruction(),c.returnCarrier(),c.returnTracking(),c.refundStatus(),c.orderStatus(),c.createdAt(),c.exchangeSkuId(),c.exchangeDiffAmount(),c.supplementStatus(),c.source(),canSendReturn,hasItems);
    }
    private String note(String s,int max){if(s==null||s.isBlank()||s.length()>max)bad("AFTERSALE_NOTE","请填写有效业务说明");return s.trim();}
    private void event(long m,long id,String type,long actor,String action){jdbc.update("INSERT INTO aftersale_event(merchant_id,case_id,actor_type,actor_id,action) VALUES(?,?,?,?,?)",m,id,type,actor,action);}
    private void bad(String code,String msg){throw BusinessException.conflict(code,msg);}
    private void missing(){throw BusinessException.notFound("AFTERSALE_NOT_FOUND","售后订单不存在");}
    private record Order(long id,long customer,String status,String payment,String fulfillment,BigDecimal paid,BigDecimal payable,String reviewReason,String fulfillmentMode,String orderNo,LocalDateTime completedAt,LocalDateTime updatedAt,BigDecimal itemAmount,BigDecimal discountAmount,BigDecimal shippingFee){}
    private record Payment(long id,String status,BigDecimal amount,String currency,String channel,String transaction){}
    private record Task(long id,String status){}
    public record Case(long id,long orderId,String orderNo,long customerId,String type,String status,String reason,BigDecimal amount,Long reviewedBy,String reviewNote,String returnInstruction,String returnCarrier,String returnTracking,Long inspectedBy,String inspectionNote,String disposition,Long financeBy,String financeNote,String refundNo,String refundStatus,LocalDateTime createdAt,String orderStatus,Long exchangeSkuId,BigDecimal exchangeDiffAmount,String supplementStatus,String source,String refundChannel,List<String> refundNos,long merchantId,String fulfillmentStatus){}
    public record ConsumerView(long id,String type,String status,BigDecimal amount,String reason,String reviewNote,String returnInstruction,String returnCarrier,String returnTracking,String refundStatus,String orderStatus,LocalDateTime createdAt,Long exchangeSkuId,BigDecimal exchangeDiffAmount,String supplementStatus,String source,boolean canSendReturn,boolean hasItems){}
    public record Eligibility(boolean canApply,boolean canApplyPartial,boolean canApplyExchange,String blockedReason,BigDecimal remainingRefundableAmount,BigDecimal unshippedAmount,LocalDateTime returnWindowEndsAt,boolean returnWindowExpired,List<EligibilityLine> lines){}
    public record EligibilityLine(long orderItemId,long claimedQuantity,long returnableQuantity){}
    // Public timeline deliberately omits staff/customer actor IDs and internal notes.
    public record ConsumerEvent(String actorType,String action,LocalDateTime createdAt){}
    public record Event(String actorType,long actorId,String action,LocalDateTime createdAt){}
    public record Page(List<Case> items,long total){}
}
