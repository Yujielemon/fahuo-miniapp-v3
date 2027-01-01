package com.jiejie.fahuo.app.service;

import com.fasterxml.jackson.annotation.JsonIgnore;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.jiejie.fahuo.app.wechat.WechatPayGateway;
import com.jiejie.fahuo.app.wechat.WechatPayGateway.PaymentInvocation;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.wechat.pay.java.core.exception.ServiceException;
import com.wechat.pay.java.service.payments.model.Transaction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

@Service
public class ConsumerPaymentService {
    private static final Logger log = LoggerFactory.getLogger(ConsumerPaymentService.class);
    private static final ZoneOffset CHINA_OFFSET = ZoneOffset.ofHours(8);
    private static final DateTimeFormatter RFC3339 = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

    private final JdbcTemplate jdbc;
    private final WechatPayGateway wechat;
    private final ConsumerOrderService orders;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactions;
    private final String merchantCode;
    // P0-3: consecutive fulfillment-task repair failures per order
    // (merchantId:orderId), kept only to decide when the failure log line
    // escalates to an error-level "needs manual intervention" line. The log
    // itself is the record; there is deliberately no admin todo for this.
    private final ConcurrentHashMap<String, Integer> taskRepairFailures = new ConcurrentHashMap<>();
    private final AdminAftersaleService aftersale;
    private final AdminRefundService refunds;

