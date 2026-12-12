package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.app.service.ConsumerOrderService;
import com.jiejie.fahuo.app.service.ConsumerPaymentService;
import com.jiejie.fahuo.app.service.ConsumerOrderService.ConfirmationView;
import com.jiejie.fahuo.app.service.ConsumerOrderService.OrderView;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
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

@RestController
@Validated
@RequestMapping("/api/v1/consumer/orders")
public class ConsumerOrderController {
    private final ConsumerOrderService orders;
    private final ConsumerPaymentService payments;

    public ConsumerOrderController(ConsumerOrderService orders, ConsumerPaymentService payments) {
        this.orders = orders;
        this.payments = payments;
    }

    @GetMapping
    public ApiResponse<ConsumerOrderService.OrderPage> list(
        @RequestParam(defaultValue="ALL") String filter,@RequestParam(required=false) Long beforeId,
        @RequestParam(defaultValue="15") int size,@AuthenticationPrincipal ConsumerPrincipal principal){
        return ApiResponse.success(orders.listOrders(principal,filter,beforeId,size));
    }
    @GetMapping("/summary")
    public ApiResponse<ConsumerOrderService.OrderSummary> summary(@AuthenticationPrincipal ConsumerPrincipal principal){
        return ApiResponse.success(orders.orderSummary(principal));
    }

    @GetMapping("/confirmation")
    public ApiResponse<ConfirmationView> confirmation(
            @RequestParam(required = false) @Min(1) Long addressId,
            @AuthenticationPrincipal ConsumerPrincipal principal) {
        return ApiResponse.success(orders.getConfirmation(principal, addressId));
    }

    @PostMapping
    public ApiResponse<OrderView> create(
            @Valid @RequestBody CreateOrderRequest request,
            @AuthenticationPrincipal ConsumerPrincipal principal) {
        return ApiResponse.success(orders.createOrder(
                principal, request.addressId(), request.idempotencyKey(), request.remark(),request.confirmationFingerprint()));
    }

    @GetMapping("/by-request/{key}")
    public ApiResponse<OrderView> byRequest(@PathVariable @Pattern(regexp="^[A-Za-z0-9._:-]{8,64}$") String key,@AuthenticationPrincipal ConsumerPrincipal p){
        return ApiResponse.success(orders.findByRequest(p,key));
    }

    @GetMapping("/{orderNo}")
    public ApiResponse<OrderView> getOrder(
            @PathVariable @NotBlank @Size(max = 32) String orderNo,
            @AuthenticationPrincipal ConsumerPrincipal principal) {
        return ApiResponse.success(orders.getOrder(principal, orderNo));
    }

    // V51 P1: consumer cancel. Unpaid closes and releases stock; paid but
    // unshipped auto-refunds; shipped is rejected towards aftersale.
    @PostMapping("/{orderNo}/cancel")
    public ApiResponse<ConsumerPaymentService.CancelView> cancel(
            @PathVariable @NotBlank @Size(max = 32) String orderNo,
            @AuthenticationPrincipal ConsumerPrincipal principal) {
        return ApiResponse.success(payments.cancelOrder(principal, orderNo));
    }

    public record CreateOrderRequest(
            @Min(1) long addressId,
            @NotBlank @Pattern(regexp = "^[A-Za-z0-9._:-]{8,64}$") String idempotencyKey,
            @Size(max = 500) String remark,
            @NotBlank @Pattern(regexp="^[0-9a-f]{64}$") String confirmationFingerprint
    ) {}
}
