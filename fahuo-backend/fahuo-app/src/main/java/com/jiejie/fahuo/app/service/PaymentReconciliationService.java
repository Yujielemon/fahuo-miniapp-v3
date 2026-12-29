package com.jiejie.fahuo.app.service;

import com.jiejie.fahuo.app.wechat.WechatBillGateway;
import com.jiejie.fahuo.app.wechat.WechatBillGateway.VerifiedBill;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.math.BigDecimal;
import java.sql.Statement;
import java.time.*;
import java.util.*;

@Service
public class PaymentReconciliationService {
    private static final ZoneId CHINA=ZoneId.of("Asia/Shanghai");
    private final JdbcTemplate jdbc;
    private final WechatBillGateway gateway;
    private final TransactionTemplate tx;
    private final String merchantCode;
    public PaymentReconciliationService(JdbcTemplate jdbc,WechatBillGateway gateway,PlatformTransactionManager manager,
            @Value("${fahuo.consumer.merchant-code:fahuo}") String merchantCode){
        this.jdbc=jdbc;this.gateway=gateway;this.tx=new TransactionTemplate(manager);this.merchantCode=merchantCode;
    }
    public RunView run(long merchantId,LocalDate date){
        Long configured=configuredMerchant();
        if(configured==null || configured!=merchantId)throw BusinessException.forbidden("RECON_MERCHANT_SCOPE","账单仅允许当前配置商家");
        LocalDate now=LocalDate.now(CHINA);
        if(date==null||!date.isBefore(now)||date.isBefore(now.minusMonths(3)))
            throw BusinessException.badRequest("RECON_DATE_INVALID","仅支持近三个月的历史日期");
        if(!gateway.billEnabled())throw BusinessException.conflict("RECON_DISABLED","微信账单尚未启用");
        VerifiedBill bill;List<WechatTradeBillParser.Entry> entries;
        try{bill=gateway.downloadTradeBill(date);entries=WechatTradeBillParser.parse(bill,date);}
        catch(RuntimeException ex){return tx.execute(s->save(merchantId,date,null,0,0,BigDecimal.ZERO,BigDecimal.ZERO,0,List.of(),"BILL_DOWNLOAD_OR_VALIDATION_FAILED"));}
        return tx.execute(s->compare(merchantId,date,bill.sha1(),entries));
    }
    private Long configuredMerchant(){
        return jdbc.query("SELECT id FROM sys_merchant WHERE merchant_code=? AND status=1",rs->rs.next()?rs.getLong(1):null,merchantCode);
    }
    @Scheduled(cron="${fahuo.payment.wechat.bill-cron:0 30 10 * * *}",zone="Asia/Shanghai")
    public void daily(){
        if(!gateway.billEnabled())return;
        Long id=configuredMerchant();
        if(id!=null)run(id,LocalDate.now(CHINA).minusDays(1));
    }
    private RunView compare(long m,LocalDate date,String hash,List<WechatTradeBillParser.Entry> entries){
        List<Difference> differences=new ArrayList<>();
        Set<String> seenPayments=new HashSet<>(),seenRefunds=new HashSet<>();
        int pc=0,rc=0,excluded=0;BigDecimal pa=BigDecimal.ZERO,ra=BigDecimal.ZERO;
        for(var e:entries){
            if(!Objects.equals(e.merchantId(),gateway.merchantId())||!Objects.equals(e.appId(),gateway.appId())||!"JSAPI".equals(e.type())){
                excluded++;continue;
            }
            boolean pay="SUCCESS".equals(e.rowType());
            String kind=pay?"PAYMENT":"REFUND",no=pay?e.tradeNo():e.refundNo();
            if(pay){pc++;pa=pa.add(e.amount());}else{rc++;ra=ra.add(e.amount());}
            Set<String> seen=pay?seenPayments:seenRefunds;
            if(!seen.add(no)){differences.add(new Difference(kind,no,"DUPLICATE_BILL_ROW",e.amount(),null,e.status(),null));continue;}
            Local local=pay?payment(m,no):refund(m,no);
            String code=null;
            if(local==null)code="MISSING_LOCAL";
            else if(e.amount().compareTo(local.amount())!=0||!"CNY".equals(e.currency())||!"CNY".equals(local.currency()))code="AMOUNT_OR_CURRENCY_MISMATCH";
            else if(!Objects.equals(e.tradeNo(),local.tradeNo())||!Objects.equals(e.transactionId(),local.transactionId())
                    ||(!pay&&!Objects.equals(e.refundId(),local.refundId())))code="CHANNEL_ID_MISMATCH";
            else if(!"SUCCESS".equals(e.status())||!"SUCCESS".equals(local.status()))code="STATUS_REVIEW";
            if(code!=null)differences.add(new Difference(kind,no,code,e.amount(),local==null?null:local.amount(),e.status(),local==null?null:local.status()));
        }
        for(Local p:jdbc.query("""
                SELECT p.out_trade_no,p.transaction_id,p.amount,p.currency,p.status,NULL AS refund_id,p.out_trade_no AS reference_no
                FROM payment_transaction p WHERE p.merchant_id=? AND p.payment_channel='WECHAT' AND p.status='SUCCESS'
                AND p.success_time>=? AND p.success_time<?
                """,(rs,n)->map(rs),m,date.atStartOfDay(),date.plusDays(1).atStartOfDay())){
            if(!seenPayments.contains(p.referenceNo()))differences.add(new Difference("PAYMENT",p.referenceNo(),"MISSING_BILL",null,p.amount(),null,p.status()));
        }
        for(Local p:jdbc.query("""
                SELECT out_trade_no,transaction_id,amount,currency,status,NULL AS refund_id,out_trade_no AS reference_no
                FROM share_payment_transaction WHERE merchant_id=? AND payment_channel='WECHAT' AND status='SUCCESS'
                AND success_time>=? AND success_time<?
                """,(rs,n)->map(rs),m,date.atStartOfDay(),date.plusDays(1).atStartOfDay())){
            if(!seenPayments.contains(p.referenceNo()))differences.add(new Difference("PAYMENT",p.referenceNo(),"MISSING_BILL",null,p.amount(),null,p.status()));
        }
        // Local created_at is only an approximate refund acceptance date. Do not claim a proven missing refund.
        for(Local r:jdbc.query("""
                SELECT p.out_trade_no,p.transaction_id,r.amount,p.currency,r.status,r.refund_id,r.out_refund_no AS reference_no
                FROM payment_refund r JOIN payment_transaction p ON p.id=r.payment_id AND p.merchant_id=r.merchant_id
                WHERE r.merchant_id=? AND r.status IN ('SUCCESS','PROCESSING','UNKNOWN','ABNORMAL','CREATING')
                AND r.created_at>=? AND r.created_at<?
                """,(rs,n)->map(rs),m,date.atStartOfDay(),date.plusDays(1).atStartOfDay())){
            if(!seenRefunds.contains(r.referenceNo()))differences.add(new Difference("REFUND",r.referenceNo(),"REFUND_DATE_OR_BILL_REVIEW",null,r.amount(),null,r.status()));
        }
        for(Local r:jdbc.query("""
                SELECT sp.out_trade_no,sp.transaction_id,sr.amount,sp.currency,sr.status,sr.refund_id,sr.out_refund_no AS reference_no
                FROM share_payment_refund sr JOIN share_payment_transaction sp ON sp.id=sr.share_payment_id AND sp.merchant_id=sr.merchant_id
                WHERE sr.merchant_id=? AND sp.payment_channel='WECHAT'
                AND sr.status IN ('SUCCESS','PROCESSING','ABNORMAL','PENDING')
                AND sr.created_at>=? AND sr.created_at<?
                """,(rs,n)->map(rs),m,date.atStartOfDay(),date.plusDays(1).atStartOfDay())){
            if(!seenRefunds.contains(r.referenceNo()))differences.add(new Difference("REFUND",r.referenceNo(),"REFUND_DATE_OR_BILL_REVIEW",null,r.amount(),null,r.status()));
        }
        // DUPLICATE_LOCAL_PAYMENT stays normal-only: a share order legitimately
        // has two successful payments (prepay + price top-up).
        for(String no:jdbc.query("""
                SELECT p.out_trade_no FROM payment_transaction p JOIN sales_order o ON o.id=p.order_id AND o.merchant_id=p.merchant_id
                WHERE p.merchant_id=? AND p.status='SUCCESS' AND p.success_time>=? AND p.success_time<?
                  AND (SELECT COUNT(*) FROM payment_transaction p2 WHERE p2.merchant_id=p.merchant_id AND p2.order_id=p.order_id AND p2.status='SUCCESS')>1
                """,(rs,n)->rs.getString(1),m,date.atStartOfDay(),date.plusDays(1).atStartOfDay()))
            differences.add(new Difference("PAYMENT",no,"DUPLICATE_LOCAL_PAYMENT",null,null,null,"SUCCESS"));
        return save(m,date,hash,pc,rc,pa,ra,excluded,differences,null);
    }
    private Local payment(long m,String no){
        Local local=jdbc.query("""
                SELECT out_trade_no,transaction_id,amount,currency,status,NULL AS refund_id,out_trade_no AS reference_no
                FROM payment_transaction WHERE merchant_id=? AND out_trade_no=? AND payment_channel='WECHAT'
                """,rs->rs.next()?map(rs):null,m,no);
        if(local!=null)return local;
        // Share prepay/top-up rows live in their own table; mock rows are
        // not real WeChat money and never match a bill line.
        return jdbc.query("""
                SELECT out_trade_no,transaction_id,amount,currency,status,NULL AS refund_id,out_trade_no AS reference_no
                FROM share_payment_transaction WHERE merchant_id=? AND out_trade_no=? AND payment_channel='WECHAT'
                """,rs->rs.next()?map(rs):null,m,no);
    }
    private Local refund(long m,String no){
        Local local=jdbc.query("""
                SELECT p.out_trade_no,p.transaction_id,r.amount,p.currency,r.status,r.refund_id,r.out_refund_no AS reference_no
                FROM payment_refund r JOIN payment_transaction p ON p.id=r.payment_id AND p.merchant_id=r.merchant_id
                WHERE r.merchant_id=? AND r.out_refund_no=?
                """,rs->rs.next()?map(rs):null,m,no);
        if(local!=null)return local;
        return jdbc.query("""
                SELECT sp.out_trade_no,sp.transaction_id,sr.amount,sp.currency,sr.status,sr.refund_id,sr.out_refund_no AS reference_no
                FROM share_payment_refund sr JOIN share_payment_transaction sp ON sp.id=sr.share_payment_id AND sp.merchant_id=sr.merchant_id
                WHERE sr.merchant_id=? AND sr.out_refund_no=? AND sp.payment_channel='WECHAT'
                """,rs->rs.next()?map(rs):null,m,no);
    }
    private Local map(java.sql.ResultSet rs)throws java.sql.SQLException{
        return new Local(rs.getString("reference_no"),rs.getString("out_trade_no"),rs.getString("transaction_id"),
                rs.getString("refund_id"),rs.getBigDecimal("amount"),rs.getString("currency"),rs.getString("status"));
    }
    private RunView save(long m,LocalDate date,String hash,int pc,int rc,BigDecimal pa,BigDecimal ra,int excluded,List<Difference> diffs,String error){
        String state=error!=null?"FAILED":diffs.isEmpty()?"MATCHED":"DIFFERENCES";
        var key=new GeneratedKeyHolder();
        jdbc.update(conn->{
            var ps=conn.prepareStatement("""
                    INSERT INTO payment_reconciliation_run(merchant_id,bill_date,status,bill_sha1,payment_count,refund_count,
                    payment_amount,refund_requested_amount,difference_count,excluded_count,error_code) VALUES(?,?,?,?,?,?,?,?,?,?,?)
                    """,Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1,m);ps.setObject(2,date);ps.setString(3,state);ps.setString(4,hash);ps.setInt(5,pc);ps.setInt(6,rc);
            ps.setBigDecimal(7,pa);ps.setBigDecimal(8,ra);ps.setInt(9,diffs.size());ps.setInt(10,excluded);ps.setString(11,error);return ps;
        },key);
        long id=Objects.requireNonNull(key.getKey()).longValue();
        jdbc.batchUpdate("""
                INSERT INTO payment_reconciliation_item(merchant_id,run_id,kind,reference_no,code,bill_amount,local_amount,bill_status,local_status)
                VALUES(?,?,?,?,?,?,?,?,?)
                """,diffs.stream().map(d->new Object[]{m,id,d.kind(),d.referenceNo(),d.code(),d.billAmount(),d.localAmount(),d.billStatus(),d.localStatus()}).toList());
        return new RunView(id,date,state,hash,pc,rc,pa,ra,diffs.size(),excluded,error);
    }
    public List<RunView> list(long m,int limit){
        if(limit<1||limit>100)throw BusinessException.badRequest("RECON_LIMIT","查询数量无效");
        return jdbc.query("""
                SELECT id,bill_date,status,bill_sha1,payment_count,refund_count,payment_amount,refund_requested_amount,difference_count,excluded_count,error_code
                FROM payment_reconciliation_run WHERE merchant_id=? ORDER BY id DESC LIMIT ?
                """,(rs,n)->new RunView(rs.getLong(1),rs.getObject(2,LocalDate.class),rs.getString(3),rs.getString(4),rs.getInt(5),rs.getInt(6),rs.getBigDecimal(7),rs.getBigDecimal(8),rs.getInt(9),rs.getInt(10),rs.getString(11)),m,limit);
    }
    public List<Difference> differences(long m,long id,int page,int size){
        if(page<1||page>100000||size<1||size>100)throw BusinessException.badRequest("RECON_PAGE","分页参数无效");
        if(Objects.equals(jdbc.queryForObject("SELECT COUNT(*) FROM payment_reconciliation_run WHERE merchant_id=? AND id=?",Long.class,m,id),0L))
            throw BusinessException.notFound("RECON_NOT_FOUND","对账记录不存在");
        return jdbc.query("""
                SELECT kind,reference_no,code,bill_amount,local_amount,bill_status,local_status
                FROM payment_reconciliation_item WHERE merchant_id=? AND run_id=? ORDER BY id LIMIT ? OFFSET ?
                """,(rs,n)->new Difference(rs.getString(1),rs.getString(2),rs.getString(3),rs.getBigDecimal(4),rs.getBigDecimal(5),rs.getString(6),rs.getString(7)),m,id,size,(long)(page-1)*size);
    }
    private record Local(String referenceNo,String tradeNo,String transactionId,String refundId,BigDecimal amount,String currency,String status){}
    public record Difference(String kind,String referenceNo,String code,BigDecimal billAmount,BigDecimal localAmount,String billStatus,String localStatus){}
    public record RunView(long id,LocalDate billDate,String status,String billSha1,int paymentCount,int refundCount,BigDecimal paymentAmount,
                          BigDecimal refundRequestedAmount,int differenceCount,int excludedCount,String errorCode){}
}