    public ConsumerPaymentService(
            JdbcTemplate jdbc,
            WechatPayGateway wechat,
            ConsumerOrderService orders,
            ObjectMapper objectMapper,
            PlatformTransactionManager transactionManager,
            @Value("${fahuo.consumer.merchant-code:fahuo}") String merchantCode
    ) {
        this(jdbc,wechat,orders,objectMapper,transactionManager,merchantCode,null,null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ConsumerPaymentService(
            JdbcTemplate jdbc,
            WechatPayGateway wechat,
            ConsumerOrderService orders,
            ObjectMapper objectMapper,
            PlatformTransactionManager transactionManager,
            @Value("${fahuo.consumer.merchant-code:fahuo}") String merchantCode,
            AdminAftersaleService aftersale,
            AdminRefundService refunds
    ) {
        this.jdbc = jdbc;
        this.wechat = wechat;
        this.orders = orders;
        this.objectMapper = objectMapper;
        this.transactions = new TransactionTemplate(transactionManager);
        this.transactions.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.merchantCode = merchantCode;
        this.aftersale = aftersale;
        this.refunds = refunds;
    }

    public record CancelView(String status,String refundNo,String message){}

    /**
     * V51 P1 consumer-initiated cancel. Unpaid: verify/close every remote
     * WeChat attempt first, then release reservations and close. Paid but
     * unshipped (PACKED included, free): system auto-review + auto finance
     * approval of a REFUND_ONLY aftersale case, then execute the refund.
     * Shipped orders are rejected towards the aftersale return flow.
     */
    public CancelView cancelOrder(ConsumerPrincipal principal,String orderNo){
        requireActiveCustomer(principal);
        if(orderNo==null||orderNo.isBlank()||orderNo.length()>32)
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"订单不存在");
        OrderPaymentRow order=findOrder(principal,orderNo);
        if(order==null)throw new ResponseStatusException(HttpStatus.NOT_FOUND,"订单不存在");
        long m=principal.merchantId();
        String fulfillment=jdbc.query("SELECT fulfillment_status FROM sales_order WHERE merchant_id=? AND id=?",
                rs->rs.next()?rs.getString(1):null,m,order.id());
        switch(order.orderStatus()){
            case "CLOSED" -> { return new CancelView("CLOSED",null,"订单已取消"); }
            case "REFUNDED" -> { return new CancelView("REFUNDED",null,"订单已退款"); }
            case "PENDING_PAYMENT" -> {
                if(!"UNPAID".equals(order.paymentStatus()))
                    throw new ResponseStatusException(HttpStatus.CONFLICT,"订单支付状态异常，请联系商家处理");
                closeRemoteAttemptsOrThrow(order);
                // Remote close/verify above stays outside any transaction;
                // only the local close (order row lock + reservation release)
                // runs in a business transaction.
                if(Boolean.TRUE.equals(inTransaction(() -> orders.closeUnpaidOrder(order.id())))){
                    log.info("[{}] unpaid order cancelled by consumer",orderNo);
                    return new CancelView("CLOSED",null,"订单已取消，库存已释放");
                }
                // Raced with payment settlement or expiry close: report truth.
                OrderPaymentRow now=findOrder(principal,orderNo);
                if(now!=null&&"CLOSED".equals(now.orderStatus()))
                    return new CancelView("CLOSED",null,"订单已取消");
                log.warn("[{}] unpaid cancel raced, order now {}",orderNo,now==null?null:now.orderStatus());
                throw new ResponseStatusException(HttpStatus.CONFLICT,"订单状态已变化，请刷新后重试");
            }
            case "PAID" -> {
                if(!Set.of("UNFULFILLED","PACKED").contains(fulfillment))
                    throw new ResponseStatusException(HttpStatus.CONFLICT,
                            "订单已发货，不能直接取消，请申请售后退货退款");
                if(aftersale==null||refunds==null)
                    throw new IllegalStateException("取消退款服务未装配");
                var approved=aftersale.autoApproveCancelRefund(m,orderNo,principal.customerId());
                try{
                    var refund=refunds.executeApproved(m,approved.id());
                    log.info("[{}] paid cancel refund executed caseId={} refundNo={} status={}",
                            orderNo,approved.id(),refund.outRefundNo(),refund.status());
                    return new CancelView(refund.status(),refund.outRefundNo(),
                            "SUCCESS".equals(refund.status())?"已取消，退款已到账":"已取消，退款处理中");
                }catch(com.jiejie.fahuo.common.exception.BusinessException ex){
                    // Approval stands; refund execution retries via reconcile /
                    // staff execute. Never pretend the money already moved.
                    log.error("[{}] paid cancel approved but refund execution deferred caseId={} code={}",
                            orderNo,approved.id(),ex.getCode());
                    return new CancelView("APPROVED",approved.refundNo(),
                            "已取消，退款已受理，商家将尽快处理");
                }
            }
            case "SHIPPED","COMPLETED" -> throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "订单已发货，不能直接取消，请申请售后退货退款");
            default -> throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "当前订单状态不能取消，请联系商家处理");
        }
    }

    // Every non-terminal attempt must be verified with WeChat before local
    // reservations are released; a paid attempt settles instead of closing.
    private void closeRemoteAttemptsOrThrow(OrderPaymentRow order){
        List<String[]> attempts=jdbc.query("""
                SELECT out_trade_no,status FROM payment_transaction
                WHERE merchant_id=? AND order_id=? ORDER BY attempt_no
                """,(rs,n)->new String[]{rs.getString(1),rs.getString(2)},order.merchantId(),order.id());
        for(String[] attempt:attempts){
            String tradeNo=attempt[0],status=attempt[1];
            if(Set.of("CLOSED","FAILED").contains(status))continue;
            if("SUCCESS".equals(status))
                throw new ResponseStatusException(HttpStatus.CONFLICT,"订单已支付，请刷新后重试");
            if(!wechat.isEnabled()){
                log.warn("[{}] unpaid cancel blocked: unverified attempt {} and WeChat pay disabled",
                        tradeNo,status);
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "支付状态待核实，暂不能取消，请稍后再试");
            }
            Transaction remote;
            try{ remote=wechat.query(tradeNo); }
            catch(ServiceException ex){
                if(isOrderNotExist(ex)){ markAttemptClosed(tradeNo); continue; }
                log.warn("取消订单前微信查单失败，支付单号={}，错误码={}",tradeNo,ex.getErrorCode());
                throw new ResponseStatusException(HttpStatus.CONFLICT,"支付状态待核实，暂不能取消，请稍后再试");
            }catch(RuntimeException ex){
                log.warn("取消订单前微信查单异常，支付单号={}",tradeNo);
                throw new ResponseStatusException(HttpStatus.CONFLICT,"支付状态待核实，暂不能取消，请稍后再试");
            }
            if(!matchesRemote(tradeNo,remote))
                throw new ResponseStatusException(HttpStatus.CONFLICT,"支付状态待核实，暂不能取消，请稍后再试");
            if(isSuccess(remote)){
                settleSuccessfulTransaction(remote);
                throw new ResponseStatusException(HttpStatus.CONFLICT,"订单已支付，请刷新后重试");
            }
            switch(remote.getTradeState()){
                case NOTPAY -> {
                    try{ wechat.close(tradeNo); markAttemptClosed(tradeNo); }
                    catch(ServiceException ex){
                        if(isOrderPaid(ex)){
                            Transaction latest=wechat.query(tradeNo);
                            if(matchesRemote(tradeNo,latest)&&isSuccess(latest))
                                settleSuccessfulTransaction(latest);
                            throw new ResponseStatusException(HttpStatus.CONFLICT,"订单已支付，请刷新后重试");
                        }
                        log.warn("取消订单微信关单失败，支付单号={}，错误码={}",tradeNo,ex.getErrorCode());
                        throw new ResponseStatusException(HttpStatus.CONFLICT,"微信关单失败，暂不能取消，请稍后再试");
                    }
                }
                case CLOSED,REVOKED,PAYERROR -> markAttemptClosed(tradeNo);
                default -> throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "支付处理中，暂不能取消，请稍后再试");
            }
        }
    }

    /**
     * Starts or resumes one payment attempt for an existing unpaid order.
     * The order and payment attempt are committed before the remote API call;
     * an ambiguous network result is recorded as UNKNOWN and reconciled by
     * querying WeChat before another attempt can be created.
     */
    public PaymentLaunchView startWechatPayment(ConsumerPrincipal principal, String orderNo) {
        requireWechatEnabled();
        if (!wechat.newPaymentsEnabled()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "新支付已暂停，请稍后再试");
        PreparedPayment prepared = inTransaction(() -> preparePayment(principal, orderNo));

        if (prepared.params() != null) {
            return verifyReusablePrepay(principal,orderNo,prepared);
        }
        if (prepared.attempt() == null) {
            return launch(prepared, null, false);
        }

        if (prepared.reconcile()) {
            ReconcileResult result = reconcile(prepared.attempt());
            if (result == ReconcileResult.PAID) {
                return launch(loadPreparedStatus(principal, orderNo), null, false);
            }
            if (result == ReconcileResult.WAIT) {
                return launch(loadPreparedStatus(principal, orderNo), null, false);
            }
            prepared = inTransaction(() -> preparePayment(principal, orderNo));
            if (prepared.params() != null || prepared.attempt() == null) {
                return prepared.params()==null?launch(prepared,null,false):verifyReusablePrepay(principal,orderNo,prepared);
            }
            if (!prepared.newAttempt()) {
                return launch(prepared, null, false);
            }
        }

        if (!prepared.newAttempt()) {
            return launch(prepared, null, false);
        }
        return createPrepay(prepared);
    }

    /**
     * Querying status is also a reconciliation opportunity. The browser-side
     * wx.requestPayment callback is never treated as proof of payment.
     */
    public PaymentStatusView getPaymentStatus(ConsumerPrincipal principal, String orderNo) {
        PreparedPayment prepared = inTransaction(() -> prepareStatusLookup(principal, orderNo));
        PaymentAttempt attempt=prepared.attempt();
        String notPayTrade=null;
        if(wechat.isEnabled()&&attempt!=null&&("PREPAY".equals(attempt.status())||"UNKNOWN".equals(attempt.status())||("CREATING".equals(attempt.status())&&attempt.createdAt().isBefore(databaseNow().minusSeconds(30))))){
            try{
                Transaction remote=wechat.query(attempt.outTradeNo());
                if(matchesRemote(attempt.outTradeNo(),remote)){
                    if(isSuccess(remote))settleSuccessfulTransaction(remote);
                    else if(remote.getTradeState()==Transaction.TradeStateEnum.NOTPAY)notPayTrade=attempt.outTradeNo();
                    else if(terminalRemote(remote))markAttemptClosed(attempt.outTradeNo());
                }
            }catch(RuntimeException e){log.warn("微信支付查单暂不可用，订单号={}",orderNo);}
        }
        final String verified=notPayTrade;
        return inTransaction(()->readPaymentStatus(principal,orderNo,verified));
    }

    private boolean matchesRemote(String no,Transaction remote){
        return remote!=null&&remote.getTradeState()!=null&&no.equals(remote.getOutTradeNo())
            &&wechat.merchantId().equals(remote.getMchid())&&wechat.appId().equals(remote.getAppid());
    }
    private boolean terminalRemote(Transaction remote){
        return remote.getTradeState()==Transaction.TradeStateEnum.CLOSED
            ||remote.getTradeState()==Transaction.TradeStateEnum.PAYERROR||remote.getTradeState()==Transaction.TradeStateEnum.REVOKED;
    }
    private PaymentLaunchView verifyReusablePrepay(ConsumerPrincipal p,String no,PreparedPayment prepared){
        try{
            Transaction remote=wechat.query(prepared.attempt().outTradeNo());
            if(matchesRemote(prepared.attempt().outTradeNo(),remote)){
                if(isSuccess(remote))settleSuccessfulTransaction(remote);
                else if(terminalRemote(remote))markAttemptClosed(prepared.attempt().outTradeNo());
                else if(remote.getTradeState()==Transaction.TradeStateEnum.NOTPAY){
                    return inTransaction(()->{
                        OrderPaymentRow order=findOrderForUpdate(p,no);
                        if(order==null)throw new ResponseStatusException(HttpStatus.NOT_FOUND,"订单不存在");
                        PaymentAttempt latest=findLatestAttempt(order.merchantId(),order.id(),true);
                        if("PENDING_PAYMENT".equals(order.orderStatus())&&"UNPAID".equals(order.paymentStatus())
                            &&order.paymentDeadlineAt().isAfter(databaseNow())&&latest!=null&&"PREPAY".equals(latest.status())
                            &&latest.outTradeNo().equals(prepared.attempt().outTradeNo())&&latest.payloadJson()!=null
                            &&!hasOtherUnresolved(order,latest.id())&&wechat.newPaymentsEnabled())
                            return launch(new PreparedPayment(no,order.orderStatus(),order.paymentStatus(),"请继续完成微信支付",latest,null,false,false),readPaymentParams(latest.payloadJson()),true);
                        return launch(new PreparedPayment(no,order.orderStatus(),order.paymentStatus(),"支付状态已变化，请刷新",latest,null,false,false),null,false);
                    });
                }
            }
        }catch(RuntimeException e){log.warn("复用支付单前查单失败，订单号={}",no);}
        return launch(loadPreparedStatus(p,no),null,false);
    }

    /**
     * Called only after the SDK has verified the notification signature and
     * decrypted the original WeChat Pay callback body.
     */
    public void handleVerifiedNotification(Transaction transaction) {
        settleSuccessfulTransaction(transaction);
    }

    /** Merchant-scoped exception check: query only, except verified SUCCESS settlement. */
    public String verifyExceptionPayment(long merchantId, String outTradeNo) {
        requireWechatEnabled();
        String local = jdbc.query("""
                SELECT status FROM payment_transaction WHERE merchant_id=? AND out_trade_no=? AND payment_channel='WECHAT'
                """, rs -> rs.next() ? rs.getString(1) : null, merchantId, outTradeNo);
        if (local == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "本地支付单不存在");
        Transaction remote = wechat.query(outTradeNo);
        if (remote == null || remote.getTradeState() == null
                || !outTradeNo.equals(remote.getOutTradeNo())
                || !wechat.merchantId().equals(remote.getMchid()) || !wechat.appId().equals(remote.getAppid()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "微信查单身份或状态不一致");
        if (isSuccess(remote)) {
            settleSuccessfulTransaction(remote);
        }
        String orderState = jdbc.query("""
                SELECT o.order_status FROM sales_order o JOIN payment_transaction p
                ON p.merchant_id=o.merchant_id AND p.order_id=o.id WHERE p.merchant_id=? AND p.out_trade_no=?
                """, rs -> rs.next() ? rs.getString(1) : null, merchantId,outTradeNo);
        return remote.getTradeState().name() + ":" + (orderState == null ? "UNKNOWN" : orderState);
    }

    /**
     * Background reconciliation for recent pending orders. Notifications are
     * the primary signal, but a lost callback must not leave a paid order
     * looking unpaid indefinitely.
     */
    public int reconcilePendingPayments() {
        if (!wechat.isEnabled()) return 0;
        List<PendingCandidate> candidates = inTransaction(() -> jdbc.query("""
                SELECT o.order_no, p.out_trade_no
                FROM sales_order o
                JOIN payment_transaction p ON p.id=(
                    SELECT p2.id FROM payment_transaction p2
                    WHERE p2.merchant_id=o.merchant_id AND p2.order_id=o.id
                    ORDER BY p2.attempt_no DESC LIMIT 1
                )
                WHERE o.order_status='PENDING_PAYMENT'
                  AND o.payment_status='UNPAID'
                  AND o.payment_deadline_at>NOW(3)
                  AND p.status IN ('PREPAY','UNKNOWN')
                  AND p.updated_at<=DATE_SUB(NOW(3), INTERVAL 10 SECOND)
                ORDER BY p.updated_at, p.id
                LIMIT 100
                """, (rs, rowNum) -> new PendingCandidate(
                rs.getString("order_no"), rs.getString("out_trade_no"))));
        int paidCount = 0;
        for (PendingCandidate candidate : candidates) {
            try {
                Transaction remote = wechat.query(candidate.outTradeNo());
                if(!matchesRemote(candidate.outTradeNo(),remote))continue;
                if (isSuccess(remote)) {
                    settleSuccessfulTransaction(remote);
                    paidCount++;
                } else if (remote != null && remote.getTradeState() != null
                        && (remote.getTradeState() == Transaction.TradeStateEnum.CLOSED
                        || remote.getTradeState() == Transaction.TradeStateEnum.PAYERROR
                        || remote.getTradeState() == Transaction.TradeStateEnum.REVOKED)) {
                    markAttemptClosed(candidate.outTradeNo());
                }
            } catch (ServiceException exception) {
                if (isOrderNotExist(exception)) {
                    // Prepay never landed at WeChat; close the attempt so the
                    // customer can start a fresh payment instead of waiting
                    // on a non-existent remote order until expiry.
                    log.info("定时核实微信查单无此支付单，关闭支付尝试，订单号={}，支付单号={}",
                            candidate.orderNo(), candidate.outTradeNo());
                    markAttemptClosed(candidate.outTradeNo());
                } else {
                    log.warn("定时核实微信支付状态失败，订单号={}，错误码={}",
                            candidate.orderNo(), exception.getErrorCode());
                }
            } catch (RuntimeException exception) {
                log.warn("定时核实微信支付状态失败，订单号={}，原因={}", candidate.orderNo(), exception.getMessage());
            } finally {
                touchAttempt(candidate.outTradeNo());
            }
        }
        return paidCount;
    }

    /**
     * Expiry worker: query and close the remote WeChat order before releasing
     * local reservations. This prevents a local timeout from racing a payment
     * that WeChat has already accepted.
     */
    public int closeExpiredOrders() {
        List<ExpiredCandidate> candidates = inTransaction(this::findExpiredCandidates);
        int closed = 0;
        for (ExpiredCandidate candidate : candidates) {
            if (candidate.outTradeNo() == null
                    || "CLOSED".equals(candidate.paymentState())
                    || "FAILED".equals(candidate.paymentState())) {
                if (closeExpiredOrderInTransaction(candidate)) closed++;
                continue;
            }
            if (!wechat.isEnabled()) {
                // Never release stock locally while an unverified remote payment may exist.
                continue;
            }
            try {
                Transaction remote = wechat.query(candidate.outTradeNo());
                if(!matchesRemote(candidate.outTradeNo(),remote))continue;
                if (isSuccess(remote)) {
                    settleSuccessfulTransaction(remote);
                    continue;
                }
                if (remote == null || remote.getTradeState() == null) continue;
                switch (remote.getTradeState()) {
                    case NOTPAY -> {
                        try {
                            wechat.close(candidate.outTradeNo());
                            markAttemptClosed(candidate.outTradeNo());
                            if (closeExpiredOrderInTransaction(candidate)) closed++;
                        } catch (ServiceException exception) {
                            if (isOrderPaid(exception)) {
                                reconcileAfterCloseRace(candidate);
                            } else {
                                log.warn("微信关单失败，暂不释放库存，订单号={}，错误码={}",
                                        candidate.orderNo(), exception.getErrorCode());
                            }
                        }
                    }
                    case CLOSED, REVOKED, PAYERROR -> {
                        markAttemptClosed(candidate.outTradeNo());
                        if (closeExpiredOrderInTransaction(candidate)) closed++;
                    }
                    case USERPAYING, ACCEPT -> log.info(
                            "微信订单仍在支付处理中，暂不关闭本地订单，订单号={}", candidate.orderNo());
                    default -> log.warn("微信订单状态暂不支持自动关单，订单号={}，状态={}",
                            candidate.orderNo(), remote.getTradeState());
                }
            } catch (ServiceException exception) {
                if (isOrderNotExist(exception)) {
                    // No remote order exists, so nothing can be paid against
                    // this attempt; close it and let the local expiry close
                    // release the reservation instead of hanging forever.
                    log.info("微信查单无此支付单，关闭支付尝试并释放预占，订单号={}，支付单号={}",
                            candidate.orderNo(), candidate.outTradeNo());
                    markAttemptClosed(candidate.outTradeNo());
                    if (closeExpiredOrderInTransaction(candidate)) closed++;
                } else {
                    log.warn("微信支付查单失败，暂不释放库存，订单号={}，错误码={}",
                            candidate.orderNo(), exception.getErrorCode());
                }
            } catch (RuntimeException exception) {
                log.warn("微信支付查单异常，暂不释放库存，订单号={}，原因={}", candidate.orderNo(), exception.getMessage());
            } finally {
                touchAttempt(candidate.outTradeNo());
            }
        }
        return closed;
    }

    /**
     * Remote query/close above stays outside any transaction; only the local
     * close (order row lock + reservation release) runs in a business
     * transaction, as in cancelOrder. SalesOrderLock requires an active
     * transaction, so this must not rely on the @Transactional proxy of
     * ConsumerOrderService.closeExpiredOrder alone.
     */
    private boolean closeExpiredOrderInTransaction(ExpiredCandidate candidate) {
        return Boolean.TRUE.equals(
                inTransaction(() -> orders.closeExpiredOrder(candidate.orderId())));
    }

    private PaymentLaunchView createPrepay(PreparedPayment prepared) {
        PaymentAttempt attempt = prepared.attempt();
        try {
            PaymentInvocation invocation = wechat.createPrepay(
                    attempt.outTradeNo(),
                    toFen(attempt.amount()),
                    attempt.openid(),
                    "发货小程序订单 " + attempt.orderNo(),
                    toWechatTimeExpire(attempt.paymentDeadlineAt())
            );
            String prepayId = extractPrepayId(invocation.packageValue());
            String payload = objectMapper.writeValueAsString(invocation);
            boolean stored=inTransaction(() -> {
                OrderPaymentRow current=findOrderByIdForUpdate(attempt.merchantId(),attempt.orderId());
                if(current==null||!"PENDING_PAYMENT".equals(current.orderStatus())||!"UNPAID".equals(current.paymentStatus())||!current.paymentDeadlineAt().isAfter(databaseNow()))return false;
                return jdbc.update("""
                        UPDATE payment_transaction
                        SET status='PREPAY', prepay_id=?, request_payment_payload=?,
                            failure_code=NULL, failure_message=NULL, updated_at=NOW(3)
                        WHERE id=? AND merchant_id=? AND status IN ('CREATING','UNKNOWN')
                        """, prepayId, payload, attempt.id(), attempt.merchantId())==1;
            });
            if(!stored)return launch(loadPreparedStatusByAttempt(attempt),null,false);
            PaymentParams params = new PaymentParams(
                    invocation.appId(), invocation.timeStamp(), invocation.nonceStr(),
                    invocation.packageValue(), invocation.signType(), invocation.paySign());
            return launch(prepared, params, true);
        } catch (RuntimeException | JsonProcessingException exception) {
            log.error("微信统一下单结果不确定，订单号={}，支付单号={}",
                    attempt.orderNo(), attempt.outTradeNo(), exception);
            markAttemptUnknown(attempt.outTradeNo(), exception.getClass().getSimpleName());
            return launch(loadPreparedStatusByAttempt(attempt), null, false);
        }
    }

    private PreparedPayment preparePayment(ConsumerPrincipal principal, String orderNo) {
        requireActiveCustomer(principal);
        OrderPaymentRow order = findOrderForUpdate(principal, orderNo);
        if (order == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "订单不存在");
        }
        if (!"PENDING_PAYMENT".equals(order.orderStatus())
                || !"UNPAID".equals(order.paymentStatus())) {
            return new PreparedPayment(orderNo, order.orderStatus(), order.paymentStatus(),
                    "当前订单状态不需要付款", null, null, false, false);
        }
        if (!order.paymentDeadlineAt().isAfter(databaseNow())) {
            return new PreparedPayment(orderNo, order.orderStatus(), order.paymentStatus(),
                    "订单已超过付款期限，请刷新订单状态", null, null, false, false);
        }
        if (order.payableAmount() == null || order.payableAmount().signum() <= 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "订单金额必须大于0元才能发起微信支付");
        }

        String openid = jdbc.query("""
                SELECT wx_openid FROM customer
                WHERE merchant_id=? AND id=? AND status=1
                """, rs -> rs.next() ? rs.getString(1) : null,
                principal.merchantId(), principal.customerId());
        if (openid == null || openid.isBlank()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "当前微信客户身份未绑定 OpenID，请重新微信登录");
        }

        PaymentAttempt latest = findLatestAttempt(order.merchantId(), order.id(), true);
        if(hasOtherUnresolved(order,latest==null?0:latest.id()))
            return new PreparedPayment(orderNo,order.orderStatus(),order.paymentStatus(),"存在其他未核实支付单，请联系商家",latest,null,false,false);
        if (latest != null) {
            if ("SUCCESS".equals(latest.status())) {
                return new PreparedPayment(orderNo, "PAID", "PAID",
                        "订单已支付", latest, null, false, false);
            }
            if ("PREPAY".equals(latest.status()) && latest.payloadJson() != null) {
                return new PreparedPayment(orderNo, order.orderStatus(), order.paymentStatus(),
                        "请继续完成微信支付", latest, readPaymentParams(latest.payloadJson()), false, false);
            }
            if ("UNKNOWN".equals(latest.status())||"PREPAY".equals(latest.status())
                    || ("CREATING".equals(latest.status())
                    && latest.createdAt().isBefore(databaseNow().minusSeconds(30)))) {
                jdbc.update("""
                        UPDATE payment_transaction SET status='UNKNOWN', updated_at=NOW(3)
                        WHERE id=? AND status='CREATING'
                        """, latest.id());
                PaymentAttempt unknown = withStatus(latest, "UNKNOWN");
                return new PreparedPayment(orderNo, order.orderStatus(), order.paymentStatus(),
                        "正在核实微信支付状态", unknown, null, false, true);
            }
            if ("CREATING".equals(latest.status())) {
                return new PreparedPayment(orderNo, order.orderStatus(), order.paymentStatus(),
                        "支付请求正在处理中，请稍后刷新", latest, null, false, false);
            }
        }

        int nextAttempt = jdbc.queryForObject("""
                SELECT COALESCE(MAX(attempt_no), 0) + 1
                FROM payment_transaction
                WHERE merchant_id=? AND order_id=?
                """, Integer.class, order.merchantId(), order.id());
        String outTradeNo = UUID.randomUUID().toString().replace("-", "").toUpperCase();
        jdbc.update("""
                INSERT INTO payment_transaction
                    (merchant_id, order_id, customer_id, payment_channel, attempt_no,
                     out_trade_no, amount, currency, status)
                VALUES (?, ?, ?, 'WECHAT', ?, ?, ?, 'CNY', 'CREATING')
                """, order.merchantId(), order.id(), principal.customerId(),
                nextAttempt, outTradeNo, order.payableAmount());
        Long paymentId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        PaymentAttempt attempt = new PaymentAttempt(
                paymentId, order.merchantId(), order.id(), principal.customerId(),
                orderNo, outTradeNo, order.payableAmount(), openid,
                order.paymentDeadlineAt(), "CREATING", null, databaseNow());
        return new PreparedPayment(orderNo, order.orderStatus(), order.paymentStatus(),
                "正在创建微信支付订单", attempt, null, true, false);
    }

    private PreparedPayment prepareStatusLookup(ConsumerPrincipal principal, String orderNo) {
        requireActiveCustomer(principal);
        OrderPaymentRow order = findOrder(principal, orderNo);
        if (order == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "订单不存在");
        PaymentAttempt attempt = findLatestAttempt(order.merchantId(), order.id(), false);
        return new PreparedPayment(orderNo, order.orderStatus(), order.paymentStatus(),
                null, attempt, null, false, false);
    }

    private PreparedPayment loadPreparedStatus(ConsumerPrincipal principal, String orderNo) {
        return inTransaction(() -> prepareStatusLookup(principal, orderNo));
    }

    private PreparedPayment loadPreparedStatusByAttempt(PaymentAttempt attempt) {
        return inTransaction(() -> {
            OrderPaymentRow order = findOrderById(attempt.merchantId(), attempt.orderId());
            return new PreparedPayment(attempt.orderNo(), order.orderStatus(), order.paymentStatus(),
                    "支付结果正在核实，请稍后刷新订单", attempt, null, false, false);
        });
    }

    private boolean hasOtherUnresolved(OrderPaymentRow order,long currentId){
        return jdbc.queryForObject("SELECT COUNT(*) FROM payment_transaction WHERE merchant_id=? AND order_id=? AND id<>? AND status NOT IN ('CLOSED','FAILED')",Long.class,order.merchantId(),order.id(),currentId)>0;
    }

    private PaymentStatusView readPaymentStatus(ConsumerPrincipal principal, String orderNo,String verifiedNotPay) {
        OrderPaymentRow order = findOrder(principal, orderNo);
        if (order == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "订单不存在");
        PaymentAttempt latest = findLatestAttempt(order.merchantId(), order.id(), false);
        long seconds=Math.max(0,java.time.Duration.between(databaseNow(),order.paymentDeadlineAt()).toSeconds());
        boolean enabled=wechat.isEnabled()&&wechat.newPaymentsEnabled();
        boolean payable="PENDING_PAYMENT".equals(order.orderStatus())&&"UNPAID".equals(order.paymentStatus())&&seconds>0&&order.payableAmount()!=null&&order.payableAmount().signum()>0;
        boolean safe=latest==null||"CLOSED".equals(latest.status())||"FAILED".equals(latest.status())
            ||(("PREPAY".equals(latest.status())||"UNKNOWN".equals(latest.status())||("CREATING".equals(latest.status())&&latest.createdAt().isBefore(databaseNow().minusSeconds(30))))&&latest.outTradeNo().equals(verifiedNotPay));
        boolean canPay=enabled&&payable&&safe&&!hasOtherUnresolved(order,latest==null?0:latest.id());
        return new PaymentStatusView(
                orderNo, order.orderStatus(), order.paymentStatus(),
                latest == null ? null : latest.status(),
                order.payableAmount(), order.paidAmount(),
                order.paymentDeadlineAt(), order.paidAt(), order.paymentReviewReason(),seconds,enabled,canPay);
    }

    private ReconcileResult reconcile(PaymentAttempt attempt) {
        try {
            Transaction remote = wechat.query(attempt.outTradeNo());
            if (!matchesRemote(attempt.outTradeNo(),remote)) return ReconcileResult.WAIT;
            if (isSuccess(remote)) {
                settleSuccessfulTransaction(remote);
                return ReconcileResult.PAID;
            }
            switch (remote.getTradeState()) {
                case NOTPAY -> {
                    try {
                        wechat.close(attempt.outTradeNo());
                        markAttemptClosed(attempt.outTradeNo());
                        return ReconcileResult.RETRY;
                    } catch (ServiceException exception) {
                        if (isOrderPaid(exception)) {
                            Transaction latest = wechat.query(attempt.outTradeNo());
                            if (matchesRemote(attempt.outTradeNo(),latest)&&isSuccess(latest)) {
                                settleSuccessfulTransaction(latest);
                                return ReconcileResult.PAID;
                            }
                        }
                        return ReconcileResult.WAIT;
                    }
                }
                case CLOSED, REVOKED, PAYERROR -> {
                    markAttemptClosed(attempt.outTradeNo());
                    return ReconcileResult.RETRY;
                }
                case USERPAYING, ACCEPT -> {
                    return ReconcileResult.WAIT;
                }
                default -> {
                    return ReconcileResult.WAIT;
                }
            }
        } catch (ServiceException exception) {
            if (isOrderNotExist(exception)) {
                // WeChat has no such order: the prepay never landed, so this
                // attempt can never be paid. Close it (same as the cancel
                // path) so preparePayment may create a fresh attempt instead
                // of waiting forever on an attempt that does not exist.
                log.info("微信查单无此支付单，关闭本地支付尝试以便重新发起，支付单号={}",
                        attempt.outTradeNo());
                markAttemptClosed(attempt.outTradeNo());
                return ReconcileResult.RETRY;
            }
            log.warn("微信支付状态核实失败，支付单号={}，错误码={}",
                    attempt.outTradeNo(), exception.getErrorCode());
            return ReconcileResult.WAIT;
        } catch (RuntimeException exception) {
            log.warn("微信支付状态核实异常，支付单号={}，原因={}", attempt.outTradeNo(), exception.getMessage());
            return ReconcileResult.WAIT;
        }
    }

    private void reconcileAfterCloseRace(ExpiredCandidate candidate) {
        try {
            Transaction latest = wechat.query(candidate.outTradeNo());
            if (matchesRemote(candidate.outTradeNo(),latest)&&isSuccess(latest)) settleSuccessfulTransaction(latest);
        } catch (RuntimeException exception) {
            log.warn("微信关单并发后查单失败，订单号={}", candidate.orderNo());
        }
    }

    private void settleSuccessfulTransaction(Transaction transaction) {
        if (!isSuccess(transaction)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "微信支付交易状态不是 SUCCESS");
        }
        inTransaction(() -> {
            // Lock order before payment attempt. Checkout creation uses the same
            // order -> payment lock order, avoiding a callback/checkout deadlock.
            PaymentRow paymentReference = jdbc.query("""
                    SELECT id, merchant_id, order_id, customer_id, out_trade_no,
                           amount, status, transaction_id
                    FROM payment_transaction
                    WHERE out_trade_no=?
                    """, rs -> rs.next() ? new PaymentRow(
                    rs.getLong("id"), rs.getLong("merchant_id"), rs.getLong("order_id"),
                    rs.getLong("customer_id"), rs.getString("out_trade_no"),
                    rs.getBigDecimal("amount"), rs.getString("status"),
                    rs.getString("transaction_id")) : null,
                    transaction.getOutTradeNo());
            if (paymentReference == null) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "微信支付单号不存在");
            }

            OrderPaymentRow order = findOrderByIdForUpdate(
                    paymentReference.merchantId(), paymentReference.orderId());
            if (order == null) throw new IllegalStateException("支付单关联订单不存在");

            PaymentRow payment = jdbc.query("""
                    SELECT id, merchant_id, order_id, customer_id, out_trade_no,
                           amount, status, transaction_id
                    FROM payment_transaction
                    WHERE id=? FOR UPDATE
                    """, rs -> rs.next() ? new PaymentRow(
                    rs.getLong("id"), rs.getLong("merchant_id"), rs.getLong("order_id"),
                    rs.getLong("customer_id"), rs.getString("out_trade_no"),
                    rs.getBigDecimal("amount"), rs.getString("status"),
                    rs.getString("transaction_id")) : null,
                    paymentReference.id());
            if (payment == null) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "微信支付单号不存在");
            }
            validateRemoteTransaction(transaction, payment);

            if ("SUCCESS".equals(payment.status())) {
                if (!transaction.getTransactionId().equals(payment.transactionId())) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "已成功支付单的微信交易号不一致");
                }
                if ("PAID".equals(order.orderStatus()) && "PAID".equals(order.paymentStatus())) {
                    // P0 F12: a same-transaction replay must not generate
                    // tasks for an order whose collected total no longer
                    // reconciles (e.g. a duplicate success was recorded
                    // after deduction, or state left by the old repair
                    // bug). Re-block it for manual handling; already
                    // deducted stock is neither re-deducted nor rolled
                    // back and no refund is created automatically.
                    CollectionIntegrity integrity = collectionIntegrity(
                            payment.merchantId(), payment.orderId(), order, BigDecimal.ZERO, payment.id());
                    if (integrity.blockReason() != null) {
                        jdbc.update("""
                                UPDATE sales_order
                                SET order_status='PAYMENT_REVIEW', payment_review_reason=?,
                                    updated_at=NOW(3)
                                WHERE merchant_id=? AND id=? AND order_status='PAID'
                                """, truncateReviewReason(integrity.blockReason()),
                                payment.merchantId(), payment.orderId());
                        log.error("已付款订单重放通知发现收款金额异常，转人工核实，订单ID={}，原因={}",
                                payment.orderId(), integrity.blockReason());
                    } else {
                        OrderFulfillmentTaskGenerator.ensureMultiWarehouseTasks(jdbc,payment.merchantId(),payment.orderId());
                    }
                } else if ("PAYMENT_REVIEW".equals(order.orderStatus()) && "PAID".equals(order.paymentStatus())) {
                    // V46: an already-recorded successful payment is re-settled here
                    // (manual exception sync / scheduled review sweep). Try the same
                    // reservation repair as the first settlement; if it fails the
                    // order stays in PAYMENT_REVIEW for refund/manual handling.
                    retryReviewSettlement(payment, order, parseSuccessTime(transaction.getSuccessTime()));
                }
                return null;
            }

            LocalDateTime successTime = parseSuccessTime(transaction.getSuccessTime());
            // P0 F12: reconcile every funding source under the order lock
            // before any deduction, task generation or review clearing.
            // pendingAmount is this transaction, not yet marked SUCCESS.
            CollectionIntegrity integrity = collectionIntegrity(
                    payment.merchantId(), payment.orderId(), order, payment.amount(), payment.id());
            if ("PAID".equals(order.paymentStatus())) {
                // A distinct transaction succeeded after the order was
                // already paid (normal duplicate, or a normal payment on
                // top of a share prepay). Record the real collected total
                // from the successful ledger rows and hold for manual
                // handling; never deduct again, roll stock back, generate
                // tasks or auto-refund here. Split normal successes stay in
                // review for manual handling even when they happen to sum
                // to payable: a normal attempt is always for the full
                // payable, so split successes are anomalous data, matching
                // the AdminOrderService fulfilment guard (exactly one
                // successful normal payment of exactly the payable).
                markPaymentSuccess(payment, transaction, successTime);
                jdbc.update("""
                        UPDATE sales_order
                        SET order_status='PAYMENT_REVIEW',
                            paid_amount=?,
                            payment_review_reason=?,
                            updated_at=NOW(3)
                        WHERE merchant_id=? AND id=?
                        """, integrity.collected(),
                        truncateReviewReason(integrity.blockReason() != null
                                ? integrity.blockReason()
                                : "同一订单出现多笔成功支付，请人工核实，禁止自动扣库发货"),
                        payment.merchantId(), payment.orderId());
                log.error("订单已付款后又出现成功支付，转人工核实，订单ID={}，成功收款合计={}，应付={}",
                        payment.orderId(), integrity.collected(), order.payableAmount());
                return null;
            }

            String reviewReason = integrity.blockReason();
            if (reviewReason == null && (!"PENDING_PAYMENT".equals(order.orderStatus())
                    || successTime.isAfter(order.paymentDeadlineAt())
                    || "CLOSED".equals(payment.status())
                    || "FAILED".equals(payment.status()))) {
                reviewReason = "微信支付成功时间或本地订单状态与付款期限不一致，请人工核实";
            }

            List<ReservationAggregate> reservations = findReservations(
                    payment.merchantId(), payment.orderId());
            if (reviewReason == null && (reservations.isEmpty()
                    || !OrderReservationIntegrity.matches(jdbc,payment.merchantId(),payment.orderId(),"RESERVED"))) {
                reviewReason = "支付成功但库存预占与订单商品数量或仓库不一致，请人工核实";
            }
            if (reviewReason == null && !inventoryCanBeDeducted(payment.merchantId(), reservations)) {
                reviewReason = "支付成功但预占库存状态异常，请人工核实库存并处理";
            }

            // V46: a paid order whose reservation is anomalous is repaired
            // automatically instead of parking in PAYMENT_REVIEW. A reservation
            // that is already DEDUCTED (duplicate payment) is never repaired here.
            // P0 F12: an amount anomaly is never repaired away either; the
            // reservation is left exactly as found for manual handling.
            // (F03 late-payment repair is unaffected: a single late success
            // reconciles to payable, so integrity passes and repair runs.)
            if (reviewReason != null && integrity.blockReason() == null
                    && !OrderReservationIntegrity.matches(jdbc,payment.merchantId(),payment.orderId(),"DEDUCTED")) {
                String repairFailure = tryRepairReservation(payment.merchantId(), payment.orderId());
                if (repairFailure == null) {
                    reviewReason = null;
                    reservations = findReservations(payment.merchantId(), payment.orderId());
                } else {
                    reviewReason = truncateReviewReason(reviewReason + "；自动修复失败：" + repairFailure);
                }
            }

            if (reviewReason == null) {
                deductReservedInventory(payment.merchantId(), payment.orderId(), reservations);
                jdbc.update("""
                        UPDATE sales_order
                        SET order_status='PAID', payment_status='PAID',
                            paid_amount=?, paid_at=?, payment_review_reason=NULL,
                            updated_at=NOW(3)
                        WHERE merchant_id=? AND id=?
                        """, integrity.collected(), Timestamp.valueOf(successTime),
                        payment.merchantId(), payment.orderId());
                OrderFulfillmentTaskGenerator.ensureMultiWarehouseTasks(jdbc,payment.merchantId(),payment.orderId());
            } else {
                jdbc.update("""
                        UPDATE sales_order
                        SET order_status='PAYMENT_REVIEW', payment_status='PAID',
                            paid_amount=?, paid_at=?, payment_review_reason=?,
                            updated_at=NOW(3)
                        WHERE merchant_id=? AND id=?
                        """, integrity.collected(), Timestamp.valueOf(successTime),
                        truncateReviewReason(reviewReason),
                        payment.merchantId(), payment.orderId());
                log.error("微信支付成功但订单进入人工核实状态，订单ID={}，原因={}",
                        payment.orderId(), reviewReason);
            }

            markPaymentSuccess(payment, transaction, successTime);
            return null;
        });
    }

    private void validateRemoteTransaction(Transaction transaction, PaymentRow payment) {
        if (!wechat.merchantId().equals(transaction.getMchid())
                || !wechat.appId().equals(transaction.getAppid())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "微信支付商户号或小程序 AppID 不匹配");
        }
        if (transaction.getTradeType() != Transaction.TradeTypeEnum.JSAPI) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "微信支付交易类型不是小程序 JSAPI");
        }
        if (transaction.getAmount() == null
                || transaction.getAmount().getTotal() == null
                || !"CNY".equals(transaction.getAmount().getCurrency())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "微信支付金额或币种信息无效");
        }
        if (toFen(payment.amount()) != transaction.getAmount().getTotal()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "微信支付实付金额与订单金额不一致");
        }
        if (transaction.getTransactionId() == null || transaction.getTransactionId().isBlank()
                || transaction.getSuccessTime() == null || transaction.getSuccessTime().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "微信支付成功通知缺少交易号或成功时间");
        }
        if (transaction.getPayer() == null || transaction.getPayer().getOpenid() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "微信支付通知缺少付款人 OpenID");
        }
        String expectedOpenid = jdbc.query("""
                SELECT wx_openid FROM customer WHERE merchant_id=? AND id=?
                """, rs -> rs.next() ? rs.getString(1) : null,
                payment.merchantId(), payment.customerId());
        if (expectedOpenid == null || !expectedOpenid.equals(transaction.getPayer().getOpenid())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "微信支付付款人身份与订单客户不匹配");
        }
    }

    private void markPaymentSuccess(PaymentRow payment, Transaction transaction, LocalDateTime successTime) {
        jdbc.update("""
                UPDATE payment_transaction
                SET status='SUCCESS', transaction_id=?, success_time=?,
                    failure_code=NULL, failure_message=NULL, updated_at=NOW(3)
                WHERE id=? AND merchant_id=?
                """, transaction.getTransactionId(), Timestamp.valueOf(successTime),
                payment.id(), payment.merchantId());
    }

    private record CollectionIntegrity(BigDecimal collected, String blockReason) {}

    /**
     * P0 F12: amount integrity of everything collected for one sales order,
     * evaluated with the order row locked (every settlement writer takes
     * that lock first, so the successful-ledger read cannot race another
     * settlement; refund writers never create SUCCESS payments).
     *
     * Funding sources: normal-chain SUCCESS rows in payment_transaction,
     * plus the recognised share prepay of a linked share order. A share
     * order's paid_amount is the INITIAL + PRICE_DIFF total the review
     * recognised; any excess over the reviewed total is refunded as
     * PRICE_DIFF and never parked on the sales order, so recognition is
     * capped at payable. Duplicate share receipts are refunded on the
     * share side (DUPLICATE) without raising paid_amount, so they do not
     * inflate recognition either. A legacy share order converted unpaid
     * has paid_amount NULL and is funded by the normal chain alone.
     *
     * Clean means: collected (successful normal rows + pendingAmount, the
     * transaction being settled now and not yet marked SUCCESS, +
     * recognised share prepay) equals payable exactly, every SUCCESS row
     * carries a distinct WeChat transaction id, the share paid_amount is
     * backed by share SUCCESS rows, and sales_order.paid_amount already
     * equals collected or collected-minus-pending (not yet recorded).
     *
     * The funding shape must also be one the fulfilment guard accepts
     * (AdminOrderService: a normal order is shippable only with exactly
     * one successful normal payment of exactly the payable, and a share
     * order only when its INITIAL + PRICE_DIFF prepayments cover the
     * payable with no normal-chain payment). A normal payment attempt is
     * always created for the full payable, so split normal successes --
     * even ones summing exactly to payable, e.g. a constructed 60 + 40 --
     * a single partial normal success, a normal success mixed with a
     * recognised share prepay, or another still-unresolved normal attempt
     * (CREATING/PREPAY/UNKNOWN, which may yet succeed as a duplicate) are
     * anomalous: the order stays in PAYMENT_REVIEW for manual handling
     * and is never auto-deducted, task-generated or exported. The legal
     * share split (INITIAL + PRICE_DIFF on the share chain, no normal
     * success) remains clean.
     */
    private CollectionIntegrity collectionIntegrity(
            long merchantId, long orderId, OrderPaymentRow order, BigDecimal pendingAmount,
            long pendingPaymentId) {
        List<Object[]> successes = jdbc.query("""
                SELECT amount, transaction_id FROM payment_transaction
                WHERE merchant_id=? AND order_id=? AND status='SUCCESS' ORDER BY id
                """, (rs, n) -> new Object[]{rs.getBigDecimal(1), rs.getString(2)},
                merchantId, orderId);
        BigDecimal normalCollected = BigDecimal.ZERO;
        Set<String> transactionIds = new HashSet<>();
        boolean badTransactionId = false;
        for (Object[] row : successes) {
            normalCollected = normalCollected.add((BigDecimal) row[0]);
            String transactionId = (String) row[1];
            if (transactionId == null || transactionId.isBlank()
                    || !transactionIds.add(transactionId)) badTransactionId = true;
        }
        BigDecimal shareRecognised = BigDecimal.ZERO;
        boolean shareLedgerBad = false;
        List<BigDecimal> sharePaid = jdbc.query("""
                SELECT paid_amount FROM share_order
                WHERE merchant_id=? AND sales_order_id=?
                """, (rs, n) -> rs.getBigDecimal(1), merchantId, orderId);
        if (!sharePaid.isEmpty() && sharePaid.get(0) != null) {
            BigDecimal shareSuccess = jdbc.queryForObject("""
                    SELECT COALESCE(SUM(sp.amount),0) FROM share_payment_transaction sp
                    JOIN share_order so ON so.merchant_id=sp.merchant_id AND so.id=sp.share_order_id
                    WHERE so.merchant_id=? AND so.sales_order_id=? AND sp.status='SUCCESS'
                    """, BigDecimal.class, merchantId, orderId);
            if (shareSuccess == null || sharePaid.get(0).compareTo(shareSuccess) > 0)
                shareLedgerBad = true;
            shareRecognised = sharePaid.get(0).min(order.payableAmount());
        }
        BigDecimal collected = normalCollected.add(pendingAmount).add(shareRecognised);
        // Funding-shape check (see javadoc): exactly one effective normal
        // success of exactly the payable with no share recognition, or no
        // normal success at all with the share prepay covering payable.
        int effectiveNormalSuccesses = successes.size() + (pendingAmount.signum() > 0 ? 1 : 0);
        boolean normalShapeClean = effectiveNormalSuccesses == 0
                ? shareRecognised.compareTo(order.payableAmount()) == 0
                : effectiveNormalSuccesses == 1
                        && normalCollected.add(pendingAmount).compareTo(order.payableAmount()) == 0
                        && shareRecognised.signum() == 0;
        Long otherUnresolved = jdbc.queryForObject("""
                SELECT COUNT(*) FROM payment_transaction
                WHERE merchant_id=? AND order_id=? AND id<>?
                  AND status IN ('CREATING','PREPAY','UNKNOWN')
                """, Long.class, merchantId, orderId, pendingPaymentId);
        String block = null;
        if (badTransactionId) {
            block = "成功支付流水缺少微信交易号或交易号重复，成功收款合计" + collected.toPlainString()
                    + "元，应付" + order.payableAmount().toPlainString()
                    + "元，请人工核实，禁止自动扣库发货";
        } else if (shareLedgerBad) {
            block = "分享单已付金额与分享成功支付流水不一致，成功收款合计" + collected.toPlainString()
                    + "元，应付" + order.payableAmount().toPlainString()
                    + "元，请人工核实，禁止自动扣库发货";
        } else if (collected.compareTo(order.payableAmount()) > 0) {
            block = "同一订单出现多笔成功支付，成功收款合计" + collected.toPlainString()
                    + "元超过应付" + order.payableAmount().toPlainString()
                    + "元，请核实并处理重复收款，禁止自动扣库发货";
        } else if (collected.compareTo(order.payableAmount()) < 0) {
            block = "成功收款合计" + collected.toPlainString()
                    + "元低于应付" + order.payableAmount().toPlainString()
                    + "元，收款金额异常，请人工核实，禁止自动扣库发货";
        } else if (!normalShapeClean) {
            block = "普通支付分笔或与分享预付混合收款，成功收款合计" + collected.toPlainString()
                    + "元，应付" + order.payableAmount().toPlainString()
                    + "元，普通单须单笔足额支付，请人工核实，禁止自动扣库发货";
        } else if (otherUnresolved != null && otherUnresolved > 0) {
            block = "同一订单存在其他未核实支付单，成功收款合计" + collected.toPlainString()
                    + "元，应付" + order.payableAmount().toPlainString()
                    + "元，请人工核实，禁止自动扣库发货";
        } else if (order.paidAmount().compareTo(collected) != 0
                && order.paidAmount().compareTo(collected.subtract(pendingAmount)) != 0) {
            block = "订单实付金额" + order.paidAmount().toPlainString()
                    + "元与成功支付流水合计" + collected.toPlainString()
                    + "元不一致，请人工核实，禁止自动扣库发货";
        }
        return new CollectionIntegrity(collected, block);
    }

    /**
     * V46: re-settles a PAYMENT_REVIEW order whose payment is already recorded
     * as SUCCESS. Returns true when the order was repaired, deducted and
     * marked PAID. Returns false (order stays in PAYMENT_REVIEW) when the
     * reservation was already deducted, partly deducted, or cannot be repaired.
     * Runs inside the caller's settlement transaction.
     */
    private boolean retryReviewSettlement(PaymentRow payment, OrderPaymentRow order, LocalDateTime successTime) {
        // P1 B2: never re-settle (deduct + mark PAID + generate tasks) while
        // a refund/aftersale obligation is in flight; the order stays in
        // PAYMENT_REVIEW for the refund/manual path.
        String refundBlock = OrderFulfillmentTaskGenerator.refundBlockReason(
                jdbc, payment.merchantId(), payment.orderId());
        if (refundBlock != null) {
            log.warn("支付异常订单自动修复跳过：{}，订单ID={}", refundBlock, payment.orderId());
            return false;
        }
        Long deducted = jdbc.queryForObject("""
                SELECT COUNT(*) FROM sales_order_item_reservation
                WHERE merchant_id=? AND order_id=? AND status='DEDUCTED'
                """, Long.class, payment.merchantId(), payment.orderId());
        // P0 F12: reservation repair must never clear a duplicate-collection
        // or amount-anomaly review. Reconcile the successful ledger under
        // the order lock first; on mismatch keep the real collected amount
        // and reason, and do not deduct, generate tasks or auto-refund.
        // (The #92 refund block in PR #93 sits above this check and is not
        // duplicated here; both blocks compose.)
        CollectionIntegrity integrity = collectionIntegrity(
                payment.merchantId(), payment.orderId(), order, BigDecimal.ZERO, payment.id());
        if (integrity.blockReason() != null) {
            jdbc.update("""
                    UPDATE sales_order SET payment_review_reason=?, updated_at=NOW(3)
                    WHERE merchant_id=? AND id=? AND order_status='PAYMENT_REVIEW'
                    """, truncateReviewReason(integrity.blockReason()),
                    payment.merchantId(), payment.orderId());
            log.warn("支付异常订单自动修复跳过：{}，订单ID={}", integrity.blockReason(), payment.orderId());
            return false;
        }
        if (deducted != null && deducted > 0) return false;
        String repairFailure = tryRepairReservation(payment.merchantId(), payment.orderId());
        if (repairFailure != null) {
            jdbc.update("""
                    UPDATE sales_order SET payment_review_reason=?, updated_at=NOW(3)
                    WHERE merchant_id=? AND id=? AND order_status='PAYMENT_REVIEW'
                    """, truncateReviewReason("自动修复失败：" + repairFailure),
                    payment.merchantId(), payment.orderId());
            log.warn("支付异常订单自动修复失败，订单ID={}，原因={}", payment.orderId(), repairFailure);
            return false;
        }
        List<ReservationAggregate> reservations = findReservations(payment.merchantId(), payment.orderId());
        deductReservedInventory(payment.merchantId(), payment.orderId(), reservations);
        jdbc.update("""
                UPDATE sales_order
                SET order_status='PAID', payment_status='PAID',
                    paid_amount=?, paid_at=?, payment_review_reason=NULL,
                    updated_at=NOW(3)
                WHERE merchant_id=? AND id=?
                """, order.paidAmount(),
                Timestamp.valueOf(order.paidAt() == null ? successTime : order.paidAt()),
                payment.merchantId(), payment.orderId());
        OrderFulfillmentTaskGenerator.ensureMultiWarehouseTasks(jdbc,payment.merchantId(),payment.orderId());
        log.info("支付异常订单自动修复成功并继续发货，订单ID={}", payment.orderId());
        return true;
    }

    /**
     * V46: repairs a paid order's reservation inside the caller's settlement
     * transaction. Returns null when the order now holds a complete RESERVED
     * allocation that can be deducted, otherwise a short failure reason and
     * the stale reservations are left untouched. Before any write it also
     * verifies the stock ledger: for every warehouse/SKU touched,
     * reserved_qty must equal the sum of all RESERVED rows (sales and
     * share orders, V54), so a gap caused
     * by a manual edit or another order fails to manual handling instead of
     * being guessed. Throws (rolling the whole settlement back) only when a
     * write that already passed planning fails, e.g. a concurrent stock change. Lock order follows the existing
     * V40-2A order: order -> payment -> reservation -> warehouse -> stock.
     * The re-plan is constrained to the order's original fulfillment_mode
     * (SINGLE must be fulfilled by one warehouse, MULTI may split); the
     * global multi-warehouse checkout flag is never consulted here.
     */
    private String tryRepairReservation(long merchantId, long orderId) {
        // The order row is already locked by settleSuccessfulTransaction.
        RepairScope scope = SalesOrderLock.byId(jdbc, merchantId, orderId, "warehouse_id,fulfillment_mode",
                r -> r.next() ? new RepairScope(r.getLong(1), r.getString(2)) : null);
        if (scope == null) return "订单不存在";
        List<RepairItem> items = jdbc.query("""
                SELECT id,sku_id,quantity FROM sales_order_item
                WHERE merchant_id=? AND order_id=? ORDER BY id FOR UPDATE
                """, (r, n) -> new RepairItem(r.getLong(1), r.getLong(2), r.getLong(3)), merchantId, orderId);
        if (items.isEmpty()) return "订单商品明细缺失";
        List<RepairReservation> rows = jdbc.query("""
                SELECT order_item_id,sku_id,warehouse_id,quantity,status
                FROM sales_order_item_reservation WHERE merchant_id=? AND order_id=?
                ORDER BY id FOR UPDATE
                """, (r, n) -> new RepairReservation(r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4), r.getString(5)),
                merchantId, orderId);
        if (rows.stream().anyMatch(r -> "DEDUCTED".equals(r.status()))) return "预占已有扣减记录，需人工核实";
        // Fast path: the current allocation is already complete and deductible.
        if (!rows.isEmpty() && OrderReservationIntegrity.matches(jdbc, merchantId, orderId, "RESERVED")
                && inventoryCanBeDeducted(merchantId, findReservations(merchantId, orderId))) return null;

        Map<WarehouseStockLocks.StockKey, Long> staleByStock = new HashMap<>();
        for (RepairReservation row : rows) {
            if (!"RESERVED".equals(row.status())) continue;
            staleByStock.merge(new WarehouseStockLocks.StockKey(row.warehouseId(), row.skuId()),
                    row.quantity(), Long::sum);
        }
        Map<Long, Long> demandBySku = new TreeMap<>();
        for (RepairItem item : items) demandBySku.merge(item.skuId(), item.quantity(), Long::sum);
        List<Long> skuIds = demandBySku.keySet().stream().sorted().toList();
        String placeholders = String.join(",", java.util.Collections.nCopies(skuIds.size(), "?"));
        List<Object> args = new ArrayList<>();
        args.add(merchantId);
        args.addAll(skuIds);
        // Candidate warehouses in the same priority order as checkout:
        // default warehouse first, then sort_order, then id.
        List<WarehouseStockLocks.Warehouse> candidates = jdbc.query("""
                SELECT DISTINCT w.id AS warehouse_id, w.warehouse_name, w.is_default, w.sort_order
                FROM warehouse w JOIN inventory i ON i.merchant_id=w.merchant_id AND i.warehouse_id=w.id
                WHERE w.merchant_id=? AND w.status=1 AND i.sku_id IN (""" + placeholders + """
                )
                ORDER BY w.is_default DESC, w.sort_order ASC, w.id ASC
                """, (r, n) -> new WarehouseStockLocks.Warehouse(r.getLong(1), r.getString(2), 1,
                r.getBoolean(3), r.getInt(4)), args.toArray());
        if (candidates.isEmpty()) return "无可用仓库库存";
        List<Long> warehouseIds = candidates.stream().map(WarehouseStockLocks.Warehouse::id).toList();
        // V45-4 W09: re-check warehouse status after taking the shared
        // locks (a warehouse may have been disabled since discovery), and
        // pre-lock every candidate inventory row in canonical
        // (warehouse, SKU) order before planning. Planning reads below
        // follow priority order; without the pre-lock that order can
        // oppose checkout's id order and deadlock.
        var lockedWarehouses = WarehouseStockLocks.warehousesShared(jdbc, merchantId, warehouseIds);
        if (lockedWarehouses.size() != warehouseIds.size()
                || lockedWarehouses.stream().anyMatch(w -> w.status() != 1))
            return "仓库不存在或已停用";
        Set<WarehouseStockLocks.StockKey> candidateKeys = new HashSet<>();
        for (long warehouseId : warehouseIds)
            for (long skuId : skuIds)
                candidateKeys.add(new WarehouseStockLocks.StockKey(warehouseId, skuId));
        candidateKeys.addAll(staleByStock.keySet());
        WarehouseStockLocks.stockRows(jdbc, merchantId, candidateKeys);
        // Available stock after logically releasing this order's own stale
        // reservations (their quantities are still inside reserved_qty).
        List<WarehouseAllocationPlanner.Stock> stocks = new ArrayList<>();
        for (WarehouseStockLocks.Warehouse warehouse : candidates) {
            for (long skuId : skuIds) {
                Long available = WarehouseStockLocks.stock(jdbc, merchantId, warehouse.id(), skuId,
                        "on_hand_qty,reserved_qty", r -> {
                            if (!r.next()) return null;
                            long stale = staleByStock.getOrDefault(
                                    new WarehouseStockLocks.StockKey(warehouse.id(), skuId), 0L);
                            return Math.max(0L, r.getLong(1) - r.getLong(2) + stale);
                        });
                if (available != null && available > 0)
                    stocks.add(new WarehouseAllocationPlanner.Stock(warehouse.id(), skuId, available));
            }
        }
        WarehouseAllocationPlanner.Plan plan = WarehouseAllocationPlanner.plan(demandBySku, stocks);
        if (!plan.fulfillable()) {
            var shortage = plan.shortages().entrySet().stream().findFirst();
            return shortage.map(e -> "可用库存不足，SKU=" + e.getKey() + "缺" + e.getValue() + "件").orElse("可用库存不足");
        }
        if ("SINGLE".equals(scope.mode()) && !plan.singleWarehouse()) return "单仓订单需整单同一仓库满足，当前须跨仓";

        // Ledger soundness: for every warehouse/SKU the repair will touch,
        // reserved_qty must equal the sum of all RESERVED rows (sales +
        // share, V54). A gap means
        // stock was moved by hand or another order's ledger is broken; the
        // gap cannot be attributed to this order, so guessing could corrupt
        // other orders and the repair must fail to manual handling.
        Set<WarehouseStockLocks.StockKey> touched = new HashSet<>();
        touched.addAll(staleByStock.keySet());
        for (WarehouseAllocationPlanner.Allocation allocation : plan.allocations())
            touched.add(new WarehouseStockLocks.StockKey(allocation.warehouseId(), allocation.skuId()));
        for (WarehouseStockLocks.StockKey key : touched) {
            // V54: share orders hold stock in the same reserved_qty pool,
            // so the ledger sum covers both detail tables.
            Long rowSum = jdbc.queryForObject("""
                    SELECT COALESCE((SELECT SUM(quantity) FROM sales_order_item_reservation
                                     WHERE merchant_id=? AND warehouse_id=? AND sku_id=?
                                       AND status='RESERVED'),0)
                         + COALESCE((SELECT SUM(quantity) FROM share_order_reservation
                                     WHERE merchant_id=? AND warehouse_id=? AND sku_id=?
                                       AND status='RESERVED'),0)
                    """, Long.class, merchantId, key.warehouse(), key.sku(),
                    merchantId, key.warehouse(), key.sku());
            Long reservedQty = WarehouseStockLocks.stock(jdbc, merchantId, key.warehouse(), key.sku(),
                    "reserved_qty", r -> r.next() ? r.getLong(1) : null);
            if (reservedQty == null || rowSum == null || reservedQty.longValue() != rowSum.longValue())
                return "库存预占账与明细不一致，需人工核实";
        }

        // Planning succeeded: release the stale reservations, then reserve the
        // new plan. Every write below is guarded and rolls the settlement back
        // on a concurrent change, so a half-repaired order can never commit.
        List<ReservationAggregate> staleAggregates = staleByStock.entrySet().stream()
                .map(e -> new ReservationAggregate(e.getKey().warehouse(), e.getKey().sku(), e.getValue()))
                .sorted(Comparator.comparingLong(ReservationAggregate::warehouseId)
                        .thenComparingLong(ReservationAggregate::skuId))
                .toList();
        for (ReservationAggregate stale : staleAggregates) {
            int released = jdbc.update("""
                    UPDATE inventory SET reserved_qty=reserved_qty-?, updated_at=NOW(3)
                    WHERE merchant_id=? AND warehouse_id=? AND sku_id=? AND reserved_qty>=?
                    """, stale.quantity(), merchantId, stale.warehouseId(), stale.skuId(), stale.quantity());
            if (released != 1) throw new IllegalStateException("支付核实修复释放预占失败，订单ID=" + orderId + "，SKU=" + stale.skuId());
            insertInventoryTxn(merchantId, stale.warehouseId(), stale.skuId(), "RELEASE",
                    0, -stale.quantity(), orderId, "支付核实预占异常释放重占");
        }
        if (!staleAggregates.isEmpty()) {
            jdbc.update("""
                    UPDATE sales_order_item_reservation SET status='RELEASED', updated_at=NOW(3)
                    WHERE merchant_id=? AND order_id=? AND status='RESERVED'
                    """, merchantId, orderId);
        }
        // Keep the order's reservation rows in a single status: the rest of
        // the codebase (OrderReservationIntegrity, refund restock, task
        // generation) requires every row of an order to share one status.
        // Rows superseded by the new plan are deleted; the release itself
        // stays recorded in inventory_txn. Rows already referenced by a
        // fulfillment item are never deleted; if one blocks the repair, the
        // final verification below fails and the settlement rolls back.
        jdbc.update("""
                DELETE r FROM sales_order_item_reservation r
                WHERE r.merchant_id=? AND r.order_id=? AND r.status='RELEASED'
                  AND NOT EXISTS (
                      SELECT 1 FROM order_fulfillment_item f
                      WHERE f.merchant_id=r.merchant_id AND f.order_id=r.order_id
                        AND f.warehouse_id=r.warehouse_id AND f.order_item_id=r.order_item_id)
                """, merchantId, orderId);
        // Split the SKU-level plan back to order items, in item order.
        Map<WarehouseStockLocks.StockKey, Long> remainingByStock = new LinkedHashMap<>();
        for (WarehouseAllocationPlanner.Allocation allocation : plan.allocations())
            remainingByStock.merge(new WarehouseStockLocks.StockKey(allocation.warehouseId(), allocation.skuId()),
                    allocation.quantity(), Long::sum);
        for (RepairItem item : items) {
            long remaining = item.quantity();
            for (WarehouseAllocationPlanner.Allocation allocation : plan.allocations()) {
                if (remaining == 0) break;
                if (allocation.skuId() != item.skuId()) continue;
                var key = new WarehouseStockLocks.StockKey(allocation.warehouseId(), allocation.skuId());
                long available = remainingByStock.getOrDefault(key, 0L);
                if (available == 0) continue;
                long quantity = Math.min(remaining, available);
                jdbc.update("""
                        INSERT INTO sales_order_item_reservation
                            (merchant_id, order_id, order_item_id, warehouse_id, sku_id, quantity, status)
                        VALUES (?, ?, ?, ?, ?, ?, 'RESERVED')
                        """, merchantId, orderId, item.id(), allocation.warehouseId(), item.skuId(), quantity);
                remainingByStock.put(key, available - quantity);
                remaining -= quantity;
            }
            if (remaining != 0) throw new IllegalStateException("支付核实修复分配数量不足，订单ID=" + orderId);
        }
        for (WarehouseAllocationPlanner.Allocation allocation : plan.allocations()) {
            int reserved = jdbc.update("""
                    UPDATE inventory SET reserved_qty=reserved_qty+?, updated_at=NOW(3)
                    WHERE merchant_id=? AND warehouse_id=? AND sku_id=?
                      AND on_hand_qty-reserved_qty>=?
                    """, allocation.quantity(), merchantId, allocation.warehouseId(), allocation.skuId(), allocation.quantity());
            if (reserved != 1) throw new IllegalStateException("支付核实修复重新预占失败，订单ID=" + orderId + "，SKU=" + allocation.skuId());
            insertInventoryTxn(merchantId, allocation.warehouseId(), allocation.skuId(), "RESERVE",
                    0, allocation.quantity(), orderId, "支付核实预占异常重新预占");
        }
        long primaryWarehouseId = plan.allocations().getFirst().warehouseId();
        // The fulfillment mode follows the allocation, as it does at checkout:
        // a MULTI order that can now be fulfilled by one warehouse becomes SINGLE.
        boolean modeChanged = "MULTI".equals(scope.mode()) && plan.singleWarehouse();
        if (primaryWarehouseId != scope.warehouseId() || modeChanged) {
            jdbc.update("""
                    UPDATE sales_order SET warehouse_id=?, fulfillment_mode=?, updated_at=NOW(3)
                    WHERE merchant_id=? AND id=?
                    """, primaryWarehouseId, modeChanged ? "SINGLE" : scope.mode(), merchantId, orderId);
        }
        if (!OrderReservationIntegrity.matches(jdbc, merchantId, orderId, "RESERVED")
                || !inventoryCanBeDeducted(merchantId, findReservations(merchantId, orderId)))
            throw new IllegalStateException("支付核实修复后预占校验未通过，订单ID=" + orderId);
        return null;
    }

    /**
     * V46: scheduled sweep for PAYMENT_REVIEW orders whose payment is already
     * recorded as SUCCESS. Re-queries WeChat per order (outside any lock) and
     * re-runs settlement with reservation repair. Returns how many orders
     * left PAYMENT_REVIEW as PAID. Orders whose remote state is not SUCCESS
     * are left untouched for manual handling; the 15-minute rule and the
     * existing pending-payment reconciliation are unchanged.
     */
    public int resolvePaymentReviews() {
        if (!wechat.isEnabled()) return 0;
        List<ReviewCandidate> candidates = inTransaction(() -> jdbc.query("""
                SELECT o.merchant_id, o.id AS order_id, o.order_no, p.out_trade_no
                FROM sales_order o
                JOIN payment_transaction p ON p.id=(
                    SELECT p2.id FROM payment_transaction p2
                    WHERE p2.merchant_id=o.merchant_id AND p2.order_id=o.id
                    ORDER BY p2.attempt_no DESC LIMIT 1
                )
                WHERE o.order_status='PAYMENT_REVIEW' AND o.payment_status='PAID'
                  AND p.status='SUCCESS'
                  -- P1 B2 v2: deterministically refund-blocked orders are
                  -- excluded BEFORE the limit. Selecting the earliest 100
                  -- first and skipping blocked ones in retryReviewSettlement
                  -- let 100 long-blocked orders starve every repairable
                  -- order behind them forever. Blocked orders stay in
                  -- PAYMENT_REVIEW for the refund/manual path (never
                  -- auto-unblocked); retryReviewSettlement still re-checks
                  -- under the order lock for refunds landing after this
                  -- candidate read. Share PRICE_DIFF does not exclude.
                  AND NOT EXISTS (SELECT 1 FROM aftersale_case c
                       WHERE c.merchant_id=o.merchant_id AND c.order_id=o.id
                         AND c.active_order_id IS NOT NULL)
                  AND NOT EXISTS (SELECT 1 FROM payment_refund r
                       JOIN payment_transaction rp
                         ON rp.merchant_id=r.merchant_id AND rp.id=r.payment_id
                       WHERE rp.merchant_id=o.merchant_id AND rp.order_id=o.id)
                  AND NOT EXISTS (SELECT 1 FROM share_payment_refund r
                       JOIN share_order so
                         ON so.merchant_id=r.merchant_id AND so.id=r.share_order_id
                       WHERE so.merchant_id=o.merchant_id AND so.sales_order_id=o.id
                         AND r.refund_type='AFTERSALE' AND r.superseded=0)
                  -- P0 F12: amount/shape-blocked orders excluded before the
                  -- limit too, mirroring collectionIntegrity: paid equals
                  -- payable, successful normal rows plus recognised share
                  -- prepay equal payable, the normal chain is a single
                  -- full-payable success or absent (share-funded), and no
                  -- other normal attempt is still unresolved. Split normal
                  -- successes summing to payable stay in PAYMENT_REVIEW
                  -- for manual handling and must not starve the sweep.
                  AND o.paid_amount = o.payable_amount
                  AND (SELECT COALESCE(SUM(p2.amount),0) FROM payment_transaction p2
                       WHERE p2.merchant_id=o.merchant_id AND p2.order_id=o.id
                         AND p2.status='SUCCESS')
                    + COALESCE((SELECT LEAST(COALESCE(so2.paid_amount,0), o.payable_amount)
                                FROM share_order so2
                                WHERE so2.merchant_id=o.merchant_id
                                  AND so2.sales_order_id=o.id),0)
                    = o.payable_amount
                  AND (SELECT COUNT(*) FROM payment_transaction p3
                       WHERE p3.merchant_id=o.merchant_id AND p3.order_id=o.id
                         AND p3.status='SUCCESS') <= 1
                  AND ((SELECT COUNT(*) FROM payment_transaction p4
                        WHERE p4.merchant_id=o.merchant_id AND p4.order_id=o.id
                          AND p4.status='SUCCESS') = 0
                       OR (SELECT COALESCE(SUM(p5.amount),0) FROM payment_transaction p5
                           WHERE p5.merchant_id=o.merchant_id AND p5.order_id=o.id
                             AND p5.status='SUCCESS') = o.payable_amount)
                  AND NOT EXISTS (SELECT 1 FROM payment_transaction p6
                       WHERE p6.merchant_id=o.merchant_id AND p6.order_id=o.id
                         AND p6.status IN ('CREATING','PREPAY','UNKNOWN'))
                ORDER BY o.id
                LIMIT 100
                """, (rs, rowNum) -> new ReviewCandidate(rs.getLong("merchant_id"), rs.getLong("order_id"),
                rs.getString("order_no"), rs.getString("out_trade_no"))));
        int resolved = 0;
        for (ReviewCandidate candidate : candidates) {
            Boolean eligible = inTransaction(() -> {
                String state = SalesOrderLock.byNumberSkipLocked(jdbc, candidate.merchantId(), candidate.orderNo(),
                        "order_status,payment_status",
                        rs -> rs.next() ? rs.getString(1) + "/" + rs.getString(2) : null);
                return "PAYMENT_REVIEW/PAID".equals(state);
            });
            if (!Boolean.TRUE.equals(eligible)) continue;
            try {
                Transaction remote = wechat.query(candidate.outTradeNo());
                if (!matchesRemote(candidate.outTradeNo(), remote)) continue;
                if (!isSuccess(remote)) {
                    log.warn("支付异常订单微信查单不是成功状态，订单号={}，状态={}",
                            candidate.orderNo(), remote.getTradeState());
                    continue;
                }
                settleSuccessfulTransaction(remote);
                String state = jdbc.query("""
                        SELECT order_status FROM sales_order WHERE merchant_id=? AND id=?
                        """, rs -> rs.next() ? rs.getString(1) : null,
                        candidate.merchantId(), candidate.orderId());
                if ("PAID".equals(state)) resolved++;
            } catch (ServiceException exception) {
                if (!isOrderNotExist(exception)) {
                    log.warn("支付异常订单查单失败，订单号={}，错误码={}",
                            candidate.orderNo(), exception.getErrorCode());
                }
            } catch (RuntimeException exception) {
                log.warn("支付异常订单自动核实失败，订单号={}，原因={}", candidate.orderNo(), exception.getMessage());
            }
        }
        return resolved;
    }

    /**
     * P0-3: scheduled compensation for paid MULTI orders whose warehouse
     * fulfillment tasks are missing or inconsistent with the deducted stock
     * allocation. Settlement is the only place tasks are generated, inside
     * the settlement transaction; a deterministic generation failure rolls
     * the whole settlement back and the 30-second reconciliation then
     * retries it forever with only a warn log, and a PAID order that lost
     * its tasks has no regeneration entry at all. This sweep is the
     * settlement-external, observable compensation path: every candidate,
     * success, skip and failure is logged with the order number, because
     * the log is the record operators work from. Alerting stays minimal:
     * ten consecutive failures for one order add one error-level
     * manual-intervention line; there is no admin todo.
     * Returns how many orders had their tasks repaired this round.
     */
    public int repairMissingFulfillmentTasks() {
        List<TaskRepairCandidate> candidates;
        try {
            candidates = inTransaction(() -> jdbc.query("""
                    SELECT o.merchant_id, o.id AS order_id, o.order_no,
                      (SELECT GROUP_CONCAT(DISTINCT r.warehouse_id ORDER BY r.warehouse_id)
                       FROM sales_order_item_reservation r
                       WHERE r.merchant_id=o.merchant_id AND r.order_id=o.id
                         AND r.status='DEDUCTED') AS warehouse_ids,
                      (SELECT COUNT(*) FROM order_fulfillment f
                       WHERE f.merchant_id=o.merchant_id AND f.order_id=o.id) AS task_count
                    FROM sales_order o
                    WHERE o.fulfillment_mode='MULTI' AND o.order_status='PAID'
                      AND o.payment_status='PAID' AND o.fulfillment_status='UNFULFILLED'
                      AND o.payment_review_reason IS NULL
                      AND (SELECT COUNT(DISTINCT r.warehouse_id)
                           FROM sales_order_item_reservation r
                           WHERE r.merchant_id=o.merchant_id AND r.order_id=o.id
                             AND r.status='DEDUCTED') >= 2
                      AND (SELECT COUNT(*) FROM order_fulfillment f
                           WHERE f.merchant_id=o.merchant_id AND f.order_id=o.id)
                          <> (SELECT COUNT(DISTINCT r.warehouse_id)
                              FROM sales_order_item_reservation r
                              WHERE r.merchant_id=o.merchant_id AND r.order_id=o.id
                                AND r.status='DEDUCTED')
                      -- P1 B2: refunded/cancelled orders still read
                      -- PAID/UNFULFILLED until manual restock closes them;
                      -- never sweep-generate shippable tasks for them.
                      -- Share price-difference refunds do not exclude.
                      AND NOT EXISTS (SELECT 1 FROM aftersale_case c
                           WHERE c.merchant_id=o.merchant_id AND c.order_id=o.id
                             AND c.active_order_id IS NOT NULL)
                      AND NOT EXISTS (SELECT 1 FROM payment_refund r
                           JOIN payment_transaction p
                             ON p.merchant_id=r.merchant_id AND p.id=r.payment_id
                           WHERE p.merchant_id=o.merchant_id AND p.order_id=o.id)
                      AND NOT EXISTS (SELECT 1 FROM share_payment_refund r
                           JOIN share_order so
                             ON so.merchant_id=r.merchant_id AND so.id=r.share_order_id
                           WHERE so.merchant_id=o.merchant_id AND so.sales_order_id=o.id
                             AND r.refund_type='AFTERSALE' AND r.superseded=0)
                      -- P0 F12: no tasks for duplicate-paid or split-paid
                      -- orders either; mirrors collectionIntegrity (single
                      -- full-payable normal success or share-funded, no
                      -- unresolved normal attempt), re-checked under lock.
                      AND o.paid_amount = o.payable_amount
                      AND (SELECT COALESCE(SUM(p2.amount),0) FROM payment_transaction p2
                           WHERE p2.merchant_id=o.merchant_id AND p2.order_id=o.id
                             AND p2.status='SUCCESS')
                        + COALESCE((SELECT LEAST(COALESCE(so2.paid_amount,0), o.payable_amount)
                                    FROM share_order so2
                                    WHERE so2.merchant_id=o.merchant_id
                                      AND so2.sales_order_id=o.id),0)
                        = o.payable_amount
                      AND (SELECT COUNT(*) FROM payment_transaction p3
                           WHERE p3.merchant_id=o.merchant_id AND p3.order_id=o.id
                             AND p3.status='SUCCESS') <= 1
                      AND ((SELECT COUNT(*) FROM payment_transaction p4
                            WHERE p4.merchant_id=o.merchant_id AND p4.order_id=o.id
                              AND p4.status='SUCCESS') = 0
                           OR (SELECT COALESCE(SUM(p5.amount),0) FROM payment_transaction p5
                               WHERE p5.merchant_id=o.merchant_id AND p5.order_id=o.id
                                 AND p5.status='SUCCESS') = o.payable_amount)
                      AND NOT EXISTS (SELECT 1 FROM payment_transaction p6
                           WHERE p6.merchant_id=o.merchant_id AND p6.order_id=o.id
                             AND p6.status IN ('CREATING','PREPAY','UNKNOWN'))
                    ORDER BY o.id
                    LIMIT 100
                    """, (rs, rowNum) -> new TaskRepairCandidate(
                    rs.getLong("merchant_id"), rs.getLong("order_id"), rs.getString("order_no"),
                    rs.getString("warehouse_ids"), rs.getInt("task_count"))));
        } catch (RuntimeException exception) {
            log.error("履约任务补偿扫尾候选查询失败，原因={}", exception.getMessage(), exception);
            return 0;
        }
        if (candidates.isEmpty()) {
            log.debug("履约任务补偿扫尾完成，候选订单=0，补生成成功=0，失败=0，跳过=0");
            return 0;
        }
        int repaired = 0;
        int failed = 0;
        int skipped = 0;
        for (TaskRepairCandidate candidate : candidates) {
            String failureKey = candidate.merchantId() + ":" + candidate.orderId();
            try {
                Integer tasks = inTransaction(() -> {
                    // Lock the order row first (canonical lock order); if a
                    // concurrent sweep or manual repair already holds it, skip
                    // this round instead of queueing behind it.
                    TaskRepairState state = SalesOrderLock.byNumberSkipLocked(
                            jdbc, candidate.merchantId(), candidate.orderNo(),
                            "fulfillment_mode,order_status,payment_status,fulfillment_status,payment_review_reason,payable_amount,paid_amount",
                            rs -> rs.next() ? new TaskRepairState(rs.getString(1), rs.getString(2),
                                    rs.getString(3), rs.getString(4), rs.getString(5),
                                    rs.getBigDecimal(6), rs.getBigDecimal(7)) : null);
                    if (state == null) return null;
                    if (!"MULTI".equals(state.mode()) || !"PAID".equals(state.orderStatus())
                            || !"PAID".equals(state.paymentStatus())
                            || !"UNFULFILLED".equals(state.fulfillmentStatus())
                            || state.reviewReason() != null) return -1;
                    // P0 F12: re-verify collected amounts under the lock
                    // (a duplicate may have landed after the candidate
                    // read); never generate tasks for an amount anomaly.
                    CollectionIntegrity integrity = collectionIntegrity(
                            candidate.merchantId(), candidate.orderId(),
                            new OrderPaymentRow(candidate.orderId(), candidate.merchantId(), 0,
                                    state.orderStatus(), state.paymentStatus(),
                                    state.payableAmount(), state.paidAmount(), null, null,
                                    state.reviewReason()),
                            BigDecimal.ZERO, 0L);
                    if (integrity.blockReason() != null) {
                        log.warn("履约任务补偿跳过：{}，订单号={}",
                                integrity.blockReason(), candidate.orderNo());
                        return -1;
                    }
                    return OrderFulfillmentTaskGenerator.ensureMultiWarehouseTasks(
                            jdbc, candidate.merchantId(), candidate.orderId());
                });
                if (tasks == null) {
                    skipped++;
                    log.info("履约任务补偿跳过（订单正被其他流程处理），订单号={}", candidate.orderNo());
                    continue;
                }
                if (tasks <= 0) {
                    // -1: state changed; 0: refund/aftersale block or
                    // cancelled tasks (P1 B2) — not a repair, do not count.
                    skipped++;
                    taskRepairFailures.remove(failureKey);
                    log.info("履约任务补偿跳过（订单状态已变化或存在售后/退款，不再符合补偿条件），订单号={}",
                            candidate.orderNo());
                    continue;
                }
                repaired++;
                taskRepairFailures.remove(failureKey);
                log.info("履约任务补偿成功，订单号={}，任务数={}，仓库={}，原任务数={}",
                        candidate.orderNo(), tasks, candidate.warehouseIds(), candidate.taskCount());
            } catch (RuntimeException exception) {
                failed++;
                if (taskRepairFailures.size() > 5000) taskRepairFailures.clear();
                int consecutive = taskRepairFailures.merge(failureKey, 1, Integer::sum);
                log.error("履约任务补偿失败，订单号={}，连续失败次数={}，原因={}",
                        candidate.orderNo(), consecutive, exception.getMessage(), exception);
                if (consecutive >= 10) {
                    log.error("履约任务补偿连续失败需人工介入，订单号={}，连续失败次数={}，"
                                    + "请按订单号检索日志并核对预占与扣减流水，或在管理端手动补生成",
                            candidate.orderNo(), consecutive);
                }
            }
        }
        log.info("履约任务补偿扫尾完成，候选订单={}，补生成成功={}，失败={}，跳过={}",
                candidates.size(), repaired, failed, skipped);
        return repaired;
    }

    private String truncateReviewReason(String reason) {
        if (reason == null) return null;
        // sales_order.payment_review_reason is VARCHAR(255).
        return reason.length() <= 255 ? reason : reason.substring(0, 255);
    }

    /**
     * V46: inventory_txn has one row per (order, warehouse, SKU, type)
     * (uk_inventory_txn_reference), so a repair that reserves/releases the
     * same key again accumulates into the existing row instead of violating
     * the unique key. The summed deltas stay correct; the row keeps its
     * original remark and creation time.
     */
    private void insertInventoryTxn(long merchantId, long warehouseId, long skuId, String txnType,
                                    long onHandDelta, long reservedDelta, long orderId, String remark) {
        InventoryTxnAudit.record(jdbc, merchantId, warehouseId, skuId, txnType, onHandDelta, reservedDelta,
                "SALES_ORDER", orderId, remark, "SYSTEM", null, true);
    }

    private List<ReservationAggregate> findReservations(long merchantId, long orderId) {
        return OrderReservationIntegrity.reservedAggregates(jdbc,merchantId,orderId).stream()
                .map(r->new ReservationAggregate(r.warehouseId(),r.skuId(),r.quantity())).toList();
    }

    private boolean inventoryCanBeDeducted(long merchantId, List<ReservationAggregate> reservations) {
        var warehouseIds=WarehouseStockLocks.orderedIds(reservations.stream()
                .map(ReservationAggregate::warehouseId).toList());
        if(WarehouseStockLocks.warehousesShared(jdbc,merchantId,warehouseIds).size()!=warehouseIds.size())return false;
        for (ReservationAggregate reservation : reservations) {
            Boolean available=WarehouseStockLocks.stock(jdbc,merchantId,reservation.warehouseId(),reservation.skuId(),
                    "on_hand_qty,reserved_qty",r->r.next()&&r.getLong(1)>=reservation.quantity()
                            &&r.getLong(2)>=reservation.quantity());
            if(!Boolean.TRUE.equals(available))return false;
        }
        return true;
    }

    private void deductReservedInventory(
            long merchantId, long orderId, List<ReservationAggregate> reservations) {
        for (ReservationAggregate reservation : reservations) {
            int changed = jdbc.update("""
                    UPDATE inventory
                    SET on_hand_qty=on_hand_qty-?,
                        reserved_qty=reserved_qty-?,
                        updated_at=NOW(3)
                    WHERE merchant_id=? AND warehouse_id=? AND sku_id=?
                      AND on_hand_qty>=? AND reserved_qty>=?
                    """, reservation.quantity(), reservation.quantity(),
                    merchantId, reservation.warehouseId(), reservation.skuId(),
                    reservation.quantity(), reservation.quantity());
            if (changed != 1) throw new IllegalStateException("库存扣减并发冲突，事务回滚");
            InventoryTxnAudit.record(jdbc, merchantId, reservation.warehouseId(), reservation.skuId(),
                    "DEDUCT", -reservation.quantity(), -reservation.quantity(),
                    "SALES_ORDER", orderId, "微信支付成功，订单库存实物扣减",
                    "SYSTEM", null, false);
            InventoryCostAccounting.record(jdbc,merchantId,reservation.warehouseId(),reservation.skuId(),"SALES_ORDER",orderId,"DEDUCT",-reservation.quantity());
        }
        jdbc.update("""
                UPDATE sales_order_item_reservation
                SET status='DEDUCTED', updated_at=NOW(3)
                WHERE merchant_id=? AND order_id=? AND status='RESERVED'
                """, merchantId, orderId);
    }

    private List<ExpiredCandidate> findExpiredCandidates() {
        return jdbc.query("""
                SELECT o.id AS order_id, o.order_no, p.out_trade_no, p.status AS payment_state
                FROM sales_order o
                LEFT JOIN payment_transaction p ON p.id=(
                    SELECT p2.id FROM payment_transaction p2
                    WHERE p2.merchant_id=o.merchant_id AND p2.order_id=o.id
                    ORDER BY CASE WHEN p2.status IN ('CREATING','UNKNOWN','PREPAY') THEN 0 ELSE 1 END,
                             p2.attempt_no DESC LIMIT 1
                )
                WHERE o.order_status='PENDING_PAYMENT' AND o.payment_status='UNPAID'
                  AND o.payment_deadline_at<=NOW(3)
                ORDER BY COALESCE(p.updated_at, o.payment_deadline_at), o.payment_deadline_at, o.id
                LIMIT 100
                """, (rs, rowNum) -> new ExpiredCandidate(
                rs.getLong("order_id"), rs.getString("order_no"),
                rs.getString("out_trade_no"), rs.getString("payment_state")));
    }

    private void touchAttempt(String outTradeNo) {
        if (outTradeNo == null) return;
        inTransaction(() -> {
            jdbc.update("""
                    UPDATE payment_transaction
                    SET updated_at=NOW(3)
                    WHERE out_trade_no=? AND status IN ('PREPAY','UNKNOWN','CREATING')
                    """, outTradeNo);
            return null;
        });
    }

    private void markAttemptUnknown(String outTradeNo, String reason) {
        inTransaction(() -> {
            jdbc.update("""
                    UPDATE payment_transaction
                    SET status='UNKNOWN', failure_code=?, failure_message=?, updated_at=NOW(3)
                    WHERE out_trade_no=? AND status='CREATING'
                    """, safeFailureCode(reason), "微信支付请求结果不确定，请查单核实",
                    outTradeNo);
            return null;
        });
    }

    private void markAttemptClosed(String outTradeNo) {
        inTransaction(() -> {
            jdbc.update("""
                    UPDATE payment_transaction
                    SET status='CLOSED', closed_at=NOW(3), updated_at=NOW(3)
                    WHERE out_trade_no=? AND status<>'SUCCESS'
                    """, outTradeNo);
            return null;
        });
    }

    private PaymentAttempt findLatestAttempt(long merchantId, long orderId, boolean lock) {
        String sql = """
                SELECT id, merchant_id, order_id, customer_id, out_trade_no, amount,
                       status, CAST(request_payment_payload AS CHAR) AS payload,
                       created_at
                FROM payment_transaction
                WHERE merchant_id=? AND order_id=?
                ORDER BY attempt_no DESC LIMIT 1
                """ + (lock ? " FOR UPDATE" : "");
        return jdbc.query(sql, rs -> rs.next() ? new PaymentAttempt(
                rs.getLong("id"), rs.getLong("merchant_id"), rs.getLong("order_id"),
                rs.getLong("customer_id"), null, rs.getString("out_trade_no"),
                rs.getBigDecimal("amount"), null, null, rs.getString("status"),
                rs.getString("payload"), rs.getTimestamp("created_at").toLocalDateTime()) : null,
                merchantId, orderId);
    }

    private OrderPaymentRow findOrder(ConsumerPrincipal principal, String orderNo) {
        return jdbc.query("""
                SELECT id, merchant_id, customer_id, order_status, payment_status,
                       payable_amount, paid_amount, payment_deadline_at, paid_at,
                       payment_review_reason
                FROM sales_order
                WHERE merchant_id=? AND customer_id=? AND order_no=?
                """, rs -> rs.next() ? mapOrder(rs) : null,
                principal.merchantId(), principal.customerId(), orderNo);
    }

    private OrderPaymentRow findOrderForUpdate(ConsumerPrincipal principal, String orderNo) {
        return SalesOrderLock.byCustomerNumber(jdbc,principal.merchantId(),principal.customerId(),orderNo,
                "id, merchant_id, customer_id, order_status, payment_status, payable_amount, paid_amount, payment_deadline_at, paid_at, payment_review_reason",
                rs -> rs.next() ? mapOrder(rs) : null);
    }

    private OrderPaymentRow findOrderById(long merchantId, long orderId) {
        return jdbc.query("""
                SELECT id, merchant_id, customer_id, order_status, payment_status,
                       payable_amount, paid_amount, payment_deadline_at, paid_at,
                       payment_review_reason
                FROM sales_order WHERE merchant_id=? AND id=?
                """, rs -> rs.next() ? mapOrder(rs) : null, merchantId, orderId);
    }

    private OrderPaymentRow findOrderByIdForUpdate(long merchantId, long orderId) {
        return SalesOrderLock.byId(jdbc,merchantId,orderId,
                "id, merchant_id, customer_id, order_status, payment_status, payable_amount, paid_amount, payment_deadline_at, paid_at, payment_review_reason",
                rs -> rs.next() ? mapOrder(rs) : null);
    }

    private OrderPaymentRow mapOrder(java.sql.ResultSet rs) throws java.sql.SQLException {
        Timestamp paidAt = rs.getTimestamp("paid_at");
        return new OrderPaymentRow(
                rs.getLong("id"), rs.getLong("merchant_id"), rs.getLong("customer_id"),
                rs.getString("order_status"), rs.getString("payment_status"),
                rs.getBigDecimal("payable_amount"), rs.getBigDecimal("paid_amount"),
                rs.getTimestamp("payment_deadline_at").toLocalDateTime(),
                paidAt == null ? null : paidAt.toLocalDateTime(),
                rs.getString("payment_review_reason"));
    }

    private LocalDateTime databaseNow() {
        return jdbc.queryForObject("SELECT NOW(3)", (rs, rowNum) -> rs.getTimestamp(1).toLocalDateTime());
    }

    private void requireActiveCustomer(ConsumerPrincipal principal) {
        if (principal == null || principal.customerId() < 1 || principal.merchantId() < 1) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先微信登录");
        }
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM customer c
                JOIN sys_merchant m ON m.id=c.merchant_id
                WHERE c.merchant_id=? AND c.id=? AND c.status=1
                  AND m.status=1 AND m.merchant_code=?
                """, Integer.class, principal.merchantId(), principal.customerId(), merchantCode);
        if (count == null || count != 1) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "当前客户账户不可用");
        }
    }

    private void requireWechatEnabled() {
        if (!wechat.isEnabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "微信支付尚未配置，请先完成商户号、证书和 APIv3 密钥配置");
        }
    }

    private PaymentLaunchView launch(PreparedPayment prepared, PaymentParams params, boolean ready) {
        return new PaymentLaunchView(
                prepared.orderNo(), prepared.orderStatus(), prepared.paymentStatus(),
                prepared.attempt() == null ? null : prepared.attempt().status(),
                ready, prepared.message(),
                params == null ? null : params.appId(),
                params == null ? null : params.timeStamp(),
                params == null ? null : params.nonceStr(),
                params == null ? null : params.packageValue(),
                params == null ? null : params.signType(),
                params == null ? null : params.paySign());
    }

    private PaymentParams readPaymentParams(String json) {
        try {
            return objectMapper.readValue(json, PaymentParams.class);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("微信支付调起参数读取失败", exception);
        }
    }

    private String extractPrepayId(String packageValue) {
        if (packageValue == null || !packageValue.startsWith("prepay_id=")
                || packageValue.length() <= "prepay_id=".length()) {
            throw new IllegalStateException("微信支付未返回有效 prepay_id");
        }
        return packageValue.substring("prepay_id=".length());
    }

    private int toFen(BigDecimal amount) {
        try {
            return amount.movePointRight(2).intValueExact();
        } catch (ArithmeticException exception) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "订单金额超出微信支付支持范围");
        }
    }

    private boolean isSuccess(Transaction transaction) {
        return transaction != null
                && transaction.getTradeState() == Transaction.TradeStateEnum.SUCCESS;
    }

    private String toWechatTimeExpire(LocalDateTime databaseDeadline) {
        Integer offsetSeconds = jdbc.queryForObject(
                "SELECT TIMESTAMPDIFF(SECOND, UTC_TIMESTAMP(3), NOW(3))", Integer.class);
        ZoneOffset databaseOffset = ZoneOffset.ofTotalSeconds(
                offsetSeconds == null ? CHINA_OFFSET.getTotalSeconds() : offsetSeconds);
        return databaseDeadline.atOffset(databaseOffset)
                .withOffsetSameInstant(CHINA_OFFSET)
                .format(RFC3339);
    }

    private LocalDateTime parseSuccessTime(String successTime) {
        // sales_order uses MySQL DATETIME values produced by NOW(3), so convert
        // WeChat's RFC3339 instant into the current MySQL session's local offset
        // before comparing it with payment_deadline_at.
        Integer offsetSeconds = jdbc.queryForObject(
                "SELECT TIMESTAMPDIFF(SECOND, UTC_TIMESTAMP(3), NOW(3))", Integer.class);
        ZoneOffset databaseOffset = ZoneOffset.ofTotalSeconds(
                offsetSeconds == null ? CHINA_OFFSET.getTotalSeconds() : offsetSeconds);
        return OffsetDateTime.parse(successTime)
                .withOffsetSameInstant(databaseOffset)
                .toLocalDateTime();
    }

    private boolean isOrderNotExist(ServiceException exception) {
        return "ORDER_NOT_EXIST".equals(exception.getErrorCode());
    }

    private boolean isOrderPaid(ServiceException exception) {
        return "ORDERPAID".equals(exception.getErrorCode())
                || "ORDER_PAID".equals(exception.getErrorCode());
    }

    private String safeFailureCode(String reason) {
        return reason == null ? "UNKNOWN" : reason.replaceAll("[^A-Za-z0-9_]", "_").substring(
                0, Math.min(64, reason.replaceAll("[^A-Za-z0-9_]", "_").length()));
    }

    private PaymentAttempt withStatus(PaymentAttempt attempt, String status) {
        return new PaymentAttempt(attempt.id(), attempt.merchantId(), attempt.orderId(),
                attempt.customerId(), attempt.orderNo(), attempt.outTradeNo(), attempt.amount(),
                attempt.openid(), attempt.paymentDeadlineAt(), status, attempt.payloadJson(),
                attempt.createdAt());
    }

    private <T> T inTransaction(Supplier<T> work) {
        return transactions.execute(status -> work.get());
    }

    private record OrderPaymentRow(
            long id, long merchantId, long customerId,
            String orderStatus, String paymentStatus,
            BigDecimal payableAmount, BigDecimal paidAmount,
            LocalDateTime paymentDeadlineAt, LocalDateTime paidAt,
            String paymentReviewReason
    ) {}

    private record PaymentAttempt(
            long id, long merchantId, long orderId, long customerId,
            String orderNo, String outTradeNo, BigDecimal amount, String openid,
            LocalDateTime paymentDeadlineAt, String status, String payloadJson,
            LocalDateTime createdAt
    ) {}

    private record PaymentRow(
            long id, long merchantId, long orderId, long customerId,
            String outTradeNo, BigDecimal amount, String status, String transactionId
    ) {}

    private record ReservationAggregate(long warehouseId, long skuId, long quantity) {}

    // V46 repair helpers.
    private record RepairScope(long warehouseId, String mode) {}
    private record RepairItem(long id, long skuId, long quantity) {}
    private record RepairReservation(long itemId, long skuId, long warehouseId, long quantity, String status) {}
    private record ReviewCandidate(long merchantId, long orderId, String orderNo, String outTradeNo) {}

    // P0-3 fulfillment-task repair sweep helpers.
    private record TaskRepairCandidate(long merchantId, long orderId, String orderNo,
                                       String warehouseIds, int taskCount) {}
    private record TaskRepairState(String mode, String orderStatus, String paymentStatus,
                                   String fulfillmentStatus, String reviewReason,
                                   BigDecimal payableAmount, BigDecimal paidAmount) {}

    private record ExpiredCandidate(
            long orderId, String orderNo, String outTradeNo, String paymentState
    ) {}

    private record PendingCandidate(String orderNo, String outTradeNo) {}

    private record PreparedPayment(
            String orderNo, String orderStatus, String paymentStatus, String message,
            PaymentAttempt attempt, PaymentParams params, boolean newAttempt, boolean reconcile
    ) {}

    private enum ReconcileResult { PAID, RETRY, WAIT }

    private record PaymentParams(
            String appId,
            String timeStamp,
            String nonceStr,
            @JsonProperty("packageValue") String packageValue,
            String signType,
            String paySign
    ) {}

    public record PaymentLaunchView(
            String orderNo,
            String orderStatus,
            String paymentStatus,
            String paymentState,
            boolean paymentReady,
            String message,
            String appId,
            String timeStamp,
            String nonceStr,
            @JsonProperty("package") String packageValue,
            String signType,
            String paySign
    ) {}

    public record PaymentStatusView(
            String orderNo,
            String orderStatus,
            String paymentStatus,
            String paymentState,
            BigDecimal payableAmount,
            BigDecimal paidAmount,
            LocalDateTime paymentDeadlineAt,
            LocalDateTime paidAt,
            @JsonIgnore String paymentReviewReason,long remainingSeconds,boolean paymentEnabled,boolean canStartPayment
    ) {}
}
