package com.jiejie.fahuo.app.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.logistics.Kuaidi100ElectronicWaybillClient;
import com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsHttpClient;
import com.jiejie.fahuo.app.logistics.Kuaidi100ValueAddedClient;
import com.jiejie.fahuo.app.wechat.WechatLogisticsGateway.Track;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * V49: orchestration for the Kuaidi100 value-added APIs that do not have their
 * own dedicated service: carrier auto-detect, price + reachability quote,
 * ETA estimate, map track (30-minute throttled, cached) and waybill
 * attachments. Intercept, custom print and SMS live in their own services.
 *
 * <p>Nothing here persists an ETA (per-call billing: every estimate is a fresh
 * provider call). Map-track results are cached for 30 minutes per waybill
 * because the provider locks orders queried more often than that.
 */
@Service
public class Kuaidi100ValueAddedService {
    private static final Logger log = LoggerFactory.getLogger(Kuaidi100ValueAddedService.class);
    private static final ZoneOffset CHINA_OFFSET = ZoneOffset.ofHours(8);
    private static final DateTimeFormatter KUAIDI_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int MAP_TRACK_THROTTLE_MINUTES = 30;
    private static final long DETECT_CACHE_MS = 60_000;
    public static final int DETECT_CACHE_MAX_ENTRIES = 512;
    // V6-16: bounded access-order cache. Expiry alone never removed keys,
    // so a long-lived process accumulated one permanent entry per tracking
    // number ever detected. Eldest entries are evicted beyond the cap and
    // expired entries are swept on every insert.
    private final Map<String,Object[]> detectCache = new LinkedHashMap<>(128, 0.75f, true);
    private final java.util.function.LongSupplier detectClock;
    // V6-17: cap concurrent provider back-order calls so a burst of SF
    // attachment polls cannot pile up request threads on the provider.
    public static final int ATTACHMENT_MAX_CONCURRENT = 4;
    private final java.util.concurrent.Semaphore attachmentPermits =
            new java.util.concurrent.Semaphore(ATTACHMENT_MAX_CONCURRENT);

    private final JdbcTemplate jdbc;
    private final Kuaidi100ValueAddedClient client;
    private final Kuaidi100AccountService accounts;
    private final ObjectMapper json;

    @org.springframework.beans.factory.annotation.Autowired
    public Kuaidi100ValueAddedService(JdbcTemplate jdbc, Kuaidi100ValueAddedClient client,
            Kuaidi100AccountService accounts, ObjectMapper json) {
        this(jdbc, client, accounts, json, System::currentTimeMillis);
    }

    Kuaidi100ValueAddedService(JdbcTemplate jdbc, Kuaidi100ValueAddedClient client,
            Kuaidi100AccountService accounts, ObjectMapper json,
            java.util.function.LongSupplier detectClock) {
        this.jdbc = jdbc;
        this.client = client;
        this.accounts = accounts;
        this.json = json == null ? new ObjectMapper() : json;
        this.detectClock = detectClock == null ? System::currentTimeMillis : detectClock;
    }

    public int detectCacheSize() {
        synchronized (detectCache) {
            return detectCache.size();
        }
    }

    // ---- 智能单号识别 ----

    public List<Kuaidi100ValueAddedClient.CarrierCandidate> detect(String trackingNo) {
        if (trackingNo == null || trackingNo.isBlank() || trackingNo.trim().length() > 64) {
            throw BusinessException.badRequest("KUAIDI100_TRACKING_INVALID", "快递单号无效");
        }
        requireClient();
        String key = trackingNo.trim();
        long now = detectClock.getAsLong();
        synchronized (detectCache) {
            Object[] hit = detectCache.get(key);
            if (hit != null && now - (Long) hit[0] < DETECT_CACHE_MS) {
                @SuppressWarnings("unchecked") List<Kuaidi100ValueAddedClient.CarrierCandidate> cached = (List<Kuaidi100ValueAddedClient.CarrierCandidate>) hit[1];
                return cached;
            }
        }
        var result = client.detectCarrier(key);
        synchronized (detectCache) {
            long insertedAt = detectClock.getAsLong();
            detectCache.entrySet().removeIf(e -> insertedAt - (Long) e.getValue()[0] >= DETECT_CACHE_MS);
            detectCache.put(key, new Object[]{insertedAt, result});
            var it = detectCache.keySet().iterator();
            while (detectCache.size() > DETECT_CACHE_MAX_ENTRIES && it.hasNext()) {
                it.next();
                it.remove();
            }
        }
        return result;
    }

