package com.jiejie.fahuo.app.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One-shot WeChat subscribe-message pushes for share-order lifecycle
 * events: PAID (付款成功), APPROVED (审核通过), PRICE_DIFF (补差),
 * REFUND (退款), SHIPPED (发货) and REJECTED (驳回). Each event fires
 * at most once per dedupe key: the attempt is recorded in
 * share_order_log (SUBSCRIBE_NOTIFY) and a second call with the same
 * key is skipped.
 *
 * Nothing here throws into the business flow: when a template id is
 * not configured yet, or the consumer never authorised the
 * subscription, or WeChat rejects the send, the attempt is logged
 * and the business transition stands.
 *
 * Template data uses the generic keyword layout thing1/thing2/amount3/
 * time4; when the merchant picks the real templates in the WeChat
 * console, align these keys with each template's keywords and fill
 * WECHAT_SUBSCRIBE_*_TEMPLATE_ID.
 */
@Service
public class WechatSubscribeMessageService {
    private static final Logger log = LoggerFactory.getLogger(WechatSubscribeMessageService.class);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final JdbcTemplate jdbc;
    private final String appId;
    private final String appSecret;
    private final Map<String, String> templates;
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private String token;
    private Instant tokenExpires = Instant.EPOCH;

    @Autowired
    public WechatSubscribeMessageService(JdbcTemplate jdbc,
            @Value("${fahuo.consumer.wechat.app-id:}") String appId,
            @Value("${fahuo.consumer.wechat.app-secret:}") String appSecret,
            @Value("${fahuo.subscribe.paid-template-id:}") String paidTemplateId,
            @Value("${fahuo.subscribe.approved-template-id:}") String approvedTemplateId,
            @Value("${fahuo.subscribe.price-diff-template-id:}") String priceDiffTemplateId,
            @Value("${fahuo.subscribe.refund-template-id:}") String refundTemplateId,
            @Value("${fahuo.subscribe.shipped-template-id:}") String shippedTemplateId,
            @Value("${fahuo.subscribe.reject-template-id:}") String rejectTemplateId) {
        this(jdbc, appId, appSecret, Map.of(
                "PAID", trim(paidTemplateId),
                "APPROVED", trim(approvedTemplateId),
                "PRICE_DIFF", trim(priceDiffTemplateId),
                "REFUND", trim(refundTemplateId),
                "SHIPPED", trim(shippedTemplateId),
                "REJECTED", trim(rejectTemplateId)));
    }

    public WechatSubscribeMessageService(JdbcTemplate jdbc, String appId, String appSecret,
                                  Map<String, String> templates) {
        this.jdbc = jdbc;
        this.appId = trim(appId);
        this.appSecret = trim(appSecret);
        this.templates = templates;
    }

