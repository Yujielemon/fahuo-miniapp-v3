package com.jiejie.fahuo.app.web;
import com.jiejie.fahuo.app.service.AdminCustomerService;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import java.util.List;
@RestController
@RequestMapping("/api/v1/admin/customers")
public class AdminCustomerController {
    private final AdminCustomerService service;
    public AdminCustomerController(AdminCustomerService service){this.service=service;}
    @GetMapping @PreAuthorize("hasAuthority('CUSTOMER_READ')")
    public ApiResponse<AdminCustomerService.Page> list(@AuthenticationPrincipal StaffPrincipal p,@RequestParam(required=false) Long id,
       @RequestParam(required=false) String customerNo,@RequestParam(required=false) String keyword,
       @RequestParam(required=false) Integer status,@RequestParam(required=false) String level,
       @RequestParam(required=false) String tag,@RequestParam(required=false) String codeStatus,@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize){
        return ApiResponse.success(service.list(p.merchantId(),id,customerNo,keyword,status,level,tag,codeStatus,page,pageSize));
    }
    @GetMapping("/{id}") @PreAuthorize("hasAuthority('CUSTOMER_READ')")
    public ApiResponse<AdminCustomerService.CustomerView> get(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id){return ApiResponse.success(service.get(p.merchantId(),id));}
    @PutMapping("/{id}") @PreAuthorize("hasAuthority('CUSTOMER_READ') and hasAuthority('CUSTOMER_EDIT')")
    public ApiResponse<AdminCustomerService.CustomerView> edit(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id,@RequestBody AdminCustomerService.ProfileCommand body){
        return ApiResponse.success(service.edit(p.merchantId(),id,p.staffId(),body));
    }
    @PutMapping("/{id}/status") @PreAuthorize("hasAuthority('CUSTOMER_READ') and hasAuthority('CUSTOMER_STATUS')")
    public ApiResponse<AdminCustomerService.CustomerView> status(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id,@RequestBody Status body){
        if(body.status()==null)throw BusinessException.badRequest("CUSTOMER_STATUS_INVALID","客户状态不能为空");
        return ApiResponse.success(service.status(p.merchantId(),id,p.staffId(),body.status()));
    }
    @GetMapping("/{id}/phone") @PreAuthorize("hasAuthority('CUSTOMER_READ') and hasAuthority('CUSTOMER_PHONE_READ')")
    public ApiResponse<AdminCustomerService.PhoneView> phone(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id){return ApiResponse.success(service.phone(p.merchantId(),id,p.staffId()));}
    @GetMapping("/{id}/orders") @PreAuthorize("hasAuthority('CUSTOMER_READ') and hasAuthority('ORDER_READ')")
    public ApiResponse<List<AdminCustomerService.OrderView>> orders(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id,@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize){
        return ApiResponse.success(service.orders(p.merchantId(),id,page,pageSize));
    }
    public record Status(Integer status){}
}
