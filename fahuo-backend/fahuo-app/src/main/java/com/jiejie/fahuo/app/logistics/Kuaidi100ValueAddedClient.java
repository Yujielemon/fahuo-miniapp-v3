package com.jiejie.fahuo.app.logistics;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * V49: Kuaidi100 value-added API client.
 *
 * <p>Covers the light-weight stdio APIs (carrier auto-detect, price estimate),
 * the label/order family (time estimate, intercept, custom print, back order),
 * the poll family (map track) and the SMS API. It reuses the existing key /
 * secret / customer credentials; only the SMS userid is a separate credential.
 * Signatures reuse {@link Kuaidi100ElectronicWaybillClient#sign} and
 * {@link Kuaidi100LogisticsHttpClient#signQuery} instead of re-implementing them.
 *
 * <p>Response shapes follow the official docs (URLs in docs/56). Where a doc
 * leaves a field ambiguous the parser is defensive: it accepts the documented
 * shape plus the obvious variants (array vs object wrapper, string vs numeric
 * flags) and fails with a clear message otherwise. Nothing here calls a real
 * endpoint in tests; see FakeKuaidi100ValueAddedClient.
 */
@Component
public class Kuaidi100ValueAddedClient {
    private static final Logger log = LoggerFactory.getLogger(Kuaidi100ValueAddedClient.class);
    private static final ZoneOffset CHINA_OFFSET = ZoneOffset.ofHours(8);
    private static final DateTimeFormatter KUAIDI_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** Carriers the reachable.do doc lists as supported (section 1.8). */
    public static final List<String> REACHABLE_SUPPORTED_CARRIERS = List.of(
            "yuantong", "shunfeng", "jd", "zhongtong", "zhongtongkuaiyun", "shentong",
            "yunda", "ems", "jtexpress", "debangkuaidi", "youzhengguonei", "annengwuliu");

    /** Carriers the estimatePrice doc lists as supported. */
    public static final List<String> PRICE_SUPPORTED_CARRIERS = List.of(
            "shunfeng", "jd", "debangkuaidi", "yuantong", "zhongtong", "shentong",
            "yunda", "ems", "kuayue");

    /** Carriers the backOrder doc lists as supported. */
    public static final List<String> BACK_ORDER_SUPPORTED_CARRIERS = List.of(
            "shunfeng", "jd", "jingdongkuaiyun", "debangwuliu", "debangkuaidi", "kuayue",
            "ems", "zhongtongkuaiyun", "sxjdfreight", "kqtwl", "yundakuaiyun");

    private final String key;
    private final String secret;
    private final String customer;
    private final String labelOrderUrl;
    private final String autoNumberUrl;
    private final String estimatePriceUrl;
    private final String reachableUrl;
    private final String mapTrackUrl;
    private final String smsUrl;
    private final String smsUserid;
    private final ObjectMapper json;
    private final HttpClient http;

    public Kuaidi100ValueAddedClient(
            @Value("${fahuo.logistics.kuaidi100.key:}") String key,
            @Value("${fahuo.logistics.kuaidi100.secret:}") String secret,
            @Value("${fahuo.logistics.kuaidi100.customer:}") String customer,
            @Value("${fahuo.logistics.kuaidi100.label-order-url:https://api.kuaidi100.com/label/order}") String labelOrderUrl,
            @Value("${fahuo.logistics.kuaidi100.auto-number-url:https://api.kuaidi100.com/stdio/autoNumber}") String autoNumberUrl,
            @Value("${fahuo.logistics.kuaidi100.estimate-price-url:https://api.kuaidi100.com/stdio/estimatePrice}") String estimatePriceUrl,
            @Value("${fahuo.logistics.kuaidi100.reachable-url:https://api.kuaidi100.com/reachable.do}") String reachableUrl,
            @Value("${fahuo.logistics.kuaidi100.map-track-url:https://poll.kuaidi100.com/poll/maptrack.do}") String mapTrackUrl,
            @Value("${fahuo.logistics.kuaidi100.sms-url:https://apisms.kuaidi100.com/sms/send.do}") String smsUrl,
            @Value("${fahuo.logistics.kuaidi100.sms-userid:}") String smsUserid,
            ObjectMapper json) {
        this.key = trim(key);
        this.secret = trim(secret);
        this.customer = trim(customer);
        this.labelOrderUrl = trim(labelOrderUrl);
        this.autoNumberUrl = trim(autoNumberUrl);
        this.estimatePriceUrl = trim(estimatePriceUrl);
        this.reachableUrl = trim(reachableUrl);
        this.mapTrackUrl = trim(mapTrackUrl);
        this.smsUrl = trim(smsUrl);
        this.smsUserid = trim(smsUserid);
        this.json = json == null ? new ObjectMapper() : json;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public boolean enabled() {
        return StringUtils.hasText(key);
    }

    // ---- 智能单号识别：GET stdio/autoNumber?key=&kuaidiNum= ----

    public List<CarrierCandidate> detectCarrier(String trackingNo) {
        if (!enabled()) throw new IllegalStateException("快递100接口未启用或缺少企业版 Key");
        if (!StringUtils.hasText(trackingNo) || trackingNo.trim().length() > 64) {
            throw new IllegalArgumentException("快递单号无效");
        }
        String url = autoNumberUrl + (autoNumberUrl.contains("?") ? "&" : "?")
                + "key=" + encode(key) + "&kuaidiNum=" + encode(trackingNo.trim());
        JsonNode root = getJson(url, "智能单号识别");
        // Success is a JSON array [{comCode, name, ...}] (highest similarity first).
        // The doc also documents an {auto:[...]} wrapper; an error is an object
        // with result:false / returnCode (601 = not开通, needs a recharged query plan).
        JsonNode array = null;
        if (root.isArray()) array = root;
        else if (root.path("auto").isArray()) array = root.path("auto");
        else if (root.has("comCode")) array = json.createArrayNode().add(root);
        else if (root.has("result") && !root.path("result").asBoolean(true)) {
            throw new Kuaidi100ElectronicWaybillClient.ProviderRejectedException(
                    root.path("returnCode").asText(""),
                    sanitize(root.path("message").asText("智能单号识别失败")));
        }
        if (array == null) throw new IllegalStateException("智能单号识别响应格式无效");
        List<CarrierCandidate> candidates = new ArrayList<>();
        for (JsonNode item : array) {
            String com = text(item, "comCode");
            if (!StringUtils.hasText(com)) continue;
            String internal;
            try {
                internal = Kuaidi100LogisticsHttpClient.fromKuaidi100Code(com);
            } catch (IllegalArgumentException ignored) {
                internal = com.trim().toLowerCase(Locale.ROOT);
            }
            candidates.add(new CarrierCandidate(internal, com.trim().toLowerCase(Locale.ROOT),
                    text(item, "name")));
        }
        return candidates;
    }

    // ---- 智能时效预估：POST label/order method=time ----

    public EtaResult estimateTime(Map<String, Object> parameters) {
        requireSecret("时效预估");
        JsonNode root = invokeLabel("time", parameters);
        JsonNode data = root.path("data");
        if (!data.isObject()) throw new IllegalStateException("时效预估响应格式无效");
        return new EtaResult(
                text(data, "arrivalTime"),
                text(data, "deliveryExpendTime"),
                text(data, "totalTime"),
                text(data, "remainTime"),
                text(data, "fromName"),
                text(data, "toName"),
                data.path("predictedRoute"));
    }

    // ---- 价格预估：GET stdio/estimatePrice ----

    public List<PriceCombo> estimatePrice(String kuaidicom, String recAddr, String sendAddr, BigDecimal weight) {
        if (!enabled()) throw new IllegalStateException("快递100接口未启用或缺少企业版 Key");
        String com = Kuaidi100LogisticsHttpClient.toKuaidi100Code(kuaidicom);
        if (!StringUtils.hasText(recAddr) || !StringUtils.hasText(sendAddr)) {
            throw new IllegalArgumentException("收寄地址不能为空");
        }
        String url = estimatePriceUrl + (estimatePriceUrl.contains("?") ? "&" : "?")
                + "key=" + encode(key)
                + "&kuaidicom=" + encode(com)
                + "&recAddr=" + encode(recAddr.trim())
                + "&sendAddr=" + encode(sendAddr.trim())
                + "&weight=" + encode(weight == null ? "1" : weight.toPlainString());
        JsonNode root = getJson(url, "价格预估");
        if (root.has("success") && !root.path("success").asBoolean(false)) {
            throw new Kuaidi100ElectronicWaybillClient.ProviderRejectedException(
                    root.path("code").asText(""),
                    sanitize(root.path("message").asText("价格预估失败")));
        }
        JsonNode combos = root.path("data").path("combos");
        if (!combos.isArray()) throw new IllegalStateException("价格预估响应格式无效");
        List<PriceCombo> result = new ArrayList<>();
        for (JsonNode item : combos) {
            String priceText = text(item, "price");
            BigDecimal price = null;
            if (StringUtils.hasText(priceText)) {
                try { price = new BigDecimal(priceText.trim()); } catch (NumberFormatException ignored) { }
            }
            result.add(new PriceCombo(text(item, "expType"), text(item, "productName"), price));
        }
        return result;
    }

    // ---- 快递可用性：POST reachable.do method=reachable ----

    public ReachableResult reachable(Map<String, Object> parameters) {
        requireSecret("可用性查询");
        String com = String.valueOf(parameters.getOrDefault("kuaidicom", ""));
        if (!REACHABLE_SUPPORTED_CARRIERS.contains(com.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("该快递公司不支持可用性查询");
        }
        final String paramJson;
        try {
            paramJson = json.writeValueAsString(parameters);
        } catch (Exception ex) {
            throw new IllegalStateException("构造可用性查询参数失败", ex);
        }
        String timestamp = String.valueOf(System.currentTimeMillis());
        String sign = Kuaidi100ElectronicWaybillClient.sign(paramJson, timestamp, key, secret);
        String body = "method=" + encode("reachable")
                + "&key=" + encode(key)
                + "&sign=" + encode(sign)
                + "&t=" + encode(timestamp)
                + "&param=" + encode(paramJson);
        JsonNode root = postForm(reachableUrl, body, "可用性查询");
        if (!root.path("result").asBoolean(false)) {
            throw new Kuaidi100ElectronicWaybillClient.ProviderRejectedException(
                    root.path("returnCode").asText(""),
                    sanitize(root.path("message").asText("可用性查询失败")));
        }
        JsonNode toReachable = root.path("data").path("toReachable");
        if (!toReachable.isArray() || toReachable.size() == 0) {
            throw new IllegalStateException("可用性查询响应格式无效");
        }
        JsonNode first = toReachable.get(0);
        return new ReachableResult(
                text(first, "expressCode"),
                "1".equals(text(first, "reachable")),
                text(first, "reason"));
    }

    // ---- 地图轨迹：POST poll/maptrack.do ----

    public MapTrackResult mapTrack(String com, String num, String phone, String from, String to) {
        if (!enabled() || !StringUtils.hasText(customer)) {
            throw new IllegalStateException("快递100地图轨迹未启用或缺少 customer");
        }
        String carrier = Kuaidi100LogisticsHttpClient.toKuaidi100Code(com);
        Map<String, Object> param = new LinkedHashMap<>();
        param.put("com", carrier);
        param.put("num", num == null ? "" : num.trim());
        if (StringUtils.hasText(phone)) param.put("phone", phone.trim());
        param.put("from", from == null ? "" : from.trim());
        param.put("to", to == null ? "" : to.trim());
        param.put("resultv2", "7");
        param.put("show", "0");
        final String paramJson;
        try {
            paramJson = json.writeValueAsString(param);
        } catch (Exception ex) {
            throw new IllegalStateException("构造地图轨迹查询参数失败", ex);
        }
        String sign = Kuaidi100LogisticsHttpClient.signQuery(paramJson, key, customer);
        String body = "customer=" + encode(customer)
                + "&sign=" + encode(sign)
                + "&param=" + encode(paramJson);
        JsonNode root = postForm(mapTrackUrl, body, "地图轨迹查询");
        if (root.has("result") && !root.path("result").asBoolean(true)) {
            throw new Kuaidi100ElectronicWaybillClient.ProviderRejectedException(
                    root.path("returnCode").asText(""),
                    sanitize(root.path("message").asText("地图轨迹查询失败")));
        }
        String trailUrl = text(root, "trailUrl");
        if (StringUtils.hasText(trailUrl) && trailUrl.length() > 1024) trailUrl = null;
        List<MapNode> nodes = new ArrayList<>();
        JsonNode data = root.path("data");
        if (data.isArray()) {
            for (JsonNode item : data) {
                long time = parseTime(text(item, "ftime"), text(item, "time"));
                String description = Kuaidi100LogisticsHttpClient.sanitizeDescription(text(item, "context"));
                String location = text(item, "location");
                Double lng = null;
                Double lat = null;
                String areaCenter = text(item, "areaCenter");
                if (StringUtils.hasText(areaCenter)) {
                    String[] parts = areaCenter.split(",", 2);
                    if (parts.length == 2) {
                        try {
                            lng = Double.parseDouble(parts[0].trim());
                            lat = Double.parseDouble(parts[1].trim());
                        } catch (NumberFormatException ignored) { }
                    }
                }
                nodes.add(new MapNode(time, description, location, lng, lat));
            }
        }
        return new MapTrackResult(trailUrl, nodes, root.path("predictedRoute"));
    }

    // ---- 自定义打印：POST label/order method=custom ----

    public CustomPrintResult customPrint(Map<String, Object> parameters) {
        requireSecret("自定义打印");
        JsonNode root = invokeLabel("custom", parameters);
        JsonNode data = root.path("data");
        if (data.isTextual()) {
            // Some responses carry the label link as a plain string.
            return new CustomPrintResult(null, data.asText(null));
        }
        if (!data.isObject()) throw new IllegalStateException("自定义打印响应格式无效");
        String label = text(data, "label");
        if (StringUtils.hasText(label)) label = label.split(",", 2)[0].trim();
        return new CustomPrintResult(text(data, "taskId"), label);
    }

    // ---- 自定义打印复打：POST label/order method=printOld（提交后 2 天内可复打 10 次） ----

    public void printOld(String taskId, String siid) {
        requireSecret("自定义打印复打");
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("taskId", taskId);
        if (StringUtils.hasText(siid)) parameters.put("siid", siid.trim());
        invokeLabel("printOld", parameters);
    }

    // ---- 运单附件：POST label/order method=backOrder ----

    public List<AttachmentFile> backOrder(Map<String, Object> parameters) {
        requireSecret("运单附件查询");
        JsonNode root = invokeLabel("backOrder", parameters);
        JsonNode files = root.path("data").path("files");
        if (!files.isArray()) return List.of();
        List<AttachmentFile> result = new ArrayList<>();
        for (JsonNode item : files) {
            String url = text(item, "fileUrl");
            if (!StringUtils.hasText(url)) continue;
            result.add(new AttachmentFile(text(item, "fileType"), text(item, "fileName"), url.trim()));
        }
        return result;
    }

    // ---- 拦截改址：POST label/order method=interceptOrder ----

    public JsonNode interceptOrder(Map<String, Object> parameters) {
        requireSecret("拦截改址");
        return invokeLabel("interceptOrder", parameters);
    }

    // ---- 取消拦截 / 拦截状态：GET label/order，param 放 URL query，签名按未编码原文算 ----

    public JsonNode cancelInterceptOrder(Map<String, Object> parameters) {
        requireSecret("取消拦截");
        return invokeLabelGet("cancelInterceptOrder", parameters);
    }

    public JsonNode interceptStatus(Map<String, Object> parameters) {
        requireSecret("拦截状态查询");
        return invokeLabelGet("interceptStatus", parameters);
    }

    // ---- 短信：POST apisms.kuaidi100.com/sms/send.do，sign=MD5(key+userid) ----

    public void sendSms(String phone, String seller, String tid, Map<String, String> content, String outOrder) {
        if (!enabled()) throw new IllegalStateException("快递100短信未启用或缺少企业版 Key");
        if (!StringUtils.hasText(smsUserid)) throw new IllegalStateException("快递100短信 userid 未配置");
        if (!StringUtils.hasText(phone) || !StringUtils.hasText(tid)) {
            throw new IllegalArgumentException("短信手机号或模板 ID 无效");
        }
        if (!StringUtils.hasText(seller) || seller.trim().length() > 5) {
            throw new IllegalArgumentException("短信商户签名（seller）须为 1 至 5 字");
        }
        final String contentJson;
        try {
            contentJson = json.writeValueAsString(content == null ? Map.of() : content);
        } catch (Exception ex) {
            throw new IllegalStateException("构造短信模板变量失败", ex);
        }
        String sign = md5Hex(key + smsUserid).toUpperCase(Locale.ROOT);
        String body = "sign=" + encode(sign)
                + "&userid=" + encode(smsUserid)
                + "&seller=" + encode(seller.trim())
                + "&phone=" + encode(phone.trim())
                + "&tid=" + encode(tid.trim())
                + "&content=" + encode(contentJson)
                + "&outorder=" + encode(outOrder == null ? "" : outOrder.trim());
        JsonNode root = postForm(smsUrl, body, "短信发送");
        boolean ok = root.path("status").asBoolean(false)
                || root.path("result").asBoolean(false)
                || "200".equals(root.path("returnCode").asText(""));
        if (!ok) {
            throw new Kuaidi100ElectronicWaybillClient.ProviderRejectedException(
                    root.path("returnCode").asText(""),
                    sanitize(root.path("message").asText("短信发送失败")));
        }
    }

    // ---- label/order family transport (POST form method/key/sign/t/param) ----

    private JsonNode invokeLabel(String method, Map<String, Object> parameters) {
        final String param;
        try {
            param = json.writeValueAsString(parameters);
        } catch (Exception ex) {
            throw new IllegalStateException("构造快递100请求失败", ex);
        }
        String timestamp = String.valueOf(System.currentTimeMillis());
        String sign = Kuaidi100ElectronicWaybillClient.sign(param, timestamp, key, secret);
        String body = "method=" + encode(method)
                + "&key=" + encode(key)
                + "&sign=" + encode(sign)
                + "&t=" + encode(timestamp)
                + "&param=" + encode(param);
        JsonNode root = postForm(labelOrderUrl, body, "快递100增值接口");
        boolean success = root.path("success").asBoolean(false);
        String code = root.path("code").asText("");
        if (!success || (!"200".equals(code) && !"30011".equals(code))) {
            throw new Kuaidi100ElectronicWaybillClient.ProviderRejectedException(
                    code, sanitize(root.path("message").asText("快递100请求失败")));
        }
        return root;
    }

    private JsonNode invokeLabelGet(String method, Map<String, Object> parameters) {
        final String param;
        try {
            param = json.writeValueAsString(parameters);
        } catch (Exception ex) {
            throw new IllegalStateException("构造快递100请求失败", ex);
        }
        String timestamp = String.valueOf(System.currentTimeMillis());
        // The signature is computed over the raw (un-encoded) param JSON.
        String sign = Kuaidi100ElectronicWaybillClient.sign(param, timestamp, key, secret);
        String url = labelOrderUrl + (labelOrderUrl.contains("?") ? "&" : "?")
                + "method=" + encode(method)
                + "&key=" + encode(key)
                + "&sign=" + encode(sign)
                + "&t=" + encode(timestamp)
                + "&param=" + encode(param);
        JsonNode root = getJson(url, "快递100增值接口");
        boolean success = root.path("success").asBoolean(false);
        String code = root.path("code").asText("");
        if (!success && !"200".equals(code)) {
            throw new Kuaidi100ElectronicWaybillClient.ProviderRejectedException(
                    code, sanitize(root.path("message").asText("快递100请求失败")));
        }
        return root;
    }

    private JsonNode getJson(String url, String what) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .GET()
                    .build();
            HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200 || response.body().length == 0 || response.body().length > 1024 * 1024) {
                throw new IllegalStateException("快递100" + what + " HTTP 响应异常，HTTP=" + response.statusCode());
            }
            JsonNode root = json.readTree(response.body());
            if (root == null) throw new IllegalStateException("快递100" + what + "响应格式无效");
            return root;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("快递100" + what + "请求中断", ex);
        } catch (IllegalStateException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("快递100" + what + "网络请求失败", ex);
        }
    }

    private JsonNode postForm(String url, String formBody, String what) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(25))
                    .header("Content-Type", "application/x-www-form-urlencoded;charset=UTF-8")
                    .POST(HttpRequest.BodyPublishers.ofString(formBody, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200 || response.body().length == 0 || response.body().length > 1024 * 1024) {
                throw new IllegalStateException("快递100" + what + " HTTP 响应异常，HTTP=" + response.statusCode());
            }
            JsonNode root = json.readTree(response.body());
            if (root == null || !root.isObject()) throw new IllegalStateException("快递100" + what + "响应格式无效");
            return root;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("快递100" + what + "请求中断", ex);
        } catch (IllegalStateException ex) {
            throw ex;
        } catch (Exception ex) {
            if (ex instanceof Kuaidi100ElectronicWaybillClient.ProviderRejectedException rejected) throw rejected;
            throw new IllegalStateException("快递100" + what + "网络请求失败", ex);
        }
    }

    private void requireSecret(String what) {
        if (!enabled() || !StringUtils.hasText(secret)) {
            throw new IllegalStateException("快递100" + what + "未启用或缺少企业版 Key/Secret");
        }
    }

    private static long parseTime(String ftime, String time) {
        String candidate = StringUtils.hasText(ftime) ? ftime.trim() : (time == null ? "" : time.trim());
        if (!StringUtils.hasText(candidate)) return 0L;
        try {
            return LocalDateTime.parse(candidate, KUAIDI_TIME).toEpochSecond(CHINA_OFFSET);
        } catch (Exception ex) {
            return 0L;
        }
    }

    private static String md5Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("MD5").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception ex) {
            throw new IllegalStateException("MD5 计算失败", ex);
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || value.isNull() ? null : value.asText(null);
    }

    private static String sanitize(String value) {
        if (!StringUtils.hasText(value)) return "快递100请求失败";
        String safe = value.replaceAll("[\\r\\n\\t]+", " ").trim();
        return safe.length() > 200 ? safe.substring(0, 200) : safe;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    public record CarrierCandidate(String carrierCode, String kuaidi100Code, String carrierName) {}
    public record EtaResult(String arrivalTime, String deliveryExpendTimeDays, String totalTimeHours,
                            String remainTimeHours, String fromName, String toName, JsonNode predictedRoute) {}
    public record PriceCombo(String expType, String productName, BigDecimal price) {}
    public record ReachableResult(String expressCode, boolean reachable, String reason) {}
    public record MapNode(long time, String description, String location, Double lng, Double lat) {}
    public record MapTrackResult(String trailUrl, List<MapNode> nodes, JsonNode predictedRoute) {}
    public record CustomPrintResult(String taskId, String labelUrl) {}
    public record AttachmentFile(String fileType, String fileName, String fileUrl) {}
}