    /** Never throws: log-only on missing config or any send failure. */
    public void notify(String event, long merchantId, Long shareOrderId, long customerId,
                       String title, String detail, BigDecimal amount, String dedupeKey) {
        String key = "[" + event + ":" + dedupeKey + "] ";
        try {
            if (shareOrderId != null) {
                Integer already = jdbc.queryForObject("""
                        SELECT COUNT(*) FROM share_order_log
                        WHERE merchant_id=? AND share_order_id=? AND action='SUBSCRIBE_NOTIFY'
                          AND detail LIKE ?
                        """, Integer.class, merchantId, shareOrderId, key + "%");
                if (already != null && already > 0) return;
            }
            String templateId = templates.getOrDefault(event, "");
            if (templateId.isBlank() || appId.isBlank() || appSecret.isBlank()) {
                record(merchantId, shareOrderId, customerId, key
                        + title + "订阅消息模板未配置，未推送（配置 WECHAT_SUBSCRIBE_"
                        + event + "_TEMPLATE_ID 后生效）");
                return;
            }
            String openid = jdbc.query(
                    "SELECT wx_openid FROM customer WHERE merchant_id=? AND id=?",
                    r -> r.next() ? r.getString(1) : null, merchantId, customerId);
            if (openid == null || openid.isBlank()) {
                record(merchantId, shareOrderId, customerId,
                        key + "消费者无微信 openid，" + title + "订阅消息未推送");
                return;
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("thing1", Map.of("value", truncate(title, 20)));
            data.put("thing2", Map.of("value", truncate(detail, 20)));
            data.put("amount3", Map.of("value",
                    (amount == null ? "0.00" : amount.toPlainString()) + "元"));
            data.put("time4", Map.of("value", LocalDateTime.now().format(TIME)));
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("touser", openid);
            payload.put("template_id", templateId);
            payload.put("page", "pages/orders/index");
            payload.put("data", data);
            JsonNode result = post("/cgi-bin/message/subscribe/send?access_token="
                    + URLEncoder.encode(accessToken(), StandardCharsets.UTF_8), payload);
            int errcode = result.path("errcode").asInt(-1);
            if (errcode == 0) {
                record(merchantId, shareOrderId, customerId, key + title + "订阅消息已推送");
            } else {
                // 43101 = consumer never authorised / quota used up.
                record(merchantId, shareOrderId, customerId, key + title
                        + "订阅消息推送失败 errcode=" + errcode
                        + " errmsg=" + truncate(result.path("errmsg").asText(""), 100));
            }
        } catch (Exception e) {
            log.warn("subscribe notify {} shareOrder={} failed: {}",
                    event, shareOrderId, e.getClass().getSimpleName());
            try {
                record(merchantId, shareOrderId, customerId,
                        key + title + "订阅消息推送异常：" + e.getClass().getSimpleName());
            } catch (Exception ignored) {
                // Logging must never break the committed business transition.
            }
        }
    }

    /** Shipment notice for a sales order; logs onto its share order if any. */
    public void notifyShipped(long merchantId, String orderNo, String carrier, String tracking) {
        try {
            var row = jdbc.query("""
                    SELECT o.customer_id, o.payable_amount, so.id
                    FROM sales_order o
                    LEFT JOIN share_order so
                      ON so.merchant_id=o.merchant_id AND so.sales_order_id=o.id
                    WHERE o.merchant_id=? AND o.order_no=?
                    """, r -> r.next()
                    ? new Object[]{r.getLong(1), r.getBigDecimal(2),
                            r.getObject(3) == null ? null : r.getLong(3)}
                    : null, merchantId, orderNo);
            if (row == null) return;
            notify("SHIPPED", merchantId, (Long) row[2], (Long) row[0], "已发货",
                    truncate((carrier == null ? "" : carrier) + " " + tracking, 20),
                    (BigDecimal) row[1], orderNo);
        } catch (Exception e) {
            log.warn("shipped subscribe notify {} failed: {}",
                    orderNo, e.getClass().getSimpleName());
        }
    }

    private void record(long merchantId, Long shareOrderId, long customerId, String detail) {
        if (shareOrderId != null)
            ShareOrderHooks.log(jdbc, merchantId, shareOrderId, null, customerId,
                    "SYSTEM", null, "SUBSCRIBE_NOTIFY", detail);
        log.info("subscribe notify shareOrder={}: {}", shareOrderId, detail);
    }

    private synchronized String accessToken() throws Exception {
        if (token != null && Instant.now().isBefore(tokenExpires)) return token;
        JsonNode r = post("/cgi-bin/stable_token", Map.of(
                "grant_type", "client_credential", "appid", appId,
                "secret", appSecret, "force_refresh", false));
        String value = r.path("access_token").asText("");
        long expiresIn = r.path("expires_in").asLong(0);
        if (value.isBlank() || expiresIn <= 120)
            throw new IllegalStateException("微信凭证获取失败");
        token = value;
        tokenExpires = Instant.now().plusSeconds(Math.min(7200, expiresIn) - 90);
        return token;
    }

    private JsonNode post(String path, Map<String, ?> payload) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("https://api.weixin.qq.com" + path))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload)))
                .build();
        HttpResponse<byte[]> response = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() != 200 || response.body().length > 1024 * 1024)
            throw new IllegalStateException("微信订阅消息请求失败");
        return json.readTree(response.body());
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private static String truncate(String value, int max) {
        if (value == null) return "";
        String trimmed = value.trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
    }
}
