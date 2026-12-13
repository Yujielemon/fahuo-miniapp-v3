package com.jiejie.fahuo.app.logistics;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.wechat.WechatLogisticsGateway.Track;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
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
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Component
public class Kuaidi100LogisticsHttpClient implements Kuaidi100LogisticsGateway {
    private static final Logger log = LoggerFactory.getLogger(Kuaidi100LogisticsHttpClient.class);
    private static final ZoneOffset CHINA_OFFSET = ZoneOffset.ofHours(8);
    private static final DateTimeFormatter KUAIDI_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private static final Map<String, String> TO_KUAIDI100_COM = Map.ofEntries(
            Map.entry("SF","shunfeng"), Map.entry("shunfeng","shunfeng"),
            Map.entry("ZTO","zhongtong"), Map.entry("zhongtong","zhongtong"),
            Map.entry("YTO","yuantong"), Map.entry("yuantong","yuantong"),
            Map.entry("STO","shentong"), Map.entry("shentong","shentong"),
            Map.entry("YUNDA","yunda"), Map.entry("yunda","yunda"),
            Map.entry("JD","jd"), Map.entry("jd","jd"),
            Map.entry("EMS","ems"), Map.entry("JT","jtexpress"), Map.entry("jtexpress","jtexpress"),
            Map.entry("annengwuliu","annengwuliu"), Map.entry("baishiwuliu","baishiwuliu"),
            Map.entry("baitengwuliu","baitengwuliu"), Map.entry("benniaosuyun","benniaosuyun"),
            Map.entry("cccc58","cccc58"), Map.entry("cdxinchen56","cdxinchen56"),
            Map.entry("cfss","cfss"), Map.entry("chaoyun","chaoyun"), Map.entry("czlbwl","czlbwl"),
            Map.entry("debangkuaidi","debangkuaidi"), Map.entry("debangwuliu","debangwuliu"),
            Map.entry("douyue","douyue"), Map.entry("dsukuaidi","dsukuaidi"), Map.entry("dushisc","dushisc"),
            Map.entry("ewe","ewe"), Map.entry("fengwang","fengwang"), Map.entry("flysman","flysman"),
            Map.entry("frd","frd"), Map.entry("gaotian56","gaotian56"), Map.entry("honghua","honghua"),
            Map.entry("huisenky","huisenky"), Map.entry("huitongkuaidi","huitongkuaidi"),
            Map.entry("idamalu","idamalu"), Map.entry("jiayiwuliu","jiayiwuliu"),
            Map.entry("jiayunmeiwuliu","jiayunmeiwuliu"), Map.entry("jingdongkuaiyun","jingdongkuaiyun"),
            Map.entry("jinguangsudikuaijian","jinguangsudikuaijian"), Map.entry("kqtwl","kqtwl"),
            Map.entry("kuayue","kuayue"), Map.entry("lbex","lbex"), Map.entry("lianhaowuliu","lianhaowuliu"),
            Map.entry("nezhasuyun","nezhasuyun"), Map.entry("pjbest","pjbest"), Map.entry("rongyu","rongyu"),
            Map.entry("shengtai","shengtai"), Map.entry("shunfengkuaiyun","shunfengkuaiyun"),
            Map.entry("shunfenglengyun","shunfenglengyun"), Map.entry("suer","suer"), Map.entry("sunjex","sunjex"),
            Map.entry("suteng","suteng"), Map.entry("sxjdfreight","sxjdfreight"), Map.entry("tiandihuayu","tiandihuayu"),
            Map.entry("weitepai","weitepai"), Map.entry("xinfengwuliu","xinfengwuliu"), Map.entry("xlair","xlair"),
            Map.entry("yimidida","yimidida"), Map.entry("youshuwuliu","youshuwuliu"),
            Map.entry("youzhengdsbk","youzhengdsbk"), Map.entry("youzhengguonei","youzhengguonei"),
            Map.entry("ytchengnuoda","ytchengnuoda"), Map.entry("yuantongguoji","yuantongguoji"),
            Map.entry("yundadiantongda","yundadiantongda"), Map.entry("yundakuaiyun","yundakuaiyun"),
            Map.entry("yztex","yztex"), Map.entry("zhaijisong","zhaijisong"), Map.entry("zhengqian","zhengqian"),
            Map.entry("zhongtongkuaiyun","zhongtongkuaiyun"), Map.entry("zhongyouex","zhongyouex"),
            Map.entry("datianwuliu","datianwuliu"), Map.entry("city56","city56"),
            Map.entry("pingandatengfei","pingandatengfei"), Map.entry("rcwl","rcwl"),
            Map.entry("quanyikuaidi","quanyikuaidi"), Map.entry("danniao","danniao"),
            Map.entry("drxb","drxb"), Map.entry("feisu","feisu"), Map.entry("kaiyuan","kaiyuan")
    );

