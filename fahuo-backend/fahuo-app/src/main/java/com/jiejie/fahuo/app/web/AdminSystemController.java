package com.jiejie.fahuo.app.web;
import com.jiejie.fahuo.app.service.AdminSystemService;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import java.util.List;
import org.springframework.http.MediaType;
import org.springframework.web.multipart.MultipartFile;
@RestController @RequestMapping("/api/v1/system")
public class AdminSystemController{
 private final AdminSystemService s;
 public AdminSystemController(AdminSystemService s){this.s=s;}
 @GetMapping("/settings") @PreAuthorize("hasAuthority('SYS_CONFIG_READ')")
 public ApiResponse<AdminSystemService.Settings> settings(@AuthenticationPrincipal StaffPrincipal p){return ApiResponse.success(s.settings(p.merchantId()));}
 @PutMapping("/settings/shipping") @PreAuthorize("hasAuthority('SYS_CONFIG_UPDATE') and hasRole('SUPER_ADMIN')")
 public ApiResponse<AdminSystemService.Shipping> shipping(@AuthenticationPrincipal StaffPrincipal p,@RequestBody AdminSystemService.ShippingCommand c){return ApiResponse.success(s.setShipping(p.merchantId(),p.staffId(),c));}
 @GetMapping("/settings/branding")
 public ApiResponse<AdminSystemService.Branding> branding(@AuthenticationPrincipal StaffPrincipal p){return ApiResponse.success(s.branding(p.merchantId()));}
 @GetMapping("/branding/public")
 public ApiResponse<AdminSystemService.Branding> publicBranding(@RequestParam(required=false) String merchantCode){return ApiResponse.success(s.brandingByCode(merchantCode));}
 @PutMapping(value="/settings/branding",consumes=MediaType.MULTIPART_FORM_DATA_VALUE) @PreAuthorize("hasAuthority('SYS_CONFIG_UPDATE') and hasRole('SUPER_ADMIN')")
 public ApiResponse<AdminSystemService.Branding> setBranding(@AuthenticationPrincipal StaffPrincipal p,@RequestParam String systemName,@RequestParam(required=false) MultipartFile logo,@RequestParam(defaultValue="false") boolean removeLogo){return ApiResponse.success(s.setBranding(p.merchantId(),p.staffId(),systemName,logo,removeLogo));}
 @GetMapping("/settings/health") @PreAuthorize("hasAuthority('SYS_CONFIG_READ')")
 public ApiResponse<AdminSystemService.Health> health(){return ApiResponse.success(s.health());}
 @GetMapping("/staff/{id}/roles") @PreAuthorize("hasAuthority('SYS_STAFF_READ')")
 public ApiResponse<List<Long>> roles(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id){return ApiResponse.success(s.staffRoles(p.merchantId(),id));}
 @GetMapping("/security/login-logs") @PreAuthorize("hasAuthority('SYS_LOGIN_LOG_READ')")
 public ApiResponse<AdminSystemService.Page<AdminSystemService.Login>> loginLogs(@AuthenticationPrincipal StaffPrincipal p,@RequestParam(required=false) Long staffId,@RequestParam(required=false) Boolean success,@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize){return ApiResponse.success(s.loginLogs(p.merchantId(),staffId,success,page,pageSize));}
 @GetMapping("/security/sessions") @PreAuthorize("hasAuthority('SYS_SESSION_READ')")
 public ApiResponse<AdminSystemService.Page<AdminSystemService.Session>> sessions(@AuthenticationPrincipal StaffPrincipal p,@RequestParam(required=false) Long staffId,@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize){return ApiResponse.success(s.sessions(p.merchantId(),staffId,page,pageSize));}
 @PostMapping("/security/sessions/revoke") @PreAuthorize("hasAuthority('SYS_SESSION_REVOKE') and hasRole('SUPER_ADMIN')")
 public ApiResponse<Void> revoke(@AuthenticationPrincipal StaffPrincipal p,@RequestBody Revoke c){s.revoke(p,c.staffId());return ApiResponse.success();}
 @PostMapping("/security/password") @PreAuthorize("hasAuthority('ROLE_STAFF')") public ApiResponse<Void> password(@AuthenticationPrincipal StaffPrincipal p,@RequestBody AdminSystemService.PasswordCommand c){s.changePassword(p,c);return ApiResponse.success();}
 @GetMapping("/audit") @PreAuthorize("hasAuthority('SYS_OPERATION_LOG_READ')")
 public ApiResponse<AdminSystemService.Page<AdminSystemService.Audit>> audit(@AuthenticationPrincipal StaffPrincipal p,@RequestParam(required=false) String module,@RequestParam(required=false) Long actor,@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize){return ApiResponse.success(s.audit(p.merchantId(),module,actor,page,pageSize));}
 @GetMapping("/notifications") @PreAuthorize("hasAuthority('SYS_NOTIFICATION_READ')")
 public ApiResponse<List<AdminSystemService.Notice>> notices(@AuthenticationPrincipal StaffPrincipal p){return ApiResponse.success(s.notices(p));}
 @PostMapping("/notifications/read") @PreAuthorize("hasAuthority('SYS_NOTIFICATION_READ')")
 public ApiResponse<Void> read(@AuthenticationPrincipal StaffPrincipal p,@RequestBody Read c){s.read(p,c.key());return ApiResponse.success();}
 // Workbench todo counts; per-module read permissions filter inside the service.
 @GetMapping("/dashboard/todos") @PreAuthorize("hasAuthority('ROLE_STAFF')")
 public ApiResponse<AdminSystemService.Todos> todos(@AuthenticationPrincipal StaffPrincipal p){return ApiResponse.success(s.todos(p));}
 public record Revoke(long staffId){}
 public record Read(String key){}
}
