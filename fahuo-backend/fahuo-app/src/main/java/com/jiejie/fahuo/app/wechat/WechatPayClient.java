package com.jiejie.fahuo.app.wechat;

import com.wechat.pay.java.core.RSAAutoCertificateConfig;
import com.wechat.pay.java.core.notification.NotificationParser;
import com.wechat.pay.java.core.notification.RequestParam;
import com.wechat.pay.java.service.payments.jsapi.JsapiServiceExtension;
import com.wechat.pay.java.service.payments.jsapi.model.Amount;
import com.wechat.pay.java.service.payments.jsapi.model.CloseOrderRequest;
import com.wechat.pay.java.service.payments.jsapi.model.Payer;
import com.wechat.pay.java.service.payments.jsapi.model.PrepayRequest;
import com.wechat.pay.java.service.payments.jsapi.model.PrepayWithRequestPaymentResponse;
import com.wechat.pay.java.service.payments.jsapi.model.QueryOrderByOutTradeNoRequest;
import com.wechat.pay.java.service.payments.model.Transaction;
import com.wechat.pay.java.service.refund.RefundService;
import com.wechat.pay.java.service.refund.model.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.Objects;

/**
 * Production adapter for the official WeChat Pay APIv3 Java SDK.
 *
 * The SDK configuration is initialized lazily: local builds and test
 * environments can start without merchant credentials, while the first
 * payment operation fails closed if payment is enabled but misconfigured.
 */
@Component
public class WechatPayClient implements WechatPayGateway, WechatRefundGateway {
    private final boolean enabled;
    private final String appId;
    private final String merchantId;
    private final String merchantSerialNumber;
    private final String privateKeyPath;
    private final String apiV3Key;
    private final String notifyUrl;

    @Value("${fahuo.payment.wechat.refund-enabled:false}")
    private boolean refundEnabled;
    @Value("${fahuo.payment.wechat.refund-notify-url:}")
    private String refundNotifyUrl;
    private volatile RefundService refundService;
    private volatile JsapiServiceExtension service;
    private volatile NotificationParser notificationParser;

    public WechatPayClient(
            @Value("${fahuo.payment.wechat.enabled:false}") boolean enabled,
            @Value("${fahuo.payment.wechat.app-id:}") String appId,
            @Value("${fahuo.payment.wechat.merchant-id:}") String merchantId,
            @Value("${fahuo.payment.wechat.merchant-serial-number:}") String merchantSerialNumber,
            @Value("${fahuo.payment.wechat.private-key-path:}") String privateKeyPath,
            @Value("${fahuo.payment.wechat.api-v3-key:}") String apiV3Key,
            @Value("${fahuo.payment.wechat.notify-url:}") String notifyUrl
    ) {
        this.enabled = enabled;
        this.appId = appId;
        this.merchantId = merchantId;
        this.merchantSerialNumber = merchantSerialNumber;
        this.privateKeyPath = privateKeyPath;
        this.apiV3Key = apiV3Key;
        this.notifyUrl = notifyUrl;
    }

    @Override
    public boolean isEnabled() {
        return enabled;
    }

    @Override
    public String appId() {
        return appId;
    }

    @Override
    public String merchantId() {
        return merchantId;
    }

    @Override
    public PaymentInvocation createPrepay(
            String outTradeNo,
            int totalFen,
            String openid,
            String description,
            String timeExpire
    ) {
        PrepayRequest request = new PrepayRequest();
        request.setAppid(appId);
        request.setMchid(merchantId);
        request.setDescription(description);
        request.setOutTradeNo(outTradeNo);
        request.setTimeExpire(timeExpire);
        request.setNotifyUrl(notifyUrl);

        Amount amount = new Amount();
        amount.setTotal(totalFen);
        amount.setCurrency("CNY");
        request.setAmount(amount);

        Payer payer = new Payer();
        payer.setOpenid(openid);
        request.setPayer(payer);

        PrepayWithRequestPaymentResponse response = requireService()
                .prepayWithRequestPayment(request);
        return new PaymentInvocation(
                response.getAppId(),
                response.getTimeStamp(),
                response.getNonceStr(),
                response.getPackageVal(),
                response.getSignType(),
                response.getPaySign()
        );
    }

    @Override
    public Transaction query(String outTradeNo) {
        QueryOrderByOutTradeNoRequest request = new QueryOrderByOutTradeNoRequest();
        request.setOutTradeNo(outTradeNo);
        request.setMchid(merchantId);
        return requireService().queryOrderByOutTradeNo(request);
    }

    @Override
    public void close(String outTradeNo) {
        CloseOrderRequest request = new CloseOrderRequest();
        request.setOutTradeNo(outTradeNo);
        request.setMchid(merchantId);
        requireService().closeOrder(request);
    }

