package com.jiejie.fahuo.app.web;
import com.jiejie.fahuo.app.service.AdminFinanceCenterService;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
@RestController
@RequestMapping("/api/v1/admin/finance/center")
@PreAuthorize("hasAuthority('FINANCE_READ')")
public class AdminFinanceCenterController {
    private final AdminFinanceCenterService s;
    public AdminFinanceCenterController(AdminFinanceCenterService s){this.s=s;}
    @GetMapping("/overview") public ApiResponse<AdminFinanceCenterService.Overview> overview(@AuthenticationPrincipal StaffPrincipal p){return ApiResponse.success(s.overview(p.merchantId()));}
    @GetMapping("/settlements") public ApiResponse<AdminFinanceCenterService.Page<AdminFinanceCenterService.Settlement>> settlements(@AuthenticationPrincipal StaffPrincipal p,@RequestParam(required=false) Long supplierId,@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize){return ApiResponse.success(s.settlements(p.merchantId(),supplierId,page,pageSize));}
    @GetMapping("/records") public ApiResponse<AdminFinanceCenterService.Page<AdminFinanceCenterService.RecordView>> records(@AuthenticationPrincipal StaffPrincipal p,@RequestParam(required=false) String status,@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize){return ApiResponse.success(s.records(p.merchantId(),status,page,pageSize));}
    @PostMapping("/records") @PreAuthorize("hasAuthority('FINANCE_READ') and hasAuthority('FINANCE_RECORD')")
    public ApiResponse<AdminFinanceCenterService.RecordView> submit(@AuthenticationPrincipal StaffPrincipal p,@RequestBody AdminFinanceCenterService.Command c){return ApiResponse.success(s.submit(p.merchantId(),p.staffId(),c));}
    @PostMapping("/records/{id}/review") @PreAuthorize("hasAuthority('FINANCE_READ') and hasAuthority('FINANCE_APPROVE')")
    public ApiResponse<AdminFinanceCenterService.RecordView> review(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id,@RequestBody Review c){if(c.approve()==null)throw BusinessException.badRequest("FINANCE_REVIEW","复核结果不能为空");return ApiResponse.success(s.review(p.merchantId(),id,p.staffId(),c.approve(),c.note()));}
    public record Review(Boolean approve,String note){}
}
