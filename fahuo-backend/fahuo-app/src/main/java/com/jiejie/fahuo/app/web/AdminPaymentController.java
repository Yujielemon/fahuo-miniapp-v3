package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.app.service.AdminPaymentQueryService;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/admin/finance/payments")
public class AdminPaymentController {
    private final AdminPaymentQueryService payments;
    public AdminPaymentController(AdminPaymentQueryService payments) { this.payments = payments; }

    @GetMapping
    @PreAuthorize("hasAuthority('PAYMENT_READ')")
    public ApiResponse<AdminPaymentQueryService.PaymentPage> list(
            @AuthenticationPrincipal StaffPrincipal staff,
            @RequestParam(required=false) String orderNo,
            @RequestParam(required=false) String status,
            @RequestParam(defaultValue="false") boolean reviewOnly,
            @RequestParam(defaultValue="1") int page,
            @RequestParam(defaultValue="20") int pageSize) {
        return ApiResponse.success(payments.list(staff.merchantId(), orderNo, status, reviewOnly, page, pageSize));
    }
}
