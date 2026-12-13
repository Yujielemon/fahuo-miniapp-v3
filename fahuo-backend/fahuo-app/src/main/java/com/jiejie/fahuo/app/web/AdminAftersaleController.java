package com.jiejie.fahuo.app.web;
import com.jiejie.fahuo.app.service.AdminAftersaleService;
import com.jiejie.fahuo.app.service.AdminRefundService;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
@RestController
@RequestMapping("/api/v1/admin/aftersale/cases")
@PreAuthorize("hasAuthority('AFTERSALE_CASE_READ')")
public class AdminAftersaleController{
    private final AdminAftersaleService s;private final AdminRefundService refunds;
    public AdminAftersaleController(AdminAftersaleService s,AdminRefundService refunds){this.s=s;this.refunds=refunds;}
    @GetMapping public ApiResponse<AdminAftersaleService.Page> list(@AuthenticationPrincipal StaffPrincipal p,@RequestParam(required=false) String status,@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize){return ApiResponse.success(s.list(p.merchantId(),status,page,pageSize));}
    @GetMapping("/{id}") public ApiResponse<AdminAftersaleService.Case> detail(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id){return ApiResponse.success(s.detail(p.merchantId(),id));}
    @PostMapping("/{id}/review") @PreAuthorize("hasAuthority('AFTERSALE_CASE_READ') and hasAuthority('AFTERSALE_CASE_REVIEW')")
    public ApiResponse<AdminAftersaleService.Case> review(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id,@RequestBody Review c){if(c.approve()==null)throw BusinessException.badRequest("AFTERSALE_REVIEW","审核结果不能为空");return ApiResponse.success(s.review(p.merchantId(),id,p.staffId(),c.approve(),c.note(),c.instruction()));}
    @PostMapping("/{id}/inspect") @PreAuthorize("hasAuthority('AFTERSALE_CASE_READ') and hasAuthority('AFTERSALE_INSPECT')")
    public ApiResponse<AdminAftersaleService.Case> inspect(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id,@RequestBody Inspection c){return ApiResponse.success(s.inspect(p.merchantId(),id,p.staffId(),c.disposition(),Boolean.TRUE.equals(c.allReceived()),c.note()));}
    @PostMapping("/{id}/inspect-items") @PreAuthorize("hasAuthority('AFTERSALE_CASE_READ') and hasAuthority('AFTERSALE_INSPECT')")
    public ApiResponse<AdminAftersaleService.Case> inspectItems(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id,@RequestBody ItemInspection c){return ApiResponse.success(s.inspectItems(p.merchantId(),id,p.staffId(),c.items()==null?null:c.items().stream().map(i->new AdminAftersaleService.ItemInspection(i.orderItemId(),i.receivedQuantity(),i.sellableQuantity(),i.quarantineQuantity())).toList(),c.note()));}
    @PostMapping("/{id}/approve") @PreAuthorize("hasAuthority('AFTERSALE_CASE_READ') and hasAuthority('AFTERSALE_FINANCE_APPROVE')")
    public ApiResponse<AdminAftersaleService.Case> approve(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id,@RequestBody Note c){return ApiResponse.success(s.approve(p.merchantId(),id,p.staffId(),c.note()));}
    @PostMapping("/{id}/execute") @PreAuthorize("hasAuthority('AFTERSALE_CASE_READ') and hasAuthority('REFUND_MANAGE')")
    public ApiResponse<AdminRefundService.RefundView> execute(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id){return ApiResponse.success(refunds.executeApproved(p.merchantId(),id));}
    @GetMapping("/{id}/events")
    public ApiResponse<java.util.List<AdminAftersaleService.Event>> events(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id){return ApiResponse.success(s.events(p.merchantId(),id));}
    @PostMapping("/{id}/sync") @PreAuthorize("hasAuthority('AFTERSALE_CASE_READ') and hasAuthority('REFUND_MANAGE')")
    public ApiResponse<AdminRefundService.RefundView> sync(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id){return ApiResponse.success(refunds.sync(p.merchantId(),s.approvedRefundNo(p.merchantId(),id)));}
    @PostMapping("/{id}/close-quarantine") @PreAuthorize("hasAuthority('AFTERSALE_CASE_READ') and hasAuthority('AFTERSALE_APPROVE')")
    public ApiResponse<AdminAftersaleService.Case> close(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id){return ApiResponse.success(s.closeQuarantine(p.merchantId(),id,p.staffId()));}
    @PostMapping("/{id}/supplement-confirm") @PreAuthorize("hasAuthority('AFTERSALE_CASE_READ') and hasAuthority('AFTERSALE_FINANCE_APPROVE')")
    public ApiResponse<AdminAftersaleService.Case> supplementConfirm(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id,@RequestBody Note c){return ApiResponse.success(s.confirmSupplement(p.merchantId(),id,p.staffId(),c.note()));}
    public record Review(Boolean approve,String note,String instruction){}
    public record Inspection(String disposition,Boolean allReceived,String note){}
    public record ItemInspection(java.util.List<Item> items,String note){
        public record Item(long orderItemId,int receivedQuantity,int sellableQuantity,int quarantineQuantity){}
    }
    public record Note(String note){}
}
