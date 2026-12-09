package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.app.service.AdminFulfillmentService;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/admin/fulfillments")
@PreAuthorize("hasAuthority('SHIPPING_READ')")
public class AdminFulfillmentController {
    private final AdminFulfillmentService service;

    public AdminFulfillmentController(AdminFulfillmentService service) {
        this.service=service;
    }

    @GetMapping
    public ApiResponse<AdminFulfillmentService.Page> list(
            @AuthenticationPrincipal StaffPrincipal principal,
            @RequestParam(required=false) String state,
            @RequestParam(required=false) String orderNo,
            @RequestParam(required=false) Long warehouseId,
            @RequestParam(defaultValue="1") int page,
            @RequestParam(defaultValue="20") int pageSize) {
        return ApiResponse.success(service.list(principal.merchantId(),state,orderNo,warehouseId,page,pageSize));
    }

    @GetMapping("/{id}")
    public ApiResponse<AdminFulfillmentService.Detail> detail(
            @AuthenticationPrincipal StaffPrincipal principal,@PathVariable long id) {
        return ApiResponse.success(service.detail(principal.merchantId(),id));
    }

    @GetMapping("/{id}/packages")
    public ApiResponse<AdminFulfillmentService.PackageWorkspace> packages(
            @AuthenticationPrincipal StaffPrincipal principal,@PathVariable long id) {
        return ApiResponse.success(service.packageWorkspace(principal.merchantId(),id));
    }

    @PostMapping("/{id}/packages")
    @PreAuthorize("hasAuthority('SHIPPING_READ') and hasAuthority('SHIPPING_PREPARE')")
    public ApiResponse<AdminFulfillmentService.PackageWorkspace> createPackage(
            @AuthenticationPrincipal StaffPrincipal principal,@PathVariable long id,
            @RequestBody(required=false) AdminFulfillmentService.PackageCommand command) {
        return ApiResponse.success(service.createPackage(principal.merchantId(),id,principal.staffId(),command));
    }

    @PutMapping("/{id}/packages/{packageId}")
    @PreAuthorize("hasAuthority('SHIPPING_READ') and hasAuthority('SHIPPING_PREPARE')")
    public ApiResponse<AdminFulfillmentService.PackageWorkspace> updatePackage(
            @AuthenticationPrincipal StaffPrincipal principal,@PathVariable long id,@PathVariable long packageId,
            @RequestBody AdminFulfillmentService.PackageCommand command) {
        return ApiResponse.success(service.updatePackage(principal.merchantId(),id,packageId,principal.staffId(),command));
    }

    @PostMapping("/{id}/packages/{packageId}/pack")
    @PreAuthorize("hasAuthority('SHIPPING_READ') and hasAuthority('SHIPPING_PREPARE')")
    public ApiResponse<AdminFulfillmentService.PackageWorkspace> packPackage(
            @AuthenticationPrincipal StaffPrincipal principal,@PathVariable long id,@PathVariable long packageId) {
        return ApiResponse.success(service.packPackage(principal.merchantId(),id,packageId,principal.staffId()));
    }

    @PostMapping("/{id}/packages/{packageId}/cancel")
    @PreAuthorize("hasAuthority('SHIPPING_READ') and hasAuthority('SHIPPING_PREPARE')")
    public ApiResponse<AdminFulfillmentService.PackageWorkspace> cancelPackage(
            @AuthenticationPrincipal StaffPrincipal principal,@PathVariable long id,@PathVariable long packageId) {
        return ApiResponse.success(service.cancelPackage(principal.merchantId(),id,packageId,principal.staffId()));
    }

    @PostMapping("/{id}/start")
    @PreAuthorize("hasAuthority('SHIPPING_READ') and hasAuthority('SHIPPING_PREPARE')")
    public ApiResponse<AdminFulfillmentService.TaskRow> start(
            @AuthenticationPrincipal StaffPrincipal principal,@PathVariable long id) {
        return ApiResponse.success(service.startPicking(principal.merchantId(),id,principal.staffId()));
    }

    @PostMapping("/{id}/pack")
    @PreAuthorize("hasAuthority('SHIPPING_READ') and hasAuthority('SHIPPING_PREPARE')")
    public ApiResponse<AdminFulfillmentService.TaskRow> pack(
            @AuthenticationPrincipal StaffPrincipal principal,@PathVariable long id,
            @RequestBody List<AdminFulfillmentService.CheckItem> checks) {
        return ApiResponse.success(service.pack(principal.merchantId(),id,principal.staffId(),checks));
    }
}
