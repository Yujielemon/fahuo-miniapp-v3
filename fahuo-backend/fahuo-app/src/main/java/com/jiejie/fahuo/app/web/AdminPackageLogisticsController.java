package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.app.service.AdminPackageLogisticsService;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/admin/fulfillments/{fulfillmentId}/packages/{packageId}/logistics")
@PreAuthorize("hasAuthority('SHIPPING_READ')")
public class AdminPackageLogisticsController {
    private final AdminPackageLogisticsService service;

    public AdminPackageLogisticsController(AdminPackageLogisticsService service) {
        this.service=service;
    }

    @GetMapping
    @PreAuthorize("hasAuthority('SHIPPING_READ') and hasAuthority('LOGISTICS_READ')")
    public ApiResponse<AdminPackageLogisticsService.PackageView> get(
            @AuthenticationPrincipal StaffPrincipal p,@PathVariable long fulfillmentId,@PathVariable long packageId) {
        return ApiResponse.success(service.get(p.merchantId(),fulfillmentId,packageId));
    }

    @PutMapping("/carrier")
    @PreAuthorize("hasAuthority('SHIPPING_READ') and hasAuthority('SHIPPING_PREPARE')")
    public ApiResponse<AdminPackageLogisticsService.PackageView> selectCarrier(
            @AuthenticationPrincipal StaffPrincipal p,@PathVariable long fulfillmentId,@PathVariable long packageId,
            @RequestBody AdminPackageLogisticsService.CarrierCommand command) {
        return ApiResponse.success(service.selectCarrier(p.merchantId(),p.staffId(),fulfillmentId,packageId,command));
    }

    @PostMapping("/label-orders")
    @PreAuthorize("hasAuthority('SHIPPING_READ') and hasAuthority('LOGISTICS_LABEL_CREATE')")
    public ApiResponse<AdminPackageLogisticsService.PackageView> createLabel(
            @AuthenticationPrincipal StaffPrincipal p,@PathVariable long fulfillmentId,@PathVariable long packageId,
            @RequestBody AdminPackageLogisticsService.CreateLabelCommand command) {
        return ApiResponse.success(service.createLabel(p.merchantId(),p.staffId(),fulfillmentId,packageId,command));
    }

    @PostMapping("/label-orders/{labelOrderId}/reconcile")
    @PreAuthorize("hasAuthority('SHIPPING_READ') and hasAuthority('LOGISTICS_LABEL_CREATE')")
    public ApiResponse<AdminPackageLogisticsService.PackageView> reconcile(
            @AuthenticationPrincipal StaffPrincipal p,@PathVariable long fulfillmentId,@PathVariable long packageId,
            @PathVariable long labelOrderId) {
        return ApiResponse.success(service.reconcile(p.merchantId(),p.staffId(),fulfillmentId,packageId,labelOrderId));
    }

    @PostMapping("/waybills/{waybillId}/cancel")
    @PreAuthorize("hasAuthority('SHIPPING_READ') and hasAuthority('LOGISTICS_LABEL_CANCEL')")
    public ApiResponse<AdminPackageLogisticsService.PackageView> cancel(
            @AuthenticationPrincipal StaffPrincipal p,@PathVariable long fulfillmentId,@PathVariable long packageId,
            @PathVariable long waybillId,@RequestBody Note note) {
        return ApiResponse.success(service.cancelLabel(p.merchantId(),p.staffId(),fulfillmentId,packageId,
                waybillId,note==null?null:note.note()));
    }

    @PostMapping("/waybills/{waybillId}/reprint")
    @PreAuthorize("hasAuthority('SHIPPING_READ') and hasAuthority('LOGISTICS_LABEL_PRINT')")
    public ApiResponse<AdminPackageLogisticsService.PackageView> reprint(
            @AuthenticationPrincipal StaffPrincipal p,@PathVariable long fulfillmentId,@PathVariable long packageId,
            @PathVariable long waybillId) {
        return ApiResponse.success(service.reprint(p.merchantId(),p.staffId(),fulfillmentId,packageId,waybillId));
    }

    @PostMapping("/waybills/{waybillId}/confirm-local-print")
    @PreAuthorize("hasAuthority('SHIPPING_READ') and hasAuthority('LOGISTICS_LABEL_PRINT')")
    public ApiResponse<AdminPackageLogisticsService.PackageView> confirmLocalPrint(
            @AuthenticationPrincipal StaffPrincipal p,@PathVariable long fulfillmentId,@PathVariable long packageId,
            @PathVariable long waybillId) {
        return ApiResponse.success(service.confirmLocalPrint(p.merchantId(),p.staffId(),fulfillmentId,packageId,waybillId));
    }

    @PostMapping("/waybills/{waybillId}/confirm-provider-print")
    @PreAuthorize("hasAuthority('SHIPPING_READ') and hasAuthority('LOGISTICS_LABEL_PRINT')")
    public ApiResponse<AdminPackageLogisticsService.PackageView> confirmProviderPrint(
            @AuthenticationPrincipal StaffPrincipal p,@PathVariable long fulfillmentId,@PathVariable long packageId,
            @PathVariable long waybillId) {
        return ApiResponse.success(service.confirmProviderPrint(p.merchantId(),p.staffId(),fulfillmentId,packageId,waybillId));
    }

    @PostMapping("/ship")
    @PreAuthorize("hasAuthority('SHIPPING_READ') and hasAuthority('SHIPPING_CONFIRM')")
    public ApiResponse<AdminPackageLogisticsService.PackageView> ship(
            @AuthenticationPrincipal StaffPrincipal p,@PathVariable long fulfillmentId,@PathVariable long packageId) {
        return ApiResponse.success(service.ship(p.merchantId(),p.staffId(),fulfillmentId,packageId));
    }

    @PostMapping("/track/refresh")
    @PreAuthorize("hasAuthority('SHIPPING_READ') and hasAuthority('LOGISTICS_SYNC')")
    public ApiResponse<AdminPackageLogisticsService.PackageView> refreshTrack(
            @AuthenticationPrincipal StaffPrincipal p,@PathVariable long fulfillmentId,@PathVariable long packageId) {
        return ApiResponse.success(service.syncTrack(p.merchantId(),p.staffId(),fulfillmentId,packageId));
    }

    public record Note(String note) {}
}
