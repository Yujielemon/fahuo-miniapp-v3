package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.app.logistics.Kuaidi100ValueAddedClient;
import com.jiejie.fahuo.app.service.Kuaidi100CustomPrintService;
import com.jiejie.fahuo.app.service.Kuaidi100InterceptService;
import com.jiejie.fahuo.app.service.Kuaidi100ValueAddedService;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * V49: Kuaidi100 value-added admin endpoints.
 *
 * <p>All endpoints reuse existing authorities (LOGISTICS_READ for reads,
 * LOGISTICS_LABEL_CREATE for intercept writes, LOGISTICS_LABEL_PRINT for
 * custom print) so no new permission seeds are needed. The intercept
 * callback is public and signature-checked in its own controller.
 */
@RestController
@RequestMapping("/api/v1/admin/logistics/kuaidi100")
@PreAuthorize("hasAuthority('LOGISTICS_READ')")
public class Kuaidi100ValueAddedController {
    private final Kuaidi100ValueAddedService valueAdded;
    private final Kuaidi100InterceptService intercepts;
    private final Kuaidi100CustomPrintService customPrint;

    public Kuaidi100ValueAddedController(Kuaidi100ValueAddedService valueAdded,
            Kuaidi100InterceptService intercepts, Kuaidi100CustomPrintService customPrint) {
        this.valueAdded = valueAdded;
        this.intercepts = intercepts;
        this.customPrint = customPrint;
    }

    @GetMapping("/detect")
    public ApiResponse<List<Kuaidi100ValueAddedClient.CarrierCandidate>> detect(
            @AuthenticationPrincipal StaffPrincipal p, @RequestParam String trackingNo) {
        return ApiResponse.success(valueAdded.detect(trackingNo));
    }

    @PostMapping("/quote")
    public ApiResponse<List<Kuaidi100ValueAddedService.QuoteRow>> quote(
            @AuthenticationPrincipal StaffPrincipal p,
            @RequestBody Kuaidi100ValueAddedService.QuoteCommand command) {
        return ApiResponse.success(valueAdded.quote(p.merchantId(), command));
    }

    @GetMapping("/waybills/{id}/eta")
    public ApiResponse<Kuaidi100ValueAddedService.EtaView> eta(
            @AuthenticationPrincipal StaffPrincipal p, @PathVariable long id) {
        return ApiResponse.success(valueAdded.estimateArrival(p.merchantId(), id));
    }

    @GetMapping("/waybills/{id}/map-track")
    public ApiResponse<Kuaidi100ValueAddedService.MapTrackView> mapTrack(
            @AuthenticationPrincipal StaffPrincipal p, @PathVariable long id) {
        return ApiResponse.success(valueAdded.mapTrack(p.merchantId(), id));
    }

    @GetMapping("/waybills/{id}/attachments")
    public ApiResponse<List<Kuaidi100ValueAddedClient.AttachmentFile>> attachments(
            @AuthenticationPrincipal StaffPrincipal p, @PathVariable long id) {
        return ApiResponse.success(valueAdded.attachments(p.merchantId(), id));
    }

    @PostMapping("/waybills/{id}/print-packing-list")
    @PreAuthorize("hasAuthority('LOGISTICS_READ') and hasAuthority('LOGISTICS_LABEL_PRINT')")
    public ApiResponse<Kuaidi100CustomPrintService.PrintView> printPackingList(
            @AuthenticationPrincipal StaffPrincipal p, @PathVariable long id) {
        return ApiResponse.success(customPrint.printPackingList(p.merchantId(), p.staffId(), id));
    }

    @GetMapping("/waybills/{id}/print-jobs")
    public ApiResponse<List<Kuaidi100CustomPrintService.PrintView>> printJobs(
            @AuthenticationPrincipal StaffPrincipal p, @PathVariable long id) {
        return ApiResponse.success(customPrint.list(p.merchantId(), id));
    }

    @PostMapping("/waybills/{id}/print-jobs/{jobId}/reprint")
    @PreAuthorize("hasAuthority('LOGISTICS_READ') and hasAuthority('LOGISTICS_LABEL_PRINT')")
    public ApiResponse<Kuaidi100CustomPrintService.PrintView> reprintPackingList(
            @AuthenticationPrincipal StaffPrincipal p, @PathVariable long id, @PathVariable long jobId) {
        return ApiResponse.success(customPrint.reprint(p.merchantId(), p.staffId(), jobId));
    }

    @PostMapping("/waybills/{id}/intercept")
    @PreAuthorize("hasAuthority('LOGISTICS_READ') and hasAuthority('LOGISTICS_LABEL_CREATE')")
    public ApiResponse<Kuaidi100InterceptService.InterceptView> intercept(
            @AuthenticationPrincipal StaffPrincipal p, @PathVariable long id,
            @RequestBody Kuaidi100InterceptService.InterceptCommand command) {
        return ApiResponse.success(intercepts.requestIntercept(p.merchantId(), p.staffId(), id, command));
    }

    // MULTI package waybills: explicit unsupported error (see service).
    @PostMapping("/package-waybills/{id}/intercept")
    @PreAuthorize("hasAuthority('LOGISTICS_READ') and hasAuthority('LOGISTICS_LABEL_CREATE')")
    public ApiResponse<Kuaidi100InterceptService.InterceptView> packageIntercept(
            @AuthenticationPrincipal StaffPrincipal p, @PathVariable long id,
            @RequestBody Kuaidi100InterceptService.InterceptCommand command) {
        return ApiResponse.success(intercepts.requestPackageIntercept(p.merchantId(), p.staffId(), id, command));
    }

    @GetMapping("/waybills/{id}/intercept-status")
    public ApiResponse<Kuaidi100InterceptService.InterceptView> interceptStatus(
            @AuthenticationPrincipal StaffPrincipal p, @PathVariable long id) {
        return ApiResponse.success(intercepts.interceptStatus(p.merchantId(), id));
    }

    @PostMapping("/waybills/{id}/intercept-cancel")
    @PreAuthorize("hasAuthority('LOGISTICS_READ') and hasAuthority('LOGISTICS_LABEL_CREATE')")
    public ApiResponse<Kuaidi100InterceptService.InterceptView> interceptCancel(
            @AuthenticationPrincipal StaffPrincipal p, @PathVariable long id,
            @RequestBody(required = false) Kuaidi100LabelController.Note body) {
        return ApiResponse.success(intercepts.cancelIntercept(p.merchantId(), p.staffId(), id,
                body == null ? null : body.note()));
    }

    @GetMapping("/waybills/{id}/intercepts")
    public ApiResponse<List<Kuaidi100InterceptService.InterceptView>> interceptList(
            @AuthenticationPrincipal StaffPrincipal p, @PathVariable long id) {
        return ApiResponse.success(intercepts.list(p.merchantId(), id));
    }
}
