package com.jiejie.fahuo.app.wechat;

import java.time.LocalDate;

public interface WechatBillGateway {
    boolean billEnabled();
    String appId();
    String merchantId();
    VerifiedBill downloadTradeBill(LocalDate date);
    record VerifiedBill(byte[] bytes,String sha1){}
}
