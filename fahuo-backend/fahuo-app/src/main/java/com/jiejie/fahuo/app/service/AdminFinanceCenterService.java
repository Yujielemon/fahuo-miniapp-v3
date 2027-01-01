package com.jiejie.fahuo.app.service;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.system.service.OperationLogService;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;

@Service
public class AdminFinanceCenterService {
    private final JdbcTemplate jdbc;private final TransactionTemplate tx;private final OperationLogService logs;
    public AdminFinanceCenterService(JdbcTemplate jdbc,PlatformTransactionManager manager,OperationLogService logs){this.jdbc=jdbc;this.tx=new TransactionTemplate(manager);this.logs=logs;}
    private static final String RECORD="SELECT id,record_type,purchase_id,voucher_no,amount,occurred_on,reason,status,created_by,reviewed_by,review_note,created_at FROM finance_record";
    private static final String PURCHASE="""
        SELECT o.id,o.purchase_no,o.supplier_id,o.supplier_name_snapshot,
        COALESCE((SELECT SUM((i.received_qty-i.returned_qty)*i.unit_cost) FROM purchase_item i WHERE i.merchant_id=o.merchant_id AND i.order_id=o.id),0) AS accrued,
        COALESCE((SELECT SUM(r.amount) FROM finance_record r WHERE r.merchant_id=o.merchant_id AND r.purchase_id=o.id AND r.status='APPROVED' AND r.record_type='SUPPLIER_PAYMENT'),0) AS paid,
        COALESCE((SELECT SUM(r.amount) FROM finance_record r WHERE r.merchant_id=o.merchant_id AND r.purchase_id=o.id AND r.status='APPROVED' AND r.record_type='SUPPLIER_REFUND'),0) AS refunded
        FROM purchase_order o
        """;
    public Overview overview(long m){
        return tx.execute(s->{
            // Cash ledger spans both payment tables in full (prepay, top-up,
            // price-diff/reject/aftersale refunds); only real WeChat money
            // counts, mock share payments/refunds never enter cash.
            BigDecimal receipts=sum("SELECT COALESCE(SUM(amount),0) FROM payment_transaction WHERE merchant_id=? AND status='SUCCESS'",m)
                .add(sum("SELECT COALESCE(SUM(amount),0) FROM share_payment_transaction WHERE merchant_id=? AND status='SUCCESS' AND payment_channel='WECHAT'",m));
            BigDecimal refunds=sum("SELECT COALESCE(SUM(amount),0) FROM payment_refund WHERE merchant_id=? AND status='SUCCESS'",m)
                .add(sum("SELECT COALESCE(SUM(r.amount),0) FROM share_payment_refund r JOIN share_payment_transaction p ON p.id=r.share_payment_id AND p.merchant_id=r.merchant_id WHERE r.merchant_id=? AND r.status='SUCCESS' AND p.payment_channel<>'MOCK'",m));
            // Unconfirmed refunds: still in flight and not superseded by a
            // rebuilt row; CLOSED rows are settled (no money moves).
            // Mock share refunds are not unconfirmed money either (V6-24):
            // join the payment row and exclude MOCK like the refunds sum.
            BigDecimal pending=sum("SELECT COALESCE(SUM(amount),0) FROM payment_refund WHERE merchant_id=? AND status IN ('CREATING','UNKNOWN','PROCESSING','ABNORMAL') AND superseded=0",m)
                .add(sum("SELECT COALESCE(SUM(r.amount),0) FROM share_payment_refund r JOIN share_payment_transaction p ON p.id=r.share_payment_id AND p.merchant_id=r.merchant_id WHERE r.merchant_id=? AND r.status IN ('PENDING','PROCESSING','ABNORMAL') AND r.superseded=0 AND p.payment_channel<>'MOCK'",m));
            BigDecimal accrued=sum("SELECT COALESCE(SUM((received_qty-returned_qty)*unit_cost),0) FROM purchase_item WHERE merchant_id=?",m);
            BigDecimal payments=approved(m,"SUPPLIER_PAYMENT"),returns=approved(m,"SUPPLIER_REFUND"),expenses=approved(m,"EXPENSE");
            BigDecimal due=BigDecimal.ZERO,recoverable=BigDecimal.ZERO;
            // Aggregate separately per order; do not net different suppliers or purchase orders.
            var balances=jdbc.query("SELECT GREATEST(accrued-paid+refunded,0) AS due,GREATEST(paid-refunded-accrued,0) AS recoverable FROM ("+PURCHASE+" WHERE o.merchant_id=?) x",(r,n)->new BigDecimal[]{r.getBigDecimal(1),r.getBigDecimal(2)},m);
            for(var pair:balances){due=due.add(pair[0]);recoverable=recoverable.add(pair[1]);}
            return new Overview(receipts,refunds,receipts.subtract(refunds),pending,accrued,payments,returns,expenses,due,recoverable,receipts.subtract(refunds).subtract(payments).add(returns).subtract(expenses));
        });
    }
    private BigDecimal approved(long m,String type){return sum("SELECT COALESCE(SUM(amount),0) FROM finance_record WHERE merchant_id=? AND status='APPROVED' AND record_type=?",m,type);}
    public Page<Settlement> settlements(long m,Long supplier,int page,int size){
        paging(page,size);List<Object>a=new ArrayList<>();a.add(m);String q=" WHERE o.merchant_id=? AND o.status IN ('APPROVED','CLOSED')";
        if(supplier!=null){q+=" AND o.supplier_id=?";a.add(supplier);}
        long total=count("SELECT COUNT(*) FROM purchase_order o"+q,a);a.add(size);a.add((long)(page-1)*size);
        return new Page<>(jdbc.query(PURCHASE+q+" ORDER BY o.id DESC LIMIT ? OFFSET ?",(r,n)->settlement(r),a.toArray()),total);
    }
    public Page<RecordView> records(long m,String status,int page,int size){
        paging(page,size);List<Object>a=new ArrayList<>();a.add(m);String q=" WHERE merchant_id=?";
        if(status!=null&&!status.isBlank()){if(!Set.of("PENDING","APPROVED","REJECTED").contains(status))bad("FINANCE_STATUS","凭证状态无效");q+=" AND status=?";a.add(status);}
        long total=count("SELECT COUNT(*) FROM finance_record"+q,a);a.add(size);a.add((long)(page-1)*size);
        return new Page<>(jdbc.query(RECORD+q+" ORDER BY id DESC LIMIT ? OFFSET ?",(r,n)->record(r),a.toArray()),total);
    }
    public RecordView submit(long m,long actor,Command c){
        if(c==null||c.type()==null||!Set.of("SUPPLIER_PAYMENT","SUPPLIER_REFUND","EXPENSE").contains(c.type())
            ||("EXPENSE".equals(c.type())?c.purchaseId()!=null:c.purchaseId()==null)||c.voucherNo()==null||!c.voucherNo().matches("[A-Za-z0-9._:-]{1,96}")
            ||c.amount()==null||c.amount().signum()<=0||c.amount().scale()>2||c.amount().compareTo(new BigDecimal("99999999999999.99"))>0
            ||c.occurredOn()==null||c.occurredOn().isAfter(LocalDate.now(ZoneId.of("Asia/Shanghai"))))bad("FINANCE_RECORD_INVALID","凭证参数无效");
        String reason=note(c.reason());
        return tx.execute(s->{
            merchant(m);
            RecordView existing=jdbc.query(RECORD+" WHERE merchant_id=? AND voucher_no=?",r->r.next()?record(r):null,m,c.voucherNo());
            if(existing!=null)return validateExistingVoucher(require(m,existing.id(),true),actor,c,reason);
            if(c.purchaseId()!=null){
                lockPurchase(m,c.purchaseId());
                // Same-purchase requests serialize on the purchase row. Recheck the voucher
                // after that lock so a retry returns the winning record before capacity checks.
                RecordView afterPurchaseLock=jdbc.query(RECORD+" WHERE merchant_id=? AND voucher_no=? FOR SHARE",
                        r->r.next()?record(r):null,m,c.voucherNo());
                if(afterPurchaseLock!=null)return validateExistingVoucher(afterPurchaseLock,actor,c,reason);
                validateCapacity(m,c.purchaseId(),c.type(),c.amount());
            }
            try{
                jdbc.update("INSERT INTO finance_record(merchant_id,record_type,purchase_id,voucher_no,amount,occurred_on,reason,created_by) VALUES(?,?,?,?,?,?,?,?)",m,c.type(),c.purchaseId(),c.voucherNo(),c.amount(),c.occurredOn(),reason,actor);
            }catch(DuplicateKeyException duplicateKey){
                RecordView raced=jdbc.query(RECORD+" WHERE merchant_id=? AND voucher_no=? FOR SHARE",
                        r->r.next()?record(r):null,m,c.voucherNo());
                if(raced==null)throw duplicateKey;
                return validateExistingVoucher(raced,actor,c,reason);
            }
            long id=Objects.requireNonNull(jdbc.queryForObject("SELECT LAST_INSERT_ID()",Long.class));
            log(m,actor,"SUBMIT",id);return require(m,id,false);
        });
    }
    private RecordView validateExistingVoucher(RecordView existing,long actor,Command c,String reason){
        if(existing.createdBy()==actor&&existing.type().equals(c.type())
                &&Objects.equals(existing.purchaseId(),c.purchaseId())
                &&existing.amount().compareTo(c.amount())==0
                &&existing.occurredOn().equals(c.occurredOn())&&existing.reason().equals(reason))
            return existing;
        bad("FINANCE_VOUCHER_DUPLICATE","凭证编号已被使用");
        return existing;
    }
    public RecordView review(long m,long id,long actor,boolean approve,String note){
        String n=note(note);
        return tx.execute(s->{
            merchant(m);RecordView r=require(m,id,true);
            if(r.createdBy()==actor)bad("FINANCE_SELF_REVIEW","凭证提交人与复核人不能相同");
            String result=approve?"APPROVED":"REJECTED";
            if(!"PENDING".equals(r.status())){if(result.equals(r.status())&&Objects.equals(r.reviewedBy(),actor)&&n.equals(r.reviewNote()))return r;bad("FINANCE_STATE","凭证已处理");}
            if(approve&&r.purchaseId()!=null){lockPurchase(m,r.purchaseId());validateCapacity(m,r.purchaseId(),r.type(),r.amount());}
            jdbc.update("UPDATE finance_record SET status=?,reviewed_by=?,review_note=?,reviewed_at=NOW(3) WHERE merchant_id=? AND id=?",result,actor,n,m,id);
            log(m,actor,approve?"APPROVE":"REJECT",id);return require(m,id,false);
        });
    }
    private void validateCapacity(long m,long id,String type,BigDecimal amount){
        Settlement a=jdbc.query(PURCHASE+" WHERE o.merchant_id=? AND o.id=?",r->r.next()?settlement(r):null,m,id);
        if(a==null)missing();
        BigDecimal max="SUPPLIER_PAYMENT".equals(type)?a.due():a.recoverable();
        if(amount.compareTo(max)>0)bad("FINANCE_CAPACITY","超过采购单当前待结算或应收回金额");
    }
    private void lockPurchase(long m,long id){
        String status=jdbc.query("SELECT status FROM purchase_order WHERE merchant_id=? AND id=? FOR UPDATE",r->r.next()?r.getString(1):null,m,id);
        if(status==null)missing();
        if(!Set.of("APPROVED","CLOSED").contains(status))bad("FINANCE_PURCHASE_STATE","采购单尚未通过审批");
    }
    // Purchase receipt/return approval also acquires the merchant lock first.
    private void merchant(long m){if(jdbc.query("SELECT id FROM sys_merchant WHERE id=? AND status=1 FOR SHARE",r->r.next()?r.getLong(1):null,m)==null)missing();}
    private RecordView require(long m,long id,boolean lock){RecordView r=jdbc.query(RECORD+" WHERE merchant_id=? AND id=?"+(lock?" FOR UPDATE":""),rs->rs.next()?record(rs):null,m,id);if(r==null)missing();return r;}
    private RecordView record(java.sql.ResultSet r)throws java.sql.SQLException{return new RecordView(r.getLong(1),r.getString(2),r.getObject(3,Long.class),r.getString(4),r.getBigDecimal(5),r.getObject(6,LocalDate.class),r.getString(7),r.getString(8),r.getLong(9),r.getObject(10,Long.class),r.getString(11),r.getObject(12,LocalDateTime.class));}
    private Settlement settlement(java.sql.ResultSet r)throws java.sql.SQLException{
        BigDecimal accrued=r.getBigDecimal(5),paid=r.getBigDecimal(6),refunded=r.getBigDecimal(7),balance=accrued.subtract(paid).add(refunded);
        return new Settlement(r.getLong(1),r.getString(2),r.getLong(3),r.getString(4),accrued,paid,refunded,balance.max(BigDecimal.ZERO),balance.negate().max(BigDecimal.ZERO));
    }
    private BigDecimal sum(String sql,Object... a){return Objects.requireNonNull(jdbc.queryForObject(sql,BigDecimal.class,a));}
    private long count(String sql,List<?> a){return Objects.requireNonNull(jdbc.queryForObject(sql,Long.class,a.toArray()));}
    private void paging(int p,int s){if(p<1||p>100000||s<1||s>100)bad("FINANCE_PAGE","分页无效");}
    private String note(String s){if(s==null||s.isBlank()||s.length()>255)bad("FINANCE_NOTE","请输入1至255字说明");return s.trim();}
    private void log(long m,long actor,String action,long id){logs.record(m,actor,"FINANCE",action,"FINANCE_RECORD",id,"外部凭证登记及复核",null,null);}
    private void bad(String code,String message){throw BusinessException.conflict(code,message);}
    private void missing(){throw BusinessException.notFound("FINANCE_NOT_FOUND","财务记录不存在");}
    public record Command(String type,Long purchaseId,String voucherNo,BigDecimal amount,LocalDate occurredOn,String reason){}
    public record RecordView(long id,String type,Long purchaseId,String voucherNo,BigDecimal amount,LocalDate occurredOn,String reason,String status,long createdBy,Long reviewedBy,String reviewNote,LocalDateTime createdAt){}
    public record Settlement(long purchaseId,String purchaseNo,long supplierId,String supplierName,BigDecimal accrued,BigDecimal paid,BigDecimal refunded,BigDecimal due,BigDecimal recoverable){}
    public record Overview(BigDecimal receipts,BigDecimal refunds,BigDecimal netReceipts,BigDecimal unconfirmedRefunds,BigDecimal purchaseAccrued,BigDecimal supplierPayments,BigDecimal supplierRefunds,BigDecimal expenses,BigDecimal due,BigDecimal recoverable,BigDecimal recordedNetCashFlow){}
    public record Page<T>(List<T> items,long total){}
}