    private static final Map<String, String> FROM_KUAIDI100_COM = Map.of(
            "shunfeng", "SF", "zhongtong", "ZTO", "yuantong", "YTO", "shentong", "STO",
            "yunda", "YUNDA", "jd", "JD", "ems", "EMS", "jtexpress", "JT"
    );

    private final boolean enabled;
    private final boolean subscriptionEnabled;
    private final String customer;
    private final String key;
    private final String callbackUrl;
    private final String salt;
    private final String queryUrl;
    private final String pollUrl;
    private final ObjectMapper json;
    private final HttpClient http;

    @Autowired
    public Kuaidi100LogisticsHttpClient(
            @Value("${fahuo.logistics.kuaidi100.enabled:false}") boolean enabled,
            @Value("${fahuo.logistics.kuaidi100.subscription-enabled:false}") boolean subscriptionEnabled,
            @Value("${fahuo.logistics.kuaidi100.customer:}") String customer,
            @Value("${fahuo.logistics.kuaidi100.key:}") String key,
            @Value("${fahuo.logistics.kuaidi100.callback-url:}") String callbackUrl,
            @Value("${fahuo.logistics.kuaidi100.salt:}") String salt,
            @Value("${fahuo.logistics.kuaidi100.query-url:https://poll.kuaidi100.com/poll/query.do}") String queryUrl,
            @Value("${fahuo.logistics.kuaidi100.poll-url:https://poll.kuaidi100.com/poll}") String pollUrl,
            ObjectMapper json
    ) {
        this.enabled = enabled;
        this.subscriptionEnabled = subscriptionEnabled;
        this.customer = trim(customer);
        this.key = trim(key);
        this.callbackUrl = trim(callbackUrl);
        this.salt = trim(salt);
        this.queryUrl = trim(queryUrl);
        this.pollUrl = trim(pollUrl);
        this.json = json == null ? new ObjectMapper() : json;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Override
    public boolean enabled() {
        return enabled && StringUtils.hasText(customer) && StringUtils.hasText(key) && isKuaidi100PollEndpoint(queryUrl);
    }

    @Override
    public boolean subscriptionEnabled() {
        return subscriptionEnabled && enabled() && isKuaidi100PollEndpoint(pollUrl) && isHttpsEndpoint(callbackUrl) && StringUtils.hasText(salt);
    }

    @Override
    public boolean callbackEnabled() {
        return enabled && StringUtils.hasText(salt);
    }

    @Override
    public List<Track> query(String carrierCode, String trackingNo, String recipientPhone) {
        if (!enabled()) {
            throw new IllegalStateException("快递100查询未启用");
        }
        String com = toKuaidi100Code(carrierCode);
        String num = normalizeTracking(trackingNo);

        Map<String, Object> param = new LinkedHashMap<>();
        param.put("com", com);
        param.put("num", num);
        String phone = sanitizePhone(recipientPhone);
        if (Set.of("shunfeng","zhongtong").contains(com) && !StringUtils.hasText(phone)) {
            throw new IllegalArgumentException("顺丰和中通查询必须提供寄件人或收件人手机号（可使用虚拟号后四位）");
        }
        if (StringUtils.hasText(phone)) {
            param.put("phone", phone);
        }
        param.put("resultv2", "1");

        final String paramJson;
        try {
            paramJson = json.writeValueAsString(param);
        } catch (Exception ex) {
            throw new IllegalStateException("构造快递100查询参数失败", ex);
        }

        String sign = signQuery(paramJson, key, customer);
        String form = "customer=" + urlEncode(customer)
                + "&sign=" + urlEncode(sign)
                + "&param=" + urlEncode(paramJson);

        JsonNode root = postForm(queryUrl, form);
        return parseQueryResponse(root, com, num);
    }

    @Override
    public void subscribe(String carrierCode, String trackingNo, String recipientPhone, String toAddress) {
        if (!subscriptionEnabled()) {
            return;
        }
        String com = toKuaidi100Code(carrierCode);
        String num = normalizeTracking(trackingNo);

        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("callbackurl", callbackUrl);
        parameters.put("salt", salt);
        parameters.put("resultv2", "1");
        String phone = sanitizePhone(recipientPhone);
        if (Set.of("shunfeng","zhongtong").contains(com) && !StringUtils.hasText(phone)) {
            throw new IllegalArgumentException("顺丰和中通订阅必须提供寄件人或收件人手机号（可使用虚拟号后四位）");
        }
        if (StringUtils.hasText(phone)) {
            parameters.put("phone", phone);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("company", com);
        body.put("number", num);
        if (StringUtils.hasText(toAddress)) {
            String safeTo = toAddress.trim();
            body.put("to", safeTo.length() > 100 ? safeTo.substring(0, 100) : safeTo);
        }
        body.put("key", key);
        body.put("parameters", parameters);

        final String paramJson;
        try {
            paramJson = json.writeValueAsString(body);
        } catch (Exception ex) {
            throw new IllegalStateException("构造快递100订阅参数失败", ex);
        }

        String form = "schema=json&param=" + urlEncode(paramJson);
        JsonNode root = postForm(pollUrl, form);
        if (!root.path("result").asBoolean(false)) {
            String code = root.path("returnCode").asText("");
            // 501 表示重复订阅（此前已订阅过相同单号），视为幂等成功
            if (!"501".equals(code)) {
                throw new IllegalStateException("快递100订阅失败: " + code);
            }
        }
    }

    @Override
    public boolean verifyCallbackSign(String rawParam, String sign) {
        if (!callbackEnabled() || !StringUtils.hasText(rawParam) || !StringUtils.hasText(sign)) {
            return false;
        }
        String expected = md5Hex(rawParam + salt).toLowerCase(Locale.ROOT);
        String actual = sign.trim().toLowerCase(Locale.ROOT);
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8)
        );
    }

