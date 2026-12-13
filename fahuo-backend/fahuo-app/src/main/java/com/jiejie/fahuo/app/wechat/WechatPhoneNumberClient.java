package com.jiejie.fahuo.app.wechat;

/** Server-side exchange of a one-time getPhoneNumber code. */
@FunctionalInterface
public interface WechatPhoneNumberClient {
    String exchange(String code);
}
