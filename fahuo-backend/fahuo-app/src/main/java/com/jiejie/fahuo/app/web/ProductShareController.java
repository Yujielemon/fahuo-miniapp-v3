package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.app.service.ProductShareTrackingService;
import com.jiejie.fahuo.app.service.ProductShareTrackingService.EventCommand;
import com.jiejie.fahuo.app.service.ProductShareTrackingService.EventResult;
import com.jiejie.fahuo.app.service.ProductShareTrackingService.ShareAnalyticsView;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;

@RestController
@Validated
@RequestMapping("/api/v1")
public class ProductShareController {
    private final ProductShareTrackingService shares;

    public ProductShareController(ProductShareTrackingService shares) {
        this.shares = shares;
    }

    @PostMapping("/share-events")
    public ApiResponse<EventResult> record(@Valid @RequestBody ShareEventRequest request) {
        return ApiResponse.success(shares.record(request.toCommand()));
    }

    @GetMapping("/admin/product-share-analytics")
    @PreAuthorize("hasAuthority('PRODUCT_SHARE_READ')")
    public ApiResponse<ShareAnalyticsView> analytics(
            @AuthenticationPrincipal StaffPrincipal principal,
            @RequestParam @NotNull @DateTimeFormat(iso=DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @NotNull @DateTimeFormat(iso=DateTimeFormat.ISO.DATE) LocalDate to) {
        return ApiResponse.success(shares.analytics(principal.merchantId(), from, to));
    }

    public record ShareEventRequest(
            @NotBlank @Pattern(regexp="^[A-Za-z0-9_-]{16,64}$") String eventId,
            @NotBlank @Pattern(regexp="^[A-Za-z0-9_-]{16,64}$") String shareId,
            @NotBlank @Pattern(regexp="^(SHARE_INITIATED|PRODUCT_OPEN)$") String eventType,
            @NotBlank @Pattern(regexp="^(PRODUCT_DETAIL|LIVESTREAM)$") String shareSource,
            @NotBlank @Pattern(regexp="^(FRIEND|TIMELINE|LIVE_ROOM)$") String shareChannel,
            @NotNull @Min(1) Long productId,
            @Min(1) Long skuId,
            @Min(1) Long livestreamActivityId
    ) {
        EventCommand toCommand() {
            return new EventCommand(eventId, shareId, eventType, shareSource, shareChannel,
                    productId, skuId, livestreamActivityId);
        }
    }
}
