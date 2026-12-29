package com.jiejie.fahuo.app.service;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.system.service.OperationLogService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.math.*;
import java.time.*;
import java.util.*;

@Service
public class AdminCostService {
    private final JdbcTemplate jdbc;private final TransactionTemplate tx;private final OperationLogService logs;
    public AdminCostService(JdbcTemplate jdbc,PlatformTransactionManager manager,OperationLogService logs){this.jdbc=jdbc;this.tx=new TransactionTemplate(manager);this.logs=logs;}
    private static final String INV="""
        SELECT i.id,i.warehouse_id,i.sku_id,i.on_hand_qty,i.cost_revision,
        CASE WHEN i.on_hand_qty=0 THEN CAST(0 AS DECIMAL(30,8)) WHEN i.cost_qty=i.on_hand_qty THEN i.cost_value ELSE NULL END AS cost,
        w.warehouse_name,s.sku_code FROM inventory i JOIN warehouse w ON w.merchant_id=i.merchant_id AND w.id=i.warehouse_id
        JOIN product_sku s ON s.merchant_id=i.merchant_id AND s.id=i.sku_id
        """;
    private static final String ADJ="SELECT id,inventory_id,expected_qty,expected_revision,previous_value,new_value,reason,status,created_by,reviewed_by,review_note,created_at FROM inventory_cost_adjustment";
    public Page<Stock> stocks(long m,Long warehouse,Long sku,boolean unknown,int page,int size){
        page(page,size);List<Object>a=new ArrayList<>();a.add(m);String where=" WHERE i.merchant_id=?";
        if(warehouse!=null){where+=" AND i.warehouse_id=?";a.add(warehouse);}
        if(sku!=null){where+=" AND i.sku_id=?";a.add(sku);}
        if(unknown)where+=" AND i.on_hand_qty>0 AND (i.cost_qty IS NULL OR i.cost_qty<>i.on_hand_qty OR i.cost_value IS NULL)";
        long total=count("SELECT COUNT(*) FROM inventory i"+where,a);a.add(size);a.add((long)(page-1)*size);
        return new Page<>(jdbc.query(INV+where+" ORDER BY i.id DESC LIMIT ? OFFSET ?",(r,n)->stock(r),a.toArray()),total);
    }
    public Page<Adjustment> adjustments(long m,String status,int page,int size){
        page(page,size);List<Object>a=new ArrayList<>();a.add(m);String where=" WHERE merchant_id=?";
        if(status!=null&&!status.isBlank()){if(!Set.of("PENDING","APPROVED","REJECTED").contains(status))bad("COST_STATUS","状态无效");where+=" AND status=?";a.add(status);}
        long total=count("SELECT COUNT(*) FROM inventory_cost_adjustment"+where,a);a.add(size);a.add((long)(page-1)*size);
        return new Page<>(jdbc.query(ADJ+where+" ORDER BY id DESC LIMIT ? OFFSET ?",(r,n)->adjustment(r),a.toArray()),total);
    }
    public Page<Flow> flows(long m,long inventoryId,int page,int size){
        page(page,size);
        Stock inv=jdbc.query(INV+" WHERE i.merchant_id=? AND i.id=?",r->r.next()?stock(r):null,m,inventoryId);if(inv==null)missing();
        String q=" FROM inventory_txn t LEFT JOIN inventory_cost_flow c ON c.flow_id=t.id AND c.merchant_id=t.merchant_id WHERE t.merchant_id=? AND t.warehouse_id=? AND t.sku_id=? AND t.on_hand_delta<>0";
        long total=count("SELECT COUNT(*)"+q,List.of(m,inv.warehouseId(),inv.skuId()));
        return new Page<>(jdbc.query("SELECT t.id,t.txn_type,t.on_hand_delta,c.cost_before,c.cost_delta,c.cost_after,c.basis,t.created_at"+q+" ORDER BY t.id DESC LIMIT ? OFFSET ?",(r,n)->new Flow(r.getLong(1),r.getString(2),r.getLong(3),r.getBigDecimal(4),r.getBigDecimal(5),r.getBigDecimal(6),r.getString(7),r.getObject(8,LocalDateTime.class)),m,inv.warehouseId(),inv.skuId(),size,(long)(page-1)*size),total);
    }
    public Adjustment submit(long m,long actor,Command c){
        if(c==null||c.inventoryId()==null||c.requestKey()==null||!c.requestKey().matches("[A-Za-z0-9_-]{16,64}")||c.totalValue()==null||c.totalValue().signum()<0||c.totalValue().scale()>8||c.totalValue().compareTo(new BigDecimal("9999999999999999999999.99999999"))>0)bad("COST_INVALID","成本调整参数无效");
        String reason=note(c.reason());
        return tx.execute(s->{
            Stock inv=lockStock(m,c.inventoryId());
            Adjustment prior=jdbc.query(ADJ+" WHERE merchant_id=? AND request_key=? FOR UPDATE",r->r.next()?adjustment(r):null,m,c.requestKey());
            if(prior!=null){if(prior.inventoryId()==inv.id()&&prior.createdBy()==actor&&prior.newValue().compareTo(c.totalValue())==0&&prior.reason().equals(reason))return prior;bad("COST_KEY","请求编号冲突");}
            if(inv.quantity()==0&&c.totalValue().signum()!=0)bad("COST_ZERO_STOCK","零库存总成本必须为零");
            jdbc.update("INSERT INTO inventory_cost_adjustment(merchant_id,inventory_id,request_key,expected_qty,expected_revision,previous_value,new_value,reason,created_by) VALUES(?,?,?,?,?,?,?,?,?)",m,inv.id(),c.requestKey(),inv.quantity(),inv.revision(),inv.value(),c.totalValue(),reason,actor);
            long id=Objects.requireNonNull(jdbc.queryForObject("SELECT LAST_INSERT_ID()",Long.class));log(m,actor,"COST_SUBMIT",id);return require(m,id,false);
        });
    }
    public Adjustment review(long m,long id,long actor,boolean approve,String note){
        return review(m,id,actor,approve,note,false);
    }
    public Adjustment review(long m,long id,long actor,boolean approve,String note,boolean allowSelfReview){
        String n=note(note);
        return tx.execute(s->{
            Adjustment before=require(m,id,false);Stock inv=lockStock(m,before.inventoryId());Adjustment a=require(m,id,true);
            if(a.createdBy()==actor&&!allowSelfReview)
                throw BusinessException.forbidden("COST_SELF_REVIEW","当前账号不能审批自己提交的成本调整");
            String state=approve?"APPROVED":"REJECTED";
            if(!"PENDING".equals(a.status())){if(state.equals(a.status())&&Objects.equals(a.reviewedBy(),actor)&&n.equals(a.reviewNote()))return a;bad("COST_STATE","调整已处理");}
            if(approve){
                if(inv.quantity()!=a.expectedQty()||inv.revision()!=a.expectedRevision()||!same(inv.value(),a.previousValue()))bad("COST_STALE","库存或成本已变化，请重新核实提交");
                jdbc.update("UPDATE inventory SET cost_qty=on_hand_qty,cost_value=?,cost_revision=cost_revision+1 WHERE merchant_id=? AND id=?",a.newValue(),m,inv.id());
            }
            jdbc.update("UPDATE inventory_cost_adjustment SET status=?,reviewed_by=?,review_note=?,reviewed_at=NOW(3) WHERE merchant_id=? AND id=?",state,actor,n,m,id);
            log(m,actor,approve?"COST_APPROVE":"COST_REJECT",id);return require(m,id,false);
        });
    }
    private static final String COHORT="""
        SELECT o.id,o.order_no,o.order_status,o.fulfillment_status,o.paid_at,o.payable_amount,o.paid_amount,o.payment_review_reason,
        COALESCE((SELECT SUM(r.amount) FROM payment_refund r JOIN payment_transaction p ON p.merchant_id=r.merchant_id AND p.id=r.payment_id WHERE p.merchant_id=o.merchant_id AND p.order_id=o.id AND r.status='SUCCESS'),0)
        +COALESCE((SELECT SUM(sr.amount) FROM share_payment_refund sr JOIN share_order so ON so.merchant_id=sr.merchant_id AND so.id=sr.share_order_id WHERE so.merchant_id=o.merchant_id AND so.sales_order_id=o.id AND sr.status='SUCCESS' AND sr.refund_type='AFTERSALE'),0) AS refunded,
        (SELECT COALESCE(SUM(i.quantity),0) FROM sales_order_item i WHERE i.merchant_id=o.merchant_id AND i.order_id=o.id) AS item_qty,
        (SELECT COALESCE(SUM(-t.on_hand_delta),0) FROM inventory_txn t WHERE t.merchant_id=o.merchant_id AND t.reference_type='SALES_ORDER' AND t.reference_id=o.id AND t.txn_type='DEDUCT') AS deducted_qty,
        (SELECT COUNT(*) FROM inventory_txn t LEFT JOIN inventory_cost_flow c ON c.merchant_id=t.merchant_id AND c.flow_id=t.id WHERE t.merchant_id=o.merchant_id AND t.reference_type='SALES_ORDER' AND t.reference_id=o.id AND t.txn_type='DEDUCT' AND (c.cost_delta IS NULL OR t.on_hand_delta>=0 OR c.cost_delta>0)) AS unknown_count,
        (SELECT SUM(-c.cost_delta) FROM inventory_txn t JOIN inventory_cost_flow c ON c.merchant_id=t.merchant_id AND c.flow_id=t.id WHERE t.merchant_id=o.merchant_id AND t.reference_type='SALES_ORDER' AND t.reference_id=o.id AND t.txn_type='DEDUCT') AS sale_cost,
        (SELECT COUNT(*) FROM inventory_txn t WHERE t.merchant_id=o.merchant_id AND t.txn_type='REFUND_RESTOCK'
          AND ((t.reference_type='REFUND_RESTOCK' AND t.reference_id IN (SELECT r.id FROM refund_restock r WHERE r.merchant_id=o.merchant_id AND r.order_id=o.id AND r.status='APPROVED'))
            OR (t.reference_type='AFTERSALE_CASE' AND t.reference_id IN (SELECT ac.id FROM aftersale_case ac WHERE ac.merchant_id=o.merchant_id AND ac.order_id=o.id)))) AS restored,
        (SELECT SUM(c.cost_delta) FROM inventory_txn t JOIN inventory_cost_flow c ON c.merchant_id=t.merchant_id AND c.flow_id=t.id
          WHERE t.merchant_id=o.merchant_id AND t.txn_type='REFUND_RESTOCK'
          AND ((t.reference_type='REFUND_RESTOCK' AND t.reference_id IN (SELECT r.id FROM refund_restock r WHERE r.merchant_id=o.merchant_id AND r.order_id=o.id AND r.status='APPROVED'))
            OR (t.reference_type='AFTERSALE_CASE' AND t.reference_id IN (SELECT ac.id FROM aftersale_case ac WHERE ac.merchant_id=o.merchant_id AND ac.order_id=o.id)))) AS restored_cost,
        (SELECT COALESCE(SUM(t.on_hand_delta),0) FROM inventory_txn t
          WHERE t.merchant_id=o.merchant_id AND t.txn_type='REFUND_RESTOCK'
          AND ((t.reference_type='REFUND_RESTOCK' AND t.reference_id IN (SELECT r.id FROM refund_restock r WHERE r.merchant_id=o.merchant_id AND r.order_id=o.id AND r.status='APPROVED'))
            OR (t.reference_type='AFTERSALE_CASE' AND t.reference_id IN (SELECT ac.id FROM aftersale_case ac WHERE ac.merchant_id=o.merchant_id AND ac.order_id=o.id)))) AS restored_qty,
        (SELECT COUNT(*) FROM inventory_txn t LEFT JOIN inventory_cost_flow c ON c.merchant_id=t.merchant_id AND c.flow_id=t.id
          WHERE t.merchant_id=o.merchant_id AND t.txn_type='REFUND_RESTOCK'
          AND ((t.reference_type='REFUND_RESTOCK' AND t.reference_id IN (SELECT r.id FROM refund_restock r WHERE r.merchant_id=o.merchant_id AND r.order_id=o.id AND r.status='APPROVED'))
            OR (t.reference_type='AFTERSALE_CASE' AND t.reference_id IN (SELECT ac.id FROM aftersale_case ac WHERE ac.merchant_id=o.merchant_id AND ac.order_id=o.id)))
          AND (c.cost_delta IS NULL OR c.cost_delta<0)) AS restored_unknown
        FROM sales_order o WHERE o.merchant_id=? AND o.paid_at>=? AND o.paid_at<? AND o.payment_status='PAID'
        """;
    public Page<OrderCost> orders(long m,LocalDate from,LocalDate to,int page,int size){
        dates(from,to);page(page,size);long total=Objects.requireNonNull(jdbc.queryForObject("SELECT COUNT(*) FROM sales_order WHERE merchant_id=? AND paid_at>=? AND paid_at<? AND payment_status='PAID'",Long.class,m,from.atStartOfDay(),to.plusDays(1).atStartOfDay()));
        return new Page<>(jdbc.query(COHORT+" ORDER BY o.paid_at DESC,o.id DESC LIMIT ? OFFSET ?",(r,n)->order(r),m,from.atStartOfDay(),to.plusDays(1).atStartOfDay(),size,(long)(page-1)*size),total);
    }
    public Report report(long m,LocalDate from,LocalDate to){
        dates(from,to);return tx.execute(s->{
            var totals=new Totals();
            jdbc.query(COHORT,(org.springframework.jdbc.core.RowCallbackHandler)r->{OrderCost o=order(r);totals.count++;totals.received=totals.received.add(o.paid());totals.refunds=totals.refunds.add(o.refunded());
                if(o.contribution()==null){totals.excluded++;return;}
                totals.known++;totals.knownNet=totals.knownNet.add(o.paid().subtract(o.refunded()));totals.netCost=totals.netCost.add(o.netCost());totals.contribution=totals.contribution.add(o.contribution());
            },m,from.atStartOfDay(),to.plusDays(1).atStartOfDay());
            BigDecimal expenses=jdbc.queryForObject("SELECT COALESCE(SUM(amount),0) FROM finance_record WHERE merchant_id=? AND record_type='EXPENSE' AND status='APPROVED' AND occurred_on BETWEEN ? AND ?",BigDecimal.class,m,from,to);
            return new Report(totals.count,totals.known,totals.excluded,totals.received,totals.refunds,totals.knownNet,totals.netCost,totals.contribution,expenses);
        });
    }
    private OrderCost order(java.sql.ResultSet r)throws java.sql.SQLException{
        BigDecimal paid=r.getBigDecimal("paid_amount"),payable=r.getBigDecimal("payable_amount"),refund=r.getBigDecimal("refunded"),sale=r.getBigDecimal("sale_cost"),restored=r.getBigDecimal("restored_cost");
        String status=r.getString("order_status"),reason=null;long qty=r.getLong("item_qty");
        if(!Set.of("PAID","SHIPPED","REFUNDED","COMPLETED").contains(status)||r.getString("payment_review_reason")!=null||paid.compareTo(payable)!=0||refund.compareTo(paid)>0)reason="PAYMENT_REVIEW";
        else if(qty<=0||qty!=r.getLong("deducted_qty")||r.getLong("unknown_count")!=0||sale==null)reason="MISSING_COST";
        // V45-5 W13: partial returns restore part of the sale cost; the
        // order stays in the report with netCost reduced by what came
        // back. Only inconsistent restoration (more than deducted, more
        // than the sale cost, or unknown restock cost) excludes it.
        else if(r.getLong("restored")>0&&(r.getLong("restored_qty")<=0||r.getLong("restored_qty")>qty||r.getLong("restored_unknown")!=0||restored==null||restored.signum()<0||restored.compareTo(sale)>0))reason="RESTORE_COST_UNKNOWN";
        BigDecimal netCost=reason==null?sale.subtract(restored==null?BigDecimal.ZERO:restored):null;
        return new OrderCost(r.getLong("id"),r.getString("order_no"),status,r.getString("fulfillment_status"),r.getObject("paid_at",LocalDateTime.class),paid,refund,reason==null?sale:null,reason==null?(restored==null?BigDecimal.ZERO:restored):null,netCost,netCost==null?null:paid.subtract(refund).subtract(netCost),reason);
    }
    private Stock lockStock(long m,long id){Stock v=jdbc.query(INV+" WHERE i.merchant_id=? AND i.id=? FOR UPDATE",r->r.next()?stock(r):null,m,id);if(v==null)missing();return v;}
    private Stock stock(java.sql.ResultSet r)throws java.sql.SQLException{long q=r.getLong(4);BigDecimal v=r.getBigDecimal(6);return new Stock(r.getLong(1),r.getLong(2),r.getLong(3),q,r.getLong(5),v,q==0||v==null?null:v.divide(BigDecimal.valueOf(q),8,RoundingMode.HALF_UP),r.getString(7),r.getString(8));}
    private Adjustment require(long m,long id,boolean lock){Adjustment a=jdbc.query(ADJ+" WHERE merchant_id=? AND id=?"+(lock?" FOR UPDATE":""),r->r.next()?adjustment(r):null,m,id);if(a==null)missing();return a;}
    private Adjustment adjustment(java.sql.ResultSet r)throws java.sql.SQLException{return new Adjustment(r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4),r.getBigDecimal(5),r.getBigDecimal(6),r.getString(7),r.getString(8),r.getLong(9),r.getObject(10,Long.class),r.getString(11),r.getObject(12,LocalDateTime.class));}
    private boolean same(BigDecimal a,BigDecimal b){return a==null?b==null:b!=null&&a.compareTo(b)==0;}
    private void dates(LocalDate from,LocalDate to){if(from==null||to==null||from.isBefore(LocalDate.of(2000,1,1))||to.isAfter(LocalDate.now(ZoneId.of("Asia/Shanghai")))||to.isBefore(from)||java.time.temporal.ChronoUnit.DAYS.between(from,to)>365)bad("COST_DATES","请输入不超过366天的有效日期范围");}
    private void page(int p,int s){if(p<1||p>100000||s<1||s>100)bad("COST_PAGE","分页无效");}
    private long count(String sql,List<Object>a){return Objects.requireNonNull(jdbc.queryForObject(sql,Long.class,a.toArray()));}
    private String note(String s){if(s==null||s.isBlank()||s.length()>255)bad("COST_NOTE","请填写1至255字成本凭证说明");return s.trim();}
    private void log(long m,long a,String action,long id){logs.record(m,a,"COST",action,"COST_ADJUSTMENT",id,"库存成本复核",null,null);}
    private void bad(String c,String s){throw BusinessException.conflict(c,s);}
    private void missing(){throw BusinessException.notFound("COST_NOT_FOUND","库存成本记录不存在");}
    private static class Totals{long count,known,excluded;BigDecimal received=BigDecimal.ZERO,refunds=BigDecimal.ZERO,knownNet=BigDecimal.ZERO,netCost=BigDecimal.ZERO,contribution=BigDecimal.ZERO;}
    public record Stock(long id,long warehouseId,long skuId,long quantity,long revision,BigDecimal value,BigDecimal averageCost,String warehouseName,String skuCode){}
    public record Command(Long inventoryId,String requestKey,BigDecimal totalValue,String reason){}
    public record Adjustment(long id,long inventoryId,long expectedQty,long expectedRevision,BigDecimal previousValue,BigDecimal newValue,String reason,String status,long createdBy,Long reviewedBy,String reviewNote,LocalDateTime createdAt){}
    public record Flow(long id,String type,long quantityDelta,BigDecimal before,BigDecimal delta,BigDecimal after,String basis,LocalDateTime createdAt){}
    public record OrderCost(long id,String orderNo,String orderStatus,String fulfillmentStatus,LocalDateTime paidAt,BigDecimal paid,BigDecimal refunded,BigDecimal saleCost,BigDecimal restoredCost,BigDecimal netCost,BigDecimal contribution,String excludedReason){}
    public record Report(long orders,long knownOrders,long excludedOrders,BigDecimal paid,BigDecimal refunded,BigDecimal knownNetReceipts,BigDecimal knownNetCost,BigDecimal knownContribution,BigDecimal periodRecordedExpenses){}
    public record Page<T>(List<T> items,long total){}
}
