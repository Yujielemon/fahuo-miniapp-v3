package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsGateway;
import com.jiejie.fahuo.app.service.ConsumerLogisticsService;
import com.jiejie.fahuo.app.wechat.WechatLogisticsGateway;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

@RestController
@Validated
@RequestMapping("/api/v1/consumer/orders/{no}")
public class ConsumerLogisticsController {
    private final ConsumerLogisticsService logistics;
    private final WechatLogisticsGateway gateway;
    private final Kuaidi100LogisticsGateway kuaidi100;
    private final String merchantCode;

    public ConsumerLogisticsController(ConsumerLogisticsService logistics, WechatLogisticsGateway gateway,
            @Value("${fahuo.consumer.merchant-code:fahuo}") String merchantCode) {
        this(logistics, gateway, null, merchantCode);
    }

    @Autowired
    public ConsumerLogisticsController(ConsumerLogisticsService logistics, WechatLogisticsGateway gateway,
            Kuaidi100LogisticsGateway kuaidi100,
            @Value("${fahuo.consumer.merchant-code:fahuo}") String merchantCode) {
        this.logistics = logistics;
        this.gateway = gateway;
        this.kuaidi100 = kuaidi100;
        this.merchantCode = merchantCode;
    }

    @PostMapping("/shipment/refresh")
    public ApiResponse<ConsumerLogisticsService.SyncResult> refresh(
            @AuthenticationPrincipal ConsumerPrincipal principal,
            @PathVariable @NotBlank @Size(max = 32) String no) {
        return ApiResponse.success(logistics.refresh(principal, no, gateway, kuaidi100, merchantCode));
    }

    /** V45-3 W02: per-package refresh for MULTI orders. */
    @PostMapping("/packages/{packageId}/shipment/refresh")
    public ApiResponse<ConsumerLogisticsService.SyncResult> refreshPackage(
            @AuthenticationPrincipal ConsumerPrincipal principal,
            @PathVariable @NotBlank @Size(max = 32) String no,
            @PathVariable @Positive long packageId) {
        return ApiResponse.success(logistics.refreshPackage(principal, no, packageId, merchantCode));
    }
}
