package com.jiejie.fahuo.app.web;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import com.jiejie.fahuo.system.dto.*;
import com.jiejie.fahuo.system.service.OperationLogService;
import com.jiejie.fahuo.system.service.StaffManagementService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import java.util.List;
import java.util.Map;
@RestController @RequestMapping("/api/v1/system")
public class StaffAdminController {
 private final StaffManagementService service; private final OperationLogService logs;
 public StaffAdminController(StaffManagementService s,OperationLogService l){service=s;logs=l;}
 @GetMapping("/staff") @PreAuthorize("hasAuthority('SYS_STAFF_READ')")
 public ApiResponse<List<StaffView>> list(@AuthenticationPrincipal StaffPrincipal p){return ApiResponse.success(service.listStaff(p.merchantId()));}
 @PostMapping("/staff") @PreAuthorize("hasAuthority('SYS_STAFF_CREATE') and hasRole('SUPER_ADMIN')")
 public ApiResponse<Map<String,Long>> create(@Valid @RequestBody StaffCreateRequest q,@AuthenticationPrincipal StaffPrincipal p,HttpServletRequest r){
  long id=service.createStaff(p.merchantId(),q);log(p,"CREATE","STAFF",id,"创建员工："+q.username(),r);return ApiResponse.success(Map.of("staffId",id));
 }
 @PutMapping("/staff/{id}") @PreAuthorize("hasAuthority('SYS_STAFF_UPDATE') and hasRole('SUPER_ADMIN')")
 public ApiResponse<Void> update(@PathVariable long id,@Valid @RequestBody StaffUpdateRequest q,@AuthenticationPrincipal StaffPrincipal p,HttpServletRequest r){
  service.updateStaff(p.merchantId(),id,q.displayName(),q.phone());log(p,"UPDATE","STAFF",id,"修改员工资料",r);return ApiResponse.success();
 }
 @PatchMapping("/staff/{id}/status") @PreAuthorize("hasAuthority('SYS_STAFF_UPDATE') and hasRole('SUPER_ADMIN')")
 public ApiResponse<Void> status(@PathVariable long id,@Valid @RequestBody StaffStatusRequest q,@AuthenticationPrincipal StaffPrincipal p,HttpServletRequest r){
  service.changeStatus(p.merchantId(),id,p.staffId(),q.status());log(p,q.status()==1?"ENABLE":"DISABLE","STAFF",id,"修改员工状态",r);return ApiResponse.success();
 }
 @PostMapping("/staff/{id}/reset-password") @PreAuthorize("hasAuthority('SYS_STAFF_RESET_PASSWORD') and hasRole('SUPER_ADMIN')")
 public ApiResponse<Void> reset(@PathVariable long id,@Valid @RequestBody StaffPasswordResetRequest q,@AuthenticationPrincipal StaffPrincipal p,HttpServletRequest r){
  service.resetPassword(p.merchantId(),id,p.staffId(),q.newPassword());log(p,"RESET_PASSWORD","STAFF",id,"重置员工密码并撤销刷新令牌",r);return ApiResponse.success();
 }
 @PutMapping("/staff/{id}/roles") @PreAuthorize("hasAuthority('SYS_STAFF_ASSIGN_ROLE') and hasRole('SUPER_ADMIN')")
 public ApiResponse<Void> roles(@PathVariable long id,@Valid @RequestBody StaffRolesRequest q,@AuthenticationPrincipal StaffPrincipal p,HttpServletRequest r){
  service.assignRoles(p.merchantId(),id,p.staffId(),q.roleIds(),p.roles().contains("SUPER_ADMIN"));log(p,"ASSIGN_ROLES","STAFF",id,"调整员工角色",r);return ApiResponse.success();
 }
 private void log(StaffPrincipal p,String action,String type,Long id,String desc,HttpServletRequest r){
  String ip=r.getHeader("X-Real-IP");if(ip==null||ip.isBlank())ip=r.getRemoteAddr();
  logs.record(p.merchantId(),p.staffId(),"SYSTEM",action,type,id,desc,ip,r.getHeader("User-Agent"));
 }
}
