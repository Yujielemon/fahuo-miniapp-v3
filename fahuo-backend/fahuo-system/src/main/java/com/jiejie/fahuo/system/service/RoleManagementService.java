package com.jiejie.fahuo.system.service;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.system.dto.PermissionView;
import com.jiejie.fahuo.system.dto.RoleView;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
import java.util.Set;
@Service
public class RoleManagementService {
 private static final Set<String> BUILT_INS=Set.of("SUPER_ADMIN","MERCHANT_ADMIN","PRODUCT_MANAGER","ORDER_MANAGER","WAREHOUSE_MANAGER","FINANCE_MANAGER","CUSTOMER_SERVICE","STAFF");
 private final JdbcTemplate jdbc;
 public RoleManagementService(JdbcTemplate jdbc){this.jdbc=jdbc;}
 public List<RoleView> listRoles(long merchantId){
  return jdbc.query("SELECT id,role_code,role_name,status FROM sys_role WHERE merchant_id=? ORDER BY id",
   (rs,n)->new RoleView(rs.getLong(1),rs.getString(2),rs.getString(3),rs.getInt(4)),merchantId);
 }
 public List<PermissionView> listPermissions(){
  return jdbc.query("SELECT id,permission_code,permission_name,permission_type,resource_path,http_method FROM sys_permission WHERE status=1 ORDER BY permission_type,permission_code",
   (rs,n)->new PermissionView(rs.getLong(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),rs.getString(6)));
 }
 public List<PermissionView> rolePermissions(long merchantId,long roleId){
  roleCode(merchantId,roleId);
  return jdbc.query("SELECT p.id,p.permission_code,p.permission_name,p.permission_type,p.resource_path,p.http_method FROM sys_permission p JOIN sys_role_permission rp ON rp.permission_id=p.id JOIN sys_role r ON r.id=rp.role_id WHERE r.id=? AND r.merchant_id=? AND p.status=1 ORDER BY p.permission_type,p.permission_code",
   (rs,n)->new PermissionView(rs.getLong(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),rs.getString(6)),roleId,merchantId);
 }
 @Transactional public long create(long merchantId,String code,String name){
  lockMerchant(merchantId);
  if(BUILT_INS.contains(code))throw BusinessException.badRequest("ROLE_CODE_RESERVED","该角色编码为系统保留编码");
  Integer c=jdbc.queryForObject("SELECT COUNT(*) FROM sys_role WHERE merchant_id=? AND role_code=?",Integer.class,merchantId,code);
  if(c!=null&&c>0)throw BusinessException.conflict("ROLE_CODE_EXISTS","角色编码已经存在");
  jdbc.update("INSERT INTO sys_role(merchant_id,role_code,role_name,status,created_at,updated_at) VALUES(?,?,?,1,NOW(3),NOW(3))",merchantId,code,name);
  return jdbc.queryForObject("SELECT LAST_INSERT_ID()",Long.class);
 }
 @Transactional public void update(long merchantId,long id,String name,int status){
  lockMerchant(merchantId);
  String code=roleCode(merchantId,id);
  if(BUILT_INS.contains(code))throw BusinessException.badRequest("BUILT_IN_ROLE_IMMUTABLE","系统预置角色不能修改");
  jdbc.update("UPDATE sys_role SET role_name=?,status=?,updated_at=NOW(3) WHERE id=? AND merchant_id=?",name,status,id,merchantId);invalidateRole(merchantId,id);
 }
 @Transactional public void delete(long merchantId,long id){
  lockMerchant(merchantId);
  String code=roleCode(merchantId,id);
  if(BUILT_INS.contains(code))throw BusinessException.badRequest("BUILT_IN_ROLE_IMMUTABLE","系统预置角色不能删除");
  Integer used=jdbc.queryForObject("SELECT COUNT(*) FROM sys_staff_role sr JOIN sys_staff s ON s.id=sr.staff_id WHERE sr.role_id=? AND s.merchant_id=? AND s.deleted=0",Integer.class,id,merchantId);
  if(used!=null&&used>0)throw BusinessException.conflict("ROLE_IN_USE","该角色仍分配给员工，请先调整员工角色");
  jdbc.update("DELETE FROM sys_role_permission WHERE role_id=?",id);
  jdbc.update("DELETE FROM sys_role WHERE id=? AND merchant_id=?",id,merchantId);
 }
 @Transactional public void assignPermissions(long merchantId,long roleId,List<Long> requested){
  lockMerchant(merchantId);
  String code=roleCode(merchantId,roleId);
  if("SUPER_ADMIN".equals(code))throw BusinessException.badRequest("SUPER_ADMIN_PERMISSION_IMMUTABLE","超级管理员权限不可通过普通角色配置接口修改");
  List<Long> ids=requested==null?List.of():requested.stream().distinct().toList();
  if(!ids.isEmpty()){
   String marks=String.join(",",java.util.Collections.nCopies(ids.size(),"?"));
   Integer count=jdbc.queryForObject("SELECT COUNT(*) FROM sys_permission WHERE status=1 AND id IN ("+marks+")",Integer.class,ids.toArray());
   if(count==null||count!=ids.size())throw BusinessException.badRequest("PERMISSION_INVALID","包含不存在或已停用的权限");
  }
  jdbc.update("DELETE FROM sys_role_permission WHERE role_id=?",roleId);
  for(Long id:ids)jdbc.update("INSERT INTO sys_role_permission(role_id,permission_id,created_at) VALUES(?,?,NOW(3))",roleId,id);
  invalidateRole(merchantId,roleId);
 }
 private void lockMerchant(long m){if(jdbc.query("SELECT id FROM sys_merchant WHERE id=? AND status=1 FOR UPDATE",rs->rs.next()?rs.getLong(1):null,m)==null)throw BusinessException.notFound("MERCHANT_NOT_FOUND","商家不存在");}
 private void invalidateRole(long m,long role){jdbc.update("UPDATE sys_staff s JOIN sys_staff_role sr ON sr.staff_id=s.id SET s.auth_version=s.auth_version+1 WHERE s.merchant_id=? AND sr.role_id=?",m,role);jdbc.update("UPDATE sys_refresh_token t JOIN sys_staff_role sr ON sr.staff_id=t.staff_id SET t.revoked_at=NOW(3) WHERE t.merchant_id=? AND sr.role_id=? AND t.revoked_at IS NULL",m,role);}
 private String roleCode(long merchantId,long id){
  List<String> rows=jdbc.query("SELECT role_code FROM sys_role WHERE id=? AND merchant_id=?",(rs,n)->rs.getString(1),id,merchantId);
  if(rows.isEmpty())throw BusinessException.notFound("ROLE_NOT_FOUND","角色不存在");
  return rows.get(0);
 }
}
