package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import com.jiejie.fahuo.product.SchemeEPricingService;
import com.jiejie.fahuo.product.SchemeEPricingService.PriceQuote;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;

@RestController
@Validated
@RequestMapping("/api/v1/admin/pricing")
public class SchemeEPriceQuoteAdminController {
    private final SchemeEPricingService pricing;

    public SchemeEPriceQuoteAdminController(SchemeEPricingService pricing) {
        this.pricing = pricing;
    }

    @PostMapping("/quote")
    @PreAuthorize("hasAuthority('PRICE_QUOTE') and hasAuthority('PRICE_READ')")
    public ApiResponse<PriceQuote> quote(
            @Valid @RequestBody PriceQuoteRequest request,
            @AuthenticationPrincipal StaffPrincipal principal
    ) {
        return ApiResponse.success(pricing.quote(
                principal.merchantId(), request.skuId(), request.customerId(),
                request.livestreamActivityId(), request.quotedAt()));
    }

    public record PriceQuoteRequest(
            @NotNull @Min(1) Long skuId,
            @Min(1) Long customerId,
            @Min(1) Long livestreamActivityId,
            LocalDateTime quotedAt
    ) {}
}
