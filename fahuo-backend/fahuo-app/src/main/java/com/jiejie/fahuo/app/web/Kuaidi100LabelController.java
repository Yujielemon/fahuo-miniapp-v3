package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.app.service.Kuaidi100LabelService;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/admin/logistics/kuaidi100")
@PreAuthorize("hasAuthority('LOGISTICS_READ')")
public class Kuaidi100LabelController {
    private final Kuaidi100LabelService labels;

    public Kuaidi100LabelController(Kuaidi100LabelService labels) {
        this.labels=labels;
    }

    @PostMapping("/label-orders")
    @PreAuthorize("hasAuthority('LOGISTICS_READ') and hasAuthority('LOGISTICS_LABEL_CREATE')")
    public ApiResponse<Kuaidi100LabelService.LabelView> create(
            @AuthenticationPrincipal StaffPrincipal p,@RequestBody Kuaidi100LabelService.CreateLabelCommand c) {
        return ApiResponse.success(labels.createLabel(p.merchantId(),p.staffId(),c));
    }

    @GetMapping("/label-orders")
    public ApiResponse<java.util.List<Kuaidi100LabelService.LabelOrderSummary>> labelOrders(
            @AuthenticationPrincipal StaffPrincipal p,@RequestParam String orderNo) {
        return ApiResponse.success(labels.labelOrders(p.merchantId(),orderNo));
    }

    @PostMapping("/label-orders/{id}/reconcile")
    @PreAuthorize("hasAuthority('LOGISTICS_READ') and hasAuthority('LOGISTICS_LABEL_CREATE')")
    public ApiResponse<Kuaidi100LabelService.LabelView> reconcile(
            @AuthenticationPrincipal StaffPrincipal p,@PathVariable long id) {
        return ApiResponse.success(labels.reconcile(p.merchantId(),p.staffId(),id));
    }

    @GetMapping("/waybills/{id}")
    public ApiResponse<Kuaidi100LabelService.LabelView> get(
            @AuthenticationPrincipal StaffPrincipal p,@PathVariable long id) {
        return ApiResponse.success(labels.getWaybill(p.merchantId(),id));
    }

    @PostMapping("/waybills/{id}/cancel")
    @PreAuthorize("hasAuthority('LOGISTICS_READ') and hasAuthority('LOGISTICS_LABEL_CANCEL')")
    public ApiResponse<Kuaidi100LabelService.LabelView> cancel(
            @AuthenticationPrincipal StaffPrincipal p,@PathVariable long id,@RequestBody Note c) {
        return ApiResponse.success(labels.cancel(p.merchantId(),p.staffId(),id,c==null?null:c.note()));
    }

    @PostMapping("/waybills/{id}/confirm-provider-print")
    @PreAuthorize("hasAuthority('LOGISTICS_READ') and hasAuthority('LOGISTICS_LABEL_PRINT')")
    public ApiResponse<Kuaidi100LabelService.LabelView> confirmProviderPrint(
            @AuthenticationPrincipal StaffPrincipal p,@PathVariable long id) {
        return ApiResponse.success(labels.confirmProviderPrint(p.merchantId(),p.staffId(),id));
    }

    @PostMapping("/waybills/{id}/confirm-local-print")
    @PreAuthorize("hasAuthority('LOGISTICS_READ') and hasAuthority('LOGISTICS_LABEL_PRINT')")
    public ApiResponse<Kuaidi100LabelService.LabelView> confirmLocalPrint(
            @AuthenticationPrincipal StaffPrincipal p,@PathVariable long id) {
        return ApiResponse.success(labels.confirmLocalPrint(p.merchantId(),p.staffId(),id));
    }

    @PostMapping("/waybills/{id}/print/reconcile")
    @PreAuthorize("hasAuthority('LOGISTICS_READ') and hasAuthority('LOGISTICS_LABEL_PRINT')")
    public ApiResponse<Kuaidi100LabelService.LabelView> reconcilePrint(
            @AuthenticationPrincipal StaffPrincipal p,@PathVariable long id,
            @RequestBody PrintResolution c) {
        return ApiResponse.success(labels.reconcilePrint(p.merchantId(),p.staffId(),id,
                c==null?null:c.decision(),c==null?null:c.evidenceReference(),c==null?null:c.note()));
    }

    @PostMapping("/waybills/{id}/reprint")
    @PreAuthorize("hasAuthority('LOGISTICS_READ') and hasAuthority('LOGISTICS_LABEL_PRINT')")
    public ApiResponse<Kuaidi100LabelService.LabelView> reprint(
            @AuthenticationPrincipal StaffPrincipal p,@PathVariable long id) {
        return ApiResponse.success(labels.reprint(p.merchantId(),p.staffId(),id));
    }

    public record Note(String note) {}
    public record PrintResolution(String decision,String evidenceReference,String note) {}
}
