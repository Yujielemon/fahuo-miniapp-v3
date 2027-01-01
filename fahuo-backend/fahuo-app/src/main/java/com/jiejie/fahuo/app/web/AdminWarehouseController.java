package com.jiejie.fahuo.app.web;
import com.jiejie.fahuo.app.service.AdminWarehouseService;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import java.util.List;
@RestController
@RequestMapping("/api/v1/admin/warehouse")
@PreAuthorize("hasAuthority('WAREHOUSE_READ')")
public class AdminWarehouseController {
    private final AdminWarehouseService s;
    public AdminWarehouseController(AdminWarehouseService s){this.s=s;}
    @GetMapping
    public ApiResponse<List<AdminWarehouseService.Warehouse>> warehouses(@AuthenticationPrincipal StaffPrincipal p){return ApiResponse.success(s.warehouses(p.merchantId()));}
    @PostMapping @PreAuthorize("hasAuthority('WAREHOUSE_READ') and hasAuthority('WAREHOUSE_MANAGE')")
    public ApiResponse<AdminWarehouseService.Warehouse> create(@AuthenticationPrincipal StaffPrincipal p,@RequestBody AdminWarehouseService.WarehouseCommand c){return ApiResponse.success(s.saveWarehouse(p.merchantId(),null,p.staffId(),c));}
    @PutMapping("/{id}") @PreAuthorize("hasAuthority('WAREHOUSE_READ') and hasAuthority('WAREHOUSE_MANAGE')")
    public ApiResponse<AdminWarehouseService.Warehouse> update(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id,@RequestBody AdminWarehouseService.WarehouseCommand c){return ApiResponse.success(s.saveWarehouse(p.merchantId(),id,p.staffId(),c));}
    @GetMapping("/skus")
    public ApiResponse<AdminWarehouseService.Page<AdminWarehouseService.SkuOption>> skuOptions(
            @AuthenticationPrincipal StaffPrincipal p,
            @RequestParam(required=false) String q,
            @RequestParam(defaultValue="1") int page,
            @RequestParam(defaultValue="100") int pageSize){
        return ApiResponse.success(s.skuOptions(p.merchantId(),q,page,pageSize));
    }
    @GetMapping("/stocks")
    public ApiResponse<AdminWarehouseService.Page<AdminWarehouseService.Stock>> stocks(@AuthenticationPrincipal StaffPrincipal p,@RequestParam(required=false) Long warehouseId,@RequestParam(required=false) Long skuId,@RequestParam(defaultValue="false") boolean warningOnly,@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize){return ApiResponse.success(s.stocks(p.merchantId(),warehouseId,skuId,warningOnly,page,pageSize));}
    @PutMapping("/stocks/{warehouseId}/{skuId}/warning") @PreAuthorize("hasAuthority('WAREHOUSE_READ') and hasAuthority('WAREHOUSE_MANAGE')")
    public ApiResponse<Boolean> warning(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long warehouseId,@PathVariable long skuId,@RequestBody Warning c){s.warning(p.merchantId(),warehouseId,skuId,p.staffId(),c.quantity());return ApiResponse.success(true);}
    @GetMapping("/operations")
    public ApiResponse<AdminWarehouseService.Page<AdminWarehouseService.Operation>> operations(@AuthenticationPrincipal StaffPrincipal p,@RequestParam(required=false) String status,@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize){return ApiResponse.success(s.operations(p.merchantId(),status,page,pageSize));}
    @PostMapping("/operations") @PreAuthorize("hasAuthority('WAREHOUSE_READ') and hasAuthority('INVENTORY_SUBMIT')")
    public ApiResponse<AdminWarehouseService.Operation> submit(@AuthenticationPrincipal StaffPrincipal p,@RequestBody AdminWarehouseService.OperationCommand c){return ApiResponse.success(s.submit(p.merchantId(),p.staffId(),c));}
    @PostMapping("/operations/{id}/review") @PreAuthorize("hasAuthority('WAREHOUSE_READ') and hasAuthority('INVENTORY_APPROVE')")
    public ApiResponse<AdminWarehouseService.Operation> review(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id,@RequestBody Review c){if(c.approve()==null)throw BusinessException.badRequest("INVENTORY_REVIEW_INVALID","审批结果不能为空");boolean allowSelfReview=p.roles().contains("SUPER_ADMIN");return ApiResponse.success(s.review(p.merchantId(),id,p.staffId(),c.approve(),c.note(),allowSelfReview));}
    @GetMapping("/flows")
    public ApiResponse<AdminWarehouseService.Page<AdminWarehouseService.Flow>> flows(@AuthenticationPrincipal StaffPrincipal p,@RequestParam(required=false) Long warehouseId,@RequestParam(required=false) Long skuId,@RequestParam(required=false) String referenceType,@RequestParam(required=false) Long referenceId,@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize){return ApiResponse.success(s.flows(p.merchantId(),warehouseId,skuId,referenceType,referenceId,page,pageSize));}
    // V6-21: read-only inventory patrol; differences only alert, stock is
    // never auto-corrected (fix via a reviewed STOCKTAKE operation).
    @PostMapping("/inventory-patrol") @PreAuthorize("hasAuthority('WAREHOUSE_READ') and hasAuthority('WAREHOUSE_MANAGE')")
    public ApiResponse<AdminWarehouseService.PatrolReport> inventoryPatrol(@AuthenticationPrincipal StaffPrincipal p){return ApiResponse.success(s.inventoryPatrol(p.merchantId(),p.staffId()));}
    public record Warning(Long quantity){}
    public record Review(Boolean approve,String note){}
}
