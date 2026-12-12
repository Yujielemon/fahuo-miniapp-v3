package com.jiejie.fahuo.app.wechat;

public interface WechatRefundGateway {
    boolean refundCreationEnabled();
    boolean isEnabled();
    RefundResult createRefund(String transactionId, String outRefundNo, long refundFen, long totalFen, String reason);
    RefundResult queryRefund(String outRefundNo);
    String parseRefundNotification(String serial, String nonce, String signature, String timestamp, String signType, String body);
    /** WeChat has no refund under this out_refund_no (query 404): the create
     * request never landed, so resending with the same number is safe. */
    class RefundNotFoundException extends RuntimeException {
        public RefundNotFoundException(String outRefundNo) {
            super("微信查无此退款单: " + outRefundNo);
        }
    }
    record RefundResult(String outRefundNo, String outTradeNo, String transactionId, String refundId,
                        String status, Long refundFen, Long totalFen, String currency) {}
}