    @Override
    public CallbackPayload parseCallback(String rawParam) {
        try {
            JsonNode root = json.readTree(rawParam);
            JsonNode lastResult = root.path("lastResult");
            if (!lastResult.isObject()) {
                String callbackStatus = root.path("status").asText("");
                // Terminal monitor notifications may carry no track payload; acknowledge them without retry loops.
                if ("abort".equalsIgnoreCase(callbackStatus) || "shutdown".equalsIgnoreCase(callbackStatus)) {
                    return null;
                }
                throw new IllegalStateException("快递100回调缺少 lastResult");
            }
            List<Track> tracks = parseTracksNode(lastResult);
            if (tracks.isEmpty()) {
                return null;
            }
            String com = lastResult.path("com").asText("");
            String nu = normalizeTracking(lastResult.path("nu").asText(""));
            String carrierCode = fromKuaidi100Code(com);
            return new CallbackPayload(carrierCode, nu, tracks);
        } catch (IllegalStateException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("解析快递100回调失败", ex);
        }
    }

    public static String signQuery(String paramJson, String key, String customer) {
        return md5Hex(paramJson + key + customer).toUpperCase(Locale.ROOT);
    }

    public static String toKuaidi100Code(String carrierCode) {
        if (!StringUtils.hasText(carrierCode)) {
            throw new IllegalArgumentException("快递公司编码不能为空");
        }
        String normalized=carrierCode.trim().toLowerCase(Locale.ROOT);
        String mapped=TO_KUAIDI100_COM.get(normalized.toUpperCase(Locale.ROOT));
        if(mapped==null)mapped=TO_KUAIDI100_COM.get(normalized);
        // Kuaidi100 carrier codes are canonical lower-case identifiers. The enabled
        // database dictionary validates the code; pass-through keeps new carriers usable
        // without another Java mapping release.
        if(mapped==null&&normalized.matches("[a-z0-9]{2,24}"))return normalized;
        if(mapped==null)throw new IllegalArgumentException("暂不支持该快递公司: " + carrierCode);
        return mapped;
    }

