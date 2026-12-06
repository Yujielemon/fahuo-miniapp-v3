package com.jiejie.fahuo.app.wechat;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.Duration;

/**
 * Calls WeChat's server-side auth.code2Session API.
 * AppSecret is only read by the backend and is never included in application responses.
 */
@Component
public class WechatCodeSessionHttpClient implements WechatCodeSessionClient {
    private final RestClient restClient;
    private final String appId;
    private final String appSecret;

    public WechatCodeSessionHttpClient(
            RestClient.Builder builder,
            @Value("${fahuo.consumer.wechat.app-id:}") String appId,
            @Value("${fahuo.consumer.wechat.app-secret:}") String appSecret
    ) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofSeconds(3));
        requestFactory.setReadTimeout(Duration.ofSeconds(5));
        this.restClient = builder.requestFactory(requestFactory).build();
        this.appId = appId;
        this.appSecret = appSecret;
    }

    @Override
    public WechatCodeSession exchange(String code) {
        if (!StringUtils.hasText(appId) || !StringUtils.hasText(appSecret)) {
            throw new BusinessException(
                    "WECHAT_LOGIN_NOT_CONFIGURED",
                    "服务器尚未配置微信小程序 AppID 和 AppSecret",
                    503);
        }

        WechatCodeSessionResponse response;
        try {
            response = restClient.get()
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
                    .body(WechatCodeSessionResponse.class);
        } catch (RestClientException ex) {
            // Do not log the request URI: it contains the AppSecret and one-time code.
            throw new BusinessException(
                    "WECHAT_SERVICE_UNAVAILABLE",
                    "微信登录服务暂时不可用，请稍后重试",
                    502);
        }

        if (response == null) {
            throw new BusinessException(
                    "WECHAT_RESPONSE_INVALID",
                    "微信登录服务返回异常，请稍后重试",
                    502);
        }

        if (response.errCode() != null && response.errCode() != 0) {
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

    private record WechatCodeSessionResponse(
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
