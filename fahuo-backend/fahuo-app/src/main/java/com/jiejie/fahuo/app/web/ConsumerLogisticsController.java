package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.app.service.ConsumerLogisticsService;
import com.jiejie.fahuo.app.wechat.WechatLogisticsGateway;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

@RestController
@Validated
@RequestMapping("/api/v1/consumer/orders/{no}/shipment")
public class ConsumerLogisticsController {
    private final ConsumerLogisticsService logistics;
    private final WechatLogisticsGateway gateway;
    private final String merchantCode;

    public ConsumerLogisticsController(ConsumerLogisticsService logistics, WechatLogisticsGateway gateway,
            @Value("${fahuo.consumer.merchant-code:fahuo}") String merchantCode) {
        this.logistics = logistics;
        this.gateway = gateway;
        this.merchantCode = merchantCode;
    }

    @PostMapping("/refresh")
    public ApiResponse<ConsumerLogisticsService.SyncResult> refresh(
            @AuthenticationPrincipal ConsumerPrincipal principal,
            @PathVariable @NotBlank @Size(max = 32) String no) {
        return ApiResponse.success(logistics.refresh(principal, no, gateway, merchantCode));
    }
}
