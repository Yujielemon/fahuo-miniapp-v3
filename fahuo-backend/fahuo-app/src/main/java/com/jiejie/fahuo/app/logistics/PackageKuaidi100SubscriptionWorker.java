package com.jiejie.fahuo.app.logistics;

import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.system.service.OperationLogService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Set;

@Component
public class PackageKuaidi100SubscriptionWorker {
    private static final Logger log=LoggerFactory.getLogger(PackageKuaidi100SubscriptionWorker.class);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Kuaidi100LogisticsGateway gateway;
    private final OperationLogService logs;
    private final boolean enabled;

    public PackageKuaidi100SubscriptionWorker(JdbcTemplate jdbc,PlatformTransactionManager manager,
            Kuaidi100LogisticsGateway gateway,OperationLogService logs,
            @Value("${fahuo.logistics.kuaidi100.outbox-worker-enabled:true}") boolean enabled) {
        this.jdbc=jdbc;this.tx=new TransactionTemplate(manager);this.gateway=gateway;this.logs=logs;this.enabled=enabled;
    }

    public JobView retry(long merchantId,long actor,long waybillId) {
        if(gateway==null||!gateway.subscriptionEnabled())
            throw BusinessException.badRequest("KUAIDI100_SUBSCRIPTION_DISABLED","快递100轨迹订阅未启用");
        return tx.execute(status->{
            PackageWaybill state=jdbc.query("""
                    SELECT w.status,p.status FROM logistics_package_waybill w
                    JOIN logistics_package p ON p.merchant_id=w.merchant_id AND p.fulfillment_id=w.fulfillment_id AND p.id=w.package_id
                    WHERE w.merchant_id=? AND w.id=?
                    """,r->r.next()?new PackageWaybill(r.getString(1),r.getString(2)):null,merchantId,waybillId);
            if(state==null)throw BusinessException.notFound("PACKAGE_WAYBILL_NOT_FOUND","包裹运单不存在");
            if(!"ACTIVE".equals(state.waybillStatus())
                    ||!Set.of("SHIPPED","SIGNED").contains(state.packageStatus()))
                throw BusinessException.badRequest("PACKAGE_SUBSCRIPTION_SCOPE","仅已发货或已签收的有效包裹运单支持重试订阅");
            JobView job=jdbc.query("""
                    SELECT id,status,attempt_count,max_attempts FROM logistics_package_provider_job
                    WHERE merchant_id=? AND package_waybill_id=? AND job_type='TRACK_SUBSCRIBE' FOR UPDATE
                    """,r->r.next()?new JobView(r.getLong(1),r.getString(2),r.getInt(3),r.getInt(4)):null,
                    merchantId,waybillId);
            if(job==null) {
                jdbc.update("""
                        INSERT INTO logistics_package_provider_job
                        (merchant_id,package_waybill_id,job_type,status,next_attempt_at)
                        VALUES(?,?,'TRACK_SUBSCRIBE','PENDING',NOW(3))
                        """,merchantId,waybillId);
            } else if("SUCCEEDED".equals(job.status())) {
                return job;
            } else if("PENDING".equals(job.status())||"PROCESSING".equals(job.status())||"RETRY".equals(job.status())) {
                throw BusinessException.conflict("PACKAGE_SUBSCRIPTION_IN_PROGRESS","包裹轨迹订阅仍在处理中");
            } else if("DEAD".equals(job.status())) {
                jdbc.update("""
                        UPDATE logistics_package_provider_job SET status='PENDING',attempt_count=0,last_error=NULL,
                        lease_token=NULL,claimed_at=NULL,next_attempt_at=NOW(3),updated_at=NOW(3)
                        WHERE merchant_id=? AND package_waybill_id=? AND job_type='TRACK_SUBSCRIBE'
                        """,merchantId,waybillId);
            } else {
                throw BusinessException.conflict("PACKAGE_SUBSCRIPTION_STATE","当前订阅任务状态不允许重试");
            }
            jdbc.update("UPDATE logistics_package_waybill SET sync_status='PENDING' WHERE merchant_id=? AND id=? AND status='ACTIVE'",
                    merchantId,waybillId);
            logs.record(merchantId,actor,"LOGISTICS","PACKAGE_TRACK_SUBSCRIPTION_RETRY",
                    "LOGISTICS_PACKAGE_WAYBILL",waybillId,"人工重新排队包裹物流轨迹订阅",null,null);
            return jdbc.query("""
                    SELECT id,status,attempt_count,max_attempts FROM logistics_package_provider_job
                    WHERE merchant_id=? AND package_waybill_id=? AND job_type='TRACK_SUBSCRIBE'
                    """,r->r.next()?new JobView(r.getLong(1),r.getString(2),r.getInt(3),r.getInt(4)):null,
                    merchantId,waybillId);
        });
    }

    @Scheduled(fixedDelayString="${fahuo.logistics.kuaidi100.outbox-worker-ms:5000}")
    public void processDueJobs() {
        if(!enabled||gateway==null||!gateway.subscriptionEnabled())return;
        List<Job> jobs=tx.execute(status->{
            List<Job> due=jdbc.query("""
                    SELECT id,merchant_id,package_waybill_id,attempt_count,max_attempts
                    FROM logistics_package_provider_job
                    WHERE (status IN ('PENDING','RETRY') AND next_attempt_at<=NOW(3))
                       OR (status='PROCESSING' AND updated_at<=DATE_SUB(NOW(3),INTERVAL 5 MINUTE))
                    ORDER BY id LIMIT 10 FOR UPDATE SKIP LOCKED
                    """,(r,n)->new Job(r.getLong(1),r.getLong(2),r.getLong(3),r.getInt(4)+1,r.getInt(5),
                            java.util.UUID.randomUUID().toString()));
            // PROCESSING is a five-minute lease. Reclaim stale rows left behind by a
            // crashed runner; the lease token makes terminal writes from a previous
            // (reclaimed) executor match 0 rows instead of overwriting the new owner.
            for(Job job:due)jdbc.update("""
                    UPDATE logistics_package_provider_job
                    SET status='PROCESSING',attempt_count=?,lease_token=?,claimed_at=NOW(3),updated_at=NOW(3)
                    WHERE id=? AND (status IN ('PENDING','RETRY')
                       OR (status='PROCESSING' AND updated_at<=DATE_SUB(NOW(3),INTERVAL 5 MINUTE)))
                    """,job.attempt(),job.leaseToken(),job.id());
            return due;
        });
        if(jobs==null||jobs.isEmpty())return;
        for(Job job:jobs)process(job);
    }

