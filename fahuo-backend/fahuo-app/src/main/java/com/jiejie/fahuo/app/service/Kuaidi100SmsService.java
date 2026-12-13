package com.jiejie.fahuo.app.service;

import com.jiejie.fahuo.app.logistics.Kuaidi100ElectronicWaybillClient;
import com.jiejie.fahuo.app.logistics.Kuaidi100ValueAddedClient;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * V49: Kuaidi100 SMS notifications.
 *
 * <p>Doc: http://api.kuaidi100.com/document/5f0ff8d42977d50a94e10238.html
 * (POST https://apisms.kuaidi100.com/sms/send.do, sign=MD5(key+userid)).
 * 0.04 元/条，70 字/条计费，预充值。默认关闭
 * (fahuo.logistics.kuaidi100.sms-enabled=false)；小程序里没有微信模板消息，
 * 所以短信是唯一的站外触达渠道。
 *
 * <p>Sending is outbox-based and never blocks shipping: ship() only inserts
 * a {@code logistics_provider_job} row (SMS_SHIPPED); the
 * {@link com.jiejie.fahuo.app.logistics.Kuaidi100SubscriptionOutboxWorker}
 * sends it. Dedupe is the job table's unique key
 * (merchant_id, waybill_id, job_type): one shipped SMS and one signed SMS per
 * waybill, ever. The signed SMS is only enqueued from the track callback
 * (a clean landing point: deduped by event hash, waybill already matched);
 * manual track refreshes do not trigger it.
 *
 * <p>Template variable contract (the merchant must create the templates in
 * the Kuaidi100 backend with exactly these variable names): orderNo,
 * trackingNo, carrierName, recipientName. The seller signature (≤5 字) and
 * template ids come from configuration.
 */
@Service
public class Kuaidi100SmsService {
    private static final Logger log = LoggerFactory.getLogger(Kuaidi100SmsService.class);

    private final JdbcTemplate jdbc;
    private final Kuaidi100ValueAddedClient client;
    private final boolean smsEnabled;
    private final String seller;
    private final String templateShipped;
    private final String templateSigned;

    public Kuaidi100SmsService(JdbcTemplate jdbc, Kuaidi100ValueAddedClient client,
            @Value("${fahuo.logistics.kuaidi100.sms-enabled:false}") boolean smsEnabled,
            @Value("${fahuo.logistics.kuaidi100.sms-seller:}") String seller,
            @Value("${fahuo.logistics.kuaidi100.sms-template-shipped:}") String templateShipped,
            @Value("${fahuo.logistics.kuaidi100.sms-template-signed:}") String templateSigned) {
        this.jdbc = jdbc;
        this.client = client;
        this.smsEnabled = smsEnabled;
        this.seller = seller == null ? "" : seller.trim();
        this.templateShipped = templateShipped == null ? "" : templateShipped.trim();
        this.templateSigned = templateSigned == null ? "" : templateSigned.trim();
    }

    public boolean enabled() {
        return smsEnabled && client != null && client.enabled()
                && StringUtils.hasText(seller) && seller.length() <= 5;
    }

    /** Enqueues the shipped SMS. Never throws: notification must not break shipping. */
    public void enqueueShippedSms(long merchantId, long waybillId) {
        enqueue(merchantId, waybillId, "SMS_SHIPPED");
    }

    /** Enqueues the signed SMS. Never throws. */
    public void enqueueSignedSms(long merchantId, long waybillId) {
        enqueue(merchantId, waybillId, "SMS_SIGNED");
    }

    private void enqueue(long merchantId, long waybillId, String jobType) {
        if (!smsEnabled) return;
        try {
            jdbc.update("""
                    INSERT IGNORE INTO logistics_provider_job
                    (merchant_id,waybill_id,job_type,status,next_attempt_at)
                    VALUES(?,?,?,'PENDING',NOW(3))
                    """, merchantId, waybillId, jobType);
        } catch (RuntimeException ex) {
            log.warn("Failed to enqueue {} SMS job for waybill {}", jobType, waybillId, ex);
        }
    }

    /**
     * Sends one SMS job. Called by the outbox worker. A definitive provider
     * rejection is converted to IllegalArgumentException so the worker marks
     * the job DEAD instead of retrying a misconfigured template forever;
     * network failures stay RuntimeException and are retried.
     */
    public void sendSmsJob(long merchantId, long waybillId, String jobType) {
        if (!smsEnabled) throw new IllegalStateException("快递100短信未启用");
        String template = "SMS_SIGNED".equals(jobType) ? templateSigned : templateShipped;
        if (!StringUtils.hasText(template)) {
            throw new IllegalArgumentException("快递100短信模板未配置（" + jobType + ")");
        }
        if (!StringUtils.hasText(seller) || seller.length() > 5) {
            throw new IllegalArgumentException("快递100短信商户签名未配置或超过5字");
        }
        SmsContext context = jdbc.query("""
                SELECT l.carrier_code,l.tracking_no,o.order_no,o.recipient_name_snapshot,
                       o.recipient_phone_snapshot,c.carrier_name
                FROM logistics_waybill l
                JOIN shipping_task t ON t.merchant_id=l.merchant_id AND t.id=l.task_id
                JOIN sales_order o ON o.merchant_id=t.merchant_id AND o.id=t.order_id
                JOIN logistics_carrier c ON c.carrier_code=l.carrier_code
                WHERE l.merchant_id=? AND l.id=? AND l.status='ACTIVE' AND t.status='SHIPPED'
                """, r -> r.next() ? new SmsContext(r.getString(1), r.getString(2), r.getString(3),
                r.getString(4), r.getString(5), r.getString(6)) : null, merchantId, waybillId);
        if (context == null) {
            throw new IllegalArgumentException("运单不存在、已作废或尚未发货，无法发送短信");
        }
        if (!StringUtils.hasText(context.recipientPhone())) {
            throw new IllegalArgumentException("收件人手机号缺失，无法发送短信");
        }
        Map<String, String> content = new LinkedHashMap<>();
        content.put("orderNo", context.orderNo());
        content.put("trackingNo", context.trackingNo());
        content.put("carrierName", context.carrierName() == null ? context.carrierCode() : context.carrierName());
        content.put("recipientName", context.recipientName() == null ? "" : context.recipientName());
        try {
            client.sendSms(context.recipientPhone(), seller, template, content, context.orderNo());
        } catch (Kuaidi100ElectronicWaybillClient.ProviderRejectedException rejected) {
            throw new IllegalArgumentException("快递100拒绝发送短信：" + rejected.getMessage());
        }
        log.info("Kuaidi100 SMS {} sent for order {} waybill {}", jobType, context.orderNo(), waybillId);
    }

    private record SmsContext(String carrierCode, String trackingNo, String orderNo,
                              String recipientName, String recipientPhone, String carrierName) {}
}
