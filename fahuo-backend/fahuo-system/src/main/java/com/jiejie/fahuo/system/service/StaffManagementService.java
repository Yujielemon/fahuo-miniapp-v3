package com.jiejie.fahuo.system.service;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.system.dto.StaffCreateRequest;
import com.jiejie.fahuo.system.dto.StaffView;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
@Service
public class StaffManagementService {
 private final JdbcTemplate jdbc; private final PasswordEncoder encoder;
 public StaffManagementService(JdbcTemplate jdbc,PasswordEncoder encoder){this.jdbc=jdbc;this.encoder=encoder;}
 public List<StaffView> listStaff(long merchantId){
  return jdbc.query("SELECT s.id,s.username,s.display_name,s.phone,s.status,s.last_login_at,GROUP_CONCAT(r.role_name ORDER BY r.role_code SEPARATOR ',') role_names FROM sys_staff s LEFT JOIN sys_staff_role sr ON sr.staff_id=s.id LEFT JOIN sys_role r ON r.id=sr.role_id AND r.merchant_id=s.merchant_id WHERE s.merchant_id=? AND s.deleted=0 GROUP BY s.id,s.username,s.display_name,s.phone,s.status,s.last_login_at ORDER BY s.id DESC",
   (rs,n)->new StaffView(rs.getLong("id"),rs.getString("username"),rs.getString("display_name"),rs.getString("phone"),rs.getInt("status"),rs.getTimestamp("last_login_at")==null?null:rs.getTimestamp("last_login_at").toLocalDateTime(),rs.getString("role_names")),merchantId);
 }
 @Transactional public long createStaff(long merchantId,StaffCreateRequest req){
  lockMerchant(merchantId);validatePassword(req.password());
  Integer c=jdbc.queryForObject("SELECT COUNT(*) FROM sys_staff WHERE merchant_id=? AND username=? AND deleted=0",Integer.class,merchantId,req.username());
  if(c!=null&&c>0)throw BusinessException.conflict("STAFF_USERNAME_EXISTS","员工账号已存在");
  jdbc.update("INSERT INTO sys_staff(merchant_id,username,password_hash,display_name,phone,status,failed_login_count,created_at,updated_at) VALUES(?,?,?,?,?,1,0,NOW(3),NOW(3))",merchantId,req.username(),encoder.encode(req.password()),req.displayName(),req.phone());
  Long id=jdbc.queryForObject("SELECT LAST_INSERT_ID()",Long.class);
  List<Long> roles=req.roleIds()==null||req.roleIds().isEmpty()?jdbc.queryForList("SELECT id FROM sys_role WHERE merchant_id=? AND role_code='STAFF' AND status=1",Long.class,merchantId):req.roleIds().stream().distinct().toList();
  if(roles.isEmpty())throw BusinessException.conflict("DEFAULT_STAFF_ROLE_MISSING","普通员工角色不存在");
  for(Long role:roles){
   Integer valid=jdbc.queryForObject("SELECT COUNT(*) FROM sys_role WHERE id=? AND merchant_id=? AND status=1",Integer.class,role,merchantId);
   if(valid==null||valid!=1)throw BusinessException.badRequest("STAFF_ROLE_INVALID","员工角色不存在或不可用");
   jdbc.update("INSERT INTO sys_staff_role(staff_id,role_id,created_at) VALUES(?,?,NOW(3))",id,role);
  }
  return id;
 }
 @Transactional public void updateStaff(long merchantId,long id,String name,String phone){
  if(jdbc.update("UPDATE sys_staff SET display_name=?,phone=?,updated_at=NOW(3) WHERE id=? AND merchant_id=? AND deleted=0",name,phone,id,merchantId)!=1)throw BusinessException.notFound("STAFF_NOT_FOUND","员工账号不存在");
 }
 @Transactional public void resetPassword(long merchantId,long id,long currentId,String password){
  lockMerchant(merchantId);validatePassword(password);
  if(id==currentId)throw BusinessException.badRequest("STAFF_SELF_PASSWORD_RESET","不能通过员工管理接口重置自己的密码");
  if(jdbc.update("UPDATE sys_staff SET password_hash=?,failed_login_count=0,locked_until=NULL,password_changed_at=NOW(3),updated_at=NOW(3) WHERE id=? AND merchant_id=? AND deleted=0",encoder.encode(password),id,merchantId)!=1)throw BusinessException.notFound("STAFF_NOT_FOUND","员工账号不存在");
  revoke(id,merchantId);
 }
 @Transactional public void assignRoles(long merchantId,long id,long currentId,List<Long> requested,boolean superAdmin){
  lockMerchant(merchantId);
  if(id==currentId)throw BusinessException.badRequest("STAFF_SELF_ROLE_CHANGE","不能通过员工管理接口修改自己的角色");
  List<Long> ids=requested.stream().distinct().toList();
  if(ids.isEmpty())throw BusinessException.badRequest("STAFF_ROLE_REQUIRED","员工至少需要一个角色");
  Integer exists=jdbc.queryForObject("SELECT COUNT(*) FROM sys_staff WHERE id=? AND merchant_id=? AND deleted=0",Integer.class,id,merchantId);
  if(exists==null||exists!=1)throw BusinessException.notFound("STAFF_NOT_FOUND","员工账号不存在");
  boolean assignSuper=false;
  for(Long role:ids){
   List<String> codes=jdbc.query("SELECT role_code FROM sys_role WHERE id=? AND merchant_id=? AND status=1",(rs,n)->rs.getString(1),role,merchantId);
   if(codes.isEmpty())throw BusinessException.badRequest("STAFF_ROLE_INVALID","选择的角色不存在或不可用");
   if("SUPER_ADMIN".equals(codes.get(0))){if(!superAdmin)throw BusinessException.forbidden("SUPER_ADMIN_ASSIGN_FORBIDDEN","只有超级管理员可以分配超级管理员角色");assignSuper=true;}
  }
  Integer wasSuper=jdbc.queryForObject("SELECT COUNT(*) FROM sys_staff_role sr JOIN sys_role r ON r.id=sr.role_id WHERE sr.staff_id=? AND r.merchant_id=? AND r.role_code='SUPER_ADMIN'",Integer.class,id,merchantId);
  if(wasSuper!=null&&wasSuper>0&&!assignSuper){
   Integer others=jdbc.queryForObject("SELECT COUNT(DISTINCT s.id) FROM sys_staff s JOIN sys_staff_role sr ON sr.staff_id=s.id JOIN sys_role r ON r.id=sr.role_id AND r.merchant_id=s.merchant_id WHERE s.merchant_id=? AND s.id<>? AND s.status=1 AND s.deleted=0 AND r.role_code='SUPER_ADMIN'",Integer.class,merchantId,id);
   if(others==null||others==0)throw BusinessException.conflict("LAST_SUPER_ADMIN","不能移除商家最后一个有效超级管理员");
  }
  jdbc.update("DELETE FROM sys_staff_role WHERE staff_id=?",id);
  for(Long role:ids)jdbc.update("INSERT INTO sys_staff_role(staff_id,role_id,created_at) VALUES(?,?,NOW(3))",id,role);
  revoke(id,merchantId);
 }
 @Transactional public void changeStatus(long merchantId,long id,long currentId,int status){
  lockMerchant(merchantId);
  if(status!=0&&status!=1)throw BusinessException.badRequest("STAFF_STATUS_INVALID","员工状态值不正确");
  if(id==currentId&&status==0)throw BusinessException.badRequest("STAFF_SELF_DISABLE","不能禁用当前登录账号");
  if(status==0 && isSuper(merchantId,id) && !hasOtherSuper(merchantId,id))throw BusinessException.conflict("LAST_SUPER_ADMIN","不能停用最后一个有效超级管理员");
  if(jdbc.update("UPDATE sys_staff SET status=?,updated_at=NOW(3) WHERE id=? AND merchant_id=? AND deleted=0",status,id,merchantId)!=1)throw BusinessException.notFound("STAFF_NOT_FOUND","员工账号不存在");
  revoke(id,merchantId);
 }
 private void lockMerchant(long m){if(jdbc.query("SELECT id FROM sys_merchant WHERE id=? AND status=1 FOR UPDATE",r->r.next()?r.getLong(1):null,m)==null)throw BusinessException.notFound("MERCHANT_NOT_FOUND","商家不存在");}
 private boolean isSuper(long m,long id){return jdbc.queryForObject("SELECT COUNT(*) FROM sys_staff_role sr JOIN sys_role r ON r.id=sr.role_id WHERE sr.staff_id=? AND r.merchant_id=? AND r.role_code='SUPER_ADMIN'",Long.class,id,m)>0;}
 private boolean hasOtherSuper(long m,long id){return jdbc.queryForObject("SELECT COUNT(DISTINCT s.id) FROM sys_staff s JOIN sys_staff_role sr ON sr.staff_id=s.id JOIN sys_role r ON r.id=sr.role_id AND r.merchant_id=s.merchant_id WHERE s.merchant_id=? AND s.id<>? AND s.status=1 AND s.deleted=0 AND r.status=1 AND r.role_code='SUPER_ADMIN'",Long.class,m,id)>0;}
 private void validatePassword(String p){if(p==null||p.length()<12||p.getBytes(java.nio.charset.StandardCharsets.UTF_8).length>72)throw BusinessException.badRequest("STAFF_PASSWORD_INVALID","密码至少12字符且UTF-8不超过72字节");}
 private void revoke(long id,long merchantId){jdbc.update("UPDATE sys_staff SET auth_version=auth_version+1 WHERE id=? AND merchant_id=?",id,merchantId);jdbc.update("UPDATE sys_refresh_token SET revoked_at=NOW(3) WHERE staff_id=? AND merchant_id=? AND revoked_at IS NULL",id,merchantId);}
}
