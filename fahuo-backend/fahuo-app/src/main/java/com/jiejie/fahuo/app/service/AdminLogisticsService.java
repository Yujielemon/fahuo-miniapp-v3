package com.jiejie.fahuo.app.service;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.system.service.OperationLogService;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.LocalDateTime;
import java.util.*;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;

@Service
public class AdminLogisticsService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final AdminOrderService orders;
    private final OperationLogService logs;
    private final Kuaidi100SmsService smsService;
    private final PackageSignedAggregator signedAggregator;
    private final AdminAftersaleService aftersale;
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(AdminLogisticsService.class);
    private final com.fasterxml.jackson.databind.ObjectMapper json=new com.fasterxml.jackson.databind.ObjectMapper();
    public AdminLogisticsService(JdbcTemplate jdbc,PlatformTransactionManager manager,AdminOrderService orders,OperationLogService logs){
        this(jdbc,manager,orders,logs,null);
    }
    public AdminLogisticsService(JdbcTemplate jdbc,PlatformTransactionManager manager,AdminOrderService orders,OperationLogService logs,Kuaidi100SmsService smsService){
        this(jdbc,manager,orders,logs,smsService,new PackageSignedAggregator(jdbc));
    }
    public AdminLogisticsService(JdbcTemplate jdbc,PlatformTransactionManager manager,AdminOrderService orders,OperationLogService logs,Kuaidi100SmsService smsService,PackageSignedAggregator signedAggregator){
        this(jdbc,manager,orders,logs,smsService,signedAggregator,null);
    }
    @org.springframework.beans.factory.annotation.Autowired
    public AdminLogisticsService(JdbcTemplate jdbc,PlatformTransactionManager manager,AdminOrderService orders,OperationLogService logs,Kuaidi100SmsService smsService,PackageSignedAggregator signedAggregator,AdminAftersaleService aftersale){
        this.jdbc=jdbc;this.tx=new TransactionTemplate(manager);this.orders=orders;this.logs=logs;this.smsService=smsService;
        this.signedAggregator=signedAggregator==null?new PackageSignedAggregator(jdbc):signedAggregator;
        this.aftersale=aftersale;
    }
    // V51 P1 refusal detection: a 300004 (signing failed) track whose text
    // says 拒收/拒签/退签 auto-creates a return-refund case (shipping fee
    // deducted, refund after inspection). Idempotent via the active case.
    static boolean isRefusal(java.util.List<com.jiejie.fahuo.app.wechat.WechatLogisticsGateway.Track> tracks){
        return tracks!=null&&tracks.stream().anyMatch(t->t.type()==300004&&t.description()!=null
            &&(t.description().contains("拒收")||t.description().contains("拒签")
               ||t.description().contains("退签")));
    }
    // Signed = any 300003 track (same predicate as the V49 signed SMS and
    // the MULTI package aggregation). Shared by callback/admin sync/consumer
    // refresh so the SINGLE completion rule cannot diverge per entry point.
    static boolean isSigned(java.util.List<com.jiejie.fahuo.app.wechat.WechatLogisticsGateway.Track> tracks){
        return tracks!=null&&tracks.stream().anyMatch(t->t.type()==300003);
    }
    private void linkRefusalCase(long m,long orderId,String carrier,String tracking){
        if(aftersale==null)return;
        try{
            Long caseId=aftersale.createSystemReturnCase(m,orderId,"REFUSAL",carrier,tracking,
                    "消费者拒收，退回验收后退款（扣寄出运费）");
            log.info("refusal linked aftersale caseId={} orderId={} tracking={}",caseId,orderId,tracking);
        }catch(RuntimeException ex){
            log.error("refusal aftersale linkage failed orderId={} tracking={}",orderId,tracking,ex);
        }
    }
    private static final String WAY="""
        SELECT l.id,l.task_id,o.order_no,l.provider,l.provider_order_no,l.carrier_code,l.tracking_no,l.status,l.label_sha256,
          l.label_url,l.label_order_status,l.print_status,l.cancel_status,l.kuaidi100_task_id,
          l.sync_status,l.track_at,l.created_at,t.status AS task_status,
          (SELECT j.status FROM logistics_provider_job j WHERE j.merchant_id=l.merchant_id
             AND j.waybill_id=l.id AND j.job_type='TRACK_SUBSCRIBE' LIMIT 1) AS subscription_status
        FROM logistics_waybill l JOIN shipping_task t ON t.merchant_id=l.merchant_id AND t.id=l.task_id
        JOIN sales_order o ON o.merchant_id=t.merchant_id AND o.id=t.order_id
        """;
    // claim_stale mirrors PRINT_CLAIM_RECOVERY_MIN_MINUTES (10): a CLAIMED
    // job older than that is flagged for the operator reminder list. It is a
    // read-only flag only -- nothing auto-transitions a stale claim.
    private static final String JOB="""
        SELECT id,waybill_id,mode,status,label_sha256,reason,created_by,claimed_by,claim_at,result_note,finished_at,created_at,
          (status='CLAIMED' AND claim_at IS NOT NULL AND claim_at<=NOW(3)-INTERVAL 10 MINUTE) AS claim_stale
        FROM logistics_print_job
        """;
    public Page<Waybill> waybills(long m,String no,int page,int size){
        page(page,size);List<Object> a=new ArrayList<>();a.add(m);String where=" WHERE l.merchant_id=?";
        if(no!=null&&!no.isBlank()){if(no.length()>32)bad("LOGISTICS_QUERY","订单号无效");where+=" AND o.order_no=?";a.add(no.trim());}
        long total=jdbc.queryForObject("SELECT COUNT(*) FROM logistics_waybill l JOIN shipping_task t ON t.merchant_id=l.merchant_id AND t.id=l.task_id JOIN sales_order o ON o.merchant_id=t.merchant_id AND o.id=t.order_id"+where,Long.class,a.toArray());
        a.add(size);a.add((long)(page-1)*size);
        return new Page<>(jdbc.query(WAY+where+" ORDER BY l.id DESC LIMIT ? OFFSET ?",(r,n)->mapWay(r),a.toArray()),total);
    }
    public Waybill register(long m,long actor,Register c){
        if(c==null||c.orderNo()==null||c.orderNo().isBlank()||c.orderNo().length()>32||c.provider()==null
            ||!Set.of("WECHAT","EXTERNAL").contains(c.provider())||c.providerOrderNo()==null||!c.providerOrderNo().matches("[A-Za-z0-9._:-]{1,128}")
            ||c.carrierCode()==null||c.trackingNo()==null||!c.trackingNo().trim().matches("[A-Za-z0-9-]{5,64}"))
            bad("LOGISTICS_REGISTER","外部运单登记参数无效");
        final String carrierCode;
        try { carrierCode=com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsHttpClient.toKuaidi100Code(c.carrierCode()); }
        catch(IllegalArgumentException ex) { bad("LOGISTICS_REGISTER","快递公司编码无效"); return null; }
        Integer carrierEnabled=jdbc.query("SELECT COUNT(*) FROM logistics_carrier WHERE carrier_code=? AND status=1",
                r->r.next()?r.getInt(1):0,carrierCode);
        if(carrierEnabled==null||carrierEnabled==0)bad("LOGISTICS_REGISTER","快递公司编码未在启用的承运商字典中");
        final String legacyCarrierCode=com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsHttpClient.fromKuaidi100Code(carrierCode);
        String tracking=c.trackingNo().trim().toUpperCase(Locale.ROOT);
        try{return tx.execute(s->{
            Long oid=SalesOrderLock.idByNumber(jdbc,m,c.orderNo());
            if(oid==null)missing();
            Task t=jdbc.query("SELECT id,status,carrier_code,tracking_no FROM shipping_task WHERE merchant_id=? AND order_id=? FOR UPDATE",
                r->r.next()?new Task(r.getLong(1),r.getString(2),r.getString(3),r.getString(4)):null,m,oid);
            if(t==null||!Set.of("PACKED","SHIPPED").contains(t.status()))bad("LOGISTICS_TASK","仅已打包或已发货订单可登记运单");
            if("PACKED".equals(t.status()))orders.requireFulfillable(m,c.orderNo());
            if("SHIPPED".equals(t.status())){
                String taskCarrier=t.carrier();
                try{taskCarrier=com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsHttpClient.toKuaidi100Code(taskCarrier);}
                catch(IllegalArgumentException ignored){}
                if(!Objects.equals(taskCarrier,carrierCode)||!Objects.equals(t.tracking(),tracking))
                    bad("LOGISTICS_TRACKING_MISMATCH","必须匹配已发货单号");
            }
            Waybill existing=jdbc.query(WAY+" WHERE l.merchant_id=? AND l.task_id=? AND l.status='ACTIVE' FOR UPDATE OF l",r->r.next()?mapWay(r):null,m,t.id());
            if(existing!=null){
                String existingCarrier;
                try{existingCarrier=com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsHttpClient.toKuaidi100Code(existing.carrierCode());}
                catch(IllegalArgumentException ignored){existingCarrier=existing.carrierCode();}
                if(existing.provider().equals(c.provider())&&existing.providerOrderNo().equals(c.providerOrderNo())
                        &&Objects.equals(existingCarrier,carrierCode)&&existing.trackingNo().equals(tracking))return existing;
                bad("LOGISTICS_ACTIVE_EXISTS","已有有效运单，须核实外部取消后作废");
            }
            var used=jdbc.query("""
                SELECT id FROM shipping_task
                WHERE merchant_id=? AND carrier_code IN (?,?) AND tracking_no=? AND id<>? FOR UPDATE
                """,(r,n)->r.getLong(1),m,carrierCode,legacyCarrierCode,tracking,t.id());
            if(!used.isEmpty())bad("LOGISTICS_DUPLICATE","物流单号已使用");
            jdbc.update("INSERT INTO logistics_waybill(merchant_id,task_id,provider,provider_order_no,carrier_code,tracking_no,created_by) VALUES(?,?,?,?,?,?,?)",
                    m,t.id(),c.provider(),c.providerOrderNo(),carrierCode,tracking,actor);
            long id=jdbc.queryForObject("SELECT LAST_INSERT_ID()",Long.class);
            log(m,actor,"REGISTER",id);
            return get(m,id);
        });}catch(DuplicateKeyException e){throw BusinessException.conflict("LOGISTICS_DUPLICATE","物流单号或有效运单已存在");}
    }

    public Waybill get(long m,long id){
        Waybill w=jdbc.query(WAY+" WHERE l.merchant_id=? AND l.id=?",r->r.next()?mapWay(r):null,m,id);
        if(w==null)missing();return w;
    }
    // Order -> shipping task -> waybill; serialize with shipping, refund and print changes.
    private Waybill lock(long m,long id){
        Long orderId=jdbc.query("""
            SELECT t.order_id FROM logistics_waybill l JOIN shipping_task t ON t.merchant_id=l.merchant_id AND t.id=l.task_id
            WHERE l.merchant_id=? AND l.id=?
            """,r->r.next()?r.getLong(1):null,m,id);
        if(orderId==null)missing();
        if(SalesOrderLock.byId(jdbc,m,orderId,"id",r->r.next()?r.getLong(1):null)==null)missing();
        jdbc.query("SELECT id FROM shipping_task WHERE merchant_id=? AND order_id=? FOR UPDATE",r->r.next()?r.getLong(1):null,m,orderId);
        Waybill w=jdbc.query(WAY+" WHERE l.merchant_id=? AND l.id=? FOR UPDATE OF l",r->r.next()?mapWay(r):null,m,id);
        if(w==null)missing();return w;
    }
    private void ready(Waybill w){
        if(!"ACTIVE".equals(w.status())||!"PACKED".equals(w.taskStatus()))bad("LOGISTICS_NOT_PRINTABLE","仅有效且未发货的已打包运单允许打印");
    }
    public Waybill upload(long m,long id,long actor,byte[] bytes){
        // This is an opaque provider PDF attachment, NOT a renderer or malware scan.
        if(bytes==null||bytes.length<16||bytes.length>2*1024*1024
            ||!new String(bytes,0,5,StandardCharsets.US_ASCII).equals("%PDF-")
            ||!new String(bytes,Math.max(0,bytes.length-1024),Math.min(1024,bytes.length),StandardCharsets.US_ASCII).contains("%%EOF"))
            throw BusinessException.badRequest("LOGISTICS_PDF_INVALID","仅接受2MiB以内的平台原始PDF面单");
        String hash;
        try{hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}catch(Exception e){throw new IllegalStateException("面单摘要失败");}
        return tx.execute(s->{
            Waybill w=lock(m,id);ready(w);orders.requireFulfillable(m,w.orderNo());
            if(w.labelSha256()!=null){if(w.labelSha256().equals(hash))return w;bad("LOGISTICS_LABEL_IMMUTABLE","面单已登记，不允许覆盖");}
            jdbc.update("UPDATE logistics_waybill SET label_pdf=?,label_sha256=? WHERE merchant_id=? AND id=?",bytes,hash,m,id);
            log(m,actor,"UPLOAD_PDF",id);return get(m,id);
        });
    }
    public Waybill voidExternal(long m,long id,long actor,String note){
        note=note(note);String reason=note;
        return tx.execute(s->{
            Waybill w=lock(m,id);
            if("KUAIDI100".equals(w.provider()))
                bad("KUAIDI100_CANCEL_REQUIRED","快递100电子面单必须先调用在线取消接口，不允许仅作本地作废");
            if("VOID".equals(w.status()))return w;
            if("SHIPPED".equals(w.taskStatus()))bad("LOGISTICS_SHIPPED","已发货运单不可作废");
            if(!jdbc.query("SELECT id FROM logistics_print_job WHERE merchant_id=? AND waybill_id=? AND status='CLAIMED' FOR UPDATE",(r,n)->r.getLong(1),m,id).isEmpty())
                bad("LOGISTICS_PRINT_IN_PROGRESS","先核实已领取的打印任务");
            jdbc.update("UPDATE logistics_print_job SET status='CANCELLED',result_note='运单作废',finished_at=NOW(3) WHERE merchant_id=? AND waybill_id=? AND status='QUEUED'",m,id);
            jdbc.update("UPDATE logistics_waybill SET status='VOID',void_reason=?,label_pdf=NULL WHERE merchant_id=? AND id=?",reason,m,id);
            log(m,actor,"VOID_EXTERNAL",id);return get(m,id);
        });
    }
    public Page<PrintJob> jobs(long m,String mode,String status,int page,int size){
        page(page,size);List<Object> a=new ArrayList<>();a.add(m);String where=" WHERE merchant_id=?";
        if(mode!=null&&!mode.isBlank()){if(!Set.of("LOCAL","CLOUD").contains(mode))bad("LOGISTICS_QUERY","打印模式无效");where+=" AND mode=?";a.add(mode);}
        if(status!=null&&!status.isBlank()){if(!Set.of("QUEUED","CLAIMED","SUBMITTED","UNKNOWN","CANCELLED").contains(status))bad("LOGISTICS_QUERY","打印状态无效");where+=" AND status=?";a.add(status);}
        long total=jdbc.queryForObject("SELECT COUNT(*) FROM logistics_print_job"+where,Long.class,a.toArray());a.add(size);a.add((long)(page-1)*size);
        return new Page<>(jdbc.query(JOB+where+" ORDER BY id DESC LIMIT ? OFFSET ?",(r,n)->mapJob(r),a.toArray()),total);
    }
    public PrintJob enqueue(long m,long actor,PrintCommand c){
        if(c==null||c.waybillId()==null||c.mode()==null||!Set.of("LOCAL","CLOUD").contains(c.mode())||c.requestKey()==null||!c.requestKey().matches("[A-Za-z0-9_-]{16,64}"))
            bad("LOGISTICS_PRINT_INVALID","打印任务参数无效");
        String reason=note(c.reason());
        try{return tx.execute(s->{
            Waybill w=lock(m,c.waybillId());
            PrintJob existing=jdbc.query(JOB+" WHERE merchant_id=? AND request_key=? FOR UPDATE",r->r.next()?mapJob(r):null,m,c.requestKey());
            if(existing!=null){if(existing.waybillId()==w.id()&&existing.mode().equals(c.mode())&&existing.createdBy()==actor&&existing.reason().equals(reason))return existing;bad("LOGISTICS_PRINT_KEY","请求编号冲突");}
            ready(w);orders.requireFulfillable(m,w.orderNo());
            if(w.labelSha256()==null)bad("LOGISTICS_LABEL_MISSING","先上传真实平台PDF面单");
            if(!jdbc.query("SELECT id FROM logistics_print_job WHERE merchant_id=? AND waybill_id=? AND status IN ('QUEUED','CLAIMED') FOR UPDATE",(r,n)->r.getLong(1),m,w.id()).isEmpty())
                bad("LOGISTICS_PRINT_PENDING","已有未完成打印任务，请先核实");
            jdbc.update("INSERT INTO logistics_print_job(merchant_id,waybill_id,request_key,mode,label_sha256,reason,created_by) VALUES(?,?,?,?,?,?,?)",m,w.id(),c.requestKey(),c.mode(),w.labelSha256(),reason,actor);
            long id=jdbc.queryForObject("SELECT LAST_INSERT_ID()",Long.class);
            logs.record(m,actor,"LOGISTICS","PRINT_ENQUEUE","PRINT_JOB",id,"创建面单打印任务",null,null);return job(m,id,false);
        });}catch(DuplicateKeyException e){throw BusinessException.conflict("LOGISTICS_PRINT_KEY","请求编号冲突，请查询打印任务");}
    }
    public PrintJob claim(long m,long id,long actor,String mode){
        return tx.execute(s->{
            PrintJob before=job(m,id,false);Waybill w=lock(m,before.waybillId());PrintJob j=job(m,id,true);
            if(!j.mode().equals(mode)||!"QUEUED".equals(j.status()))bad("LOGISTICS_PRINT_CLAIM","任务已领取或模式不匹配");
            ready(w);orders.requireFulfillable(m,w.orderNo());
            if(!Objects.equals(w.labelSha256(),j.labelSha256()))bad("LOGISTICS_LABEL_CHANGED","面单已变化");
            jdbc.update("UPDATE logistics_print_job SET status='CLAIMED',claimed_by=?,claim_at=NOW(3) WHERE merchant_id=? AND id=?",actor,m,id);
            logs.record(m,actor,"LOGISTICS","PRINT_CLAIM","PRINT_JOB",id,"领取打印任务",null,null);return job(m,id,false);
        });
    }
    public byte[] pdf(long m,long id,long actor,String mode){
        return tx.execute(s->{
            PrintJob before=job(m,id,false);Waybill w=lock(m,before.waybillId());PrintJob j=job(m,id,true);
            if(!j.mode().equals(mode)||!"CLAIMED".equals(j.status())||!Objects.equals(j.claimedBy(),actor))bad("LOGISTICS_PRINT_ACCESS","仅任务领取人可下载面单");
            ready(w);orders.requireFulfillable(m,w.orderNo());
            byte[] bytes=jdbc.query("SELECT label_pdf FROM logistics_waybill WHERE merchant_id=? AND id=?",r->r.next()?r.getBytes(1):null,m,w.id());
            if(bytes==null||!Objects.equals(w.labelSha256(),j.labelSha256()))bad("LOGISTICS_LABEL_CHANGED","面单不可用");
            logs.record(m,actor,"LOGISTICS","PRINT_DOWNLOAD","PRINT_JOB",id,"下载受控面单附件",null,null);return bytes;
        });
    }
    public PrintJob finish(long m,long id,long actor,String mode,Finish c){
        if(c==null||c.status()==null||!Set.of("SUBMITTED","UNKNOWN","CANCELLED").contains(c.status()))bad("LOGISTICS_PRINT_RESULT","结果无效");
        String note=note(c.note());
        return tx.execute(s->{
            PrintJob before=job(m,id,false);lock(m,before.waybillId());PrintJob j=job(m,id,true);
            if(!j.mode().equals(mode))bad("LOGISTICS_PRINT_ACCESS","模式不匹配");
            if("QUEUED".equals(j.status())&&"CANCELLED".equals(c.status())&&j.createdBy()==actor){
                // Cancelling an unclaimed job is safe.
            }else if("CLAIMED".equals(j.status())&&Objects.equals(j.claimedBy(),actor)&&!"CANCELLED".equals(c.status())){
                // SUBMITTED is spool/viewer acknowledgement only, never physical print proof.
            }else if(j.status().equals(c.status())&&Objects.equals(j.resultNote(),note)&&(Objects.equals(j.claimedBy(),actor)||j.createdBy()==actor))return j;
            else bad("LOGISTICS_PRINT_STATE","只能由领取人记录提交或未知结果；未领取可由创建人取消");
            jdbc.update("UPDATE logistics_print_job SET status=?,result_note=?,finished_at=NOW(3) WHERE merchant_id=? AND id=?",c.status(),note,m,id);
            logs.record(m,actor,"LOGISTICS","PRINT_RESULT","PRINT_JOB",id,"记录打印处理结果",null,null);
            return job(m,id,false);
        });
    }
    public Waybill sync(long m,long id,long actor,com.jiejie.fahuo.app.wechat.WechatLogisticsGateway gateway,String merchantCode){
        return sync(m,id,actor,gateway,null,merchantCode);
    }
    public Waybill sync(long m,long id,long actor,com.jiejie.fahuo.app.wechat.WechatLogisticsGateway gateway,
            com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsGateway kuaidi100,String merchantCode){
        boolean wechatEnabled=gateway!=null&&gateway.enabled();
        boolean kuaidiEnabled=kuaidi100!=null&&kuaidi100.enabled();
        if(!wechatEnabled&&!kuaidiEnabled)bad("LOGISTICS_SYNC_DISABLED","物流轨迹查询未启用");
        String key=UUID.randomUUID().toString();
        SyncInput input=tx.execute(s->{
            Waybill w=lock(m,id);
            if(!"ACTIVE".equals(w.status())||!"SHIPPED".equals(w.taskStatus()))bad("LOGISTICS_SYNC_SCOPE","仅已发货有效运单支持查询");
            boolean useWechat=wechatEnabled&&"WECHAT".equals(w.provider());
            if(!useWechat&&!kuaidiEnabled)bad("LOGISTICS_SYNC_DISABLED","快递100轨迹查询未启用，当前仅支持已启用微信物流运单");
            String openid=null,recipientPhone=null;
            if(useWechat){
                openid=jdbc.query("""
                    SELECT c.wx_openid FROM shipping_task t JOIN sales_order o ON o.merchant_id=t.merchant_id AND o.id=t.order_id
                    JOIN customer c ON c.merchant_id=o.merchant_id AND c.id=o.customer_id
                    JOIN sys_merchant m ON m.id=o.merchant_id AND m.status=1
                    WHERE t.merchant_id=? AND t.id=? AND t.carrier_code=? AND t.tracking_no=? AND m.merchant_code=?
                    """,r->r.next()?r.getString(1):null,m,w.taskId(),w.carrierCode(),w.trackingNo(),merchantCode);
                if(openid==null||openid.isBlank()){
                    if(!kuaidiEnabled)bad("LOGISTICS_SYNC_SCOPE","商家或微信身份不匹配");
                    useWechat=false;
                }
            }
            if(!useWechat){
                recipientPhone=jdbc.query("""
                    SELECT o.recipient_phone_snapshot FROM shipping_task t JOIN sales_order o ON o.merchant_id=t.merchant_id AND o.id=t.order_id
                    WHERE t.merchant_id=? AND t.id=?
                    """,r->r.next()?r.getString(1):null,m,w.taskId());
            }
            int changed=jdbc.update("""
                UPDATE logistics_waybill SET sync_at=NOW(3),sync_key=?,sync_status='QUERYING'
                WHERE merchant_id=? AND id=? AND (sync_at IS NULL OR sync_at<DATE_SUB(NOW(3),INTERVAL 60 SECOND))
                """,key,m,id);
            if(changed!=1)bad("LOGISTICS_SYNC_LIMIT","请勿频繁查询");
            log(m,actor,"TRACK_START",id);
            return new SyncInput(w.providerOrderNo(),openid,w.carrierCode(),w.trackingNo(),recipientPhone,useWechat);
        });
        String track=null;
        java.util.List<com.jiejie.fahuo.app.wechat.WechatLogisticsGateway.Track> fetched=null;
        try{
            String wechatCarrier=input.carrier();
            if(input.useWechat()) {
                try { wechatCarrier=com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsHttpClient.fromKuaidi100Code(input.carrier()); }
                catch(IllegalArgumentException ignored) { /* keep legacy WeChat carrier code for historical waybills */ }
            }
            var tracks=input.useWechat()
                ?gateway.path(input.providerNo(),input.openid(),wechatCarrier,input.tracking())
                :kuaidi100.query(input.carrier(),input.tracking(),input.recipientPhone());
            fetched=tracks;
            track=json.writeValueAsString(tracks);
        }catch(Exception ignored){}
        String result=track;
        java.util.List<com.jiejie.fahuo.app.wechat.WechatLogisticsGateway.Track> fetchedTracks=fetched;
        Waybill synced=tx.execute(s->{
            lock(m,id);
            int saved=0;
            if(result==null)jdbc.update("UPDATE logistics_waybill SET sync_status='FAILED' WHERE merchant_id=? AND id=? AND sync_key=?",m,id,key);
            else saved=jdbc.update("UPDATE logistics_waybill SET sync_status='SUCCESS',track_json=?,track_at=NOW(3) WHERE merchant_id=? AND id=? AND sync_key=?",result,m,id,key);
            // V45-6 W04: a signed observation on the admin sync path completes
            // the SINGLE order in the same transaction (callback parity).
            if(saved==1&&isSigned(fetchedTracks)){
                Long orderId=jdbc.query("""
                    SELECT t.order_id FROM logistics_waybill w
                    JOIN shipping_task t ON t.merchant_id=w.merchant_id AND t.id=w.task_id
                    WHERE w.merchant_id=? AND w.id=?
                    """,r->r.next()?r.getLong(1):null,m,id);
                if(orderId!=null)signedAggregator.completeSingleOrderOnSigned(m,orderId,"ADMIN_SYNC");
            }
            log(m,actor,result==null?"TRACK_FAILED":"TRACK_RESULT",id);
            return get(m,id);
        });
        if(result!=null&&isRefusal(fetched)){
            Long orderId=jdbc.query("""
                    SELECT t.order_id FROM logistics_waybill w
                    JOIN shipping_task t ON t.merchant_id=w.merchant_id AND t.id=w.task_id
                    WHERE w.merchant_id=? AND w.id=?
                    """,r->r.next()?r.getLong(1):null,m,id);
            if(orderId!=null)linkRefusalCase(m,orderId,synced.carrierCode(),synced.trackingNo());
        }
        return synced;
    }
    public Waybill syncByOrderNo(long m,String orderNo,long actor,com.jiejie.fahuo.app.wechat.WechatLogisticsGateway gateway,
            com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsGateway kuaidi100,String merchantCode){
        Long waybillId=tx.execute(s->{
            Long orderId=SalesOrderLock.idByNumber(jdbc,m,orderNo);
            if(orderId==null)throw BusinessException.notFound("ORDER_NOT_FOUND","订单不存在");
            Task t=jdbc.query("SELECT id,status,carrier_code,tracking_no FROM shipping_task WHERE merchant_id=? AND order_id=? FOR UPDATE",
                r->r.next()?new Task(r.getLong(1),r.getString(2),r.getString(3),r.getString(4)):null,m,orderId);
            if(t==null||!"SHIPPED".equals(t.status()))bad("LOGISTICS_SYNC_SCOPE","仅已发货订单支持同步物流轨迹");
            Long existing=jdbc.query("SELECT id FROM logistics_waybill WHERE merchant_id=? AND task_id=? AND status='ACTIVE' AND carrier_code=? AND tracking_no=? FOR UPDATE",
                r->r.next()?r.getLong(1):null,m,t.id(),t.carrier(),t.tracking());
            if(existing!=null)return existing;
            jdbc.update("INSERT IGNORE INTO logistics_waybill(merchant_id,task_id,provider,provider_order_no,carrier_code,tracking_no,created_by) VALUES(?,?,'EXTERNAL',?,?,?,?)",
                m,t.id(),orderNo,t.carrier(),t.tracking(),actor);
            Long created=jdbc.query("SELECT id FROM logistics_waybill WHERE merchant_id=? AND task_id=? AND status='ACTIVE' AND carrier_code=? AND tracking_no=?",
                r->r.next()?r.getLong(1):null,m,t.id(),t.carrier(),t.tracking());
            if(created==null)bad("LOGISTICS_NOT_FOUND","未能登记运单记录");
            return created;
        });
        return sync(m,waybillId,actor,gateway,kuaidi100,merchantCode);
    }
    public boolean applyKuaidi100Callback(String merchantCode,com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsGateway.CallbackPayload payload){
        if(payload==null||payload.tracks()==null)return false;
        final String trackJson;
        try{trackJson=json.writeValueAsString(payload.tracks());}
        catch(Exception ex){throw new IllegalStateException("序列化物流轨迹失败",ex);}
        final String eventHash;
        try{
            eventHash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest((payload.carrierCode()+"|"+payload.trackingNo()+"|"+trackJson).getBytes(StandardCharsets.UTF_8)));
        }catch(Exception ex){throw new IllegalStateException("物流回调摘要计算失败",ex);}
        Object[] refusal=new Object[4];
        boolean applied=Boolean.TRUE.equals(tx.execute(s->{
            Long merchantId=jdbc.query("SELECT id FROM sys_merchant WHERE merchant_code=? AND status=1",
                r->r.next()?r.getLong(1):null,merchantCode);
            if(merchantId==null)return false;
            int inserted=jdbc.update("""
                INSERT IGNORE INTO logistics_callback_event
                (merchant_id,event_type,event_hash,carrier_code,tracking_no,event_status)
                VALUES(?,'TRACK',?,?,?,'RECEIVED')
                """,merchantId,eventHash,payload.carrierCode(),payload.trackingNo());
            if(inserted!=1){
                String old=jdbc.query("SELECT event_status FROM logistics_callback_event WHERE merchant_id=? AND event_hash=?",
                    r->r.next()?r.getString(1):null,merchantId,eventHash);
                if("MATCHED".equals(old))return true;
                if(!"UNMATCHED".equals(old))return false;
            }
            String canonical=com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsHttpClient.toKuaidi100Code(payload.carrierCode());
            // P0-5 unified lock order: locate the SINGLE candidate without
            // locks, then lock sales_order -> shipping_task -> waybill (the
            // same order aftersale/cancel/admin-sync use). Locking the
            // waybill/task first and the order last (completeSingleOrderOnSigned)
            // inverted that order and could deadlock against an order-first
            // path that next locks task/waybill. The callback event row above
            // is a fresh insert held by no other path, so dedupe stays first.
            Object[] singleLocator=jdbc.query("""
                SELECT l.id,l.task_id,t.order_id,o.order_no FROM logistics_waybill l
                JOIN shipping_task t ON t.merchant_id=l.merchant_id AND t.id=l.task_id
                JOIN sales_order o ON o.merchant_id=t.merchant_id AND o.id=t.order_id
                WHERE l.merchant_id=? AND l.carrier_code IN (?,?) AND l.tracking_no=?
                  AND l.status='ACTIVE' AND t.status='SHIPPED'
                LIMIT 1
                """,r->r.next()?new Object[]{r.getLong(1),r.getLong(2),r.getLong(3),r.getString(4)}:null,
                merchantId,payload.carrierCode(),canonical,payload.trackingNo());
            Long waybillId=null;
            if(singleLocator!=null){
                SalesOrderLock.byNumber(jdbc,merchantId,(String)singleLocator[3],"id",
                    r->r.next()?r.getLong(1):null);
                String taskStatus=jdbc.query("""
                    SELECT status FROM shipping_task
                    WHERE merchant_id=? AND id=? AND order_id=? FOR UPDATE
                    """,r->r.next()?r.getString(1):null,
                    merchantId,singleLocator[1],singleLocator[2]);
                // Re-validate ownership/validity under the locks: the
                // unlocked locate may have raced a void/cancel.
                waybillId="SHIPPED".equals(taskStatus)?jdbc.query("""
                    SELECT l.id FROM logistics_waybill l
                    WHERE l.merchant_id=? AND l.id=? AND l.task_id=?
                      AND l.carrier_code IN (?,?) AND l.tracking_no=? AND l.status='ACTIVE'
                    FOR UPDATE
                    """,r->r.next()?r.getLong(1):null,merchantId,singleLocator[0],singleLocator[1],
                    payload.carrierCode(),canonical,payload.trackingNo()):null;
                if(waybillId==null){
                    // Candidate changed under the locks. Do not fall through
                    // to the MULTI branch while holding this order lock (it
                    // could lock a second order); leave the event UNMATCHED
                    // so redelivery re-locates from scratch.
                    jdbc.update("UPDATE logistics_callback_event SET event_status='UNMATCHED',processed_at=NULL WHERE merchant_id=? AND event_hash=?",
                        merchantId,eventHash);
                    return false;
                }
            }
            if(waybillId==null){
                PackageTrackLocator locator=jdbc.query("""
                    SELECT f.id,f.order_id,o.order_no,p.id,w.id
                    FROM logistics_package_waybill w
                    JOIN logistics_package p ON p.merchant_id=w.merchant_id
                      AND p.fulfillment_id=w.fulfillment_id AND p.id=w.package_id
                    JOIN order_fulfillment f ON f.merchant_id=p.merchant_id AND f.id=p.fulfillment_id
                    JOIN sales_order o ON o.merchant_id=f.merchant_id AND o.id=f.order_id
                    WHERE w.merchant_id=? AND w.carrier_code IN (?,?) AND w.tracking_no=?
                      AND w.status='ACTIVE' AND p.status IN ('SHIPPED','SIGNED')
                    LIMIT 1
                    """,r->r.next()?new PackageTrackLocator(r.getLong(1),r.getLong(2),r.getString(3),r.getLong(4),r.getLong(5)):null,
                    merchantId,payload.carrierCode(),canonical,payload.trackingNo());
                Long packageWaybillId=null;
                if(locator!=null) {
                    SalesOrderLock.byNumber(jdbc,merchantId,locator.orderNo(),"id",r->r.next()?r.getLong(1):null);
                    jdbc.query("""
                        SELECT id FROM order_fulfillment WHERE merchant_id=? AND id=? AND order_id=? FOR UPDATE
                        """,r->{if(r.next())return r.getLong(1);return null;},merchantId,locator.fulfillmentId(),locator.orderId());
                    jdbc.query("""
                        SELECT id FROM logistics_package WHERE merchant_id=? AND fulfillment_id=? AND id=? FOR UPDATE
                        """,r->{if(r.next())return r.getLong(1);return null;},merchantId,locator.fulfillmentId(),locator.packageId());
                    packageWaybillId=jdbc.query("""
                        SELECT id FROM logistics_package_waybill WHERE merchant_id=? AND id=? AND status='ACTIVE' FOR UPDATE
                        """,r->r.next()?r.getLong(1):null,merchantId,locator.waybillId());
                }
                if(packageWaybillId==null){
                    jdbc.update("UPDATE logistics_callback_event SET event_status='UNMATCHED',processed_at=NULL WHERE merchant_id=? AND event_hash=?",
                        merchantId,eventHash);
                    return false;
                }
                // Package tracking callback wins over any in-flight manual query.
                String callbackKey=UUID.randomUUID().toString();
                jdbc.update("""
                    UPDATE logistics_package_waybill SET sync_at=NOW(3),sync_key=?,sync_status='SUCCESS',
                    track_json=?,track_at=NOW(3),provider_error_code=NULL,provider_error_message=NULL
                    WHERE merchant_id=? AND id=? AND status='ACTIVE'
                    """,callbackKey,trackJson,merchantId,packageWaybillId);
                // Signed = any 300003 track (same predicate as the V49 signed SMS).
                // The previous latest-by-time rule could be undone by a later
                // non-signed trace and then never advance.
                if(payload.tracks().stream().anyMatch(t->t.type()==300003)) {
                    String packageNo=jdbc.query("""
                        SELECT package_no FROM logistics_package
                        WHERE merchant_id=? AND fulfillment_id=? AND id=?
                        """,r->r.next()?r.getString(1):null,merchantId,locator.fulfillmentId(),locator.packageId());
                    try {
                        signedAggregator.aggregateSigned(merchantId,locator.fulfillmentId(),locator.orderId(),
                            locator.orderNo(),locator.packageId(),packageNo,"TRACK_CALLBACK");
                    } catch(RuntimeException aggregationFailure) {
                        // Aggregation pre-validates before writing, so nothing is
                        // half-advanced. Keep the track data, leave the event
                        // UNMATCHED and answer 503: the provider redelivers the
                        // same payload, which re-runs aggregation once the
                        // inconsistent state is repaired (manual syncTrack also
                        // re-runs it). Marking MATCHED here would dedupe the
                        // redelivery and strand the order uncompleted.
                        log.error("[{}/{}] signed aggregation failed in track callback; "
                            + "track persisted, event left UNMATCHED for redelivery",
                            locator.orderNo(),packageNo,aggregationFailure);
                        jdbc.update("UPDATE logistics_callback_event SET event_status='UNMATCHED',processed_at=NULL WHERE merchant_id=? AND event_hash=?",
                            merchantId,eventHash);
                        return false;
                    }
                }
                jdbc.update("UPDATE logistics_callback_event SET event_status='MATCHED',processed_at=NOW(3) WHERE merchant_id=? AND event_hash=?",
                    merchantId,eventHash);
                if(isRefusal(payload.tracks())){
                    refusal[0]=merchantId;refusal[1]=locator.orderId();
                    refusal[2]=payload.carrierCode();refusal[3]=payload.trackingNo();
                }
                return true;
            }
            // A callback supersedes any in-flight manual query so stale query results cannot overwrite it.
            String callbackKey=UUID.randomUUID().toString();
            jdbc.update("""
                UPDATE logistics_waybill SET sync_at=NOW(3),sync_key=?,sync_status='SUCCESS',track_json=?,track_at=NOW(3)
                WHERE merchant_id=? AND id=? AND status='ACTIVE'
                """,callbackKey,trackJson,merchantId,waybillId);
            // V49: a signed track (actionType 300003) in the callback is the
            // clean trigger for the signed SMS. The outbox insert is deduped
            // per waybill, and manual refreshes do not trigger it.
            if(smsService!=null&&isSigned(payload.tracks())){
                smsService.enqueueSignedSms(merchantId,waybillId);
            }
            // V45-6 W04: SINGLE orders complete on the signed callback, in
            // the same transaction as the track persistence (MULTI parity).
            if(isSigned(payload.tracks())){
                Long signedOrderId=jdbc.query("""
                    SELECT t.order_id FROM logistics_waybill w
                    JOIN shipping_task t ON t.merchant_id=w.merchant_id AND t.id=w.task_id
                    WHERE w.merchant_id=? AND w.id=?
                    """,r->r.next()?r.getLong(1):null,merchantId,waybillId);
                if(signedOrderId!=null)
                    signedAggregator.completeSingleOrderOnSigned(merchantId,signedOrderId,"TRACK_CALLBACK");
            }
            jdbc.update("UPDATE logistics_callback_event SET event_status='MATCHED',processed_at=NOW(3) WHERE merchant_id=? AND event_hash=?",
                merchantId,eventHash);
            if(isRefusal(payload.tracks())){
                Long orderId=jdbc.query("""
                        SELECT t.order_id FROM logistics_waybill w
                        JOIN shipping_task t ON t.merchant_id=w.merchant_id AND t.id=w.task_id
                        WHERE w.merchant_id=? AND w.id=?
                        """,r->r.next()?r.getLong(1):null,merchantId,waybillId);
                if(orderId!=null){
                    refusal[0]=merchantId;refusal[1]=orderId;
                    refusal[2]=payload.carrierCode();refusal[3]=payload.trackingNo();
                }
            }
            return true;
        }));
        if(applied&&refusal[0]!=null)
            linkRefusalCase((Long)refusal[0],(Long)refusal[1],(String)refusal[2],(String)refusal[3]);
        return applied;
    }
    private record PackageTrackLocator(long fulfillmentId,long orderId,String orderNo,long packageId,long waybillId){}
    private record SyncInput(String providerNo,String openid,String carrier,String tracking,String recipientPhone,boolean useWechat){}
    // V6-03: a CLAIMED job whose claimer/agent went silent (crash, lost
    // finish write-back) otherwise blocks enqueue and waybill void forever.
    // Recovery is a manual, audited operator attestation after checking the
    // print queue, printer and paper output. There is deliberately no
    // timeout auto-transition to UNKNOWN, no auto-reprint and no shipment
    // side effect; the claimer may still retry the result write-back via
    // finish() until a recovery disposition is recorded, after which a late
    // receipt conflicts instead of overwriting it.
    public static final int PRINT_CLAIM_RECOVERY_MIN_MINUTES=10;
    public PrintJob recoverClaimed(long m,long id,long actor,RecoverPrint c){
        if(c==null||c.outcome()==null||!Set.of("SUBMITTED","UNKNOWN","CANCELLED").contains(c.outcome()))
            bad("LOGISTICS_PRINT_RESULT","恢复结果无效：须为已确认输出、结果未知或确认未输出");
        String note=note(c.note());
        return tx.execute(s->{
            // Same order->task->waybill->job lock chain as finish(), so a
            // concurrent late receipt and a manual recovery serialize and
            // exactly one disposition wins.
            PrintJob before=job(m,id,false);lock(m,before.waybillId());PrintJob j=job(m,id,true);
            if(!"CLAIMED".equals(j.status())){
                // Idempotent retry of the same attestation after a lost
                // response (audit row proves it was a recovery, not the
                // claimer's own receipt); anything else is a conflict.
                Integer audited=jdbc.queryForObject("""
                    SELECT COUNT(*) FROM sys_operation_log
                    WHERE merchant_id=? AND action='PRINT_RECOVER' AND target_id=?
                    """,Integer.class,m,id);
                if(audited!=null&&audited>0&&j.status().equals(c.outcome())
                        &&Objects.equals(j.resultNote(),note))return j;
                bad("LOGISTICS_PRINT_STATE","仅已领取未回写的打印任务可人工核实恢复");
            }
            LocalDateTime dbNow=jdbc.queryForObject("SELECT NOW(3)",LocalDateTime.class);
            if(j.claimAt()==null||j.claimAt().plusMinutes(PRINT_CLAIM_RECOVERY_MIN_MINUTES).isAfter(dbNow))
                bad("LOGISTICS_PRINT_CLAIM_FRESH","领取未满"+PRINT_CLAIM_RECOVERY_MIN_MINUTES
                    +"分钟，领取人或打印代理可能仍在处理，先联系核实，不要重复打印");
            int changed=jdbc.update("UPDATE logistics_print_job SET status=?,result_note=?,finished_at=NOW(3) WHERE merchant_id=? AND id=? AND status='CLAIMED'",
                    c.outcome(),note,m,id);
            if(changed!=1)bad("LOGISTICS_PRINT_STATE","打印任务状态已变化，请刷新后重新核对");
            String audit="人工核实恢复已领取打印任务 outcome="+c.outcome()
                +" claimedBy="+j.claimedBy()+" claimAt="+j.claimAt()+" note="+note;
            logs.record(m,actor,"LOGISTICS","PRINT_RECOVER","PRINT_JOB",id,
                    audit.length()>255?audit.substring(0,255):audit,null,null);
            return job(m,id,false);
        });
    }
    public PrintJob cancelQueued(long m,long id,long actor,String note){
        PrintJob j=job(m,id,false);
        return finish(m,id,actor,j.mode(),new Finish("CANCELLED",note));
    }
    private PrintJob job(long m,long id,boolean lock){PrintJob j=jdbc.query(JOB+" WHERE merchant_id=? AND id=?"+(lock?" FOR UPDATE":""),r->r.next()?mapJob(r):null,m,id);if(j==null)missing();return j;}
    private void page(int p,int s){if(p<1||p>100000||s<1||s>100)bad("LOGISTICS_PAGE","分页参数无效");}
    private String note(String s){if(s==null||s.isBlank()||s.length()>255)bad("LOGISTICS_NOTE","请填写1至255字处理说明");return s.trim();}
    private void log(long m,long actor,String action,long id){logs.record(m,actor,"LOGISTICS",action,"WAYBILL",id,"物流面单操作",null,null);}
    private void bad(String code,String msg){throw BusinessException.conflict(code,msg);}
    private void missing(){throw BusinessException.notFound("LOGISTICS_NOT_FOUND","物流任务不存在");}
    private Waybill mapWay(java.sql.ResultSet r)throws java.sql.SQLException{return new Waybill(r.getLong(1),r.getLong(2),r.getString(3),r.getString(4),r.getString(5),r.getString(6),r.getString(7),r.getString(8),r.getString(9),r.getString(10),r.getString(11),r.getString(12),r.getString(13),r.getString(14),r.getString(15),r.getObject(16,LocalDateTime.class),r.getObject(17,LocalDateTime.class),r.getString(18),r.getString(19));}
    private PrintJob mapJob(java.sql.ResultSet r)throws java.sql.SQLException{return new PrintJob(r.getLong(1),r.getLong(2),r.getString(3),r.getString(4),r.getString(5),r.getString(6),r.getLong(7),r.getObject(8,Long.class),r.getObject(9,LocalDateTime.class),r.getString(10),r.getObject(11,LocalDateTime.class),r.getObject(12,LocalDateTime.class),r.getBoolean(13));}
    private record Task(long id,String status,String carrier,String tracking){}
    public record Register(String orderNo,String provider,String providerOrderNo,String carrierCode,String trackingNo){}
    public record Waybill(long id,long taskId,String orderNo,String provider,String providerOrderNo,String carrierCode,String trackingNo,
        String status,String labelSha256,String labelUrl,String labelOrderStatus,String printStatus,String cancelStatus,
        String kuaidi100TaskId,String syncStatus,LocalDateTime trackAt,LocalDateTime createdAt,String taskStatus,String subscriptionStatus){}
    public record PrintCommand(Long waybillId,String mode,String requestKey,String reason){}
    public record Finish(String status,String note){}
    public record RecoverPrint(String outcome,String note){}
    public record PrintJob(long id,long waybillId,String mode,String status,String labelSha256,String reason,long createdBy,Long claimedBy,LocalDateTime claimAt,String resultNote,LocalDateTime finishedAt,LocalDateTime createdAt,boolean claimStale){}
    public record Page<T>(List<T> items,long total){}
}
