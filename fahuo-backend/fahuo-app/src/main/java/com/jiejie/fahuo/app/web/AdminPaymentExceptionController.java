package com.jiejie.fahuo.app.web;
import com.jiejie.fahuo.app.service.PaymentExceptionService;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import java.util.List;
@RestController
@RequestMapping("/api/v1/admin/finance/exceptions")
public class AdminPaymentExceptionController {
    private final PaymentExceptionService service;
    public AdminPaymentExceptionController(PaymentExceptionService service){this.service=service;}
    @GetMapping @PreAuthorize("hasAuthority('PAYMENT_EXCEPTION_READ')")
    public ApiResponse<PaymentExceptionService.Page> list(@AuthenticationPrincipal StaffPrincipal p,@RequestParam(required=false) String status,
            @RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize){
        return ApiResponse.success(service.list(p.merchantId(),status,page,pageSize));
    }
    @GetMapping("/{id}") @PreAuthorize("hasAuthority('PAYMENT_EXCEPTION_READ')")
    public ApiResponse<PaymentExceptionService.CaseView> get(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id){
        return ApiResponse.success(service.get(p.merchantId(),id));
    }
    @GetMapping("/{id}/events") @PreAuthorize("hasAuthority('PAYMENT_EXCEPTION_READ')")
    public ApiResponse<List<PaymentExceptionService.EventView>> events(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id){
        return ApiResponse.success(service.events(p.merchantId(),id));
    }
    @PostMapping("/scan") @PreAuthorize("hasAuthority('PAYMENT_EXCEPTION_HANDLE')")
    public ApiResponse<Integer> scan(@AuthenticationPrincipal StaffPrincipal p){return ApiResponse.success(service.scan(p.merchantId()));}
    @PostMapping("/{id}/sync") @PreAuthorize("hasAuthority('PAYMENT_EXCEPTION_HANDLE')")
    public ApiResponse<PaymentExceptionService.CaseView> sync(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id){
        return ApiResponse.success(service.sync(p.merchantId(),id,p.staffId()));
    }
    @PostMapping("/{id}/submit") @PreAuthorize("hasAuthority('PAYMENT_EXCEPTION_HANDLE')")
    public ApiResponse<PaymentExceptionService.CaseView> submit(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id,@RequestBody Note request){
        return ApiResponse.success(service.submit(p.merchantId(),id,p.staffId(),request.note()));
    }
    @PostMapping("/{id}/review") @PreAuthorize("hasAuthority('PAYMENT_EXCEPTION_APPROVE')")
    public ApiResponse<PaymentExceptionService.CaseView> review(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id,@RequestBody Review request){
        return ApiResponse.success(service.review(p.merchantId(),id,p.staffId(),request.approve(),request.note()));
    }
    @PostMapping("/{id}/reopen") @PreAuthorize("hasAuthority('PAYMENT_EXCEPTION_HANDLE')")
    public ApiResponse<PaymentExceptionService.CaseView> reopen(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id,@RequestBody Note request){
        return ApiResponse.success(service.reopen(p.merchantId(),id,p.staffId(),request.note()));
    }
    public record Note(String note){}
    public record Review(boolean approve,String note){}
}
