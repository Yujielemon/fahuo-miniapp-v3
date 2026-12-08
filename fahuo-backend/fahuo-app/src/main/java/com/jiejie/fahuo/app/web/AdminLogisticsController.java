package com.jiejie.fahuo.app.web;
import com.jiejie.fahuo.app.service.AdminLogisticsService;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.http.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.util.StringUtils;
@RestController
@RequestMapping("/api/v1/admin/logistics")
@PreAuthorize("hasAuthority('LOGISTICS_READ')")
public class AdminLogisticsController {
    private final AdminLogisticsService s;
    private final com.jiejie.fahuo.app.wechat.WechatLogisticsGateway gateway;
    private final com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsGateway kuaidi100;
    private final String merchantCode;
    private final boolean labelSigningCredentialsReady;
    public AdminLogisticsController(AdminLogisticsService s,com.jiejie.fahuo.app.wechat.WechatLogisticsGateway gateway,
        com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsGateway kuaidi100,
        @org.springframework.beans.factory.annotation.Value("${fahuo.consumer.merchant-code:fahuo}") String merchantCode,
        @org.springframework.beans.factory.annotation.Value("${fahuo.logistics.kuaidi100.key:}") String apiKey,
        @org.springframework.beans.factory.annotation.Value("${fahuo.logistics.kuaidi100.secret:}") String apiSecret){
        this.s=s;this.gateway=gateway;this.kuaidi100=kuaidi100;this.merchantCode=merchantCode;
        this.labelSigningCredentialsReady=StringUtils.hasText(apiKey)&&StringUtils.hasText(apiSecret);
    }
    @GetMapping("/kuaidi100/status")
    public ApiResponse<Kuaidi100Status> kuaidi100Status(){
        return ApiResponse.success(new Kuaidi100Status(kuaidi100.enabled(),kuaidi100.subscriptionEnabled(),
            kuaidi100.callbackEnabled(),labelSigningCredentialsReady));
    }
    @PostMapping("/waybills/{id}/sync") @PreAuthorize("hasAuthority('LOGISTICS_READ') and hasAuthority('LOGISTICS_SYNC')")
    public ApiResponse<AdminLogisticsService.Waybill> sync(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id){return ApiResponse.success(s.sync(p.merchantId(),id,p.staffId(),gateway,kuaidi100,merchantCode));}
    @GetMapping("/waybills") public ApiResponse<AdminLogisticsService.Page<AdminLogisticsService.Waybill>> waybills(@AuthenticationPrincipal StaffPrincipal p,@RequestParam(required=false) String orderNo,@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize){return ApiResponse.success(s.waybills(p.merchantId(),orderNo,page,pageSize));}
    @PostMapping("/waybills") @PreAuthorize("hasAuthority('LOGISTICS_READ') and hasAuthority('LOGISTICS_MANAGE')")
    public ApiResponse<AdminLogisticsService.Waybill> register(@AuthenticationPrincipal StaffPrincipal p,@RequestBody AdminLogisticsService.Register c){return ApiResponse.success(s.register(p.merchantId(),p.staffId(),c));}
    @PostMapping(value="/waybills/{id}/pdf",consumes=MediaType.MULTIPART_FORM_DATA_VALUE) @PreAuthorize("hasAuthority('LOGISTICS_READ') and hasAuthority('LOGISTICS_MANAGE') and hasAuthority('ORDER_ADDRESS_READ')")
    public ApiResponse<AdminLogisticsService.Waybill> upload(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id,@RequestParam("file") MultipartFile file)throws java.io.IOException{
        if(file.getSize()>2*1024*1024)throw BusinessException.badRequest("LOGISTICS_PDF_INVALID","面单不得超过2MiB");return ApiResponse.success(s.upload(p.merchantId(),id,p.staffId(),file.getBytes()));
    }
    @PostMapping("/waybills/{id}/void") @PreAuthorize("hasAuthority('LOGISTICS_READ') and hasAuthority('LOGISTICS_MANAGE')")
    public ApiResponse<AdminLogisticsService.Waybill> voidExternal(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id,@RequestBody Note c){return ApiResponse.success(s.voidExternal(p.merchantId(),id,p.staffId(),c.note()));}
    @GetMapping("/prints") public ApiResponse<AdminLogisticsService.Page<AdminLogisticsService.PrintJob>> jobs(@AuthenticationPrincipal StaffPrincipal p,@RequestParam(required=false) String mode,@RequestParam(required=false) String status,@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize){return ApiResponse.success(s.jobs(p.merchantId(),mode,status,page,pageSize));}
    @PostMapping("/prints") @PreAuthorize("hasAuthority('LOGISTICS_READ') and hasAuthority('LOGISTICS_PRINT')")
    public ApiResponse<AdminLogisticsService.PrintJob> enqueue(@AuthenticationPrincipal StaffPrincipal p,@RequestBody AdminLogisticsService.PrintCommand c){return ApiResponse.success(s.enqueue(p.merchantId(),p.staffId(),c));}
    @PostMapping("/prints/{id}/cancel") @PreAuthorize("hasAuthority('LOGISTICS_READ') and hasAuthority('LOGISTICS_PRINT')")
    public ApiResponse<AdminLogisticsService.PrintJob> cancelQueued(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id,@RequestBody Note c){return ApiResponse.success(s.cancelQueued(p.merchantId(),id,p.staffId(),c.note()));}
    @PostMapping("/prints/{id}/claim") @PreAuthorize("hasAuthority('LOGISTICS_READ') and hasAuthority('LOGISTICS_PRINT') and hasAuthority('ORDER_ADDRESS_READ')")
    public ApiResponse<AdminLogisticsService.PrintJob> claim(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id){return ApiResponse.success(s.claim(p.merchantId(),id,p.staffId(),"LOCAL"));}
    @GetMapping("/prints/{id}/pdf") @PreAuthorize("hasAuthority('LOGISTICS_READ') and hasAuthority('LOGISTICS_PRINT') and hasAuthority('ORDER_ADDRESS_READ')")
    public ResponseEntity<byte[]> pdf(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id){return attachment(s.pdf(p.merchantId(),id,p.staffId(),"LOCAL"),id);}
    @PostMapping("/prints/{id}/finish") @PreAuthorize("hasAuthority('LOGISTICS_READ') and hasAuthority('LOGISTICS_PRINT')")
    public ApiResponse<AdminLogisticsService.PrintJob> finish(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id,@RequestBody AdminLogisticsService.Finish c){return ApiResponse.success(s.finish(p.merchantId(),id,p.staffId(),"LOCAL",c));}
    @PostMapping("/cloud/{id}/claim") @PreAuthorize("hasAuthority('LOGISTICS_READ') and hasAuthority('LOGISTICS_CLOUD_AGENT') and hasAuthority('ORDER_ADDRESS_READ')")
    public ApiResponse<AdminLogisticsService.PrintJob> cloudClaim(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id){return ApiResponse.success(s.claim(p.merchantId(),id,p.staffId(),"CLOUD"));}
    @GetMapping("/cloud/{id}/pdf") @PreAuthorize("hasAuthority('LOGISTICS_READ') and hasAuthority('LOGISTICS_CLOUD_AGENT') and hasAuthority('ORDER_ADDRESS_READ')")
    public ResponseEntity<byte[]> cloudPdf(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id){return attachment(s.pdf(p.merchantId(),id,p.staffId(),"CLOUD"),id);}
    @PostMapping("/cloud/{id}/finish") @PreAuthorize("hasAuthority('LOGISTICS_READ') and hasAuthority('LOGISTICS_CLOUD_AGENT')")
    public ApiResponse<AdminLogisticsService.PrintJob> cloudFinish(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id,@RequestBody AdminLogisticsService.Finish c){return ApiResponse.success(s.finish(p.merchantId(),id,p.staffId(),"CLOUD",c));}
    private ResponseEntity<byte[]> attachment(byte[] data,long id){
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM).header(HttpHeaders.CONTENT_DISPOSITION,"attachment; filename=\"waybill-"+id+".pdf\"")
            .header("X-Content-Type-Options","nosniff").cacheControl(CacheControl.noStore()).body(data);
    }
    public record Kuaidi100Status(boolean queryEnabled,boolean subscriptionReady,boolean callbackVerificationReady,boolean labelSigningCredentialsReady){}
    public record Note(String note){}
}
