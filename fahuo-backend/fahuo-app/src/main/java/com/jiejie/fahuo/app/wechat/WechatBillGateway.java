package com.jiejie.fahuo.app.wechat;

import java.time.LocalDate;

public interface WechatBillGateway {
    boolean billEnabled();
    String appId();
    String merchantId();
    VerifiedBill downloadTradeBill(LocalDate date);
    record VerifiedBill(byte[] bytes,String sha1){}

    /**
     * Download failure with retry classification (V6-04): transient
     * failures (network/IO) may be retried a bounded number of times;
     * permanent ones (config, digest, URL, oversize) must not be.
     */
    class BillDownloadException extends IllegalStateException {
        private final boolean transientFailure;
        public BillDownloadException(String message,boolean transientFailure){
            super(message);this.transientFailure=transientFailure;
        }
        public boolean transientFailure(){return transientFailure;}
    }
}