    public static String fromKuaidi100Code(String com) {
        if (!StringUtils.hasText(com)) {
            throw new IllegalArgumentException("快递100公司编码不能为空");
        }
        String normalized=com.trim().toLowerCase(Locale.ROOT);
        String legacy=FROM_KUAIDI100_COM.get(normalized);
        if(legacy!=null)return legacy;
        if(TO_KUAIDI100_COM.containsValue(normalized))return normalized;
        if(normalized.matches("[a-z0-9]{2,24}"))return normalized;
        throw new IllegalArgumentException("未知快递100公司编码: " + com);
    }

    static List<Track> parseQueryResponse(JsonNode root, String expectedCom, String expectedNu) {
        if (root == null || !root.isObject()) {
            throw new IllegalStateException("快递100响应无效");
        }
        String status = root.path("status").asText("");
        if (!"200".equals(status)) {
            String message = root.path("message").asText("查询失败");
            log.warn("Kuaidi100 query returned non-200 status={}, message={}", status, sanitizeDescription(message));
            throw new IllegalStateException("快递100查询未返回有效结果");
        }
        String com = root.path("com").asText("");
        String nu = root.path("nu").asText("");
        if ((StringUtils.hasText(com) && !expectedCom.equalsIgnoreCase(com))
                || (StringUtils.hasText(nu) && !expectedNu.equalsIgnoreCase(nu.trim()))) {
            throw new IllegalStateException("快递100运单身份不一致");
        }
        return parseTracksNode(root);
    }

    static List<Track> parseTracksNode(JsonNode node) {
        JsonNode data = node.path("data");
        if (!data.isArray() || data.size() > 200) {
            throw new IllegalStateException("快递100轨迹格式无效");
        }
        int overallState = parseInt(node.path("state").asText("-1"), -1);
        List<Track> tracks = new ArrayList<>();
        for (int i = 0; i < data.size(); i++) {
            JsonNode item = data.get(i);
            long time = parseTime(item.path("ftime").asText(""), item.path("time").asText(""));
            if (time <= 0) {
                continue;
            }
            String rawContext = item.path("context").asText("");
            String itemStatus = item.path("status").asText("");
            int actionType = mapActionType(i == 0 ? overallState : -1, itemStatus, rawContext);
            String description = sanitizeDescription(rawContext);
            tracks.add(new Track(time, actionType, description));
        }
        return tracks.stream()
                .distinct()
                .sorted(Comparator.comparingLong(Track::time).reversed())
                .toList();
    }

    private static int mapActionType(int latestState, String itemStatus, String context) {
        String text = (itemStatus + " " + context).trim();
        if (text.contains("退签") || text.contains("拒收") || text.contains("拒签")
                || text.contains("签收失败") || text.contains("无法签收")
                || text.contains("不能签收")) return 300004;
        // Signed is irreversible downstream (package/task/order completion and
        // the V49 signed SMS share this predicate), so never infer it from a
        // bare "签收" substring: "等待签收/未签收/签收异常" must not sign.
        // Trust the provider state code (3 = signed) first; text only counts
        // for completed-signing phrasing with no negation present.
        boolean negated = text.contains("未签收") || text.contains("等待签收")
                || text.contains("待签收") || text.contains("签收异常")
                || text.contains("签收中") || text.contains("请签收");
        boolean signedText = "签收".equals(itemStatus.trim())
                || text.contains("已签收") || text.contains("签收成功")
                || text.contains("成功签收") || text.contains("本人签收")
                || text.contains("代签收") || text.contains("签收人");
        if (!negated && (latestState == 3 || signedText)) return 300003;
        if (text.contains("派送") || text.contains("派件") || latestState == 5) return 300002;
        if (text.contains("揽收") || text.contains("收件") || latestState == 1) return 100001;
        if (text.contains("疑难") || text.contains("滞留") || text.contains("退回") || latestState == 2 || latestState == 6) {
            return 400002;
        }
        return 200001;
    }

