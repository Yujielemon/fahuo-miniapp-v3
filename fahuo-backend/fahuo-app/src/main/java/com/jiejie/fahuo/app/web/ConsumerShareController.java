package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.app.service.ShareOrderService;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.List;

/**
 * Consumer share-card endpoints. The landing page only ever receives the
 * product name/image and link status - no specification, style code,
 * stock or price (design C4/Q2).
 */
@RestController
@Validated
@RequestMapping("/api/v1/consumer")
public class ConsumerShareController {
    private final ShareOrderService share;

    public ConsumerShareController(ShareOrderService share) {
        this.share = share;
    }

    @GetMapping("/share-links/{code}")
    public ApiResponse<ShareOrderService.LandingView> landing(
            @PathVariable @Pattern(regexp = "^[A-Za-z0-9]{12}$") String code,
            @AuthenticationPrincipal ConsumerPrincipal principal) {
        return ApiResponse.success(share.landing(principal, code));
    }

    @PostMapping("/share-orders")
    public ApiResponse<ShareOrderService.SubmitResult> submit(
            @Valid @RequestBody SubmitRequest request,
            @AuthenticationPrincipal ConsumerPrincipal principal) {
        return ApiResponse.success(share.submit(principal, request.toCommand()));
    }

    @GetMapping("/share-orders/mine")
    public ApiResponse<List<ShareOrderService.ConsumerShareOrderView>> mine(
            @AuthenticationPrincipal ConsumerPrincipal principal) {
        return ApiResponse.success(share.mine(principal));
    }

    @PostMapping("/share-orders/{id}/confirm-price")
    public ApiResponse<ShareOrderService.ConsumerShareOrderView> confirmPrice(
            @PathVariable long id,
            @AuthenticationPrincipal ConsumerPrincipal principal) {
        return ApiResponse.success(share.confirmPrice(principal, id));
    }

    @PostMapping("/share-orders/{id}/cancel")
    public ApiResponse<ShareOrderService.ConsumerShareOrderView> cancel(
            @PathVariable long id,
            @AuthenticationPrincipal ConsumerPrincipal principal) {
        return ApiResponse.success(share.cancel(principal, id));
    }

    public record SubmitRequest(
            @NotBlank @Pattern(regexp = "^[A-Za-z0-9]{12}$") String shareCode,
            // Consumer-entered amount: format only, no upper/lower bound.
            @DecimalMin(value = "0.01", message = "金额须大于0")
            @Digits(integer = 10, fraction = 2, message = "金额最多两位小数")
            BigDecimal amount,
            @Size(max = 500) String remark,
            @NotBlank @Pattern(regexp = "^[A-Za-z0-9._:-]{8,64}$") String idempotencyKey,
            Long addressId,
            @Pattern(regexp = "^(WECHAT_IMPORT|MANUAL)$") String addressSource,
            @Size(max = 64) String recipientName,
            @Size(max = 24) String phone,
            @Size(max = 64) String province,
            @Size(max = 64) String city,
            @Size(max = 64) String district,
            @Size(max = 255) String detailAddress,
            @Size(max = 16) String postalCode
    ) {
        ShareOrderService.SubmitCommand toCommand() {
            return new ShareOrderService.SubmitCommand(shareCode, amount, remark,
                    idempotencyKey, addressId, addressSource, recipientName, phone,
                    province, city, district, detailAddress, postalCode);
        }
    }
}
