package com.jiejie.fahuo.app.service;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;

/** Physical stock movement valuation, called in the same transaction after stock and inventory_txn writes. */
final class InventoryCostAccounting {
    private static final BigDecimal ZERO=BigDecimal.ZERO.setScale(8);
    private InventoryCostAccounting(){}
    static void record(JdbcTemplate jdbc,long m,long warehouse,long sku,String reference,long referenceId,String type,long delta){
        if(delta==0)return;
        if(!TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("成本流水必须在库存事务内生成");
        long flow=Objects.requireNonNull(jdbc.queryForObject("""
            SELECT id FROM inventory_txn WHERE merchant_id=? AND warehouse_id=? AND sku_id=? AND reference_type=? AND reference_id=? AND txn_type=?
            """,Long.class,m,warehouse,sku,reference,referenceId,type));
        Balance b=WarehouseStockLocks.stock(jdbc,m,warehouse,sku,"on_hand_qty,cost_qty,cost_value",
            r->r.next()?new Balance(r.getLong(1),r.getObject(2,Long.class),r.getBigDecimal(3)):null);
        if(b==null)throw new IllegalStateException("库存成本记录缺失");
        long before=Math.subtractExact(b.qty(),delta);
        if(before<0)throw new IllegalStateException("库存成本数量异常");
        BigDecimal old=before==0?ZERO:Objects.equals(b.costQty(),before)?b.value():null;
        BigDecimal movement=null;String basis="UNKNOWN";
        if(delta<0&&"PURCHASE_RETURN".equals(type)){
            // V45-5 W10: goods returned to the supplier leave at the
            // purchase unit cost of that purchase line, not at the
            // warehouse weighted average (which mixes other batches and
            // drifts cost_value away from the purchase ledger).
            BigDecimal cost=jdbc.query("""
                SELECT i.unit_cost FROM purchase_movement p JOIN purchase_item i ON i.merchant_id=p.merchant_id AND i.order_id=p.order_id AND i.id=p.item_id
                WHERE p.merchant_id=? AND p.id=? AND i.sku_id=? AND p.movement_type='RETURN' AND p.quantity=?
                """,r->r.next()?r.getBigDecimal(1):null,m,referenceId,sku,-delta);
            if(cost!=null){movement=cost.multiply(BigDecimal.valueOf(delta)).setScale(8);basis="PURCHASE_COST";}
        }else if(delta<0){
            if(old!=null){
                movement=delta==-before?old.negate():old.multiply(BigDecimal.valueOf(delta)).divide(BigDecimal.valueOf(before),8,RoundingMode.HALF_UP);
                basis="WEIGHTED_AVERAGE";
            }
        }else if("PURCHASE_IN".equals(type)){
            BigDecimal cost=jdbc.query("""
                SELECT i.unit_cost FROM purchase_movement p JOIN purchase_item i ON i.merchant_id=p.merchant_id AND i.order_id=p.order_id AND i.id=p.item_id
                WHERE p.merchant_id=? AND p.id=? AND i.sku_id=? AND p.movement_type='RECEIVE' AND p.quantity=?
                """,r->r.next()?r.getBigDecimal(1):null,m,referenceId,sku,delta);
            if(cost!=null){movement=cost.multiply(BigDecimal.valueOf(delta)).setScale(8);basis="PURCHASE_COST";}
        }else if("TRANSFER_IN".equals(type)){
            movement=jdbc.query("""
                SELECT -c.cost_delta FROM inventory_cost_flow c JOIN inventory_txn t ON t.id=c.flow_id AND t.merchant_id=c.merchant_id
                WHERE t.merchant_id=? AND t.reference_type=? AND t.reference_id=? AND t.sku_id=? AND t.txn_type='TRANSFER_OUT' AND t.on_hand_delta=?
                """,r->r.next()?r.getBigDecimal(1):null,m,reference,referenceId,sku,-delta);
            if(movement!=null)basis="TRANSFER_COST";
        }else if("REFUND_RESTOCK".equals(type)){
            // V45-3/V45-5 W13: restore the original sale cost of the
            // warehouse deduction this stock came from, pro-rata by
            // quantity for partial returns. Repeated partial restocks
            // net against what earlier restocks of the same order already
            // restored, and the final restock takes the exact remainder,
            // so cumulative restored cost never exceeds (or falls short
            // of) the original sale cost through rounding.
            Long orderId="AFTERSALE_CASE".equals(reference)
                ?jdbc.query("SELECT order_id FROM aftersale_case WHERE merchant_id=? AND id=?",
                    r->r.next()?r.getLong(1):null,m,referenceId)
                :jdbc.query("SELECT order_id FROM refund_restock WHERE merchant_id=? AND id=?",
                    r->r.next()?r.getLong(1):null,m,referenceId);
            if(orderId!=null){
                Object[] deduct=jdbc.query("""
                    SELECT c.cost_delta,-t.on_hand_delta FROM inventory_txn t
                    JOIN inventory_cost_flow c ON c.flow_id=t.id AND c.merchant_id=t.merchant_id
                    WHERE t.merchant_id=? AND t.reference_type='SALES_ORDER' AND t.reference_id=?
                      AND t.txn_type='DEDUCT' AND t.warehouse_id=? AND t.sku_id=?
                    """,r->{
                        if(!r.next()||r.getBigDecimal(1)==null||r.getLong(2)<=0)return null;
                        return new Object[]{r.getBigDecimal(1).negate(),r.getLong(2)};
                    },m,orderId,warehouse,sku);
                if(deduct!=null){
                    BigDecimal original=(BigDecimal)deduct[0];long deducted=(Long)deduct[1];
                    Object[] prior=jdbc.query("""
                        SELECT COALESCE(SUM(t.on_hand_delta),0),SUM(c.cost_delta),COUNT(c.cost_delta),COUNT(*)
                        FROM inventory_txn t
                        LEFT JOIN inventory_cost_flow c ON c.flow_id=t.id AND c.merchant_id=t.merchant_id
                        WHERE t.merchant_id=? AND t.txn_type='REFUND_RESTOCK' AND t.warehouse_id=? AND t.sku_id=?
                          AND t.id<>?
                          AND ((t.reference_type='AFTERSALE_CASE' AND t.reference_id IN
                                (SELECT id FROM aftersale_case WHERE merchant_id=? AND order_id=?))
                            OR (t.reference_type='REFUND_RESTOCK' AND t.reference_id IN
                                (SELECT id FROM refund_restock WHERE merchant_id=? AND order_id=?)))
                        """,r->r.next()?new Object[]{r.getLong(1),r.getBigDecimal(2),r.getLong(3),r.getLong(4)}:null,
                        m,warehouse,sku,flow,m,orderId,m,orderId);
                    long priorQty=prior==null?0:(Long)prior[0];
                    if(prior!=null&&(Long)prior[3]>(Long)prior[2]){
                        movement=null; // an earlier restock cost is unknown
                    }else{
                        BigDecimal priorCost=prior==null||prior[1]==null?ZERO:(BigDecimal)prior[1];
                        movement=priorQty+delta>=deducted
                            ?original.subtract(priorCost)
                            :original.multiply(BigDecimal.valueOf(delta))
                                .divide(BigDecimal.valueOf(deducted),8,RoundingMode.HALF_UP);
                        if(movement.signum()<0)movement=null;
                        else basis="ORIGINAL_SALE_COST";
                    }
                }
            }
        }
        BigDecimal next=b.qty()==0?ZERO:old==null||movement==null?null:old.add(movement);
        // A known movement larger than the known balance (e.g. purchase
        // return at purchase cost after cheaper batches diluted the
        // average) must not drive cost_value negative or fail the stock
        // transaction: the remaining cost becomes unknown until a cost
        // adjustment revalues it.
        if(next!=null&&next.signum()<0)next=null;
        jdbc.update("""
            UPDATE inventory SET cost_qty=?,cost_value=?,cost_revision=cost_revision+1 WHERE merchant_id=? AND warehouse_id=? AND sku_id=?
            """,b.qty(),next,m,warehouse,sku);
        jdbc.update("""
            INSERT INTO inventory_cost_flow(flow_id,merchant_id,quantity_before,quantity_after,cost_before,cost_delta,cost_after,basis)
            VALUES(?,?,?,?,?,?,?,?)
            """,flow,m,before,b.qty(),old,movement,next,basis);
    }
    private record Balance(long qty,Long costQty,BigDecimal value){}
}