    static String sanitizeDescription(String raw) {
        if (!StringUtils.hasText(raw)) {
            return "物流状态更新";
        }
        String masked = raw.replaceAll("(?<!\\d)(1[3-9]\\d)(\\d{4})(\\d{4})(?!\\d)", "$1****$3")
                .replaceAll("[\\r\\n\\t]+", " ")
                .trim();
        if (masked.isEmpty()) {
            return "物流状态更新";
        }
        return masked.length() > 120 ? masked.substring(0, 120) : masked;
    }

    private static long parseTime(String ftime, String time) {
        String candidate = StringUtils.hasText(ftime) ? ftime.trim() : (time == null ? "" : time.trim());
        if (!StringUtils.hasText(candidate)) {
            return 0L;
        }
        try {
            LocalDateTime ldt = LocalDateTime.parse(candidate, KUAIDI_TIME);
            long epoch = ldt.toEpochSecond(CHINA_OFFSET);
            if (epoch <= 0 || epoch > Instant.now().plusSeconds(86400).getEpochSecond()) {
                return 0L;
            }
            return epoch;
        } catch (Exception ex) {
            return 0L;
        }
    }

    private JsonNode postForm(String url, String formBody) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/x-www-form-urlencoded;charset=UTF-8")
                    .POST(HttpRequest.BodyPublishers.ofString(formBody, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200 || response.body().length > 1024 * 1024) {
                throw new IllegalStateException("快递100 HTTP 状态异常: " + response.statusCode());
            }
            return json.readTree(response.body());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("快递100请求中断", ex);
        } catch (IllegalStateException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("快递100网络请求失败", ex);
        }
    }

    private static String md5Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("MD5").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception ex) {
            throw new IllegalStateException("MD5 计算失败", ex);
        }
    }

    private static String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String normalizeTracking(String trackingNo) {
        if (!StringUtils.hasText(trackingNo)) {
            throw new IllegalStateException("运单号不能为空");
        }
        return trackingNo.trim().toUpperCase(Locale.ROOT);
    }

    static String sanitizePhone(String phone) {
        if (!StringUtils.hasText(phone)) return "";
        String value=phone.trim();
        int virtualSeparator=value.lastIndexOf('-');
        if(virtualSeparator>=0&&virtualSeparator<value.length()-1) {
            String prefix=value.substring(0,virtualSeparator);
            String prefixDigits=prefix.replaceAll("[^0-9]","");
            String suffix=value.substring(virtualSeparator+1).replaceAll("[^0-9]","");
            // A virtual number is typically "main-number-last4" or a masked number
            // ending in "-last4". Do not truncate an ordinary hyphen-formatted phone.
            if(suffix.length()==4&&(prefixDigits.length()>=11||prefix.matches("(?i).*[x*].*")))return suffix;
        }
        return value.replaceAll("[^0-9]", "");
    }

    private static int parseInt(String value, int fallback) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private static boolean isHttpsEndpoint(String value) {
        if (!StringUtils.hasText(value)) return false;
        try {
            URI uri = URI.create(value.trim());
            return "https".equalsIgnoreCase(uri.getScheme()) && StringUtils.hasText(uri.getHost());
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }

    private static boolean isKuaidi100PollEndpoint(String value) {
        if(!isHttpsEndpoint(value))return false;
        try {
            URI uri=URI.create(value.trim());
            return "poll.kuaidi100.com".equalsIgnoreCase(uri.getHost());
        } catch(IllegalArgumentException exception) {
            return false;
        }
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }
}
