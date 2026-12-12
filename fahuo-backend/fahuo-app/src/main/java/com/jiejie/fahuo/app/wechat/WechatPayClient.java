package com.jiejie.fahuo.app.wechat;

import com.wechat.pay.java.core.RSAAutoCertificateConfig;
import com.wechat.pay.java.core.RSAPublicKeyConfig;
import com.wechat.pay.java.core.Config;
import com.wechat.pay.java.core.notification.NotificationConfig;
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
public class WechatPayClient implements WechatPayGateway, WechatRefundGateway, WechatBillGateway {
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
    @Value("${fahuo.payment.wechat.bill-enabled:false}")
    private boolean billEnabled;
    private volatile com.wechat.pay.java.service.billdownload.BillDownloadService billService;
    private volatile com.wechat.pay.java.core.http.HttpClient billHttp;
    @Value("${fahuo.payment.wechat.verification-mode:AUTO_CERTIFICATE}")
    private String verificationMode = "AUTO_CERTIFICATE";
    @Value("${fahuo.payment.wechat.public-key-id:}")
    private String publicKeyId;
    @Value("${fahuo.payment.wechat.public-key-path:}")
    private String publicKeyPath;
    @Value("${fahuo.payment.wechat.new-payments-enabled:false}")
    private boolean newPaymentsEnabled;
    @Override
    public boolean newPaymentsEnabled(){return enabled && newPaymentsEnabled && WechatPaymentPreflight.validMerchantPrivateKeyFile(privateKeyPath);}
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
        if (!newPaymentsEnabled()) throw new IllegalStateException("新支付已暂停");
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
        if (!WechatPaymentPreflight.validCallback(refundNotifyUrl, "/api/v1/payments/wechat/refund-notify")) {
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

    @Override
    public boolean billEnabled(){return enabled && billEnabled;}

    @Override
    public VerifiedBill downloadTradeBill(java.time.LocalDate date){
        if(!billEnabled())throw new IllegalStateException("微信交易账单未启用");
        initialize();
        var request=new com.wechat.pay.java.service.billdownload.model.GetTradeBillRequest();
        request.setBillDate(date.toString());
        request.setBillType(com.wechat.pay.java.service.billdownload.model.BillType.ALL);
        var result=billService.getTradeBill(request);
        if(result.getHashType()==null || !"SHA1".equals(result.getHashType().name())
                || result.getHashValue()==null || !result.getHashValue().matches("[0-9a-fA-F]{40}"))
            throw new IllegalStateException("账单摘要无效");
        var uri=java.net.URI.create(result.getDownloadUrl());
        if(!"https".equals(uri.getScheme()) || !"api.mch.weixin.qq.com".equals(uri.getHost())
                || uri.getUserInfo()!=null || uri.getFragment()!=null || (uri.getPort()!=-1 && uri.getPort()!=443)
                || !"/v3/billdownload/file".equals(uri.getPath()) || uri.getRawQuery()==null)
            throw new IllegalStateException("账单下载地址无效");
        try(var in=billHttp.download(uri.toString())){
            byte[] bytes=in.readNBytes(20*1024*1024+1);
            if(bytes.length>20*1024*1024)throw new IllegalStateException("账单超出大小上限");
            return new VerifiedBill(bytes,result.getHashValue().toLowerCase(java.util.Locale.ROOT));
        }catch(java.io.IOException ex){throw new IllegalStateException("账单下载失败");}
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
        // Re-check on every gateway operation, including after SDK initialization,
        // so a later chmod cannot leave an insecure merchant key in active use.
        requireSetting(privateKeyPath, "WECHAT_PAY_PRIVATE_KEY_PATH");
        if (!WechatPaymentPreflight.validMerchantPrivateKeyFile(privateKeyPath)) {
            throw new IllegalStateException("WECHAT_PAY_PRIVATE_KEY_PATH 文件无效或权限过宽，必须为所有者可读且 GROUP/OTHERS 无任何权限");
        }
        if (service != null && notificationParser != null && refundService != null && billService != null && billHttp != null) {
            return;
        }
        requireSetting(appId, "WECHAT_MINIAPP_APP_ID");
        requireSetting(merchantId, "WECHAT_PAY_MCH_ID");
        requireSetting(merchantSerialNumber, "WECHAT_PAY_MCH_SERIAL_NO");
        requireSetting(apiV3Key, "WECHAT_PAY_API_V3_KEY");
        requireSetting(notifyUrl, "WECHAT_PAY_NOTIFY_URL");

        if (apiV3Key.getBytes(java.nio.charset.StandardCharsets.UTF_8).length != 32) {
            throw new IllegalStateException("WECHAT_PAY_API_V3_KEY 必须为32位字符");
        }
        if (!WechatPaymentPreflight.validCallback(notifyUrl, "/api/v1/payments/wechat/notify")) {
            throw new IllegalStateException("WECHAT_PAY_NOTIFY_URL 必须是无查询参数的 HTTPS 完整回调地址");
        }

        Config config;
        NotificationConfig notifyConfig;
        if ("PUBLIC_KEY".equals(verificationMode)) {
            requireSetting(publicKeyId, "WECHAT_PAY_PUBLIC_KEY_ID");
            requireSetting(publicKeyPath, "WECHAT_PAY_PUBLIC_KEY_PATH");
            if (!publicKeyId.matches("PUB_KEY_ID_[0-9]+")) throw new IllegalStateException("微信支付公钥ID格式错误");
            RSAPublicKeyConfig publicConfig = new RSAPublicKeyConfig.Builder()
                    .merchantId(merchantId).privateKeyFromPath(privateKeyPath)
                    .merchantSerialNumber(merchantSerialNumber).apiV3Key(apiV3Key)
                    .publicKeyId(publicKeyId).publicKeyFromPath(publicKeyPath).build();
            config=publicConfig;
            notifyConfig=publicConfig;
        } else if ("AUTO_CERTIFICATE".equals(verificationMode)) {
            RSAAutoCertificateConfig certConfig = new RSAAutoCertificateConfig.Builder()
                    .merchantId(merchantId).privateKeyFromPath(privateKeyPath)
                    .merchantSerialNumber(merchantSerialNumber).apiV3Key(apiV3Key).build();
            config=certConfig;
            notifyConfig=certConfig;
        } else {
            throw new IllegalStateException("WECHAT_PAY_VERIFICATION_MODE 无效");
        }

        service = new JsapiServiceExtension.Builder()
                .config(config)
                .signType("RSA")
                .build();
        refundService = new RefundService.Builder().config(config).build();
        billService=new com.wechat.pay.java.service.billdownload.BillDownloadService.Builder().config(config).build();
        billHttp=new com.wechat.pay.java.core.http.DefaultHttpClientBuilder().config(config)
                .readTimeoutMs(30000).build();
        notificationParser = new NotificationParser(notifyConfig);
    }

    private void requireSetting(String value, String environmentName) {
        if (!StringUtils.hasText(value)) {
            throw new IllegalStateException("微信支付配置缺失：" + environmentName);
        }
    }
}
