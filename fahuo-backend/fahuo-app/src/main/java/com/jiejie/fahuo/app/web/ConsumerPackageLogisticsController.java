package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.app.service.ConsumerPackageLogisticsService;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/consumer/orders/{no}/shipment")
public class ConsumerPackageLogisticsController {
    private final ConsumerPackageLogisticsService logistics;

    public ConsumerPackageLogisticsController(ConsumerPackageLogisticsService logistics) {
        this.logistics=logistics;
    }

    @GetMapping
    public ApiResponse<List<ConsumerPackageLogisticsService.PackageShipment>> list(
            @AuthenticationPrincipal ConsumerPrincipal principal,@PathVariable String no) {
        return ApiResponse.success(logistics.list(principal,no));
    }

    @PostMapping("/packages/refresh")
    public ApiResponse<ConsumerPackageLogisticsService.RefreshResult> refresh(
            @AuthenticationPrincipal ConsumerPrincipal principal,@PathVariable String no) {
        return ApiResponse.success(logistics.refresh(principal,no));
    }
}
