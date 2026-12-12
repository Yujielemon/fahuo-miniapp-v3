package com.jiejie.fahuo.app.web;
import com.jiejie.fahuo.app.service.AdminOrderService;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import java.time.LocalDate;
@RestController
@RequestMapping("/api/v1/admin/orders")
public class AdminOrderController{
    private final AdminOrderService service;
    public AdminOrderController(AdminOrderService service){this.service=service;}
    @GetMapping @PreAuthorize("hasAuthority('ORDER_READ')")
    public ApiResponse<AdminOrderService.Page> list(@AuthenticationPrincipal StaffPrincipal p,
            @RequestParam(required=false) String orderNo,@RequestParam(required=false) String orderStatus,
            @RequestParam(required=false) String paymentStatus,@RequestParam(required=false) String fulfillmentStatus,
            @RequestParam(required=false) Long warehouseId,@RequestParam(required=false) Long customerId,
            @RequestParam(required=false) LocalDate from,@RequestParam(required=false) LocalDate to,
            @RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize){
        return ApiResponse.success(service.list(p.merchantId(),orderNo,orderStatus,paymentStatus,fulfillmentStatus,warehouseId,customerId,from,to,page,pageSize));
    }
    @GetMapping("/{no}") @PreAuthorize("hasAuthority('ORDER_READ')")
    public ApiResponse<AdminOrderService.Detail> detail(@AuthenticationPrincipal StaffPrincipal p,@PathVariable String no){
        return ApiResponse.success(service.detail(p.merchantId(),no));
    }
    @GetMapping("/{no}/address") @PreAuthorize("hasAuthority('ORDER_READ') and hasAuthority('ORDER_ADDRESS_READ')")
    public ApiResponse<JsonNode> address(@AuthenticationPrincipal StaffPrincipal p,@PathVariable String no){
        return ApiResponse.success(service.address(p.merchantId(),no,p.staffId()));
    }
    @PutMapping("/{no}/remark") @PreAuthorize("hasAuthority('ORDER_READ') and hasAuthority('ORDER_REMARK')")
    public ApiResponse<AdminOrderService.Summary> remark(@AuthenticationPrincipal StaffPrincipal p,@PathVariable String no,@RequestBody Remark body){
        return ApiResponse.success(service.remark(p.merchantId(),no,p.staffId(),body.remark()));
    }
    @PostMapping("/{no}/close") @PreAuthorize("hasAuthority('ORDER_READ') and hasAuthority('ORDER_CLOSE')")
    public ApiResponse<AdminOrderService.Summary> close(@AuthenticationPrincipal StaffPrincipal p,@PathVariable String no){
        return ApiResponse.success(service.close(p.merchantId(),no,p.staffId()));
    }
    @PostMapping("/{no}/assign-warehouse") @PreAuthorize("hasAuthority('ORDER_READ') and hasAuthority('ORDER_WAREHOUSE_ASSIGN')")
    public ApiResponse<AdminOrderService.Summary> assignWarehouse(@AuthenticationPrincipal StaffPrincipal p,@PathVariable String no,@RequestBody AssignWarehouse body){
        return ApiResponse.success(service.assignWarehouse(p.merchantId(),no,p.staffId(),body==null?null:body.warehouseId()));
    }
    @PostMapping("/{no}/regenerate-fulfillment-tasks") @PreAuthorize("hasAuthority('ORDER_READ') and hasAuthority('ORDER_FULFILLMENT_REPAIR')")
    public ApiResponse<AdminOrderService.RegenerateResult> regenerateFulfillmentTasks(@AuthenticationPrincipal StaffPrincipal p,@PathVariable String no){
        return ApiResponse.success(service.regenerateFulfillmentTasks(p.merchantId(),no,p.staffId()));
    }
    public record Remark(String remark){}
    public record AssignWarehouse(Long warehouseId){}
}