    // ---- 价格预估 + 快递可用性 ----

    public List<QuoteRow> quote(long merchantId, QuoteCommand command) {
        requireClient();
        if (command == null) throw BusinessException.badRequest("KUAIDI100_QUOTE_INVALID", "报价参数无效");
        List<String> carriers;
        String recAddr;
        String sendAddr;
        String recName = null;
        String recPhone = null;
        String sendName = null;
        String sendPhone = null;
        BigDecimal weight = command.weight();
        if (StringUtils.hasText(command.orderNo())) {
            Route route = routeForOrder(merchantId, command.orderNo().trim());
            carriers = accounts.resolvePolicies(merchantId, route.warehouseId(), null).stream()
                    .map(Kuaidi100AccountService.ResolvedPolicy::carrierCode).toList();
            if (carriers.isEmpty()) {
                throw BusinessException.conflict("KUAIDI100_POLICY_NOT_FOUND", "该仓库没有启用可自动选择的快递账号策略");
            }
            recAddr = route.recipientAddress();
            sendAddr = route.senderAddress();
            recName = route.recipientName();
            recPhone = route.recipientPhone();
            sendName = route.senderName();
            sendPhone = route.senderPhone();
            if (weight == null) weight = route.defaultWeight();
        } else {
            if (!StringUtils.hasText(command.recAddr()) || !StringUtils.hasText(command.sendAddr())) {
                throw BusinessException.badRequest("KUAIDI100_QUOTE_INVALID", "请提供收寄地址或订单号");
            }
            carriers = command.carriers() == null || command.carriers().isEmpty()
                    ? Kuaidi100ValueAddedClient.PRICE_SUPPORTED_CARRIERS
                    : command.carriers();
            recAddr = command.recAddr().trim();
            sendAddr = command.sendAddr().trim();
            recName = command.recName();
            recPhone = command.recPhone();
            sendName = command.sendName();
            sendPhone = command.sendPhone();
        }
        if (weight == null) weight = BigDecimal.ONE;
        List<QuoteRow> rows = new ArrayList<>();
        for (String carrier : carriers) {
            String com;
            try {
                com = Kuaidi100LogisticsHttpClient.toKuaidi100Code(carrier);
            } catch (IllegalArgumentException ex) {
                rows.add(new QuoteRow(carrier, null, null, null, null, null, "暂不支持该快递公司"));
                continue;
            }
            Boolean reachable = null;
            String reachableReason = null;
            if (Kuaidi100ValueAddedClient.REACHABLE_SUPPORTED_CARRIERS.contains(com)) {
                try {
                    Map<String, Object> param = new LinkedHashMap<>();
                    param.put("recManName", recName == null ? "" : recName);
                    param.put("recManMobile", recPhone == null ? "" : recPhone);
                    param.put("recManPrintAddr", recAddr);
                    param.put("sendManName", sendName == null ? "" : sendName);
                    param.put("sendManMobile", sendPhone == null ? "" : sendPhone);
                    param.put("sendManPrintAddr", sendAddr);
                    param.put("kuaidicom", com);
                    Kuaidi100ValueAddedClient.ReachableResult result = client.reachable(param);
                    reachable = result.reachable();
                    reachableReason = result.reason();
                } catch (Exception ex) {
                    log.warn("Kuaidi100 reachable check failed for carrier {}", com, ex);
                    reachableReason = "可用性查询失败：" + sanitize(ex.getMessage());
                }
            } else {
                reachableReason = "该快递公司不支持可用性查询";
            }
            BigDecimal price = null;
            String expType = null;
            String priceNote = null;
            if (Kuaidi100ValueAddedClient.PRICE_SUPPORTED_CARRIERS.contains(com)) {
                try {
                    List<Kuaidi100ValueAddedClient.PriceCombo> combos =
                            client.estimatePrice(com, recAddr, sendAddr, weight);
                    Kuaidi100ValueAddedClient.PriceCombo cheapest = combos.stream()
                            .filter(c -> c.price() != null)
                            .min(Comparator.comparing(Kuaidi100ValueAddedClient.PriceCombo::price))
                            .orElse(null);
                    if (cheapest != null) {
                        price = cheapest.price();
                        expType = cheapest.expType();
                    } else {
                        priceNote = "该线路暂无价格预估";
                    }
                } catch (Exception ex) {
                    log.warn("Kuaidi100 price estimate failed for carrier {}", com, ex);
                    priceNote = "价格预估失败：" + sanitize(ex.getMessage());
                }
            } else {
                priceNote = "该快递公司不支持价格预估";
            }
            String carrierName = jdbc.query("""
                    SELECT carrier_name FROM logistics_carrier WHERE carrier_code=?
                    """, r -> r.next() ? r.getString(1) : null, com);
            rows.add(new QuoteRow(com, carrierName, reachable, reachableReason, price, expType, priceNote));
        }
        return rows;
    }

