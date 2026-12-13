package com.jiejie.fahuo.app.logistics;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.jiejie.fahuo.app.service.Kuaidi100SmsService;
import com.jiejie.fahuo.system.service.OperationLogService;
import com.jiejie.fahuo.common.exception.BusinessException;

import java.util.List;

@Component
public class Kuaidi100SubscriptionOutboxWorker {
    private static final Logger log=LoggerFactory.getLogger(Kuaidi100SubscriptionOutboxWorker.class);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Kuaidi100LogisticsGateway gateway;
    private final boolean workerEnabled;
    private final int stuckProcessingMinutes;
    private final OperationLogService logs;
    private final Kuaidi100SmsService smsService;

    public Kuaidi100SubscriptionOutboxWorker(JdbcTemplate jdbc,PlatformTransactionManager manager,
            Kuaidi100LogisticsGateway gateway,OperationLogService logs,
            @Value("${fahuo.logistics.kuaidi100.outbox-worker-enabled:true}") boolean workerEnabled) {
        this(jdbc,manager,gateway,logs,workerEnabled,10,null);
    }

    public Kuaidi100SubscriptionOutboxWorker(JdbcTemplate jdbc,PlatformTransactionManager manager,
            Kuaidi100LogisticsGateway gateway,OperationLogService logs,
            @Value("${fahuo.logistics.kuaidi100.outbox-worker-enabled:true}") boolean workerEnabled,
            @Value("${fahuo.logistics.kuaidi100.outbox-stuck-processing-minutes:10}") int stuckProcessingMinutes) {
        this(jdbc,manager,gateway,logs,workerEnabled,stuckProcessingMinutes,null);
    }

    public Kuaidi100SubscriptionOutboxWorker(JdbcTemplate jdbc,PlatformTransactionManager manager,
            Kuaidi100LogisticsGateway gateway,OperationLogService logs,
            @Value("${fahuo.logistics.kuaidi100.outbox-worker-enabled:true}") boolean workerEnabled,
            Kuaidi100SmsService smsService) {
        this(jdbc,manager,gateway,logs,workerEnabled,10,smsService);
    }

    @Autowired
    public Kuaidi100SubscriptionOutboxWorker(JdbcTemplate jdbc,PlatformTransactionManager manager,
            Kuaidi100LogisticsGateway gateway,OperationLogService logs,
            @Value("${fahuo.logistics.kuaidi100.outbox-worker-enabled:true}") boolean workerEnabled,
            @Value("${fahuo.logistics.kuaidi100.outbox-stuck-processing-minutes:10}") int stuckProcessingMinutes,
            Kuaidi100SmsService smsService) {
        this.jdbc=jdbc;this.tx=new TransactionTemplate(manager);this.gateway=gateway;this.logs=logs;this.workerEnabled=workerEnabled;
        this.stuckProcessingMinutes=Math.max(1,stuckProcessingMinutes);this.smsService=smsService;
    }

    public JobView retry(long merchantId,long actor,long waybillId) {
        if(gateway==null||!gateway.subscriptionEnabled())
            throw BusinessException.badRequest("KUAIDI100_SUBSCRIPTION_DISABLED","快递100轨迹订阅未启用");
        return tx.execute(status -> {
            WaybillState waybill=jdbc.query("""
                    SELECT l.provider,l.status,t.status
                    FROM logistics_waybill l
                    JOIN shipping_task t ON t.merchant_id=l.merchant_id AND t.id=l.task_id
                    WHERE l.merchant_id=? AND l.id=? FOR UPDATE
                    """,r->r.next()?new WaybillState(r.getString(1),r.getString(2),r.getString(3)):null,
                    merchantId,waybillId);
            if(waybill==null)throw BusinessException.notFound("LOGISTICS_NOT_FOUND","物流运单不存在");
            if("WECHAT".equals(waybill.provider())||!"ACTIVE".equals(waybill.waybillStatus())||!"SHIPPED".equals(waybill.taskStatus()))
                throw BusinessException.badRequest("KUAIDI100_SUBSCRIPTION_SCOPE","仅已发货的外部/Kuaidi100有效运单支持重试订阅");
            JobView job=jdbc.query("""
                    SELECT id,status,attempt_count,max_attempts FROM logistics_provider_job
                    WHERE merchant_id=? AND waybill_id=? AND job_type='TRACK_SUBSCRIBE' FOR UPDATE
                    """,r->r.next()?new JobView(r.getLong(1),r.getString(2),r.getInt(3),r.getInt(4)):null,
                    merchantId,waybillId);
            if(job==null) {
                jdbc.update("""
                        INSERT INTO logistics_provider_job(merchant_id,waybill_id,job_type,status,next_attempt_at)
                        VALUES(?,?,'TRACK_SUBSCRIBE','PENDING',NOW(3))
                        """,merchantId,waybillId);
            } else if("SUCCEEDED".equals(job.status())) {
                return job;
            } else if("PENDING".equals(job.status())||"PROCESSING".equals(job.status())||"RETRY".equals(job.status())) {
                throw BusinessException.conflict("KUAIDI100_SUBSCRIPTION_IN_PROGRESS","轨迹订阅任务仍在处理中，请勿重复提交");
            } else if("DEAD".equals(job.status())) {
                jdbc.update("""
                        UPDATE logistics_provider_job SET status='PENDING',attempt_count=0,last_error=NULL,
                        next_attempt_at=NOW(3),updated_at=NOW(3)
                        WHERE merchant_id=? AND waybill_id=? AND job_type='TRACK_SUBSCRIBE'
                        """,merchantId,waybillId);
            } else {
                throw BusinessException.conflict("KUAIDI100_SUBSCRIPTION_STATE","当前订阅任务状态不允许重试");
            }
            logs.record(merchantId,actor,"LOGISTICS","TRACK_SUBSCRIPTION_RETRY","WAYBILL",waybillId,
                    "人工重新排队快递100轨迹订阅",null,null);
            return jdbc.query("""
                    SELECT id,status,attempt_count,max_attempts FROM logistics_provider_job
                    WHERE merchant_id=? AND waybill_id=? AND job_type='TRACK_SUBSCRIBE'
                    """,r->r.next()?new JobView(r.getLong(1),r.getString(2),r.getInt(3),r.getInt(4)):null,
                    merchantId,waybillId);
        });
    }

