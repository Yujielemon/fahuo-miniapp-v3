package com.jiejie.fahuo.app.wechat;

/**
 * Server-side exchange of a one-time wx.login code.
 * The session key must never be returned to the mini program or logged.
 */
@FunctionalInterface
public interface WechatCodeSessionClient {
    WechatCodeSession exchange(String code);

    record WechatCodeSession(
            String openId,
            String sessionKey,
            String unionId
    ) {
    }
}