    /**
     * Re-ranks auto-select label candidates for CHEAPEST_REACHABLE mode.
     * Reachable + priced carriers first (cheapest first), then reachable without
     * a price, then carriers whose checks failed (original order); unreachable
     * carriers are dropped. Any failure of the whole ranking falls back to the
     * caller's original PRIORITY order and logs the reason.
     */
    public List<Kuaidi100AccountService.ResolvedPolicy> rankCheapestReachable(
            long merchantId, String orderNo, List<Kuaidi100AccountService.ResolvedPolicy> candidates) {
        if (candidates == null || candidates.size() < 2) return candidates;
        try {
            Route route = routeForOrder(merchantId, orderNo);
            List<Ranked> ranked = new ArrayList<>();
            for (int i = 0; i < candidates.size(); i++) {
                Kuaidi100AccountService.ResolvedPolicy candidate = candidates.get(i);
                String com = candidate.carrierCode();
                Boolean reachable = null;
                BigDecimal price = null;
                if (Kuaidi100ValueAddedClient.REACHABLE_SUPPORTED_CARRIERS.contains(com)) {
                    try {
                        Map<String, Object> param = new LinkedHashMap<>();
                        param.put("recManName", route.recipientName());
                        param.put("recManMobile", route.recipientPhone());
                        param.put("recManPrintAddr", route.recipientAddress());
                        param.put("sendManName", route.senderName());
                        param.put("sendManMobile", route.senderPhone());
                        param.put("sendManPrintAddr", route.senderAddress());
                        param.put("kuaidicom", com);
                        reachable = client.reachable(param).reachable();
                    } catch (Exception ex) {
                        log.warn("Kuaidi100 auto-select reachable check failed for {}", com, ex);
                    }
                }
                if (Boolean.FALSE.equals(reachable)) {
                    log.info("Kuaidi100 auto-select skips unreachable carrier {} for order {}", com, orderNo);
                    continue;
                }
                if (Kuaidi100ValueAddedClient.PRICE_SUPPORTED_CARRIERS.contains(com)) {
                    try {
                        BigDecimal weight = candidate.defaultWeight() == null
                                ? BigDecimal.ONE : candidate.defaultWeight();
                        price = client.estimatePrice(com, route.recipientAddress(),
                                        route.senderAddress(), weight).stream()
                                .map(Kuaidi100ValueAddedClient.PriceCombo::price)
                                .filter(p -> p != null)
                                .min(Comparator.naturalOrder()).orElse(null);
                    } catch (Exception ex) {
                        log.warn("Kuaidi100 auto-select price check failed for {}", com, ex);
                    }
                }
                ranked.add(new Ranked(candidate, i, reachable, price));
            }
            if (ranked.isEmpty()) {
                log.warn("Kuaidi100 auto-select CHEAPEST_REACHABLE found no usable carrier for order {}; falling back to PRIORITY",
                        orderNo);
                return candidates;
            }
            ranked.sort(Comparator
                    .comparing((Ranked r) -> r.price() == null ? 1 : 0)
                    .thenComparing(r -> r.price() == null ? BigDecimal.ZERO : r.price())
                    .thenComparingInt(Ranked::index));
            return ranked.stream().map(Ranked::policy).toList();
        } catch (Exception ex) {
            log.warn("Kuaidi100 auto-select ranking failed for order {}; falling back to PRIORITY", orderNo, ex);
            return candidates;
        }
    }

