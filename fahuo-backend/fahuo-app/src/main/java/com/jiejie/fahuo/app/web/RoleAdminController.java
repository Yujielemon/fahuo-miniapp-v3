package com.jiejie.fahuo.app.web;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import com.jiejie.fahuo.system.dto.*;
import com.jiejie.fahuo.system.service.OperationLogService;
import com.jiejie.fahuo.system.service.RoleManagementService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import java.util.List;
import java.util.Map;
@RestController @RequestMapping("/api/v1/system")
public class RoleAdminController {
 private final RoleManagementService service;private final OperationLogService logs;
 public RoleAdminController(RoleManagementService s,OperationLogService l){service=s;logs=l;}
 @GetMapping("/roles") @PreAuthorize("hasAuthority('SYS_ROLE_READ')")
 public ApiResponse<List<RoleView>> roles(@AuthenticationPrincipal StaffPrincipal p){return ApiResponse.success(service.listRoles(p.merchantId()));}
 @GetMapping("/permissions") @PreAuthorize("hasAuthority('SYS_PERMISSION_READ')")
 public ApiResponse<List<PermissionView>> permissions(){return ApiResponse.success(service.listPermissions());}
 @GetMapping("/roles/{id}/permissions") @PreAuthorize("hasAuthority('SYS_ROLE_READ')")
 public ApiResponse<List<PermissionView>> rolePermissions(@PathVariable long id,@AuthenticationPrincipal StaffPrincipal p){return ApiResponse.success(service.rolePermissions(p.merchantId(),id));}
 @PostMapping("/roles") @PreAuthorize("hasAuthority('SYS_ROLE_CREATE') and hasRole('SUPER_ADMIN')")
 public ApiResponse<Map<String,Long>> create(@Valid @RequestBody RoleCreateRequest q,@AuthenticationPrincipal StaffPrincipal p,HttpServletRequest r){
  long id=service.create(p.merchantId(),q.roleCode(),q.roleName());log(p,"CREATE",id,"创建角色："+q.roleCode(),r);return ApiResponse.success(Map.of("roleId",id));
 }
 @PutMapping("/roles/{id}") @PreAuthorize("hasAuthority('SYS_ROLE_UPDATE') and hasRole('SUPER_ADMIN')")
 public ApiResponse<Void> update(@PathVariable long id,@Valid @RequestBody RoleUpdateRequest q,@AuthenticationPrincipal StaffPrincipal p,HttpServletRequest r){
  service.update(p.merchantId(),id,q.roleName(),q.status());log(p,"UPDATE",id,"修改角色名称或状态",r);return ApiResponse.success();
 }
 @DeleteMapping("/roles/{id}") @PreAuthorize("hasAuthority('SYS_ROLE_DELETE') and hasRole('SUPER_ADMIN')")
 public ApiResponse<Void> delete(@PathVariable long id,@AuthenticationPrincipal StaffPrincipal p,HttpServletRequest r){
  service.delete(p.merchantId(),id);log(p,"DELETE",id,"删除自定义角色",r);return ApiResponse.success();
 }
 @PutMapping("/roles/{id}/permissions") @PreAuthorize("hasAuthority('SYS_ROLE_ASSIGN_PERMISSION') and hasRole('SUPER_ADMIN')")
 public ApiResponse<Void> assign(@PathVariable long id,@Valid @RequestBody RolePermissionsRequest q,@AuthenticationPrincipal StaffPrincipal p,HttpServletRequest r){
  service.assignPermissions(p.merchantId(),id,q.permissionIds());log(p,"ASSIGN_PERMISSIONS",id,"调整角色权限",r);return ApiResponse.success();
 }
 private void log(StaffPrincipal p,String action,Long id,String desc,HttpServletRequest r){
  String ip=r.getHeader("X-Real-IP");if(ip==null||ip.isBlank())ip=r.getRemoteAddr();
  logs.record(p.merchantId(),p.staffId(),"SYSTEM",action,"ROLE",id,desc,ip,r.getHeader("User-Agent"));
 }
}
