package com.jiejie.fahuo.app.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
 * One-shot WeChat subscribe-message push for a rejected share order.
 *
 * Called once, after the review transaction commits, on the single
 * PENDING_REVIEW -> REJECTED transition (a second review conflicts, so
 * this cannot fire twice for one share order). Every outcome is written
 * to share_order_log; nothing here throws into the review flow: when the
 * template id is not configured yet, or the consumer never authorised
 * the subscription, or WeChat rejects the send, the attempt is logged
 * and the rejection itself stands.
 *
 * Template data uses the generic keyword layout thing1/thing2/amount3/
 * time4; when the merchant picks the real template in the WeChat
 * console, align these keys with that template's keywords.
 */
@Service
public class WechatSubscribeMessageService {
    private static final Logger log = LoggerFactory.getLogger(WechatSubscribeMessageService.class);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final JdbcTemplate jdbc;
    private final String appId;
    private final String appSecret;
    private final String rejectTemplateId;
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private String token;
    private Instant tokenExpires = Instant.EPOCH;

    public WechatSubscribeMessageService(JdbcTemplate jdbc,
            @Value("${fahuo.consumer.wechat.app-id:}") String appId,
            @Value("${fahuo.consumer.wechat.app-secret:}") String appSecret,
            @Value("${fahuo.subscribe.reject-template-id:}") String rejectTemplateId) {
        this.jdbc = jdbc;
        this.appId = appId == null ? "" : appId.trim();
        this.appSecret = appSecret == null ? "" : appSecret.trim();
        this.rejectTemplateId = rejectTemplateId == null ? "" : rejectTemplateId.trim();
    }

    /** Never throws: log-only on missing config or any send failure. */
    public void notifyShareRejected(long merchantId, long shareOrderId, long customerId,
                                    String reason, BigDecimal paidAmount) {
        try {
            if (rejectTemplateId.isBlank() || appId.isBlank() || appSecret.isBlank()) {
                record(merchantId, shareOrderId, customerId,
                        "订阅消息模板未配置，驳回通知未推送（配置 WECHAT_SUBSCRIBE_REJECT_TEMPLATE_ID 后生效）");
                return;
            }
            String openid = jdbc.query(
                    "SELECT wx_openid FROM customer WHERE merchant_id=? AND id=?",
                    r -> r.next() ? r.getString(1) : null, merchantId, customerId);
            if (openid == null || openid.isBlank()) {
                record(merchantId, shareOrderId, customerId,
                        "消费者无微信 openid，驳回订阅消息未推送");
                return;
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("thing1", Map.of("value", "审核未通过"));
            data.put("thing2", Map.of("value", truncate(reason, 20)));
            data.put("amount3", Map.of("value",
                    (paidAmount == null ? "0.00" : paidAmount.toPlainString()) + "元"));
            data.put("time4", Map.of("value", LocalDateTime.now().format(TIME)));
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("touser", openid);
            payload.put("template_id", rejectTemplateId);
            payload.put("page", "pages/orders/index");
            payload.put("data", data);
            JsonNode result = post("/cgi-bin/message/subscribe/send?access_token="
                    + URLEncoder.encode(accessToken(), StandardCharsets.UTF_8), payload);
            int errcode = result.path("errcode").asInt(-1);
            if (errcode == 0) {
                record(merchantId, shareOrderId, customerId, "驳回订阅消息已推送");
            } else {
                // 43101 = consumer never authorised / quota used up.
                record(merchantId, shareOrderId, customerId,
                        "驳回订阅消息推送失败 errcode=" + errcode
                                + " errmsg=" + truncate(result.path("errmsg").asText(""), 120));
            }
        } catch (Exception e) {
            log.warn("share order {} reject subscribe push failed: {}",
                    shareOrderId, e.getClass().getSimpleName());
            try {
                record(merchantId, shareOrderId, customerId,
                        "驳回订阅消息推送异常：" + e.getClass().getSimpleName());
            } catch (Exception ignored) {
                // Logging must never break the already-committed rejection.
            }
        }
    }

    private void record(long merchantId, long shareOrderId, long customerId, String detail) {
        ShareOrderHooks.log(jdbc, merchantId, shareOrderId, null, customerId,
                "SYSTEM", null, "SUBSCRIBE_NOTIFY", detail);
        log.info("share order {} subscribe notify: {}", shareOrderId, detail);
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

    private static String truncate(String value, int max) {
        if (value == null) return "";
        String trimmed = value.trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
    }
}
