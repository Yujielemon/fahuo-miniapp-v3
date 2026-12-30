package com.jiejie.fahuo.app.service;
import com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsGateway;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.LocalDateTime;
import java.util.*;

@Service
public class AdminShippingService {
    private static final Logger log = LoggerFactory.getLogger(AdminShippingService.class);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final TransactionTemplate notifyTx;
    private final AdminOrderService orders;
    private final Kuaidi100LogisticsGateway kuaidi100;
    private final Kuaidi100SmsService smsService;
    private final WechatSubscribeMessageService subscribeNotify;
    public AdminShippingService(JdbcTemplate jdbc,PlatformTransactionManager manager,AdminOrderService orders){
        this(jdbc,manager,orders,null);
    }
    public AdminShippingService(JdbcTemplate jdbc,PlatformTransactionManager manager,AdminOrderService orders,Kuaidi100LogisticsGateway kuaidi100){
        this(jdbc,manager,orders,kuaidi100,null);
    }
    public AdminShippingService(JdbcTemplate jdbc,PlatformTransactionManager manager,AdminOrderService orders,Kuaidi100LogisticsGateway kuaidi100,Kuaidi100SmsService smsService){
        this(jdbc,manager,orders,kuaidi100,smsService,null);
    }
    @Autowired
    public AdminShippingService(JdbcTemplate jdbc,PlatformTransactionManager manager,AdminOrderService orders,Kuaidi100LogisticsGateway kuaidi100,Kuaidi100SmsService smsService,WechatSubscribeMessageService subscribeNotify){
        this.jdbc=jdbc;this.tx=new TransactionTemplate(manager);
        // P0-6: the shipped notice runs after the outermost commit; its
        // dedupe/log writes need a transaction of their own, because the
        // just-committed transaction can no longer persist them.
        this.notifyTx=new TransactionTemplate(manager);
        this.notifyTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.orders=orders;this.kuaidi100=kuaidi100;this.smsService=smsService;this.subscribeNotify=subscribeNotify;
    }
    public Map<String,String> carriers(){
        return jdbc.query("""
                SELECT carrier_code,carrier_name FROM logistics_carrier
                WHERE status=1 ORDER BY sort_order,carrier_name,carrier_code
                """,rs->{
            Map<String,String> result=new LinkedHashMap<>();
            while(rs.next())result.put(rs.getString(1),rs.getString(2));
            return result;
        });
    }
    private boolean isSupportedCarrier(String carrierCode){
        Integer count=jdbc.query("SELECT COUNT(*) FROM logistics_carrier WHERE carrier_code=? AND status=1",
                r->r.next()?r.getInt(1):0,carrierCode);
        return count!=null&&count>0;
    }
    public static final Map<String,String> CARRIERS=Map.ofEntries(
        Map.entry("SF","顺丰速运"),Map.entry("ZTO","中通快递"),Map.entry("YTO","圆通速递"),
        Map.entry("STO","申通快递"),Map.entry("YUNDA","韵达快递"),Map.entry("JD","京东物流"),
        Map.entry("EMS","邮政EMS"),Map.entry("JT","极兔速递"),
        Map.entry("annengwuliu","安能快运"),Map.entry("baishiwuliu","百世快运"),
        Map.entry("baitengwuliu","百腾物流"),Map.entry("benniaosuyun","笨鸟速运"),
        Map.entry("cccc58","中集冷云"),Map.entry("cdxinchen56","鑫宸物流"),Map.entry("cfss","银雁专送"),
        Map.entry("chaoyun","超运快递"),Map.entry("czlbwl","凌邦物流"),Map.entry("debangkuaidi","德邦快递"),
        Map.entry("debangwuliu","德邦物流"),Map.entry("douyue","逗悦快运"),Map.entry("dsukuaidi","D速快递"),
        Map.entry("dushisc","渡石冷链"),Map.entry("ems","EMS"),Map.entry("ewe","EWE全球快递"),
        Map.entry("fengwang","丰网速运"),Map.entry("flysman","飞力士"),Map.entry("frd","富润德"),
        Map.entry("gaotian56","高田物流"),Map.entry("honghua","鸿华物流"),Map.entry("huisenky","汇森速运"),
        Map.entry("huitongkuaidi","百世汇通"),Map.entry("idamalu","大马鹿"),Map.entry("jd","京东快递"),
        Map.entry("jiayiwuliu","佳怡物流"),Map.entry("jiayunmeiwuliu","加运美速递"),
        Map.entry("jingdongkuaiyun","京东快运"),Map.entry("jinguangsudikuaijian","京广速递"),
        Map.entry("jtexpress","极兔速递"),Map.entry("kqtwl","凯骐通物流"),Map.entry("kuayue","跨越速运"),
        Map.entry("lbex","龙邦快递"),Map.entry("lianhaowuliu","联昊通速递"),Map.entry("nezhasuyun","哪吒速运"),
        Map.entry("pjbest","品骏快递"),Map.entry("rongyu","融跃物流"),Map.entry("shengtai","晟泰物流"),
        Map.entry("shentong","申通快递"),Map.entry("shunfeng","顺丰速运"),Map.entry("shunfengkuaiyun","顺丰快运"),
        Map.entry("shunfenglengyun","顺丰冷运"),Map.entry("suer","速尔快递"),Map.entry("sunjex","新杰物流"),
        Map.entry("suteng","速腾快递"),Map.entry("sxjdfreight","顺心捷达"),Map.entry("tiandihuayu","天地华宇"),
        Map.entry("weitepai","微特派"),Map.entry("xinfengwuliu","信丰物流"),Map.entry("xlair","快弟来了"),
        Map.entry("yimidida","壹米滴答"),Map.entry("youshuwuliu","优速快递"),Map.entry("youzhengdsbk","邮政电商标快"),
        Map.entry("youzhengguonei","邮政快递包裹"),Map.entry("ytchengnuoda","圆通承诺达"),
        Map.entry("yuantong","圆通速递"),Map.entry("yuantongguoji","圆通国际"),Map.entry("yunda","韵达快递"),
        Map.entry("yundadiantongda","韵达点通达"),Map.entry("yundakuaiyun","韵达快运"),Map.entry("yztex","一站通速运"),
        Map.entry("zhaijisong","宅急送"),Map.entry("zhengqian","正乾物流"),Map.entry("zhongtongkuaiyun","中通快运"),
        Map.entry("zhongtong","中通快递"),Map.entry("zhongyouex","众邮快递"),Map.entry("datianwuliu","大田物流"),
        Map.entry("city56","城市映急"),Map.entry("pingandatengfei","平安达腾飞"),Map.entry("rcwl","融诚物流"),
        Map.entry("quanyikuaidi","全一快递"),Map.entry("danniao","菜鸟速递"),Map.entry("drxb","德润鲜邦冷链"),
        Map.entry("feisu","飞速物流"),Map.entry("kaiyuan","开源物流")
    );
    private static final String SELECT="""
        SELECT o.id,o.order_no,o.warehouse_id,w.warehouse_name,o.order_status,o.payment_status,o.fulfillment_status,
        o.payment_review_reason,t.id AS task_id,t.status AS task_status,t.carrier_code,t.tracking_no,t.packed_at,t.shipped_at,o.created_at,
        -- P1 B2: share AFTERSALE refunds count too; share price-difference
        -- refunds do not (they never block shipment).
        (EXISTS(SELECT 1 FROM payment_refund r JOIN payment_transaction p ON p.merchant_id=r.merchant_id AND p.id=r.payment_id
          WHERE p.merchant_id=o.merchant_id AND p.order_id=o.id)
         OR EXISTS(SELECT 1 FROM share_payment_refund r
          JOIN share_order so ON so.merchant_id=r.merchant_id AND so.id=r.share_order_id
          WHERE so.merchant_id=o.merchant_id AND so.sales_order_id=o.id
            AND r.refund_type='AFTERSALE' AND r.superseded=0)) AS has_refund
        FROM sales_order o JOIN warehouse w ON w.merchant_id=o.merchant_id AND w.id=o.warehouse_id
        LEFT JOIN shipping_task t ON t.merchant_id=o.merchant_id AND t.order_id=o.id
        """;
    public Page list(long m,String state,String no,Long warehouse,int page,int size){
        if(page<1||page>100000||size<1||size>100||(no!=null&&no.length()>32))bad("SHIPPING_QUERY_INVALID","筛选参数无效");
        List<Object> args=new ArrayList<>();args.add(m);String where=" WHERE o.merchant_id=? AND o.fulfillment_mode='SINGLE'";
        if(state==null||state.isBlank())state="WAITING";
        switch(state){
            case "WAITING" -> where+=" AND o.order_status IN ('PAID','PAYMENT_REVIEW') AND o.fulfillment_status='UNFULFILLED' AND (t.id IS NULL OR t.status='CANCELLED')";
            case "PICKING","PACKED","SHIPPED","CANCELLED" -> {where+=" AND t.status=?";args.add(state);}
            case "ALL" -> where+=" AND (t.id IS NOT NULL OR (o.order_status IN ('PAID','PAYMENT_REVIEW') AND o.fulfillment_status='UNFULFILLED'))";
            default -> bad("SHIPPING_QUERY_INVALID","任务状态无效");
        }
        if(no!=null&&!no.isBlank()){where+=" AND o.order_no=?";args.add(no.trim());}
        if(warehouse!=null){where+=" AND o.warehouse_id=?";args.add(warehouse);}
        Long total=jdbc.queryForObject("SELECT COUNT(*) FROM sales_order o LEFT JOIN shipping_task t ON t.merchant_id=o.merchant_id AND t.order_id=o.id"+where,Long.class,args.toArray());
        args.add(size);args.add((long)(page-1)*size);
        return new Page(jdbc.query(SELECT+where+" ORDER BY o.created_at DESC,o.id DESC LIMIT ? OFFSET ?",(r,n)->map(r),args.toArray()),total==null?0:total);
    }
    public Detail detail(long m,String no){
        return tx.execute(s->{
            Row row=row(m,no);
            var items=items(m,row.orderId());
            List<Event> events=row.taskId()==null?List.of():jdbc.query("""
                SELECT operator_id,action,note,created_at FROM shipping_event
                WHERE merchant_id=? AND task_id=? ORDER BY id DESC LIMIT 200
                """,(r,n)->new Event(r.getLong(1),r.getString(2),r.getString(3),r.getObject(4,LocalDateTime.class)),m,row.taskId());
            String block="SHIPPED".equals(row.fulfillmentStatus())?null:orders.detail(m,no).fulfillmentBlockReason();
            return new Detail(row,items,events,block);
        });
    }
    public Row create(long m,String no,long actor){
        return tx.execute(s->{
            Locked o=lockOrder(m,no);
            Task t=task(m,o.id());
            if(t!=null&&"SHIPPED".equals(t.status()))return row(m,no);
            orders.requireFulfillable(m,no);activeWarehouse(m,o.warehouseId());
            if(t!=null&&Set.of("PICKING","PACKED").contains(t.status()))return row(m,no);
            if(t==null){
                jdbc.update("INSERT INTO shipping_task(merchant_id,order_id,warehouse_id,status,created_by) VALUES(?,?,?,'PICKING',?)",m,o.id(),o.warehouseId(),actor);
                t=task(m,o.id());
                event(m,t.id(),actor,"CREATE",null);
            }else{
                jdbc.update("UPDATE shipping_task SET status='PICKING',warehouse_id=?,packed_by=NULL,packed_at=NULL WHERE merchant_id=? AND id=?",o.warehouseId(),m,t.id());
                event(m,t.id(),actor,"REOPEN",null);
            }
            return row(m,no);
        });
    }
    public Row pack(long m,String no,long actor,List<CheckItem> checks){
        return tx.execute(s->{
            Locked o=lockOrder(m,no);Task t=requireTask(m,o.id());
            if(!Set.of("PICKING","PACKED").contains(t.status()))bad("SHIPPING_STATE","仅拣货或已打包任务可核对");
            orders.requireFulfillable(m,no);activeWarehouse(m,o.warehouseId());
            List<Item> expected=items(m,o.id());
            if(checks==null||checks.size()!=expected.size()||checks.size()>1000)bad("SHIPPING_CHECK_INVALID","须核对全部商品");
            Map<Long,Integer> actual=new HashMap<>();
            for(CheckItem i:checks){if(i==null||i.itemId()==null||i.quantity()==null||i.quantity()<=0||actual.putIfAbsent(i.itemId(),i.quantity())!=null)bad("SHIPPING_CHECK_INVALID","核对商品或数量无效");}
            for(Item i:expected)if(!Objects.equals(actual.get(i.itemId()),i.quantity()))bad("SHIPPING_CHECK_INVALID","核对数量与订单不一致");
            if("PACKED".equals(t.status()))return row(m,no);
            jdbc.update("UPDATE shipping_task SET status='PACKED',packed_by=?,packed_at=NOW(3) WHERE merchant_id=? AND id=?",actor,m,t.id());
            event(m,t.id(),actor,"PACK","全部商品数量已人工核对");
            return row(m,no);
        });
    }
    public Row cancel(long m,String no,long actor,String note){
        if(note==null||note.isBlank()||note.length()>255)bad("SHIPPING_NOTE_INVALID","请填写取消原因");
        return tx.execute(s->{
            Locked o=lockOrder(m,no);Task t=requireTask(m,o.id());
            if("CANCELLED".equals(t.status()))return row(m,no);
            if(!"UNFULFILLED".equals(o.fulfillment())||"SHIPPED".equals(t.status()))bad("SHIPPING_STATE","已发货任务不可取消");
            Integer unresolvedLabels=jdbc.queryForObject("""
                    SELECT COUNT(*) FROM logistics_label_order
                    WHERE merchant_id=? AND task_id=? AND status IN ('PENDING','UNKNOWN')
                    """,Integer.class,m,t.id());
            if(unresolvedLabels!=null&&unresolvedLabels>0)
                bad("SHIPPING_LABEL_RESULT_UNKNOWN","电子面单申请仍在处理中或结果未知，必须先核对快递100结果后才能取消发货任务");
            if(!jdbc.query("SELECT id FROM logistics_waybill WHERE merchant_id=? AND task_id=? AND status='ACTIVE' FOR UPDATE",(r,n)->r.getLong(1),m,t.id()).isEmpty())
                bad("SHIPPING_WAYBILL_ACTIVE","先核实外部运单取消并作废登记");
            jdbc.update("UPDATE shipping_task SET status='CANCELLED' WHERE merchant_id=? AND id=?",m,t.id());
            event(m,t.id(),actor,"CANCEL",note.trim());
            return row(m,no);
        });
    }
    public Row ship(long m,String no,long actor,ShipCommand c){
        if(c==null||c.carrierCode()==null||c.trackingNo()==null
            ||!c.trackingNo().trim().matches("[A-Za-z0-9-]{5,64}"))bad("SHIPPING_TRACKING_INVALID","请选择物流公司并填写有效单号");
        final String carrierCode;
        try { carrierCode=com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsHttpClient.toKuaidi100Code(c.carrierCode()); }
        catch(IllegalArgumentException ex) { bad("SHIPPING_TRACKING_INVALID","请选择有效的快递公司"); return null; }
        if(!isSupportedCarrier(carrierCode))bad("SHIPPING_TRACKING_INVALID","该快递公司未在当前启用的快递公司字典中");
        String legacyCarrierCode=com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsHttpClient.fromKuaidi100Code(carrierCode);
        String tracking=c.trackingNo().trim().toUpperCase(Locale.ROOT);
        ShipOutcome outcome;
        try{
            outcome=tx.execute(s->{
                Locked o=lockOrder(m,no);Task t=requireTask(m,o.id());
                if("SHIPPED".equals(t.status())){
                    String taskCarrier=t.carrier();
                    try{taskCarrier=com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsHttpClient.toKuaidi100Code(taskCarrier);}
                    catch(IllegalArgumentException ignored){}
                    if(Objects.equals(taskCarrier,carrierCode)&&Objects.equals(t.tracking(),tracking))return new ShipOutcome(row(m,no),false);
                    bad("SHIPPING_ALREADY_SHIPPED","已发货单不可重复修改");
                }
                if(!"PACKED".equals(t.status())||t.warehouseId()!=o.warehouseId())bad("SHIPPING_STATE","须先完成原仓库商品核对及打包");
                // Same order lock as payment settlement/refund creation. Re-check at final confirmation.
                orders.requireFulfillable(m,no);activeWarehouse(m,o.warehouseId());
                Integer unresolvedLabelOrders=jdbc.query("""
                        SELECT COUNT(*) FROM logistics_label_order
                        WHERE merchant_id=? AND task_id=? AND status IN ('PENDING','UNKNOWN')
                        """,r->r.next()?r.getInt(1):0,m,t.id());
                if(unresolvedLabelOrders!=null&&unresolvedLabelOrders>0)
                    bad("SHIPPING_LABEL_RESULT_UNKNOWN","快递100电子面单申请仍在处理中或结果未知，请先核对/刷新申请结果，禁止直接换单发货");
                var label=jdbc.query("""
                        SELECT w.carrier_code,w.tracking_no,w.cancel_status,lo.status
                        FROM logistics_waybill w
                        LEFT JOIN logistics_label_order lo
                          ON lo.merchant_id=w.merchant_id AND lo.order_id=w.provider_order_no
                        WHERE w.merchant_id=? AND w.task_id=? AND w.status='ACTIVE'
                        ORDER BY w.id DESC LIMIT 1 FOR UPDATE
                        """,r->r.next()?new String[]{r.getString(1),r.getString(2),r.getString(3),r.getString(4)}:null,m,t.id());
                if(label!=null&&("PENDING".equals(label[2])||"UNKNOWN".equals(label[2])))
                    bad("SHIPPING_LABEL_CANCEL_IN_PROGRESS","电子面单取消处理中或结果未知，禁止确认发货");
                if(label!=null&&("PENDING".equals(label[3])||"UNKNOWN".equals(label[3])))
                    bad("SHIPPING_LABEL_RESULT_UNKNOWN","电子面单申请结果未知，禁止确认发货");
                String labelCarrier=label==null?null:com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsHttpClient.toKuaidi100Code(label[0]);
                if(label!=null&&(!Objects.equals(labelCarrier,carrierCode)||!label[1].equals(tracking)))bad("SHIPPING_WAYBILL_MISMATCH","发货单号须匹配有效面单");
                if(!jdbc.query("SELECT id FROM logistics_waybill WHERE merchant_id=? AND carrier_code IN (?,?) AND tracking_no=? AND (task_id<>? OR status='VOID') FOR UPDATE",(r,n)->r.getLong(1),m,carrierCode,legacyCarrierCode,tracking,t.id()).isEmpty())
                    bad("SHIPPING_WAYBILL_DUPLICATE","物流单号已登记在其他运单或已作废");
                if(!jdbc.query("""
                    SELECT j.id FROM logistics_print_job j JOIN logistics_waybill l ON l.merchant_id=j.merchant_id AND l.id=j.waybill_id
                    WHERE l.merchant_id=? AND l.task_id=? AND l.status='ACTIVE' AND j.status IN ('QUEUED','CLAIMED') FOR UPDATE
                    """,(r,n)->r.getLong(1),m,t.id()).isEmpty())
                    bad("SHIPPING_PRINT_PENDING","先处理未完成面单打印任务");
                jdbc.update("UPDATE shipping_task SET status='SHIPPED',carrier_code=?,tracking_no=?,shipped_by=?,shipped_at=NOW(3) WHERE merchant_id=? AND id=?",carrierCode,tracking,actor,m,t.id());
                int changed=jdbc.update("UPDATE sales_order SET order_status='SHIPPED',fulfillment_status='SHIPPED' WHERE merchant_id=? AND id=? AND order_status='PAID' AND fulfillment_status='UNFULFILLED'",m,o.id());
                if(changed!=1)throw new IllegalStateException("订单发货状态发生变化");
                // Persist the external waybill before subscribing so an early callback can be matched.
                jdbc.update("""
                    INSERT IGNORE INTO logistics_waybill
                        (merchant_id,task_id,provider,provider_order_no,carrier_code,tracking_no,status,created_by)
                    VALUES(?,?,'EXTERNAL',?,?,?,'ACTIVE',?)
                    """,m,t.id(),no,carrierCode,tracking,actor);
                Long activeWaybillId=jdbc.query("""
                    SELECT id FROM logistics_waybill
                    WHERE merchant_id=? AND task_id=? AND status='ACTIVE'
                      AND carrier_code=? AND tracking_no=?
                    """,r->r.next()?r.getLong(1):null,m,t.id(),carrierCode,tracking);
                if(activeWaybillId==null)bad("SHIPPING_TRACKING_DUPLICATE","物流单号已被其他运单占用");
                String activeProvider=jdbc.query("SELECT provider FROM logistics_waybill WHERE merchant_id=? AND id=?",
                    r->r.next()?r.getString(1):null,m,activeWaybillId);
                if("KUAIDI100".equals(activeProvider)){
                    LabelReadiness readiness=jdbc.query("""
                        SELECT l.label_order_status,l.label_url,l.print_status,
                               JSON_UNQUOTE(JSON_EXTRACT(lo.request_snapshot,'$.printType')),c.supports_label_template
                        FROM logistics_waybill l
                        JOIN logistics_carrier c ON c.carrier_code=l.carrier_code
                        JOIN logistics_label_order lo ON lo.merchant_id=l.merchant_id AND lo.order_id=l.provider_order_no
                        WHERE l.merchant_id=? AND l.id=?
                        """,r->r.next()?new LabelReadiness(r.getString(1),r.getString(2),r.getString(3),
                        r.getString(4),r.getBoolean(5)):null,m,activeWaybillId);
                    if(readiness==null||!"SUCCESS".equals(readiness.orderStatus()))
                        bad("SHIPPING_LABEL_NOT_READY","快递100电子面单尚未成功，请先核对下单结果");
                    if(readiness.printType()!=null&&Set.of("IMAGE","HTML").contains(readiness.printType())&&!org.springframework.util.StringUtils.hasText(readiness.labelUrl()))
                        bad("SHIPPING_LABEL_LINK_PENDING","电子面单链接仍在生成，请刷新面单后再确认发货");
                    if(readiness.printType()!=null&&Set.of("IMAGE","HTML","CLOUD","ORDERFIRST").contains(readiness.printType())
                            &&!"SUCCESS".equals(readiness.printStatus()))
                        bad("SHIPPING_LABEL_PRINT_PENDING","电子面单尚未确认打印成功，请完成本地打印确认或等待云打印回调成功后再发货");
                    if("NON".equals(readiness.printType())&&!readiness.supportsLabelTemplate()
                            &&!"SUCCESS".equals(readiness.printStatus()))
                        bad("SHIPPING_PROVIDER_PRINT_PENDING","该快递公司不返回面单模板，请先确认快递网点已处理纸质面单");
                }
                if(kuaidi100!=null&&kuaidi100.subscriptionEnabled()&&!"WECHAT".equals(activeProvider)){
                    jdbc.update("""
                        INSERT IGNORE INTO logistics_provider_job
                        (merchant_id,waybill_id,job_type,status,next_attempt_at)
                        VALUES(?,?,'TRACK_SUBSCRIBE','PENDING',NOW(3))
                        """,m,activeWaybillId);
                }
                event(m,t.id(),actor,"SHIP","商家确认发货");
                // V49: enqueue the shipped SMS as an outbox job (INSERT IGNORE,
                // deduped per waybill). Never blocks shipping; the worker sends it.
                if(smsService!=null)smsService.enqueueShippedSms(m,activeWaybillId);
                // Stock was deducted at verified payment, never deduct again.
                Row shippedRow=row(m,no);
                // P0-6: only a newly shipped order notifies, and only once
                // the outermost transaction commits. shipExternalImport
                // calls ship() inside its own transaction and still writes
                // the EXTERNAL_IMPORT event afterwards, so notifying right
                // after this inner tx.execute could announce a shipment
                // that an outer rollback then erases.
                boolean deferred=scheduleShippedNotify(m,no,carrierCode,tracking);
                return new ShipOutcome(shippedRow,!deferred);
            });
        }catch(DuplicateKeyException e){throw BusinessException.conflict("SHIPPING_TRACKING_DUPLICATE","物流单号已被使用");}
        // Normally the notice was deferred to afterCommit inside the
        // transaction above (which, with no outer transaction, has just
        // committed). notifyPending only remains when no transaction
        // synchronization was available to defer to.
        if(outcome.notifyPending())sendShippedNotify(m,no,carrierCode,tracking);
        return outcome.row();
    }
    /**
     * V50: tracking-number backfill after an external (Qianniu/Cainiao)
     * waybill import. The parcel was already labelled outside the system,
     * so this creates the shipping task when absent, records the pack check
     * against the full order quantities, and confirms shipment with the
     * imported carrier/tracking number - all in one transaction, reusing
     * the exact guards of create/pack/ship (fulfillable order, active
     * warehouse, waybill uniqueness, label conflicts). A failure rolls the
     * whole row back; the import reports it per row.
     */
    public Row shipExternalImport(long m,String no,long actor,ShipCommand c){
        return tx.execute(s->{
            Row current=create(m,no,actor);
            if("SHIPPED".equals(current.taskStatus())){
                // Idempotent re-import of the same number; a different one
                // is rejected by ship() below via the PACKED gate, so check
                // explicitly for a clear error.
                String existingCarrier=current.carrierCode();
                try{existingCarrier=com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsHttpClient.toKuaidi100Code(existingCarrier);}
                catch(RuntimeException ignored){}
                String incoming=c==null?null:c.carrierCode();
                try{incoming=com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsHttpClient.toKuaidi100Code(incoming);}
                catch(RuntimeException ignored){}
                if(Objects.equals(existingCarrier,incoming)
                        &&c!=null&&Objects.equals(current.trackingNo(),
                            c.trackingNo()==null?null:c.trackingNo().trim().toUpperCase(Locale.ROOT)))
                    return current;
                bad("SHIPPING_ALREADY_SHIPPED","订单已发货，回填单号与已发货单号不一致");
            }
            List<CheckItem> checks=items(m,current.orderId()).stream()
                    .map(i->new CheckItem(i.itemId(),i.quantity())).toList();
            pack(m,no,actor,checks);
            Row shipped=ship(m,no,actor,c);
            Task t=requireTask(m,current.orderId());
            event(m,t.id(),actor,"EXTERNAL_IMPORT","千牛/菜鸟导出打单后单号回填导入发货");
            return shipped;
        });
    }
    public List<BatchResult> batch(long m,long actor,List<BatchItem> requests){
        if(requests==null||requests.isEmpty()||requests.size()>20)bad("SHIPPING_BATCH_INVALID","每批1至20个订单");
        Set<String> seen=new HashSet<>();
        for(BatchItem i:requests)if(i==null||i.orderNo()==null||!seen.add(i.orderNo()))bad("SHIPPING_BATCH_INVALID","订单编号不能为空或重复");
        List<BatchResult> results=new ArrayList<>();
        for(BatchItem i:requests){
            try{ship(m,i.orderNo(),actor,new ShipCommand(i.carrierCode(),i.trackingNo()));results.add(new BatchResult(i.orderNo(),true,"SHIPPED"));}
            catch(BusinessException e){results.add(new BatchResult(i.orderNo(),false,e.getCode()));}
            catch(RuntimeException e){results.add(new BatchResult(i.orderNo(),false,"SHIPPING_RETRY_CHECK"));}
        }
        return results;
    }
    private Locked lockOrder(long m,String no){
        if(no==null||no.isBlank()||no.length()>32)bad("SHIPPING_ORDER_INVALID","订单号无效");
        Locked o=SalesOrderLock.byNumber(jdbc,m,no,"id,warehouse_id,fulfillment_status",r->r.next()?new Locked(r.getLong(1),r.getLong(2),r.getString(3)):null);
        if(o==null)throw BusinessException.notFound("ORDER_NOT_FOUND","订单不存在");return o;
    }
    private void activeWarehouse(long m,long wh){
        var row=WarehouseStockLocks.warehouseShared(jdbc,m,wh);
        Integer status=row==null?null:row.status();
        if(!Objects.equals(status,1))bad("SHIPPING_WAREHOUSE_DISABLED","原订单仓库不可用");
    }
    private Task task(long m,long id){
        return jdbc.query("SELECT id,warehouse_id,status,carrier_code,tracking_no FROM shipping_task WHERE merchant_id=? AND order_id=? FOR UPDATE",r->r.next()?new Task(r.getLong(1),r.getLong(2),r.getString(3),r.getString(4),r.getString(5)):null,m,id);
    }
    private Task requireTask(long m,long id){Task t=task(m,id);if(t==null)throw BusinessException.notFound("SHIPPING_TASK_NOT_FOUND","发货任务不存在");return t;}
    private Row row(long m,String no){
        Row row=jdbc.query(SELECT+" WHERE o.merchant_id=? AND o.order_no=? AND o.fulfillment_mode='SINGLE'",r->r.next()?map(r):null,m,no);
        if(row==null)throw BusinessException.notFound("ORDER_NOT_FOUND","订单不存在");return row;
    }
    private List<Item> items(long m,long id){
        return jdbc.query("""
            SELECT id,product_name_snapshot,style_code_snapshot,sku_code_snapshot,CAST(specification_snapshot AS CHAR),quantity
            FROM sales_order_item WHERE merchant_id=? AND order_id=? ORDER BY id
            """,(r,n)->new Item(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getInt(6)),m,id);
    }
    private void event(long m,long task,long actor,String action,String note){
        jdbc.update("INSERT INTO shipping_event(merchant_id,task_id,operator_id,action,note) VALUES(?,?,?,?,?)",m,task,actor,action,note);
    }
    private Row map(java.sql.ResultSet r)throws java.sql.SQLException{
        return new Row(r.getLong("id"),r.getString("order_no"),r.getLong("warehouse_id"),r.getString("warehouse_name"),r.getString("order_status"),r.getString("payment_status"),r.getString("fulfillment_status"),r.getString("payment_review_reason"),r.getObject("task_id",Long.class),r.getString("task_status"),r.getString("carrier_code"),r.getString("tracking_no"),r.getObject("packed_at",LocalDateTime.class),r.getObject("shipped_at",LocalDateTime.class),r.getObject("created_at",LocalDateTime.class),r.getBoolean("has_refund"));
    }
    private void bad(String code,String message){throw BusinessException.conflict(code,message);}
    /**
     * Registers the shipped notice for afterCommit of the current (actual
     * outermost) transaction. Returns false when there is no
     * synchronization to defer to, leaving the caller to send directly.
     * A rollback never fires afterCommit, so a rolled-back shipment is
     * never announced; a retry registers afresh.
     */
    private boolean scheduleShippedNotify(long m,String no,String carrierCode,String tracking){
        if(subscribeNotify==null)return true;
        if(!TransactionSynchronizationManager.isSynchronizationActive())return false;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){
            @Override public void afterCommit(){
                sendShippedNotify(m,no,carrierCode,tracking);
            }
        });
        return true;
    }
    /**
     * Sends the shipped notice in its own transaction so the dedupe/log
     * rows it writes commit independently of the shipment transaction.
     * Failure is logged and never changes the committed shipment result
     * (notifyShipped already records template/send failures itself).
     */
    private void sendShippedNotify(long m,String no,String carrierCode,String tracking){
        if(subscribeNotify==null)return;
        try{
            notifyTx.executeWithoutResult(s->subscribeNotify.notifyShipped(m,no,carrierCode,tracking));
        }catch(Throwable e){
            log.warn("shipped subscribe notify {} failed after commit: {}",
                    no,e.getClass().getSimpleName());
        }
    }
    private record ShipOutcome(Row row,boolean notifyPending){}
    private record Locked(long id,long warehouseId,String fulfillment){}
    private record Task(long id,long warehouseId,String status,String carrier,String tracking){}
    public record Row(long orderId,String orderNo,long warehouseId,String warehouseName,String orderStatus,String paymentStatus,String fulfillmentStatus,String reviewReason,Long taskId,String taskStatus,String carrierCode,String trackingNo,LocalDateTime packedAt,LocalDateTime shippedAt,LocalDateTime createdAt,boolean hasRefund){}
    public record Item(long itemId,String productName,String styleCode,String skuCode,String specification,int quantity){}
    public record Event(long operatorId,String action,String note,LocalDateTime createdAt){}
    public record Detail(Row order,List<Item> items,List<Event> events,String fulfillmentBlockReason){}
    public record Page(List<Row> items,long total){}
    public record CheckItem(Long itemId,Integer quantity){}
    private record LabelReadiness(String orderStatus,String labelUrl,String printStatus,String printType,boolean supportsLabelTemplate){}
    public record ShipCommand(String carrierCode,String trackingNo){}
    public record BatchItem(String orderNo,String carrierCode,String trackingNo){}
    public record BatchResult(String orderNo,boolean success,String code){}
}
