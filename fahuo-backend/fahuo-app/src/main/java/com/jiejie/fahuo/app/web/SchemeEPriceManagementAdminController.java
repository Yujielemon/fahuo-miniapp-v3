package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import com.jiejie.fahuo.product.SchemeEPriceManagementService;
import com.jiejie.fahuo.product.SchemeEPriceManagementService.CustomerPriceCommand;
import com.jiejie.fahuo.product.SchemeEPriceManagementService.CustomerPriceView;
import com.jiejie.fahuo.product.SchemeEPriceManagementService.LivestreamActivityCommand;
import com.jiejie.fahuo.product.SchemeEPriceManagementService.LivestreamActivityDetail;
import com.jiejie.fahuo.product.SchemeEPriceManagementService.LivestreamActivityItemCommand;
import com.jiejie.fahuo.product.SchemeEPriceManagementService.LivestreamActivitySummary;
import com.jiejie.fahuo.system.service.OperationLogService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

@RestController
@Validated
@RequestMapping("/api/v1/admin")
public class SchemeEPriceManagementAdminController {
    private final SchemeEPriceManagementService prices;
    private final OperationLogService logs;

    public SchemeEPriceManagementAdminController(
            SchemeEPriceManagementService prices,
            OperationLogService logs
    ) {
        this.prices = prices;
        this.logs = logs;
    }

    @GetMapping("/customer-prices")
    @PreAuthorize("hasAuthority('PRICE_READ')")
    public ApiResponse<List<CustomerPriceView>> listCustomerPrices(
            @AuthenticationPrincipal StaffPrincipal principal,
            @RequestParam(required = false) @Min(1) Long customerId,
            @RequestParam(required = false) @Min(1) Long productId,
            @RequestParam(required = false) @Min(0) @Max(1) Integer status
    ) {
        return ApiResponse.success(prices.listCustomerPrices(
                principal.merchantId(), customerId, productId, status));
    }

    @PostMapping("/customer-prices")
    @PreAuthorize("hasAuthority('PRICE_CUSTOMER_MANAGE') and hasAuthority('PRICE_READ')")
    public ApiResponse<Long> createCustomerPrice(
            @Valid @RequestBody CustomerPriceRequest request,
            @AuthenticationPrincipal StaffPrincipal principal,
            HttpServletRequest servletRequest
    ) {
        long id = prices.createCustomerPrice(
                principal.merchantId(), principal.staffId(), request.toCommand());
        record(principal, servletRequest, "CREATE_CUSTOMER_PRICE", id,
                "新增客户专属价格，客户ID：" + request.customerId());
        return ApiResponse.success(id);
    }

    @PutMapping("/customer-prices/{id}")
    @PreAuthorize("hasAuthority('PRICE_CUSTOMER_MANAGE') and hasAuthority('PRICE_READ')")
    public ApiResponse<Void> updateCustomerPrice(
            @PathVariable long id,
            @Valid @RequestBody CustomerPriceRequest request,
            @AuthenticationPrincipal StaffPrincipal principal,
            HttpServletRequest servletRequest
    ) {
        prices.updateCustomerPrice(principal.merchantId(), principal.staffId(), id, request.toCommand());
        record(principal, servletRequest, "UPDATE_CUSTOMER_PRICE", id,
                "修改客户专属价格，客户ID：" + request.customerId());
        return ApiResponse.success();
    }

    @PatchMapping("/customer-prices/{id}/status")
    @PreAuthorize("hasAuthority('PRICE_CUSTOMER_MANAGE') and hasAuthority('PRICE_READ')")
    public ApiResponse<Void> updateCustomerPriceStatus(
            @PathVariable long id,
            @Valid @RequestBody PriceStatusRequest request,
            @AuthenticationPrincipal StaffPrincipal principal,
            HttpServletRequest servletRequest
    ) {
        prices.setCustomerPriceStatus(principal.merchantId(), principal.staffId(), id, request.status());
        record(principal, servletRequest, request.status() == 1 ? "ENABLE_CUSTOMER_PRICE" : "DISABLE_CUSTOMER_PRICE",
                id, request.status() == 1 ? "启用客户专属价格" : "停用客户专属价格");
        return ApiResponse.success();
    }

    @GetMapping("/live-price-activities")
    @PreAuthorize("hasAuthority('PRICE_READ')")
    public ApiResponse<List<LivestreamActivitySummary>> listLivestreamActivities(
            @AuthenticationPrincipal StaffPrincipal principal,
            @RequestParam(required = false) @Min(0) @Max(1) Integer status
    ) {
        return ApiResponse.success(prices.listLivestreamActivities(principal.merchantId(), status));
    }

