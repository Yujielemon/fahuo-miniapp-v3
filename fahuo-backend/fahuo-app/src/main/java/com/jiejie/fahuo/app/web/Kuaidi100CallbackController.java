package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsGateway;
import com.jiejie.fahuo.app.service.AdminLogisticsService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
public class Kuaidi100CallbackController {
    private static final Logger log = LoggerFactory.getLogger(Kuaidi100CallbackController.class);

    private final Kuaidi100LogisticsGateway kuaidi100;
    private final AdminLogisticsService logistics;
    private final String merchantCode;

    public Kuaidi100CallbackController(
            Kuaidi100LogisticsGateway kuaidi100,
            AdminLogisticsService logistics,
            @Value("${fahuo.consumer.merchant-code:fahuo}") String merchantCode
    ) {
        this.kuaidi100 = kuaidi100;
        this.logistics = logistics;
        this.merchantCode = merchantCode;
    }

    @PostMapping(
            value = "/api/v1/logistics/kuaidi100/callback",
            consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<Map<String, Object>> callback(
            @RequestParam(value = "param", required = false) String param,
            @RequestParam(value = "sign", required = false) String sign
    ) {
        if (param == null || param.length() > 262144 || sign == null || sign.length() > 128) {
            return ResponseEntity.badRequest()
                    .body(Map.of("result", false, "returnCode", "400", "message", "回调参数无效"));
        }
        if (!kuaidi100.callbackEnabled() || !kuaidi100.verifyCallbackSign(param, sign)) {
            log.warn("Rejected Kuaidi100 callback due to disabled callback or invalid signature");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("result", false, "returnCode", "401", "message", "签名验证失败"));
        }
        try {
            Kuaidi100LogisticsGateway.CallbackPayload payload = kuaidi100.parseCallback(param);
            if(!logistics.applyKuaidi100Callback(merchantCode,payload))
                return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                        .body(Map.of("result",false,"returnCode","503","message","运单尚未匹配，请稍后重试"));
            return ResponseEntity.ok(Map.of("result", true, "returnCode", "200", "message", "成功"));
        } catch (RuntimeException ex) {
            log.warn("Failed to process Kuaidi100 callback", ex);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("result", false, "returnCode", "500", "message", "处理失败，请重试"));
        }
    }
}
