package com.jiejie.fahuo.app.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsGateway;
import com.jiejie.fahuo.app.logistics.Kuaidi100ValueAddedClient;
import com.jiejie.fahuo.app.service.Kuaidi100ValueAddedService;
import com.jiejie.fahuo.app.wechat.WechatLogisticsGateway;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

@Service
public class ConsumerLogisticsService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Kuaidi100ValueAddedService valueAdded;
    private final AdminAftersaleService aftersale;
    private final ObjectMapper json = new ObjectMapper();
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(ConsumerLogisticsService.class);

    public ConsumerLogisticsService(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this(jdbc, manager, null, null);
    }

    public ConsumerLogisticsService(JdbcTemplate jdbc, PlatformTransactionManager manager,
            Kuaidi100ValueAddedService valueAdded) {
        this(jdbc, manager, valueAdded, null);
    }

    @Autowired
    public ConsumerLogisticsService(JdbcTemplate jdbc, PlatformTransactionManager manager,
            Kuaidi100ValueAddedService valueAdded, AdminAftersaleService aftersale) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(manager);
        this.valueAdded = valueAdded;
        this.aftersale = aftersale;
    }

    public SyncResult refresh(ConsumerPrincipal principal, String orderNo,
                              WechatLogisticsGateway gateway, String merchantCode) {
        return refresh(principal, orderNo, gateway, null, merchantCode);
    }

    public SyncResult refresh(ConsumerPrincipal principal, String orderNo,
                              WechatLogisticsGateway wechatGateway,
                              Kuaidi100LogisticsGateway kuaidi100,
                              String merchantCode) {
        if (principal == null || principal.customerId() < 1 || principal.merchantId() < 1) {
            throw BusinessException.unauthorized("CONSUMER_AUTH_REQUIRED", "请先登录");
        }
        if (orderNo == null || !orderNo.matches("[A-Za-z0-9._:-]{1,32}")) {
            throw BusinessException.badRequest("LOGISTICS_ORDER_INVALID", "订单编号无效");
        }
        boolean wechatEnabled = wechatGateway != null && wechatGateway.enabled();
        boolean kuaidiEnabled = kuaidi100 != null && kuaidi100.enabled();
        if (!wechatEnabled && !kuaidiEnabled) {
            throw BusinessException.conflict("LOGISTICS_SYNC_DISABLED", "商家暂未启用物流自动查询");
        }

        String key = UUID.randomUUID().toString();
        SyncInput input = tx.execute(status -> {
            ShippedRow row = jdbc.query("""
                SELECT t.id,t.carrier_code,t.tracking_no,t.shipped_by,
                       o.recipient_phone_snapshot,c.wx_openid,
                       l.id,l.provider,l.provider_order_no
                FROM sales_order o
                JOIN shipping_task t ON t.merchant_id=o.merchant_id AND t.order_id=o.id
                JOIN customer c ON c.merchant_id=o.merchant_id AND c.id=o.customer_id
                JOIN sys_merchant m ON m.id=o.merchant_id
                LEFT JOIN logistics_waybill l ON l.merchant_id=t.merchant_id AND l.task_id=t.id
                    AND l.status='ACTIVE' AND l.carrier_code=t.carrier_code AND l.tracking_no=t.tracking_no
                WHERE o.merchant_id=? AND o.customer_id=? AND o.order_no=?
                  AND o.order_status='SHIPPED' AND o.fulfillment_status='SHIPPED'
                  AND t.status='SHIPPED' AND c.status=1 AND m.status=1 AND m.merchant_code=?
                """, rs -> rs.next() ? new ShippedRow(
                    rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4),
                    rs.getString(5), rs.getString(6),
                    rs.getObject(7, Long.class), rs.getString(8), rs.getString(9)) : null,
                principal.merchantId(), principal.customerId(), orderNo, merchantCode);
            if (row == null) {
                throw BusinessException.notFound("LOGISTICS_NOT_FOUND", "该订单暂无已发货物流信息");
            }

            boolean useWechat = wechatEnabled
                    && row.waybillId() != null
                    && "WECHAT".equals(row.provider())
                    && row.openid() != null && !row.openid().isBlank();
            if (!useWechat && !kuaidiEnabled) {
                throw BusinessException.notFound("LOGISTICS_NOT_FOUND", "该订单暂无可自动查询的微信物流运单");
            }

            long waybillId;
            if (row.waybillId() != null) {
                waybillId = row.waybillId();
            } else {
                jdbc.update("""
                    INSERT IGNORE INTO logistics_waybill
                        (merchant_id, task_id, provider, provider_order_no, carrier_code, tracking_no, status, created_by)
                    VALUES (?, ?, 'EXTERNAL', ?, ?, ?, 'ACTIVE', ?)
                    """, principal.merchantId(), row.taskId(), orderNo,
                        row.carrierCode(), row.trackingNo(), row.shippedBy());
                Long ensuredId = jdbc.query("""
                    SELECT id FROM logistics_waybill
                    WHERE merchant_id=? AND task_id=? AND status='ACTIVE'
                      AND carrier_code=? AND tracking_no=?
                    """, rs -> rs.next() ? rs.getLong(1) : null,
                    principal.merchantId(), row.taskId(), row.carrierCode(), row.trackingNo());
                if (ensuredId == null) {
                    throw BusinessException.conflict("LOGISTICS_NOT_FOUND", "无法定位有效运单记录");
                }
                waybillId = ensuredId;
            }

            int changed = jdbc.update("""
                UPDATE logistics_waybill SET sync_at=NOW(3),sync_key=?,sync_status='QUERYING'
                WHERE merchant_id=? AND id=? AND status='ACTIVE'
                  AND (sync_at IS NULL OR sync_at<DATE_SUB(NOW(3),INTERVAL 60 SECOND))
                """, key, principal.merchantId(), waybillId);
            if (changed != 1) {
                throw BusinessException.conflict("LOGISTICS_SYNC_LIMIT", "物流查询间隔至少60秒，请稍后再试");
            }
            return new SyncInput(waybillId, row.providerOrderNo(), row.openid(),
                    row.carrierCode(), row.trackingNo(), row.recipientPhone(), useWechat);
        });

        try {
            // Persisted carrier codes use the canonical Kuaidi100 dictionary
            // (for example, "shunfeng"). WeChat logistics expects its own
            // delivery_id (for example, "SF"), matching AdminLogisticsService.
            String wechatCarrier = input.carrierCode();
            if (input.useWechat()) {
                try {
                    wechatCarrier = com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsHttpClient
                            .fromKuaidi100Code(input.carrierCode());
                } catch (IllegalArgumentException ignored) {
                    // Keep historical WeChat waybill codes that predate canonicalization.
                }
            }
            List<WechatLogisticsGateway.Track> tracks = input.useWechat()
                    ? wechatGateway.path(input.providerOrderNo(), input.openid(), wechatCarrier, input.trackingNo())
                    : kuaidi100.query(input.carrierCode(), input.trackingNo(), input.recipientPhone());
            if (tracks == null || tracks.size() > 200 || tracks.stream().anyMatch(track ->
                    track == null || track.time() <= 0 || track.type() < 0 ||
                    track.description() == null || track.description().length() > 120)) {
                throw new IllegalStateException("物流轨迹响应无效");
            }
            String trackJson = json.writeValueAsString(tracks);
            Integer saved = tx.execute(status -> jdbc.update("""
                UPDATE logistics_waybill SET sync_status='SUCCESS',track_json=?,track_at=NOW(3)
                WHERE merchant_id=? AND id=? AND sync_key=?
                """, trackJson, principal.merchantId(), input.waybillId(), key));
            // V51 P1 refusal detection on the consumer refresh path too.
            if (aftersale != null && saved != null && saved == 1
                    && AdminLogisticsService.isRefusal(tracks)) {
                try {
                    Long orderId = jdbc.query("""
                            SELECT t.order_id FROM logistics_waybill w
                            JOIN shipping_task t ON t.merchant_id=w.merchant_id AND t.id=w.task_id
                            WHERE w.merchant_id=? AND w.id=?
                            """, r -> r.next() ? r.getLong(1) : null,
                            principal.merchantId(), input.waybillId());
                    if (orderId != null) {
                        Long caseId = aftersale.createSystemReturnCase(principal.merchantId(),
                                orderId, "REFUSAL", input.carrierCode(), input.trackingNo(),
                                "消费者拒收，退回验收后退款（扣寄出运费）");
                        log.info("[{}] refusal linked aftersale caseId={}", orderNo, caseId);
                    }
                } catch (RuntimeException ex) {
                    log.error("[{}] refusal aftersale linkage failed", orderNo, ex);
                }
            }
            // V49: best-effort ETA + map nodes on the refresh response. Both
            // are billed per provider call (map track is 30-minute cached), so
            // a failure here never fails the refresh itself.
            Kuaidi100ValueAddedService.EtaView eta = null;
            List<Kuaidi100ValueAddedClient.MapNode> mapNodes = null;
            if (valueAdded != null && saved != null && saved == 1) {
                try {
                    eta = valueAdded.estimateArrival(principal.merchantId(), input.waybillId());
                } catch (Exception ignored) {
                    // ETA is a display hint only; the refreshed tracks stand.
                }
                try {
                    mapNodes = valueAdded.mapTrack(principal.merchantId(), input.waybillId()).nodes();
                } catch (Exception ignored) {
                    // Map nodes are a display hint only.
                }
            }
            return new SyncResult(saved != null && saved == 1 ? "SUCCESS" : "SUPERSEDED",
                saved != null && saved == 1 ? tracks.size() : 0, eta, mapNodes);
        } catch (Exception exception) {
            tx.execute(status -> jdbc.update("""
                UPDATE logistics_waybill SET sync_status='FAILED'
                WHERE merchant_id=? AND id=? AND sync_key=?
                """, principal.merchantId(), input.waybillId(), key));
            return new SyncResult("FAILED", 0);
        }
    }

    private record ShippedRow(long taskId, String carrierCode, String trackingNo, long shippedBy,
                              String recipientPhone, String openid,
                              Long waybillId, String provider, String providerOrderNo) {}

    private record SyncInput(long waybillId, String providerOrderNo, String openid,
                             String carrierCode, String trackingNo, String recipientPhone, boolean useWechat) {}

    public record SyncResult(String syncStatus, int trackCount,
                             Kuaidi100ValueAddedService.EtaView eta,
                             List<Kuaidi100ValueAddedClient.MapNode> mapNodes) {
        public SyncResult(String syncStatus, int trackCount) {
            this(syncStatus, trackCount, null, null);
        }
    }
}