    @Scheduled(fixedDelayString="${fahuo.logistics.kuaidi100.outbox-worker-ms:5000}")
    public void processDueJobs() {
        if(!workerEnabled)return;
        boolean canSubscribe=gateway!=null&&gateway.subscriptionEnabled();
        boolean canSms=smsService!=null&&smsService.enabled();
        if(!canSubscribe&&!canSms)return;
        List<Job> jobs=tx.execute(status -> {
            // V47 crash recovery: a worker that dies between claiming a job
            // (PROCESSING) and finishing it leaves the row stuck forever, because
            // only PENDING/RETRY rows are picked up. Reclaim rows that have been
            // PROCESSING longer than the configured threshold back to RETRY so the
            // next run retries them; attempt_count is kept so max_attempts still bounds
            // total tries. Subscribe is idempotent for the same carrier/tracking, so
            // a job reclaimed while the crashed worker was actually still alive is safe.
            // Default threshold is 10 minutes (fahuo.logistics.kuaidi100.outbox-stuck-processing-minutes).
            int reclaimed=jdbc.update("""
                    UPDATE logistics_provider_job
                    SET status='RETRY',last_error='订阅处理超时未完成，已回收重试',
                        next_attempt_at=NOW(3),updated_at=NOW(3)
                    WHERE status='PROCESSING'
                      AND updated_at<DATE_SUB(NOW(3),INTERVAL ? MINUTE)
                    """,stuckProcessingMinutes);
            if(reclaimed>0)log.warn("Reclaimed {} stuck Kuaidi100 subscription jobs to RETRY",reclaimed);
            List<Job> due=jdbc.query("""
                    SELECT id,merchant_id,waybill_id,job_type,attempt_count,max_attempts
                    FROM logistics_provider_job
                    WHERE status IN ('PENDING','RETRY') AND next_attempt_at<=NOW(3)
                    ORDER BY id LIMIT 20 FOR UPDATE SKIP LOCKED
                    """,(r,n)->new Job(r.getLong(1),r.getLong(2),r.getLong(3),r.getString(4),r.getInt(5)+1,r.getInt(6)));
            // Only claim jobs this worker can actually process right now; a
            // TRACK_SUBSCRIBE job waits when the subscription is disabled,
            // and an SMS job waits when SMS is disabled.
            List<Job> claimable=due.stream().filter(job ->
                    ("TRACK_SUBSCRIBE".equals(job.jobType())&&canSubscribe)
                    || (("SMS_SHIPPED".equals(job.jobType())||"SMS_SIGNED".equals(job.jobType()))&&canSms))
                    .toList();
            for(Job job:claimable)jdbc.update("""
                    UPDATE logistics_provider_job SET status='PROCESSING',attempt_count=?,updated_at=NOW(3)
                    WHERE id=? AND status IN ('PENDING','RETRY')
                    """,job.attempt(),job.id());
            return claimable;
        });
        if(jobs==null||jobs.isEmpty())return;
        for(Job job:jobs)process(job);
    }