    @GetMapping("/live-price-activities/{id}")
    @PreAuthorize("hasAuthority('PRICE_READ')")
    public ApiResponse<LivestreamActivityDetail> getLivestreamActivity(
            @AuthenticationPrincipal StaffPrincipal principal,
            @PathVariable long id
    ) {
        return ApiResponse.success(prices.getLivestreamActivity(principal.merchantId(), id));
    }

    @PostMapping("/live-price-activities")
    @PreAuthorize("hasAuthority('PRICE_LIVE_MANAGE') and hasAuthority('PRICE_READ')")
    public ApiResponse<Long> createLivestreamActivity(
            @Valid @RequestBody LivestreamActivityRequest request,
            @AuthenticationPrincipal StaffPrincipal principal,
            HttpServletRequest servletRequest
    ) {
        long id = prices.createLivestreamActivity(
                principal.merchantId(), principal.staffId(), request.toCommand());
        record(principal, servletRequest, "CREATE_LIVESTREAM_ACTIVITY", id,
                "新增直播活动：" + request.activityName());
        return ApiResponse.success(id);
    }

    @PutMapping("/live-price-activities/{id}")
    @PreAuthorize("hasAuthority('PRICE_LIVE_MANAGE') and hasAuthority('PRICE_READ')")
    public ApiResponse<Void> updateLivestreamActivity(
            @PathVariable long id,
            @Valid @RequestBody LivestreamActivityRequest request,
            @AuthenticationPrincipal StaffPrincipal principal,
            HttpServletRequest servletRequest
    ) {
        prices.updateLivestreamActivity(
                principal.merchantId(), principal.staffId(), id, request.toCommand());
        record(principal, servletRequest, "UPDATE_LIVESTREAM_ACTIVITY", id,
                "修改直播活动：" + request.activityName());
        return ApiResponse.success();
    }

    @PatchMapping("/live-price-activities/{id}/status")
    @PreAuthorize("hasAuthority('PRICE_LIVE_MANAGE') and hasAuthority('PRICE_READ')")
    public ApiResponse<Void> updateLivestreamActivityStatus(
            @PathVariable long id,
            @Valid @RequestBody PriceStatusRequest request,
            @AuthenticationPrincipal StaffPrincipal principal,
            HttpServletRequest servletRequest
    ) {
        prices.setLivestreamActivityStatus(
                principal.merchantId(), principal.staffId(), id, request.status());
        record(principal, servletRequest,
                request.status() == 1 ? "ENABLE_LIVESTREAM_ACTIVITY" : "DISABLE_LIVESTREAM_ACTIVITY",
                id, request.status() == 1 ? "启用直播活动" : "停用直播活动");
        return ApiResponse.success();
    }

    private void record(StaffPrincipal principal, HttpServletRequest request,
                        String action, Long targetId, String description) {
        String ip = request.getHeader("X-Real-IP");
        if (ip == null || ip.isBlank()) ip = request.getRemoteAddr();
        logs.record(principal.merchantId(), principal.staffId(), "PRICE", action,
                "PRICE", targetId, description, ip, request.getHeader("User-Agent"));
    }

    public record PriceStatusRequest(
            @NotNull @Min(0) @Max(1) Integer status
    ) {}

    public record CustomerPriceRequest(
            @NotNull @Min(1) Long customerId,
            @NotNull @Min(1) Long productId,
            @Min(1) Long skuId,
            @NotNull @DecimalMin("0.00") @Digits(integer = 10, fraction = 2) BigDecimal price,
            LocalDateTime effectiveFrom,
            LocalDateTime effectiveTo,
            @NotNull @Min(0) @Max(1) Integer status
    ) {
        CustomerPriceCommand toCommand() {
            return new CustomerPriceCommand(
                    customerId, productId, skuId, price, effectiveFrom, effectiveTo, status);
        }
    }

    public record LivestreamActivityRequest(
            @NotBlank @Size(max = 64) String activityCode,
            @NotBlank @Size(max = 128) String activityName,
            @NotNull LocalDateTime startsAt,
            @NotNull LocalDateTime endsAt,
            @NotEmpty @Size(max = 500) List<@Valid LivestreamActivityItemRequest> items
    ) {
        LivestreamActivityCommand toCommand() {
            return new LivestreamActivityCommand(
                    activityCode, activityName, startsAt, endsAt,
                    items.stream().map(LivestreamActivityItemRequest::toCommand).toList());
        }
    }

    public record LivestreamActivityItemRequest(
            @NotNull @Min(1) Long productId,
            @Min(1) Long skuId,
            @NotNull @DecimalMin("0.00") @Digits(integer = 10, fraction = 2) BigDecimal activityPrice
    ) {
        LivestreamActivityItemCommand toCommand() {
            return new LivestreamActivityItemCommand(productId, skuId, activityPrice);
        }
    }
}
