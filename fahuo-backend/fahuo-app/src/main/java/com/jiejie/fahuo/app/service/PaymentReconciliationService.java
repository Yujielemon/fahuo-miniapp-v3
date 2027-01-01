package com.jiejie.fahuo.app.service;

import com.jiejie.fahuo.app.wechat.WechatBillGateway;
import com.jiejie.fahuo.app.wechat.WechatBillGateway.VerifiedBill;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Statement;
import java.time.*;
import java.util.*;

/**
 * WeChat trade-bill reconciliation (Issue #101 V6 C group).
 *
 * Failure handling contract:
 * - A bad bill row fails the whole run (nothing is silently skipped) and
 *   the FAILED run carries a desensitized line/field locator (V6-06).
 * - Transient download failures retry a bounded number of times;
 *   validation failures are not retried immediately (V6-04).
 * - Every outcome updates a durable, deduplicated alert per
 *   (merchant, bill_date, type): RUN_FAILED / RUN_MISSING /
 *   DIFFERENCES_FOUND, resolved with a RECOVERED notification when a
 *   later run succeeds. There is no staff push channel in this system,
 *   so the alert row (admin page) plus a WARN log is the notification.
 * - Same merchant + same bill date never runs concurrently (MySQL named
 *   lock); manual reruns after completion stay allowed and are traced
 *   with operator + operation log (V6-25).
 */
@Service
public class PaymentReconciliationService {
    private static final Logger log=LoggerFactory.getLogger(PaymentReconciliationService.class);
    private static final ZoneId CHINA=ZoneId.of("Asia/Shanghai");
    private final JdbcTemplate jdbc;
    private final WechatBillGateway gateway;
    private final TransactionTemplate tx;
    private final String merchantCode;
    private final int maxAttempts;
    private final long retryBackoffMs;
    private final int missingLookbackDays;

    @Autowired
    public PaymentReconciliationService(JdbcTemplate jdbc,WechatBillGateway gateway,PlatformTransactionManager manager,
            @Value("${fahuo.consumer.merchant-code:fahuo}") String merchantCode,
            @Value("${fahuo.payment.wechat.bill-max-attempts:3}") int maxAttempts,
            @Value("${fahuo.payment.wechat.bill-retry-backoff-ms:2000}") long retryBackoffMs,
            @Value("${fahuo.payment.wechat.bill-missing-lookback-days:3}") int missingLookbackDays){
        this.jdbc=jdbc;this.gateway=gateway;this.tx=new TransactionTemplate(manager);this.merchantCode=merchantCode;
        this.maxAttempts=Math.max(1,Math.min(maxAttempts,5));
        this.retryBackoffMs=Math.max(0,Math.min(retryBackoffMs,60_000));
        this.missingLookbackDays=Math.max(1,Math.min(missingLookbackDays,14));
    }
    /** Test/legacy constructor: bounded retries without real backoff sleep. */
    public PaymentReconciliationService(JdbcTemplate jdbc,WechatBillGateway gateway,PlatformTransactionManager manager,
            String merchantCode){
        this(jdbc,gateway,manager,merchantCode,3,0,3);
    }

    public RunView run(long merchantId,LocalDate date){return run(merchantId,date,null);}
    public RunView run(long merchantId,LocalDate date,Long operatorId){
        return execute(merchantId,date,"MANUAL",operatorId,true);
    }

    @Scheduled(cron="${fahuo.payment.wechat.bill-cron:0 30 10 * * *}",zone="Asia/Shanghai")
    public void daily(){
        if(!gateway.billEnabled())return;
        Long id=configuredMerchant();
        if(id==null)return;
        try{
            RunView result=execute(id,LocalDate.now(CHINA).minusDays(1),"SCHEDULED",null,false);
            if(result==null)log.info("定时对账跳过：同商户同日已有对账在执行 merchant={}",id);
        }catch(RuntimeException ex){
            // execute() records FAILED runs itself; reaching here means even
            // recording failed. Never let the scheduler die silently.
            log.error("定时对账执行异常 merchant={} error={}",id,ex.getClass().getSimpleName());
        }
        checkMissingRuns();
    }

