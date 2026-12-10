package com.jiejie.fahuo.app.wechat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.Instant;
import java.time.Duration;

/**
 * Exchanges a mini-program phone authorization code on the server.
 * AppSecret and access_token never leave this backend component.
 */
@Component
public class WechatPhoneNumberHttpClient implements WechatPhoneNumberClient {
    private final RestClient client;
    private final ObjectMapper mapper;
    private final String appId;
    private final String appSecret;
    private volatile CachedToken cachedToken;

    public WechatPhoneNumberHttpClient(
            RestClient.Builder builder,
            ObjectMapper mapper,
            @Value("${fahuo.consumer.wechat.app-id:}") String appId,
            @Value("${fahuo.consumer.wechat.app-secret:}") String appSecret) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofSeconds(3));
        requestFactory.setReadTimeout(Duration.ofSeconds(5));
        this.client = builder.requestFactory(requestFactory).build();
        this.mapper = mapper;
        this.appId = appId;
        this.appSecret = appSecret;
    }

    @Override
    public String exchange(String code) {
        if (!StringUtils.hasText(code) || code.length() > 512) {
            throw BusinessException.badRequest("WECHAT_PHONE_CODE_INVALID", "微信手机号授权凭证无效");
        }
        String token = accessToken();
        try {
            JsonNode response = client.post()
                    .uri("https://api.weixin.qq.com/wxa/business/getuserphonenumber?access_token={token}", token)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(java.util.Map.of("code", code.trim()))
                    .retrieve()
                    .body(JsonNode.class);
            if (response == null || response.path("errcode").asInt(-1) != 0) {
                throw new BusinessException("WECHAT_PHONE_EXCHANGE_FAILED", "微信手机号授权暂时不可用，请稍后重试", 502);
            }
            String phone = response.path("phone_info").path("phoneNumber").asText("");
            if (!phone.matches("[+0-9 -]{6,24}")) {
                throw new BusinessException("WECHAT_PHONE_RESPONSE_INVALID", "微信未返回有效手机号，请稍后重试", 502);
            }
            return phone.replaceAll("[ -]", "");
        } catch (BusinessException ex) {
            throw ex;
        } catch (RestClientException ex) {
            throw new BusinessException("WECHAT_PHONE_SERVICE_UNAVAILABLE", "微信手机号服务暂时不可用，请稍后重试", 502);
        }
    }

    private String accessToken() {
        CachedToken current = cachedToken;
        if (current != null && current.expiresAt().isAfter(Instant.now().plusSeconds(300))) {
            return current.value();
        }
        synchronized (this) {
            current = cachedToken;
            if (current != null && current.expiresAt().isAfter(Instant.now().plusSeconds(300))) {
                return current.value();
            }
            if (!StringUtils.hasText(appId) || !StringUtils.hasText(appSecret)) {
                throw new BusinessException("WECHAT_LOGIN_NOT_CONFIGURED", "服务器尚未配置微信小程序凭据", 503);
            }
            try {
                JsonNode response = client.get()
                        .uri("https://api.weixin.qq.com/cgi-bin/token?grant_type=client_credential&appid={appId}&secret={secret}", appId, appSecret)
                        .retrieve()
                        .body(JsonNode.class);
                String value = response == null ? "" : response.path("access_token").asText("");
                long expiresIn = response == null ? 0 : response.path("expires_in").asLong(0);
                if (!StringUtils.hasText(value) || expiresIn <= 300) {
                    throw new BusinessException("WECHAT_ACCESS_TOKEN_FAILED", "微信服务凭据获取失败，请稍后重试", 502);
                }
                cachedToken = new CachedToken(value, Instant.now().plusSeconds(expiresIn));
                return value;
            } catch (BusinessException ex) {
                throw ex;
            } catch (RestClientException ex) {
                throw new BusinessException("WECHAT_ACCESS_TOKEN_UNAVAILABLE", "微信服务暂时不可用，请稍后重试", 502);
            }
        }
    }

    private record CachedToken(String value, Instant expiresAt) {}
}
