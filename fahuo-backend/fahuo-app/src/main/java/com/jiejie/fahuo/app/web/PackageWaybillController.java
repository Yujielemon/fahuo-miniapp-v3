package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.app.service.PackageWaybillService;
import com.jiejie.fahuo.app.logistics.PackageKuaidi100SubscriptionWorker;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/admin/fulfillments/{fulfillmentId}/packages/{packageId}")
@PreAuthorize("hasAuthority('SHIPPING_READ')")
public class PackageWaybillController {
    private final PackageWaybillService service;
    private final PackageKuaidi100SubscriptionWorker subscriptions;

    public PackageWaybillController(PackageWaybillService service,PackageKuaidi100SubscriptionWorker subscriptions) {
        this.service=service;this.subscriptions=subscriptions;
    }

    @PostMapping("/waybill")
    @PreAuthorize("hasAuthority('SHIPPING_READ') and hasAuthority('LOGISTICS_PACKAGE_LABEL_CREATE')")
    public ApiResponse<PackageWaybillService.WaybillView> create(
            @AuthenticationPrincipal StaffPrincipal p,
            @PathVariable long fulfillmentId,@PathVariable long packageId,
            @RequestBody PackageWaybillService.CreateCommand command) {
        return ApiResponse.success(service.createLabel(p.merchantId(),p.staffId(),fulfillmentId,packageId,command));
    }

    @GetMapping("/label-orders")
    public ApiResponse<List<PackageWaybillService.LabelAttemptView>> labelOrders(
            @AuthenticationPrincipal StaffPrincipal p,
            @PathVariable long fulfillmentId,@PathVariable long packageId) {
        return ApiResponse.success(service.labelOrders(p.merchantId(),fulfillmentId,packageId));
    }

    @GetMapping("/waybills")
    public ApiResponse<List<PackageWaybillService.WaybillView>> list(
            @AuthenticationPrincipal StaffPrincipal p,
            @PathVariable long fulfillmentId,@PathVariable long packageId) {
        return ApiResponse.success(service.list(p.merchantId(),fulfillmentId,packageId));
    }

    @PostMapping("/label-orders/{labelOrderId}/reconcile")
    @PreAuthorize("hasAuthority('SHIPPING_READ') and hasAuthority('LOGISTICS_PACKAGE_LABEL_CREATE')")
    public ApiResponse<PackageWaybillService.WaybillView> reconcile(
            @AuthenticationPrincipal StaffPrincipal p,
            @PathVariable long fulfillmentId,@PathVariable long packageId,@PathVariable long labelOrderId) {
        return ApiResponse.success(service.reconcile(p.merchantId(),p.staffId(),fulfillmentId,packageId,labelOrderId));
    }

    @PostMapping("/waybills/{waybillId}/cancel")
    @PreAuthorize("hasAuthority('SHIPPING_READ') and hasAuthority('LOGISTICS_PACKAGE_LABEL_CANCEL')")
    public ApiResponse<PackageWaybillService.WaybillView> cancel(
            @AuthenticationPrincipal StaffPrincipal p,
            @PathVariable long fulfillmentId,@PathVariable long packageId,@PathVariable long waybillId,
            @RequestBody Note note) {
        return ApiResponse.success(service.cancel(p.merchantId(),p.staffId(),fulfillmentId,packageId,waybillId,
                note==null?null:note.note()));
    }

    @PostMapping("/waybills/{waybillId}/cancel/reconcile")
    @PreAuthorize("hasAuthority('SHIPPING_READ') and hasAuthority('LOGISTICS_PACKAGE_LABEL_CANCEL')")
    public ApiResponse<PackageWaybillService.WaybillView> reconcileCancel(
            @AuthenticationPrincipal StaffPrincipal p,
            @PathVariable long fulfillmentId,@PathVariable long packageId,@PathVariable long waybillId,
            @RequestBody ResolutionEvidence evidence) {
        return ApiResponse.success(service.reconcileCancel(p.merchantId(),p.staffId(),fulfillmentId,packageId,waybillId,
                evidence==null?null:evidence.decision(),evidence==null?null:evidence.evidenceReference(),
                evidence==null?null:evidence.note()));
    }

