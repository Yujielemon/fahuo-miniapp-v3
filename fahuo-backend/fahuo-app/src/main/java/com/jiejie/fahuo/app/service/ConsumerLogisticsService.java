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
import java.util.Objects;
import java.util.UUID;

@Service
public class ConsumerLogisticsService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Kuaidi100ValueAddedService valueAdded;
    private final AdminAftersaleService aftersale;
    private final PackageWaybillService packageWaybills;
    private final ObjectMapper json = new ObjectMapper();
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(ConsumerLogisticsService.class);

    public ConsumerLogisticsService(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this(jdbc, manager, null, null, null);
    }

    public ConsumerLogisticsService(JdbcTemplate jdbc, PlatformTransactionManager manager,
            Kuaidi100ValueAddedService valueAdded) {
        this(jdbc, manager, valueAdded, null, null);
    }

    public ConsumerLogisticsService(JdbcTemplate jdbc, PlatformTransactionManager manager,
            Kuaidi100ValueAddedService valueAdded, AdminAftersaleService aftersale) {
        this(jdbc, manager, valueAdded, aftersale, null);
    }

    @Autowired
    public ConsumerLogisticsService(JdbcTemplate jdbc, PlatformTransactionManager manager,
            Kuaidi100ValueAddedService valueAdded, AdminAftersaleService aftersale,
            PackageWaybillService packageWaybills) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(manager);
        this.valueAdded = valueAdded;
        this.aftersale = aftersale;
        this.packageWaybills = packageWaybills;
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
            // P0-5 unified lock order: sales_order main row first, then
            // shipping_task, then the waybill -- the same order the admin
            // sync, track callback and aftersale/cancel paths use. The
            // provider query below runs after this transaction commits, so
            // no lock is held across the external call.
            Long lockedOrderId = SalesOrderLock.byCustomerNumber(jdbc,
                    principal.merchantId(), principal.customerId(), orderNo, "id",
                    r -> r.next() ? r.getLong(1) : null);
            if (lockedOrderId == null) {
                throw BusinessException.notFound("LOGISTICS_NOT_FOUND", "该订单暂无已发货物流信息");
            }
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
                  AND ((o.order_status='SHIPPED' AND o.fulfillment_status='SHIPPED')
                    OR (o.order_status='COMPLETED' AND o.fulfillment_status='SIGNED'))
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

            jdbc.query("SELECT id FROM shipping_task WHERE merchant_id=? AND id=? FOR UPDATE",
                    r -> r.next() ? r.getLong(1) : null, principal.merchantId(), row.taskId());
            long waybillId;
            if (row.waybillId() != null) {
                Long lockedWaybillId = jdbc.query("""
                    SELECT id FROM logistics_waybill
                    WHERE merchant_id=? AND id=? AND task_id=? AND status='ACTIVE'
                    FOR UPDATE
                    """, r -> r.next() ? r.getLong(1) : null,
                    principal.merchantId(), row.waybillId(), row.taskId());
                if (lockedWaybillId == null) {
                    throw BusinessException.notFound("LOGISTICS_NOT_FOUND", "该订单暂无已发货物流信息");
                }
                waybillId = lockedWaybillId;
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
                    FOR UPDATE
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
            return new SyncInput(waybillId, row.taskId(), row.providerOrderNo(), row.openid(),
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
            boolean signedObserved = AdminLogisticsService.isSigned(tracks);
            // P0-5 review fix: the provider query ran outside any
            // transaction, so re-validate order/task/waybill state and
            // attribution under the canonical order -> task -> waybill
            // locks before writing anything back. Any drift since the
            // claim transaction (order refunded/cancelled, task cancelled
            // or re-pointed, waybill voided or re-pointed, carrier/tracking
            // changed) supersedes this refresh: no track overwrite, no
            // signed completion, no refusal case, no ETA lookup.
            Long savedOrderId = tx.execute(status -> {
                Long lockedOrderId = lockRefreshTarget(principal, orderNo, input);
                if (lockedOrderId == null) return null;
                int updated = jdbc.update("""
                    UPDATE logistics_waybill SET sync_status='SUCCESS',track_json=?,track_at=NOW(3)
                    WHERE merchant_id=? AND id=? AND task_id=? AND status='ACTIVE' AND sync_key=?
                    """, trackJson, principal.merchantId(), input.waybillId(), input.taskId(), key);
                if (updated != 1) return null;
                // V45-6 W04: consumer refresh observing signed completes the
                // SINGLE order in the same transaction (callback parity).
                // The refresh gate above also admits COMPLETED/SIGNED so a
                // signed order keeps a working refresh, like MULTI packages.
                // Complete the order locked and validated above, never an
                // order reverse-looked-up through the waybill's current task.
                if (signedObserved) {
                    new PackageSignedAggregator(jdbc).completeSingleOrderOnSigned(
                            principal.merchantId(), lockedOrderId, "CONSUMER_REFRESH");
                }
                return lockedOrderId;
            });
            boolean saved = savedOrderId != null;
            // V51 P1 refusal detection on the consumer refresh path too.
            if (aftersale != null && saved
                    && AdminLogisticsService.isRefusal(tracks)) {
                try {
                    Long caseId = aftersale.createSystemReturnCase(principal.merchantId(),
                            savedOrderId, "REFUSAL", input.carrierCode(), input.trackingNo(),
                            "消费者拒收，退回验收后退款（扣寄出运费）");
                    log.info("[{}] refusal linked aftersale caseId={}", orderNo, caseId);
                } catch (RuntimeException ex) {
                    log.error("[{}] refusal aftersale linkage failed", orderNo, ex);
                }
            }
            // V49: best-effort ETA + map nodes on the refresh response. Both
            // are billed per provider call (map track is 30-minute cached), so
            // a failure here never fails the refresh itself.
            Kuaidi100ValueAddedService.EtaView eta = null;
            List<Kuaidi100ValueAddedClient.MapNode> mapNodes = null;
            if (valueAdded != null && saved) {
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
            return new SyncResult(saved ? "SUCCESS" : "SUPERSEDED",
                saved ? tracks.size() : 0, eta, mapNodes);
        } catch (Exception exception) {
            // Same re-validation as the success write-back: if the target
            // drifted while the provider call failed, leave the waybill
            // untouched instead of stamping FAILED onto it.
            tx.execute(status -> {
                if (lockRefreshTarget(principal, orderNo, input) == null) return 0;
                return jdbc.update("""
                UPDATE logistics_waybill SET sync_status='FAILED'
                WHERE merchant_id=? AND id=? AND task_id=? AND status='ACTIVE' AND sync_key=?
                """, principal.merchantId(), input.waybillId(), input.taskId(), key);
            });
            return new SyncResult("FAILED", 0);
        }
    }

    /**
     * Locks order -&gt; task -&gt; waybill in canonical order and re-validates
     * the refresh target captured by the claim transaction: the order still
     * belongs to this merchant/customer and is SHIPPED/SHIPPED or
     * COMPLETED/SIGNED, the task still belongs to that order, is SHIPPED and
     * carries the queried carrier/tracking, and the waybill still belongs to
     * the task, is ACTIVE and carries the same carrier/tracking. Returns the
     * locked order id, or null when anything drifted (the caller then writes
     * nothing and reports SUPERSEDED). Must run inside a transaction.
     */
    private Long lockRefreshTarget(ConsumerPrincipal principal, String orderNo, SyncInput input) {
        String[] order = SalesOrderLock.byCustomerNumber(jdbc,
                principal.merchantId(), principal.customerId(), orderNo,
                "id,order_status,fulfillment_status",
                r -> r.next() ? new String[]{String.valueOf(r.getLong(1)),
                        r.getString(2), r.getString(3)} : null);
        if (order == null) return null;
        boolean refreshable = ("SHIPPED".equals(order[1]) && "SHIPPED".equals(order[2]))
                || ("COMPLETED".equals(order[1]) && "SIGNED".equals(order[2]));
        if (!refreshable) return null;
        long orderId = Long.parseLong(order[0]);

        String[] task = jdbc.query("""
                SELECT order_id,status,carrier_code,tracking_no FROM shipping_task
                WHERE merchant_id=? AND id=? FOR UPDATE
                """, r -> r.next() ? new String[]{String.valueOf(r.getLong(1)), r.getString(2),
                        r.getString(3), r.getString(4)} : null,
                principal.merchantId(), input.taskId());
        if (task == null || Long.parseLong(task[0]) != orderId
                || !"SHIPPED".equals(task[1])
                || !Objects.equals(task[2], input.carrierCode())
                || !Objects.equals(task[3], input.trackingNo())) {
            return null;
        }

        String[] waybill = jdbc.query("""
                SELECT task_id,status,carrier_code,tracking_no FROM logistics_waybill
                WHERE merchant_id=? AND id=? FOR UPDATE
                """, r -> r.next() ? new String[]{String.valueOf(r.getLong(1)), r.getString(2),
                        r.getString(3), r.getString(4)} : null,
                principal.merchantId(), input.waybillId());
        if (waybill == null || Long.parseLong(waybill[0]) != input.taskId()
                || !"ACTIVE".equals(waybill[1])
                || !Objects.equals(waybill[2], input.carrierCode())
                || !Objects.equals(waybill[3], input.trackingNo())) {
            return null;
        }
        return orderId;
    }

    /**
     * V45-3 W02: consumer refresh for one MULTI package. Ownership is checked
     * against merchant + customer + order_no + package before delegating to
     * PackageWaybillService.syncTrack, which owns the 60-second rate limit,
     * track persistence and signed aggregation. A package that is not the
     * caller's (or not shipped yet) is a plain 404, never a leak.
     */
    public SyncResult refreshPackage(ConsumerPrincipal principal, String orderNo, long packageId,
                                     String merchantCode) {
        if (principal == null || principal.customerId() < 1 || principal.merchantId() < 1) {
            throw BusinessException.unauthorized("CONSUMER_AUTH_REQUIRED", "请先登录");
        }
        if (orderNo == null || !orderNo.matches("[A-Za-z0-9._:-]{1,32}") || packageId < 1) {
            throw BusinessException.badRequest("LOGISTICS_ORDER_INVALID", "订单编号无效");
        }
        if (packageWaybills == null) {
            throw BusinessException.conflict("LOGISTICS_SYNC_DISABLED", "商家暂未启用物流自动查询");
        }
        PackageRow row = jdbc.query("""
                SELECT o.id,p.fulfillment_id,w.id,w.carrier_code,w.tracking_no
                FROM sales_order o
                JOIN sys_merchant m ON m.id=o.merchant_id
                JOIN customer c ON c.merchant_id=o.merchant_id AND c.id=o.customer_id
                JOIN logistics_package p ON p.merchant_id=o.merchant_id
                    AND p.order_id=o.id AND p.id=?
                LEFT JOIN logistics_package_waybill w ON w.merchant_id=p.merchant_id
                    AND w.fulfillment_id=p.fulfillment_id AND w.package_id=p.id AND w.status='ACTIVE'
                WHERE o.merchant_id=? AND o.customer_id=? AND o.order_no=?
                  AND p.status IN ('SHIPPED','SIGNED')
                  AND c.status=1 AND m.status=1 AND m.merchant_code=?
                """, rs -> rs.next() ? new PackageRow(
                    rs.getLong(1), rs.getLong(2), rs.getObject(3, Long.class),
                    rs.getString(4), rs.getString(5)) : null,
                packageId, principal.merchantId(), principal.customerId(), orderNo, merchantCode);
        if (row == null || row.waybillId() == null
                || row.trackingNo() == null || row.trackingNo().isBlank()) {
            throw BusinessException.notFound("LOGISTICS_NOT_FOUND", "该包裹暂无已发货物流信息");
        }

        PackageWaybillService.WaybillView view = packageWaybills.syncTrack(
                principal.merchantId(), principal.customerId(),
                row.fulfillmentId(), packageId, row.waybillId(), "CONSUMER");
        boolean success = "SUCCESS".equals(view.syncStatus());
        List<WechatLogisticsGateway.Track> tracks = success ? readTracks(view.trackJson()) : List.of();

        // Refusal linkage mirrors the SINGLE consumer path: a 拒收/拒签 track
        // auto-creates the return-refund case (idempotent via the active case).
        if (aftersale != null && success && AdminLogisticsService.isRefusal(tracks)) {
            try {
                Long caseId = aftersale.createSystemReturnCase(principal.merchantId(),
                        row.orderId(), "REFUSAL", row.carrierCode(), row.trackingNo(),
                        "消费者拒收，退回验收后退款（扣寄出运费）");
                log.info("[{}/pkg-{}] refusal linked aftersale caseId={}", orderNo, packageId, caseId);
            } catch (RuntimeException ex) {
                log.error("[{}/pkg-{}] refusal aftersale linkage failed", orderNo, packageId, ex);
            }
        }

        // Best-effort ETA + map nodes, same contract as the SINGLE refresh:
        // a provider/cache failure never fails the refresh itself.
        Kuaidi100ValueAddedService.EtaView eta = null;
        List<Kuaidi100ValueAddedClient.MapNode> mapNodes = null;
        if (valueAdded != null && success) {
            try {
                eta = valueAdded.estimateArrivalForPackage(principal.merchantId(), row.waybillId());
            } catch (Exception ignored) {
                // ETA is a display hint only; the refreshed tracks stand.
            }
            try {
                mapNodes = valueAdded.mapTrackForPackage(principal.merchantId(), row.waybillId()).nodes();
            } catch (Exception ignored) {
                // Map nodes are a display hint only.
            }
        }
        return new SyncResult(view.syncStatus(), success ? tracks.size() : 0, eta, mapNodes, packageId);
    }

    private List<WechatLogisticsGateway.Track> readTracks(String trackJson) {
        if (trackJson == null || trackJson.isBlank()) return List.of();
        try {
            List<WechatLogisticsGateway.Track> tracks = json.readValue(trackJson,
                    new com.fasterxml.jackson.core.type.TypeReference<List<WechatLogisticsGateway.Track>>() {});
            return tracks == null ? List.of()
                    : tracks.stream().filter(java.util.Objects::nonNull).toList();
        } catch (Exception ex) {
            log.warn("package track json unreadable: {}", ex.getMessage());
            return List.of();
        }
    }

    private record PackageRow(long orderId, long fulfillmentId, Long waybillId,
                              String carrierCode, String trackingNo) {}

    private record ShippedRow(long taskId, String carrierCode, String trackingNo, long shippedBy,
                              String recipientPhone, String openid,
                              Long waybillId, String provider, String providerOrderNo) {}

    private record SyncInput(long waybillId, long taskId, String providerOrderNo, String openid,
                             String carrierCode, String trackingNo, String recipientPhone, boolean useWechat) {}

    public record SyncResult(String syncStatus, int trackCount,
                             Kuaidi100ValueAddedService.EtaView eta,
                             List<Kuaidi100ValueAddedClient.MapNode> mapNodes,
                             Long packageId) {
        public SyncResult(String syncStatus, int trackCount) {
            this(syncStatus, trackCount, null, null, null);
        }

        public SyncResult(String syncStatus, int trackCount,
                          Kuaidi100ValueAddedService.EtaView eta,
                          List<Kuaidi100ValueAddedClient.MapNode> mapNodes) {
            this(syncStatus, trackCount, eta, mapNodes, null);
        }
    }
}
