package com.jiejie.fahuo.app.service;

import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.time.LocalDateTime;
import java.util.*;

@Service
public class PaymentExceptionService {
    private static final Logger log=LoggerFactory.getLogger(PaymentExceptionService.class);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ConsumerPaymentService payments;
    private final AdminRefundService refunds;
    private final String merchantCode;
    public PaymentExceptionService(JdbcTemplate jdbc, PlatformTransactionManager manager, ConsumerPaymentService payments,
            AdminRefundService refunds, @Value("${fahuo.consumer.merchant-code:fahuo}") String merchantCode){
        this.jdbc=jdbc;this.tx=new TransactionTemplate(manager);this.payments=payments;this.refunds=refunds;this.merchantCode=merchantCode;
    }

    @Scheduled(fixedDelayString="${fahuo.payment.exception-scan-ms:120000}")
    public void dailyScan(){
        try{
            Long id=jdbc.query("SELECT id FROM sys_merchant WHERE merchant_code=? AND status=1",rs->rs.next()?rs.getLong(1):null,merchantCode);
            if(id!=null)scan(id);
        }catch(RuntimeException e){log.warn("支付异常扫描失败，待下一轮重试");}
    }

    // All candidates are local evidence; scan is idempotent and never calls payment creation/refund APIs.
    public int scan(long m){
        Integer count=tx.execute(s->{
            int n=0;
            n+=jdbc.update("""
                INSERT INTO payment_exception_case(merchant_id,source_key,kind,reference_no,code,detail)
                SELECT p.merchant_id,CONCAT('ORDER_REVIEW:',p.out_trade_no),'PAYMENT',p.out_trade_no,'ORDER_PAYMENT_REVIEW',o.payment_review_reason
                FROM payment_transaction p JOIN sales_order o ON o.merchant_id=p.merchant_id AND o.id=p.order_id
                WHERE p.merchant_id=? AND p.status='SUCCESS' AND o.order_status='PAYMENT_REVIEW'
                ON DUPLICATE KEY UPDATE last_seen_at=NOW(3)
                """,m);
            n+=jdbc.update("""
                INSERT INTO payment_exception_case(merchant_id,source_key,kind,reference_no,code)
                SELECT p.merchant_id,CONCAT('PAYMENT_STALE:',p.out_trade_no),'PAYMENT',p.out_trade_no,'PAYMENT_STALE'
                FROM payment_transaction p JOIN sales_order o ON o.merchant_id=p.merchant_id AND o.id=p.order_id
                WHERE p.merchant_id=? AND p.status IN ('CREATING','UNKNOWN','PREPAY')
                  AND o.payment_deadline_at<DATE_SUB(NOW(3),INTERVAL 5 MINUTE)
                ON DUPLICATE KEY UPDATE last_seen_at=NOW(3)
                """,m);
            n+=jdbc.update("""
                INSERT INTO payment_exception_case(merchant_id,source_key,kind,reference_no,code)
                SELECT p.merchant_id,CONCAT('PAYMENT_INCONSISTENT:',p.out_trade_no),'PAYMENT',p.out_trade_no,'PAYMENT_LOCAL_INCONSISTENT'
                FROM payment_transaction p JOIN sales_order o ON o.merchant_id=p.merchant_id AND o.id=p.order_id
                WHERE p.merchant_id=? AND p.status='SUCCESS' AND (o.payment_status<>'PAID' OR o.paid_amount<p.amount)
                ON DUPLICATE KEY UPDATE last_seen_at=NOW(3)
                """,m);
            n+=jdbc.update("""
                INSERT INTO payment_exception_case(merchant_id,source_key,kind,reference_no,code,detail)
                SELECT r.merchant_id,CONCAT('REFUND:',r.out_refund_no),'REFUND',r.out_refund_no,'REFUND_REVIEW',r.status
                FROM payment_refund r WHERE r.merchant_id=? AND (r.status IN ('ABNORMAL','CLOSED')
                 OR (r.status IN ('CREATING','UNKNOWN','PROCESSING') AND r.created_at<DATE_SUB(NOW(3),INTERVAL 24 HOUR)))
                ON DUPLICATE KEY UPDATE last_seen_at=NOW(3)
                """,m);
            // V55: share-channel refunds raise the same exception cases;
            // sync() dispatches by refund number through AdminRefundService.
            n+=jdbc.update("""
                INSERT INTO payment_exception_case(merchant_id,source_key,kind,reference_no,code,detail)
                SELECT r.merchant_id,CONCAT('SHARE_REFUND:',r.out_refund_no),'REFUND',r.out_refund_no,'REFUND_REVIEW',r.status
                FROM share_payment_refund r WHERE r.merchant_id=? AND r.superseded=0 AND (r.status IN ('ABNORMAL','CLOSED')
                 OR (r.status='PROCESSING' AND r.created_at<DATE_SUB(NOW(3),INTERVAL 24 HOUR)))
                ON DUPLICATE KEY UPDATE last_seen_at=NOW(3)
                """,m);
            n+=jdbc.update("""
                INSERT INTO payment_exception_case(merchant_id,source_key,kind,reference_no,code,detail)
                SELECT DISTINCT i.merchant_id,CONCAT('BILL:',b.bill_date,':',i.kind,':',i.reference_no,':',i.code),
                  CASE WHEN i.kind IN ('PAYMENT','REFUND') THEN i.kind ELSE 'BILL' END,i.reference_no,i.code,CONCAT('账单日 ',b.bill_date)
                FROM payment_reconciliation_item i JOIN payment_reconciliation_run b ON b.merchant_id=i.merchant_id AND b.id=i.run_id
                WHERE i.merchant_id=? AND b.id=(SELECT MAX(b2.id) FROM payment_reconciliation_run b2
                 WHERE b2.merchant_id=b.merchant_id AND b2.bill_date=b.bill_date AND b2.status IN ('MATCHED','DIFFERENCES'))
                ON DUPLICATE KEY UPDATE last_seen_at=NOW(3)
                """,m);
            n+=jdbc.update("""
                INSERT INTO payment_exception_case(merchant_id,source_key,kind,reference_no,code)
                SELECT b.merchant_id,CONCAT('BILL_FAILED:',b.bill_date),'BILL',CAST(b.bill_date AS CHAR),'BILL_DOWNLOAD_FAILED'
                FROM payment_reconciliation_run b WHERE b.merchant_id=? AND b.status='FAILED'
                  AND b.id=(SELECT MAX(b2.id) FROM payment_reconciliation_run b2 WHERE b2.merchant_id=b.merchant_id AND b2.bill_date=b.bill_date)
                ON DUPLICATE KEY UPDATE last_seen_at=NOW(3)
                """,m);
            return n;
        });
        return Objects.requireNonNull(count);
    }