    /**
     * Missing-run detection (V6-04): a bill date with no run record at all
     * is MISSING, distinct from FAILED (latest run failed) and from
     * DIFFERENCES/MATCHED. Runs on its own cron so a dead 10:30 job is
     * still caught later the same day; also invoked after daily().
     */
    @Scheduled(cron="${fahuo.payment.wechat.bill-missing-check-cron:0 30 12 * * *}",zone="Asia/Shanghai")
    public void checkMissingRuns(){
        if(!gateway.billEnabled())return;
        Long id=configuredMerchant();
        if(id==null)return;
        LocalDate today=LocalDate.now(CHINA);
        for(int offset=1;offset<=missingLookbackDays;offset++){
            LocalDate date=today.minusDays(offset);
            String latest=jdbc.query(
                    "SELECT status FROM payment_reconciliation_run WHERE merchant_id=? AND bill_date=? ORDER BY id DESC LIMIT 1",
                    rs->rs.next()?rs.getString(1):null,id,date);
            // Pure dedupe: an already-open alert is not re-raised by the
            // checker; occurrence counts actual failed/missing observations
            // from executions, not checker polls.
            if(latest==null&&!hasOpenAlert(id,date,"RUN_MISSING"))
                raiseAlert(id,date,"RUN_MISSING",null,"no reconciliation run recorded");
            else if("FAILED".equals(latest)&&!hasOpenAlert(id,date,"RUN_FAILED"))
                raiseAlert(id,date,"RUN_FAILED",null,"latest run failed, no successful rerun yet");
        }
    }

    /** Per-date state for the admin page: MISSING/FAILED/DIFFERENCES/MATCHED. */
    public List<DayState> dailyStates(long merchantId,LocalDate from,LocalDate to){
        if(from==null||to==null||from.isAfter(to)||from.plusDays(31).isBefore(to))
            throw BusinessException.badRequest("RECON_RANGE","日期范围无效");
        Map<LocalDate,DayState> latest=new HashMap<>();
        jdbc.query("""
                SELECT bill_date,id,status,created_at FROM payment_reconciliation_run
                WHERE merchant_id=? AND bill_date>=? AND bill_date<=? ORDER BY id
                """,(rs,n)->{
                    LocalDate d=rs.getObject(1,LocalDate.class);
                    latest.put(d,new DayState(d,rs.getString(3),rs.getLong(2),
                            rs.getObject(4,LocalDateTime.class)));
                    return null;
                },merchantId,from,to);
        List<DayState> out=new ArrayList<>();
        for(LocalDate d=from;!d.isAfter(to);d=d.plusDays(1))
            out.add(latest.getOrDefault(d,new DayState(d,"MISSING",null,null)));
        return out;
    }

    public List<AlertView> alerts(long merchantId,int limit){
        if(limit<1||limit>100)throw BusinessException.badRequest("RECON_LIMIT","查询数量无效");
        return jdbc.query("""
                SELECT id,bill_date,alert_type,status,occurrence_count,first_seen_at,last_seen_at,
                       notified_at,resolved_at,last_run_id,detail
                FROM payment_reconciliation_alert WHERE merchant_id=?
                ORDER BY (status='OPEN') DESC,id DESC LIMIT ?
                """,(rs,n)->new AlertView(rs.getLong(1),rs.getObject(2,LocalDate.class),rs.getString(3),
                        rs.getString(4),rs.getInt(5),rs.getObject(6,LocalDateTime.class),
                        rs.getObject(7,LocalDateTime.class),rs.getObject(8,LocalDateTime.class),
                        rs.getObject(9,LocalDateTime.class),
                        rs.getObject(10)==null?null:rs.getLong(10),rs.getString(11)),merchantId,limit);
    }

