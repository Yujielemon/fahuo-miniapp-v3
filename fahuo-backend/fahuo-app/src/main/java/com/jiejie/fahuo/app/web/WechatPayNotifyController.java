package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.app.service.ConsumerPaymentService;
import com.jiejie.fahuo.app.service.SharePaymentService;
import com.jiejie.fahuo.app.wechat.WechatPayGateway;
import com.wechat.pay.java.core.exception.ValidationException;
import com.wechat.pay.java.service.payments.model.Transaction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Public callback endpoint. The raw request body is passed unchanged to the
 * official SDK so signature verification is performed against the original
 * bytes represented as UTF-8 text, before AES-GCM resource decryption.
 */
@RestController
public class WechatPayNotifyController {
    private static final Logger log = LoggerFactory.getLogger(WechatPayNotifyController.class);

    private final WechatPayGateway wechat;
    private final ConsumerPaymentService payments;
    private final SharePaymentService sharePayments;

    public WechatPayNotifyController(
            WechatPayGateway wechat,
            ConsumerPaymentService payments,
            SharePaymentService sharePayments
    ) {
        this.wechat = wechat;
        this.payments = payments;
        this.sharePayments = sharePayments;
    }

    @PostMapping(
            value = "/api/v1/payments/wechat/notify",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<Map<String, String>> notify(
            @RequestHeader("Wechatpay-Serial") String serialNumber,
            @RequestHeader("Wechatpay-Nonce") String nonce,
            @RequestHeader("Wechatpay-Signature") String signature,
            @RequestHeader("Wechatpay-Timestamp") String timestamp,
            @RequestHeader(value = "Wechatpay-Signature-Type", required = false) String signatureType,
            @RequestBody String rawBody
    ) {
        try {
            Transaction transaction = wechat.parseNotification(
                    serialNumber, nonce, signature, timestamp, signatureType, rawBody);
            // Share prepayments (no sales order yet) route by out_trade_no.
            if (!sharePayments.handleVerifiedNotification(transaction))
                payments.handleVerifiedNotification(transaction);
            return ResponseEntity.ok(Map.of("code", "SUCCESS", "message", "成功"));
        } catch (ValidationException exception) {
            log.warn("微信支付回调签名验证失败");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("code", "FAIL", "message", "签名验证失败"));
        } catch (RuntimeException exception) {
            log.error("微信支付回调处理失败", exception);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("code", "FAIL", "message", "回调处理失败"));
        }
    }
}
