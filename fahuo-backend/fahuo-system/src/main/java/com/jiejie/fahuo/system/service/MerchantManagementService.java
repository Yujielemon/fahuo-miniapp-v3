package com.jiejie.fahuo.system.service;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.system.dto.MerchantView;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
@Service
public class MerchantManagementService {
 private final JdbcTemplate jdbc;
 public MerchantManagementService(JdbcTemplate jdbc){this.jdbc=jdbc;}
 public MerchantView get(long id){
  return jdbc.query("SELECT id,merchant_code,merchant_name,status FROM sys_merchant WHERE id=?",
   (rs,n)->new MerchantView(rs.getLong(1),rs.getString(2),rs.getString(3),rs.getInt(4)),id)
   .stream().findFirst().orElseThrow(()->BusinessException.notFound("MERCHANT_NOT_FOUND","商家主体不存在"));
 }
 public void updateName(long id,String name){
  if(jdbc.update("UPDATE sys_merchant SET merchant_name=?,updated_at=NOW(3) WHERE id=?",name,id)!=1)
   throw BusinessException.notFound("MERCHANT_NOT_FOUND","商家主体不存在");
 }
}