    @Override
    public Transaction parseNotification(
            String serialNumber,
            String nonce,
            String signature,
            String timestamp,
            String signatureType,
            String rawBody
    ) {
        RequestParam requestParam = new RequestParam.Builder()
                .serialNumber(serialNumber)
                .nonce(nonce)
                .signature(signature)
                .timestamp(timestamp)
                .signType(signatureType)
                .body(rawBody)
                .build();
        return requireNotificationParser().parse(requestParam, Transaction.class);
    }

    @Override
    public boolean refundCreationEnabled() { return enabled && refundEnabled; }

    @Override
    public RefundResult createRefund(String transactionId, String outRefundNo, long refundFen, long totalFen, String reason) {
        if (!refundCreationEnabled()) throw new IllegalStateException("微信退款尚未启用");
        if (refundNotifyUrl == null || !refundNotifyUrl.startsWith("https://")
                || refundNotifyUrl.contains("?") || refundNotifyUrl.contains("#")) {
            throw new IllegalStateException("WECHAT_REFUND_NOTIFY_URL 必须是 HTTPS 回调地址");
        }
        CreateRequest request = new CreateRequest();
        request.setTransactionId(transactionId);
        request.setOutRefundNo(outRefundNo);
        request.setReason(reason);
        request.setNotifyUrl(refundNotifyUrl);
        AmountReq amount = new AmountReq();
        amount.setTotal(totalFen);
        amount.setRefund(refundFen);
        amount.setCurrency("CNY");
        request.setAmount(amount);
        initialize();
        return refundResult(refundService.create(request));
    }

    @Override
    public RefundResult queryRefund(String outRefundNo) {
        QueryByOutRefundNoRequest request = new QueryByOutRefundNoRequest();
        request.setOutRefundNo(outRefundNo);
        initialize();
        return refundResult(refundService.queryByOutRefundNo(request));
    }

    @Override
    public String parseRefundNotification(String serial, String nonce, String signature, String timestamp,
                                          String signType, String body) {
        RequestParam request = new RequestParam.Builder().serialNumber(serial).nonce(nonce)
                .signature(signature).timestamp(timestamp).signType(signType).body(body).build();
        return requireNotificationParser().parse(request, RefundNotification.class).getOutRefundNo();
    }

    private RefundResult refundResult(Refund result) {
        return new RefundResult(result.getOutRefundNo(), result.getOutTradeNo(), result.getTransactionId(),
                result.getRefundId(), result.getStatus() == null ? null : result.getStatus().name(),
                result.getAmount() == null ? null : result.getAmount().getRefund(),
                result.getAmount() == null ? null : result.getAmount().getTotal(),
                result.getAmount() == null ? null : result.getAmount().getCurrency());
    }

    private JsapiServiceExtension requireService() {
        initialize();
        return Objects.requireNonNull(service);
    }

    private NotificationParser requireNotificationParser() {
        initialize();
        return Objects.requireNonNull(notificationParser);
    }

    private synchronized void initialize() {
        if (!enabled) {
            throw new IllegalStateException("微信支付尚未启用，请配置 WECHAT_PAY_ENABLED=true");
        }
        if (service != null && notificationParser != null && refundService != null) {
            return;
        }
        requireSetting(appId, "WECHAT_MINIAPP_APP_ID");
        requireSetting(merchantId, "WECHAT_PAY_MCH_ID");
        requireSetting(merchantSerialNumber, "WECHAT_PAY_MCH_SERIAL_NO");
        requireSetting(privateKeyPath, "WECHAT_PAY_PRIVATE_KEY_PATH");
        requireSetting(apiV3Key, "WECHAT_PAY_API_V3_KEY");
        requireSetting(notifyUrl, "WECHAT_PAY_NOTIFY_URL");

        if (apiV3Key.length() != 32) {
            throw new IllegalStateException("WECHAT_PAY_API_V3_KEY 必须为32位字符");
        }
        if (!notifyUrl.startsWith("https://") || notifyUrl.contains("?")) {
            throw new IllegalStateException("WECHAT_PAY_NOTIFY_URL 必须是无查询参数的 HTTPS 完整回调地址");
        }

        RSAAutoCertificateConfig config = new RSAAutoCertificateConfig.Builder()
                .merchantId(merchantId)
                .privateKeyFromPath(privateKeyPath)
                .merchantSerialNumber(merchantSerialNumber)
                .apiV3Key(apiV3Key)
                .build();

        service = new JsapiServiceExtension.Builder()
                .config(config)
                .signType("RSA")
                .build();
        refundService = new RefundService.Builder().config(config).build();
        notificationParser = new NotificationParser(config);
    }

    private void requireSetting(String value, String environmentName) {
        if (!StringUtils.hasText(value)) {
            throw new IllegalStateException("微信支付配置缺失：" + environmentName);
        }
    }
}