    private RunView execute(long merchantId,LocalDate date,String trigger,Long operatorId,boolean failIfLocked){
        Long configured=configuredMerchant();
        if(configured==null || configured!=merchantId)throw BusinessException.forbidden("RECON_MERCHANT_SCOPE","账单仅允许当前配置商家");
        LocalDate now=LocalDate.now(CHINA);
        if(date==null||!date.isBefore(now)||date.isBefore(now.minusMonths(3)))
            throw BusinessException.badRequest("RECON_DATE_INVALID","仅支持近三个月的历史日期");
        if(!gateway.billEnabled())throw BusinessException.conflict("RECON_DISABLED","微信账单尚未启用");
        // Same merchant + same bill date: one execution at a time (V6-25).
        // The named lock is held on a dedicated connection for the whole
        // download+compare; reruns after release are unaffected.
        String lockName="fahuo-recon-"+merchantId+"-"+date;
        try(Connection conn=Objects.requireNonNull(jdbc.getDataSource()).getConnection()){
            Integer locked=null;
            try(var ps=conn.prepareStatement("SELECT GET_LOCK(?,0)")){
                ps.setString(1,lockName);
                try(var rs=ps.executeQuery()){if(rs.next())locked=rs.getObject(1)==null?null:rs.getInt(1);}
            }
            if(locked==null||locked!=1){
                if(failIfLocked)throw BusinessException.conflict("RECON_ALREADY_RUNNING","该账单日对账正在执行，请勿重复触发");
                return null;
            }
            try{
                return executeLocked(merchantId,date,trigger,operatorId);
            }finally{
                try(var ps=conn.prepareStatement("SELECT RELEASE_LOCK(?)")){
                    ps.setString(1,lockName);ps.executeQuery().close();
                }catch(Exception ignored){/* connection close releases the lock */}
            }
        }catch(BusinessException ex){throw ex;}
        catch(Exception ex){
            throw new IllegalStateException("对账执行锁获取失败",ex);
        }
    }

    private RunView executeLocked(long merchantId,LocalDate date,String trigger,Long operatorId){
        int attempt=0;
        while(true){
            attempt++;
            VerifiedBill bill;List<WechatTradeBillParser.Entry> entries;
            try{
                bill=gateway.downloadTradeBill(date);
                entries=WechatTradeBillParser.parse(bill,date);
            }catch(WechatTradeBillParser.BillParseException ex){
                // Bad bill: whole run fails, no immediate retry, locator kept.
                int attemptsUsed=attempt;
                return finish(merchantId,date,trigger,operatorId,attemptsUsed,
                        ()->save(merchantId,date,trigger,operatorId,attemptsUsed,null,Totals.ZERO,0,List.of(),
                                "BILL_VALIDATION_FAILED",ex.locator()));
            }catch(RuntimeException ex){
                boolean transientFailure=!(ex instanceof WechatBillGateway.BillDownloadException d)
                        || d.transientFailure();
                if(transientFailure&&attempt<maxAttempts){
                    log.warn("对账账单下载瞬时失败将重试 merchant={} date={} attempt={}/{} error={}",
                            merchantId,date,attempt,maxAttempts,ex.getClass().getSimpleName());
                    sleepBackoff(attempt);
                    continue;
                }
                int attemptsUsed=attempt;
                return finish(merchantId,date,trigger,operatorId,attemptsUsed,
                        ()->save(merchantId,date,trigger,operatorId,attemptsUsed,null,Totals.ZERO,0,List.of(),
                                "BILL_DOWNLOAD_FAILED","attempts="+attemptsUsed+" error="+ex.getClass().getSimpleName()));
            }
            String hash=bill.sha1();
            int attemptsUsed=attempt;
            return finish(merchantId,date,trigger,operatorId,attemptsUsed,
                    ()->compare(merchantId,date,trigger,operatorId,attemptsUsed,hash,entries));
        }
    }

    /**
     * Persist the outcome (compare or failure) and update alerts/trace.
     * A compare/save failure must still leave a FAILED run record instead
     * of throwing away the evidence (e.g. totals overflowing DECIMAL).
     */
    private RunView finish(long m,LocalDate date,String trigger,Long operatorId,int attempt,
                           java.util.function.Supplier<RunView> work){
        RunView result;
        try{
            result=tx.execute(s->work.get());
        }catch(RuntimeException ex){
            log.error("对账比对或落库失败 merchant={} date={} error={}",m,date,ex.getClass().getSimpleName());
            result=tx.execute(s->save(m,date,trigger,operatorId,attempt,null,Totals.ZERO,0,List.of(),
                    "RECON_COMPARE_FAILED","error="+ex.getClass().getSimpleName()));
        }
        RunView saved=Objects.requireNonNull(result);
        try{
            tx.executeWithoutResult(s->{
                if(operatorId!=null)jdbc.update("""
                        INSERT INTO sys_operation_log(merchant_id,operator_id,module,action,target_type,target_id,description,created_at)
                        VALUES(?,?,'FINANCE','RECONCILIATION_RUN','RECONCILIATION_RUN',?,?,NOW(3))""",
                        m,operatorId,saved.id(),"手动对账 billDate="+date+" status="+saved.status()+" attempts="+attempt);
                updateAlerts(m,date,saved);
            });
        }catch(RuntimeException ex){
            log.error("对账告警/留痕更新失败 merchant={} date={} run={} error={}",
                    m,date,saved.id(),ex.getClass().getSimpleName());
        }
        return saved;
    }