    public CaseView sync(long m,long id,long actor){
        CaseView c=tx.execute(s->{
            CaseView current=require(m,id,true);
            if(!"OPEN".equals(current.status()))throw BusinessException.conflict("EXCEPTION_NOT_OPEN","仅待处理工单可以查单");
            if("BILL".equals(current.kind()))throw BusinessException.conflict("EXCEPTION_BILL_RETRY","请在对账中心重新执行账单核对");
            int changed=jdbc.update("""
                    UPDATE payment_exception_case SET last_sync_at=NOW(3),last_sync_result='QUERY_STARTED'
                    WHERE merchant_id=? AND id=? AND (last_sync_at IS NULL OR last_sync_at<DATE_SUB(NOW(3),INTERVAL 30 SECOND))
                      AND (last_sync_result IS NULL OR last_sync_result<>'QUERY_STARTED' OR last_sync_at<DATE_SUB(NOW(3),INTERVAL 5 MINUTE))
                    """,m,id);
            if(changed!=1)throw BusinessException.conflict("EXCEPTION_SYNC_LIMIT","查单过于频繁");
            event(m,id,actor,"SYNC_START",null);
            return require(m,id,false);
        });
        Objects.requireNonNull(c);
        String result;
        try{
            result="PAYMENT".equals(c.kind())?payments.verifyExceptionPayment(m,c.referenceNo()):refunds.sync(m,c.referenceNo()).status();
        }catch(RuntimeException ex){result="QUERY_FAILED_OR_UNVERIFIED";}
        String finalResult=result;
        return tx.execute(s->{
            // No financial conclusion is implied by a successful query.
            int changed=jdbc.update("""
                    UPDATE payment_exception_case SET last_sync_result=?
                    WHERE merchant_id=? AND id=? AND last_sync_at=? AND last_sync_result='QUERY_STARTED'
                    """,finalResult,m,id,c.lastSyncAt());
            event(m,id,actor,changed==1?"SYNC_RESULT":"SYNC_LATE_RESULT",finalResult);
            return require(m,id,false);
        });
    }

