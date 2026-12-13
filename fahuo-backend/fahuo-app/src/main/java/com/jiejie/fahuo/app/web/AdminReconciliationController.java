package com.jiejie.fahuo.app.web;
import com.jiejie.fahuo.app.service.PaymentReconciliationService;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import java.time.LocalDate;
import java.util.List;
@RestController
@RequestMapping("/api/v1/admin/finance/reconciliation")
public class AdminReconciliationController{
    private final PaymentReconciliationService service;
    public AdminReconciliationController(PaymentReconciliationService service){this.service=service;}
    @PostMapping
    @PreAuthorize("hasAuthority('RECONCILIATION_RUN')")
    public ApiResponse<PaymentReconciliationService.RunView> run(@AuthenticationPrincipal StaffPrincipal staff,@RequestParam LocalDate date){
        return ApiResponse.success(service.run(staff.merchantId(),date));
    }
    @GetMapping
    @PreAuthorize("hasAuthority('RECONCILIATION_READ')")
    public ApiResponse<List<PaymentReconciliationService.RunView>> list(@AuthenticationPrincipal StaffPrincipal staff,@RequestParam(defaultValue="30") int limit){
        return ApiResponse.success(service.list(staff.merchantId(),limit));
    }
    @GetMapping("/{id}/differences")
    @PreAuthorize("hasAuthority('RECONCILIATION_READ')")
    public ApiResponse<List<PaymentReconciliationService.Difference>> differences(@AuthenticationPrincipal StaffPrincipal staff,@PathVariable long id,
            @RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="50") int pageSize){
        return ApiResponse.success(service.differences(staff.merchantId(),id,page,pageSize));
    }
}
