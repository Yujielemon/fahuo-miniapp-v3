package com.jiejie.fahuo.app.logistics;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Kuaidi100 electronic waybill API client.
 * A timeout after an order request is an UNKNOWN outcome; callers must not blindly retry it.
 */
@Component
public class Kuaidi100ElectronicWaybillClient {
    private final boolean enabled;
    private final String key;
    private final String secret;
    private final String orderUrl;
    private final String cancelUrl;
    private final String reprintUrl;
    private final ObjectMapper json;
    private final HttpClient http;

    public Kuaidi100ElectronicWaybillClient(
            @Value("${fahuo.logistics.kuaidi100.label-enabled:false}") boolean enabled,
            @Value("${fahuo.logistics.kuaidi100.key:}") String key,
            @Value("${fahuo.logistics.kuaidi100.secret:}") String secret,
            @Value("${fahuo.logistics.kuaidi100.label-order-url:https://api.kuaidi100.com/label/order}") String orderUrl,
            @Value("${fahuo.logistics.kuaidi100.label-cancel-url:https://api.kuaidi100.com/label/order}") String cancelUrl,
            @Value("${fahuo.logistics.kuaidi100.label-reprint-url:https://api.kuaidi100.com/label/order}") String reprintUrl,
            ObjectMapper json) {
        this.enabled = enabled;
        this.key = trim(key);
        this.secret = trim(secret);
        this.orderUrl = trim(orderUrl);
        this.cancelUrl = trim(cancelUrl);
        this.reprintUrl = trim(reprintUrl);
        this.json = json == null ? new ObjectMapper() : json;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public boolean enabled() {
        return enabled && StringUtils.hasText(key) && StringUtils.hasText(secret)
                && isHttps(orderUrl) && isHttps(cancelUrl) && isHttps(reprintUrl);
    }

    public LabelOrderResponse order(Map<String, Object> parameters) {
        if (!enabled()) throw new IllegalStateException("快递100电子面单接口未启用或缺少企业版 API 凭证");
        JsonNode root = invoke("order", parameters, orderUrl);
        JsonNode data = root.path("data");
        String trackingNo = text(data, "kuaidinum");
        String taskId = text(data, "taskId");
        if (!StringUtils.hasText(trackingNo) || !StringUtils.hasText(taskId)) {
            // The remote service may have accepted the order even though the response is incomplete.
            throw new IllegalStateException("快递100返回成功/未知结果但未同时包含运单号和任务ID，请核对订单编号后再操作");
        }
        return new LabelOrderResponse(
                trackingNo.trim(),
                taskId.trim(),
                text(data, "kdComOrderNum"),
                safeLabelUrl(text(data, "label")),
                text(data, "bulkpen"),
                text(data, "expressCode"),
                text(data, "expressName"),
                root.path("code").asText("200"),
                root.path("message").asText("success")
        );
    }

    public void cancel(Map<String, Object> parameters) {
        if (!enabled()) throw new IllegalStateException("快递100电子面单接口未启用或缺少企业版 API 凭证");
        invoke("cancel", parameters, cancelUrl);
    }

    public void reprint(String taskId, String siid) {
        if (!enabled()) throw new IllegalStateException("快递100电子面单接口未启用或缺少企业版 API 凭证");
        if (!StringUtils.hasText(taskId) || taskId.length() > 64) {
            throw new IllegalArgumentException("快递100打印任务编号无效");
        }
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("taskId", taskId.trim());
        if (StringUtils.hasText(siid)) parameters.put("siid", siid.trim());
        invoke("printOld", parameters, reprintUrl);
    }

    private JsonNode invoke(String method, Map<String, Object> parameters, String endpoint) {
        final String param;
        try {
            param = json.writeValueAsString(parameters);
        } catch (Exception ex) {
            throw new IllegalStateException("构造快递100电子面单请求失败", ex);
        }
        String timestamp = String.valueOf(System.currentTimeMillis());
        String sign = sign(param, timestamp, key, secret);
        String body = "method=" + encode(method)
                + "&key=" + encode(key)
                + "&sign=" + encode(sign)
                + "&t=" + encode(timestamp)
                + "&param=" + encode(param);
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(25))
                    .header("Content-Type", "application/x-www-form-urlencoded;charset=UTF-8")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200 || response.body().length == 0 || response.body().length > 1024 * 1024) {
                throw new IllegalStateException("快递100电子面单 HTTP 响应异常，HTTP=" + response.statusCode());
            }
            JsonNode root = json.readTree(response.body());
            if (root == null || !root.isObject()) throw new IllegalStateException("快递100电子面单响应格式无效");
            boolean success = root.path("success").asBoolean(false);
            String code = root.path("code").asText("");
            if (!success || (!"200".equals(code) && !"30011".equals(code))) {
                String message = sanitize(root.path("message").asText("快递100请求失败"));
                throw new ProviderRejectedException(code, message);
            }
            return root;
        } catch (ProviderRejectedException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("快递100电子面单请求中断；如为下单请求，结果需要人工核对", ex);
        } catch (Exception ex) {
            if (ex instanceof IllegalStateException state) throw state;
            throw new IllegalStateException("快递100电子面单网络请求失败；如为下单请求，结果需要人工核对", ex);
        }
    }

    public static String sign(String param, String timestamp, String key, String secret) {
        return md5(param + timestamp + key + secret).toUpperCase(Locale.ROOT);
    }

    private static String md5(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("MD5").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(32);
            for (byte b : digest) out.append(String.format("%02x", b));
            return out.toString();
        } catch (Exception ex) {
            throw new IllegalStateException("快递100签名计算失败", ex);
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || value.isNull() ? null : value.asText(null);
    }

    private static String safeLabelUrl(String raw) {
        if (!StringUtils.hasText(raw)) return null;
        String first = raw.split(",", 2)[0].trim();
        try {
            URI uri = URI.create(first);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (host == null || !("api.kuaidi100.com".equalsIgnoreCase(host)
                    || "poll.kuaidi100.com".equalsIgnoreCase(host))) return null;
            if (!("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme))) return null;
            return first.length() <= 1024 ? first : null;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static String sanitize(String value) {
        if (!StringUtils.hasText(value)) return "快递100请求失败";
        String safe = value.replaceAll("[\\r\\n\\t]+", " ").trim();
        return safe.length() > 200 ? safe.substring(0, 200) : safe;
    }

    private static boolean isHttps(String value) {
        try {
            URI uri = URI.create(value);
            return "https".equalsIgnoreCase(uri.getScheme()) && StringUtils.hasText(uri.getHost())
                    && "api.kuaidi100.com".equalsIgnoreCase(uri.getHost());
        } catch (Exception ex) {
            return false;
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    public record LabelOrderResponse(
            String trackingNo, String taskId, String carrierOrderNo, String labelUrl,
            String bulkPen, String expressCode, String expressName, String providerCode, String providerMessage) {}

    public static final class ProviderRejectedException extends RuntimeException {
        private final String providerCode;
        public ProviderRejectedException(String providerCode, String message) {
            super(message);
            this.providerCode = providerCode == null ? "" : providerCode;
        }
        public String providerCode() { return providerCode; }
    }
}