    private void updateAlerts(long m,LocalDate date,RunView run){
        switch(run.status()){
            case "FAILED" -> raiseAlert(m,date,"RUN_FAILED",run.id(),
                    run.errorCode()+(run.errorDetail()==null?"":" "+run.errorDetail()));
            case "DIFFERENCES" -> {
                resolveAlerts(m,date,run.id(),"RUN_FAILED","RUN_MISSING");
                raiseAlert(m,date,"DIFFERENCES_FOUND",run.id(),"differences="+run.differenceCount());
            }
            case "MATCHED" -> resolveAlerts(m,date,run.id(),"RUN_FAILED","RUN_MISSING","DIFFERENCES_FOUND");
            default -> { /* unknown status: no alert transition */ }
        }
    }

    private boolean hasOpenAlert(long m,LocalDate date,String type){
        Long n=jdbc.queryForObject(
                "SELECT COUNT(*) FROM payment_reconciliation_alert WHERE merchant_id=? AND bill_date=? AND alert_type=? AND status='OPEN'",
                Long.class,m,date,type);
        return n!=null&&n>0;
    }
    private void raiseAlert(long m,LocalDate date,String type,Long runId,String detail){
        String safe=detail==null?null:detail.substring(0,Math.min(detail.length(),255));
        int affected=jdbc.update("""
                INSERT INTO payment_reconciliation_alert(merchant_id,bill_date,alert_type,status,occurrence_count,
                    first_seen_at,last_seen_at,notified_at,last_run_id,detail)
                VALUES(?,?,?,'OPEN',1,NOW(3),NOW(3),NOW(3),?,?)
                ON DUPLICATE KEY UPDATE
                    notified_at=IF(status='RESOLVED',NOW(3),notified_at),
                    status='OPEN',resolved_at=NULL,occurrence_count=occurrence_count+1,
                    last_seen_at=NOW(3),last_run_id=VALUES(last_run_id),detail=VALUES(detail)
                """,m,date,type,runId,safe);
        // affected==1 is a fresh notification; repeats are deduplicated
        // into the same open alert without re-notifying.
        if(affected==1)log.warn("对账告警 merchant={} date={} type={} detail={}",m,date,type,safe);
        else log.info("对账告警去重 merchant={} date={} type={}",m,date,type);
    }

    private void resolveAlerts(long m,LocalDate date,long runId,String... types){
        String marks=String.join(",",Collections.nCopies(types.length,"?"));
        List<Object> args=new ArrayList<>(List.of(runId,m,date));
        args.addAll(List.of(types));
        int resolved=jdbc.update(
                "UPDATE payment_reconciliation_alert SET status='RESOLVED',resolved_at=NOW(3),last_seen_at=NOW(3),last_run_id=? "
                        +"WHERE merchant_id=? AND bill_date=? AND status='OPEN' AND alert_type IN ("+marks+")",
                args.toArray());
        if(resolved>0){
            jdbc.update("""
                    INSERT INTO payment_reconciliation_alert(merchant_id,bill_date,alert_type,status,occurrence_count,
                        first_seen_at,last_seen_at,notified_at,resolved_at,last_run_id,detail)
                    VALUES(?,?,'RECOVERED','RESOLVED',1,NOW(3),NOW(3),NOW(3),NOW(3),?,?)
                    ON DUPLICATE KEY UPDATE occurrence_count=occurrence_count+1,last_seen_at=NOW(3),
                        notified_at=NOW(3),resolved_at=NOW(3),last_run_id=VALUES(last_run_id),detail=VALUES(detail)
                    """,m,date,runId,"recovered by run "+runId+" resolved="+resolved);
            log.info("对账恢复通知 merchant={} date={} run={} resolvedAlerts={}",m,date,runId,resolved);
        }
    }

    private void sleepBackoff(int attempt){
        if(retryBackoffMs<=0)return;
        try{Thread.sleep(retryBackoffMs*attempt);}
        catch(InterruptedException ex){Thread.currentThread().interrupt();}
    }

    private Long configuredMerchant(){
        return jdbc.query("SELECT id FROM sys_merchant WHERE merchant_code=? AND status=1",rs->rs.next()?rs.getLong(1):null,merchantCode);
    }

