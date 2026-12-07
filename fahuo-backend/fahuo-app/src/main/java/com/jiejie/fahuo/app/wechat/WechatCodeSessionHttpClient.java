package com.jiejie.fahuo.app.wechat;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;

/**
 * Calls WeChat's server-side auth.code2Session API.
 * AppSecret is only read by the backend and is never included in application responses.
 */
@Component
public class WechatCodeSessionHttpClient implements WechatCodeSessionClient {
    private static final Logger log = LoggerFactory.getLogger(WechatCodeSessionHttpClient.class);

    private final RestClient restClient;
    private final String appId;
    private final String appSecret;
    private final ObjectMapper objectMapper;

    public WechatCodeSessionHttpClient(
            RestClient.Builder builder,
            @Value("${fahuo.consumer.wechat.app-id:}") String appId,
            @Value("${fahuo.consumer.wechat.app-secret:}") String appSecret,
            ObjectMapper objectMapper
    ) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofSeconds(3));
        requestFactory.setReadTimeout(Duration.ofSeconds(5));
        this.restClient = builder.requestFactory(requestFactory).build();
        this.appId = appId;
        this.appSecret = appSecret;
        this.objectMapper = objectMapper;
    }

    @Override
    public WechatCodeSession exchange(String code) {
        if (!StringUtils.hasText(appId) || !StringUtils.hasText(appSecret)) {
            throw new BusinessException(
                    "WECHAT_LOGIN_NOT_CONFIGURED",
                    "服务器尚未配置微信小程序 AppID 和 AppSecret",
                    503);
        }

        ResponseEntity<byte[]> httpResponse;
        try {
            httpResponse = restClient.get()
                    .uri(uriBuilder -> uriBuilder
                            .scheme("https")
                            .host("api.weixin.qq.com")
                            .path("/sns/jscode2session")
                            .queryParam("appid", appId)
                            .queryParam("secret", appSecret)
                            .queryParam("js_code", code)
                            .queryParam("grant_type", "authorization_code")
                            .build())
                    .retrieve()
                    // Read raw bytes first: WeChat or an upstream gateway may label JSON
                    // with a non-JSON Content-Type. Jackson parses the payload explicitly below.
                    .toEntity(byte[].class);
        } catch (RestClientResponseException ex) {
            // WeChat may return a non-2xx HTTP response. Parse only its documented
            // error fields; never log the raw body or request URI (both may contain secrets).
            byte[] errorBody = ex.getResponseBodyAsByteArray();
            WechatErrorDetails details = parseErrorDetails(objectMapper, errorBody);
            log.warn(
                    "WeChat code2Session HTTP error: httpStatus={}, contentType={}, bodyBytes={}, errcode={}, errmsg={}",
                    ex.getStatusCode().value(),
                    contentType(ex.getResponseHeaders()),
                    errorBody == null ? 0 : errorBody.length,
                    details.errCode(),
                    sanitizeErrorMessage(details.errMsg(), appSecret, code));
            throw new BusinessException(
                    "WECHAT_SERVICE_UNAVAILABLE",
                    "微信登录服务暂时不可用，请稍后重试",
                    502);
        } catch (RestClientException ex) {
            // Do not log exception messages or stack traces: they may include the request URI.
            Throwable rootCause = rootCause(ex);
            log.warn(
                    "WeChat code2Session client error: exceptionType={}, rootCauseType={}",
                    ex.getClass().getSimpleName(),
                    rootCause.getClass().getSimpleName());
            throw new BusinessException(
                    "WECHAT_SERVICE_UNAVAILABLE",
                    "微信登录服务暂时不可用，请稍后重试",
                    502);
        }

        byte[] responseBody = httpResponse.getBody();
        if (responseBody == null || responseBody.length == 0) {
            log.warn(
                    "WeChat code2Session empty response: httpStatus={}, contentType={}, bodyBytes=0",
                    httpResponse.getStatusCode().value(),
                    contentType(httpResponse.getHeaders()));
            throw new BusinessException(
                    "WECHAT_RESPONSE_INVALID",
                    "微信登录服务返回异常，请稍后重试",
                    502);
        }

        WechatCodeSessionResponse response;
        try {
            response = parseWechatResponse(objectMapper, responseBody);
        } catch (JsonProcessingException ex) {
            log.warn(
                    "WeChat code2Session response parse error: httpStatus={}, contentType={}, bodyBytes={}, exceptionType={}",
                    httpResponse.getStatusCode().value(),
                    contentType(httpResponse.getHeaders()),
                    responseBody.length,
                    ex.getClass().getSimpleName());
            throw new BusinessException(
                    "WECHAT_RESPONSE_INVALID",
                    "微信登录服务返回异常，请稍后重试",
                    502);
        }

        if (response == null) {
            throw new BusinessException(
                    "WECHAT_RESPONSE_INVALID",
                    "微信登录服务返回异常，请稍后重试",
                    502);
        }

        if (response.errCode() != null && response.errCode() != 0) {
            log.warn(
                    "WeChat code2Session business error: errcode={}, errmsg={}",
                    response.errCode(),
                    sanitizeErrorMessage(response.errmsg(), appSecret, code));
            if (response.errCode() == 40029 || response.errCode() == 40226) {
                throw BusinessException.unauthorized(
                        "WECHAT_CODE_INVALID", "微信登录凭证无效或已失效，请重新登录");
            }
            if (response.errCode() == 45011) {
                throw new BusinessException(
                        "WECHAT_RATE_LIMITED", "微信登录请求过于频繁，请稍后重试", 429);
            }
            throw new BusinessException(
                    "WECHAT_SERVICE_ERROR", "微信登录校验失败，请稍后重试", 502);
        }

        if (!StringUtils.hasText(response.openId())
                || !StringUtils.hasText(response.sessionKey())) {
            throw new BusinessException(
                    "WECHAT_RESPONSE_INVALID",
                    "微信登录服务未返回有效身份信息",
                    502);
        }

        return new WechatCodeSession(
                response.openId(),
                response.sessionKey(),
                response.unionId());
    }

    private static String contentType(HttpHeaders headers) {
        if (headers == null || headers.getContentType() == null) {
            return "unknown";
        }
        return headers.getContentType().toString();
    }

    static WechatCodeSessionResponse parseWechatResponse(ObjectMapper mapper, byte[] responseBody)
            throws JsonProcessingException {
        if (responseBody == null || responseBody.length == 0) {
            return null;
        }
        return mapper.readValue(responseBody, WechatCodeSessionResponse.class);
    }

    private static Throwable rootCause(Throwable throwable) {
        Throwable root = throwable;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root;
    }

    static WechatErrorDetails parseErrorDetails(ObjectMapper mapper, byte[] responseBody) {
        if (responseBody == null || responseBody.length == 0) {
            return new WechatErrorDetails(null, null);
        }
        try {
            JsonNode body = mapper.readTree(responseBody);
            if (body == null || !body.isObject()) {
                return new WechatErrorDetails(null, null);
            }
            JsonNode codeNode = body.get("errcode");
            Integer errCode = codeNode != null && codeNode.canConvertToInt()
                    ? codeNode.intValue() : null;
            JsonNode messageNode = body.get("errmsg");
            String errMsg = messageNode != null && messageNode.isTextual()
                    ? messageNode.textValue() : null;
            return new WechatErrorDetails(errCode, errMsg);
        } catch (Exception ignored) {
            // Malformed or non-JSON response bodies are intentionally not logged.
            return new WechatErrorDetails(null, null);
        }
    }

    static String sanitizeErrorMessage(String message, String appSecret, String code) {
        if (!StringUtils.hasText(message)) {
            return "n/a";
        }
        String safe = message;
        if (StringUtils.hasText(appSecret)) {
            safe = safe.replace(appSecret, "[REDACTED]");
        }
        if (StringUtils.hasText(code)) {
            safe = safe.replace(code, "[REDACTED]");
        }
        safe = safe.replaceAll("[\\r\\n\\t]+", " ")
                .replaceAll("(?i)(appsecret|secret|js_code|code|session_key|access_token|openid)\\s*[:=]\\s*[^,;\\s]+",
                        "$1=[REDACTED]")
                .replaceAll("https?://\\S+", "[URL]")
                .trim();
        return safe.length() > 160 ? safe.substring(0, 160) : safe;
    }

    record WechatErrorDetails(Integer errCode, String errMsg) {
    }

    record WechatCodeSessionResponse(
            String openid,
            @JsonProperty("session_key") String sessionKey,
            String unionid,
            Integer errcode,
            String errmsg
    ) {
        String openId() {
            return openid;
        }

        String unionId() {
            return unionid;
        }

        Integer errCode() {
            return errcode;
        }
    }
}
