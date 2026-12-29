package com.jiejie.fahuo.app.service;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.system.service.OperationLogService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;

@Service
public class AdminCustomerService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final OperationLogService logs;
    private final ObjectMapper json=new ObjectMapper();
    public AdminCustomerService(JdbcTemplate jdbc,PlatformTransactionManager manager,OperationLogService logs){
        this.jdbc=jdbc;this.tx=new TransactionTemplate(manager);this.logs=logs;
    }
    // gross_paid/refunded span both payment tables in full (share prepay,
    // top-up and price-diff/reject/aftersale refunds included); mock share
    // payments are not real money and stay out, matching the finance center.
    private static final String SELECT="""
        SELECT c.id,c.customer_no,c.code_status,c.display_name,c.merchant_alias,c.customer_level,c.merchant_remark,CAST(c.tags AS CHAR) AS tags,c.status,
        c.wx_openid IS NOT NULL AND c.wx_openid<>'' AS wechat_bound,
        CASE WHEN c.phone IS NULL OR c.phone='' THEN NULL WHEN CHAR_LENGTH(c.phone)>=7 THEN CONCAT(LEFT(c.phone,3),'****',RIGHT(c.phone,4)) ELSE '****' END AS masked_phone,
        c.created_at,c.last_login_at,
        (SELECT COUNT(*) FROM sales_order o WHERE o.merchant_id=c.merchant_id AND o.customer_id=c.id) AS order_count,
        (SELECT COUNT(*) FROM sales_order o WHERE o.merchant_id=c.merchant_id AND o.customer_id=c.id AND o.payment_status='PAID') AS paid_order_count,
        (SELECT COALESCE(SUM(p.amount),0) FROM payment_transaction p WHERE p.merchant_id=c.merchant_id AND p.customer_id=c.id AND p.status='SUCCESS')
        +(SELECT COALESCE(SUM(sp.amount),0) FROM share_payment_transaction sp WHERE sp.merchant_id=c.merchant_id AND sp.customer_id=c.id
          AND sp.status='SUCCESS' AND sp.payment_channel='WECHAT') AS gross_paid,
        (SELECT COALESCE(SUM(r.amount),0) FROM payment_refund r JOIN payment_transaction p ON p.id=r.payment_id AND p.merchant_id=r.merchant_id
          WHERE p.merchant_id=c.merchant_id AND p.customer_id=c.id AND r.status='SUCCESS')
        +(SELECT COALESCE(SUM(sr.amount),0) FROM share_payment_refund sr
          JOIN share_payment_transaction sp ON sp.id=sr.share_payment_id AND sp.merchant_id=sr.merchant_id
          WHERE sp.merchant_id=c.merchant_id AND sp.customer_id=c.id AND sr.status='SUCCESS'
          AND sp.payment_channel<>'MOCK') AS refunded,
        (SELECT COUNT(*) FROM customer_product_price cp WHERE cp.merchant_id=c.merchant_id AND cp.customer_id=c.id AND cp.status=1
          AND (cp.effective_from IS NULL OR cp.effective_from<=NOW(3)) AND (cp.effective_to IS NULL OR cp.effective_to>NOW(3))) AS active_price_count
        FROM customer c
        """;
    public Page list(long m,Long id,String keyword,Integer status,String level,String tag,int page,int size){
        return list(m,id,null,keyword,status,level,tag,page,size);
    }
    public Page list(long m,Long id,String customerNo,String keyword,Integer status,String level,String tag,int page,int size){
        return list(m,id,customerNo,keyword,status,level,tag,null,page,size);
    }
    public Page list(long m,Long id,String customerNo,String keyword,Integer status,String level,String tag,String codeStatus,int page,int size){
        if(page<1||page>100000||size<1||size>100||(id!=null&&id<=0)||(status!=null&&status!=0&&status!=1)
            ||length(customerNo)>24||length(keyword)>128||length(level)>32||length(tag)>32)
            throw BusinessException.badRequest("CUSTOMER_QUERY_INVALID","客户查询参数无效");
        StringBuilder where=new StringBuilder(" WHERE c.merchant_id=?");List<Object> args=new ArrayList<>();args.add(m);
        if(id!=null){where.append(" AND c.id=?");args.add(id);}
        if(customerNo!=null&&!customerNo.isBlank()){where.append(" AND c.customer_no=?");args.add(customerNo.trim());}
        if(keyword!=null&&!keyword.isBlank()){
            where.append(" AND (LOCATE(?,COALESCE(c.display_name,''))>0 OR LOCATE(?,COALESCE(c.merchant_alias,''))>0)");
            args.add(keyword.trim());args.add(keyword.trim());
        }
        if(status!=null){where.append(" AND c.status=?");args.add(status);}
        if(level!=null&&!level.isBlank()){where.append(" AND c.customer_level=?");args.add(level.trim());}
        if(tag!=null&&!tag.isBlank()){where.append(" AND JSON_CONTAINS(c.tags,JSON_QUOTE(?))");args.add(tag.trim());}
        if(codeStatus!=null&&!codeStatus.isBlank()){
            if(!java.util.List.of("TEMPORARY","FORMAL","VOIDED").contains(codeStatus))
                throw BusinessException.badRequest("CUSTOMER_CODE_STATUS_INVALID","客户编号状态无效");
            where.append(" AND c.code_status=?");args.add(codeStatus);
        }
        Long total=jdbc.queryForObject("SELECT COUNT(*) FROM customer c"+where,Long.class,args.toArray());
        args.add(size);args.add((long)(page-1)*size);
        return new Page(jdbc.query(SELECT+where+" ORDER BY c.id DESC LIMIT ? OFFSET ?",(r,n)->map(r),args.toArray()),total==null?0:total);
    }
    public CustomerView get(long m,long id){
        CustomerView row=jdbc.query(SELECT+" WHERE c.merchant_id=? AND c.id=?",r->r.next()?map(r):null,m,id);
        if(row==null)throw BusinessException.notFound("CUSTOMER_NOT_FOUND","客户不存在");return row;
    }
    public CustomerView edit(long m,long id,long actor,ProfileCommand command){
        if(command==null||length(command.alias())>128||length(command.level())>32||length(command.remark())>500
            ||command.tags()==null||command.tags().size()>10)throw BusinessException.badRequest("CUSTOMER_PROFILE_INVALID","客户档案字段无效");
        LinkedHashSet<String> tags=new LinkedHashSet<>();
        for(String tag:command.tags()){
            if(tag==null||tag.isBlank()||tag.trim().length()>32)throw BusinessException.badRequest("CUSTOMER_TAG_INVALID","标签长度须为1至32字");
            tags.add(tag.trim());
        }
        String serialized;
        try{serialized=json.writeValueAsString(tags);}catch(Exception e){throw new IllegalStateException("客户标签序列化失败");}
        return tx.execute(s->{
            lock(m,id);
            jdbc.update("UPDATE customer SET merchant_alias=?,customer_level=?,merchant_remark=?,tags=? WHERE merchant_id=? AND id=?",
                    clean(command.alias()),clean(command.level()),clean(command.remark()),serialized,m,id);
            logs.record(m,actor,"CUSTOMER","EDIT_PROFILE","CUSTOMER",id,"更新客户内部档案",null,null);
            return get(m,id);
        });
    }
    public CustomerView status(long m,long id,long actor,int status){
        if(status!=0&&status!=1)throw BusinessException.badRequest("CUSTOMER_STATUS_INVALID","客户状态无效");
        return tx.execute(s->{
            int current=lock(m,id);
            if(current==status)return get(m,id);
            jdbc.update("UPDATE customer SET status=?,auth_version=auth_version+1 WHERE merchant_id=? AND id=?",status,m,id);
            jdbc.update("UPDATE customer_refresh_token SET revoked_at=NOW(3) WHERE merchant_id=? AND customer_id=? AND revoked_at IS NULL",m,id);
            logs.record(m,actor,"CUSTOMER",status==0?"DISABLE":"ENABLE","CUSTOMER",id,status==0?"停用客户并撤销会话":"启用客户，需重新登录",null,null);
            return get(m,id);
        });
    }
    public PhoneView phone(long m,long id,long actor){
        return tx.execute(s->{
            lock(m,id);
            String phone=jdbc.queryForObject("SELECT phone FROM customer WHERE merchant_id=? AND id=?",String.class,m,id);
            logs.record(m,actor,"CUSTOMER","VIEW_PHONE","CUSTOMER",id,"查看客户已登记手机号",null,null);
            return new PhoneView(phone);
        });
    }
    public List<OrderView> orders(long m,long id,int page,int size){
        if(page<1||page>100000||size<1||size>100)throw BusinessException.badRequest("CUSTOMER_PAGE_INVALID","分页参数无效");
        get(m,id);
        return jdbc.query("""
            SELECT order_no,order_status,payment_status,fulfillment_status,payable_amount,paid_amount,created_at
            FROM sales_order WHERE merchant_id=? AND customer_id=? ORDER BY created_at DESC,id DESC LIMIT ? OFFSET ?
            """,(r,n)->new OrderView(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getBigDecimal(5),r.getBigDecimal(6),r.getObject(7,LocalDateTime.class)),m,id,size,(long)(page-1)*size);
    }
    private int lock(long m,long id){
        Integer value=jdbc.query("SELECT status FROM customer WHERE merchant_id=? AND id=? FOR UPDATE",r->r.next()?r.getInt(1):null,m,id);
        if(value==null)throw BusinessException.notFound("CUSTOMER_NOT_FOUND","客户不存在");return value;
    }
    private CustomerView map(java.sql.ResultSet r)throws java.sql.SQLException{
        List<String> tags=List.of();String raw=r.getString("tags");
        if(raw!=null){try{tags=json.readValue(raw,new TypeReference<List<String>>(){});}catch(Exception e){throw new IllegalStateException("客户标签无法解析");}}
        BigDecimal gross=r.getBigDecimal("gross_paid"),refund=r.getBigDecimal("refunded");
        return new CustomerView(r.getLong("id"),r.getString("customer_no"),r.getString("display_name"),r.getString("merchant_alias"),r.getString("customer_level"),
                r.getString("merchant_remark"),tags,r.getInt("status"),r.getBoolean("wechat_bound"),r.getString("masked_phone"),
                r.getObject("created_at",LocalDateTime.class),r.getObject("last_login_at",LocalDateTime.class),r.getLong("order_count"),r.getLong("paid_order_count"),
                gross,refund,gross.subtract(refund),r.getLong("active_price_count"),r.getString("code_status"));
    }
    private int length(String s){return s==null?0:s.length();}
    private String clean(String s){return s==null||s.isBlank()?null:s.trim();}
    public record ProfileCommand(String alias,String level,String remark,List<String> tags){}
    public record CustomerView(long id,String customerNo,String displayName,String alias,String level,String remark,List<String> tags,int status,boolean wechatBound,
        String maskedPhone,LocalDateTime createdAt,LocalDateTime lastLoginAt,long orderCount,long paidOrderCount,BigDecimal grossPaid,BigDecimal refunded,BigDecimal netPaid,long activePriceCount,String codeStatus){}
    public record Page(List<CustomerView> items,long total){}
    public record PhoneView(String phone){}
    public record OrderView(String orderNo,String orderStatus,String paymentStatus,String fulfillmentStatus,BigDecimal payableAmount,BigDecimal paidAmount,LocalDateTime createdAt){}
}
