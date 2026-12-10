package com.jiejie.fahuo.app.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.logistics.Kuaidi100CredentialCipher;
import com.jiejie.fahuo.app.logistics.Kuaidi100ElectronicWaybillClient;
import com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsHttpClient;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.system.service.OperationLogService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Service
public class Kuaidi100LabelService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final AdminOrderService orders;
    private final Kuaidi100AccountService accounts;
    private final Kuaidi100ElectronicWaybillClient client;
    private final Kuaidi100CredentialCipher cipher;
    private final OperationLogService logs;
    private final ObjectMapper json;
    private final String merchantCode;
    private final String labelCallbackUrl;
    private final String callbackSalt;

    public Kuaidi100LabelService(JdbcTemplate jdbc, PlatformTransactionManager manager, AdminOrderService orders,
            Kuaidi100AccountService accounts, Kuaidi100ElectronicWaybillClient client, Kuaidi100CredentialCipher cipher,
            OperationLogService logs, ObjectMapper json,
            @Value("${fahuo.consumer.merchant-code:fahuo}") String merchantCode,
            @Value("${fahuo.logistics.kuaidi100.label-callback-url:}") String labelCallbackUrl,
            @Value("${fahuo.logistics.kuaidi100.salt:}") String callbackSalt) {
        this.jdbc=jdbc;this.tx=new TransactionTemplate(manager);this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);this.orders=orders;this.accounts=accounts;
        this.client=client;this.cipher=cipher;this.logs=logs;this.json=json==null?new ObjectMapper():json;
        this.merchantCode=merchantCode;this.labelCallbackUrl=trim(labelCallbackUrl);this.callbackSalt=trim(callbackSalt);
    }

    public LabelView createLabel(long merchantId,long actor,CreateLabelCommand command) {
        validate(command);
        String normalizedCarrier=normalizeCarrier(command.carrierCode());
        if(!Objects.equals(normalizedCarrier,command.carrierCode())) {
            command=new CreateLabelCommand(command.orderNo(),normalizedCarrier,command.requestKey(),
                    command.weight(),command.cargo(),command.remark());
        }
        if(!client.enabled()) bad("KUAIDI100_LABEL_DISABLED","快递100电子面单 API 未启用或缺少企业版 Key/Secret");
        LabelView byKey=findByRequestKey(merchantId,command.requestKey(),command.orderNo());
        if(byKey!=null)return byKey;

        Long warehouseId=jdbc.query("""
                SELECT o.warehouse_id FROM sales_order o
                WHERE o.merchant_id=? AND o.order_no=?
                """,r->r.next()?r.getLong(1):null,merchantId,command.orderNo());
        if(warehouseId==null) throw BusinessException.notFound("ORDER_NOT_FOUND","订单不存在");
        List<Kuaidi100AccountService.ResolvedPolicy> candidates =
                accounts.resolvePolicies(merchantId,warehouseId,command.carrierCode());
        if(candidates.isEmpty()) bad("KUAIDI100_POLICY_NOT_FOUND",
                command.carrierCode()==null||command.carrierCode().isBlank()
                        ?"该仓库没有启用可自动选择的快递账号策略"
                        :"该仓库没有配置此快递公司的可用电子面单账号");

        Kuaidi100ElectronicWaybillClient.ProviderRejectedException lastRejected=null;
        for(Kuaidi100AccountService.ResolvedPolicy candidate:candidates) {
            PreparedAttempt prepared=prepareAttempt(merchantId,actor,command,candidate);
            if(prepared.existingWaybillId()!=null)return getWaybill(merchantId,prepared.existingWaybillId());
            final Map<String,Object> parameters;
            try {
                parameters=orderParameters(prepared,command);
                storeEncryptedRequest(merchantId,prepared.labelOrderId(),parameters);
            } catch(RuntimeException localFailure) {
                markAttempt(merchantId,prepared.labelOrderId(),"FAILED","LOCAL_VALIDATION",
                        localFailure.getMessage(),null);
                throw localFailure;
            }
            try {
                Kuaidi100ElectronicWaybillClient.LabelOrderResponse response=client.order(parameters);
                return persistSuccess(merchantId,actor,prepared,response);
            } catch(Kuaidi100ElectronicWaybillClient.ProviderRejectedException rejected) {
                markAttempt(merchantId,prepared.labelOrderId(),"FAILED",rejected.providerCode(),rejected.getMessage(),null);
                lastRejected=rejected;
                // Only a definitive provider rejection is safe for trying the next configured carrier.
                if(command.carrierCode()!=null&&!command.carrierCode().isBlank())throw BusinessException.conflict(
                        "KUAIDI100_LABEL_REJECTED","快递100拒绝下单："+rejected.getMessage());
            } catch(RuntimeException unknown) {
                markAttempt(merchantId,prepared.labelOrderId(),"UNKNOWN","NETWORK_UNKNOWN",
                        "下单结果未知，请先到快递100核对，不得直接重复下单",null);
                throw BusinessException.conflict("KUAIDI100_LABEL_UNKNOWN",
                        "快递100下单结果未知。为防止重复生成运单，系统已暂停自动重试，请先按订单编号到快递100核对。");
            }
        }
        throw BusinessException.conflict("KUAIDI100_ALL_CARRIERS_REJECTED",
                lastRejected==null?"所有候选快递均未能下单":"所有候选快递均拒绝下单，最后原因："+lastRejected.getMessage());
    }

    private PreparedAttempt prepareAttempt(long merchantId,long actor,CreateLabelCommand command,
            Kuaidi100AccountService.ResolvedPolicy candidate) {
        String attemptKey=command.requestKey()+"-"+candidate.carrierCode();
        String orderId=providerOrderId(merchantId,command.orderNo(),candidate.carrierCode(),command.requestKey());
        return tx.execute(status -> {
            OrderContext order=SalesOrderLock.byNumber(jdbc,merchantId,command.orderNo(),
                    "id,order_no,warehouse_id,order_status,payment_status,fulfillment_status,recipient_name_snapshot,recipient_phone_snapshot,CAST(address_snapshot AS CHAR)",
                    r->r.next()?new OrderContext(r.getLong(1),r.getString(2),r.getLong(3),r.getString(4),
                    r.getString(5),r.getString(6),r.getString(7),r.getString(8),r.getString(9)):null);
            if(order==null)throw BusinessException.notFound("ORDER_NOT_FOUND","订单不存在");
            Task task=jdbc.query("""
                    SELECT id,warehouse_id,status FROM shipping_task
                    WHERE merchant_id=? AND order_id=? FOR UPDATE
                    """,r->r.next()?new Task(r.getLong(1),r.getLong(2),r.getString(3)):null,
                    merchantId,order.id());
            if(task==null||!"PACKED".equals(task.status()))bad("KUAIDI100_LABEL_TASK_STATE","必须先创建发货任务并完成拣货、打包核对后才能申请电子面单");
            if(task.warehouseId()!=order.warehouseId())bad("KUAIDI100_WAREHOUSE_MISMATCH","发货任务仓库与订单仓库不一致");
            orders.requireFulfillable(merchantId,command.orderNo());

            String[] labelRequest=jdbc.query("""
                    SELECT id,status FROM logistics_label_order WHERE merchant_id=? AND task_id=?
                    AND status IN ('PENDING','UNKNOWN','SUCCESS') ORDER BY id DESC LIMIT 1 FOR UPDATE
                    """,r->r.next()?new String[]{r.getString(1),r.getString(2)}:null,merchantId,task.id());
            String[] active=jdbc.query("""
                    SELECT id,provider,carrier_code,cancel_status FROM logistics_waybill
                    WHERE merchant_id=? AND task_id=? AND status='ACTIVE' ORDER BY id FOR UPDATE
                    """,r->r.next()?new String[]{r.getString(1),r.getString(2),r.getString(3),r.getString(4)}:null,
                    merchantId,task.id());
            if(active!=null) {
                if("PENDING".equals(active[3])||"UNKNOWN".equals(active[3])||"SUCCESS".equals(active[3]))
                    bad("KUAIDI100_CANCEL_UNRESOLVED","当前运单正在取消、取消结果未知或状态不一致，请先核对");
                if("KUAIDI100".equals(active[1])){
                    if(labelRequest==null||!"SUCCESS".equals(labelRequest[1]))
                        bad("KUAIDI100_LABEL_REQUEST_STATE","已有快递100运单但申请记录未确认成功，请先核对");
                    if(command.carrierCode()!=null&&!command.carrierCode().isBlank()
                            &&!candidate.carrierCode().equals(active[2]))
                        bad("KUAIDI100_ACTIVE_CARRIER_MISMATCH","该订单已有其他快递公司的有效电子面单，请先取消原面单");
                    return PreparedAttempt.existing(Long.parseLong(active[0]));
                }
                bad("KUAIDI100_ACTIVE_WAYBILL","当前发货任务已有外部有效运单，请先核实并取消旧单");
            }
            if(labelRequest!=null)
                bad("KUAIDI100_LABEL_IN_PROGRESS","该发货任务已有处理中、结果未知或尚未关联有效运单的电子面单，请先核对");

            Long policy=jdbc.query("""
                    SELECT id FROM warehouse_logistics_policy
                    WHERE merchant_id=? AND id=? AND warehouse_id=? AND carrier_code=? AND account_id=? AND enabled=1
                    FOR UPDATE
                    """,r->r.next()?r.getLong(1):null,merchantId,candidate.policyId(),task.warehouseId(),
                    candidate.carrierCode(),candidate.accountId());
            if(policy==null)bad("KUAIDI100_POLICY_CHANGED","快递策略已变化，请刷新后重新申请");
            Map<String,String> credentials=accounts.credentialsForAccount(merchantId,candidate.accountId());
            accounts.validateCredentials(candidate.carrierCode(),credentials);
            Kuaidi100AccountService.SenderProfile sender=accounts.sender(merchantId,task.warehouseId());
            if(sender==null)bad("KUAIDI100_SENDER_NOT_CONFIGURED","请先为该仓库配置寄件人姓名、电话和完整地址");

            Long duplicate=jdbc.query("SELECT id FROM logistics_label_order WHERE merchant_id=? AND request_key=?",
                    r->r.next()?r.getLong(1):null,merchantId,attemptKey);
            if(duplicate!=null) {
                String oldStatus=jdbc.query("SELECT status FROM logistics_label_order WHERE merchant_id=? AND id=?",
                        r->r.next()?r.getString(1):null,merchantId,duplicate);
                if("SUCCESS".equals(oldStatus)) {
                    Long waybill=jdbc.query("SELECT id FROM logistics_waybill WHERE merchant_id=? AND provider_order_no=? AND status='ACTIVE'",
                            r->r.next()?r.getLong(1):null,merchantId,orderId);
                    if(waybill!=null)return PreparedAttempt.existing(waybill);
                }
                bad("KUAIDI100_REQUEST_KEY_USED","该请求编号已使用，请核对原请求或生成新的请求编号");
            }

            Map<String,Object> snapshot=new LinkedHashMap<>();
            snapshot.put("warehouseId",task.warehouseId());snapshot.put("carrierCode",candidate.carrierCode());
            snapshot.put("payType",candidate.payType());snapshot.put("expType",candidate.expType());
            snapshot.put("printType",candidate.printType());snapshot.put("templateId",candidate.templateId());
            snapshot.put("printerSiid",candidate.printerSiid());
            String snapshotJson=writeJson(snapshot);
            jdbc.update("""
                    INSERT INTO logistics_label_order
                    (merchant_id,task_id,request_key,order_id,carrier_code,account_id,status,request_snapshot,created_by)
                    VALUES(?,?,?,?,?,?,'PENDING',CAST(? AS JSON),?)
                    """,merchantId,task.id(),attemptKey,orderId,candidate.carrierCode(),candidate.accountId(),snapshotJson,actor);
            long labelOrderId=Objects.requireNonNull(jdbc.queryForObject("SELECT LAST_INSERT_ID()",Long.class));
            logs.record(merchantId,actor,"LOGISTICS","LABEL_ORDER_SUBMIT","SHIPPING_TASK",task.id(),
                    "提交快递100电子面单申请："+candidate.carrierCode(),null,null);
            return new PreparedAttempt(labelOrderId,task.id(),order.id(),order.orderNo(),task.warehouseId(),order.recipientName(),
                    order.recipientPhone(),order.addressSnapshot(),sender,candidate,credentials,orderId,null);
        });
    }

    private Map<String,Object> orderParameters(PreparedAttempt prepared,CreateLabelCommand command) {
        Kuaidi100AccountService.ResolvedPolicy policy=prepared.policy();
        Map<String,String> credentials=prepared.credentials();
        Map<String,Object> p=new LinkedHashMap<>();
        put(p,"partnerId",credentials.get("partnerId"));put(p,"partnerKey",credentials.get("partnerKey"));
        put(p,"partnerSecret",credentials.get("partnerSecret"));put(p,"partnerName",credentials.get("partnerName"));
        put(p,"net",credentials.get("net"));put(p,"tbNet",credentials.get("tbNet"));
        put(p,"code",credentials.get("code"));put(p,"checkMan",credentials.get("checkMan"));
        p.put("kuaidicom",policy.carrierCode());
        Map<String,Object> receiver=new LinkedHashMap<>();
        receiver.put("name",prepared.recipientName());
        receiver.put("mobile",prepared.recipientPhone());
        receiver.put("printAddr",recipientAddress(prepared.addressSnapshot()));
        p.put("recMan",receiver);
        Kuaidi100AccountService.SenderProfile sender=prepared.sender();
        Map<String,Object> senderNode=new LinkedHashMap<>();
        senderNode.put("name",sender.senderName());senderNode.put("mobile",sender.senderMobile());
        senderNode.put("printAddr",sender.province()+sender.city()+sender.district()+sender.detailAddress());
        if(StringUtils.hasText(sender.senderCompany()))senderNode.put("company",sender.senderCompany());
        p.put("sendMan",senderNode);
        BigDecimal weight=command.weight()==null?policy.defaultWeight():command.weight();
        if("jtexpress".equals(policy.carrierCode())&&weight==null)
            bad("KUAIDI100_WEIGHT_REQUIRED","极兔电子面单必须填写包裹重量（KG）");
        if(weight!=null)p.put("weight",weight);
        p.put("cargo",StringUtils.hasText(command.cargo())?command.cargo().trim():policy.defaultCargo());
        p.put("count",1);
        p.put("payType",policy.payType());
        put(p,"expType",policy.expType());
        put(p,"remark",command.remark());
        p.put("printType",policy.printType());
        String net=credentials.getOrDefault("net","").toLowerCase(Locale.ROOT);
        boolean platformAccount=Set.of("taobao","cainiao","jdalpha","pinduoduowx","douyin","kuaishou",
                "weipinhui","wechatchannels","xiaohongshu").contains(net);
        if(!accounts.supportsLabelTemplate(policy.carrierCode())&&!"NON".equals(policy.printType()))
            bad("KUAIDI100_PROVIDER_PRINT_ONLY","该快递公司由快递网点打印面单，接口不返回面单模板/内容，请将打印模式设置为NON");
        if(Set.of("IMAGE","HTML","CLOUD").contains(policy.printType())
                && !platformAccount && !StringUtils.hasText(policy.templateId()))
            bad("KUAIDI100_TEMPLATE_REQUIRED","当前网点账号必须配置快递100面单模板ID");
        if(Set.of("CLOUD","ORDERFIRST").contains(policy.printType())&&!StringUtils.hasText(policy.printerSiid()))
            bad("KUAIDI100_SIID_REQUIRED","云打印或先下单后打印模式必须配置打印设备SIID");
        if(Set.of("CLOUD","ORDERFIRST").contains(policy.printType())
                &&(!StringUtils.hasText(labelCallbackUrl)||!isHttps(labelCallbackUrl)||!StringUtils.hasText(callbackSalt)))
            bad("KUAIDI100_PRINT_CALLBACK_REQUIRED","云打印/先下单后打印必须配置HTTPS打印状态回调地址和回调Salt");
        put(p,"tempId",policy.templateId());put(p,"childTempId",policy.childTemplateId());
        put(p,"backTempId",policy.backTemplateId());put(p,"siid",policy.printerSiid());
        p.put("needChild","0");p.put("needBack","0");
        p.put("orderId",prepared.providerOrderId());p.put("reorder",false);
        if(StringUtils.hasText(labelCallbackUrl)&&isHttps(labelCallbackUrl)&&StringUtils.hasText(callbackSalt)) {
            p.put("callBackUrl",labelCallbackUrl);p.put("salt",callbackSalt);
        }
        return p;
    }

    private LabelView persistSuccess(long merchantId,long actor,PreparedAttempt prepared,
            Kuaidi100ElectronicWaybillClient.LabelOrderResponse response) {
        try {
            return tx.execute(status -> {
                String[] orderState=SalesOrderLock.byNumber(jdbc,merchantId,prepared.orderNo(),
                        "id,order_status,payment_status,fulfillment_status",
                        r->r.next()?new String[]{r.getString(1),r.getString(2),r.getString(3),r.getString(4)}:null);
                if(orderState==null||Long.parseLong(orderState[0])!=prepared.orderId())
                    bad("KUAIDI100_LABEL_ORDER_CHANGED","电子面单对应订单已不存在或关联发生变化");
                if(!"PAID".equals(orderState[1])||!"PAID".equals(orderState[2])||!"UNFULFILLED".equals(orderState[3]))
                    bad("KUAIDI100_LABEL_ORDER_STATE","电子面单返回时订单已退款、发货或不再处于待履约状态");
                Task task=jdbc.query("""
                        SELECT id,warehouse_id,status FROM shipping_task
                        WHERE merchant_id=? AND order_id=? FOR UPDATE
                        """,r->r.next()?new Task(r.getLong(1),r.getLong(2),r.getString(3)):null,
                        merchantId,prepared.orderId());
                if(task==null||task.id()!=prepared.taskId()||task.warehouseId()!=prepared.warehouseId()
                        ||!"PACKED".equals(task.status()))
                    bad("KUAIDI100_LABEL_TASK_STATE","电子面单返回时发货任务已取消、已发货或不再处于已打包状态");
                String requestStatus=jdbc.query("""
                        SELECT status FROM logistics_label_order
                        WHERE merchant_id=? AND id=? AND task_id=? FOR UPDATE
                        """,r->r.next()?r.getString(1):null,merchantId,prepared.labelOrderId(),prepared.taskId());
                if(requestStatus==null||!Set.of("PENDING","UNKNOWN","SUCCESS").contains(requestStatus))
                    bad("KUAIDI100_LABEL_REQUEST_STATE","电子面单申请状态已变化，禁止覆盖");

                String[] existing=jdbc.query("""
                        SELECT id,provider,tracking_no,cancel_status FROM logistics_waybill
                        WHERE merchant_id=? AND task_id=? AND status='ACTIVE' ORDER BY id FOR UPDATE
                        """,r->r.next()?new String[]{r.getString(1),r.getString(2),r.getString(3),r.getString(4)}:null,
                        merchantId,prepared.taskId());
                if(existing!=null) {
                    if("PENDING".equals(existing[3])||"UNKNOWN".equals(existing[3])||"SUCCESS".equals(existing[3]))
                        bad("KUAIDI100_CANCEL_UNRESOLVED","当前运单正在取消、取消结果未知或状态不一致，禁止覆盖");
                    if("KUAIDI100".equals(existing[1])&&Objects.equals(existing[2],response.trackingNo()))
                        return getWaybill(merchantId,Long.parseLong(existing[0]));
                    bad("KUAIDI100_ACTIVE_WAYBILL","已存在其他有效运单，禁止覆盖");
                }
                jdbc.update("""
                        INSERT INTO logistics_waybill
                        (merchant_id,task_id,provider,provider_order_no,account_id,kuaidi100_task_id,kd_com_order_num,
                         carrier_code,tracking_no,status,created_by,label_url,label_order_status,print_status,label_created_at)
                        VALUES(?,?,'KUAIDI100',?,?,?,?,?,?,'ACTIVE',?,?, 'SUCCESS',?,NOW(3))
                        """,merchantId,prepared.taskId(),prepared.providerOrderId(),prepared.policy().accountId(),
                        response.taskId(),response.carrierOrderNo(),prepared.policy().carrierCode(),response.trackingNo(),
                        actor,response.labelUrl(),Set.of("IMAGE","HTML","CLOUD").contains(prepared.policy().printType())?"PENDING":null);
                long waybillId=Objects.requireNonNull(jdbc.queryForObject("SELECT LAST_INSERT_ID()",Long.class));
                String responseJson=writeJson(Map.of("trackingNo",response.trackingNo(),
                        "taskId",response.taskId()==null?"":response.taskId(),
                        "carrierOrderNo",response.carrierOrderNo()==null?"":response.carrierOrderNo(),
                        "labelUrl",response.labelUrl()==null?"":response.labelUrl(),
                        "providerCode",response.providerCode()));
                int changed=jdbc.update("""
                        UPDATE logistics_label_order SET status='SUCCESS',tracking_no=?,kuaidi100_task_id=?,
                        kd_com_order_num=?,label_url=?,provider_code=?,provider_message=?,response_snapshot=CAST(? AS JSON)
                        WHERE merchant_id=? AND id=? AND task_id=? AND status IN ('PENDING','UNKNOWN','SUCCESS')
                        """,response.trackingNo(),response.taskId(),response.carrierOrderNo(),response.labelUrl(),
                        response.providerCode(),response.providerMessage(),responseJson,merchantId,prepared.labelOrderId(),
                        prepared.taskId());
                if(changed!=1)bad("KUAIDI100_LABEL_REQUEST_STATE","电子面单申请状态已变化，运单写入已回滚");
                logs.record(merchantId,actor,"LOGISTICS","LABEL_ORDER_SUCCESS","WAYBILL",waybillId,
                        "快递100电子面单申请成功："+prepared.policy().carrierCode(),null,null);
                return getWaybill(merchantId,waybillId);
            });
        } catch(DuplicateKeyException ex) {
            throw BusinessException.conflict("KUAIDI100_LABEL_DUPLICATE","运单号或发货任务已存在，请查询原运单");
        }
    }

    public LabelView cancel(long merchantId,long actor,long waybillId,String reason) {
        if(reason==null||reason.isBlank()||reason.trim().length()>255)bad("KUAIDI100_CANCEL_REASON","请填写取消原因");
        if(!client.enabled())bad("KUAIDI100_LABEL_DISABLED","快递100电子面单 API 未启用");
        CancelContext context=tx.execute(status -> {
            CancelLocator locator=jdbc.query("""
                    SELECT t.order_id,o.order_no,l.task_id,l.provider_order_no
                    FROM logistics_waybill l
                    JOIN shipping_task t ON t.merchant_id=l.merchant_id AND t.id=l.task_id
                    JOIN sales_order o ON o.merchant_id=t.merchant_id AND o.id=t.order_id
                    WHERE l.merchant_id=? AND l.id=?
                    """,r->r.next()?new CancelLocator(r.getLong(1),r.getString(2),r.getLong(3),r.getString(4)):null,
                    merchantId,waybillId);
            if(locator==null)throw BusinessException.notFound("LOGISTICS_NOT_FOUND","物流运单不存在");
            Long lockedOrderId=SalesOrderLock.idByNumber(jdbc,merchantId,locator.orderNo());
            if(lockedOrderId==null||lockedOrderId.longValue()!=locator.orderId())
                bad("KUAIDI100_CANCEL_ORDER_CHANGED","运单关联订单不存在或已变化");
            Task task=lockShippingTask(merchantId,locator.orderId(),locator.taskId());
            String labelOrderStatus=lockLabelOrderStatus(merchantId,locator.providerOrderId(),locator.taskId());
            if(labelOrderStatus==null)bad("KUAIDI100_CANCEL_LABEL_ORDER_MISSING","电子面单申请记录不存在，请先核对快递100");
            CancelContext row=jdbc.query("""
                    SELECT id,task_id,provider,provider_order_no,account_id,kuaidi100_task_id,
                           kd_com_order_num,carrier_code,tracking_no,status,cancel_status,print_status
                    FROM logistics_waybill
                    WHERE merchant_id=? AND id=? AND task_id=? FOR UPDATE
                    """,r->r.next()?new CancelContext(r.getLong(1),r.getLong(2),r.getString(3),r.getString(4),
                    r.getLong(5),r.getString(6),r.getString(7),r.getString(8),r.getString(9),r.getString(10),
                    r.getString(11),r.getString(12),task.status(),task.warehouseId(),locator.orderNo()):null,
                    merchantId,waybillId,locator.taskId());
            if(row==null)throw BusinessException.notFound("LOGISTICS_NOT_FOUND","物流运单不存在");
            if("VOID".equals(row.waybillStatus())&&"SUCCESS".equals(row.cancelStatus()))return row;
            if(!"KUAIDI100".equals(row.provider())||!"ACTIVE".equals(row.waybillStatus()))
                bad("KUAIDI100_CANCEL_SCOPE","仅快递100创建的有效电子面单允许在线取消");
            if(!"SUCCESS".equals(labelOrderStatus))
                bad("KUAIDI100_CANCEL_LABEL_ORDER_STATE","电子面单申请状态未确认成功，禁止取消");
            Integer canCancel=jdbc.query("SELECT supports_cancel FROM logistics_carrier WHERE carrier_code=?",
                    r->r.next()?r.getInt(1):null,row.carrierCode());
            if(canCancel==null||canCancel!=1)
                bad("KUAIDI100_CARRIER_CANCEL_UNSUPPORTED","该快递公司未在快递100能力字典中标记支持在线取消，请联系网点核实");
            if(!"PACKED".equals(row.taskStatus()))
                bad("KUAIDI100_CANCEL_SHIPPED","仅未发货的已打包运单允许取消");
            if("PENDING".equals(row.cancelStatus())||"UNKNOWN".equals(row.cancelStatus())
                    ||"SUCCESS".equals(row.cancelStatus()))
                bad("KUAIDI100_CANCEL_UNKNOWN","取消结果正在确认、未知或状态不一致，请先核对快递100，不要重复取消");
            if("PENDING".equals(row.printStatus())||"UNKNOWN".equals(row.printStatus()))
                bad("KUAIDI100_CANCEL_PRINT_UNKNOWN","打印结果正在确认或未知，请先核对打印状态后再取消");
            if(!jdbc.query("""
                    SELECT id FROM logistics_print_job
                    WHERE merchant_id=? AND waybill_id=? AND status IN ('QUEUED','CLAIMED','UNKNOWN')
                    ORDER BY id FOR UPDATE
                    """,(r,n)->r.getLong(1),merchantId,waybillId).isEmpty())
                bad("KUAIDI100_CANCEL_PRINTING","面单打印任务正在执行或结果未知，请先核实打印结果");
            int changed=jdbc.update("""
                    UPDATE logistics_waybill SET cancel_status='PENDING'
                    WHERE merchant_id=? AND id=? AND status='ACTIVE'
                      AND (cancel_status IS NULL OR cancel_status='FAILED')
                    """,merchantId,waybillId);
            if(changed!=1)bad("KUAIDI100_CANCEL_STATE_CHANGED","运单取消状态已变化，请刷新后重试");
            return row;
        });
        if("VOID".equals(context.waybillStatus())&&"SUCCESS".equals(context.cancelStatus()))return getWaybill(merchantId,waybillId);
        final Map<String,Object> parameters;
        try {
            Map<String,String> credentials=accounts.credentialsForAccount(merchantId,context.accountId());
            Map<String,Object> values=new LinkedHashMap<>();
            put(values,"partnerId",credentials.get("partnerId"));put(values,"partnerKey",credentials.get("partnerKey"));
            put(values,"partnerSecret",credentials.get("partnerSecret"));put(values,"partnerName",credentials.get("partnerName"));
            put(values,"net",credentials.get("net"));put(values,"code",credentials.get("code"));
            put(values,"checkMan",credentials.get("checkMan"));
            values.put("kuaidicom",context.carrierCode());values.put("kuaidinum",context.trackingNo());
            put(values,"orderId",context.carrierOrderNo());values.put("reason",reason.trim());
            String expType=jdbc.query("""
                    SELECT JSON_UNQUOTE(JSON_EXTRACT(request_snapshot,'$.expType'))
                    FROM logistics_label_order WHERE merchant_id=? AND order_id=? AND task_id=?
                    """,r->r.next()?r.getString(1):null,merchantId,context.providerOrderId(),context.taskId());
            put(values,"expType",expType);
            parameters=values;
        } catch(RuntimeException localFailure) {
            markCancel(merchantId,waybillId,"FAILED","LOCAL_CONFIG",localFailure.getMessage());
            throw BusinessException.conflict("KUAIDI100_CANCEL_CONFIG","取消请求准备失败，未调用快递100："+sanitize(localFailure.getMessage()));
        }
        try {
            client.cancel(parameters);
            tx.executeWithoutResult(status -> {
                Long lockedOrderId=SalesOrderLock.idByNumber(jdbc,merchantId,context.orderNo());
                if(lockedOrderId==null)throw BusinessException.notFound("ORDER_NOT_FOUND","运单关联订单不存在");
                Task task=lockShippingTask(merchantId,lockedOrderId,context.taskId());
                String labelOrderStatus=lockLabelOrderStatus(merchantId,context.providerOrderId(),context.taskId());
                if(!"SUCCESS".equals(labelOrderStatus))
                    bad("KUAIDI100_CANCEL_LABEL_ORDER_STATE","电子面单申请状态发生变化，取消结果需要人工核对");
                String[] current=jdbc.query("""
                        SELECT status,cancel_status FROM logistics_waybill
                        WHERE merchant_id=? AND id=? AND task_id=? FOR UPDATE
                        """,r->r.next()?new String[]{r.getString(1),r.getString(2)}:null,
                        merchantId,waybillId,context.taskId());
                if(current==null)throw BusinessException.notFound("LOGISTICS_NOT_FOUND","物流运单不存在");
                if("VOID".equals(current[0])&&"SUCCESS".equals(current[1]))return;
                if(!"ACTIVE".equals(current[0])||!"PENDING".equals(current[1])||!"PACKED".equals(task.status()))
                    bad("KUAIDI100_CANCEL_STATE_CHANGED","运单、发货任务或取消状态已变化，取消结果需要人工核对");
                int waybillChanged=jdbc.update("""
                        UPDATE logistics_waybill SET status='VOID',label_order_status='CANCELLED',
                        cancel_status='SUCCESS',cancelled_at=NOW(3),label_pdf=NULL,label_url=NULL,
                        provider_error_code=NULL,provider_error_message=NULL
                        WHERE merchant_id=? AND id=? AND status='ACTIVE' AND cancel_status='PENDING'
                        """,merchantId,waybillId);
                if(waybillChanged!=1)bad("KUAIDI100_CANCEL_STATE_CHANGED","运单取消状态已变化，未能完成本地作废");
                int labelChanged=jdbc.update("""
                        UPDATE logistics_label_order SET status='CANCELLED'
                        WHERE merchant_id=? AND order_id=? AND task_id=? AND status='SUCCESS'
                        """,merchantId,context.providerOrderId(),context.taskId());
                if(labelChanged!=1)bad("KUAIDI100_CANCEL_LABEL_ORDER_STATE","电子面单申请记录状态已变化，事务已回滚");
                logs.record(merchantId,actor,"LOGISTICS","LABEL_CANCEL_SUCCESS","WAYBILL",waybillId,
                        "快递100电子面单取消成功",null,null);
            });
            return getWaybill(merchantId,waybillId);
        } catch(Kuaidi100ElectronicWaybillClient.ProviderRejectedException rejected) {
            markCancel(merchantId,waybillId,"FAILED",rejected.providerCode(),rejected.getMessage());
            throw BusinessException.conflict("KUAIDI100_CANCEL_REJECTED","快递100拒绝取消："+rejected.getMessage());
        } catch(RuntimeException unknown) {
            markCancel(merchantId,waybillId,"UNKNOWN","NETWORK_UNKNOWN","取消结果未知，请到快递100核对后再处理");
            throw BusinessException.conflict("KUAIDI100_CANCEL_UNKNOWN","快递100取消结果未知，系统未将本地运单标记作废，请先到快递100核对");
        }
    }

    public LabelView reprint(long merchantId,long actor,long waybillId) {
        if(!client.enabled())bad("KUAIDI100_LABEL_DISABLED","快递100电子面单 API 未启用");
        ReprintContext context=tx.execute(status -> {
            WaybillLocator locator=lockWaybillParents(merchantId,waybillId);
            if(!"SUCCESS".equals(locator.labelOrderStatus()))
                bad("KUAIDI100_REPRINT_LABEL_ORDER_STATE","电子面单申请尚未确认成功，不能复打");
            ReprintContext row=jdbc.query("""
                    SELECT l.id,l.kuaidi100_task_id,l.account_id,l.carrier_code,l.status,t.status,l.print_status,
                           JSON_UNQUOTE(JSON_EXTRACT(lo.request_snapshot,'$.printerSiid')),l.cancel_status,l.provider
                    FROM logistics_waybill l
                    JOIN shipping_task t ON t.merchant_id=l.merchant_id AND t.id=l.task_id
                    JOIN logistics_label_order lo ON lo.merchant_id=l.merchant_id AND lo.order_id=l.provider_order_no
                    WHERE l.merchant_id=? AND l.id=? AND l.task_id=? FOR UPDATE
                    """,r->r.next()?new ReprintContext(r.getLong(1),r.getString(2),r.getLong(3),r.getString(4),
                    r.getString(5),r.getString(6),r.getString(7),r.getString(8),r.getString(9),r.getString(10)):null,
                    merchantId,waybillId,locator.taskId());
            if(row==null)throw BusinessException.notFound("LOGISTICS_NOT_FOUND","物流运单不存在");
            if(!"KUAIDI100".equals(row.provider())||!"ACTIVE".equals(row.waybillStatus()))
                bad("KUAIDI100_REPRINT_SCOPE","仅快递100有效电子面单支持平台复打");
            if(!"PACKED".equals(row.taskStatus())||!StringUtils.hasText(row.taskId()))
                bad("KUAIDI100_REPRINT_SCOPE","仅未发货且存在快递100任务编号的运单支持复打");
            if("PENDING".equals(row.cancelStatus())||"UNKNOWN".equals(row.cancelStatus())
                    ||"SUCCESS".equals(row.cancelStatus()))
                bad("KUAIDI100_REPRINT_CANCEL_UNRESOLVED","电子面单取消正在处理、结果未知或状态不一致，禁止复打");
            String printType=jdbc.query("""
                    SELECT JSON_UNQUOTE(JSON_EXTRACT(request_snapshot,'$.printType'))
                    FROM logistics_label_order WHERE merchant_id=? AND order_id=? AND task_id=? FOR UPDATE
                    """,r->r.next()?r.getString(1):null,merchantId,locator.providerOrderId(),locator.taskId());
            if(printType==null||!Set.of("IMAGE","CLOUD","ORDERFIRST").contains(printType))
                bad("KUAIDI100_REPRINT_UNSUPPORTED","仅IMAGE、CLOUD或ORDERFIRST模式支持平台复打");
            if("PENDING".equals(row.printStatus())||"UNKNOWN".equals(row.printStatus()))
                bad("KUAIDI100_REPRINT_IN_PROGRESS","已有打印任务正在处理或结果未知，请先核对快递100打印状态");
            int changed=jdbc.update("""
                    UPDATE logistics_waybill SET print_status='PENDING',provider_error_code=NULL,provider_error_message=NULL
                    WHERE merchant_id=? AND id=? AND status='ACTIVE'
                      AND (print_status IS NULL OR print_status IN ('SUCCESS','FAILED'))
                    """,merchantId,waybillId);
            if(changed!=1)bad("KUAIDI100_REPRINT_STATE_CHANGED","打印状态已变化，请刷新后重试");
            logs.record(merchantId,actor,"LOGISTICS","LABEL_REPRINT_SUBMIT","WAYBILL",waybillId,
                    "提交快递100面单复打任务；实际打印结果以回调为准",null,null);
            return row;
        });
        try {
            client.reprint(context.taskId(),context.siid());
        } catch(Kuaidi100ElectronicWaybillClient.ProviderRejectedException rejected) {
            tx.executeWithoutResult(status -> jdbc.update("""
                    UPDATE logistics_waybill SET print_status='FAILED',provider_error_code=?,provider_error_message=?
                    WHERE merchant_id=? AND id=? AND status='ACTIVE' AND print_status='PENDING'
                    """,rejected.providerCode(),sanitize(rejected.getMessage()),merchantId,waybillId));
            throw BusinessException.conflict("KUAIDI100_REPRINT_REJECTED","快递100拒绝复打："+rejected.getMessage());
        } catch(RuntimeException unknown) {
            tx.executeWithoutResult(status -> jdbc.update("""
                    UPDATE logistics_waybill SET print_status='UNKNOWN',provider_error_code='NETWORK_UNKNOWN',
                    provider_error_message='复打结果未知，请先核对快递100打印状态'
                    WHERE merchant_id=? AND id=? AND status='ACTIVE' AND print_status='PENDING'
                    """,merchantId,waybillId));
            throw BusinessException.conflict("KUAIDI100_REPRINT_UNKNOWN","复打结果未知，请勿重复提交，先核对快递100打印状态");
        }
        return getWaybill(merchantId,waybillId);
    }

    public LabelView confirmLocalPrint(long merchantId,long actor,long waybillId) {
        return tx.execute(status -> {
            WaybillLocator locator=lockWaybillParents(merchantId,waybillId);
            if(!"SUCCESS".equals(locator.labelOrderStatus()))
                bad("KUAIDI100_LOCAL_PRINT_NOT_READY","电子面单申请状态尚未确认成功");
            LocalPrintContext context=jdbc.query("""
                    SELECT l.provider,l.status,l.label_order_status,l.label_url,l.print_status,
                           JSON_UNQUOTE(JSON_EXTRACT(lo.request_snapshot,'$.printType')),c.supports_label_template,t.status,l.cancel_status
                    FROM logistics_waybill l
                    JOIN shipping_task t ON t.merchant_id=l.merchant_id AND t.id=l.task_id
                    JOIN logistics_carrier c ON c.carrier_code=l.carrier_code
                    JOIN logistics_label_order lo ON lo.merchant_id=l.merchant_id AND lo.order_id=l.provider_order_no
                    WHERE l.merchant_id=? AND l.id=? FOR UPDATE
                    """,r->r.next()?new LocalPrintContext(r.getString(1),r.getString(2),r.getString(3),
                    r.getString(4),r.getString(5),r.getString(6),r.getBoolean(7),r.getString(8),r.getString(9)):null,merchantId,waybillId);
            if(context==null)throw BusinessException.notFound("LOGISTICS_NOT_FOUND","物流运单不存在");
            if(!"KUAIDI100".equals(context.provider())||!"ACTIVE".equals(context.waybillStatus()))
                bad("KUAIDI100_LOCAL_PRINT_SCOPE","仅快递100有效运单允许确认本地打印");
            if(!"PACKED".equals(context.taskStatus()))
                bad("KUAIDI100_LOCAL_PRINT_STATE","仅未发货的已打包任务允许确认本地打印");
            if("PENDING".equals(context.cancelStatus())||"UNKNOWN".equals(context.cancelStatus())
                    ||"SUCCESS".equals(context.cancelStatus()))
                bad("KUAIDI100_LOCAL_PRINT_CANCEL_UNRESOLVED","电子面单取消正在处理或结果未知，禁止确认打印");
            if(!"SUCCESS".equals(context.labelOrderStatus())||!StringUtils.hasText(context.labelUrl()))
                bad("KUAIDI100_LOCAL_PRINT_NOT_READY","电子面单链接尚未生成，请先刷新面单");
            if(!Set.of("IMAGE","HTML").contains(context.printType()))
                bad("KUAIDI100_LOCAL_PRINT_MODE","只有IMAGE/HTML本地打印模式可以人工确认");
            if("SUCCESS".equals(context.printStatus()))return getWaybill(merchantId,waybillId);
            if(context.printStatus()!=null&&!Set.of("PENDING","FAILED").contains(context.printStatus()))
                bad("KUAIDI100_LOCAL_PRINT_UNKNOWN","当前打印状态未知，请先核对打印结果");
            jdbc.update("""
                    UPDATE logistics_waybill SET print_status='SUCCESS',provider_error_code=NULL,
                    provider_error_message=NULL WHERE merchant_id=? AND id=? AND status='ACTIVE'
                    """,merchantId,waybillId);
            logs.record(merchantId,actor,"LOGISTICS","LABEL_LOCAL_PRINT_CONFIRMED","WAYBILL",waybillId,
                    "员工确认已完成本地纸质面单打印",null,null);
            return getWaybill(merchantId,waybillId);
        });
    }

    public LabelView confirmProviderPrint(long merchantId,long actor,long waybillId) {
        return tx.execute(status -> {
            WaybillLocator locator=lockWaybillParents(merchantId,waybillId);
            if(!"SUCCESS".equals(locator.labelOrderStatus()))
                bad("KUAIDI100_PROVIDER_PRINT_STATE","电子面单申请状态尚未确认成功");
            LocalPrintContext context=jdbc.query("""
                    SELECT l.provider,l.status,l.label_order_status,l.label_url,l.print_status,
                           JSON_UNQUOTE(JSON_EXTRACT(lo.request_snapshot,'$.printType')),c.supports_label_template,t.status,l.cancel_status
                    FROM logistics_waybill l
                    JOIN shipping_task t ON t.merchant_id=l.merchant_id AND t.id=l.task_id
                    JOIN logistics_carrier c ON c.carrier_code=l.carrier_code
                    JOIN logistics_label_order lo ON lo.merchant_id=l.merchant_id AND lo.order_id=l.provider_order_no
                    WHERE l.merchant_id=? AND l.id=? FOR UPDATE
                    """,r->r.next()?new LocalPrintContext(r.getString(1),r.getString(2),r.getString(3),
                    r.getString(4),r.getString(5),r.getString(6),r.getBoolean(7),r.getString(8),r.getString(9)):null,merchantId,waybillId);
            if(context==null)throw BusinessException.notFound("LOGISTICS_NOT_FOUND","物流运单不存在");
            if(!"KUAIDI100".equals(context.provider())||!"ACTIVE".equals(context.waybillStatus())
                    ||context.supportsLabelTemplate())
                bad("KUAIDI100_PROVIDER_PRINT_SCOPE","仅网点自行打印且不返回面单模板的快递公司允许此确认");
            if(!"PACKED".equals(context.taskStatus())||!"SUCCESS".equals(context.labelOrderStatus())
                    ||!"NON".equals(context.printType()))
                bad("KUAIDI100_PROVIDER_PRINT_STATE","当前运单不处于网点打印待确认状态");
            if("PENDING".equals(context.cancelStatus())||"UNKNOWN".equals(context.cancelStatus())
                    ||"SUCCESS".equals(context.cancelStatus()))
                bad("KUAIDI100_PROVIDER_PRINT_CANCEL_UNRESOLVED","电子面单取消正在处理或结果未知，禁止确认网点打印");
            if("SUCCESS".equals(context.printStatus()))return getWaybill(merchantId,waybillId);
            if(context.printStatus()!=null&&!Set.of("PENDING","FAILED").contains(context.printStatus()))
                bad("KUAIDI100_PROVIDER_PRINT_UNKNOWN","当前打印状态未知，请先核对网点打印结果");
            jdbc.update("""
                    UPDATE logistics_waybill SET print_status='SUCCESS',provider_error_code=NULL,
                    provider_error_message=NULL WHERE merchant_id=? AND id=? AND status='ACTIVE'
                    """,merchantId,waybillId);
            logs.record(merchantId,actor,"LOGISTICS","LABEL_PROVIDER_PRINT_CONFIRMED","WAYBILL",waybillId,
                    "员工确认快递网点已处理纸质面单",null,null);
            return getWaybill(merchantId,waybillId);
        });
    }

    private void storeEncryptedRequest(long merchantId,long labelOrderId,Map<String,Object> parameters) {
        String encrypted=cipher.encrypt(writeJson(parameters));
        int changed=jdbc.update("""
                UPDATE logistics_label_order SET request_payload_ciphertext=?
                WHERE merchant_id=? AND id=? AND status='PENDING'
                """,encrypted,merchantId,labelOrderId);
        if(changed!=1)bad("KUAIDI100_REQUEST_STATE","电子面单请求状态已变化，请刷新后重试");
    }

    public List<LabelOrderSummary> labelOrders(long merchantId,String orderNo) {
        if(orderNo==null||!orderNo.matches("[A-Za-z0-9._:-]{1,32}"))
            throw BusinessException.badRequest("KUAIDI100_ORDER_NO_INVALID","订单编号无效");
        return jdbc.query("""
                SELECT l.id,l.carrier_code,l.status,l.tracking_no,l.label_url,l.provider_code,l.provider_message,
                       JSON_UNQUOTE(JSON_EXTRACT(l.request_snapshot,'$.printType')),w.print_status,l.created_at,
                       c.supports_label_template,w.id AS waybill_id
                FROM logistics_label_order l
                LEFT JOIN logistics_waybill w ON w.merchant_id=l.merchant_id AND w.task_id=l.task_id
                    AND w.provider='KUAIDI100' AND w.provider_order_no=l.order_id AND w.status='ACTIVE'
                JOIN logistics_carrier c ON c.carrier_code=l.carrier_code
                JOIN shipping_task t ON t.merchant_id=l.merchant_id AND t.id=l.task_id
                JOIN sales_order o ON o.merchant_id=t.merchant_id AND o.id=t.order_id
                WHERE l.merchant_id=? AND o.order_no=?
                ORDER BY l.id DESC LIMIT 10
                """,(r,n)->new LabelOrderSummary(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),
                r.getString(5),r.getString(6),r.getString(7),r.getString(8),r.getString(9),
                r.getObject(10,LocalDateTime.class),r.getBoolean(11),r.getObject(12,Long.class)),merchantId,orderNo);
    }

    /**
     * Replays the exact encrypted request with the same orderId/reorder=false.
     * Kuaidi100 guarantees duplicate-order retrieval only inside its 48-hour idempotency window.
     */
    public LabelView reconcile(long merchantId,long actor,long labelOrderId) {
        if(!client.enabled())bad("KUAIDI100_LABEL_DISABLED","快递100电子面单 API 未启用");
        ReconcileContext context=tx.execute(status -> {
            ReconcileLocator locator=jdbc.query("""
                    SELECT t.order_id,l.task_id FROM logistics_label_order l
                    JOIN shipping_task t ON t.merchant_id=l.merchant_id AND t.id=l.task_id
                    WHERE l.merchant_id=? AND l.id=?
                    """,r->r.next()?new ReconcileLocator(r.getLong(1),r.getLong(2)):null,merchantId,labelOrderId);
            if(locator==null)throw BusinessException.notFound("KUAIDI100_LABEL_ORDER_NOT_FOUND","电子面单申请记录不存在");
            String orderNo=SalesOrderLock.byId(jdbc,merchantId,locator.salesOrderId(),"order_no",
                    r->r.next()?r.getString(1):null);
            if(orderNo==null)throw BusinessException.notFound("KUAIDI100_LABEL_ORDER_NOT_FOUND","电子面单关联订单不存在");
            Task task=lockShippingTask(merchantId,locator.salesOrderId(),locator.taskId());
            ReconcileContext row=jdbc.query("""
                    SELECT id,task_id,order_id,carrier_code,account_id,status,request_payload_ciphertext,label_url,
                           tracking_no,JSON_UNQUOTE(JSON_EXTRACT(request_snapshot,'$.printType')),created_at
                    FROM logistics_label_order
                    WHERE merchant_id=? AND id=? AND task_id=? FOR UPDATE
                    """,r->r.next()?new ReconcileContext(r.getLong(1),r.getLong(2),locator.salesOrderId(),
                    r.getString(3),orderNo,task.warehouseId(),task.status(),r.getString(4),r.getLong(5),
                    r.getString(6),r.getString(7),r.getString(8),r.getString(9),r.getString(10),
                    r.getObject(11,LocalDateTime.class),null):null,merchantId,labelOrderId,locator.taskId());
            if(row==null)throw BusinessException.notFound("KUAIDI100_LABEL_ORDER_NOT_FOUND","电子面单申请记录不存在");
            if(!Set.of("PENDING","UNKNOWN","SUCCESS").contains(row.status()))
                bad("KUAIDI100_RECONCILE_STATE","只有处理中、结果未知或面单链接待生成的记录允许核对");
            if(row.createdAt()==null||row.createdAt().isBefore(LocalDateTime.now().minusHours(48)))
                bad("KUAIDI100_RECONCILE_EXPIRED","该申请已超过快递10048小时幂等核对窗口，请到快递100后台人工核实");
            if(!"PACKED".equals(row.taskStatus()))
                bad("KUAIDI100_RECONCILE_TASK_STATE","仅未发货的已打包任务允许核对电子面单");
            if(!StringUtils.hasText(row.requestPayloadCiphertext()))
                bad("KUAIDI100_RECONCILE_PAYLOAD_MISSING","缺少加密原始请求，无法安全核对，请到快递100后台人工核实");
            Long active=jdbc.query("""
                    SELECT id FROM logistics_waybill WHERE merchant_id=? AND task_id=? AND status='ACTIVE'
                    ORDER BY id FOR UPDATE
                    """,r->r.next()?r.getLong(1):null,merchantId,row.taskId());
            if(active!=null) {
                String provider=jdbc.query("SELECT provider FROM logistics_waybill WHERE merchant_id=? AND id=?",
                        r->r.next()?r.getString(1):null,merchantId,active);
                if(!"KUAIDI100".equals(provider))bad("KUAIDI100_RECONCILE_ACTIVE_WAYBILL","任务已有其他平台运单，禁止覆盖");
                if("SUCCESS".equals(row.status()))return row.withWaybillId(active);
                bad("KUAIDI100_RECONCILE_ACTIVE_WAYBILL","已有快递100运单，请刷新运单列表，不要再次申请");
            }
            return row;
        });
        if(context.waybillId()!=null) {
            boolean imageLinkPending="SUCCESS".equals(context.status())
                    && context.printType()!=null && Set.of("IMAGE","HTML").contains(context.printType())
                    && !StringUtils.hasText(context.labelUrl());
            if(!imageLinkPending)return getWaybill(merchantId,context.waybillId());
            // A successful IMAGE/HTML order can return its label link asynchronously. Re-fetching the same orderId is safe.
        }

        final Map<String,Object> parameters;
        try {
            parameters=json.readValue(cipher.decrypt(context.requestPayloadCiphertext()),
                    new TypeReference<Map<String,Object>>(){});
        } catch(Exception ex) {
            throw BusinessException.conflict("KUAIDI100_RECONCILE_DECRYPT_FAILED","原始电子面单请求无法解密，请检查服务器加密密钥");
        }
        final Kuaidi100ElectronicWaybillClient.LabelOrderResponse response;
        try {
            response=client.order(parameters);
        } catch(Kuaidi100ElectronicWaybillClient.ProviderRejectedException rejected) {
            markAttempt(merchantId,labelOrderId,"FAILED",rejected.providerCode(),rejected.getMessage(),null);
            throw BusinessException.conflict("KUAIDI100_RECONCILE_REJECTED","快递100核对请求被拒绝："+rejected.getMessage());
        } catch(RuntimeException unknown) {
            markAttempt(merchantId,labelOrderId,"UNKNOWN","NETWORK_UNKNOWN",
                    "核对结果仍未知，请稍后再试或到快递100后台核实",null);
            throw BusinessException.conflict("KUAIDI100_RECONCILE_UNKNOWN","快递100核对结果仍未知，未重复创建运单，请稍后再试");
        }
        if("SUCCESS".equals(context.status())&&context.waybillId()!=null) {
            if(!Objects.equals(context.trackingNo(),response.trackingNo()))
                throw BusinessException.conflict("KUAIDI100_RECONCILE_TRACKING_MISMATCH","快递100返回单号与原单号不一致，已停止自动更新");
            Long waybillId=tx.execute(status -> {
                Long lockedOrderId=SalesOrderLock.idByNumber(jdbc,merchantId,context.orderNo());
                if(lockedOrderId==null||lockedOrderId.longValue()!=context.salesOrderId())
                    bad("KUAIDI100_RECONCILE_ORDER_CHANGED","电子面单关联订单已变化");
                Task task=lockShippingTask(merchantId,lockedOrderId,context.taskId());
                if(!"PACKED".equals(task.status()))
                    bad("KUAIDI100_RECONCILE_TASK_STATE","发货任务已变化，不能刷新面单链接");
                String labelStatus=lockLabelOrderStatus(merchantId,context.orderId(),context.taskId());
                if(!"SUCCESS".equals(labelStatus))
                    bad("KUAIDI100_RECONCILE_STATE","电子面单申请状态已变化，不能刷新面单链接");
                String[] waybill=jdbc.query("""
                        SELECT id,cancel_status FROM logistics_waybill
                        WHERE merchant_id=? AND task_id=? AND provider_order_no=? AND status='ACTIVE'
                        FOR UPDATE
                        """,r->r.next()?new String[]{r.getString(1),r.getString(2)}:null,
                        merchantId,context.taskId(),context.orderId());
                if(waybill==null)throw BusinessException.notFound("LOGISTICS_NOT_FOUND","原电子面单运单不存在");
                if("PENDING".equals(waybill[1])||"UNKNOWN".equals(waybill[1])||"SUCCESS".equals(waybill[1]))
                    bad("KUAIDI100_CANCEL_UNRESOLVED","电子面单取消正在处理或结果未知，不能刷新面单链接");
                jdbc.update("""
                        UPDATE logistics_waybill SET label_url=?,provider_error_code=NULL,provider_error_message=NULL
                        WHERE merchant_id=? AND id=? AND status='ACTIVE'
                        """,response.labelUrl(),merchantId,Long.parseLong(waybill[0]));
                int changed=jdbc.update("""
                        UPDATE logistics_label_order SET label_url=?,kuaidi100_task_id=COALESCE(?,kuaidi100_task_id),
                        kd_com_order_num=COALESCE(?,kd_com_order_num),provider_code=?,provider_message=?
                        WHERE merchant_id=? AND id=? AND task_id=? AND status='SUCCESS'
                        """,response.labelUrl(),response.taskId(),response.carrierOrderNo(),
                        response.providerCode(),response.providerMessage(),merchantId,labelOrderId,context.taskId());
                if(changed!=1)bad("KUAIDI100_RECONCILE_STATE","电子面单申请状态已变化，面单链接刷新已回滚");
                logs.record(merchantId,actor,"LOGISTICS","LABEL_LINK_REFRESH","LABEL_ORDER",labelOrderId,
                        "按原订单编号刷新异步生成的电子面单链接",null,null);
                return Long.parseLong(waybill[0]);
            });
            return getWaybill(merchantId,waybillId);
        }
        Kuaidi100AccountService.ResolvedPolicy policy=new Kuaidi100AccountService.ResolvedPolicy(
                0,context.carrierCode(),context.accountId(),1,null,null,null,null,null,null,null,"服装",null,Map.of(),"reconcile");
        PreparedAttempt prepared=new PreparedAttempt(context.id(),context.taskId(),context.salesOrderId(),context.orderNo(),
                context.warehouseId(),null,null,null,null,policy,Map.of(),context.orderId(),null);
        return persistSuccess(merchantId,actor,prepared,response);
    }

    public boolean applyLabelCallback(String taskId,String rawParam,String pushType,String type) {
        if(!StringUtils.hasText(taskId)||taskId.length()>64||!StringUtils.hasText(rawParam)||rawParam.length()>65536)return false;
        String kind=StringUtils.hasText(pushType)?pushType.trim():trim(type);
        String eventType="exception".equalsIgnoreCase(kind)?"LABEL_EXCEPTION":"LABEL_PRINT";
        String eventHash=sha256(eventType+"|"+taskId+"|"+rawParam);
        Long merchantId=jdbc.query("SELECT id FROM sys_merchant WHERE merchant_code=? AND status=1",
                r->r.next()?r.getLong(1):null,merchantCode);
        if(merchantId==null)return false;
        return Boolean.TRUE.equals(tx.execute(status -> {
            int inserted=jdbc.update("""
                    INSERT IGNORE INTO logistics_callback_event
                    (merchant_id,event_type,event_hash,provider_task_id,event_status)
                    VALUES(?,?,?,?,?)
                    """,merchantId,eventType,eventHash,taskId,kind);
            if(inserted!=1) {
                String old=jdbc.query("SELECT event_status FROM logistics_callback_event WHERE merchant_id=? AND event_hash=?",
                        r->r.next()?r.getString(1):null,merchantId,eventHash);
                if("MATCHED".equals(old))return true;
                if(!"UNMATCHED".equals(old)&&!"RECEIVED".equals(old))return false;
            }
            Long waybillId=jdbc.query("""
                    SELECT id FROM logistics_waybill
                    WHERE merchant_id=? AND kuaidi100_task_id=? AND provider='KUAIDI100' AND status='ACTIVE'
                    LIMIT 1 FOR UPDATE
                    """,r->r.next()?r.getLong(1):null,merchantId,taskId);
            if(waybillId==null) {
                jdbc.update("""
                        UPDATE logistics_callback_event SET event_status='UNMATCHED',processed_at=NULL
                        WHERE merchant_id=? AND event_hash=?
                        """,merchantId,eventHash);
                return false;
            }
            if("exception".equalsIgnoreCase(kind)||"LABEL_EXCEPTION".equals(eventType)) {
                jdbc.update("""
                        UPDATE logistics_waybill SET print_status='FAILED',provider_error_code='KUAIDI100_CALLBACK',
                        provider_error_message='快递100推送异常，请核对账号余额及订阅状态'
                        WHERE merchant_id=? AND id=?
                        """,merchantId,waybillId);
            } else {
                try {
                    Map<String,Object> payload=json.readValue(rawParam,new TypeReference<Map<String,Object>>(){});
                    String remoteStatus=String.valueOf(payload.getOrDefault("status",""));
                    String printStatus="200".equals(remoteStatus)?"SUCCESS":
                            "201".equals(remoteStatus)?"FAILED":"UNKNOWN";
                    jdbc.update("""
                            UPDATE logistics_waybill SET print_status=?,provider_error_message=?
                            WHERE merchant_id=? AND id=?
                            """,printStatus,trimToNull(String.valueOf(payload.getOrDefault("message",""))),merchantId,waybillId);
                } catch(Exception ex) {
                    jdbc.update("""
                            UPDATE logistics_waybill SET print_status='UNKNOWN',
                            provider_error_message='快递100打印回调格式无法识别'
                            WHERE merchant_id=? AND id=?
                            """,merchantId,waybillId);
                }
            }
            jdbc.update("""
                    UPDATE logistics_callback_event SET event_status='MATCHED',processed_at=NOW(3)
                    WHERE merchant_id=? AND event_hash=?
                    """,merchantId,eventHash);
            return true;
        }));
    }

    public LabelView getWaybill(long merchantId,long id) {
        LabelView view=jdbc.query("""
                SELECT l.id,o.order_no,l.task_id,l.provider,l.carrier_code,l.tracking_no,l.status,
                       l.label_url,l.label_order_status,l.print_status,l.cancel_status,l.kuaidi100_task_id,
                       l.provider_error_code,l.provider_error_message,l.created_at,l.label_created_at,
                       (SELECT JSON_UNQUOTE(JSON_EXTRACT(lo.request_snapshot,'$.printType'))
                        FROM logistics_label_order lo
                        WHERE lo.merchant_id=l.merchant_id AND lo.order_id=l.provider_order_no LIMIT 1) AS print_type
                FROM logistics_waybill l
                JOIN shipping_task t ON t.merchant_id=l.merchant_id AND t.id=l.task_id
                JOIN sales_order o ON o.merchant_id=t.merchant_id AND o.id=t.order_id
                WHERE l.merchant_id=? AND l.id=?
                """,r->r.next()?new LabelView(r.getLong(1),r.getString(2),r.getLong(3),r.getString(4),
                r.getString(5),r.getString(6),r.getString(7),r.getString(8),r.getString(9),r.getString(10),
                r.getString(11),r.getString(12),r.getString(13),r.getString(14),
                r.getObject(15,LocalDateTime.class),r.getObject(16,LocalDateTime.class),r.getString(17)):null,merchantId,id);
        if(view==null)throw BusinessException.notFound("LOGISTICS_NOT_FOUND","物流运单不存在");
        return view;
    }

    private LabelView findByRequestKey(long merchantId,String requestKey,String orderNo) {
        RequestRef ref=jdbc.query("""
                SELECT l.id,l.status,l.order_id,o.order_no
                FROM logistics_label_order l
                JOIN shipping_task t ON t.id=l.task_id AND t.merchant_id=l.merchant_id
                JOIN sales_order o ON o.id=t.order_id AND o.merchant_id=t.merchant_id
                WHERE l.merchant_id=?
                  AND (l.request_key=? OR LEFT(l.request_key,CHAR_LENGTH(?)+1)=CONCAT(?,'-'))
                ORDER BY l.id DESC LIMIT 1
                """,r->r.next()?new RequestRef(r.getLong(1),r.getString(2),r.getString(3),r.getString(4)):null,
                merchantId,requestKey,requestKey,requestKey);
        if(ref==null)return null;
        if(!Objects.equals(ref.orderNo(),orderNo))
            bad("KUAIDI100_REQUEST_KEY_CONFLICT","请求编号已被其他订单使用，请生成新的请求编号");
        if("SUCCESS".equals(ref.status())) {
            Long waybill=jdbc.query("SELECT id FROM logistics_waybill WHERE merchant_id=? AND provider_order_no=?",
                    r->r.next()?r.getLong(1):null,merchantId,ref.orderId());
            if(waybill!=null)return getWaybill(merchantId,waybill);
        }
        if("PENDING".equals(ref.status())||"UNKNOWN".equals(ref.status()))
            bad("KUAIDI100_LABEL_UNKNOWN","该请求已有处理中或结果未知的记录，请先核对快递100，不要重复下单");
        bad("KUAIDI100_REQUEST_KEY_USED","该请求编号已有失败记录，请核对失败原因后使用新的请求编号");
        return null;
    }

    private void markAttempt(long merchantId,long id,String state,String code,String message,String response) {
        tx.executeWithoutResult(status -> jdbc.update("""
                UPDATE logistics_label_order SET status=?,provider_code=?,provider_message=?,response_snapshot=?
                WHERE merchant_id=? AND id=? AND status IN ('PENDING','UNKNOWN')
                """,state,trimToNull(code),sanitize(message),response,merchantId,id));
    }

    private WaybillLocator lockWaybillParents(long merchantId,long waybillId) {
        WaybillLocator locator=jdbc.query("""
                SELECT t.order_id,o.order_no,l.task_id,l.provider_order_no
                FROM logistics_waybill l
                JOIN shipping_task t ON t.merchant_id=l.merchant_id AND t.id=l.task_id
                JOIN sales_order o ON o.merchant_id=t.merchant_id AND o.id=t.order_id
                WHERE l.merchant_id=? AND l.id=?
                """,r->r.next()?new WaybillLocator(r.getLong(1),r.getString(2),r.getLong(3),r.getString(4),null):null,
                merchantId,waybillId);
        if(locator==null)throw BusinessException.notFound("LOGISTICS_NOT_FOUND","物流运单不存在");
        Long lockedOrderId=SalesOrderLock.idByNumber(jdbc,merchantId,locator.orderNo());
        if(lockedOrderId==null||lockedOrderId.longValue()!=locator.orderId())
            bad("KUAIDI100_WAYBILL_ORDER_CHANGED","运单关联订单不存在或已变化");
        lockShippingTask(merchantId,locator.orderId(),locator.taskId());
        String labelStatus=lockLabelOrderStatus(merchantId,locator.providerOrderId(),locator.taskId());
        if(labelStatus==null)bad("KUAIDI100_LABEL_ORDER_MISSING","电子面单申请记录不存在");
        return new WaybillLocator(locator.orderId(),locator.orderNo(),locator.taskId(),locator.providerOrderId(),labelStatus);
    }

    private Task lockShippingTask(long merchantId,long orderId,long expectedTaskId) {
        Task task=jdbc.query("""
                SELECT id,warehouse_id,status FROM shipping_task
                WHERE merchant_id=? AND order_id=? FOR UPDATE
                """,r->r.next()?new Task(r.getLong(1),r.getLong(2),r.getString(3)):null,merchantId,orderId);
        if(task==null||task.id()!=expectedTaskId)
            throw BusinessException.conflict("KUAIDI100_SHIPPING_TASK_CHANGED","运单关联的发货任务不存在或已变化");
        return task;
    }

    private String lockLabelOrderStatus(long merchantId,String providerOrderId,long taskId) {
        return jdbc.query("""
                SELECT status FROM logistics_label_order
                WHERE merchant_id=? AND order_id=? AND task_id=? FOR UPDATE
                """,r->r.next()?r.getString(1):null,merchantId,providerOrderId,taskId);
    }

    private void markCancel(long merchantId,long waybillId,String state,String code,String message) {
        tx.executeWithoutResult(status -> jdbc.update("""
                UPDATE logistics_waybill SET cancel_status=?,provider_error_code=?,provider_error_message=?
                WHERE merchant_id=? AND id=? AND status='ACTIVE' AND cancel_status='PENDING'
                """,state,trimToNull(code),sanitize(message),merchantId,waybillId));
    }

    private String recipientAddress(String snapshot) {
        try {
            Map<String,Object> address=json.readValue(snapshot,new TypeReference<Map<String,Object>>(){});
            return text(address,"province")+text(address,"city")+text(address,"district")+text(address,"detailAddress");
        } catch(Exception ex) {
            throw BusinessException.conflict("KUAIDI100_ADDRESS_INVALID","订单收货地址快照无法读取，请先核对订单");
        }
    }

    private String providerOrderId(long merchantId,String orderNo,String carrier,String requestKey) {
        Long taskId=jdbc.query("SELECT t.id FROM shipping_task t JOIN sales_order o ON o.id=t.order_id AND o.merchant_id=t.merchant_id WHERE o.merchant_id=? AND o.order_no=?",
                r->r.next()?r.getLong(1):null,merchantId,orderNo);
        if(taskId==null)throw BusinessException.notFound("SHIPPING_TASK_NOT_FOUND","发货任务不存在");
        return "FH"+Long.toString(merchantId,36)+"-"+Long.toString(taskId,36)+"-"+carrier+"-"+sha256(requestKey).substring(0,8);
    }

    private String writeJson(Object value) {
        try{return json.writeValueAsString(value);}catch(Exception ex){throw new IllegalStateException("物流请求快照序列化失败",ex);}
    }
    private static void bad(String code,String message) {
        throw BusinessException.badRequest(code,message);
    }

    private static void validate(CreateLabelCommand c) {
        if(c==null||c.orderNo()==null||!c.orderNo().matches("[A-Za-z0-9._:-]{1,32}")
                ||c.requestKey()==null||!c.requestKey().matches("[A-Za-z0-9_-]{16,36}")
                ||(c.carrierCode()!=null&&!c.carrierCode().isBlank()&&!c.carrierCode().matches("[A-Za-z0-9]{2,24}"))
                ||(c.weight()!=null&&(c.weight().compareTo(BigDecimal.ZERO)<=0||c.weight().compareTo(new BigDecimal("1000"))>0||c.weight().scale()>3))
                ||(c.cargo()!=null&&c.cargo().length()>96)||(c.remark()!=null&&c.remark().length()>255))
            throw BusinessException.badRequest("KUAIDI100_LABEL_COMMAND_INVALID","电子面单申请参数无效");
    }
    private static String normalizeCarrier(String code) {
        if(code==null||code.isBlank())return null;
        return switch(code.trim().toUpperCase(Locale.ROOT)) {
            case "SF" -> "shunfeng"; case "ZTO" -> "zhongtong"; case "YTO" -> "yuantong";
            case "STO" -> "shentong"; case "YUNDA" -> "yunda"; case "JD" -> "jd";
            case "EMS" -> "ems"; case "JT" -> "jtexpress";
            default -> code.trim().toLowerCase(Locale.ROOT);
        };
    }
    private static void put(Map<String,Object> map,String key,String value){if(StringUtils.hasText(value))map.put(key,value.trim());}
    private static String text(Map<String,Object> map,String key){Object v=map.get(key);return v==null?"":String.valueOf(v);}
    private static String trim(String value){return value==null?"":value.trim();}
    private static String trimToNull(String value){return value==null||value.isBlank()?null:value.trim();}
    private static String sanitize(String value){if(value==null)return null;String s=value.replaceAll("[\\r\\n\\t]+"," ").trim();return s.length()>200?s.substring(0,200):s;}
    private static boolean isHttps(String value){try{return "https".equalsIgnoreCase(java.net.URI.create(value).getScheme())&&StringUtils.hasText(java.net.URI.create(value).getHost());}catch(Exception ex){return false;}}
    private static String sha256(String value){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}catch(Exception ex){throw new IllegalStateException(ex);}}

    public record CreateLabelCommand(String orderNo,String carrierCode,String requestKey,BigDecimal weight,String cargo,String remark) {}
    public record LabelOrderSummary(long id,String carrierCode,String status,String trackingNo,String labelUrl,
            String providerCode,String providerMessage,String printType,String printStatus,LocalDateTime createdAt,
            boolean supportsLabelTemplate,Long waybillId) {}
    public record LabelView(long id,String orderNo,long taskId,String provider,String carrierCode,String trackingNo,
            String status,String labelUrl,String labelOrderStatus,String printStatus,String cancelStatus,String providerTaskId,
            String providerErrorCode,String providerErrorMessage,LocalDateTime createdAt,LocalDateTime labelCreatedAt,String printType) {}
    private record OrderContext(long id,String orderNo,long warehouseId,String orderStatus,String paymentStatus,
            String fulfillmentStatus,String recipientName,String recipientPhone,String addressSnapshot) {}
    private record Task(long id,long warehouseId,String status) {}
    private record PreparedAttempt(long labelOrderId,long taskId,long orderId,String orderNo,long warehouseId,
            String recipientName,String recipientPhone,String addressSnapshot,Kuaidi100AccountService.SenderProfile sender,
            Kuaidi100AccountService.ResolvedPolicy policy,Map<String,String> credentials,String providerOrderId,Long existingWaybillId) {
        static PreparedAttempt existing(long id){return new PreparedAttempt(0,0,0,"",0,"","",null,null,null,Map.of(),"",id);}
    }
    private record CancelLocator(long orderId,String orderNo,long taskId,String providerOrderId) {}
    private record ReconcileLocator(long salesOrderId,long taskId) {}
    private record WaybillLocator(long orderId,String orderNo,long taskId,String providerOrderId,String labelOrderStatus) {}
    private record CancelContext(long waybillId,long taskId,String provider,String providerOrderId,long accountId,
            String providerTaskId,String carrierOrderNo,String carrierCode,String trackingNo,String waybillStatus,
            String cancelStatus,String printStatus,String taskStatus,long warehouseId,String orderNo) {}
    private record ReprintContext(long waybillId,String taskId,long accountId,String carrierCode,String waybillStatus,
            String taskStatus,String printStatus,String siid,String cancelStatus,String provider) {}
    private record LocalPrintContext(String provider,String waybillStatus,String labelOrderStatus,String labelUrl,
            String printStatus,String printType,boolean supportsLabelTemplate,String taskStatus,String cancelStatus) {}
    private record RequestRef(long id,String status,String orderId,String orderNo) {}
    private record ReconcileContext(long id,long taskId,long salesOrderId,String orderId,String orderNo,long warehouseId,String taskStatus,
            String carrierCode,long accountId,String status,String requestPayloadCiphertext,String labelUrl,
            String trackingNo,String printType,LocalDateTime createdAt,Long waybillId) {
        ReconcileContext withWaybillId(long id){return new ReconcileContext(this.id,taskId,salesOrderId,orderId,orderNo,warehouseId,
                taskStatus,carrierCode,accountId,status,requestPayloadCiphertext,labelUrl,trackingNo,printType,createdAt,id);}
    }
}
