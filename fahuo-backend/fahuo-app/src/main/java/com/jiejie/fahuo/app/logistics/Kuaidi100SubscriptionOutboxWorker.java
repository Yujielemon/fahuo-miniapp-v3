package com.jiejie.fahuo.app.logistics;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

@Component
public class Kuaidi100SubscriptionOutboxWorker {
    private static final Logger log=LoggerFactory.getLogger(Kuaidi100SubscriptionOutboxWorker.class);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Kuaidi100LogisticsGateway gateway;
    private final boolean workerEnabled;

    public Kuaidi100SubscriptionOutboxWorker(JdbcTemplate jdbc,PlatformTransactionManager manager,
            Kuaidi100LogisticsGateway gateway,
            @Value("${fahuo.logistics.kuaidi100.outbox-worker-enabled:true}") boolean workerEnabled) {
        this.jdbc=jdbc;this.tx=new TransactionTemplate(manager);this.gateway=gateway;this.workerEnabled=workerEnabled;
    }

    @Scheduled(fixedDelayString="${fahuo.logistics.kuaidi100.outbox-worker-ms:5000}")
    public void processDueJobs() {
        if(!workerEnabled||gateway==null||!gateway.subscriptionEnabled())return;
        List<Job> jobs=tx.execute(status -> {
            List<Job> due=jdbc.query("""
                    SELECT id,merchant_id,waybill_id,attempt_count,max_attempts
                    FROM logistics_provider_job
                    WHERE status IN ('PENDING','RETRY') AND next_attempt_at<=NOW(3)
                    ORDER BY id LIMIT 20 FOR UPDATE SKIP LOCKED
                    """,(r,n)->new Job(r.getLong(1),r.getLong(2),r.getLong(3),r.getInt(4)+1,r.getInt(5)));
            for(Job job:due)jdbc.update("""
                    UPDATE logistics_provider_job SET status='PROCESSING',attempt_count=?,updated_at=NOW(3)
                    WHERE id=? AND status IN ('PENDING','RETRY')
                    """,job.attempt(),job.id());
            return due;
        });
        if(jobs==null||jobs.isEmpty())return;
        for(Job job:jobs)process(job);
    }

    private void process(Job job) {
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

    private record Job(long id,long merchantId,long waybillId,int attempt,int maxAttempts) {}
    private record Subscription(String carrierCode,String trackingNo,String recipientPhone) {}
}
