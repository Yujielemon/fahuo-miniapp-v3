package com.jiejie.fahuo.app.service;

import com.jiejie.fahuo.app.wechat.WechatRefundGateway;
import com.jiejie.fahuo.app.wechat.WechatRefundGateway.RefundResult;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

@Service
public class AdminRefundService {
    private static final Logger log = LoggerFactory.getLogger(AdminRefundService.class);
    private static final Set<String> REMOTE = Set.of("PROCESSING","SUCCESS","CLOSED","ABNORMAL");
    private final JdbcTemplate jdbc;
    private final WechatRefundGateway gateway;
    private final TransactionTemplate tx;
    private final com.jiejie.fahuo.system.service.OperationLogService logs;
    // V55: share-channel refunds execute in SharePaymentService; this service
    // dispatches by refund number / case channel. Null only in legacy tests
    // that construct the service manually and never touch share rows.
    private final SharePaymentService sharePayments;
    public AdminRefundService(JdbcTemplate jdbc, WechatRefundGateway gateway, PlatformTransactionManager manager) {
        this(jdbc,gateway,manager,null,null);
    }
    public AdminRefundService(JdbcTemplate jdbc, WechatRefundGateway gateway, PlatformTransactionManager manager,
            com.jiejie.fahuo.system.service.OperationLogService logs) {
        this(jdbc,gateway,manager,logs,null);
    }
    @org.springframework.beans.factory.annotation.Autowired
    public AdminRefundService(JdbcTemplate jdbc, WechatRefundGateway gateway, PlatformTransactionManager manager,
            com.jiejie.fahuo.system.service.OperationLogService logs, SharePaymentService sharePayments) {
        this.jdbc = jdbc; this.gateway = gateway; this.tx = new TransactionTemplate(manager);
        this.tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.logs = logs;
        this.sharePayments = sharePayments;
    }
    private SharePaymentService shareEngine(){
        if(sharePayments==null)throw BusinessException.conflict("REFUND_SHARE_ENGINE_UNAVAILABLE","分享退款引擎未装配");
        return sharePayments;
    }
    private boolean isShareRefund(long merchantId,String no){
        if(no==null)return false;
        Integer count=jdbc.queryForObject("SELECT COUNT(*) FROM share_payment_refund WHERE merchant_id=? AND out_refund_no=?",Integer.class,merchantId,no);
        return count!=null&&count>0;
    }
    private void opLog(long m,long actor,String action,String desc){
        if(logs!=null&&actor>0)logs.record(m,actor,"REFUND",action,"PAYMENT_REFUND",null,desc,null,null);
    }

