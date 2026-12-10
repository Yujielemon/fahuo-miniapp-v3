package com.jiejie.fahuo.app.web;
import com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsGateway;
import com.jiejie.fahuo.app.service.AdminLogisticsService;
import com.jiejie.fahuo.app.service.AdminShippingService;
import com.jiejie.fahuo.app.service.Kuaidi100LabelService;
import com.jiejie.fahuo.app.wechat.WechatLogisticsGateway;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
@RestController
@RequestMapping("/api/v1/admin/shipping")
@PreAuthorize("hasAuthority('SHIPPING_READ')")
public class AdminShippingController{
    private static final Logger log=LoggerFactory.getLogger(AdminShippingController.class);
    private final AdminShippingService s;
    private final AdminLogisticsService logistics;
    private final WechatLogisticsGateway wechatLogistics;
    private final Kuaidi100LogisticsGateway kuaidi100;
    private final Kuaidi100LabelService labels;
    private final String merchantCode;
    public AdminShippingController(AdminShippingService s){this(s,null,null,null,null,"fahuo");}
    @Autowired
    public AdminShippingController(AdminShippingService s,AdminLogisticsService logistics,WechatLogisticsGateway wechatLogistics,
        Kuaidi100LogisticsGateway kuaidi100,Kuaidi100LabelService labels,@Value("${fahuo.consumer.merchant-code:fahuo}") String merchantCode){
        this.s=s;this.logistics=logistics;this.wechatLogistics=wechatLogistics;this.kuaidi100=kuaidi100;this.labels=labels;this.merchantCode=merchantCode;
    }
    @PostMapping("/tasks/{no}/sync-track") @PreAuthorize("hasAuthority('SHIPPING_READ') and hasAuthority('LOGISTICS_SYNC')")
    public ApiResponse<AdminLogisticsService.Waybill> syncTrack(@AuthenticationPrincipal StaffPrincipal p,@PathVariable String no){
        return ApiResponse.success(logistics.syncByOrderNo(p.merchantId(),no,p.staffId(),wechatLogistics,kuaidi100,merchantCode));
    }
    @GetMapping public ApiResponse<AdminShippingService.Page> list(@AuthenticationPrincipal StaffPrincipal p,@RequestParam(required=false) String state,@RequestParam(required=false) String orderNo,@RequestParam(required=false) Long warehouseId,@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize){return ApiResponse.success(s.list(p.merchantId(),state,orderNo,warehouseId,page,pageSize));}
    @GetMapping("/carriers") public ApiResponse<Map<String,String>> carriers(){
        return ApiResponse.success(s.carriers());
    }
    @GetMapping("/tasks/{no}") public ApiResponse<AdminShippingService.Detail> detail(@AuthenticationPrincipal StaffPrincipal p,@PathVariable String no){return ApiResponse.success(s.detail(p.merchantId(),no));}
    @PostMapping("/tasks/{no}") @PreAuthorize("hasAuthority('SHIPPING_READ') and hasAuthority('SHIPPING_PREPARE')")
    public ApiResponse<AdminShippingService.Row> create(@AuthenticationPrincipal StaffPrincipal p,@PathVariable String no){return ApiResponse.success(s.create(p.merchantId(),no,p.staffId()));}
    @PostMapping("/tasks/{no}/pack") @PreAuthorize("hasAuthority('SHIPPING_READ') and hasAuthority('SHIPPING_PREPARE')")
    public ApiResponse<AdminShippingService.Row> pack(@AuthenticationPrincipal StaffPrincipal p,@PathVariable String no,@RequestBody List<AdminShippingService.CheckItem> items){
        AdminShippingService.Row row=s.pack(p.merchantId(),no,p.staffId(),items);
        // V49: auto-apply the electronic waybill after a successful pack.
        // Runs outside the pack transaction and never fails the pack request:
        // autoApplyLabel logs and swallows label failures; the label_order row
        // itself carries the FAILED/UNKNOWN state for a manual retry.
        if(labels!=null&&"PACKED".equals(row.taskStatus())){
            try{labels.autoApplyLabel(p.merchantId(),p.staffId(),no);}
            catch(RuntimeException ex){log.warn("Kuaidi100 auto label application failed after pack for order {}",no,ex);}
        }
        return ApiResponse.success(row);
    }
    @PostMapping("/tasks/{no}/cancel") @PreAuthorize("hasAuthority('SHIPPING_READ') and hasAuthority('SHIPPING_PREPARE')")
    public ApiResponse<AdminShippingService.Row> cancel(@AuthenticationPrincipal StaffPrincipal p,@PathVariable String no,@RequestBody Note body){return ApiResponse.success(s.cancel(p.merchantId(),no,p.staffId(),body.note()));}
    @PostMapping("/tasks/{no}/ship") @PreAuthorize("hasAuthority('SHIPPING_READ') and hasAuthority('SHIPPING_CONFIRM')")
    public ApiResponse<AdminShippingService.Row> ship(@AuthenticationPrincipal StaffPrincipal p,@PathVariable String no,@RequestBody AdminShippingService.ShipCommand body){return ApiResponse.success(s.ship(p.merchantId(),no,p.staffId(),body));}
    @PostMapping("/batch-ship") @PreAuthorize("hasAuthority('SHIPPING_READ') and hasAuthority('SHIPPING_CONFIRM')")
    public ApiResponse<List<AdminShippingService.BatchResult>> batch(@AuthenticationPrincipal StaffPrincipal p,@RequestBody List<AdminShippingService.BatchItem> body){return ApiResponse.success(s.batch(p.merchantId(),p.staffId(),body));}
    public record Note(String note){}
}