    // ---- 智能时效预估 ----

    public EtaView estimateArrival(long merchantId, long waybillId) {
        requireClient();
        WaybillRoute waybill = waybillRoute(merchantId, waybillId);
        return estimateArrival(waybill, routeForOrder(merchantId, waybill.orderNo()));
    }

    /**
     * V45-3 W02: MULTI counterpart of {@link #estimateArrival}. The sender is
     * the fulfillment warehouse that actually shipped this package, not the
     * order's primary warehouse.
     */
    public EtaView estimateArrivalForPackage(long merchantId, long packageWaybillId) {
        requireClient();
        WaybillRoute waybill = packageWaybillRoute(merchantId, packageWaybillId);
        return estimateArrival(waybill,
                routeForOrder(merchantId, waybill.orderNo(), waybill.warehouseId()));
    }

    private EtaView estimateArrival(WaybillRoute waybill, Route route) {
        Map<String, Object> param = new LinkedHashMap<>();
        param.put("kuaidicom", waybill.carrierCode());
        param.put("from", route.senderAddress());
        param.put("to", route.recipientAddress());
        String mode;
        List<Track> tracks = parseTracks(waybill.trackJson());
        if ("SHIPPED".equals(waybill.taskStatus()) && tracks != null && !tracks.isEmpty()) {
            // In-transit mode: orderTime is the earliest track time, logistics carries the history.
            mode = "IN_TRANSIT";
            long earliest = tracks.stream().mapToLong(Track::time).min().orElse(0L);
            param.put("orderTime", formatTime(earliest == 0L ? System.currentTimeMillis() / 1000 : earliest));
            List<Map<String, Object>> logistics = new ArrayList<>();
            for (Track track : tracks) {
                Map<String, Object> node = new LinkedHashMap<>();
                node.put("time", formatTime(track.time()));
                node.put("context", track.description());
                logistics.add(node);
            }
            param.put("logistics", logistics);
        } else {
            mode = "FULL_ROUTE";
            param.put("orderTime", LocalDateTime.now().format(KUAIDI_TIME));
        }
        String expType = waybill.expType();
        if (StringUtils.hasText(expType)) param.put("expType", expType);
        Kuaidi100ValueAddedClient.EtaResult result = client.estimateTime(param);
        return new EtaView(result.arrivalTime(), result.deliveryExpendTimeDays(), result.totalTimeHours(),
                result.remainTimeHours(), result.fromName(), result.toName(), mode, result.predictedRoute());
    }

    // ---- 地图轨迹（30 分钟节流 + 缓存） ----

    public MapTrackView mapTrack(long merchantId, long waybillId) {
        requireClient();
        WaybillRoute waybill = waybillRoute(merchantId, waybillId);
        if (!"SHIPPED".equals(waybill.taskStatus())) {
            throw BusinessException.conflict("KUAIDI100_MAP_TRACK_SCOPE", "仅已发货运单支持查看地图轨迹");
        }
        return mapTrack(merchantId, waybill, routeForOrder(merchantId, waybill.orderNo()),
                "kuaidi100_map_track_query", "waybill_id");
    }

