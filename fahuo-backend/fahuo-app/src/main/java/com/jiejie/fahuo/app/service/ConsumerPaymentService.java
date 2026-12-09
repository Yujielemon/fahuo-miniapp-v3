package com.jiejie.fahuo.app.service;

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
import java.util.List;
import java.util.UUID;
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

    public ConsumerPaymentService(
            JdbcTemplate jdbc,
            WechatPayGateway wechat,
            ConsumerOrderService orders,
            ObjectMapper objectMapper,
            PlatformTransactionManager transactionManager,
            @Value("${fahuo.consumer.merchant-code:fahuo}") String merchantCode
    ) {
        this.jdbc = jdbc;
        this.wechat = wechat;
        this.orders = orders;
        this.objectMapper = objectMapper;
        this.transactions = new TransactionTemplate(transactionManager);
        this.merchantCode = merchantCode;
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
                if (!isOrderNotExist(exception)) {
                    log.warn("定时核实微信支付状态失败，订单号={}，错误码={}",
                            candidate.orderNo(), exception.getErrorCode());
                }
            } catch (RuntimeException exception) {
                log.warn("定时核实微信支付状态失败，订单号={}", candidate.orderNo());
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
                if (orders.closeExpiredOrder(candidate.orderId())) closed++;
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
                            if (orders.closeExpiredOrder(candidate.orderId())) closed++;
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
                        if (orders.closeExpiredOrder(candidate.orderId())) closed++;
                    }
                    case USERPAYING, ACCEPT -> log.info(
                            "微信订单仍在支付处理中，暂不关闭本地订单，订单号={}", candidate.orderNo());
                    default -> log.warn("微信订单状态暂不支持自动关单，订单号={}，状态={}",
                            candidate.orderNo(), remote.getTradeState());
                }
            } catch (ServiceException exception) {
                if (!isOrderNotExist(exception)) {
                    log.warn("微信支付查单失败，暂不释放库存，订单号={}，错误码={}",
                            candidate.orderNo(), exception.getErrorCode());
                }
            } catch (RuntimeException exception) {
                log.warn("微信支付查单异常，暂不释放库存，订单号={}", candidate.orderNo());
            } finally {
                touchAttempt(candidate.outTradeNo());
            }
        }
        return closed;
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
            if (isOrderNotExist(exception)) return ReconcileResult.WAIT;
            log.warn("微信支付状态核实失败，支付单号={}，错误码={}",
                    attempt.outTradeNo(), exception.getErrorCode());
            return ReconcileResult.WAIT;
        } catch (RuntimeException exception) {
            log.warn("微信支付状态核实异常，支付单号={}", attempt.outTradeNo());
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
                    OrderFulfillmentTaskGenerator.ensureMultiWarehouseTasks(jdbc,payment.merchantId(),payment.orderId());
                }
                return null;
            }

            LocalDateTime successTime = parseSuccessTime(transaction.getSuccessTime());
            if ("PAID".equals(order.paymentStatus())) {
                markPaymentSuccess(payment, transaction, successTime);
                jdbc.update("""
                        UPDATE sales_order
                        SET order_status='PAYMENT_REVIEW',
                            paid_amount=paid_amount+?,
                            payment_review_reason='同一订单出现多笔成功支付，请核实并处理重复收款',
                            updated_at=NOW(3)
                        WHERE merchant_id=? AND id=?
                        """, payment.amount(), payment.merchantId(), payment.orderId());
                return null;
            }

            String reviewReason = null;
            if (!"PENDING_PAYMENT".equals(order.orderStatus())
                    || successTime.isAfter(order.paymentDeadlineAt())
                    || "CLOSED".equals(payment.status())
                    || "FAILED".equals(payment.status())) {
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

            if (reviewReason == null) {
                deductReservedInventory(payment.merchantId(), payment.orderId(), reservations);
                jdbc.update("""
                        UPDATE sales_order
                        SET order_status='PAID', payment_status='PAID',
                            paid_amount=?, paid_at=?, payment_review_reason=NULL,
                            updated_at=NOW(3)
                        WHERE merchant_id=? AND id=?
                        """, payment.amount(), Timestamp.valueOf(successTime),
                        payment.merchantId(), payment.orderId());
                OrderFulfillmentTaskGenerator.ensureMultiWarehouseTasks(jdbc,payment.merchantId(),payment.orderId());
            } else {
                jdbc.update("""
                        UPDATE sales_order
                        SET order_status='PAYMENT_REVIEW', payment_status='PAID',
                            paid_amount=?, paid_at=?, payment_review_reason=?,
                            updated_at=NOW(3)
                        WHERE merchant_id=? AND id=?
                        """, payment.amount(), Timestamp.valueOf(successTime), reviewReason,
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

    private List<ReservationAggregate> findReservations(long merchantId, long orderId) {
        return OrderReservationIntegrity.reservedAggregates(jdbc,merchantId,orderId).stream()
                .map(r->new ReservationAggregate(r.warehouseId(),r.skuId(),r.quantity())).toList();
    }

    private boolean inventoryCanBeDeducted(long merchantId, List<ReservationAggregate> reservations) {
        for (ReservationAggregate reservation : reservations) {
            List<Long> available = jdbc.query("""
                    SELECT id FROM inventory
                    WHERE merchant_id=? AND warehouse_id=? AND sku_id=?
                      AND on_hand_qty>=? AND reserved_qty>=?
                    FOR UPDATE
                    """, (rs, rowNum) -> rs.getLong(1), merchantId,
                    reservation.warehouseId(), reservation.skuId(),
                    reservation.quantity(), reservation.quantity());
            if (available.isEmpty()) return false;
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
            jdbc.update("""
                    INSERT INTO inventory_txn
                        (merchant_id, warehouse_id, sku_id, txn_type,
                         on_hand_delta, reserved_delta, reference_type, reference_id, remark)
                    VALUES (?, ?, ?, 'DEDUCT', ?, ?, 'SALES_ORDER', ?, '微信支付成功，订单库存实物扣减')
                    """, merchantId, reservation.warehouseId(), reservation.skuId(),
                    -reservation.quantity(), -reservation.quantity(), orderId);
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
        return jdbc.query("""
                SELECT id, merchant_id, customer_id, order_status, payment_status,
                       payable_amount, paid_amount, payment_deadline_at, paid_at,
                       payment_review_reason
                FROM sales_order
                WHERE merchant_id=? AND customer_id=? AND order_no=?
                FOR UPDATE
                """, rs -> rs.next() ? mapOrder(rs) : null,
                principal.merchantId(), principal.customerId(), orderNo);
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
        return jdbc.query("""
                SELECT id, merchant_id, customer_id, order_status, payment_status,
                       payable_amount, paid_amount, payment_deadline_at, paid_at,
                       payment_review_reason
                FROM sales_order WHERE merchant_id=? AND id=? FOR UPDATE
                """, rs -> rs.next() ? mapOrder(rs) : null, merchantId, orderId);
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
            String paymentReviewReason,long remainingSeconds,boolean paymentEnabled,boolean canStartPayment
    ) {}
}
