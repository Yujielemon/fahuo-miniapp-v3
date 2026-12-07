package com.jiejie.fahuo.app.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.wechat.WechatLogisticsGateway;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.exception.BusinessException;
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
    private final ObjectMapper json = new ObjectMapper();

    public ConsumerLogisticsService(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(manager);
    }

    public SyncResult refresh(ConsumerPrincipal principal, String orderNo,
                              WechatLogisticsGateway gateway, String merchantCode) {
        if (principal == null || principal.customerId() < 1 || principal.merchantId() < 1) {
            throw BusinessException.unauthorized("CONSUMER_AUTH_REQUIRED", "请先登录");
        }
        if (orderNo == null || !orderNo.matches("[A-Za-z0-9._:-]{1,32}")) {
            throw BusinessException.badRequest("LOGISTICS_ORDER_INVALID", "订单编号无效");
        }
        if (gateway == null || !gateway.enabled()) {
            throw BusinessException.conflict("LOGISTICS_SYNC_DISABLED", "商家暂未启用微信物流自动查询");
        }

        String key = UUID.randomUUID().toString();
        SyncInput input = tx.execute(status -> {
            SyncInput found = jdbc.query("""
                SELECT l.id,l.provider_order_no,c.wx_openid,l.carrier_code,l.tracking_no
                FROM sales_order o
                JOIN shipping_task t ON t.merchant_id=o.merchant_id AND t.order_id=o.id
                JOIN logistics_waybill l ON l.merchant_id=t.merchant_id AND l.task_id=t.id
                JOIN customer c ON c.merchant_id=o.merchant_id AND c.id=o.customer_id
                JOIN sys_merchant m ON m.id=o.merchant_id
                WHERE o.merchant_id=? AND o.customer_id=? AND o.order_no=?
                  AND o.order_status='SHIPPED' AND o.fulfillment_status='SHIPPED'
                  AND t.status='SHIPPED' AND l.provider='WECHAT' AND l.status='ACTIVE'
                  AND l.carrier_code=t.carrier_code AND l.tracking_no=t.tracking_no
                  AND c.status=1 AND m.status=1 AND m.merchant_code=?
                """, rs -> rs.next() ? new SyncInput(rs.getLong(1),rs.getString(2),rs.getString(3),
                    rs.getString(4),rs.getString(5)) : null,
                principal.merchantId(), principal.customerId(), orderNo, merchantCode);
            if (found == null || found.openid() == null || found.openid().isBlank()) {
                throw BusinessException.notFound("LOGISTICS_NOT_FOUND", "该订单暂无可自动查询的微信物流运单");
            }
            int changed = jdbc.update("""
                UPDATE logistics_waybill SET sync_at=NOW(3),sync_key=?,sync_status='QUERYING'
                WHERE merchant_id=? AND id=? AND status='ACTIVE'
                  AND (sync_at IS NULL OR sync_at<DATE_SUB(NOW(3),INTERVAL 60 SECOND))
                """, key, principal.merchantId(), found.waybillId());
            if (changed != 1) {
                throw BusinessException.conflict("LOGISTICS_SYNC_LIMIT", "物流查询间隔至少60秒，请稍后再试");
            }
            return found;
        });

        try {
            List<WechatLogisticsGateway.Track> tracks = gateway.path(
                input.providerOrderNo(), input.openid(), input.carrierCode(), input.trackingNo());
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
            return new SyncResult(saved != null && saved == 1 ? "SUCCESS" : "SUPERSEDED",
                saved != null && saved == 1 ? tracks.size() : 0);
        } catch (Exception exception) {
            tx.execute(status -> jdbc.update("""
                UPDATE logistics_waybill SET sync_status='FAILED'
                WHERE merchant_id=? AND id=? AND sync_key=?
                """, principal.merchantId(), input.waybillId(), key));
            return new SyncResult("FAILED", 0);
        }
    }

    private record SyncInput(long waybillId, String providerOrderNo, String openid,
                             String carrierCode, String trackingNo) {}
    public record SyncResult(String syncStatus, int trackCount) {}
}