    /**
     * V45-3 W02: MULTI counterpart of {@link #mapTrack}. The 30-minute cache
     * lives in kuaidi100_package_map_track_query (FK to
     * logistics_package_waybill, waybill column package_waybill_id) and the
     * sender is the fulfillment warehouse. A SIGNED package keeps its map
     * nodes instead of dead-ending the consumer refresh.
     */
    public MapTrackView mapTrackForPackage(long merchantId, long packageWaybillId) {
        requireClient();
        WaybillRoute waybill = packageWaybillRoute(merchantId, packageWaybillId);
        if (!"SHIPPED".equals(waybill.taskStatus()) && !"SIGNED".equals(waybill.taskStatus())) {
            throw BusinessException.conflict("KUAIDI100_MAP_TRACK_SCOPE", "仅已发货或已签收包裹支持查看地图轨迹");
        }
        return mapTrack(merchantId, waybill,
                routeForOrder(merchantId, waybill.orderNo(), waybill.warehouseId()),
                "kuaidi100_package_map_track_query", "package_waybill_id");
    }

    // Table/column names are internal constants chosen by the two callers
    // above, never caller input.
    private MapTrackView mapTrack(long merchantId, WaybillRoute waybill, Route route,
                                  String cacheTable, String waybillColumn) {
        MapTrackView cached = jdbc.query("""
                SELECT trail_url,CAST(nodes_json AS CHAR),queried_at
                FROM %s WHERE merchant_id=? AND %s=?
                """.formatted(cacheTable, waybillColumn),
                r -> r.next() ? new MapTrackView(r.getString(1), readNodes(r.getString(2)),
                true, r.getObject(3, LocalDateTime.class)) : null, merchantId, waybill.id());
        if (cached != null && cached.queriedAt() != null
                && cached.queriedAt().isAfter(LocalDateTime.now().minusMinutes(MAP_TRACK_THROTTLE_MINUTES))) {
            return cached;
        }
        String from = route.senderProvince() + route.senderCity() + route.senderDistrict();
        String to = route.recipientProvince() + route.recipientCity() + route.recipientDistrict();
        Kuaidi100ValueAddedClient.MapTrackResult result = client.mapTrack(
                waybill.carrierCode(), waybill.trackingNo(), route.recipientPhone(), from, to);
        String nodesJson = writeJson(result.nodes());
        jdbc.update("""
                INSERT INTO %s(merchant_id,%s,trail_url,nodes_json,queried_at)
                VALUES(?,?,?,?,NOW(3))
                ON DUPLICATE KEY UPDATE trail_url=VALUES(trail_url),nodes_json=VALUES(nodes_json),queried_at=NOW(3)
                """.formatted(cacheTable, waybillColumn),
                merchantId, waybill.id(), result.trailUrl(), nodesJson);
        return new MapTrackView(result.trailUrl(), result.nodes(), false, LocalDateTime.now());
    }

    // ---- 运单附件（回单） ----

    public record AttachmentResult(List<Kuaidi100ValueAddedClient.AttachmentFile> files,
            boolean preparing, int retryAfterSeconds) {}

