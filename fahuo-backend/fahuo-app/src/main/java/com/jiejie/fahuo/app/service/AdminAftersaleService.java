package com.jiejie.fahuo.app.service;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;

@Service
public class AdminAftersaleService {
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(AdminAftersaleService.class);
    private final JdbcTemplate jdbc;private final TransactionTemplate tx;
    // V51 return P0 defaults, pending user confirmation: signed orders may
    // apply for return within this many days after completion.
    @org.springframework.beans.factory.annotation.Value("${fahuo.aftersale.return-window-days:7}")
    private int returnWindowDays=7;
    // Partial-shipment refund of the unshipped part: original shipping fee is
    // not refunded by default; enable to refund it pro-rata by quantity.
    @org.springframework.beans.factory.annotation.Value("${fahuo.aftersale.partial-refund-shipping-fee:false}")
    private boolean partialRefundShippingFee=false;
    public AdminAftersaleService(JdbcTemplate jdbc,PlatformTransactionManager manager){this.jdbc=jdbc;this.tx=new TransactionTemplate(manager);}
    private static final String SELECT="""
        SELECT c.id,c.order_id,o.order_no,c.customer_id,c.case_type,c.status,c.reason,c.amount,c.reviewed_by,c.review_note,c.return_instruction,
        c.return_carrier,c.return_tracking,c.inspected_by,c.inspection_note,c.disposition,c.finance_by,c.finance_note,c.refund_no,r.status AS refund_status,c.created_at,o.order_status
        FROM aftersale_case c JOIN sales_order o ON o.merchant_id=c.merchant_id AND o.id=c.order_id
        LEFT JOIN payment_refund r ON r.merchant_id=c.merchant_id AND r.out_refund_no=c.refund_no
        """;
    public ConsumerView consumerGet(ConsumerPrincipal p,String no){
        Case c=jdbc.query(SELECT+" WHERE c.merchant_id=? AND o.order_no=? AND c.customer_id=? ORDER BY c.id DESC LIMIT 1",r->r.next()?map(r):null,p.merchantId(),no,p.customerId());
        return c==null?null:consumer(c);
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
            validatePayment(m,o,type);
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
            event(p.merchantId(),id,"CONSUMER",p.customerId(),"CANCEL");return consumer(require(p.merchantId(),id,false));
        });
    }
    public ConsumerView sendReturn(ConsumerPrincipal p,String no,long id,String carrier,String tracking){
        if(carrier==null||!AdminShippingService.CARRIERS.containsKey(carrier)||tracking==null||!tracking.trim().matches("[A-Za-z0-9-]{5,64}"))bad("AFTERSALE_TRACKING","退货物流信息无效");
        String t=tracking.trim().toUpperCase(Locale.ROOT);
        return tx.execute(s->{
            long m=p.merchantId();Order o=lockOrder(m,no);Case c=require(m,id,true);own(p,o,c);
            if("RETURN_SENT".equals(c.status())&&carrier.equals(c.returnCarrier())&&t.equals(c.returnTracking()))return consumer(c);
            if(!"ACCEPTED".equals(c.status())||!"RETURN_REFUND".equals(c.type()))bad("AFTERSALE_STATE","请先取得商家退货确认");
            jdbc.update("UPDATE aftersale_case SET status='RETURN_SENT',return_carrier=?,return_tracking=? WHERE merchant_id=? AND id=?",carrier,t,m,id);
            event(m,id,"CONSUMER",p.customerId(),"RETURN_SENT");return consumer(require(m,id,false));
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
        Case c=require(m,id,false);
        if(!"APPROVED".equals(c.status())||c.refundNo()==null)bad("REFUND_APPROVAL_REQUIRED","尚未批准退款");
        return c.refundNo();
    }
    public Case review(long m,long id,long actor,boolean approve,String note,String instruction){
        String n=note(note,255);
        return tx.execute(s->{
            Order o=lockCaseOrder(m,id);Case c=require(m,id,true);
            String state=approve?"ACCEPTED":"REJECTED";
            if(!"PENDING".equals(c.status())){if(state.equals(c.status())&&Objects.equals(c.reviewedBy(),actor)&&n.equals(c.reviewNote()))return c;bad("AFTERSALE_STATE","售后申请已处理");}
            String instructions=null;
            if(approve){
                validatePayment(m,o,c.type());
                if("RETURN_REFUND".equals(c.type()))instructions=note(instruction,500);
            }
            jdbc.update("UPDATE aftersale_case SET status=?,reviewed_by=?,review_note=?,return_instruction=? WHERE merchant_id=? AND id=?",state,actor,n,instructions,m,id);
            event(m,id,"STAFF",actor,approve?"ACCEPT":"REJECT");return require(m,id,false);
        });
    }
    public Case inspect(long m,long id,long actor,String disposition,boolean allReceived,String note){
        if(!allReceived||disposition==null||!Set.of("SELLABLE","QUARANTINE").contains(disposition))bad("AFTERSALE_INSPECTION","须确认整单实物已收到并确定全部可售或隔离");
        String n=note(note,255);
        return tx.execute(s->{
            Order o=lockCaseOrder(m,id);Case c=require(m,id,true);
            if("INSPECTED".equals(c.status())&&Objects.equals(c.inspectedBy(),actor)&&disposition.equals(c.disposition())&&n.equals(c.inspectionNote()))return c;
            if(!"RETURN_SENT".equals(c.status())||!"RETURN_REFUND".equals(c.type()))bad("AFTERSALE_STATE","退货尚未登记");
            validatePayment(m,o,c.type());
            jdbc.update("UPDATE aftersale_case SET status='INSPECTED',inspected_by=?,inspection_note=?,disposition=? WHERE merchant_id=? AND id=?",actor,n,disposition,m,id);
            event(m,id,"STAFF",actor,"INSPECT");return require(m,id,false);
        });
    }
    public Case approve(long m,long id,long actor,String note){
        String n=note(note,255);
        return tx.execute(s->{
            Order o=lockCaseOrder(m,id);Case c=require(m,id,true);
            if("APPROVED".equals(c.status())){if(Objects.equals(c.financeBy(),actor)&&n.equals(c.financeNote()))return c;bad("AFTERSALE_STATE","资金已审批");}
            if(Objects.equals(c.reviewedBy(),actor)||Objects.equals(c.inspectedBy(),actor))bad("AFTERSALE_SELF_REVIEW","资金审批人与商家审核及验收人必须独立");
            if("RETURN_REFUND".equals(c.type())?!"INSPECTED".equals(c.status()):!"ACCEPTED".equals(c.status()))bad("AFTERSALE_STATE","尚未完成售后审核或退货验收");
            Payment payment=validatePayment(m,o,c.type());
            if("PARTIAL_REFUND".equals(c.type()))preparePartialRefund(m,o,c,actor);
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
            }
            String refund=UUID.randomUUID().toString().replace("-","");
            jdbc.update("INSERT INTO payment_refund(merchant_id,payment_id,operator_id,idempotency_key,out_refund_no,amount,reason) VALUES(?,?,?,?,?,?,?)",m,payment.id(),actor,"aftersale-"+refund,refund,c.amount(),"PARTIAL_REFUND".equals(c.type())?"部分发货未发部分退款":"整单售后退款");
            jdbc.update("UPDATE aftersale_case SET status='APPROVED',finance_by=?,finance_note=?,refund_no=? WHERE merchant_id=? AND id=?",actor,n,refund,m,id);
            event(m,id,"STAFF",actor,"FINANCE_APPROVE");
            log.info("[{}] aftersale finance approved caseId={} type={} refundNo={}",o.orderNo(),id,c.type(),refund);
            return require(m,id,false);
        });
    }
    // Quarantine is a recorded physical disposition, not available inventory.
    public Case closeQuarantine(long m,long id,long actor){
        return tx.execute(s->{
            Order o=lockCaseOrder(m,id);Case c=require(m,id,true);
            if(!"APPROVED".equals(c.status())||!"QUARANTINE".equals(c.disposition())||!"SUCCESS".equals(c.refundStatus()))bad("AFTERSALE_QUARANTINE","须确认隔离商品及全额退款成功");
            if("REFUNDED".equals(o.status()))return c;
            boolean signedOrder="COMPLETED".equals(o.status())&&"SIGNED".equals(o.fulfillment());
            if((!"SHIPPED".equals(o.status())||!"SHIPPED".equals(o.fulfillment()))&&!signedOrder||o.reviewReason()!=null||o.paid().compareTo(c.amount())!=0)bad("AFTERSALE_ORDER","订单存在异常，须人工核实");
            if(Objects.equals(c.inspectedBy(),actor))bad("AFTERSALE_SELF_REVIEW","隔离结案须独立复核");
            jdbc.update("UPDATE sales_order SET order_status='REFUNDED',closed_at=NOW(3) WHERE merchant_id=? AND id=?",m,o.id());
            event(m,id,"STAFF",actor,"QUARANTINE_CLOSE");return require(m,id,false);
        });
    }
    private Payment validatePayment(long m,Order o,String type){
        boolean shipped="RETURN_REFUND".equals(type);
        boolean partial="PARTIAL_REFUND".equals(type);
        // P0-4: a fully packed MULTI order (fulfillment PACKED, nothing shipped)
        // is still an unshipped whole-order refund. PARTIALLY_SHIPPED never is;
        // it only supports PARTIAL_REFUND of the unshipped part (V51 return P0).
        // Signed/completed orders stay in RETURN_REFUND so an in-flight case
        // submitted before signing does not deadlock when signing lands.
        boolean stateOk;
        if(shipped)stateOk=("SHIPPED".equals(o.status())&&"SHIPPED".equals(o.fulfillment()))
            ||("COMPLETED".equals(o.status())&&"SIGNED".equals(o.fulfillment()));
        else if(partial)stateOk="PAID".equals(o.status())&&"PARTIALLY_SHIPPED".equals(o.fulfillment());
        else stateOk="PAID".equals(o.status())&&Set.of("UNFULFILLED","PACKED").contains(o.fulfillment());
        if(!stateOk||!"PAID".equals(o.payment())||o.reviewReason()!=null||o.payable().signum()<=0||o.paid().compareTo(o.payable())!=0) {
            if(!partial&&"PARTIALLY_SHIPPED".equals(o.fulfillment())) {
                log.warn("[{}] aftersale blocked: MULTI order partially shipped type={}",o.orderNo(),type);
                bad("AFTERSALE_PARTIAL_SHIPMENT","多仓订单已部分发货，不能按未发货整单售后退款；请联系商家走退货退款审批");
            }
            bad("AFTERSALE_ORDER","仅正常全额已付款订单支持售后");
        }
        if(!shipped&&!partial&&"MULTI".equals(o.fulfillmentMode()))requireNoShippedPackage(m,o);
        var payments=jdbc.query("SELECT id,status,amount,currency,payment_channel,transaction_id FROM payment_transaction WHERE merchant_id=? AND order_id=? ORDER BY id FOR UPDATE",
            (r,n)->new Payment(r.getLong(1),r.getString(2),r.getBigDecimal(3),r.getString(4),r.getString(5),r.getString(6)),m,o.id());
        var successful=payments.stream().filter(x->"SUCCESS".equals(x.status())).toList();
        if(successful.size()!=1||payments.stream().anyMatch(x->!Set.of("SUCCESS","CLOSED","FAILED").contains(x.status())))bad("AFTERSALE_PAYMENT","存在异常或未知支付");
        Payment p=successful.get(0);
        if(p.amount().compareTo(o.payable())!=0||!"CNY".equals(p.currency())||!"WECHAT".equals(p.channel())||p.transaction()==null||p.transaction().isBlank())bad("AFTERSALE_PAYMENT","支付金额或身份异常");
        for(Payment x:payments)if(!jdbc.query("SELECT id FROM payment_refund WHERE merchant_id=? AND payment_id=? FOR UPDATE",(r,n)->r.getLong(1),m,x.id()).isEmpty())bad("AFTERSALE_REFUND_EXISTS","已有退款记录，请走人工核实");
        return p;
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
    private Case map(java.sql.ResultSet r)throws java.sql.SQLException{return new Case(r.getLong(1),r.getLong(2),r.getString(3),r.getLong(4),r.getString(5),r.getString(6),r.getString(7),r.getBigDecimal(8),r.getObject(9,Long.class),r.getString(10),r.getString(11),r.getString(12),r.getString(13),r.getObject(14,Long.class),r.getString(15),r.getString(16),r.getObject(17,Long.class),r.getString(18),r.getString(19),r.getString(20),r.getObject(21,LocalDateTime.class),r.getString(22));}
    private ConsumerView consumer(Case c){return new ConsumerView(c.id(),c.type(),c.status(),c.amount(),c.reason(),c.reviewNote(),c.returnInstruction(),c.returnCarrier(),c.returnTracking(),c.refundStatus(),c.orderStatus(),c.createdAt());}
    private String note(String s,int max){if(s==null||s.isBlank()||s.length()>max)bad("AFTERSALE_NOTE","请填写有效业务说明");return s.trim();}
    private void event(long m,long id,String type,long actor,String action){jdbc.update("INSERT INTO aftersale_event(merchant_id,case_id,actor_type,actor_id,action) VALUES(?,?,?,?,?)",m,id,type,actor,action);}
    private void bad(String code,String msg){throw BusinessException.conflict(code,msg);}
    private void missing(){throw BusinessException.notFound("AFTERSALE_NOT_FOUND","售后订单不存在");}
    private record Order(long id,long customer,String status,String payment,String fulfillment,BigDecimal paid,BigDecimal payable,String reviewReason,String fulfillmentMode,String orderNo,LocalDateTime completedAt,LocalDateTime updatedAt,BigDecimal itemAmount,BigDecimal discountAmount,BigDecimal shippingFee){}
    private record Payment(long id,String status,BigDecimal amount,String currency,String channel,String transaction){}
    private record Task(long id,String status){}
    public record Case(long id,long orderId,String orderNo,long customerId,String type,String status,String reason,BigDecimal amount,Long reviewedBy,String reviewNote,String returnInstruction,String returnCarrier,String returnTracking,Long inspectedBy,String inspectionNote,String disposition,Long financeBy,String financeNote,String refundNo,String refundStatus,LocalDateTime createdAt,String orderStatus){}
    public record ConsumerView(long id,String type,String status,BigDecimal amount,String reason,String reviewNote,String returnInstruction,String returnCarrier,String returnTracking,String refundStatus,String orderStatus,LocalDateTime createdAt){}
    // Public timeline deliberately omits staff/customer actor IDs and internal notes.
    public record ConsumerEvent(String actorType,String action,LocalDateTime createdAt){}
    public record Event(String actorType,long actorId,String action,LocalDateTime createdAt){}
    public record Page(List<Case> items,long total){}
}