    @PostMapping("/waybills/{waybillId}/print/reconcile")
    @PreAuthorize("hasAuthority('SHIPPING_READ') and hasAuthority('LOGISTICS_PACKAGE_LABEL_PRINT')")
    public ApiResponse<PackageWaybillService.WaybillView> reconcilePrint(
            @AuthenticationPrincipal StaffPrincipal p,
            @PathVariable long fulfillmentId,@PathVariable long packageId,@PathVariable long waybillId,
            @RequestBody ResolutionEvidence evidence) {
        return ApiResponse.success(service.reconcilePrint(p.merchantId(),p.staffId(),fulfillmentId,packageId,waybillId,
                evidence==null?null:evidence.decision(),evidence==null?null:evidence.evidenceReference(),
                evidence==null?null:evidence.note()));
    }

    @PostMapping("/waybills/{waybillId}/print/local")
    @PreAuthorize("hasAuthority('SHIPPING_READ') and hasAuthority('LOGISTICS_PACKAGE_LABEL_PRINT')")
    public ApiResponse<PackageWaybillService.WaybillView> confirmLocalPrint(
            @AuthenticationPrincipal StaffPrincipal p,
            @PathVariable long fulfillmentId,@PathVariable long packageId,@PathVariable long waybillId) {
        return ApiResponse.success(service.confirmPrint(p.merchantId(),p.staffId(),fulfillmentId,packageId,waybillId,false));
    }

    @PostMapping("/waybills/{waybillId}/print/provider")
    @PreAuthorize("hasAuthority('SHIPPING_READ') and hasAuthority('LOGISTICS_PACKAGE_LABEL_PRINT')")
    public ApiResponse<PackageWaybillService.WaybillView> confirmProviderPrint(
            @AuthenticationPrincipal StaffPrincipal p,
            @PathVariable long fulfillmentId,@PathVariable long packageId,@PathVariable long waybillId) {
        return ApiResponse.success(service.confirmPrint(p.merchantId(),p.staffId(),fulfillmentId,packageId,waybillId,true));
    }

    @PostMapping("/waybills/{waybillId}/print/reprint")
    @PreAuthorize("hasAuthority('SHIPPING_READ') and hasAuthority('LOGISTICS_PACKAGE_LABEL_PRINT')")
    public ApiResponse<PackageWaybillService.WaybillView> reprint(
            @AuthenticationPrincipal StaffPrincipal p,
            @PathVariable long fulfillmentId,@PathVariable long packageId,@PathVariable long waybillId) {
        return ApiResponse.success(service.reprint(p.merchantId(),p.staffId(),fulfillmentId,packageId,waybillId));
    }

    @PostMapping("/waybills/{waybillId}/track/sync")
    @PreAuthorize("hasAuthority('SHIPPING_READ') and hasAuthority('LOGISTICS_SYNC')")
    public ApiResponse<PackageWaybillService.WaybillView> syncTrack(
            @AuthenticationPrincipal StaffPrincipal p,
            @PathVariable long fulfillmentId,@PathVariable long packageId,@PathVariable long waybillId) {
        return ApiResponse.success(service.syncTrack(p.merchantId(),p.staffId(),fulfillmentId,packageId,waybillId));
    }

    @PostMapping("/waybills/{waybillId}/subscription-retry")
    @PreAuthorize("hasAuthority('SHIPPING_READ') and hasAuthority('LOGISTICS_SYNC')")
    public ApiResponse<PackageKuaidi100SubscriptionWorker.JobView> retrySubscription(
            @AuthenticationPrincipal StaffPrincipal p,@PathVariable long fulfillmentId,
            @PathVariable long packageId,@PathVariable long waybillId) {
        service.get(p.merchantId(),fulfillmentId,packageId,waybillId);
        return ApiResponse.success(subscriptions.retry(p.merchantId(),p.staffId(),waybillId));
    }

    @PostMapping("/ship")
    @PreAuthorize("hasAuthority('SHIPPING_READ') and hasAuthority('LOGISTICS_PACKAGE_SHIP')")
    public ApiResponse<PackageWaybillService.WaybillView> ship(
            @AuthenticationPrincipal StaffPrincipal p,
            @PathVariable long fulfillmentId,@PathVariable long packageId) {
        return ApiResponse.success(service.confirmShipped(p.merchantId(),p.staffId(),fulfillmentId,packageId));
    }

    public record Note(String note) {}
    public record ResolutionEvidence(String decision,String evidenceReference,String note) {}
}
