package com.jiejie.fahuo.app.web;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import com.jiejie.fahuo.system.dto.MerchantUpdateRequest;
import com.jiejie.fahuo.system.dto.MerchantView;
import com.jiejie.fahuo.system.service.MerchantManagementService;
import com.jiejie.fahuo.system.service.OperationLogService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
@RestController @RequestMapping("/api/v1/system/merchant")
public class MerchantAdminController {
 private final MerchantManagementService merchants;private final OperationLogService logs;
 public MerchantAdminController(MerchantManagementService m,OperationLogService l){merchants=m;logs=l;}
 @GetMapping @PreAuthorize("hasAuthority('SYS_MERCHANT_READ')")
 public ApiResponse<MerchantView> get(@AuthenticationPrincipal StaffPrincipal p){return ApiResponse.success(merchants.get(p.merchantId()));}
 @PutMapping @PreAuthorize("hasAuthority('SYS_MERCHANT_UPDATE')")
 public ApiResponse<Void> update(@Valid @RequestBody MerchantUpdateRequest q,@AuthenticationPrincipal StaffPrincipal p,HttpServletRequest r){
  merchants.updateName(p.merchantId(),q.merchantName());String ip=r.getHeader("X-Real-IP");if(ip==null||ip.isBlank())ip=r.getRemoteAddr();
  logs.record(p.merchantId(),p.staffId(),"SYSTEM","UPDATE","MERCHANT",p.merchantId(),"修改商家主体名称",ip,r.getHeader("User-Agent"));return ApiResponse.success();
 }
}