    public AttachmentResult attachments(long merchantId, long waybillId) {
        requireClient();
        WaybillRoute waybill = waybillRoute(merchantId, waybillId);
        String com = waybill.carrierCode();
        if (!Kuaidi100ValueAddedClient.BACK_ORDER_SUPPORTED_CARRIERS.contains(com)) {
            throw BusinessException.badRequest("KUAIDI100_ATTACHMENTS_UNSUPPORTED",
                    "该快递公司不支持运单附件查询");
        }
        List<Track> tracks = parseTracks(waybill.trackJson());
        if (tracks == null) {
            throw BusinessException.conflict("KUAIDI100_ATTACHMENTS_NOT_SIGNED",
                    "请先同步物流轨迹，确认签收后再查询回单附件");
        }
        boolean signed = tracks.stream().anyMatch(t -> t.type() == 300003);
        if (!signed) {
            throw BusinessException.conflict("KUAIDI100_ATTACHMENTS_NOT_SIGNED",
                    "运单尚未签收，暂无回单附件");
        }
        Map<String, Object> param = buildBackOrderParams(merchantId, waybill);
        // V6-17: never sleep on the request thread. SF subscribes on the
        // first request for a tracking number and the attachments only
        // appear on a later request (doc: wait 10 seconds), so report
        // "preparing" and let the client retry a bounded number of times.
        // Concurrent provider calls are capped; excess callers get the same
        // preparing signal instead of queueing unboundedly.
        if (!attachmentPermits.tryAcquire()) {
            return new AttachmentResult(List.of(), true, 2);
        }
        try {
            List<Kuaidi100ValueAddedClient.AttachmentFile> files = client.backOrder(param);
            if (files.isEmpty() && "shunfeng".equals(com)) {
                return new AttachmentResult(List.of(), true, 10);
            }
            return new AttachmentResult(files, false, 0);
        } finally {
            attachmentPermits.release();
        }
    }

    private Map<String, Object> buildBackOrderParams(long merchantId, WaybillRoute waybill) {
        Map<String, Object> param = new LinkedHashMap<>();
        param.put("kuaidicom", waybill.carrierCode());
        param.put("kuaidinum", waybill.trackingNo());
        param.put("imgType", 1);
        Map<String, String> credentials;
        if (waybill.accountId() != null) {
            credentials = accounts.credentialsForAccount(merchantId, waybill.accountId());
        } else {
            // External waybills have no label account: fall back to the first
            // auto-select policy account for this carrier + warehouse.
            List<Kuaidi100AccountService.ResolvedPolicy> policies =
                    accounts.resolvePolicies(merchantId, waybill.warehouseId(), waybill.carrierCode());
            if (policies.isEmpty()) {
                throw BusinessException.conflict("KUAIDI100_POLICY_NOT_FOUND",
                        "该仓库没有配置此快递公司的可用电子面单账号，无法查询附件");
            }
            credentials = accounts.credentialsForAccount(merchantId, policies.get(0).accountId());
        }
        put(param, "partnerId", credentials.get("partnerId"));
        put(param, "partnerKey", credentials.get("partnerKey"));
        put(param, "net", credentials.get("net"));
        if (waybill.orderIdForProvider() != null) param.put("orderId", waybill.orderIdForProvider());
        Route route = routeForOrder(merchantId, waybill.orderNo());
        if (("shunfeng".equals(waybill.carrierCode()) || "debangkuaidi".equals(waybill.carrierCode())
                || "debangwuliu".equals(waybill.carrierCode()))
                && StringUtils.hasText(route.recipientPhone())) {
            param.put("phone", route.recipientPhone());
        }
        return param;
    }

    // ---- shared loading helpers ----

    private void requireClient() {
        if (client == null || !client.enabled()) {
            throw BusinessException.conflict("KUAIDI100_VALUE_ADDED_DISABLED",
                    "快递100增值接口未启用或缺少企业版 Key");
        }
    }

    private WaybillRoute waybillRoute(long merchantId, long waybillId) {
        WaybillRoute row = jdbc.query("""
                SELECT l.id,l.carrier_code,l.tracking_no,l.provider_order_no,l.account_id,
                       l.status,CAST(l.track_json AS CHAR),t.status,t.warehouse_id,o.order_no,
                       JSON_UNQUOTE(JSON_EXTRACT(lo.request_snapshot,'$.expType'))
                FROM logistics_waybill l
                JOIN shipping_task t ON t.merchant_id=l.merchant_id AND t.id=l.task_id
                JOIN sales_order o ON o.merchant_id=t.merchant_id AND o.id=t.order_id
                LEFT JOIN logistics_label_order lo ON lo.merchant_id=l.merchant_id
                    AND lo.order_id=l.provider_order_no
                WHERE l.merchant_id=? AND l.id=?
                """, r -> r.next() ? new WaybillRoute(r.getLong(1), r.getString(2), r.getString(3),
                r.getString(4), r.getObject(5, Long.class), r.getString(6), r.getString(7),
                r.getString(8), r.getLong(9), r.getString(10), r.getString(11)) : null,
                merchantId, waybillId);
        if (row == null) throw BusinessException.notFound("LOGISTICS_NOT_FOUND", "物流运单不存在");
        if (!"ACTIVE".equals(row.status())) {
            throw BusinessException.conflict("KUAIDI100_WAYBILL_STATE", "仅有效运单支持该操作");
        }
        return row;
    }