    private void process(Job job) {
        try {
            Subscription subscription=jdbc.query("""
                    SELECT w.carrier_code,w.tracking_no,o.recipient_phone_snapshot,o.order_no,p.package_no
                    FROM logistics_package_waybill w
                    JOIN logistics_package p ON p.merchant_id=w.merchant_id AND p.fulfillment_id=w.fulfillment_id AND p.id=w.package_id
                    JOIN order_fulfillment f ON f.merchant_id=p.merchant_id AND f.id=p.fulfillment_id
                    JOIN sales_order o ON o.merchant_id=f.merchant_id AND o.id=f.order_id
                    WHERE w.merchant_id=? AND w.id=? AND w.status='ACTIVE' AND p.status IN ('SHIPPED','SIGNED')
                    """,r->r.next()?new Subscription(r.getString(1),r.getString(2),r.getString(3),
                            r.getString(4),r.getString(5)):null,
                    job.merchantId(),job.waybillId());
            if(subscription==null) {
                finish(job,"DEAD","包裹运单不存在、已作废或尚未发货");
                log.error("package subscription job {} DEAD waybillId={}: waybill missing/void/unshipped",
                        job.id(),job.waybillId());
                return;
            }
            gateway.subscribe(subscription.carrierCode(),subscription.trackingNo(),subscription.recipientPhone(),null);
            finish(job,"SUCCEEDED",null);
            log.info("[{}/{}] package track subscription succeeded jobId={} waybillId={} carrier={} trackingNo={} attempt={}",
                    subscription.orderNo(),subscription.packageNo(),job.id(),job.waybillId(),
                    subscription.carrierCode(),subscription.trackingNo(),job.attempt());
        } catch(IllegalArgumentException ex) {
            finish(job,"DEAD",sanitize(ex.getMessage()));
            log.error("package subscription job {} DEAD waybillId={} permanent error",job.id(),job.waybillId(),ex);
        } catch(RuntimeException ex) {
            String message=sanitize(ex.getMessage());
            if(job.attempt()>=job.maxAttempts()) {
                finish(job,"DEAD",message);
                log.error("package subscription job {} DEAD waybillId={} exhausted {} attempts",
                        job.id(),job.waybillId(),job.attempt(),ex);
            } else {
                long delay=Math.min(3600L,15L<<Math.min(8,Math.max(0,job.attempt()-1)));
                Integer changed=tx.execute(status->jdbc.update("""
                        UPDATE logistics_package_provider_job SET status='RETRY',last_error=?,
                        lease_token=NULL,next_attempt_at=DATE_ADD(NOW(3),INTERVAL ? SECOND),updated_at=NOW(3)
                        WHERE id=? AND status='PROCESSING' AND lease_token=?
                        """,message,delay,job.id(),job.leaseToken()));
                if(changed==null||changed!=1)
                    log.warn("package subscription job {} retry write skipped: lease lost waybillId={}",
                            job.id(),job.waybillId());
                else
                    log.warn("package subscription job {} will retry in {} seconds waybillId={} attempt={}",
                            job.id(),delay,job.waybillId(),job.attempt());
            }
        }
    }

    private void finish(Job job,String state,String error) {
        tx.executeWithoutResult(status->{
            int changed=jdbc.update("""
                    UPDATE logistics_package_provider_job
                    SET status=?,last_error=?,lease_token=NULL,updated_at=NOW(3)
                    WHERE id=? AND status='PROCESSING' AND lease_token=?
                    """,state,error,job.id(),job.leaseToken());
            if(changed!=1) {
                log.warn("package subscription job {} finish {} skipped: lease lost waybillId={}",
                        job.id(),state,job.waybillId());
                return;
            }
            if("DEAD".equals(state)||"SUCCEEDED".equals(state)) {
                jdbc.update("""
                        UPDATE logistics_package_waybill w
                        JOIN logistics_package_provider_job j ON j.merchant_id=w.merchant_id
                          AND j.package_waybill_id=w.id
                        SET w.sync_status=CASE WHEN w.sync_status='SUCCESS' THEN 'SUCCESS'
                          WHEN ?='DEAD' THEN 'FAILED' ELSE 'PENDING' END
                        WHERE j.id=? AND w.status='ACTIVE'
                        """,state,job.id());
            }
        });
    }

    private static String sanitize(String value) {
        if(value==null||value.isBlank())return "包裹物流订阅请求失败";
        String safe=value.replaceAll("[\\r\\n\\t]+"," ").trim();
        return safe.length()>200?safe.substring(0,200):safe;
    }

    private record Job(long id,long merchantId,long waybillId,int attempt,int maxAttempts,String leaseToken) {}
    private record PackageWaybill(String waybillStatus,String packageStatus) {}
    private record Subscription(String carrierCode,String trackingNo,String recipientPhone,String orderNo,String packageNo) {}
    public record JobView(long id,String status,int attemptCount,int maxAttempts) {}
}
