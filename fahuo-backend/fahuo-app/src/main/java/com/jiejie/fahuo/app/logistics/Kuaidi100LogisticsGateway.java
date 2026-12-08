package com.jiejie.fahuo.app.logistics;

import com.jiejie.fahuo.app.wechat.WechatLogisticsGateway.Track;

import java.util.List;

public interface Kuaidi100LogisticsGateway {
    boolean enabled();

    boolean subscriptionEnabled();

    boolean callbackEnabled();

    List<Track> query(String carrierCode, String trackingNo, String recipientPhone);

    void subscribe(String carrierCode, String trackingNo, String recipientPhone, String toAddress);

    boolean verifyCallbackSign(String rawParam, String sign);

    CallbackPayload parseCallback(String rawParam);

    record CallbackPayload(String carrierCode, String trackingNo, List<Track> tracks) {}
}
