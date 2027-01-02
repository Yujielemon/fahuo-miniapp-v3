package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.app.service.ShareOrderService;
import com.jiejie.fahuo.app.service.SharePaymentService;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.List;

/** Share cards expose selectable variants without internal prices or stock counts. */
@RestController
@Validated
@RequestMapping("/api/v1/consumer")
public class ConsumerShareController {
    private final ShareOrderService share;
    private final SharePaymentService sharePayments;

    public ConsumerShareController(ShareOrderService share, SharePaymentService sharePayments) {
        this.share = share;
        this.sharePayments = sharePayments;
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

    /**
     * Own share orders. Optional beforeId/size cursor pagination (F11);
     * without them the legacy latest-50 list is returned unchanged, so
     * old clients keep working. Converted rows carry the formal order's
     * category/status fields for the mixed order list (F06).
     */
    @GetMapping("/share-orders/mine")
    public ApiResponse<List<ShareOrderService.ConsumerShareOrderView>> mine(
            @RequestParam(required = false) Long beforeId,
            @RequestParam(required = false) Integer size,
            @AuthenticationPrincipal ConsumerPrincipal principal) {
        return ApiResponse.success(share.mine(principal, beforeId, size == null ? 50 : size));
    }

    /** Own order by id; mine() only carries the latest 50 (P2-3). */
    @GetMapping("/share-orders/{id}")
    public ApiResponse<ShareOrderService.ConsumerShareOrderView> detail(
            @PathVariable long id,
            @AuthenticationPrincipal ConsumerPrincipal principal) {
        return ApiResponse.success(share.detailForConsumer(principal, id));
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
        // A paid attempt settles instead of being cancelled underneath.
        sharePayments.verifyBeforeCancel(principal, id);
        var result = share.cancel(principal, id);
        // Refund of any paid amount was queued by cancel; run just this
        // order's refunds off-thread instead of sweeping every merchant.
        sharePayments.triggerPendingRefunds(principal.merchantId(), id);
        return ApiResponse.success(result);
    }

    /** V52 pay-first: prepay the entered amount / pay the price difference. */
    @PostMapping("/share-orders/{id}/payments/wechat")
    public ApiResponse<SharePaymentService.SharePaymentLaunchView> startPayment(
            @PathVariable long id,
            @AuthenticationPrincipal ConsumerPrincipal principal) {
        return ApiResponse.success(sharePayments.startPayment(principal, id));
    }

    @GetMapping("/share-orders/{id}/payment-status")
    public ApiResponse<SharePaymentService.SharePaymentStatusView> paymentStatus(
            @PathVariable long id,
            @AuthenticationPrincipal ConsumerPrincipal principal) {
        return ApiResponse.success(sharePayments.paymentStatus(principal, id));
    }

    /** Test environment only; 404 unless mock payment is explicitly enabled. */
    @PostMapping("/share-orders/{id}/payments/mock-success")
    public ApiResponse<SharePaymentService.SharePaymentStatusView> mockPaySuccess(
            @PathVariable long id,
            @AuthenticationPrincipal ConsumerPrincipal principal) {
        return ApiResponse.success(sharePayments.mockPaySuccess(principal, id));
    }

    public record SubmitRequest(
            @NotBlank @Pattern(regexp = "^[A-Za-z0-9]{12}$") String shareCode,
            // Consumer-entered amount: format only, no upper/lower bound.
            @DecimalMin(value = "0.01", message = "金额须大于0")
            @Digits(integer = 10, fraction = 2, message = "金额最多两位小数")
            BigDecimal amount,
            Long skuId,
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
            @Size(max = 16) String postalCode,
            @Digits(integer = 3, fraction = 0) @DecimalMin("1") BigDecimal quantity
    ) {
        ShareOrderService.SubmitCommand toCommand() {
            return new ShareOrderService.SubmitCommand(shareCode, amount, skuId, remark,
                    idempotencyKey, addressId, addressSource, recipientName, phone,
                    province, city, district, detailAddress, postalCode,
                    quantity == null ? null : quantity.intValueExact());
        }
    }
}