    public RefundView create(long merchantId, long operatorId, String tradeNo, BigDecimal amount, String reason, String key) {
        // V55: a share prepayment can never be refunded by direct creation;
        // it goes through aftersale approval (or the share review flow).
        // Checked before format/enabled gates: share out_trade_no values do
        // not match the normal 32-char shape.
        if (tradeNo != null && tradeNo.length() <= 32) {
            Integer shareTrade = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM share_payment_transaction WHERE merchant_id=? AND out_trade_no=?",
                    Integer.class, merchantId, tradeNo);
            if (shareTrade != null && shareTrade > 0) {
                log.warn("refund create blocked: share payment {} must go through aftersale approval", tradeNo);
                throw BusinessException.conflict("REFUND_APPROVAL_REQUIRED",
                        "分享预付订单退款须走售后审批，不能直接创建退款");
            }
        }
        if (!gateway.refundCreationEnabled()) throw BusinessException.conflict("REFUND_DISABLED","微信退款尚未启用");
        if (tradeNo == null || !tradeNo.matches("[A-Za-z0-9]{32}") || amount == null || amount.signum() <= 0
                || amount.scale() > 2 || amount.compareTo(new BigDecimal("9999999999.99")) > 0
                || reason == null || reason.isBlank() || reason.length() > 80
                || key == null || !key.matches("[A-Za-z0-9_-]{16,64}")) {
            throw BusinessException.badRequest("REFUND_INVALID","退款参数无效");
        }
        String cleanReason = reason.trim();
        RefundRow row = tx.execute(s -> {
            // Lock the order first, consistent with payment settlement, then lock payment.
            Long orderId = jdbc.query("SELECT order_id FROM payment_transaction WHERE merchant_id=? AND out_trade_no=?",
                    rs -> rs.next() ? rs.getLong(1) : null, merchantId, tradeNo);
            if (orderId == null) throw BusinessException.notFound("PAYMENT_NOT_FOUND","支付单不存在");
            OrderRow order = SalesOrderLock.byId(jdbc,merchantId,orderId,"order_status,payment_status,fulfillment_status,fulfillment_mode,order_no",
                    rs -> rs.next() ? new OrderRow(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5)) : null);
            PaymentRow p = jdbc.query("""
                    SELECT id,transaction_id,amount,status,currency FROM payment_transaction
                    WHERE merchant_id=? AND out_trade_no=? FOR UPDATE
                    """, rs -> rs.next() ? new PaymentRow(rs.getLong(1),rs.getString(2),rs.getBigDecimal(3),
                    rs.getString(4),rs.getString(5)) : null, merchantId, tradeNo);
            if (p == null) throw BusinessException.notFound("PAYMENT_NOT_FOUND","支付单不存在");
            RefundRow existing = findByKey(merchantId,key);
            if (existing != null) {
                if (existing.paymentId()!=p.id() || existing.amount().compareTo(amount)!=0 || !existing.reason().equals(cleanReason))
                    throw BusinessException.conflict("REFUND_IDEMPOTENCY_CONFLICT","退款幂等键已用于其他请求");
                return existing;
            }
            boolean shippedOrder = order != null && ("SHIPPED".equals(order.status())
                    || "COMPLETED".equals(order.status())
                    || Set.of("SHIPPED","SIGNED","PARTIALLY_SHIPPED").contains(order.fulfillment()));
            // Whole-order money on a shipped MULTI order goes through
            // return-refund approval, never direct creation.
            if(order!=null&&"MULTI".equals(order.fulfillmentMode())&&amount.compareTo(p.amount())>=0) {
                List<Long> shippedTasks=jdbc.query("""
                    SELECT id FROM order_fulfillment
                    WHERE merchant_id=? AND order_id=? AND status IN ('PARTIALLY_SHIPPED','SHIPPED','PARTIALLY_SIGNED','SIGNED')
                    ORDER BY id FOR UPDATE
                    """,(rs,n)->rs.getLong(1),merchantId,orderId);
                List<Long> shippedPackages=jdbc.query("""
                    SELECT id FROM logistics_package
                    WHERE merchant_id=? AND order_id=? AND status IN ('SHIPPED','SIGNED')
                    ORDER BY fulfillment_id,id FOR UPDATE
                    """,(rs,n)->rs.getLong(1),merchantId,orderId);
                if(!shippedTasks.isEmpty()||!shippedPackages.isEmpty()) {
                    log.warn("refund create blocked: MULTI order {} partially shipped tasks={} packages={}",
                            orderId,shippedTasks,shippedPackages);
                    throw BusinessException.conflict("REFUND_PARTIAL_SHIPMENT","多仓订单已有包裹发货，不能按未发货整单退款；请走退货退款审批");
                }
            }
            // Unresolved electronic labels / ACTIVE waybills must be reconciled
            // or cancelled before money moves, mirroring aftersale approve and
            // restock. Refunding first deadlocks recovery: restock is blocked
            // by the UNKNOWN label while label reconcile is blocked by the
            // refunded order state, so stock can never be restored.
            List<Long> unresolvedLabels=shippedOrder?new java.util.ArrayList<>():jdbc.query("""
                SELECT l.id FROM logistics_package_label_order l
                JOIN logistics_package p ON p.merchant_id=l.merchant_id
                  AND p.fulfillment_id=l.fulfillment_id AND p.id=l.package_id
                WHERE l.merchant_id=? AND p.order_id=? AND l.status IN ('PENDING','UNKNOWN')
                ORDER BY l.fulfillment_id,l.package_id,l.id FOR UPDATE
                """,(rs,n)->rs.getLong(1),merchantId,orderId);
            if(!shippedOrder)unresolvedLabels.addAll(jdbc.query("""
                SELECT l.id FROM logistics_label_order l
                JOIN shipping_task t ON t.merchant_id=l.merchant_id AND t.id=l.task_id
                WHERE l.merchant_id=? AND t.order_id=? AND l.status IN ('PENDING','UNKNOWN')
                ORDER BY l.task_id,l.id FOR UPDATE
                """,(rs,n)->rs.getLong(1),merchantId,orderId));
            if(!unresolvedLabels.isEmpty()) {
                log.warn("refund create blocked: order {} unresolved labels {}",orderId,unresolvedLabels);
                throw BusinessException.conflict("REFUND_LABEL_UNKNOWN","电子面单申请仍在处理中或结果未知，须先核对外部运单后再退款");
            }
            List<Long> activeWaybills=shippedOrder?new java.util.ArrayList<>():jdbc.query("""
                SELECT w.id FROM logistics_package_waybill w
                JOIN logistics_package p ON p.merchant_id=w.merchant_id
                  AND p.fulfillment_id=w.fulfillment_id AND p.id=w.package_id
                WHERE w.merchant_id=? AND p.order_id=? AND w.status='ACTIVE'
                ORDER BY w.fulfillment_id,w.package_id,w.id FOR UPDATE
                """,(rs,n)->rs.getLong(1),merchantId,orderId);
            if(!shippedOrder)activeWaybills.addAll(jdbc.query("""
                SELECT w.id FROM logistics_waybill w
                JOIN shipping_task t ON t.merchant_id=w.merchant_id AND t.id=w.task_id
                WHERE w.merchant_id=? AND t.order_id=? AND w.status='ACTIVE'
                ORDER BY w.task_id,w.id FOR UPDATE
                """,(rs,n)->rs.getLong(1),merchantId,orderId));
            if(!activeWaybills.isEmpty()) {
                log.warn("refund create blocked: order {} active waybills {}",orderId,activeWaybills);
                throw BusinessException.conflict("REFUND_WAYBILL_ACTIVE","仍有有效电子面单，须先取消并核实所有运单后再退款");
            }
            if(!jdbc.query("SELECT id FROM aftersale_case WHERE merchant_id=? AND order_id=? AND active_order_id IS NOT NULL FOR UPDATE",(rs,n)->rs.getLong(1),merchantId,orderId).isEmpty())
                throw BusinessException.conflict("REFUND_APPROVAL_REQUIRED","存在有效售后申请，须通过审批");
            // V46: a PAYMENT_REVIEW order (paid, unfulfilled, reservation repair
            // failed) may be refunded too, but only in full for that payment
            // attempt. Normal PAID orders keep the previous eligibility.
            // P0-4: fully packed but unshipped MULTI orders stay refundable.
            boolean normalPaid = order != null && "PAID".equals(order.status()) && "PAID".equals(order.paymentStatus())
                    && ("UNFULFILLED".equals(order.fulfillment())
                        || ("MULTI".equals(order.fulfillmentMode()) && "PACKED".equals(order.fulfillment())));
            boolean reviewRefund = order != null && "PAYMENT_REVIEW".equals(order.status()) && "PAID".equals(order.paymentStatus())
                    && "UNFULFILLED".equals(order.fulfillment());
            if(order!=null&&"PARTIALLY_SHIPPED".equals(order.fulfillment()))
                throw BusinessException.conflict("REFUND_PARTIAL_SHIPMENT","多仓订单已部分发货，未发部分退款须走售后部分退审批（会取消未发货包裹）");
            // Direct refund creation never bypasses aftersale approval:
            // shipped orders (partial amounts included) refund only through
            // the aftersale chain (return / per-SKU partial refund approval).
            if (order == null || !(normalPaid || reviewRefund)
                    || !"SUCCESS".equals(p.status())
                    || !"CNY".equals(p.currency()) || p.transactionId()==null || p.transactionId().isBlank())
                throw BusinessException.conflict("REFUND_REVIEW_REQUIRED","仅支持正常已支付且未发货订单；异常收款及售后需另行核实");
            if (reviewRefund && amount.compareTo(p.amount())!=0)
                throw BusinessException.conflict("REFUND_REVIEW_REQUIRED","支付异常订单仅支持按原支付单全额退款");
            // Reserve every refund including unknown/abnormal/closed; never
            // free a disputed amount automatically. Superseded rows (rebuilt
            // after ABNORMAL/CLOSED) no longer reserve: the replacement row
            // carries the same amount.
            BigDecimal reserved = jdbc.query("""
                    SELECT amount FROM payment_refund WHERE merchant_id=? AND payment_id=? AND (superseded=0 OR status='SUCCESS') FOR UPDATE
                    """, (rs,n)->rs.getBigDecimal(1), merchantId,p.id()).stream()
                    .reduce(BigDecimal.ZERO,BigDecimal::add);
            if (reserved.add(amount).compareTo(p.amount())>0)
                throw BusinessException.conflict("REFUND_AMOUNT_EXCEEDED","超过可申请退款金额");
            String no = UUID.randomUUID().toString().replace("-","");
            jdbc.update("""
                    INSERT INTO payment_refund(merchant_id,payment_id,operator_id,idempotency_key,out_refund_no,amount,reason)
                    VALUES(?,?,?,?,?,?,?)
                    """,merchantId,p.id(),operatorId,key,no,amount,cleanReason);
            log.info("[{}] refund created refundNo={} amount={} operator={}",
                    order.orderNo(),no,amount,operatorId);
            opLog(merchantId,operatorId,"CREATE","["+order.orderNo()+"] 创建退款 "+no+" 金额"+amount+" "+cleanReason);
            return find(merchantId,no,true);
        });
        return execute(row);
    }

    // Existing legacy refund requests may be retried, but never create a new one from the legacy API.
    public RefundView retryLegacy(long m,String tradeNo,BigDecimal amount,String reason,String key){
        if(key==null||reason==null||amount==null)throw BusinessException.badRequest("REFUND_INVALID","退款参数无效");
        RefundRow row=tx.execute(s->{
            RefundRow r=jdbc.query(SELECT+" WHERE r.merchant_id=? AND r.idempotency_key=?",rs->rs.next()?map(rs):null,m,key);
            if(r==null||!r.tradeNo().equals(tradeNo)||r.amount().compareTo(amount)!=0||!r.reason().equals(reason.trim())
                ||!jdbc.query("SELECT id FROM aftersale_case WHERE merchant_id=? AND refund_no=?",(rs,n)->rs.getLong(1),m,r.no()).isEmpty())
                throw BusinessException.conflict("REFUND_APPROVAL_REQUIRED","新退款必须经过售后资金审批");
            return r;
        });
        return execute(row);
    }
    /** Aggregate leg status: ABNORMAL > CLOSED > PROCESSING/PENDING > SUCCESS. */
    private RefundView aggregateView(List<RefundView> legs){
        if(legs.isEmpty())throw BusinessException.conflict("REFUND_NOT_FOUND","退款记录缺失");
        String status;
        if(legs.stream().anyMatch(v->"ABNORMAL".equals(v.status())))status="ABNORMAL";
        else if(legs.stream().anyMatch(v->"CLOSED".equals(v.status())))status="CLOSED";
        else if(legs.stream().anyMatch(v->Set.of("PENDING","PROCESSING").contains(v.status())))status="PROCESSING";
        else if(legs.stream().allMatch(v->"SUCCESS".equals(v.status())))status="SUCCESS";
        else status=legs.get(0).status();
        RefundView first=legs.get(0);
        BigDecimal total=legs.stream().map(RefundView::amount).reduce(BigDecimal.ZERO,BigDecimal::add);
        return new RefundView(first.outRefundNo(),first.outTradeNo(),first.refundId(),total,first.reason(),status);
    }
    /** Syncs every live leg of an approved case (either channel). */
    public RefundView syncApproved(long m,long caseId){
        String[] approved=jdbc.query("SELECT refund_no,refund_channel,status FROM aftersale_case WHERE merchant_id=? AND id=?",r->r.next()?new String[]{r.getString(1),r.getString(2),r.getString(3)}:null,m,caseId);
        if(approved==null)throw BusinessException.notFound("AFTERSALE_NOT_FOUND","售后单不存在");
        if(!"APPROVED".equals(approved[2]))throw BusinessException.conflict("REFUND_APPROVAL_REQUIRED","尚未批准退款");
        if("SHARE".equals(approved[1])){
            List<String> legs=jdbc.query("SELECT out_refund_no FROM share_payment_refund WHERE merchant_id=? AND aftersale_case_id=? AND refund_type='AFTERSALE' AND superseded=0 ORDER BY id",(r,n)->r.getString(1),m,caseId);
            if(legs.isEmpty())throw BusinessException.conflict("REFUND_APPROVAL_REQUIRED","尚未批准退款");
            return aggregateView(legs.stream().map(no->shareEngine().syncShareRefund(m,no)).toList());
        }
        if(approved[0]==null)throw BusinessException.conflict("REFUND_APPROVAL_REQUIRED","尚未批准退款");
        return sync(m,approved[0]);
    }
    public RefundView executeApproved(long m,long caseId){
        RefundRow row=tx.execute(s->{
            Long oid=jdbc.query("SELECT order_id FROM aftersale_case WHERE merchant_id=? AND id=?",r->r.next()?r.getLong(1):null,m,caseId);
            if(oid==null)throw BusinessException.notFound("AFTERSALE_NOT_FOUND","售后单不存在");
            String[] orderState=SalesOrderLock.byId(jdbc,m,oid,"order_status,fulfillment_status,fulfillment_mode,order_no",
                r->r.next()?new String[]{r.getString(1),r.getString(2),r.getString(3),r.getString(4)}:null);
            String state=orderState==null?null:orderState[0];
            String[] approved=jdbc.query("SELECT refund_no,refund_channel FROM aftersale_case WHERE merchant_id=? AND id=? AND order_id=? AND status='APPROVED' FOR UPDATE",r->r.next()?new String[]{r.getString(1),r.getString(2)}:null,m,caseId,oid);
            if(approved==null)throw BusinessException.conflict("REFUND_APPROVAL_REQUIRED","尚未批准退款");
            if("SHARE".equals(approved[1])){
                String shareCaseType=jdbc.query("SELECT case_type FROM aftersale_case WHERE merchant_id=? AND id=?",
                    x->x.next()?x.getString(1):null,m,caseId);
                if("REFUND_ONLY".equals(shareCaseType)&&orderState!=null&&"MULTI".equals(orderState[2])
                        &&Set.of("PARTIALLY_SHIPPED","SHIPPED","SIGNED").contains(orderState[1])) {
                    log.error("[{}] approved SHARE REFUND_ONLY execution blocked: MULTI order fulfillment={}",
                            orderState[3],orderState[1]);
                    throw BusinessException.conflict("REFUND_PARTIAL_SHIPMENT","多仓订单已有包裹发货，不能执行未发货整单退款；请走退货退款审批");
                }
                return null; // dispatched below, outside this tx
            }
            String no=approved[0];
            if(no==null)throw BusinessException.conflict("REFUND_APPROVAL_REQUIRED","尚未批准退款");
            Long paymentId=jdbc.query("SELECT payment_id FROM payment_refund WHERE merchant_id=? AND out_refund_no=?",
                    r->r.next()?r.getLong(1):null,m,no);
            if(paymentId==null||jdbc.query("SELECT id FROM payment_transaction WHERE merchant_id=? AND id=? AND order_id=? FOR UPDATE",
                    r->r.next()?r.getLong(1):null,m,paymentId,oid)==null)
                throw BusinessException.notFound("REFUND_NOT_FOUND","退款记录缺失");
            RefundRow r=find(m,no,true);
            if(r==null)throw BusinessException.notFound("REFUND_NOT_FOUND","退款记录缺失");
            if(Set.of("CREATING","UNKNOWN").contains(r.status())&&!Set.of("PAID","SHIPPED","COMPLETED").contains(state))
                throw BusinessException.conflict("REFUND_REVIEW_REQUIRED","订单出现异常，先核实原退款");
            // Defense in depth: a REFUND_ONLY approval must never execute once a
            // MULTI package has shipped, even if approval predates the shipment.
            String caseType=jdbc.query("SELECT case_type FROM aftersale_case WHERE merchant_id=? AND id=?",
                x->x.next()?x.getString(1):null,m,caseId);
            if("REFUND_ONLY".equals(caseType)&&orderState!=null&&"MULTI".equals(orderState[2])
                    &&Set.of("PARTIALLY_SHIPPED","SHIPPED","SIGNED").contains(orderState[1])) {
                log.error("[{}] approved REFUND_ONLY execution blocked: MULTI order fulfillment={}",
                        orderState[3],orderState[1]);
                throw BusinessException.conflict("REFUND_PARTIAL_SHIPMENT","多仓订单已有包裹发货，不能执行未发货整单退款；请走退货退款审批");
            }
            return r;
        });
        if(row==null){
            // V55 SHARE channel: execute every live leg; report the aggregate
            // status on the first leg so single-view callers stay truthful.
            List<RefundView> legs=shareEngine().executeApprovedShareRefunds(m,caseId);
            return aggregateView(legs);
        }
        return execute(row);
    }
    private RefundView execute(RefundRow row){
        Objects.requireNonNull(row);
        if(row.superseded())throw BusinessException.conflict("REFUND_SUPERSEDED","该退款单已被重建替代，请查看新退款单");
        if(row.manualRequired())throw BusinessException.conflict("REFUND_MANUAL_REQUIRED","该退款已转人工处理");
        if(Set.of("CREATING","UNKNOWN").contains(row.status())&&!gateway.refundCreationEnabled())
            throw BusinessException.conflict("REFUND_DISABLED","微信退款尚未启用");
        // The same merchant refund number is always reused after an uncertain response.
        if ("CREATING".equals(row.status()) || "UNKNOWN".equals(row.status())) {
            try {
                apply(row.merchantId(),row.no(), gateway.createRefund(row.transactionId(),row.no(),fen(row.amount()),fen(row.total()),row.reason()));
            } catch (RuntimeException ex) {
                markUnknown(row.no());
                log.warn("退款申请待核实，退款单号={}，异常={}",row.no(),ex.toString());
            }
        }
        return get(row.merchantId(),row.no());
    }

    public RefundView get(long merchantId,String no) {
        if(isShareRefund(merchantId,no))return shareEngine().shareRefundView(merchantId,no);
        return view(require(merchantId,no));
    }
    public List<RefundView> list(long merchantId, String tradeNo, int limit) {
        if (limit<1 || limit>200 || (tradeNo!=null && tradeNo.length()>32))
            throw BusinessException.badRequest("REFUND_QUERY_INVALID","退款查询参数无效");
        String sql=SELECT+" WHERE r.merchant_id=?"+(tradeNo==null||tradeNo.isBlank()?"":" AND p.out_trade_no=?")+" ORDER BY r.id DESC LIMIT ?";
        List<RefundView> out=new java.util.ArrayList<>((tradeNo==null||tradeNo.isBlank()?jdbc.query(sql,(rs,n)->map(rs),merchantId,limit):
                jdbc.query(sql,(rs,n)->map(rs),merchantId,tradeNo,limit)).stream().map(this::view).toList());
        // V55: merge share-channel refunds (same view shape). A share trade
        // number matches only share rows and vice versa.
        if(sharePayments!=null){
            out.addAll(sharePayments.listShareRefunds(merchantId,tradeNo,limit));
            if(out.size()>limit)out=new java.util.ArrayList<>(out.subList(0,limit));
        }
        return out;
    }
    /** Unified abnormal-refund inbox: normal + share, with or without an
     * aftersale case. Includes superseded rows flagged manual (possible
     * double refund) which the old todo count hid. */
    public ExceptionPage exceptions(long merchantId,String keyword,String status,int page,int size){
        if(page<1||page>100000||size<1||size>100)throw BusinessException.badRequest("REFUND_PAGE","分页无效");
        String kw=keyword==null?"":keyword.trim();
        if(kw.length()>64)throw BusinessException.badRequest("REFUND_KEYWORD","关键字过长");
        String st=status==null?"":status.trim().toUpperCase();
        if(!st.isEmpty()&&!Set.of("ABNORMAL","CLOSED","PROCESSING","SUCCESS","PENDING","CREATING","UNKNOWN").contains(st))
            throw BusinessException.badRequest("REFUND_STATUS","退款状态无效");
        String like="%"+kw.replace("\\","\\\\").replace("%","\\%").replace("_","\\_")+"%";
        String union="""
            SELECT 'PAYMENT' source,r.out_refund_no,r.refund_id,p.out_trade_no,p.transaction_id,
              r.amount,r.reason,NULL refund_type,r.status,r.manual_required,r.superseded,r.retry_count,
              NULL failure_message,p.customer_id,c.customer_no,c.display_name customer_name,
              p.order_id,o.order_no,NULL share_order_id,
              (SELECT ac.id FROM aftersale_case ac WHERE ac.merchant_id=r.merchant_id AND ac.refund_no=r.out_refund_no LIMIT 1) aftersale_case_id,
              r.created_at,r.updated_at
            FROM payment_refund r
            JOIN payment_transaction p ON p.id=r.payment_id AND p.merchant_id=r.merchant_id
            JOIN sales_order o ON o.id=p.order_id AND o.merchant_id=r.merchant_id
            LEFT JOIN customer c ON c.id=p.customer_id AND c.merchant_id=r.merchant_id
            WHERE r.merchant_id=? AND (r.manual_required=1 OR r.status IN ('ABNORMAL','CLOSED'))
            UNION ALL
            SELECT 'SHARE',r.out_refund_no,r.refund_id,p.out_trade_no,p.transaction_id,
              r.amount,r.reason,r.refund_type,r.status,r.manual_required,r.superseded,r.retry_count,
              r.failure_message,p.customer_id,c.customer_no,c.display_name,
              so.sales_order_id,so.sales_order_no,r.share_order_id,r.aftersale_case_id,
              r.created_at,r.updated_at
            FROM share_payment_refund r
            JOIN share_payment_transaction p ON p.id=r.share_payment_id AND p.merchant_id=r.merchant_id
            JOIN share_order so ON so.id=r.share_order_id AND so.merchant_id=r.merchant_id
            LEFT JOIN customer c ON c.id=p.customer_id AND c.merchant_id=r.merchant_id
            WHERE r.merchant_id=? AND (r.manual_required=1 OR r.status IN ('ABNORMAL','CLOSED'))
            """;
        String where=" WHERE (?='' OR status=?) AND (?='' OR out_refund_no LIKE ? ESCAPE '\\\\' OR out_trade_no LIKE ? ESCAPE '\\\\' OR order_no LIKE ? ESCAPE '\\\\' OR customer_no LIKE ? ESCAPE '\\\\' OR CAST(share_order_id AS CHAR)=?)";
        Object[] args={merchantId,merchantId,st,st,kw,like,like,like,like,kw};
        Long total=jdbc.queryForObject("SELECT COUNT(*) FROM ("+union+") x"+where,Long.class,args);
        Object[] pageArgs=java.util.Arrays.copyOf(args,args.length+2);
        pageArgs[args.length]=size;pageArgs[args.length+1]=(long)(page-1)*size;
        List<ExceptionView> items=jdbc.query("SELECT * FROM ("+union+") x"+where+" ORDER BY updated_at DESC,out_refund_no DESC LIMIT ? OFFSET ?",
          (rs,n)->new ExceptionView(rs.getString("source"),rs.getString("out_refund_no"),rs.getString("refund_id"),
            rs.getString("out_trade_no"),rs.getString("transaction_id"),rs.getBigDecimal("amount"),rs.getString("reason"),
            rs.getString("refund_type"),rs.getString("status"),rs.getInt("manual_required")==1,rs.getInt("superseded")==1,
            rs.getInt("retry_count"),rs.getString("failure_message"),rs.getObject("customer_id",Long.class),
            rs.getString("customer_no"),rs.getString("customer_name"),rs.getObject("order_id",Long.class),
            rs.getString("order_no"),rs.getObject("share_order_id",Long.class),rs.getObject("aftersale_case_id",Long.class),
            rs.getObject("created_at",java.time.LocalDateTime.class),rs.getObject("updated_at",java.time.LocalDateTime.class)),pageArgs);
        return new ExceptionPage(items,total==null?0:total);
    }
    public record ExceptionView(String source,String outRefundNo,String refundId,String outTradeNo,String transactionId,
        BigDecimal amount,String reason,String refundType,String status,boolean manualRequired,boolean superseded,
        int retryCount,String failureMessage,Long customerId,String customerNo,String customerName,Long orderId,
        String orderNo,Long shareOrderId,Long aftersaleCaseId,java.time.LocalDateTime createdAt,java.time.LocalDateTime updatedAt){}
    public record ExceptionPage(List<ExceptionView> items,long total){}
    public RefundView sync(long merchantId,String no) {
        if(isShareRefund(merchantId,no))return shareEngine().syncShareRefund(merchantId,no);
        require(merchantId,no);
        try {
            apply(merchantId,no,gateway.queryRefund(no));
        } catch (WechatRefundGateway.RefundNotFoundException ex) {
            // V45-3: WeChat has no such refund — the create never landed.
            // Resend with the SAME out_refund_no (idempotent at WeChat)
            // instead of querying forever; beyond the retry cap, or when
            // WeChat had already acknowledged it (PROCESSING/ABNORMAL),
            // flag manual handling. Covers reconcile, manual sync and
            // notification re-query alike; never stuck in UNKNOWN.
            resendAfterNotFound(merchantId,no);
        }
        return get(merchantId,no);
    }
    public void verifiedNotification(String no) {
        Long merchantId=jdbc.query("SELECT merchant_id FROM payment_refund WHERE out_refund_no=?",
                rs->rs.next()?rs.getLong(1):null,no);
        if (merchantId==null) {
            // V55: share-channel refund notifications route to the share engine.
            Long shareMerchant=sharePayments==null?null:sharePayments.shareRefundMerchantId(no);
            if (shareMerchant==null) throw BusinessException.notFound("REFUND_NOT_FOUND","退款单不存在");
            shareEngine().syncShareRefund(shareMerchant,no);
            return;
        }
        // Re-query through the signed SDK, rather than trusting callback fields as settlement data.
        sync(merchantId,no);
    }
    @Scheduled(fixedDelayString="${fahuo.payment.wechat.refund-scan-ms:60000}")
    public void reconcile() {
        if (!gateway.isEnabled()) return;
        List<Pending> rows=jdbc.query("""
                SELECT merchant_id,out_refund_no FROM payment_refund
                WHERE status IN ('CREATING','UNKNOWN','PROCESSING','ABNORMAL')
                  AND (manual_required=0 OR status IN ('PROCESSING','ABNORMAL'))
                  AND (superseded=0 OR status IN ('PROCESSING','ABNORMAL'))
                  AND updated_at < DATE_SUB(NOW(3), INTERVAL 1 MINUTE)
                ORDER BY updated_at,id LIMIT 30
                """,(rs,n)->new Pending(rs.getLong(1),rs.getString(2)));
        for (Pending row:rows) {
            // sync() itself resends same-number / flags manual when WeChat
            // has never seen the refund (V45-3), so UNKNOWN cannot stick.
            try { sync(row.merchantId(),row.no()); }
            catch (RuntimeException ex) {
                markUnknown(row.no());
                log.warn("退款查单待核实，退款单号={}",row.no());
            }
        }
        rebuildAbnormalRefunds();
    }

    private void flagManual(long merchantId,String no,String orderNo,RefundRow r,String why){
        jdbc.update("UPDATE payment_refund SET manual_required=1,updated_at=NOW(3) WHERE merchant_id=? AND out_refund_no=?",
                merchantId,no);
        jdbc.update("""
                INSERT INTO aftersale_event(merchant_id,case_id,actor_type,actor_id,action)
                SELECT merchant_id,id,'SYSTEM',0,'REFUND_MANUAL' FROM aftersale_case
                WHERE merchant_id=? AND refund_no=?
                """,merchantId,no);
        log.error("[{}] refund {} flagged manual_required: {} amount={} status={} retry={}",
                orderNo,no,why,r.amount(),r.status(),r.retryCount());
        opLog(merchantId,r.operatorId(),"REFUND_MANUAL",
                "["+orderNo+"] 退款转人工 "+no+" 金额"+r.amount()+" "+why);
    }
    private void resendAfterNotFound(long merchantId,String no){
        if(!gateway.refundCreationEnabled()){
            log.warn("refund {} not found at WeChat but refund creation disabled; cannot resend",no);
            return;
        }
        RefundRow resend=tx.execute(s->{
            long[] locator=jdbc.query("""
                    SELECT p.order_id,p.id FROM payment_refund r
                    JOIN payment_transaction p ON p.merchant_id=r.merchant_id AND p.id=r.payment_id
                    WHERE r.merchant_id=? AND r.out_refund_no=?
                    """,r->r.next()?new long[]{r.getLong(1),r.getLong(2)}:null,merchantId,no);
            if(locator==null)return null;
            String orderNo=SalesOrderLock.byId(jdbc,merchantId,locator[0],"order_no",
                    r->r.next()?r.getString(1):null);
            if(orderNo==null||jdbc.query("SELECT id FROM payment_transaction WHERE merchant_id=? AND id=? AND order_id=? FOR UPDATE",
                    r->r.next()?r.getLong(1):null,merchantId,locator[1],locator[0])==null)return null;
            RefundRow r=find(merchantId,no,true);
            if(r==null||r.superseded()||r.manualRequired())return null;
            if(!Set.of("CREATING","UNKNOWN").contains(r.status())){
                // WeChat acknowledged this refund before, now it is gone:
                // resending could double-refund, a human must reconcile.
                flagManual(merchantId,no,orderNo,r,"微信曾受理后查无此单，禁止自动重发");
                return null;
            }
            if(r.retryCount()>=3){
                flagManual(merchantId,no,orderNo,r,"微信查无此单且同号重发已达3次");
                return null;
            }
            jdbc.update("UPDATE payment_refund SET retry_count=retry_count+1,updated_at=NOW(3) WHERE merchant_id=? AND out_refund_no=?",
                    merchantId,no);
            log.warn("[{}] refund {} not found at WeChat; resending same out_refund_no attempt={} amount={}",
                    orderNo,no,r.retryCount()+1,r.amount());
            return find(merchantId,no,true);
        });
        if(resend!=null){
            try { execute(resend); }
            catch (RuntimeException ex) {
                log.warn("退款同号重发待核实，退款单号={}",no,ex);
            }
        }
    }

    /**
     * V51 P1: ABNORMAL/CLOSED refunds are rebuilt as a new refund row (same
     * payment and amount) up to 3 times with exponential backoff on
     * updated_at (1, 2, 4 minutes); the old row is superseded so it stops
     * reserving the amount, and an aftersale case pointing at it follows to
     * the new refund number. After 3 rebuilds the refund is flagged
     * manual_required and logged as an error for staff handling.
     */
    public void rebuildAbnormalRefunds() {
        // V56 (user-confirmed): ABNORMAL never auto-rebuilds (double-refund
        // window if staff refunded manually at the merchant console); flag
        // manual_required for the todo list and wait for confirmRebuild.
        // CLOSED keeps auto-rebuild.
        List<Pending> abnormal=jdbc.query("""
                SELECT merchant_id,out_refund_no FROM payment_refund
                WHERE status='ABNORMAL' AND superseded=0 AND manual_required=0
                ORDER BY updated_at,id LIMIT 30
                """,(rs,n)->new Pending(rs.getLong(1),rs.getString(2)));
        for (Pending row:abnormal) {
            RefundRow r=find(row.merchantId(),row.no(),false);
            if(r==null)continue;
            jdbc.update("UPDATE payment_refund SET manual_required=1,updated_at=NOW(3) WHERE merchant_id=? AND out_refund_no=? AND manual_required=0",
                    row.merchantId(),row.no());
            jdbc.update("""
                    INSERT INTO aftersale_event(merchant_id,case_id,actor_type,actor_id,action)
                    SELECT merchant_id,id,'SYSTEM',0,'REFUND_MANUAL' FROM aftersale_case
                    WHERE merchant_id=? AND refund_no=?
                    """,row.merchantId(),row.no());
            log.error("refund {} ABNORMAL flagged manual_required, awaiting staff confirm-rebuild amount={}",row.no(),r.amount());
            opLog(row.merchantId(),r.operatorId(),"REFUND_MANUAL",
                    "退款ABNORMAL转人工确认重建 "+row.no()+" 金额"+r.amount());
        }
        List<Pending> rows=jdbc.query("""
                SELECT merchant_id,out_refund_no FROM payment_refund
                WHERE status='CLOSED' AND superseded=0 AND manual_required=0
                  AND updated_at < DATE_SUB(NOW(3), INTERVAL (1<<retry_count) MINUTE)
                ORDER BY updated_at,id LIMIT 30
                """,(rs,n)->new Pending(rs.getLong(1),rs.getString(2)));
        for (Pending row:rows) {
            try {
                // Local CLOSED is not proof: only a remote-verified CLOSED
                // may be rebuilt under a new number (WeChat refund rules).
                RefundResult remote;
                try { remote=gateway.queryRefund(row.no()); }
                catch (WechatRefundGateway.RefundNotFoundException ex) {
                    jdbc.update("UPDATE payment_refund SET manual_required=1,updated_at=NOW(3) WHERE merchant_id=? AND out_refund_no=?",
                            row.merchantId(),row.no());
                    log.error("refund {} local CLOSED but not found at WeChat; manual handling, no rebuild",row.no());
                    continue;
                }
                apply(row.merchantId(),row.no(),remote);
                if ("CLOSED".equals(remote.status())) rebuildOne(row.merchantId(),row.no(),false);
                else log.warn("refund {} local CLOSED but remote {}; no rebuild",row.no(),remote.status());
            } catch (RuntimeException ex) {
                jdbc.update("UPDATE payment_refund SET updated_at=NOW(3) WHERE merchant_id=? AND out_refund_no=? AND status='CLOSED'",
                        row.merchantId(),row.no());
                log.warn("退款异常重建失败，退款单号={}",row.no(),ex);
            }
        }
    }
    /**
     * Staff-confirmed rebuild. Per WeChat refund rules only a remote CLOSED
     * refund may be re-applied under a new out_refund_no: SUCCESS is done,
     * PROCESSING may still succeed, ABNORMAL is non-terminal (funds in the
     * intermediate account; abnormal-refund API / merchant console), and
     * not-found / network / identity mismatch leave the original unknown.
     * All of those block rebuilding. The original is re-queried outside
     * locks and applied with strict identity checks first.
     */
    public RefundView confirmRebuild(long merchantId,long operatorId,String no) {
        if(isShareRefund(merchantId,no)){
            RefundView fresh=shareEngine().confirmRebuildShareRefund(merchantId,operatorId,no);
            opLog(merchantId,operatorId,"REFUND_REBUILD_CONFIRM","人工确认重建分享退款 "+no+" 新单号"+fresh.outRefundNo());
            return fresh;
        }
        RefundRow r=find(merchantId,no,false);
        if(r==null)throw BusinessException.notFound("REFUND_NOT_FOUND","退款单不存在");
        if(r.superseded()||!Set.of("ABNORMAL","CLOSED").contains(r.status()))
            throw BusinessException.conflict("REFUND_NOT_ABNORMAL","仅ABNORMAL/CLOSED退款可人工核实重建");
        if(!gateway.isEnabled())
            throw BusinessException.conflict("REFUND_DISABLED","微信退款尚未启用，无法查单核实原退款");
        RefundResult remote;
        try { remote=gateway.queryRefund(no); }
        catch (WechatRefundGateway.RefundNotFoundException ex) {
            jdbc.update("UPDATE payment_refund SET manual_required=1,updated_at=NOW(3) WHERE merchant_id=? AND out_refund_no=?",
                    merchantId,no);
            throw BusinessException.conflict("REFUND_REBUILD_BLOCKED","微信查无原退款单，禁止换号重建，请人工核对");
        } catch (RuntimeException ex) {
            throw BusinessException.conflict("REFUND_REBUILD_BLOCKED","查询微信原退款失败，结果未知，禁止重建："+ex.getMessage());
        }
        apply(merchantId,no,remote);
        if(!"CLOSED".equals(remote.status()))
            throw BusinessException.conflict("REFUND_REBUILD_BLOCKED","原退款微信状态为"+remote.status()
                +("ABNORMAL".equals(remote.status())
                    ?"（退款异常，资金在微信中间账户，须走发起异常退款或商户平台处理，禁止换号重建）"
                    :"，禁止重建防重复退款"));
        r=find(merchantId,no,false);
        log.info("refund {} remote CLOSED verified, rebuild confirmed by operator={} amount={}",no,operatorId,r.amount());
        opLog(merchantId,operatorId,"REFUND_REBUILD_CONFIRM","人工确认重建退款 "+no+" 金额"+r.amount());
        String fresh=rebuildOne(merchantId,no,true);
        if(fresh==null)throw BusinessException.conflict("REFUND_REBUILD_BLOCKED","退款重建被阻断（已达重试上限或状态变化），请人工处理");
        return get(merchantId,fresh);
    }
    private String rebuildOne(long merchantId,String no,boolean manualConfirmed) {
        RefundRow fresh=tx.execute(s->{
            long[] locator=jdbc.query("""
                    SELECT p.order_id,p.id FROM payment_refund r
                    JOIN payment_transaction p ON p.merchant_id=r.merchant_id AND p.id=r.payment_id
                    WHERE r.merchant_id=? AND r.out_refund_no=?
                    """,r->r.next()?new long[]{r.getLong(1),r.getLong(2)}:null,merchantId,no);
            if(locator==null)return null;
            String orderNo=SalesOrderLock.byId(jdbc,merchantId,locator[0],"order_no",
                    r->r.next()?r.getString(1):null);
            if(orderNo==null||jdbc.query("SELECT id FROM payment_transaction WHERE merchant_id=? AND id=? AND order_id=? FOR UPDATE",
                    r->r.next()?r.getLong(1):null,merchantId,locator[1],locator[0])==null)return null;
            RefundRow r=find(merchantId,no,true);
            if(r==null||r.superseded()||(r.manualRequired()&&!manualConfirmed)
                    ||!"CLOSED".equals(r.status()))return null;
            if(r.retryCount()>=3){
                jdbc.update("UPDATE payment_refund SET manual_required=1,updated_at=NOW(3) WHERE merchant_id=? AND out_refund_no=?",
                        merchantId,no);
                jdbc.update("""
                        INSERT INTO aftersale_event(merchant_id,case_id,actor_type,actor_id,action)
                        SELECT merchant_id,id,'SYSTEM',0,'REFUND_MANUAL' FROM aftersale_case
                        WHERE merchant_id=? AND refund_no=?
                        """,merchantId,no);
                log.error("[{}] refund {} abnormal after {} rebuilds, manual handling required amount={}",
                        orderNo,no,r.retryCount(),r.amount());
                opLog(merchantId,r.operatorId(),"REFUND_MANUAL",
                        "["+orderNo+"] 退款异常重试3次转人工 "+no+" 金额"+r.amount());
                return null;
            }
            String freshNo=UUID.randomUUID().toString().replace("-","");
            jdbc.update("""
                    INSERT INTO payment_refund(merchant_id,payment_id,operator_id,idempotency_key,
                        out_refund_no,amount,reason,retry_count)
                    VALUES(?,?,?,?,?,?,?,?)
                    """,merchantId,r.paymentId(),r.operatorId(),
                    "retry-"+no+"-"+(r.retryCount()+1),freshNo,r.amount(),r.reason(),r.retryCount()+1);
            jdbc.update("UPDATE payment_refund SET superseded=1,updated_at=NOW(3) WHERE merchant_id=? AND out_refund_no=?",
                    merchantId,no);
            int moved=jdbc.update("UPDATE aftersale_case SET refund_no=? WHERE merchant_id=? AND refund_no=?",
                    freshNo,merchantId,no);
            if(moved>0)jdbc.update("""
                    INSERT INTO aftersale_event(merchant_id,case_id,actor_type,actor_id,action)
                    SELECT merchant_id,id,'SYSTEM',0,'REFUND_RETRY' FROM aftersale_case
                    WHERE merchant_id=? AND refund_no=?
                    """,merchantId,freshNo);
            log.info("[{}] refund rebuilt old={} new={} retry={} amount={} aftersaleMoved={}",
                    orderNo,no,freshNo,r.retryCount()+1,r.amount(),moved);
            return find(merchantId,freshNo,true);
        });
        if(fresh!=null){execute(fresh);return fresh.no();}
        return null;
    }
    private void markUnknown(String no) {
        jdbc.update("""
                UPDATE payment_refund SET status=CASE WHEN status='CREATING' THEN 'UNKNOWN' ELSE status END,updated_at=NOW(3)
                WHERE out_refund_no=? AND status IN ('CREATING','UNKNOWN','PROCESSING','ABNORMAL')
                """,no);
    }
    private void apply(long merchantId,String no,RefundResult remote) {
        tx.executeWithoutResult(s -> {
            // Resolve identity without locking; settlement must use order -> payment -> refund.
            long[] locator=jdbc.query("""
                    SELECT p.order_id,p.id FROM payment_refund r
                    JOIN payment_transaction p ON p.merchant_id=r.merchant_id AND p.id=r.payment_id
                    WHERE r.merchant_id=? AND r.out_refund_no=?
                    """,r->r.next()?new long[]{r.getLong(1),r.getLong(2)}:null,merchantId,no);
            String orderNo=locator==null?null:SalesOrderLock.byId(jdbc,merchantId,locator[0],"order_no",
                    r->r.next()?r.getString(1):null);
            if(locator==null||orderNo==null
                    ||jdbc.query("SELECT id FROM payment_transaction WHERE merchant_id=? AND id=? AND order_id=? FOR UPDATE",
                    r->r.next()?r.getLong(1):null,merchantId,locator[1],locator[0])==null)
                throw BusinessException.conflict("REFUND_RESULT_MISMATCH","微信退款结果与本地记录不一致");
            RefundRow r=find(merchantId,no,true);
            if (r==null || r.paymentId()!=locator[1] || remote==null || !no.equals(remote.outRefundNo()) || !r.tradeNo().equals(remote.outTradeNo())
                    || !r.transactionId().equals(remote.transactionId()) || remote.refundId()==null || remote.refundId().isBlank()
                    || !Objects.equals(remote.refundFen(),fen(r.amount())) || !Objects.equals(remote.totalFen(),fen(r.total()))
                    || !"CNY".equals(remote.currency()) || remote.status()==null || !REMOTE.contains(remote.status())
                    || (r.refundId()!=null && !r.refundId().equals(remote.refundId())))
                throw BusinessException.conflict("REFUND_RESULT_MISMATCH","微信退款结果与本地记录不一致");
            if ("SUCCESS".equals(r.status())) return;
            if (r.superseded()) {
                // The rebuilt replacement may also succeed: record the truth,
                // flag manual handling and shout in the log. On SUCCESS freeze
                // every other live refund on this payment until reconciled.
                jdbc.update("UPDATE payment_refund SET status=?,refund_id=?,manual_required=1,updated_at=NOW(3) WHERE merchant_id=? AND out_refund_no=?",
                        remote.status(),remote.refundId(),merchantId,no);
                log.error("superseded refund {} turned {} after rebuild; check for double refund",no,remote.status());
                if ("SUCCESS".equals(remote.status())) {
                    int frozen=jdbc.update("""
                            UPDATE payment_refund SET manual_required=1,updated_at=NOW(3)
                            WHERE merchant_id=? AND payment_id=? AND out_refund_no<>?
                              AND superseded=0
                              AND status IN ('CREATING','UNKNOWN','PROCESSING','ABNORMAL','CLOSED')
                            """,merchantId,r.paymentId(),no);
                    if (frozen>0) log.error("superseded refund {} SUCCESS froze {} sibling refunds on payment {}",
                            no,frozen,r.paymentId());
                }
                return;
            }
            if ("CLOSED".equals(r.status()) && !"CLOSED".equals(remote.status())) {
                // V45-3: local CLOSED but WeChat says otherwise (SUCCESS /
                // PROCESSING / ABNORMAL). Record the remote truth and flag
                // manual handling like the superseded path: rebuilding a
                // CLOSED row that actually refunded would double-refund, so
                // manual_required + the recorded status block rebuildOne.
                jdbc.update("UPDATE payment_refund SET status=?,refund_id=?,manual_required=1,updated_at=NOW(3) WHERE merchant_id=? AND out_refund_no=?",
                        remote.status(),remote.refundId(),merchantId,no);
                jdbc.update("""
                        INSERT INTO aftersale_event(merchant_id,case_id,actor_type,actor_id,action)
                        SELECT merchant_id,id,'SYSTEM',0,'REFUND_MANUAL' FROM aftersale_case
                        WHERE merchant_id=? AND refund_no=?
                        """,merchantId,no);
                log.error("[{}] refund {} local CLOSED but remote {}; recorded truth, manual handling required, rebuild blocked amount={}",
                        orderNo,no,remote.status(),r.amount());
                opLog(merchantId,r.operatorId(),"REFUND_MANUAL",
                        "["+orderNo+"] 退款本地已关闭但微信为"+remote.status()+"，记录真相转人工 "+no+" 金额"+r.amount());
                return;
            }
            if ("ABNORMAL".equals(r.status()) && "PROCESSING".equals(remote.status())) {
                // Record remote truth; keeping local ABNORMAL hid a
                // still-processing refund behind the rebuild entry point.
                jdbc.update("UPDATE payment_refund SET status='PROCESSING',refund_id=?,manual_required=1,updated_at=NOW(3) WHERE merchant_id=? AND out_refund_no=?",
                        remote.refundId(),merchantId,no);
                return;
            }
            // Once WeChat acknowledges the refund, not-found resend attempts
            // no longer count against the ABNORMAL/CLOSED rebuild budget.
            // A rebuilt row (idempotency_key 'retry-...') keeps its rebuild
            // count, otherwise PROCESSING would reset it and the
            // 3-rebuilds-then-manual cap could never be reached.
            boolean rebuilt=r.idempotencyKey()!=null&&r.idempotencyKey().startsWith("retry-");
            jdbc.update("UPDATE payment_refund SET status=?,refund_id=?,manual_required=CASE WHEN ?='ABNORMAL' THEN 1 WHEN ?='SUCCESS' THEN 0 ELSE manual_required END,retry_count=IF(? IN ('PROCESSING','SUCCESS') AND ?=0,0,retry_count),updated_at=NOW(3) WHERE merchant_id=? AND out_refund_no=?",
                    remote.status(),remote.refundId(),remote.status(),remote.status(),remote.status(),rebuilt?1:0,merchantId,no);
            // V46: only once a PAYMENT_REVIEW refund is confirmed SUCCESS may
            // the order's still-RESERVED reservations be released. Stock is
            // never released on refund creation, PROCESSING, or failure.
            if ("SUCCESS".equals(remote.status()) && !"SUCCESS".equals(r.status())) {
                releaseReviewOrderReservations(merchantId, locator[0]);
                cancelUnshippedAfterFullRefund(merchantId, locator[0], orderNo, r);
            }
        });
    }

    /**
     * P1 B2: once cumulative SUCCESS refunds cover the whole payment and
     * the order is still unshipped, cancel its unshipped shipping task /
     * packages / warehouse tasks in this same transaction, so no WAITING
     * task survives a confirmed whole-order refund (direct refunds never
     * cancelled anything before; aftersale approvals cancel at approval
     * time, making this a no-op there). Partial refunds cancel nothing:
     * they carry no item linkage, and the shipment guard keeps blocking
     * picking until the merchant resolves the order manually. Inventory
     * is untouched; manual restock restores it. Runs under the order lock
     * apply() already holds; no remote call under the lock.
     */
    private void cancelUnshippedAfterFullRefund(long merchantId, long orderId,
                                                String orderNo, RefundRow r) {
        String[] state = SalesOrderLock.byId(jdbc, merchantId, orderId,
                "order_status,fulfillment_status",
                rs -> rs.next() ? new String[]{rs.getString(1), rs.getString(2)} : null);
        if (state == null || !"PAID".equals(state[0])
                || !Set.of("UNFULFILLED", "PACKED").contains(state[1])) return;
        BigDecimal succeeded = jdbc.query("""
                SELECT COALESCE(SUM(amount),0) FROM payment_refund
                WHERE merchant_id=? AND payment_id=? AND status='SUCCESS' FOR UPDATE
                """, rs -> rs.next() ? rs.getBigDecimal(1) : BigDecimal.ZERO,
                merchantId, r.paymentId());
        if (succeeded == null || succeeded.compareTo(r.total()) < 0) {
            log.info("[{}] refund {} SUCCESS but cumulative {} < total {}; unshipped fulfillment kept",
                    orderNo, r.no(), succeeded, r.total());
            return;
        }
        UnshippedFulfillmentCanceller.cancel(jdbc, merchantId, orderId, orderNo,
                r.operatorId(), 0,
                "[" + orderNo + "/%s] 全额退款成功，取消未发货包裹",
                "[" + orderNo + "] 全额退款成功，取消未发货任务", false);
        log.info("[{}] full refund SUCCESS cancelled unshipped fulfillment refundNo={}",
                orderNo, r.no());
    }

    /**
     * V46: releases the still-RESERVED reservations of a PAYMENT_REVIEW order
     * after its full refund is confirmed by WeChat, and closes the order as
     * REFUNDED. Orders in any other state are left untouched, so the normal
     * paid-order refund/restock flow is unchanged. A REVIEW order whose
     * reservations were already deducted (duplicate payment) has nothing to
     * release here and stays in PAYMENT_REVIEW for manual handling.
     */
    private void releaseReviewOrderReservations(long merchantId, long orderId) {
        String orderStatus = SalesOrderLock.byId(jdbc, merchantId, orderId, "order_status",
                rs -> rs.next() ? rs.getString(1) : null);
        if (!"PAYMENT_REVIEW".equals(orderStatus)) return;
        List<OrderReservationIntegrity.Aggregate> reservations =
                OrderReservationIntegrity.reservedAggregates(jdbc, merchantId, orderId);
        if (reservations.isEmpty()) return;
        // Same lock order as the expiry release: warehouse rows, then stock rows.
        WarehouseStockLocks.warehousesShared(jdbc, merchantId,
                reservations.stream().map(OrderReservationIntegrity.Aggregate::warehouseId).toList());
        WarehouseStockLocks.stockRows(jdbc, merchantId, reservations.stream()
                .map(r -> new WarehouseStockLocks.StockKey(r.warehouseId(), r.skuId())).toList());
        for (OrderReservationIntegrity.Aggregate reservation : reservations) {
            int released = jdbc.update("""
                    UPDATE inventory SET reserved_qty=reserved_qty-?, updated_at=NOW(3)
                    WHERE merchant_id=? AND warehouse_id=? AND sku_id=? AND reserved_qty>=?
                    """, reservation.quantity(), merchantId, reservation.warehouseId(), reservation.skuId(),
                    reservation.quantity());
            if (released != 1) throw new IllegalStateException(
                    "支付异常退款释放库存失败，订单ID=" + orderId + "，SKU=" + reservation.skuId());
            insertInventoryTxn(merchantId, reservation.warehouseId(), reservation.skuId(),
                    -reservation.quantity(), orderId, "支付异常全额退款释放预占");
        }
        jdbc.update("""
                UPDATE sales_order_item_reservation SET status='RELEASED', updated_at=NOW(3)
                WHERE merchant_id=? AND order_id=? AND status='RESERVED'
                """, merchantId, orderId);
        jdbc.update("""
                UPDATE sales_order SET order_status='REFUNDED', closed_at=NOW(3), updated_at=NOW(3)
                WHERE merchant_id=? AND id=? AND order_status='PAYMENT_REVIEW'
                """, merchantId, orderId);
        log.info("支付异常订单全额退款成功，已释放预占库存，订单ID={}", orderId);
    }

    /**
     * V46: inventory_txn has one row per (order, warehouse, SKU, type)
     * (uk_inventory_txn_reference); a second RELEASE for the same key
     * accumulates into the existing row instead of violating the unique key.
     */
    private void insertInventoryTxn(long merchantId, long warehouseId, long skuId,
                                    long reservedDelta, long orderId, String remark) {
        InventoryTxnAudit.record(jdbc, merchantId, warehouseId, skuId, "RELEASE", 0, reservedDelta,
                "SALES_ORDER", orderId, remark, "SYSTEM", null, true);
    }
    private static final String SELECT="""
            SELECT r.merchant_id,r.payment_id,r.out_refund_no,r.refund_id,r.amount,r.reason,r.status,
                   p.out_trade_no,p.transaction_id,p.amount AS total,
                   r.retry_count,r.manual_required,r.superseded,r.operator_id,r.idempotency_key
            FROM payment_refund r JOIN payment_transaction p ON p.id=r.payment_id AND p.merchant_id=r.merchant_id
            """;
    private RefundRow find(long merchantId,String no,boolean lock) {
        return jdbc.query(SELECT+" WHERE r.merchant_id=? AND r.out_refund_no=?"+(lock?" FOR UPDATE OF r":""),
                rs->rs.next()?map(rs):null,merchantId,no);
    }
    private RefundRow findByKey(long merchantId,String key) {
        return jdbc.query(SELECT+" WHERE r.merchant_id=? AND r.idempotency_key=? FOR UPDATE OF r",
                rs->rs.next()?map(rs):null,merchantId,key);
    }
    private RefundRow require(long merchantId,String no) {
        RefundRow r=find(merchantId,no,false);
        if(r==null)throw BusinessException.notFound("REFUND_NOT_FOUND","退款单不存在");
        return r;
    }
    private RefundRow map(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new RefundRow(rs.getLong("merchant_id"),rs.getLong("payment_id"),rs.getString("out_refund_no"),
                rs.getString("refund_id"),rs.getBigDecimal("amount"),rs.getString("reason"),rs.getString("status"),
                rs.getString("out_trade_no"),rs.getString("transaction_id"),rs.getBigDecimal("total"),
                rs.getInt("retry_count"),rs.getInt("manual_required")==1,rs.getInt("superseded")==1,
                rs.getLong("operator_id"),rs.getString("idempotency_key"));
    }
    private RefundView view(RefundRow r){return new RefundView(r.no(),r.tradeNo(),r.refundId(),r.amount(),r.reason(),r.status());}
    private long fen(BigDecimal a){return a.movePointRight(2).longValueExact();}
    private record OrderRow(String status,String paymentStatus,String fulfillment,String fulfillmentMode,String orderNo){}
    private record PaymentRow(long id,String transactionId,BigDecimal amount,String status,String currency){}
    private record Pending(long merchantId,String no){}
    private record RefundRow(long merchantId,long paymentId,String no,String refundId,BigDecimal amount,String reason,
                             String status,String tradeNo,String transactionId,BigDecimal total,
                             int retryCount,boolean manualRequired,boolean superseded,long operatorId,
                             String idempotencyKey){}
    public record RefundView(String outRefundNo,String outTradeNo,String refundId,BigDecimal amount,String reason,String status){}
}
