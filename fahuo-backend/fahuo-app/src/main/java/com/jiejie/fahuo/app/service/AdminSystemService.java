package com.jiejie.fahuo.app.service;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.system.service.OperationLogService;
import com.jiejie.fahuo.app.storage.ImageStorageService;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;

@Service
public class AdminSystemService {
 private final JdbcTemplate jdbc;private final TransactionTemplate tx;private final OperationLogService logs;private final PasswordEncoder encoder;private final Environment env;private final StringRedisTemplate redis;private final ImageStorageService images;
 public AdminSystemService(JdbcTemplate jdbc,PlatformTransactionManager manager,OperationLogService logs,PasswordEncoder encoder,Environment env,StringRedisTemplate redis,ImageStorageService images){this.jdbc=jdbc;this.tx=new TransactionTemplate(manager);this.logs=logs;this.encoder=encoder;this.env=env;this.redis=redis;this.images=images;}
 public Shipping shipping(long m){Shipping v=jdbc.query("SELECT flat_shipping_fee,status,updated_at FROM merchant_shipping_config WHERE merchant_id=?",r->r.next()?new Shipping(r.getBigDecimal(1),r.getInt(2)==1,r.getObject(3,LocalDateTime.class)):null,m);return v==null?new Shipping(null,false,null):v;}
 public Shipping setShipping(long m,long actor,ShippingCommand c){
  if(c==null||c.enabled()==null||(c.enabled()&&c.fee()==null)||c.fee()!=null&&(c.fee().signum()<0||c.fee().scale()>2||c.fee().compareTo(new BigDecimal("9999999999.99"))>0))bad("SHIPPING_CONFIG_INVALID","运费必须为非负金额，最多两位小数");
  return tx.execute(s->{jdbc.update("INSERT INTO merchant_shipping_config(merchant_id,flat_shipping_fee,status) VALUES(?,?,?) ON DUPLICATE KEY UPDATE flat_shipping_fee=VALUES(flat_shipping_fee),status=VALUES(status)",m,c.fee(),c.enabled()?1:0);
    logs.record(m,actor,"SYSTEM","SHIPPING_CONFIG","MERCHANT",m,"更新统一运费配置",null,null);return shipping(m);});
 }
 public Branding branding(long m){Branding v=jdbc.query("SELECT system_name,logo_url,updated_at FROM merchant_branding_config WHERE merchant_id=?",r->r.next()?new Branding(r.getString(1),r.getString(2),r.getObject(3,LocalDateTime.class)):null,m);return v==null?new Branding("发货管理系统",null,null):v;}
 public Branding brandingByCode(String code){if(code==null||code.isBlank())return new Branding("发货管理系统",null,null);List<Long> ids=jdbc.queryForList("SELECT id FROM sys_merchant WHERE merchant_code=? AND status=1",Long.class,code.trim());return ids.isEmpty()?new Branding("发货管理系统",null,null):branding(ids.get(0));}
 public Branding setBranding(long m,long actor,String name,MultipartFile logo,boolean removeLogo){
  String clean=name==null?"":name.trim();
  if(clean.isEmpty()||clean.length()>64)bad("BRANDING_NAME_INVALID","系统名称须为1至64字符");
  String logoUrl=removeLogo?null:branding(m).logoUrl();
  if(logo!=null&&!logo.isEmpty())logoUrl=images.store(m,"logo",logo).url();
  String finalLogo=logoUrl;
  return tx.execute(s->{jdbc.update("INSERT INTO merchant_branding_config(merchant_id,system_name,logo_url,updated_by) VALUES(?,?,?,?) ON DUPLICATE KEY UPDATE system_name=VALUES(system_name),logo_url=VALUES(logo_url),updated_by=VALUES(updated_by)",m,clean,finalLogo,actor);
    logs.record(m,actor,"SYSTEM","BRANDING_CONFIG","MERCHANT",m,"更新系统名称与图标",null,null);return branding(m);});
 }
 public Settings settings(long m){return new Settings(shipping(m),enabled("fahuo.payment.wechat.enabled"),enabled("fahuo.payment.wechat.new-payments-enabled"),enabled("fahuo.payment.wechat.refund-enabled"),enabled("fahuo.payment.wechat.bill-enabled"),enabled("fahuo.logistics.wechat-enabled"),present("fahuo.consumer.wechat.app-id")&&present("fahuo.consumer.wechat.app-secret"));}
 private boolean enabled(String k){return env.getProperty(k,Boolean.class,false);}
 private boolean present(String k){String v=env.getProperty(k);return v!=null&&!v.isBlank();}
 public Health health(){boolean db=false,cache=false;try{db=Objects.equals(jdbc.queryForObject("SELECT 1",Integer.class),1);}catch(RuntimeException ignored){}try{cache=Boolean.TRUE.equals(redis.execute((org.springframework.data.redis.core.RedisCallback<Boolean>)c->"PONG".equalsIgnoreCase(c.ping())));}catch(RuntimeException ignored){}return new Health(true,db,cache);}
 public List<Long> staffRoles(long m,long staff){requireStaff(m,staff,false);return jdbc.queryForList("SELECT r.id FROM sys_staff_role sr JOIN sys_role r ON r.id=sr.role_id WHERE sr.staff_id=? AND r.merchant_id=? ORDER BY r.id",Long.class,staff,m);}
 public Page<Login> loginLogs(long m,Long staff,Boolean success,int page,int size){
  paging(page,size);List<Object>a=new ArrayList<>(List.of(m));String q=" WHERE merchant_id=?";if(staff!=null){q+=" AND staff_id=?";a.add(staff);}if(success!=null){q+=" AND success=?";a.add(success?1:0);}
  long total=count("SELECT COUNT(*) FROM sys_login_log"+q,a);a.add(size);a.add((long)(page-1)*size);
  return new Page<>(jdbc.query("SELECT id,staff_id,login_identifier,success,failure_reason,created_at FROM sys_login_log"+q+" ORDER BY id DESC LIMIT ? OFFSET ?",(r,n)->new Login(r.getLong(1),r.getObject(2,Long.class),r.getString(3),r.getBoolean(4),r.getString(5),r.getObject(6,LocalDateTime.class)),a.toArray()),total);
 }
 public Page<Session> sessions(long m,Long staff,int page,int size){
  paging(page,size);List<Object>a=new ArrayList<>(List.of(m));String q=" FROM sys_refresh_token t JOIN sys_staff s ON s.id=t.staff_id AND s.merchant_id=t.merchant_id WHERE t.merchant_id=? AND t.revoked_at IS NULL AND t.expires_at>NOW(3) AND t.auth_version=s.auth_version AND s.status=1 AND s.deleted=0";if(staff!=null){q+=" AND t.staff_id=?";a.add(staff);}
  long total=count("SELECT COUNT(*)"+q,a);a.add(size);a.add((long)(page-1)*size);
  return new Page<>(jdbc.query("SELECT t.id,t.staff_id,s.username,t.created_at,t.expires_at"+q+" ORDER BY t.id DESC LIMIT ? OFFSET ?",(r,n)->new Session(r.getLong(1),r.getLong(2),r.getString(3),r.getObject(4,LocalDateTime.class),r.getObject(5,LocalDateTime.class)),a.toArray()),total);
 }
 public void revoke(StaffPrincipal actor,long staff){tx.executeWithoutResult(s->{requireStaff(actor.merchantId(),staff,true);invalidate(actor.merchantId(),staff);logs.record(actor.merchantId(),actor.staffId(),"SYSTEM","REVOKE_SESSIONS","STAFF",staff,"撤销全部会话",null,null);});}
 public void changePassword(StaffPrincipal p,PasswordCommand c){
  if(c==null||c.oldPassword()==null||c.newPassword()==null||c.newPassword().length()<12||c.newPassword().length()>64||c.newPassword().getBytes(java.nio.charset.StandardCharsets.UTF_8).length>72||c.oldPassword().getBytes(java.nio.charset.StandardCharsets.UTF_8).length>72||c.oldPassword().equals(c.newPassword()))bad("PASSWORD_INVALID","新密码须不同且12至64字符、UTF-8不超过72字节");
  tx.executeWithoutResult(s->{requireStaff(p.merchantId(),p.staffId(),true);String hash=jdbc.query("SELECT password_hash FROM sys_staff WHERE merchant_id=? AND id=? AND auth_version=? AND status=1 FOR UPDATE",r->r.next()?r.getString(1):null,p.merchantId(),p.staffId(),p.authVersion());
   if(hash==null||!encoder.matches(c.oldPassword(),hash))bad("PASSWORD_INCORRECT","当前密码错误或会话失效");
   jdbc.update("UPDATE sys_staff SET password_hash=?,password_changed_at=NOW(3),failed_login_count=0,locked_until=NULL WHERE merchant_id=? AND id=?",encoder.encode(c.newPassword()),p.merchantId(),p.staffId());invalidate(p.merchantId(),p.staffId());
   logs.record(p.merchantId(),p.staffId(),"SYSTEM","CHANGE_PASSWORD","STAFF",p.staffId(),"本人修改密码并撤销全部会话",null,null);
  });
 }
 private void invalidate(long m,long staff){jdbc.update("UPDATE sys_staff SET auth_version=auth_version+1 WHERE merchant_id=? AND id=?",m,staff);jdbc.update("UPDATE sys_refresh_token SET revoked_at=NOW(3) WHERE merchant_id=? AND staff_id=? AND revoked_at IS NULL",m,staff);}
 private void requireStaff(long m,long staff,boolean lock){if(jdbc.query("SELECT id FROM sys_staff WHERE merchant_id=? AND id=? AND deleted=0"+(lock?" FOR UPDATE":""),r->r.next()?r.getLong(1):null,m,staff)==null)throw BusinessException.notFound("STAFF_NOT_FOUND","员工不存在");}
 public Page<Audit> audit(long m,String module,Long actor,int page,int size){
  paging(page,size);List<Object>a=new ArrayList<>(List.of(m));String q=" WHERE l.merchant_id=?";if(module!=null&&!module.isBlank()){if(module.length()>32)bad("AUDIT_MODULE","模块无效");q+=" AND l.module=?";a.add(module);}if(actor!=null){q+=" AND l.operator_id=?";a.add(actor);}
  long total=count("SELECT COUNT(*) FROM sys_operation_log l"+q,a);a.add(size);a.add((long)(page-1)*size);
  return new Page<>(jdbc.query("SELECT l.id,l.operator_id,l.module,l.action,l.target_type,l.target_id,l.description,l.created_at FROM sys_operation_log l"+q+" ORDER BY l.id DESC LIMIT ? OFFSET ?",(r,n)->new Audit(r.getLong(1),r.getLong(2),r.getString(3),r.getString(4),r.getString(5),r.getObject(6,Long.class),r.getString(7),r.getObject(8,LocalDateTime.class)),a.toArray()),total);
 }
 // Live business inbox: only unresolved records allowed by the staff's existing business permissions.
 public List<Notice> notices(StaffPrincipal p){
  List<Notice> out=new ArrayList<>();long m=p.merchantId(),u=p.staffId();
  if(p.permissions().contains("ORDER_READ"))append(out,m,u,"ORDER","待发货订单","/orders","SELECT id FROM sales_order WHERE merchant_id=? AND order_status='PAID' AND fulfillment_status IN ('UNFULFILLED','PACKED') ORDER BY id DESC LIMIT 50");
  if(p.permissions().contains("WAREHOUSE_READ"))append(out,m,u,"STOCK","低库存预警","/warehouse","SELECT i.id FROM inventory i JOIN warehouse w ON w.id=i.warehouse_id AND w.merchant_id=i.merchant_id WHERE i.merchant_id=? AND w.status=1 AND i.warning_qty IS NOT NULL AND i.on_hand_qty-i.reserved_qty<=i.warning_qty ORDER BY i.id DESC LIMIT 50");
  if(p.permissions().contains("AFTERSALE_CASE_READ"))append(out,m,u,"AFTERSALE","待审核售后","/aftersale-cases","SELECT id FROM aftersale_case WHERE merchant_id=? AND status='PENDING' ORDER BY id DESC LIMIT 50");
  // V6-02/22: system return events routed to manual review must be visible
  // in the same inbox, not only in logs.
  if(p.permissions().contains("AFTERSALE_CASE_READ"))append(out,m,u,"AFTERSALE_MANUAL","退回待人工核实","/aftersale-cases","SELECT id FROM aftersale_manual_review WHERE merchant_id=? AND status='PENDING' ORDER BY id DESC LIMIT 50");
  if(p.permissions().contains("PAYMENT_EXCEPTION_READ"))append(out,m,u,"PAYMENT","付款异常订单","/payment-exceptions","SELECT id FROM sales_order WHERE merchant_id=? AND order_status='PAYMENT_REVIEW' ORDER BY id DESC LIMIT 50");
  if(p.permissions().contains("PURCHASE_READ"))append(out,m,u,"PURCHASE","待审核采购单","/purchase","SELECT id FROM purchase_order WHERE merchant_id=? AND status='PENDING' ORDER BY id DESC LIMIT 50");
  if(p.permissions().contains("SHARE_ORDER_REVIEW"))append(out,m,u,"SHARE_ORDER","待审核分享单","/share-orders","SELECT id FROM share_order WHERE merchant_id=? AND status='PENDING_REVIEW' AND paid_amount IS NOT NULL ORDER BY id DESC LIMIT 50");
  return out;
 }
 private void append(List<Notice> out,long m,long u,String kind,String title,String route,String query){
  out.addAll(jdbc.query("SELECT x.id,CASE WHEN r.event_key IS NULL THEN 0 ELSE 1 END FROM ("+query+") x LEFT JOIN sys_notification_read r ON r.merchant_id=? AND r.staff_id=? AND r.event_key=CONCAT(?,':',x.id)",
   (r,n)->new Notice(kind+":"+r.getLong(1),title,r.getLong(1),route,r.getBoolean(2)),m,m,u,kind));
 }
 public void read(StaffPrincipal p,String key){if(key==null||notices(p).stream().noneMatch(n->n.key().equals(key)))throw BusinessException.notFound("NOTICE_NOT_FOUND","消息不存在或已处理");jdbc.update("INSERT IGNORE INTO sys_notification_read(merchant_id,staff_id,event_key) VALUES(?,?,?)",p.merchantId(),p.staffId(),key);}
 // Dashboard todo overview: read-only counts, filtered by each module's read
 // permission; a null count means the staff may not see that module.
 public Todos todos(StaffPrincipal p){
  long m=p.merchantId();List<String> perms=p.permissions();
  Long waiting=perms.contains("SHIPPING_READ")?count("SELECT COUNT(*) FROM sales_order WHERE merchant_id=? AND order_status='PAID' AND payment_status='PAID' AND fulfillment_status IN ('UNFULFILLED','PACKED')",List.of(m)):null;
  Long aftersale=perms.contains("AFTERSALE_CASE_READ")?count("SELECT COUNT(*) FROM aftersale_case WHERE merchant_id=? AND status='PENDING'",List.of(m)):null;
  Long refundManual=(perms.contains("REFUND_READ")||perms.contains("AFTERSALE_CASE_READ"))?count("SELECT (SELECT COUNT(*) FROM payment_refund WHERE merchant_id=? AND (manual_required=1 OR (superseded=0 AND status IN ('ABNORMAL','CLOSED'))))+(SELECT COUNT(*) FROM share_payment_refund WHERE merchant_id=? AND (manual_required=1 OR (superseded=0 AND status IN ('ABNORMAL','CLOSED'))))",List.of(m,m)):null;
  Long paymentReview=perms.contains("PAYMENT_EXCEPTION_READ")?count("SELECT COUNT(*) FROM sales_order WHERE merchant_id=? AND order_status='PAYMENT_REVIEW'",List.of(m)):null;
  Long lowStock=perms.contains("WAREHOUSE_READ")?count("SELECT COUNT(*) FROM inventory i JOIN warehouse w ON w.merchant_id=i.merchant_id AND w.id=i.warehouse_id AND w.status=1 WHERE i.merchant_id=? AND i.warning_qty IS NOT NULL AND i.on_hand_qty-i.reserved_qty<=i.warning_qty",List.of(m)):null;
  Long labelUnknown=perms.contains("LOGISTICS_READ")?count("SELECT (SELECT COUNT(*) FROM logistics_label_order WHERE merchant_id=? AND status='UNKNOWN')+(SELECT COUNT(*) FROM logistics_package_label_order WHERE merchant_id=? AND status='UNKNOWN')",List.of(m,m)):null;
  Long shareOrderPending=perms.contains("SHARE_ORDER_REVIEW")?count("SELECT COUNT(*) FROM share_order WHERE merchant_id=? AND status='PENDING_REVIEW' AND paid_amount IS NOT NULL",List.of(m)):null;
  return new Todos(waiting,aftersale,refundManual,paymentReview,lowStock,labelUnknown,shareOrderPending);
 }
 private long count(String q,List<?> a){return Objects.requireNonNull(jdbc.queryForObject(q,Long.class,a.toArray()));}
 private void paging(int p,int s){if(p<1||p>100000||s<1||s>100)bad("SYSTEM_PAGE","分页无效");}
 private void bad(String c,String msg){throw BusinessException.badRequest(c,msg);}
 public record Shipping(BigDecimal fee,boolean enabled,LocalDateTime updatedAt){}
 public record ShippingCommand(BigDecimal fee,Boolean enabled){}
 public record Branding(String systemName,String logoUrl,LocalDateTime updatedAt){}
 public record Settings(Shipping shipping,boolean paymentEnabled,boolean newPaymentsEnabled,boolean refundsEnabled,boolean billsEnabled,boolean logisticsEnabled,boolean miniappConfigured){}
 public record Health(boolean application,boolean mysql,boolean redis){}
 public record PasswordCommand(String oldPassword,String newPassword){}
 public record Login(long id,Long staffId,String username,boolean success,String failureReason,LocalDateTime createdAt){}
 public record Session(long id,long staffId,String username,LocalDateTime createdAt,LocalDateTime expiresAt){}
 public record Audit(long id,long operatorId,String module,String action,String targetType,Long targetId,String description,LocalDateTime createdAt){}
 public record Notice(String key,String title,long targetId,String route,boolean read){}
 public record Todos(Long waitingShipment,Long aftersalePending,Long refundManual,Long paymentReview,Long lowStock,Long labelUnknown,Long shareOrderPending){}
 public record Page<T>(List<T> items,long total){}
}
