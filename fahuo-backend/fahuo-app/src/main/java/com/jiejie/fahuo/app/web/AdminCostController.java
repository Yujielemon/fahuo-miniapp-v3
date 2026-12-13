package com.jiejie.fahuo.app.web;
import com.jiejie.fahuo.app.service.AdminCostService;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import java.time.LocalDate;
@RestController
@RequestMapping("/api/v1/admin/finance/cost")
@PreAuthorize("hasAuthority('COST_READ')")
public class AdminCostController{
    private final AdminCostService s;
    public AdminCostController(AdminCostService s){this.s=s;}
    @GetMapping("/stocks") public ApiResponse<AdminCostService.Page<AdminCostService.Stock>> stocks(@AuthenticationPrincipal StaffPrincipal p,@RequestParam(required=false) Long warehouseId,@RequestParam(required=false) Long skuId,@RequestParam(defaultValue="false") boolean unknown,@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize){return ApiResponse.success(s.stocks(p.merchantId(),warehouseId,skuId,unknown,page,pageSize));}
    @GetMapping("/stocks/{id}/flows") public ApiResponse<AdminCostService.Page<AdminCostService.Flow>> flows(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id,@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize){return ApiResponse.success(s.flows(p.merchantId(),id,page,pageSize));}
    @GetMapping("/adjustments") public ApiResponse<AdminCostService.Page<AdminCostService.Adjustment>> adjustments(@AuthenticationPrincipal StaffPrincipal p,@RequestParam(required=false) String status,@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize){return ApiResponse.success(s.adjustments(p.merchantId(),status,page,pageSize));}
    @PostMapping("/adjustments") @PreAuthorize("hasAuthority('COST_READ') and hasAuthority('COST_SUBMIT')")
    public ApiResponse<AdminCostService.Adjustment> submit(@AuthenticationPrincipal StaffPrincipal p,@RequestBody AdminCostService.Command c){return ApiResponse.success(s.submit(p.merchantId(),p.staffId(),c));}
    @PostMapping("/adjustments/{id}/review") @PreAuthorize("hasAuthority('COST_READ') and hasAuthority('COST_APPROVE')")
    public ApiResponse<AdminCostService.Adjustment> review(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id,@RequestBody Review c){if(c.approve()==null)throw BusinessException.badRequest("COST_REVIEW","复核结果不能为空");boolean allowSelfReview=p.roles().contains("SUPER_ADMIN");return ApiResponse.success(s.review(p.merchantId(),id,p.staffId(),c.approve(),c.note(),allowSelfReview));}
    @GetMapping("/orders") public ApiResponse<AdminCostService.Page<AdminCostService.OrderCost>> orders(@AuthenticationPrincipal StaffPrincipal p,@RequestParam LocalDate from,@RequestParam LocalDate to,@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize){return ApiResponse.success(s.orders(p.merchantId(),from,to,page,pageSize));}
    @GetMapping("/report") public ApiResponse<AdminCostService.Report> report(@AuthenticationPrincipal StaffPrincipal p,@RequestParam LocalDate from,@RequestParam LocalDate to){return ApiResponse.success(s.report(p.merchantId(),from,to));}
    public record Review(Boolean approve,String note){}
}