    /**
     * Package counterpart of {@link #waybillRoute}: taskStatus carries the
     * package status and warehouseId the fulfillment warehouse that shipped
     * the package, so ETA/map senders match the actual shipping warehouse.
     */
    private WaybillRoute packageWaybillRoute(long merchantId, long packageWaybillId) {
        WaybillRoute row = jdbc.query("""
                SELECT w.id,w.carrier_code,w.tracking_no,w.provider_order_no,w.account_id,
                       w.status,CAST(w.track_json AS CHAR),p.status,f.warehouse_id,o.order_no,
                       JSON_UNQUOTE(JSON_EXTRACT(l.request_snapshot,'$.expType'))
                FROM logistics_package_waybill w
                JOIN logistics_package p ON p.merchant_id=w.merchant_id
                    AND p.fulfillment_id=w.fulfillment_id AND p.id=w.package_id
                JOIN order_fulfillment f ON f.merchant_id=p.merchant_id AND f.id=p.fulfillment_id
                JOIN sales_order o ON o.merchant_id=p.merchant_id AND o.id=p.order_id
                LEFT JOIN logistics_package_label_order l ON l.merchant_id=w.merchant_id
                    AND l.id=w.label_order_id
                WHERE w.merchant_id=? AND w.id=?
                """, r -> r.next() ? new WaybillRoute(r.getLong(1), r.getString(2), r.getString(3),
                r.getString(4), r.getObject(5, Long.class), r.getString(6), r.getString(7),
                r.getString(8), r.getLong(9), r.getString(10), r.getString(11)) : null,
                merchantId, packageWaybillId);
        if (row == null) throw BusinessException.notFound("LOGISTICS_NOT_FOUND", "包裹物流运单不存在");
        if (!"ACTIVE".equals(row.status())) {
            throw BusinessException.conflict("KUAIDI100_WAYBILL_STATE", "仅有效运单支持该操作");
        }
        return row;
    }

    private Route routeForOrder(long merchantId, String orderNo) {
        return routeForOrder(merchantId, orderNo, null);
    }

    private Route routeForOrder(long merchantId, String orderNo, Long senderWarehouseId) {
        RouteRow row = jdbc.query("""
                SELECT o.warehouse_id,o.recipient_name_snapshot,o.recipient_phone_snapshot,
                       CAST(o.address_snapshot AS CHAR)
                FROM sales_order o WHERE o.merchant_id=? AND o.order_no=?
                """, r -> r.next() ? new RouteRow(r.getLong(1), r.getString(2), r.getString(3),
                r.getString(4)) : null, merchantId, orderNo);
        if (row == null) throw BusinessException.notFound("ORDER_NOT_FOUND", "订单不存在");
        long warehouseId = senderWarehouseId != null ? senderWarehouseId : row.warehouseId();
        Kuaidi100AccountService.SenderProfile sender = accounts.sender(merchantId, warehouseId);
        if (sender == null) {
            throw BusinessException.conflict("KUAIDI100_SENDER_NOT_CONFIGURED", "请先为该仓库配置寄件人姓名、电话和完整地址");
        }
        Map<String, Object> address;
        try {
            address = json.readValue(row.addressSnapshot() == null ? "{}" : row.addressSnapshot(),
                    new TypeReference<Map<String, Object>>() {});
        } catch (Exception ex) {
            throw BusinessException.conflict("KUAIDI100_ADDRESS_INVALID", "订单收货地址快照无法读取，请先核对订单");
        }
        String recipientAddress = text(address, "province") + text(address, "city")
                + text(address, "district") + text(address, "detailAddress");
        String senderAddress = sender.province() + sender.city() + sender.district() + sender.detailAddress();
        BigDecimal defaultWeight = jdbc.query("""
                SELECT default_weight FROM warehouse_logistics_policy
                WHERE merchant_id=? AND warehouse_id=? AND enabled=1 AND auto_select=1
                ORDER BY priority_no LIMIT 1
                """, r -> r.next() ? r.getBigDecimal(1) : null, merchantId, warehouseId);
        return new Route(warehouseId,
                row.recipientName() == null ? "" : row.recipientName(),
                row.recipientPhone() == null ? "" : row.recipientPhone(),
                text(address, "province"), text(address, "city"), text(address, "district"), recipientAddress,
                sender.senderName(), sender.senderMobile(), sender.province(), sender.city(),
                sender.district(), senderAddress, defaultWeight);
    }

