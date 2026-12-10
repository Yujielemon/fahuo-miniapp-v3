package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.app.service.Kuaidi100InterceptService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * V49: Kuaidi100 intercept result callback.
 *
 * <p>The provider POSTs sign=MD5(param+salt) + param; the param carries
 * interceptResult (0 failed / 1 success / 2 intercepting / -1 cancelled),
 * interceptResultDesc and returnKuaidiNum. The record is stored before the
 * 200 is returned, so the provider does not retry; an unmatched callback
 * answers 503 so it is retried (up to 8 times).
 */
@RestController
public class Kuaidi100InterceptCallbackController {
    private static final Logger log = LoggerFactory.getLogger(Kuaidi100InterceptCallbackController.class);
    private final Kuaidi100InterceptService intercepts;

    public Kuaidi100InterceptCallbackController(Kuaidi100InterceptService intercepts) {
        this.intercepts = intercepts;
    }

    @PostMapping(value = "/api/v1/logistics/kuaidi100/intercept/callback",
            consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> callback(
            @RequestParam(value = "param", required = false) String param,
            @RequestParam(value = "sign", required = false) String sign) {
        if (!StringUtils.hasText(param) || param.length() > 65536
                || (sign != null && sign.length() > 128)) {
            return ResponseEntity.badRequest().body(Map.of("result", false, "returnCode", "400", "message", "回调参数无效"));
        }
        try {
            if (!intercepts.applyInterceptCallback(param, sign)) {
                return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                        .body(Map.of("result", false, "returnCode", "503", "message", "拦截记录尚未登记，请稍后重试"));
            }
            return ResponseEntity.ok(Map.of("result", true, "code", "200", "message", "成功"));
        } catch (RuntimeException ex) {
            log.warn("Failed to process Kuaidi100 intercept callback", ex);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("result", false, "returnCode", "500", "message", "处理失败，请重试"));
        }
    }
}
