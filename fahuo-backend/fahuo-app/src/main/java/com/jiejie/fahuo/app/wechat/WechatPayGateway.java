package com.jiejie.fahuo.app.wechat;

import com.wechat.pay.java.service.payments.model.Transaction;

/**
 * Boundary around the official WeChat Pay APIv3 SDK.
 * Keeping this boundary small allows payment state transitions to be tested
 * without contacting the real payment network.
 */
public interface WechatPayGateway {
    boolean isEnabled();

    default boolean newPaymentsEnabled() { return isEnabled(); }

    String appId();

    String merchantId();

    PaymentInvocation createPrepay(
            String outTradeNo,
            int totalFen,
            String openid,
            String description,
            String timeExpire
    );

    Transaction query(String outTradeNo);

    void close(String outTradeNo);

    Transaction parseNotification(
            String serialNumber,
            String nonce,
            String signature,
            String timestamp,
            String signatureType,
            String rawBody
    );

    record PaymentInvocation(
            String appId,
            String timeStamp,
            String nonceStr,
            String packageValue,
            String signType,
            String paySign
    ) {}
}