    private record RouteRow(long warehouseId, String recipientName, String recipientPhone, String addressSnapshot) {}

    private List<Track> parseTracks(String trackJson) {
        if (!StringUtils.hasText(trackJson)) return null;
        try {
            return json.readValue(trackJson, new TypeReference<List<Track>>() {});
        } catch (Exception ex) {
            return null;
        }
    }

    private List<Kuaidi100ValueAddedClient.MapNode> readNodes(String nodesJson) {
        if (!StringUtils.hasText(nodesJson)) return List.of();
        try {
            return json.readValue(nodesJson,
                    new TypeReference<List<Kuaidi100ValueAddedClient.MapNode>>() {});
        } catch (Exception ex) {
            return List.of();
        }
    }

    private String writeJson(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("物流数据序列化失败", ex);
        }
    }

    private static String formatTime(long epochSeconds) {
        return LocalDateTime.ofInstant(Instant.ofEpochSecond(epochSeconds), CHINA_OFFSET).format(KUAIDI_TIME);
    }

    private static String text(Map<String, Object> map, String key) {
        Object v = map.get(key);
        return v == null ? "" : String.valueOf(v);
    }

    private static void put(Map<String, Object> map, String key, String value) {
        if (StringUtils.hasText(value)) map.put(key, value.trim());
    }

    private static String sanitize(String value) {
        if (value == null) return "";
        String safe = value.replaceAll("[\\r\\n\\t]+", " ").trim();
        return safe.length() > 120 ? safe.substring(0, 120) : safe;
    }

    private record Ranked(Kuaidi100AccountService.ResolvedPolicy policy, int index,
                          Boolean reachable, BigDecimal price) {}

    private record WaybillRoute(long id, String carrierCode, String trackingNo, String orderIdForProvider,
                                Long accountId, String status, String trackJson, String taskStatus,
                                long warehouseId, String orderNo, String expType) {}

    private record Route(long warehouseId, String recipientName, String recipientPhone,
                         String recipientProvince, String recipientCity, String recipientDistrict,
                         String recipientAddress, String senderName, String senderPhone,
                         String senderProvince, String senderCity, String senderDistrict,
                         String senderAddress, BigDecimal defaultWeight) {}

    public record QuoteCommand(String orderNo, List<String> carriers, String recName, String recPhone,
                               String recAddr, String sendName, String sendPhone, String sendAddr,
                               BigDecimal weight) {}
    public record QuoteRow(String carrierCode, String carrierName, Boolean reachable, String reachableReason,
                           BigDecimal price, String expType, String priceNote) {}
    public record EtaView(String arrivalTime, String deliveryExpendTimeDays, String totalTimeHours,
                          String remainTimeHours, String fromName, String toName, String mode,
                          JsonNode predictedRoute) {}
    public record MapTrackView(String trailUrl, List<Kuaidi100ValueAddedClient.MapNode> nodes,
                               boolean fromCache, LocalDateTime queriedAt) {}
}
