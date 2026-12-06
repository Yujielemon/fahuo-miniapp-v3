package com.jiejie.fahuo.app.wechat;

public interface WechatRefundGateway {
    boolean refundCreationEnabled();
    boolean isEnabled();
    RefundResult createRefund(String transactionId, String outRefundNo, long refundFen, long totalFen, String reason);
    RefundResult queryRefund(String outRefundNo);
    String parseRefundNotification(String serial, String nonce, String signature, String timestamp, String signType, String body);
    record RefundResult(String outRefundNo, String outTradeNo, String transactionId, String refundId,
                        String status, Long refundFen, Long totalFen, String currency) {}
}