    private void process(Job job) {
        if("SMS_SHIPPED".equals(job.jobType())||"SMS_SIGNED".equals(job.jobType())) {
            processSms(job);
            return;
        }
        if(!"TRACK_SUBSCRIBE".equals(job.jobType())) {
            finish(job.id(),"DEAD","未知任务类型："+job.jobType());
            return;
        }
        try {
            Subscription subscription=jdbc.query("""
                    SELECT l.carrier_code,l.tracking_no,o.recipient_phone_snapshot
                    FROM logistics_waybill l
                    JOIN shipping_task t ON t.merchant_id=l.merchant_id AND t.id=l.task_id
                    JOIN sales_order o ON o.merchant_id=t.merchant_id AND o.id=t.order_id
                    WHERE l.merchant_id=? AND l.id=? AND l.status='ACTIVE' AND t.status='SHIPPED'
                    """,r->r.next()?new Subscription(r.getString(1),r.getString(2),r.getString(3)):null,
                    job.merchantId(),job.waybillId());
            if(subscription==null) {
                finish(job.id(),"DEAD","运单不存在、已作废或尚未发货");
                return;
            }
            gateway.subscribe(subscription.carrierCode(),subscription.trackingNo(),subscription.recipientPhone(),null);
            finish(job.id(),"SUCCEEDED",null);
        } catch(IllegalArgumentException ex) {
            String message=sanitize(ex.getMessage());
            finish(job.id(),"DEAD",message);
            log.error("Kuaidi100 subscription job {} has a permanent input/configuration error",job.id(),ex);
        } catch(RuntimeException ex) {
            String message=sanitize(ex.getMessage());
            if(job.attempt()>=job.maxAttempts()) {
                finish(job.id(),"DEAD",message);
                log.error("Kuaidi100 subscription job {} exhausted retries",job.id(),ex);
            } else {
                long delaySeconds=Math.min(3600L,15L << Math.min(8,Math.max(0,job.attempt()-1)));
                tx.executeWithoutResult(status -> jdbc.update("""
                        UPDATE logistics_provider_job SET status='RETRY',last_error=?,
                        next_attempt_at=DATE_ADD(NOW(3),INTERVAL ? SECOND),updated_at=NOW(3)
                        WHERE id=? AND status='PROCESSING'
                        """,message,delaySeconds,job.id()));
                log.warn("Kuaidi100 subscription job {} will retry in {} seconds",job.id(),delaySeconds);
            }
        }
    }

    /**
     * V49: sends an SMS outbox job. A definitive configuration/provider
     * rejection is permanent (DEAD); network failures retry with the same
     * backoff as subscription jobs.
     */
    private void processSms(Job job) {
        try {
            if(smsService==null) {
                finish(job.id(),"DEAD","短信服务未配置");
                return;
            }
            smsService.sendSmsJob(job.merchantId(),job.waybillId(),job.jobType());
            finish(job.id(),"SUCCEEDED",null);
        } catch(IllegalArgumentException ex) {
            String message=sanitize(ex.getMessage());
            finish(job.id(),"DEAD",message);
            log.error("Kuaidi100 SMS job {} has a permanent input/configuration error",job.id(),ex);
        } catch(RuntimeException ex) {
            String message=sanitize(ex.getMessage());
            if(job.attempt()>=job.maxAttempts()) {
                finish(job.id(),"DEAD",message);
                log.error("Kuaidi100 SMS job {} exhausted retries",job.id(),ex);
            } else {
                long delaySeconds=Math.min(3600L,15L << Math.min(8,Math.max(0,job.attempt()-1)));
                tx.executeWithoutResult(status -> jdbc.update("""
                        UPDATE logistics_provider_job SET status='RETRY',last_error=?,
                        next_attempt_at=DATE_ADD(NOW(3),INTERVAL ? SECOND),updated_at=NOW(3)
                        WHERE id=? AND status='PROCESSING'
                        """,message,delaySeconds,job.id()));
                log.warn("Kuaidi100 SMS job {} will retry in {} seconds",job.id(),delaySeconds);
            }
        }
    }

    private void finish(long id,String state,String error) {
        tx.executeWithoutResult(status -> jdbc.update("""
                UPDATE logistics_provider_job SET status=?,last_error=?,updated_at=NOW(3)
                WHERE id=? AND status='PROCESSING'
                """,state,error,id));
    }

    private static String sanitize(String value) {
        if(value==null||value.isBlank())return "物流订阅请求失败";
        String safe=value.replaceAll("[\\r\\n\\t]+"," ").trim();
        return safe.length()>200?safe.substring(0,200):safe;
    }

    private record Job(long id,long merchantId,long waybillId,String jobType,int attempt,int maxAttempts) {}
    private record Subscription(String carrierCode,String trackingNo,String recipientPhone) {}
    private record WaybillState(String provider,String waybillStatus,String taskStatus) {}
    public record JobView(long id,String status,int attemptCount,int maxAttempts) {}
}
