package com.jiejie.fahuo.system.service;
import com.jiejie.fahuo.system.dto.OperationLogView;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import java.util.List;
@Service
public class OperationLogService {
 private final JdbcTemplate jdbc;
 public OperationLogService(JdbcTemplate jdbc){this.jdbc=jdbc;}
 public void record(long merchantId,long operatorId,String module,String action,String type,Long targetId,String desc,String ip,String ua){
  jdbc.update("INSERT INTO sys_operation_log(merchant_id,operator_id,module,action,target_type,target_id,description,ip_address,user_agent,created_at) VALUES(?,?,?,?,?,?,?,?,?,NOW(3))",
   merchantId,operatorId,cut(module,32),cut(action,32),cut(type,32),targetId,cut(desc,255),cut(ip,45),cut(ua,512));
 }
 public List<OperationLogView> list(long merchantId,int limit){
  return jdbc.query("SELECT l.id,l.operator_id,s.username operator_username,l.module,l.action,l.target_type,l.target_id,l.description,l.ip_address,l.created_at FROM sys_operation_log l LEFT JOIN sys_staff s ON s.id=l.operator_id AND s.merchant_id=l.merchant_id WHERE l.merchant_id=? ORDER BY l.id DESC LIMIT ?",
   (rs,n)->new OperationLogView(rs.getLong("id"),rs.getLong("operator_id"),rs.getString("operator_username"),rs.getString("module"),rs.getString("action"),rs.getString("target_type"),rs.getObject("target_id")==null?null:rs.getLong("target_id"),rs.getString("description"),rs.getString("ip_address"),rs.getTimestamp("created_at").toLocalDateTime()),merchantId,limit);
 }
 private String cut(String s,int n){if(!StringUtils.hasText(s))return null;return s.length()>n?s.substring(0,n):s;}
}
