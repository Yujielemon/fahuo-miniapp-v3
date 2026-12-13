package com.jiejie.fahuo.app.web;
import com.jiejie.fahuo.app.service.AdminRefundRestockService;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
@RestController
@RequestMapping("/api/v1/admin/aftersale/restocks")
@PreAuthorize("hasAuthority('AFTERSALE_READ')")
public class AdminRefundRestockController {
    private final AdminRefundRestockService s;
    public AdminRefundRestockController(AdminRefundRestockService s){this.s=s;}
    @GetMapping public ApiResponse<AdminRefundRestockService.Page> list(@AuthenticationPrincipal StaffPrincipal p,@RequestParam(required=false) String status,@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize){return ApiResponse.success(s.list(p.merchantId(),status,page,pageSize));}
    @PostMapping @PreAuthorize("hasAuthority('AFTERSALE_READ') and hasAuthority('AFTERSALE_SUBMIT')")
    public ApiResponse<AdminRefundRestockService.Restock> submit(@AuthenticationPrincipal StaffPrincipal p,@RequestBody AdminRefundRestockService.Command c){return ApiResponse.success(s.submit(p.merchantId(),p.staffId(),c));}
    @PostMapping("/{id}/review") @PreAuthorize("hasAuthority('AFTERSALE_READ') and hasAuthority('AFTERSALE_APPROVE')")
    public ApiResponse<AdminRefundRestockService.Restock> review(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id,@RequestBody Review c){if(c.approve()==null)throw BusinessException.badRequest("RESTOCK_REVIEW","复核结果不能为空");return ApiResponse.success(s.review(p.merchantId(),id,p.staffId(),c.approve(),Boolean.TRUE.equals(c.physicalChecked()),c.note()));}
    public record Review(Boolean approve,Boolean physicalChecked,String note){}
}