    private RunView compare(long m,LocalDate date,String trigger,Long operatorId,int attempt,String hash,
                            List<WechatTradeBillParser.Entry> entries){
        List<Difference> differences=new ArrayList<>();
        Set<String> seenPayments=new HashSet<>(),seenRefunds=new HashSet<>();
        int pc=0,rc=0,excluded=0,duplicateCount=0,dpc=0,drc=0;
        BigDecimal pa=BigDecimal.ZERO,ra=BigDecimal.ZERO,dpa=BigDecimal.ZERO,dra=BigDecimal.ZERO;
        Map<String,BigDecimal> billPaymentByTrade=new HashMap<>();
        Map<String,BigDecimal> billRefundRequestedByTrade=new HashMap<>();
        for(var e:entries){
            if(!Objects.equals(e.merchantId(),gateway.merchantId())||!Objects.equals(e.appId(),gateway.appId())||!"JSAPI".equals(e.type())){
                excluded++;continue;
            }
            boolean pay="SUCCESS".equals(e.rowType());
            String kind=pay?"PAYMENT":"REFUND",no=pay?e.tradeNo():e.refundNo();
            // Raw totals include duplicate rows exactly as printed (V6-08).
            if(pay){pc++;pa=pa.add(e.amount());}else{rc++;ra=ra.add(e.amount());}
            Set<String> seen=pay?seenPayments:seenRefunds;
            if(!seen.add(no)){
                duplicateCount++;
                differences.add(new Difference(kind,no,"DUPLICATE_BILL_ROW",e.amount(),null,e.status(),null,
                        "line="+e.lineNumber()));
                continue;
            }
            // Deduped totals count each payment/refund once.
            if(pay){dpc++;dpa=dpa.add(e.amount());billPaymentByTrade.put(e.tradeNo(),e.amount());}
            else{
                drc++;dra=dra.add(e.amount());
                billRefundRequestedByTrade.merge(e.tradeNo(),e.amount(),BigDecimal::add);
            }
            Local local=pay?payment(m,no):refund(m,no);
            String code=null;
            if(local==null)code="MISSING_LOCAL";
            else if(e.amount().compareTo(local.amount())!=0||!"CNY".equals(e.currency())||!"CNY".equals(local.currency()))code="AMOUNT_OR_CURRENCY_MISMATCH";
            else if(!Objects.equals(e.tradeNo(),local.tradeNo())||!Objects.equals(e.transactionId(),local.transactionId())
                    ||(!pay&&!Objects.equals(e.refundId(),local.refundId())))code="CHANNEL_ID_MISMATCH";
            else if(!"SUCCESS".equals(e.status())||!"SUCCESS".equals(local.status()))code="STATUS_REVIEW";
            if(code!=null)differences.add(new Difference(kind,no,code,e.amount(),local==null?null:local.amount(),e.status(),local==null?null:local.status(),null));
            // V6-10 (待口径): 申请退款金额 and 退款金额（到账）are checked
            // separately and only flagged for review. No settlement口径 is
            // decided here and nothing is auto-adjusted.
            if(!pay&&e.refundSettledAmount().compareTo(e.amount())!=0)
                differences.add(new Difference(kind,no,"REFUND_SETTLED_AMOUNT_REVIEW",
                        e.refundSettledAmount(),local==null?null:local.amount(),e.status(),
                        local==null?null:local.status(),
                        "requested="+e.amount().toPlainString()
                                +" settled="+e.refundSettledAmount().toPlainString()
                                +" coupon="+e.couponRefundAmount().toPlainString()));
        }
        // V6-28: cumulative requested refunds on this bill must not exceed
        // the payment they refund (bill payment if present, else local).
        for(var entry:billRefundRequestedByTrade.entrySet()){
            BigDecimal paymentAmount=billPaymentByTrade.get(entry.getKey());
            if(paymentAmount==null){
                Local local=payment(m,entry.getKey());
                if(local!=null)paymentAmount=local.amount();
            }
            if(paymentAmount!=null&&entry.getValue().compareTo(paymentAmount)>0)
                differences.add(new Difference("REFUND",entry.getKey(),"REFUND_TOTAL_EXCEEDS_PAYMENT",
                        entry.getValue(),paymentAmount,null,null,
                        "requestedTotal="+entry.getValue().toPlainString()
                                +" payment="+paymentAmount.toPlainString()));
        }
        // Day windows are Asia/Shanghai wall-clock bounds passed as string
        // literals: DATETIME comparison then cannot shift with the DB
        // session time_zone (V6-09).
        String from=date+" 00:00:00",to=date.plusDays(1)+" 00:00:00";
        for(Local p:jdbc.query("""
                SELECT p.out_trade_no,p.transaction_id,p.amount,p.currency,p.status,NULL AS refund_id,p.out_trade_no AS reference_no
                FROM payment_transaction p WHERE p.merchant_id=? AND p.payment_channel='WECHAT' AND p.status='SUCCESS'
                AND p.success_time>=? AND p.success_time<?
                """,(rs,n)->map(rs),m,from,to)){
            if(!seenPayments.contains(p.referenceNo()))differences.add(new Difference("PAYMENT",p.referenceNo(),"MISSING_BILL",null,p.amount(),null,p.status(),null));
        }
        for(Local p:jdbc.query("""
                SELECT out_trade_no,transaction_id,amount,currency,status,NULL AS refund_id,out_trade_no AS reference_no
                FROM share_payment_transaction WHERE merchant_id=? AND payment_channel='WECHAT' AND status='SUCCESS'
                AND success_time>=? AND success_time<?
                """,(rs,n)->map(rs),m,from,to)){
            if(!seenPayments.contains(p.referenceNo()))differences.add(new Difference("PAYMENT",p.referenceNo(),"MISSING_BILL",null,p.amount(),null,p.status(),null));
        }
        // Local created_at is only an approximate refund acceptance date. Do not claim a proven missing refund.
        for(Local r:jdbc.query("""
                SELECT p.out_trade_no,p.transaction_id,r.amount,p.currency,r.status,r.refund_id,r.out_refund_no AS reference_no
                FROM payment_refund r JOIN payment_transaction p ON p.id=r.payment_id AND p.merchant_id=r.merchant_id
                WHERE r.merchant_id=? AND r.status IN ('SUCCESS','PROCESSING','UNKNOWN','ABNORMAL','CREATING')
                AND r.created_at>=? AND r.created_at<?
                """,(rs,n)->map(rs),m,from,to)){
            if(!seenRefunds.contains(r.referenceNo()))differences.add(new Difference("REFUND",r.referenceNo(),"REFUND_DATE_OR_BILL_REVIEW",null,r.amount(),null,r.status(),null));
        }
        for(Local r:jdbc.query("""
                SELECT sp.out_trade_no,sp.transaction_id,sr.amount,sp.currency,sr.status,sr.refund_id,sr.out_refund_no AS reference_no
                FROM share_payment_refund sr JOIN share_payment_transaction sp ON sp.id=sr.share_payment_id AND sp.merchant_id=sr.merchant_id
                WHERE sr.merchant_id=? AND sp.payment_channel='WECHAT'
                AND sr.status IN ('SUCCESS','PROCESSING','ABNORMAL','PENDING')
                AND sr.created_at>=? AND sr.created_at<?
                """,(rs,n)->map(rs),m,from,to)){
            if(!seenRefunds.contains(r.referenceNo()))differences.add(new Difference("REFUND",r.referenceNo(),"REFUND_DATE_OR_BILL_REVIEW",null,r.amount(),null,r.status(),null));
        }
        // DUPLICATE_LOCAL_PAYMENT stays normal-only: a share order legitimately
        // has two successful payments (prepay + price top-up).
        for(String no:jdbc.query("""
                SELECT p.out_trade_no FROM payment_transaction p JOIN sales_order o ON o.id=p.order_id AND o.merchant_id=p.merchant_id
                WHERE p.merchant_id=? AND p.status='SUCCESS' AND p.success_time>=? AND p.success_time<?
                  AND (SELECT COUNT(*) FROM payment_transaction p2 WHERE p2.merchant_id=p.merchant_id AND p2.order_id=p.order_id AND p2.status='SUCCESS')>1
                """,(rs,n)->rs.getString(1),m,from,to))
            differences.add(new Difference("PAYMENT",no,"DUPLICATE_LOCAL_PAYMENT",null,null,null,"SUCCESS",null));
        return save(m,date,trigger,operatorId,attempt,hash,
                new Totals(pc,rc,pa,ra,dpc,drc,dpa,dra,duplicateCount),excluded,differences,null,null);
    }
    private Local payment(long m,String no){
        Local local=jdbc.query("""
                SELECT out_trade_no,transaction_id,amount,currency,status,NULL AS refund_id,out_trade_no AS reference_no
                FROM payment_transaction WHERE merchant_id=? AND out_trade_no=? AND payment_channel='WECHAT'
                """,rs->rs.next()?map(rs):null,m,no);
        if(local!=null)return local;
        // Share prepay/top-up rows live in their own table; mock rows are
        // not real WeChat money and never match a bill line.
        return jdbc.query("""
                SELECT out_trade_no,transaction_id,amount,currency,status,NULL AS refund_id,out_trade_no AS reference_no
                FROM share_payment_transaction WHERE merchant_id=? AND out_trade_no=? AND payment_channel='WECHAT'
                """,rs->rs.next()?map(rs):null,m,no);
    }
    private Local refund(long m,String no){
        Local local=jdbc.query("""
                SELECT p.out_trade_no,p.transaction_id,r.amount,p.currency,r.status,r.refund_id,r.out_refund_no AS reference_no
                FROM payment_refund r JOIN payment_transaction p ON p.id=r.payment_id AND p.merchant_id=r.merchant_id
                WHERE r.merchant_id=? AND r.out_refund_no=?
                """,rs->rs.next()?map(rs):null,m,no);
        if(local!=null)return local;
        return jdbc.query("""
                SELECT sp.out_trade_no,sp.transaction_id,sr.amount,sp.currency,sr.status,sr.refund_id,sr.out_refund_no AS reference_no
                FROM share_payment_refund sr JOIN share_payment_transaction sp ON sp.id=sr.share_payment_id AND sp.merchant_id=sr.merchant_id
                WHERE sr.merchant_id=? AND sr.out_refund_no=? AND sp.payment_channel='WECHAT'
                """,rs->rs.next()?map(rs):null,m,no);
    }
    private Local map(java.sql.ResultSet rs)throws java.sql.SQLException{
        return new Local(rs.getString("reference_no"),rs.getString("out_trade_no"),rs.getString("transaction_id"),
                rs.getString("refund_id"),rs.getBigDecimal("amount"),rs.getString("currency"),rs.getString("status"));
    }
    private record Totals(int paymentCount,int refundCount,BigDecimal paymentAmount,BigDecimal refundRequestedAmount,
                          int dedupedPaymentCount,int dedupedRefundCount,BigDecimal dedupedPaymentAmount,
                          BigDecimal dedupedRefundRequestedAmount,int duplicateCount){
        static final Totals ZERO=new Totals(0,0,BigDecimal.ZERO,BigDecimal.ZERO,0,0,BigDecimal.ZERO,BigDecimal.ZERO,0);
    }
    private RunView save(long m,LocalDate date,String trigger,Long operatorId,int attempt,String hash,
                         Totals t,int excluded,List<Difference> diffs,String error,String errorDetail){
        String state=error!=null?"FAILED":diffs.isEmpty()?"MATCHED":"DIFFERENCES";
        var key=new GeneratedKeyHolder();
        jdbc.update(conn->{
            var ps=conn.prepareStatement("""
                    INSERT INTO payment_reconciliation_run(merchant_id,bill_date,status,bill_sha1,payment_count,refund_count,
                    payment_amount,refund_requested_amount,difference_count,excluded_count,error_code,
                    trigger_source,operator_id,attempt_count,error_detail,
                    deduped_payment_count,deduped_refund_count,deduped_payment_amount,deduped_refund_requested_amount,duplicate_count)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """,Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1,m);ps.setObject(2,date);ps.setString(3,state);ps.setString(4,hash);
            ps.setInt(5,t.paymentCount());ps.setInt(6,t.refundCount());
            ps.setBigDecimal(7,t.paymentAmount());ps.setBigDecimal(8,t.refundRequestedAmount());
            ps.setInt(9,diffs.size());ps.setInt(10,excluded);ps.setString(11,error);
            ps.setString(12,trigger);
            if(operatorId==null)ps.setObject(13,null);else ps.setLong(13,operatorId);
            ps.setInt(14,attempt);ps.setString(15,errorDetail);
            ps.setInt(16,t.dedupedPaymentCount());ps.setInt(17,t.dedupedRefundCount());
            ps.setBigDecimal(18,t.dedupedPaymentAmount());ps.setBigDecimal(19,t.dedupedRefundRequestedAmount());
            ps.setInt(20,t.duplicateCount());
            return ps;
        },key);
        long id=Objects.requireNonNull(key.getKey()).longValue();
        jdbc.batchUpdate("""
                INSERT INTO payment_reconciliation_item(merchant_id,run_id,kind,reference_no,code,bill_amount,local_amount,bill_status,local_status,detail)
                VALUES(?,?,?,?,?,?,?,?,?,?)
                """,diffs.stream().map(d->new Object[]{m,id,d.kind(),d.referenceNo(),d.code(),d.billAmount(),d.localAmount(),d.billStatus(),d.localStatus(),d.detail()}).toList());
        return new RunView(id,date,state,hash,t.paymentCount(),t.refundCount(),t.paymentAmount(),
                t.refundRequestedAmount(),diffs.size(),excluded,error,trigger,operatorId,attempt,errorDetail,
                t.dedupedPaymentCount(),t.dedupedRefundCount(),t.dedupedPaymentAmount(),
                t.dedupedRefundRequestedAmount(),t.duplicateCount());
    }
    public List<RunView> list(long m,int limit){
        if(limit<1||limit>100)throw BusinessException.badRequest("RECON_LIMIT","查询数量无效");
        return jdbc.query("""
                SELECT id,bill_date,status,bill_sha1,payment_count,refund_count,payment_amount,refund_requested_amount,
                       difference_count,excluded_count,error_code,trigger_source,operator_id,attempt_count,error_detail,
                       deduped_payment_count,deduped_refund_count,deduped_payment_amount,deduped_refund_requested_amount,duplicate_count
                FROM payment_reconciliation_run WHERE merchant_id=? ORDER BY id DESC LIMIT ?
                """,(rs,n)->new RunView(rs.getLong(1),rs.getObject(2,LocalDate.class),rs.getString(3),rs.getString(4),
                        rs.getInt(5),rs.getInt(6),rs.getBigDecimal(7),rs.getBigDecimal(8),rs.getInt(9),rs.getInt(10),
                        rs.getString(11),rs.getString(12),rs.getObject(13)==null?null:rs.getLong(13),rs.getInt(14),
                        rs.getString(15),rs.getInt(16),rs.getInt(17),rs.getBigDecimal(18),rs.getBigDecimal(19),
                        rs.getInt(20)),m,limit);
    }
    public List<Difference> differences(long m,long id,int page,int size){
        if(page<1||page>100000||size<1||size>100)throw BusinessException.badRequest("RECON_PAGE","分页参数无效");
        if(Objects.equals(jdbc.queryForObject("SELECT COUNT(*) FROM payment_reconciliation_run WHERE merchant_id=? AND id=?",Long.class,m,id),0L))
            throw BusinessException.notFound("RECON_NOT_FOUND","对账记录不存在");
        return jdbc.query("""
                SELECT kind,reference_no,code,bill_amount,local_amount,bill_status,local_status,detail
                FROM payment_reconciliation_item WHERE merchant_id=? AND run_id=? ORDER BY id LIMIT ? OFFSET ?
                """,(rs,n)->new Difference(rs.getString(1),rs.getString(2),rs.getString(3),rs.getBigDecimal(4),rs.getBigDecimal(5),rs.getString(6),rs.getString(7),rs.getString(8)),m,id,size,(long)(page-1)*size);
    }
    private record Local(String referenceNo,String tradeNo,String transactionId,String refundId,BigDecimal amount,String currency,String status){}
    public record Difference(String kind,String referenceNo,String code,BigDecimal billAmount,BigDecimal localAmount,String billStatus,String localStatus,String detail){}
    public record RunView(long id,LocalDate billDate,String status,String billSha1,int paymentCount,int refundCount,BigDecimal paymentAmount,
                          BigDecimal refundRequestedAmount,int differenceCount,int excludedCount,String errorCode,
                          String triggerSource,Long operatorId,int attemptCount,String errorDetail,
                          int dedupedPaymentCount,int dedupedRefundCount,BigDecimal dedupedPaymentAmount,
                          BigDecimal dedupedRefundRequestedAmount,int duplicateCount){}
    public record DayState(LocalDate billDate,String state,Long latestRunId,LocalDateTime latestRunAt){}
    public record AlertView(long id,LocalDate billDate,String alertType,String status,int occurrenceCount,
                            LocalDateTime firstSeenAt,LocalDateTime lastSeenAt,LocalDateTime notifiedAt,
                            LocalDateTime resolvedAt,Long lastRunId,String detail){}
}
