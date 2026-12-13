package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.app.service.ConsumerPaymentService;
import com.jiejie.fahuo.app.service.ConsumerPaymentService.PaymentLaunchView;
import com.jiejie.fahuo.app.service.ConsumerPaymentService.PaymentStatusView;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Validated
@RequestMapping("/api/v1/consumer/orders")
public class ConsumerPaymentController {
    private final ConsumerPaymentService payments;

    public ConsumerPaymentController(ConsumerPaymentService payments) {
        this.payments = payments;
    }

    /**
     * Creates or resumes the current unpaid order's WeChat payment attempt.
     * The client never supplies amount, OpenID, merchant ID, or prepay ID.
     */
    @PostMapping("/{orderNo}/payments/wechat")
    public ApiResponse<PaymentLaunchView> startWechatPayment(
            @PathVariable @NotBlank @Size(max = 32) String orderNo,
            @AuthenticationPrincipal ConsumerPrincipal principal) {
        return ApiResponse.success(payments.startWechatPayment(principal, orderNo));
    }

    /**
     * Reads the authoritative server-side payment state and opportunistically
     * reconciles with WeChat when a payment attempt exists.
     */
    @GetMapping("/{orderNo}/payment-status")
    public ApiResponse<PaymentStatusView> paymentStatus(
            @PathVariable @NotBlank @Size(max = 32) String orderNo,
            @AuthenticationPrincipal ConsumerPrincipal principal) {
        return ApiResponse.success(payments.getPaymentStatus(principal, orderNo));
    }
}