    public CaseView submit(long m,long id,long actor,String note){
        String text=note(note);
        return tx.execute(s->{
            CaseView c=require(m,id,true);
            if(!"OPEN".equals(c.status()))throw BusinessException.conflict("EXCEPTION_STATE","工单状态不允许提交");
            if("QUERY_STARTED".equals(c.lastSyncResult()) && Objects.equals(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM payment_exception_case WHERE merchant_id=? AND id=?
                      AND last_sync_at>=DATE_SUB(NOW(3),INTERVAL 5 MINUTE)
                    """,Long.class,m,id),1L))
                throw BusinessException.conflict("EXCEPTION_SYNC_RUNNING","查单尚未完成");
            jdbc.update("""
                    UPDATE payment_exception_case SET status='REVIEW_PENDING',submitter_id=?,reviewer_id=NULL,review_note=?
                    WHERE merchant_id=? AND id=?
                    """,actor,text,m,id);
            event(m,id,actor,"SUBMIT_REVIEW",text);
            return require(m,id,false);
        });
    }
    public CaseView review(long m,long id,long actor,boolean approve,String note){
        String text=note(note);
        return tx.execute(s->{
            CaseView c=require(m,id,true);
            if(!"REVIEW_PENDING".equals(c.status()))throw BusinessException.conflict("EXCEPTION_STATE","工单未提交复核");
            if(Objects.equals(c.submitterId(),actor))throw BusinessException.forbidden("EXCEPTION_SELF_REVIEW","提交人与复核人不能相同");
            jdbc.update("""
                    UPDATE payment_exception_case SET status=?,reviewer_id=?,review_note=? WHERE merchant_id=? AND id=?
                    """,approve?"REVIEWED":"OPEN",actor,text,m,id);
            event(m,id,actor,approve?"APPROVE_REVIEW":"REJECT_REVIEW",text);
            return require(m,id,false);
        });
    }
    public CaseView reopen(long m,long id,long actor,String note){
        String text=note(note);
        return tx.execute(s->{
            CaseView c=require(m,id,true);
            if(!"REVIEWED".equals(c.status()))throw BusinessException.conflict("EXCEPTION_STATE","仅已复核工单允许重新打开");
            jdbc.update("UPDATE payment_exception_case SET status='OPEN',submitter_id=NULL,reviewer_id=NULL,review_note=NULL WHERE merchant_id=? AND id=?",m,id);
            event(m,id,actor,"REOPEN",text);
            return require(m,id,false);
        });
    }
    private String note(String n){
        if(n==null||n.isBlank()||n.length()>500)throw BusinessException.badRequest("EXCEPTION_NOTE","请填写1至500字核实说明");
        return n.trim();
    }
    private void event(long m,long id,long actor,String action,String note){
        jdbc.update("INSERT INTO payment_exception_event(merchant_id,case_id,operator_id,action,note) VALUES(?,?,?,?,?)",m,id,actor,action,note);
    }
    private static final String SELECT="""
        SELECT id,kind,reference_no,code,detail,status,submitter_id,reviewer_id,review_note,last_sync_at,last_sync_result,created_at,last_seen_at
        FROM payment_exception_case
        """;
    private CaseView require(long m,long id,boolean lock){
        CaseView c=jdbc.query(SELECT+" WHERE merchant_id=? AND id=?"+(lock?" FOR UPDATE":""),rs->rs.next()?map(rs):null,m,id);
        if(c==null)throw BusinessException.notFound("EXCEPTION_NOT_FOUND","异常工单不存在");
        return c;
    }
    public CaseView get(long m,long id){return require(m,id,false);}
    public Page list(long m,String status,int page,int size){
        if(page<1||page>100000||size<1||size>100||(status!=null&&!status.isBlank()&&!Set.of("OPEN","REVIEW_PENDING","REVIEWED").contains(status)))
            throw BusinessException.badRequest("EXCEPTION_QUERY","查询参数无效");
        String where=" WHERE merchant_id=?";List<Object> args=new ArrayList<>();args.add(m);
        if(status!=null&&!status.isBlank()){where+=" AND status=?";args.add(status);}
        Long total=jdbc.queryForObject("SELECT COUNT(*) FROM payment_exception_case"+where,Long.class,args.toArray());
        args.add(size);args.add((long)(page-1)*size);
        return new Page(jdbc.query(SELECT+where+" ORDER BY id DESC LIMIT ? OFFSET ?",(rs,n)->map(rs),args.toArray()),total==null?0:total);
    }
    public List<EventView> events(long m,long id){
        require(m,id,false);
        return jdbc.query("SELECT operator_id,action,note,created_at FROM payment_exception_event WHERE merchant_id=? AND case_id=? ORDER BY id DESC LIMIT 200",
                (rs,n)->new EventView(rs.getObject(1,Long.class),rs.getString(2),rs.getString(3),rs.getObject(4,LocalDateTime.class)),m,id);
    }
    private CaseView map(java.sql.ResultSet rs)throws java.sql.SQLException{
        return new CaseView(rs.getLong(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),rs.getString(6),
                rs.getObject(7,Long.class),rs.getObject(8,Long.class),rs.getString(9),rs.getObject(10,LocalDateTime.class),
                rs.getString(11),rs.getObject(12,LocalDateTime.class),rs.getObject(13,LocalDateTime.class));
    }
    public record CaseView(long id,String kind,String referenceNo,String code,String detail,String status,Long submitterId,Long reviewerId,
            String reviewNote,LocalDateTime lastSyncAt,String lastSyncResult,LocalDateTime createdAt,LocalDateTime lastSeenAt){}
    public record EventView(Long operatorId,String action,String note,LocalDateTime createdAt){}
    public record Page(List<CaseView> items,long total){}
}
