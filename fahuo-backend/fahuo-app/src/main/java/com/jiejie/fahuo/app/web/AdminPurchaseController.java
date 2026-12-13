package com.jiejie.fahuo.app.web;
import com.jiejie.fahuo.app.service.AdminPurchaseService;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
@RestController
@RequestMapping("/api/v1/admin/purchase")
@PreAuthorize("hasAuthority('PURCHASE_READ')")
public class AdminPurchaseController {
    private final AdminPurchaseService s;
    public AdminPurchaseController(AdminPurchaseService s){this.s=s;}
    @GetMapping("/suppliers") public ApiResponse<AdminPurchaseService.Page<AdminPurchaseService.Supplier>> suppliers(@AuthenticationPrincipal StaffPrincipal p,@RequestParam(required=false) String keyword,@RequestParam(required=false) Integer status,@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize){return ApiResponse.success(s.suppliers(p.merchantId(),keyword,status,page,pageSize));}
    @PostMapping("/suppliers") @PreAuthorize("hasAuthority('PURCHASE_READ') and hasAuthority('SUPPLIER_MANAGE')")
    public ApiResponse<AdminPurchaseService.Supplier> createSupplier(@AuthenticationPrincipal StaffPrincipal p,@RequestBody AdminPurchaseService.SupplierCommand c){return ApiResponse.success(s.saveSupplier(p.merchantId(),null,p.staffId(),c));}
    @PutMapping("/suppliers/{id}") @PreAuthorize("hasAuthority('PURCHASE_READ') and hasAuthority('SUPPLIER_MANAGE') and hasAuthority('SUPPLIER_CONTACT_READ')")
    public ApiResponse<AdminPurchaseService.Supplier> editSupplier(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id,@RequestBody AdminPurchaseService.SupplierCommand c){return ApiResponse.success(s.saveSupplier(p.merchantId(),id,p.staffId(),c));}
    @GetMapping("/suppliers/{id}/contact") @PreAuthorize("hasAuthority('PURCHASE_READ') and hasAuthority('SUPPLIER_CONTACT_READ')")
    public ApiResponse<AdminPurchaseService.Contact> contact(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id){return ApiResponse.success(s.contact(p.merchantId(),id,p.staffId()));}
    @GetMapping("/suppliers/{id}/history") public ApiResponse<AdminPurchaseService.Page<AdminPurchaseService.History>> history(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id,@RequestParam(required=false) Long skuId,@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize){return ApiResponse.success(s.history(p.merchantId(),id,skuId,page,pageSize));}
    @GetMapping("/orders") public ApiResponse<AdminPurchaseService.Page<AdminPurchaseService.Order>> list(@AuthenticationPrincipal StaffPrincipal p,@RequestParam(required=false) String status,@RequestParam(required=false) Long supplierId,@RequestParam(required=false) Long warehouseId,@RequestParam(required=false) String purchaseNo,@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize){return ApiResponse.success(s.list(p.merchantId(),status,supplierId,warehouseId,purchaseNo,page,pageSize));}
    @GetMapping("/orders/{id}") public ApiResponse<AdminPurchaseService.Detail> detail(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id){return ApiResponse.success(s.detail(p.merchantId(),id));}
    @PostMapping("/orders") @PreAuthorize("hasAuthority('PURCHASE_READ') and hasAuthority('PURCHASE_SUBMIT')")
    public ApiResponse<AdminPurchaseService.Order> create(@AuthenticationPrincipal StaffPrincipal p,@RequestBody AdminPurchaseService.Create c){return ApiResponse.success(s.create(p.merchantId(),p.staffId(),c));}
    @PostMapping("/orders/{id}/review") @PreAuthorize("hasAuthority('PURCHASE_READ') and hasAuthority('PURCHASE_APPROVE')")
    public ApiResponse<AdminPurchaseService.Order> review(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id,@RequestBody Review c){return ApiResponse.success(s.reviewOrder(p.merchantId(),id,p.staffId(),decision(c),c.note()));}
    @PostMapping("/orders/{id}/close") @PreAuthorize("hasAuthority('PURCHASE_READ') and hasAuthority('PURCHASE_APPROVE')")
    public ApiResponse<AdminPurchaseService.Order> close(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id,@RequestBody Note c){return ApiResponse.success(s.close(p.merchantId(),id,p.staffId(),c.note()));}
    @GetMapping("/orders/{id}/movements") public ApiResponse<AdminPurchaseService.Page<AdminPurchaseService.Movement>> movements(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id,@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize){return ApiResponse.success(s.movements(p.merchantId(),id,page,pageSize));}
    @PostMapping("/orders/{id}/movements") @PreAuthorize("hasAuthority('PURCHASE_READ') and hasAuthority('PURCHASE_SUBMIT')")
    public ApiResponse<AdminPurchaseService.Movement> submitMove(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id,@RequestBody AdminPurchaseService.MoveCommand c){return ApiResponse.success(s.submitMove(p.merchantId(),id,p.staffId(),c));}
    @PostMapping("/orders/{id}/movements/{key}/review") @PreAuthorize("hasAuthority('PURCHASE_READ') and hasAuthority('PURCHASE_APPROVE')")
    public ApiResponse<AdminPurchaseService.Movement> reviewMove(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id,@PathVariable long key,@RequestBody Review c){return ApiResponse.success(s.reviewMove(p.merchantId(),id,key,p.staffId(),decision(c),c.note()));}
    private boolean decision(Review c){if(c.approve()==null)throw BusinessException.badRequest("PURCHASE_REVIEW_INVALID","复核结果不能为空");return c.approve();}
    public record Review(Boolean approve,String note){}
    public record Note(String note){}
}
