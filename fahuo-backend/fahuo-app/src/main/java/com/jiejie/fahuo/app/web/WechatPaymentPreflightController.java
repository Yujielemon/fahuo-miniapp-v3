package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.app.wechat.WechatPaymentPreflight;
import com.jiejie.fahuo.common.api.ApiResponse;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin/finance/wechat-readiness")
public class WechatPaymentPreflightController {
    private final WechatPaymentPreflight preflight;
    public WechatPaymentPreflightController(WechatPaymentPreflight preflight){this.preflight=preflight;}
    @GetMapping
    @PreAuthorize("hasAuthority('PAYMENT_READ')")
    public ApiResponse<WechatPaymentPreflight.Report> check(){return ApiResponse.success(preflight.report());}
}
