package com.jiejie.fahuo.app.service;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.system.service.OperationLogService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.stereotype.Service;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.zip.*;

@Service
public class AdminAnalyticsService {
    private final JdbcTemplate jdbc;private final TransactionTemplate tx;private final OperationLogService logs;
    public AdminAnalyticsService(JdbcTemplate jdbc,PlatformTransactionManager manager,OperationLogService logs){
        this.jdbc=jdbc;this.tx=new TransactionTemplate(manager);this.tx.setReadOnly(true);this.logs=logs;
    }
    // Only normal, singly settled orders, including subsequent refunds. Do not attribute abnormal receipts to merchandise.
    // Share-converted orders settle through share_payment_transaction instead:
    // the approved total (amount+freight) is the sales order payable, the
    // consumer prepaid at least that (any excess came back as a price-diff
    // refund, a shortfall was topped up), and no normal payment exists.
    private static final String NORMAL="""
        o.payment_status='PAID' AND o.order_status IN ('PAID','SHIPPED','REFUNDED','COMPLETED')
        AND o.payment_review_reason IS NULL AND o.paid_amount=o.payable_amount AND o.payable_amount>0
        AND ((SELECT COUNT(*) FROM payment_transaction p WHERE p.merchant_id=o.merchant_id AND p.order_id=o.id AND p.status='SUCCESS')=1
            AND EXISTS(SELECT 1 FROM payment_transaction p WHERE p.merchant_id=o.merchant_id AND p.order_id=o.id AND p.status='SUCCESS' AND p.amount=o.payable_amount AND p.currency='CNY')
          OR EXISTS(SELECT 1 FROM share_order so WHERE so.merchant_id=o.merchant_id AND so.sales_order_id=o.id AND so.status='PAID'
            AND so.amount_approved+so.freight=o.payable_amount AND so.paid_amount>=o.payable_amount
            AND NOT EXISTS(SELECT 1 FROM payment_transaction p WHERE p.merchant_id=o.merchant_id AND p.order_id=o.id AND p.status='SUCCESS')))
        """;
    private static final String WINDOW=" o.merchant_id=? AND o.paid_at>=? AND o.paid_at<? AND "+NORMAL;
    private static final String REFUND="""
        COALESCE((SELECT SUM(r.amount) FROM payment_refund r JOIN payment_transaction p ON p.merchant_id=r.merchant_id AND p.id=r.payment_id
            WHERE p.merchant_id=o.merchant_id AND p.order_id=o.id AND r.status='SUCCESS'),0)
        +COALESCE((SELECT SUM(sr.amount) FROM share_payment_refund sr JOIN share_order so ON so.merchant_id=sr.merchant_id AND so.id=sr.share_order_id
            WHERE so.merchant_id=o.merchant_id AND so.sales_order_id=o.id AND sr.status='SUCCESS' AND sr.refund_type='AFTERSALE'),0)
        """;
    private LocalDateTime now(){return LocalDateTime.now(ZoneId.of("Asia/Shanghai"));}
    private void dates(LocalDate from,LocalDate to){
        if(from==null||to==null||from.isBefore(LocalDate.of(2000,1,1))||to.isAfter(now().toLocalDate())||to.isBefore(from)||java.time.temporal.ChronoUnit.DAYS.between(from,to)>365)
            throw BusinessException.badRequest("ANALYTICS_DATES","日期范围须有效且不超过366天");
    }
    public Dashboard dashboard(long m,LocalDate from,LocalDate to){
        dates(from,to);return tx.execute(s->{
            Object[] a={m,from.atStartOfDay(),to.plusDays(1).atStartOfDay()};
            List<Day> daily=days(m,from,to);
            long created=0,paidCreated=0,normalPaid=0,transactions=0,shipped=0,refundedOrders=0;
            BigDecimal receipts=BigDecimal.ZERO,orderPaid=BigDecimal.ZERO,refunds=BigDecimal.ZERO,received=BigDecimal.ZERO,returned=BigDecimal.ZERO;
            for(Day d:daily){created+=d.created();paidCreated+=d.paidCreated();normalPaid+=d.normalPaid();refundedOrders+=d.refundedOrders();transactions+=d.successTransactions();shipped+=d.shipped();receipts=receipts.add(d.receipts());orderPaid=orderPaid.add(d.orderPaid());refunds=refunds.add(d.cohortRefunds());received=received.add(d.purchaseReceived());returned=returned.add(d.purchaseReturned());}
            CustomerStats customers=jdbc.query("""
                SELECT COUNT(*),COALESCE(SUM(CASE WHEN n>=2 THEN 1 ELSE 0 END),0) FROM
                (SELECT o.customer_id,COUNT(*) n FROM sales_order o WHERE
                """+WINDOW+" GROUP BY o.customer_id) x",r->{r.next();return new CustomerStats(r.getLong(1),r.getLong(2));},a);
            ShippingStats shipping=jdbc.query("""
                SELECT COUNT(*),AVG(TIMESTAMPDIFF(SECOND,o.paid_at,t.shipped_at))/3600.0
                FROM shipping_task t JOIN sales_order o ON o.merchant_id=t.merchant_id AND o.id=t.order_id
                WHERE t.merchant_id=? AND t.shipped_at>=? AND t.shipped_at<? AND t.status='SHIPPED' AND o.paid_at IS NOT NULL AND t.shipped_at>=o.paid_at
                """,r->{r.next();return new ShippingStats(r.getLong(1),r.getBigDecimal(2));},a);
            long waiting=count("SELECT COUNT(*) FROM sales_order o WHERE o.merchant_id=? AND o.order_status='PAID' AND o.payment_status='PAID' AND o.fulfillment_status IN ('UNFULFILLED','PACKED')",m);
            // V6-07: blocked must mirror the shipment guard
            // (OrderFulfillmentTaskGenerator.refundBlockReason): any normal
            // refund row, or a share AFTERSALE refund with superseded=0 in
            // any status (CLOSED included). The old status<>'CLOSED' clause
            // missed live CLOSED share refunds and counted superseded rows
            // the guard ignores.
            long blocked=count("SELECT COUNT(*) FROM sales_order o WHERE o.merchant_id=? AND o.order_status='PAID' AND o.fulfillment_status IN ('UNFULFILLED','PACKED') AND (EXISTS(SELECT 1 FROM aftersale_case c WHERE c.merchant_id=o.merchant_id AND c.order_id=o.id AND c.active_order_id IS NOT NULL) OR EXISTS(SELECT 1 FROM payment_refund r JOIN payment_transaction p ON p.merchant_id=r.merchant_id AND p.id=r.payment_id WHERE p.merchant_id=o.merchant_id AND p.order_id=o.id) OR EXISTS(SELECT 1 FROM share_payment_refund sr JOIN share_order so ON so.merchant_id=sr.merchant_id AND so.id=sr.share_order_id WHERE so.merchant_id=o.merchant_id AND so.sales_order_id=o.id AND sr.refund_type='AFTERSALE' AND sr.superseded=0))",m);
            InventoryStats stock=jdbc.query("""
                SELECT COUNT(*),COALESCE(SUM(i.on_hand_qty),0),COALESCE(SUM(i.reserved_qty),0),
                COALESCE(SUM(CASE WHEN i.warning_qty IS NOT NULL AND i.on_hand_qty-i.reserved_qty<=i.warning_qty THEN 1 ELSE 0 END),0),
                COALESCE(SUM(CASE WHEN i.on_hand_qty>0 AND (i.cost_qty IS NULL OR i.cost_qty<>i.on_hand_qty OR i.cost_value IS NULL) THEN 1 ELSE 0 END),0)
                FROM inventory i JOIN warehouse w ON w.merchant_id=i.merchant_id AND w.id=i.warehouse_id AND w.status=1 WHERE i.merchant_id=?
                """,r->{r.next();return new InventoryStats(r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4),r.getLong(5));},m);
            long inactiveStock=count("""
                SELECT COUNT(*) FROM inventory i JOIN warehouse w ON w.merchant_id=i.merchant_id AND w.id=i.warehouse_id AND w.status=1
                WHERE i.merchant_id=? AND i.on_hand_qty>0 AND NOT EXISTS(
                    SELECT 1 FROM sales_order_item si JOIN sales_order o ON o.merchant_id=si.merchant_id AND o.id=si.order_id
                    WHERE si.merchant_id=i.merchant_id AND si.sku_id=i.sku_id AND o.warehouse_id=i.warehouse_id AND o.paid_at>=? AND o.paid_at<? AND
                """+NORMAL+")",a);
            // V6-24: same population as finance unconfirmedRefunds; mock
            // share refunds never count as pending real money.
            long pendingRefunds=count("SELECT COUNT(*) FROM payment_refund WHERE merchant_id=? AND status IN ('CREATING','UNKNOWN','PROCESSING','ABNORMAL') AND superseded=0",m)
                +count("SELECT COUNT(*) FROM share_payment_refund r JOIN share_payment_transaction p ON p.id=r.share_payment_id AND p.merchant_id=r.merchant_id WHERE r.merchant_id=? AND r.status IN ('PENDING','PROCESSING','ABNORMAL') AND r.superseded=0 AND p.payment_channel<>'MOCK'",m);
            long paymentReview=count("SELECT COUNT(*) FROM sales_order WHERE merchant_id=? AND order_status='PAYMENT_REVIEW'",m);
            return new Dashboard(from,to,now(),daily,created,paidCreated,normalPaid,transactions,receipts,orderPaid,refunds,refundedOrders,shipped,shipping,customers,stock,inactiveStock,waiting,blocked,pendingRefunds,paymentReview,received,returned);
        });
    }
    private List<Day> days(long m,LocalDate from,LocalDate to){
        TreeMap<LocalDate,MutableDay> rows=new TreeMap<>();
        for(LocalDate d=from;!d.isAfter(to);d=d.plusDays(1))rows.put(d,new MutableDay());
        Object[] a={m,from.atStartOfDay(),to.plusDays(1).atStartOfDay()};
        jdbc.query("""
            SELECT DATE(created_at) day,COUNT(*),COALESCE(SUM(CASE WHEN payment_status='PAID' THEN 1 ELSE 0 END),0)
            FROM sales_order WHERE merchant_id=? AND created_at>=? AND created_at<? GROUP BY DATE(created_at)
            """,(org.springframework.jdbc.core.RowCallbackHandler)r->{var d=rows.get(r.getObject(1,LocalDate.class));d.created=r.getLong(2);d.paidCreated=r.getLong(3);},a);
        jdbc.query("SELECT DATE(o.paid_at),COUNT(*),SUM(o.paid_amount),SUM("+REFUND+"),SUM(CASE WHEN "+REFUND+">0 THEN 1 ELSE 0 END) FROM sales_order o WHERE "+WINDOW+" GROUP BY DATE(o.paid_at)",
            (org.springframework.jdbc.core.RowCallbackHandler)r->{var d=rows.get(r.getObject(1,LocalDate.class));d.normalPaid=r.getLong(2);d.orderPaid=r.getBigDecimal(3);d.refunds=r.getBigDecimal(4);d.refundedOrders=r.getLong(5);},a);
        // Cash receipts span both payment tables; mock share payments are not cash.
        jdbc.query("""
            SELECT day,COUNT(*),SUM(amount) FROM (
                SELECT DATE(success_time) AS day,amount FROM payment_transaction
                WHERE merchant_id=? AND status='SUCCESS' AND success_time>=? AND success_time<?
                UNION ALL
                SELECT DATE(success_time),amount FROM share_payment_transaction
                WHERE merchant_id=? AND status='SUCCESS' AND payment_channel='WECHAT' AND success_time>=? AND success_time<?
            ) cash GROUP BY day
            """,
            (org.springframework.jdbc.core.RowCallbackHandler)r->{var d=rows.get(r.getObject(1,LocalDate.class));d.transactions=r.getLong(2);d.receipts=r.getBigDecimal(3);},
            m,from.atStartOfDay(),to.plusDays(1).atStartOfDay(),m,from.atStartOfDay(),to.plusDays(1).atStartOfDay());
        jdbc.query("SELECT DATE(shipped_at),COUNT(*) FROM shipping_task WHERE merchant_id=? AND status='SHIPPED' AND shipped_at>=? AND shipped_at<? GROUP BY DATE(shipped_at)",
            (org.springframework.jdbc.core.RowCallbackHandler)r->rows.get(r.getObject(1,LocalDate.class)).shipped=r.getLong(2),a);
        jdbc.query("""
            SELECT DATE(p.reviewed_at),SUM(CASE WHEN p.movement_type='RECEIVE' THEN p.quantity*i.unit_cost ELSE 0 END),
                SUM(CASE WHEN p.movement_type='RETURN' THEN p.quantity*i.unit_cost ELSE 0 END)
            FROM purchase_movement p JOIN purchase_item i ON i.merchant_id=p.merchant_id AND i.order_id=p.order_id AND i.id=p.item_id
            WHERE p.merchant_id=? AND p.status='APPROVED' AND p.reviewed_at>=? AND p.reviewed_at<? GROUP BY DATE(p.reviewed_at)
            """,(org.springframework.jdbc.core.RowCallbackHandler)r->{var d=rows.get(r.getObject(1,LocalDate.class));d.received=r.getBigDecimal(2);d.returned=r.getBigDecimal(3);},a);
        return rows.entrySet().stream().map(e->{var d=e.getValue();return new Day(e.getKey(),d.created,d.paidCreated,d.normalPaid,d.transactions,d.receipts,d.orderPaid,d.refunds,d.refundedOrders,d.shipped,d.received,d.returned);}).toList();
    }
    public Rankings rankings(long m,LocalDate from,LocalDate to){
        dates(from,to);return tx.execute(s->{
            Object[] a={m,from.atStartOfDay(),to.plusDays(1).atStartOfDay()};
            String join=" FROM sales_order_item i JOIN sales_order o ON o.merchant_id=i.merchant_id AND o.id=i.order_id WHERE "+WINDOW;
            var products=jdbc.query("SELECT i.product_id,MAX(i.product_name_snapshot),SUM(i.quantity),SUM(i.line_amount),COUNT(DISTINCT i.order_id)"+join+" GROUP BY i.product_id ORDER BY SUM(i.line_amount) DESC,i.product_id LIMIT 20",(r,n)->new Rank(r.getLong(1),r.getString(2),r.getLong(3),r.getBigDecimal(4),r.getLong(5)),a);
            var skus=jdbc.query("SELECT i.sku_id,MAX(i.sku_code_snapshot),SUM(i.quantity),SUM(i.line_amount),COUNT(DISTINCT i.order_id)"+join+" GROUP BY i.sku_id ORDER BY SUM(i.line_amount) DESC,i.sku_id LIMIT 20",(r,n)->new Rank(r.getLong(1),r.getString(2),r.getLong(3),r.getBigDecimal(4),r.getLong(5)),a);
            var sources=jdbc.query("SELECT i.price_source_snapshot,SUM(i.quantity),SUM(i.line_amount),COUNT(DISTINCT i.order_id)"+join+" GROUP BY i.price_source_snapshot ORDER BY SUM(i.line_amount) DESC,i.price_source_snapshot",(r,n)->new Source(r.getString(1),r.getLong(2),r.getBigDecimal(3),r.getLong(4)),a);
            var customers=jdbc.query("SELECT o.customer_id,COUNT(*),SUM(o.paid_amount),SUM("+REFUND+") FROM sales_order o WHERE "+WINDOW+" GROUP BY o.customer_id ORDER BY SUM(o.paid_amount) DESC,o.customer_id LIMIT 20",(r,n)->new CustomerRank(r.getLong(1),r.getLong(2),r.getBigDecimal(3),r.getBigDecimal(4)),a);
            var suppliers=jdbc.query("""
                SELECT o.supplier_id,MAX(o.supplier_name_snapshot),SUM(CASE WHEN p.movement_type='RECEIVE' THEN p.quantity ELSE 0 END),
                SUM(CASE WHEN p.movement_type='RECEIVE' THEN p.quantity*i.unit_cost ELSE 0 END),SUM(CASE WHEN p.movement_type='RETURN' THEN p.quantity*i.unit_cost ELSE 0 END)
                FROM purchase_movement p JOIN purchase_order o ON o.merchant_id=p.merchant_id AND o.id=p.order_id
                JOIN purchase_item i ON i.merchant_id=p.merchant_id AND i.order_id=p.order_id AND i.id=p.item_id
                WHERE p.merchant_id=? AND p.status='APPROVED' AND p.reviewed_at>=? AND p.reviewed_at<?
                GROUP BY o.supplier_id ORDER BY SUM(CASE WHEN p.movement_type='RECEIVE' THEN p.quantity*i.unit_cost ELSE 0 END) DESC,o.supplier_id LIMIT 20
                """,(r,n)->new SupplierRank(r.getLong(1),r.getString(2),r.getLong(3),r.getBigDecimal(4),r.getBigDecimal(5)),a);
            return new Rankings(products,skus,sources,customers,suppliers);
        });
    }
    // Minimal standards-based XLSX: fixed headers and dates, numeric cells, no formulas or user-supplied text.
    public byte[] export(long m,long actor,LocalDate from,LocalDate to){
        dates(from,to);List<Day> d=tx.execute(s->days(m,from,to));
        byte[] data=xlsx(Objects.requireNonNull(d));
        logs.record(m,actor,"ANALYTICS","EXPORT","DAILY_REPORT",null,"经营日报导出 "+from+" 至 "+to,null,null);
        return data;
    }
    static byte[] xlsx(List<Day> rows){
        try{
            ByteArrayOutputStream bytes=new ByteArrayOutputStream();
            try(ZipOutputStream z=new ZipOutputStream(bytes,StandardCharsets.UTF_8)){
                put(z,"[Content_Types].xml","<?xml version=\"1.0\" encoding=\"UTF-8\"?><Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"><Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/><Default Extension=\"xml\" ContentType=\"application/xml\"/><Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/><Override PartName=\"/xl/worksheets/sheet1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/></Types>");
                put(z,"_rels/.rels","<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"xl/workbook.xml\"/></Relationships>");
                put(z,"xl/workbook.xml","<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\"><sheets><sheet name=\"经营日报\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>");
                put(z,"xl/_rels/workbook.xml.rels","<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet1.xml\"/></Relationships>");
                StringBuilder x=new StringBuilder("<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><sheetData><row r=\"1\">");
                for(String h:List.of("日期（北京时间）","创建订单数","创建订单截至当前已付款数","正常付款订单数","成功支付交易笔数","成功支付交易额","正常付款订单实付","该付款群组累计退款","该付款群组已成功退款订单数","确认发货单数","采购验收金额","采购退货金额"))cell(x,h);
                x.append("</row>");int n=2;
                for(Day d:rows){x.append("<row r=\"").append(n++).append("\">");cell(x,d.date().toString());for(Number v:List.of(d.created(),d.paidCreated(),d.normalPaid(),d.successTransactions(),d.receipts(),d.orderPaid(),d.cohortRefunds(),d.refundedOrders(),d.shipped(),d.purchaseReceived(),d.purchaseReturned()))x.append("<c><v>").append(v instanceof BigDecimal b?b.toPlainString():v.toString()).append("</v></c>");x.append("</row>");}
                put(z,"xl/worksheets/sheet1.xml",x.append("</sheetData></worksheet>").toString());
            }
            return bytes.toByteArray();
        }catch(IOException e){throw new IllegalStateException("经营日报生成失败",e);}
    }
    private static void cell(StringBuilder x,String s){x.append("<c t=\"inlineStr\"><is><t>").append(s.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;")).append("</t></is></c>");}
    private static void put(ZipOutputStream z,String name,String data)throws IOException{z.putNextEntry(new ZipEntry(name));z.write(data.getBytes(StandardCharsets.UTF_8));z.closeEntry();}
    private long count(String sql,Object... a){return Objects.requireNonNull(jdbc.queryForObject(sql,Long.class,a));}
    private static class MutableDay{long created,paidCreated,normalPaid,transactions,shipped,refundedOrders;BigDecimal receipts=BigDecimal.ZERO,orderPaid=BigDecimal.ZERO,refunds=BigDecimal.ZERO,received=BigDecimal.ZERO,returned=BigDecimal.ZERO;}
    public record Day(LocalDate date,long created,long paidCreated,long normalPaid,long successTransactions,BigDecimal receipts,BigDecimal orderPaid,BigDecimal cohortRefunds,long refundedOrders,long shipped,BigDecimal purchaseReceived,BigDecimal purchaseReturned){}
    public record CustomerStats(long buyers,long repeatBuyers){}
    public record ShippingStats(long measuredOrders,BigDecimal averageHours){}
    public record InventoryStats(long rows,long onHand,long reserved,long lowStock,long unknownCost){}
    public record Dashboard(LocalDate from,LocalDate to,LocalDateTime asOf,List<Day> daily,long created,long paidCreated,long normalPaid,long successTransactions,BigDecimal receipts,BigDecimal orderPaid,BigDecimal cohortRefunds,long refundedOrders,long shipped,ShippingStats shipping,CustomerStats customers,InventoryStats inventory,long noSalesStock,long waitingShipment,long blockedShipment,long pendingRefunds,long paymentReview,BigDecimal purchaseReceived,BigDecimal purchaseReturned){}
    public record Rank(long id,String label,long quantity,BigDecimal amount,long orders){}
    public record Source(String source,long quantity,BigDecimal amount,long orders){}
    public record CustomerRank(long customerId,long orders,BigDecimal paid,BigDecimal refunded){}
    public record SupplierRank(long supplierId,String name,long receivedQty,BigDecimal received,BigDecimal returned){}
    public record Rankings(List<Rank> products,List<Rank> skus,List<Source> priceSources,List<CustomerRank> customers,List<SupplierRank> suppliers){}
}
