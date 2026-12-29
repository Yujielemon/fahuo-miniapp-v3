package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.app.service.AdminRefundService;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import java.math.BigDecimal;
import java.util.List;

@RestController
@RequestMapping("/api/v1/admin/finance/refunds")
public class AdminRefundController {
    private final AdminRefundService refunds;
    public AdminRefundController(AdminRefundService refunds){this.refunds=refunds;}
    @PostMapping
    @PreAuthorize("hasAuthority('REFUND_MANAGE')")
    public ApiResponse<AdminRefundService.RefundView> create(@AuthenticationPrincipal StaffPrincipal staff,@RequestBody CreateRequest request){
        return ApiResponse.success(refunds.retryLegacy(staff.merchantId(),request.outTradeNo(),request.amount(),request.reason(),request.idempotencyKey()));
    }
    // V51 P1: partial refund (amount < payment) and PAYMENT_REVIEW full
    // refund entry points; both go through AdminRefundService.create rules.
    @PostMapping("/partial")
    @PreAuthorize("hasAuthority('REFUND_MANAGE')")
    public ApiResponse<AdminRefundService.RefundView> partial(@AuthenticationPrincipal StaffPrincipal staff,@RequestBody CreateRequest request){
        return ApiResponse.success(refunds.create(staff.merchantId(),staff.staffId(),request.outTradeNo(),request.amount(),request.reason(),request.idempotencyKey()));
    }
    @PostMapping("/review")
    @PreAuthorize("hasAuthority('REFUND_MANAGE')")
    public ApiResponse<AdminRefundService.RefundView> review(@AuthenticationPrincipal StaffPrincipal staff,@RequestBody CreateRequest request){
        return ApiResponse.success(refunds.create(staff.merchantId(),staff.staffId(),request.outTradeNo(),request.amount(),request.reason(),request.idempotencyKey()));
    }
    @GetMapping
    @PreAuthorize("hasAuthority('REFUND_READ')")
    public ApiResponse<List<AdminRefundService.RefundView>> list(@AuthenticationPrincipal StaffPrincipal staff,
            @RequestParam(required=false) String outTradeNo,@RequestParam(defaultValue="50") int limit){
        return ApiResponse.success(refunds.list(staff.merchantId(),outTradeNo,limit));
    }
    @GetMapping("/exceptions")
    @PreAuthorize("hasAuthority('REFUND_READ')")
    public ApiResponse<AdminRefundService.ExceptionPage> exceptions(@AuthenticationPrincipal StaffPrincipal staff,
            @RequestParam(required=false) String keyword,@RequestParam(required=false) String status,
            @RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int size){
        return ApiResponse.success(refunds.exceptions(staff.merchantId(),keyword,status,page,size));
    }
    @GetMapping("/{no}")
    @PreAuthorize("hasAuthority('REFUND_READ')")
    public ApiResponse<AdminRefundService.RefundView> get(@AuthenticationPrincipal StaffPrincipal staff,@PathVariable String no){
        return ApiResponse.success(refunds.get(staff.merchantId(),no));
    }
    @PostMapping("/{no}/sync")
    @PreAuthorize("hasAuthority('REFUND_MANAGE')")
    public ApiResponse<AdminRefundService.RefundView> sync(@AuthenticationPrincipal StaffPrincipal staff,@PathVariable String no){
        return ApiResponse.success(refunds.sync(staff.merchantId(),no));
    }
    @PostMapping("/{no}/confirm-rebuild")
    @PreAuthorize("hasAuthority('REFUND_MANAGE')")
    public ApiResponse<AdminRefundService.RefundView> confirmRebuild(@AuthenticationPrincipal StaffPrincipal staff,@PathVariable String no){
        return ApiResponse.success(refunds.confirmRebuild(staff.merchantId(),staff.staffId(),no));
    }
    public record CreateRequest(String outTradeNo,BigDecimal amount,String reason,String idempotencyKey){}
}
