package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.app.service.AdminRefundService;
import com.jiejie.fahuo.app.wechat.WechatRefundGateway;
import com.wechat.pay.java.core.exception.ValidationException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

@RestController
public class WechatRefundNotifyController {
    private final WechatRefundGateway gateway;
    private final AdminRefundService refunds;
    public WechatRefundNotifyController(WechatRefundGateway gateway,AdminRefundService refunds){this.gateway=gateway;this.refunds=refunds;}
    @PostMapping(value="/api/v1/payments/wechat/refund-notify",consumes="application/json")
    public ResponseEntity<Map<String,String>> notify(@RequestHeader("Wechatpay-Serial") String serial,
            @RequestHeader("Wechatpay-Nonce") String nonce,@RequestHeader("Wechatpay-Signature") String signature,
            @RequestHeader("Wechatpay-Timestamp") String timestamp,
            @RequestHeader(value="Wechatpay-Signature-Type",required=false) String signType,@RequestBody String body){
        try {
            refunds.verifiedNotification(gateway.parseRefundNotification(serial,nonce,signature,timestamp,signType,body));
            return ResponseEntity.ok(Map.of("code","SUCCESS","message","成功"));
        }catch(ValidationException e){
            return ResponseEntity.status(401).body(Map.of("code","FAIL","message","签名验证失败"));
        }catch(RuntimeException e){
            return ResponseEntity.status(500).body(Map.of("code","FAIL","message","退款结果待核实"));
        }
    }
}
