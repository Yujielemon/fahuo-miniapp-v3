package com.jiejie.fahuo.app.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.logistics.Kuaidi100CredentialCipher;
import com.jiejie.fahuo.app.logistics.Kuaidi100ElectronicWaybillClient;
import com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsGateway;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.system.service.OperationLogService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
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
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Service
public class PackageWaybillService {
    private static final Logger log=LoggerFactory.getLogger(PackageWaybillService.class);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final AdminOrderService orders;
    private final Kuaidi100AccountService accounts;
    private final Kuaidi100ElectronicWaybillClient client;
    private final Kuaidi100LogisticsGateway logisticsGateway;
    private final Kuaidi100CredentialCipher cipher;
    private final OperationLogService logs;
    private final ObjectMapper json;
    private final String callbackUrl;
    private final String callbackSalt;
    private final String merchantCode;
    private final PackageSignedAggregator signedAggregator;
    private final boolean autoApplyEnabled;

    public PackageWaybillService(JdbcTemplate jdbc, PlatformTransactionManager manager,
            AdminOrderService orders, Kuaidi100AccountService accounts,
            Kuaidi100ElectronicWaybillClient client, Kuaidi100LogisticsGateway logisticsGateway,
            Kuaidi100CredentialCipher cipher, OperationLogService logs, ObjectMapper json,
            @Value("${fahuo.logistics.kuaidi100.label-callback-url:}") String callbackUrl,
            @Value("${fahuo.logistics.kuaidi100.salt:}") String callbackSalt,
            @Value("${fahuo.consumer.merchant-code:fahuo}") String merchantCode) {
        this(jdbc,manager,orders,accounts,client,logisticsGateway,cipher,logs,json,
                callbackUrl,callbackSalt,merchantCode,new PackageSignedAggregator(jdbc),true);
    }
    @Autowired
    public PackageWaybillService(JdbcTemplate jdbc, PlatformTransactionManager manager,
            AdminOrderService orders, Kuaidi100AccountService accounts,
            Kuaidi100ElectronicWaybillClient client, Kuaidi100LogisticsGateway logisticsGateway,
            Kuaidi100CredentialCipher cipher, OperationLogService logs, ObjectMapper json,
            @Value("${fahuo.logistics.kuaidi100.label-callback-url:}") String callbackUrl,
            @Value("${fahuo.logistics.kuaidi100.salt:}") String callbackSalt,
            @Value("${fahuo.consumer.merchant-code:fahuo}") String merchantCode,
            PackageSignedAggregator signedAggregator,
            @Value("${fahuo.logistics.kuaidi100.label-auto-apply-enabled:true}") boolean autoApplyEnabled) {
        this.jdbc=jdbc;
        this.tx=new TransactionTemplate(manager);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.orders=orders;
        this.accounts=accounts;
        this.client=client;
        this.logisticsGateway=logisticsGateway;
        this.cipher=cipher;
        this.logs=logs;
        this.json=json==null?new ObjectMapper():json;
        this.callbackUrl=trim(callbackUrl);
        this.callbackSalt=trim(callbackSalt);
        this.merchantCode=trim(merchantCode);
        this.signedAggregator=signedAggregator==null?new PackageSignedAggregator(jdbc):signedAggregator;
        this.autoApplyEnabled=autoApplyEnabled;
    }

    /**
     * V50-P0-2: MULTI counterpart of the V49 auto label. Triggered after a task
     * reaches PACKED, outside the packing transaction, once per package in
     * sequence. The deterministic request key AUTO-PKG-%012d (21 chars, inside
     * the 16-36 limit) makes a re-trigger return the existing waybill instead
     * of ordering twice. Failures are logged and swallowed: packing must never
     * fail because of a label; the FAILED/UNKNOWN label_order row stays visible
     * for manual retry or reconcile.
     */
    public WaybillView autoApplyForPackage(long merchantId,long actor,long fulfillmentId,long packageId) {
        if(!autoApplyEnabled) {
            log.info("package auto label skipped (switch off) fulfillmentId={} packageId={}",fulfillmentId,packageId);
            return null;
        }
        String requestKey=String.format("AUTO-PKG-%012d",packageId);
        try {
            WaybillView view=createLabel(merchantId,actor,fulfillmentId,packageId,
                    new CreateCommand(null,requestKey,null,null,null));
            log.info("[{}/{}] package auto label applied waybillId={} carrier={} trackingNo={}",
                    view.orderNo(),view.packageNo(),view.waybillId(),view.carrierCode(),view.trackingNo());
            return view;
        } catch(RuntimeException ex) {
            log.warn("package auto label failed fulfillmentId={} packageId={} requestKey={}: {}",
                    fulfillmentId,packageId,requestKey,ex.getMessage());
            return null;
        }
    }

    public void autoApplyForTask(long merchantId,long actor,long fulfillmentId,List<Long> packageIds) {
        if(packageIds==null||packageIds.isEmpty())return;
        for(Long packageId:packageIds)autoApplyForPackage(merchantId,actor,fulfillmentId,packageId);
    }

    public WaybillView createLabel(long merchantId,long actor,long fulfillmentId,long packageId,
                                   CreateCommand command) {
        validate(command);
        String requested=normalizeCarrier(command.carrierCode());
        if(!Objects.equals(requested,command.carrierCode()))
            command=new CreateCommand(requested,command.requestKey(),command.weight(),command.cargo(),command.remark());
        if(!client.enabled())bad("KUAIDI100_LABEL_DISABLED","快递100电子面单 API 未启用或缺少企业版 Key/Secret");

        PackageLocator locator=locate(merchantId,fulfillmentId,packageId);
        List<Kuaidi100AccountService.ResolvedPolicy> policies=
                accounts.resolvePolicies(merchantId,locator.warehouseId(),command.carrierCode());
        if(policies.isEmpty()) {
            log.warn("[{}/{}] package label rejected: no enabled carrier policy in warehouse {}",
                    locator.orderNo(),locator.packageNo(),locator.warehouseId());
            bad("KUAIDI100_POLICY_NOT_FOUND","该包裹所属仓库没有匹配的启用快递账号策略");
        }
        log.info("[{}/{}] package label apply started carrier={} requestKey={} candidates={}",
                locator.orderNo(),locator.packageNo(),command.carrierCode(),command.requestKey(),policies.size());

        Kuaidi100ElectronicWaybillClient.ProviderRejectedException last=null;
        for(Kuaidi100AccountService.ResolvedPolicy policy:policies) {
            Prepared prepared=prepare(merchantId,actor,fulfillmentId,packageId,locator,command,policy);
            if(prepared.existingWaybillId()!=null)return get(merchantId,fulfillmentId,packageId,prepared.existingWaybillId());
            Map<String,Object> parameters;
            try {
                parameters=orderParameters(prepared,command);
                String encrypted=cipher.encrypt(writeJson(parameters));
                int changed=jdbc.update("""
                        UPDATE logistics_package_label_order SET request_payload_ciphertext=?
                        WHERE merchant_id=? AND id=? AND status='PENDING'
                        """,encrypted,merchantId,prepared.labelOrderId());
                if(changed!=1)bad("PACKAGE_LABEL_STATE","面单申请状态已变化，请刷新后重试");
            } catch(RuntimeException ex) {
                markAttempt(merchantId,prepared.labelOrderId(),"FAILED","LOCAL_VALIDATION",ex.getMessage(),null);
                log.warn("[{}/{}] package label local validation failed carrier={} labelOrderId={}: {}",
                        locator.orderNo(),locator.packageNo(),policy.carrierCode(),prepared.labelOrderId(),ex.getMessage());
                throw ex;
            }
            try {
                Kuaidi100ElectronicWaybillClient.LabelOrderResponse response=client.order(parameters);
                return persistSuccess(merchantId,actor,prepared,response);
            } catch(Kuaidi100ElectronicWaybillClient.ProviderRejectedException rejected) {
                markAttempt(merchantId,prepared.labelOrderId(),"FAILED",rejected.providerCode(),rejected.getMessage(),null);
                log.warn("[{}/{}] package label rejected by carrier={} labelOrderId={} code={}: {}",
                        locator.orderNo(),locator.packageNo(),policy.carrierCode(),prepared.labelOrderId(),
                        rejected.providerCode(),rejected.getMessage());
                last=rejected;
                if(command.carrierCode()!=null&&!command.carrierCode().isBlank())
                    throw BusinessException.conflict("PACKAGE_LABEL_REJECTED","快递100拒绝下单："+rejected.getMessage());
            } catch(BusinessException stateChanged) {
                throw stateChanged;
            } catch(RuntimeException unknown) {
                markAttempt(merchantId,prepared.labelOrderId(),"UNKNOWN","NETWORK_UNKNOWN",
                        "快递100下单结果未知，必须使用原请求编号核对，禁止直接重下",null);
                log.error("[{}/{}] package label result UNKNOWN carrier={} labelOrderId={}; frozen for reconcile",
                        locator.orderNo(),locator.packageNo(),policy.carrierCode(),prepared.labelOrderId(),unknown);
                throw BusinessException.conflict("PACKAGE_LABEL_UNKNOWN",
                        "快递100下单结果未知，系统已冻结本次申请；请使用核对功能，不要重新申请");
            }
        }
        log.warn("[{}/{}] package label rejected by all candidate carriers requestKey={}",
                locator.orderNo(),locator.packageNo(),command.requestKey());
        throw BusinessException.conflict("PACKAGE_LABEL_ALL_CARRIERS_REJECTED",
                last==null?"没有可用的快递账号策略":"所有候选快递均拒绝下单："+last.getMessage());
    }

    private Prepared prepare(long merchantId,long actor,long fulfillmentId,long packageId,
            PackageLocator locator,CreateCommand command,Kuaidi100AccountService.ResolvedPolicy policy) {
        return tx.execute(status->{
            OrderContext order=SalesOrderLock.byNumber(jdbc,merchantId,locator.orderNo(),
                    "id,order_no,order_status,payment_status,fulfillment_status,recipient_name_snapshot,recipient_phone_snapshot,CAST(address_snapshot AS CHAR)",
                    r->r.next()?new OrderContext(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),
                            r.getString(5),r.getString(6),r.getString(7),r.getString(8)):null);
            if(order==null)throw BusinessException.notFound("ORDER_NOT_FOUND","订单不存在");
            orders.requireMultiWarehouseFulfillable(merchantId,order.orderNo());
            Fulfillment task=lockFulfillment(merchantId,fulfillmentId,order.id());
            PackageRow parcel=lockPackage(merchantId,fulfillmentId,packageId);
            if(parcel.warehouseId()!=task.warehouseId()||parcel.orderId()!=order.id())
                bad("PACKAGE_SCOPE_MISMATCH","包裹与仓库履约任务关联不一致");
            if(!Set.of("PACKED","PARTIALLY_SHIPPED","PARTIALLY_SIGNED").contains(task.status())||!"PACKED".equals(parcel.status()))
                bad("PACKAGE_LABEL_STATE","只有已打包且尚未发货的包裹可以申请电子面单");

            Long active=jdbc.query("""
                    SELECT id FROM logistics_package_waybill
                    WHERE merchant_id=? AND fulfillment_id=? AND package_id=? AND status='ACTIVE'
                    FOR UPDATE
                    """,r->r.next()?r.getLong(1):null,merchantId,fulfillmentId,packageId);
            if(active!=null) {
                String carrier=jdbc.query("SELECT carrier_code FROM logistics_package_waybill WHERE merchant_id=? AND id=?",
                        r->r.next()?r.getString(1):null,merchantId,active);
                if(command.carrierCode()!=null&&!command.carrierCode().isBlank()&&!command.carrierCode().equals(carrier))
                    bad("PACKAGE_ACTIVE_CARRIER_MISMATCH","包裹已有其他快递公司的有效面单，请先取消原面单");
                return new Prepared(0,fulfillmentId,packageId,order.id(),order.orderNo(),parcel.packageNo(),task.warehouseId(),
                        order.recipientName(),order.recipientPhone(),order.addressSnapshot(),senderForExisting(),policy,Map.of(),"","AUTO",active);
            }
            Long pending=jdbc.query("""
                    SELECT id FROM logistics_package_label_order
                    WHERE merchant_id=? AND fulfillment_id=? AND package_id=? AND status IN ('PENDING','UNKNOWN')
                    ORDER BY id DESC LIMIT 1 FOR UPDATE
                    """,r->r.next()?r.getLong(1):null,merchantId,fulfillmentId,packageId);
            if(pending!=null)bad("PACKAGE_LABEL_IN_PROGRESS","包裹已有处理中或结果未知的面单申请，请先核对原申请");

            Long validPolicy=jdbc.query("""
                    SELECT id FROM warehouse_logistics_policy
                    WHERE merchant_id=? AND id=? AND warehouse_id=? AND carrier_code=? AND account_id=? AND enabled=1
                    FOR UPDATE
                    """,r->r.next()?r.getLong(1):null,merchantId,policy.policyId(),task.warehouseId(),
                    policy.carrierCode(),policy.accountId());
            if(validPolicy==null)bad("KUAIDI100_POLICY_CHANGED","仓库快递策略已变化，请刷新后重试");
            Map<String,String> credentials=accounts.credentialsForAccount(merchantId,policy.accountId());
            accounts.validateCredentials(policy.carrierCode(),credentials);
            Kuaidi100AccountService.SenderProfile sender=accounts.sender(merchantId,task.warehouseId());
            if(sender==null)bad("KUAIDI100_SENDER_NOT_CONFIGURED","请先配置该仓库寄件人资料");

            String attemptKey=command.requestKey()+"-"+policy.carrierCode();
            String providerOrderNo=providerOrderNo(merchantId,packageId,policy.carrierCode(),command.requestKey());
            Long duplicate=jdbc.query("""
                    SELECT id FROM logistics_package_label_order
                    WHERE merchant_id=? AND fulfillment_id=? AND package_id=?
                      AND (request_key=? OR provider_order_no=?)
                    """,r->r.next()?r.getLong(1):null,merchantId,fulfillmentId,packageId,attemptKey,providerOrderNo);
            if(duplicate!=null) {
                String[] old=jdbc.query("""
                        SELECT status,package_id FROM logistics_package_label_order WHERE merchant_id=? AND id=?
                        """,r->r.next()?new String[]{r.getString(1),String.valueOf(r.getLong(2))}:null,merchantId,duplicate);
                if(old!=null&&!String.valueOf(packageId).equals(old[1]))
                    bad("PACKAGE_LABEL_REQUEST_KEY_CONFLICT","请求编号已被其他包裹使用");
                bad("PACKAGE_LABEL_REQUEST_KEY_USED","请求编号已使用，请核对原申请");
            }

            Map<String,Object> snapshot=new LinkedHashMap<>();
            snapshot.put("warehouseId",task.warehouseId());
            snapshot.put("fulfillmentId",fulfillmentId);
            snapshot.put("packageId",packageId);
            snapshot.put("carrierCode",policy.carrierCode());
            snapshot.put("selectionMode",command.carrierCode()==null||command.carrierCode().isBlank()?"AUTO":"MANUAL");
            snapshot.put("payType",policy.payType());
            snapshot.put("expType",policy.expType());
            snapshot.put("printType",policy.printType());
            snapshot.put("templateId",policy.templateId());
            snapshot.put("printerSiid",policy.printerSiid());
            jdbc.update("""
                    INSERT INTO logistics_package_label_order
                    (merchant_id,fulfillment_id,package_id,request_key,provider_order_no,carrier_code,account_id,
                     status,request_snapshot,created_by)
                    VALUES(?,?,?,?,?,?,?,'PENDING',CAST(? AS JSON),?)
                    """,merchantId,fulfillmentId,packageId,attemptKey,providerOrderNo,
                    policy.carrierCode(),policy.accountId(),writeJson(snapshot),actor);
            long labelOrderId=Objects.requireNonNull(jdbc.queryForObject("SELECT LAST_INSERT_ID()",Long.class));
            logs.record(merchantId,actor,"LOGISTICS","PACKAGE_LABEL_SUBMIT","LOGISTICS_PACKAGE",packageId,
                    "["+order.orderNo()+"/"+parcel.packageNo()+"] 提交包裹级快递100电子面单："+policy.carrierCode(),null,null);
            log.info("[{}/{}] package label submitted carrier={} labelOrderId={} providerOrderNo={}",
                    order.orderNo(),parcel.packageNo(),policy.carrierCode(),labelOrderId,providerOrderNo);
            return new Prepared(labelOrderId,fulfillmentId,packageId,order.id(),order.orderNo(),parcel.packageNo(),
                    task.warehouseId(),order.recipientName(),order.recipientPhone(),order.addressSnapshot(),
                    sender,policy,credentials,providerOrderNo,
                    command.carrierCode()==null||command.carrierCode().isBlank()?"AUTO":"MANUAL",null);
        });
    }

    private Map<String,Object> orderParameters(Prepared p,CreateCommand command) {
        var policy=p.policy();
        var credentials=p.credentials();
        Map<String,Object> values=new LinkedHashMap<>();
        put(values,"partnerId",credentials.get("partnerId"));put(values,"partnerKey",credentials.get("partnerKey"));
        put(values,"partnerSecret",credentials.get("partnerSecret"));put(values,"partnerName",credentials.get("partnerName"));
        put(values,"net",credentials.get("net"));put(values,"tbNet",credentials.get("tbNet"));
        put(values,"code",credentials.get("code"));put(values,"checkMan",credentials.get("checkMan"));
        values.put("kuaidicom",policy.carrierCode());
        Map<String,Object> receiver=new LinkedHashMap<>();
        receiver.put("name",p.recipientName());receiver.put("mobile",p.recipientPhone());
        receiver.put("printAddr",recipientAddress(p.addressSnapshot()));
        values.put("recMan",receiver);
        var sender=p.sender();
        Map<String,Object> senderNode=new LinkedHashMap<>();
        senderNode.put("name",sender.senderName());senderNode.put("mobile",sender.senderMobile());
        senderNode.put("printAddr",sender.province()+sender.city()+sender.district()+sender.detailAddress());
        if(StringUtils.hasText(sender.senderCompany()))senderNode.put("company",sender.senderCompany());
        values.put("sendMan",senderNode);
        BigDecimal weight=command.weight()==null?policy.defaultWeight():command.weight();
        if("jtexpress".equals(policy.carrierCode())&&weight==null)
            bad("KUAIDI100_WEIGHT_REQUIRED","极兔电子面单必须填写包裹重量（KG）");
        if(weight!=null)values.put("weight",weight);
        values.put("cargo",StringUtils.hasText(command.cargo())?command.cargo().trim():policy.defaultCargo());
        values.put("count",1);values.put("payType",policy.payType());
        put(values,"expType",policy.expType());put(values,"remark",command.remark());
        values.put("printType",policy.printType());
        String net=credentials.getOrDefault("net","").toLowerCase(Locale.ROOT);
        boolean platform=Set.of("taobao","cainiao","jdalpha","pinduoduowx","douyin","kuaishou",
                "weipinhui","wechatchannels","xiaohongshu").contains(net);
        if(!accounts.supportsLabelTemplate(policy.carrierCode())&&!"NON".equals(policy.printType()))
            bad("KUAIDI100_PROVIDER_PRINT_ONLY","该快递公司只能由网点打印，请将打印模式设置为 NON");
        if(Set.of("IMAGE","HTML","CLOUD").contains(policy.printType())&&!platform&&!StringUtils.hasText(policy.templateId()))
            bad("KUAIDI100_TEMPLATE_REQUIRED","当前网点账号必须配置快递100面单模板ID");
        if(Set.of("CLOUD","ORDERFIRST").contains(policy.printType())&&!StringUtils.hasText(policy.printerSiid()))
            bad("KUAIDI100_SIID_REQUIRED","云打印或先下单后打印必须配置打印设备 SIID");
        if(Set.of("CLOUD","ORDERFIRST").contains(policy.printType())
                &&(!isHttps(callbackUrl)||!StringUtils.hasText(callbackSalt)))
            bad("KUAIDI100_PRINT_CALLBACK_REQUIRED","云打印必须配置 HTTPS 打印回调地址和 Salt");
        put(values,"tempId",policy.templateId());put(values,"childTempId",policy.childTemplateId());
        put(values,"backTempId",policy.backTemplateId());put(values,"siid",policy.printerSiid());
        values.put("needChild","0");values.put("needBack","0");
        values.put("orderId",p.providerOrderNo());values.put("reorder",false);
        if(isHttps(callbackUrl)&&StringUtils.hasText(callbackSalt)) {
            values.put("callBackUrl",callbackUrl);values.put("salt",callbackSalt);
        }
        return values;
    }

    private WaybillView persistSuccess(long merchantId,long actor,Prepared p,
            Kuaidi100ElectronicWaybillClient.LabelOrderResponse response) {
        Map<String,Object> evidence=new LinkedHashMap<>();
        evidence.put("trackingNo",response.trackingNo());evidence.put("taskId",response.taskId());
        evidence.put("carrierOrderNo",response.carrierOrderNo());evidence.put("labelUrl",response.labelUrl());
        evidence.put("providerCode",response.providerCode());evidence.put("providerMessage",response.providerMessage());
        String responseJson=writeJson(evidence);
        Long waybillId=tx.execute(status->{
            OrderContext order=SalesOrderLock.byNumber(jdbc,merchantId,p.orderNo(),
                    "id,order_no,order_status,payment_status,fulfillment_status,recipient_name_snapshot,recipient_phone_snapshot,CAST(address_snapshot AS CHAR)",
                    r->r.next()?new OrderContext(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),
                            r.getString(5),r.getString(6),r.getString(7),r.getString(8)):null);
            boolean guardOk=false;
            if(order!=null) {
                try { orders.requireMultiWarehouseFulfillable(merchantId,p.orderNo()); guardOk=true; }
                catch(BusinessException blocked) { guardOk=false; }
            }
            Fulfillment task=order==null?null:lockFulfillment(merchantId,p.fulfillmentId(),p.orderId());
            PackageRow parcel=task==null?null:lockPackage(merchantId,p.fulfillmentId(),p.packageId());
            Long active=jdbc.query("""
                    SELECT id FROM logistics_package_waybill
                    WHERE merchant_id=? AND fulfillment_id=? AND package_id=? AND status='ACTIVE' FOR UPDATE
                    """,r->r.next()?r.getLong(1):null,merchantId,p.fulfillmentId(),p.packageId());
            String labelState=jdbc.query("""
                    SELECT status FROM logistics_package_label_order WHERE merchant_id=? AND id=? FOR UPDATE
                    """,r->r.next()?r.getString(1):null,merchantId,p.labelOrderId());
            boolean stateOk=order!=null&&task!=null&&parcel!=null&&parcel.orderId()==p.orderId()
                    &&"PACKED".equals(parcel.status())
                    &&Set.of("PACKED","PARTIALLY_SHIPPED","PARTIALLY_SIGNED").contains(task.status())
                    &&"PAID".equals(order.orderStatus())&&"PAID".equals(order.paymentStatus())
                    &&Set.of("UNFULFILLED","PACKED","PARTIALLY_SHIPPED").contains(order.fulfillmentStatus())
                    &&active==null
                    &&Set.of("PENDING","UNKNOWN","SUCCESS").contains(labelState)&&guardOk;
            if(!stateOk) {
                jdbc.update("""
                        UPDATE logistics_package_label_order SET status='UNKNOWN',tracking_no=?,kuaidi100_task_id=?,
                        kd_com_order_num=?,label_url=?,provider_code='LOCAL_STATE_CHANGED',
                        provider_message='快递100可能已生成运单，但本地订单/包裹状态已变化，必须人工核对',
                        response_snapshot=CAST(? AS JSON)
                        WHERE merchant_id=? AND id=? AND status IN ('PENDING','UNKNOWN')
                        """,response.trackingNo(),response.taskId(),response.carrierOrderNo(),response.labelUrl(),
                        responseJson,merchantId,p.labelOrderId());
                log.error("[{}/{}] package label frozen UNKNOWN after provider success: local state changed "
                        + "labelOrderId={} trackingNo={} orderStatus={} fulfillmentStatus={} taskStatus={} parcelStatus={} guardOk={}",
                        p.orderNo(),p.packageNo(),p.labelOrderId(),response.trackingNo(),
                        order==null?null:order.orderStatus(),order==null?null:order.fulfillmentStatus(),
                        task==null?null:task.status(),parcel==null?null:parcel.status(),guardOk);
                return null;
            }
            jdbc.update("""
                    INSERT INTO logistics_package_waybill
                    (merchant_id,fulfillment_id,package_id,label_order_id,provider,provider_order_no,account_id,
                     kuaidi100_task_id,kd_com_order_num,carrier_code,tracking_no,status,label_url,label_order_status,
                     print_status,created_by)
                    VALUES(?,?,?,?,'KUAIDI100',?,?,?,?,?,?,'ACTIVE',?,'SUCCESS','PENDING',?)
                    """,merchantId,p.fulfillmentId(),p.packageId(),p.labelOrderId(),p.providerOrderNo(),
                    p.policy().accountId(),response.taskId(),response.carrierOrderNo(),p.policy().carrierCode(),
                    response.trackingNo(),response.labelUrl(),actor);
            long id=Objects.requireNonNull(jdbc.queryForObject("SELECT LAST_INSERT_ID()",Long.class));
            int changed=jdbc.update("""
                    UPDATE logistics_package_label_order SET status='SUCCESS',tracking_no=?,kuaidi100_task_id=?,
                    kd_com_order_num=?,label_url=?,provider_code=?,provider_message=?,response_snapshot=CAST(? AS JSON)
                    WHERE merchant_id=? AND id=? AND status IN ('PENDING','UNKNOWN','SUCCESS')
                    """,response.trackingNo(),response.taskId(),response.carrierOrderNo(),response.labelUrl(),
                    response.providerCode(),response.providerMessage(),responseJson,merchantId,p.labelOrderId());
            if(changed!=1)throw new IllegalStateException("包裹电子面单申请状态已变化，拒绝覆盖");
            jdbc.update("""
                    UPDATE logistics_package SET carrier_code=?,account_id=?,selection_mode=?
                    WHERE merchant_id=? AND fulfillment_id=? AND id=?
                    """,p.policy().carrierCode(),p.policy().accountId(),p.selectionMode(),merchantId,p.fulfillmentId(),p.packageId());
            logs.record(merchantId,actor,"LOGISTICS","PACKAGE_LABEL_SUCCESS","LOGISTICS_PACKAGE_WAYBILL",id,
                    "["+p.orderNo()+"/"+p.packageNo()+"] 包裹级快递100面单申请成功："+p.policy().carrierCode()
                            +" 运单号 "+response.trackingNo(),null,null);
            log.info("[{}/{}] package label success waybillId={} carrier={} trackingNo={}",
                    p.orderNo(),p.packageNo(),id,p.policy().carrierCode(),response.trackingNo());
            return id;
        });
        if(waybillId==null)throw BusinessException.conflict("PACKAGE_LABEL_LOCAL_STATE_CHANGED",
                "快递100可能已生成面单，但本地状态发生变化；申请已冻结，请先核对外部运单");
        return get(merchantId,p.fulfillmentId(),p.packageId(),waybillId);
    }

    public WaybillView cancel(long merchantId,long actor,long fulfillmentId,long packageId,long waybillId,String reason) {
        if(reason==null||reason.isBlank()||reason.trim().length()>255)
            bad("PACKAGE_LABEL_CANCEL_REASON","请填写取消原因");
        if(!client.enabled())bad("KUAIDI100_LABEL_DISABLED","快递100电子面单 API 未启用");
        CancelContext c=tx.execute(status->{
            PackageLocator locator=locate(merchantId,fulfillmentId,packageId);
            SalesOrderLock.byNumber(jdbc,merchantId,locator.orderNo(),"id",r->r.next()?r.getLong(1):null);
            Fulfillment task=lockFulfillment(merchantId,fulfillmentId,locator.orderId());
            PackageRow parcel=lockPackage(merchantId,fulfillmentId,packageId);
            CancelContext row=jdbc.query("""
                    SELECT w.id,w.provider_order_no,w.account_id,w.kuaidi100_task_id,w.kd_com_order_num,
                           w.carrier_code,w.tracking_no,w.status,w.cancel_status,w.print_status,
                           l.status,JSON_UNQUOTE(JSON_EXTRACT(l.request_snapshot,'$.expType')),
                           JSON_UNQUOTE(JSON_EXTRACT(l.request_snapshot,'$.printType'))
                    FROM logistics_package_waybill w
                    JOIN logistics_package_label_order l ON l.merchant_id=w.merchant_id AND l.id=w.label_order_id
                    WHERE w.merchant_id=? AND w.fulfillment_id=? AND w.package_id=? AND w.id=? FOR UPDATE
                    """,r->r.next()?new CancelContext(r.getLong(1),r.getString(2),r.getLong(3),r.getString(4),
                    r.getString(5),r.getString(6),r.getString(7),r.getString(8),r.getString(9),r.getString(10),
                    r.getString(11),r.getString(12),r.getString(13)):null,merchantId,fulfillmentId,packageId,waybillId);
            if(row==null)throw BusinessException.notFound("PACKAGE_WAYBILL_NOT_FOUND","包裹运单不存在");
            if("VOID".equals(row.status())&&"SUCCESS".equals(row.cancelStatus()))return row;
            if(!"ACTIVE".equals(row.status())||!"PACKED".equals(parcel.status())
                    ||!Set.of("PACKED","PARTIALLY_SHIPPED","PARTIALLY_SIGNED").contains(task.status()))
                bad("PACKAGE_WAYBILL_CANCEL_SCOPE","仅未发货的有效包裹运单允许取消");
            if(!"SUCCESS".equals(row.labelStatus()))
                bad("PACKAGE_CANCEL_LABEL_STATE","面单申请状态不是成功，请先核对原申请记录");
            Integer supports=jdbc.query("SELECT supports_cancel FROM logistics_carrier WHERE carrier_code=?",
                    r->r.next()?r.getInt(1):null,row.carrierCode());
            if(!Integer.valueOf(1).equals(supports))
                bad("KUAIDI100_CARRIER_CANCEL_UNSUPPORTED","该承运商未标记支持在线取消，请联系网点核实");
            if("PENDING".equals(row.cancelStatus())||"UNKNOWN".equals(row.cancelStatus())
                    ||printStateBlocksCancellation(row.printType(),row.printStatus()))
                bad("PACKAGE_WAYBILL_STATE_UNKNOWN","取消结果未知，或云打印仍在处理中；请先核对，不得重复操作");
            jdbc.update("""
                    UPDATE logistics_package_waybill SET cancel_status='PENDING'
                    WHERE merchant_id=? AND id=? AND status='ACTIVE'
                    """,merchantId,waybillId);
            return row;
        });
        if("VOID".equals(c.status())&&"SUCCESS".equals(c.cancelStatus()))return get(merchantId,fulfillmentId,packageId,waybillId);
        PackageLocator cancelLocator=locate(merchantId,fulfillmentId,packageId);
        log.info("[{}/{}] package label cancel started waybillId={} carrier={} trackingNo={} reason={}",
                cancelLocator.orderNo(),cancelLocator.packageNo(),waybillId,c.carrierCode(),c.trackingNo(),reason.trim());
        Map<String,String> credentials=accounts.credentialsForAccount(merchantId,c.accountId());
        Map<String,Object> values=new LinkedHashMap<>();
        put(values,"partnerId",credentials.get("partnerId"));put(values,"partnerKey",credentials.get("partnerKey"));
        put(values,"partnerSecret",credentials.get("partnerSecret"));put(values,"partnerName",credentials.get("partnerName"));
        put(values,"net",credentials.get("net"));put(values,"code",credentials.get("code"));
        put(values,"checkMan",credentials.get("checkMan"));values.put("kuaidicom",c.carrierCode());
        values.put("kuaidinum",c.trackingNo());put(values,"orderId",c.carrierOrderNo());
        put(values,"expType",c.expType());values.put("reason",reason.trim());
        try {
            client.cancel(values);
            tx.executeWithoutResult(s->{
                int changed=jdbc.update("""
                        UPDATE logistics_package_waybill SET status='VOID',label_order_status='CANCELLED',
                        cancel_status='SUCCESS',cancelled_at=NOW(3),label_url=NULL,provider_error_code=NULL,
                        provider_error_message=NULL
                        WHERE merchant_id=? AND id=? AND status='ACTIVE' AND cancel_status='PENDING'
                        """,merchantId,waybillId);
                if(changed!=1)throw new IllegalStateException("包裹运单取消状态已变化");
                int labelChanged=jdbc.update("""
                        UPDATE logistics_package_label_order SET status='CANCELLED'
                        WHERE merchant_id=? AND provider_order_no=? AND status='SUCCESS'
                        """,merchantId,c.providerOrderNo());
                if(labelChanged!=1)throw new IllegalStateException("面单申请状态已变化，取消结果需要人工核对");
                logs.record(merchantId,actor,"LOGISTICS","PACKAGE_LABEL_CANCEL_SUCCESS","LOGISTICS_PACKAGE_WAYBILL",
                        waybillId,"["+cancelLocator.orderNo()+"/"+cancelLocator.packageNo()+"] 快递100包裹面单取消成功 运单号 "
                                +c.trackingNo(),null,null);
                log.info("[{}/{}] package label cancel success waybillId={} trackingNo={}",
                        cancelLocator.orderNo(),cancelLocator.packageNo(),waybillId,c.trackingNo());
            });
        } catch(Kuaidi100ElectronicWaybillClient.ProviderRejectedException rejected) {
            markCancel(merchantId,waybillId,"FAILED",rejected.providerCode(),rejected.getMessage());
            log.warn("[{}/{}] package label cancel rejected waybillId={} code={}: {}",
                    cancelLocator.orderNo(),cancelLocator.packageNo(),waybillId,rejected.providerCode(),rejected.getMessage());
            throw BusinessException.conflict("PACKAGE_LABEL_CANCEL_REJECTED","快递100拒绝取消："+rejected.getMessage());
        } catch(RuntimeException unknown) {
            markCancel(merchantId,waybillId,"UNKNOWN","NETWORK_UNKNOWN","取消结果未知，请到快递100核对");
            log.error("[{}/{}] package label cancel result UNKNOWN waybillId={}; waybill stays ACTIVE",
                    cancelLocator.orderNo(),cancelLocator.packageNo(),waybillId,unknown);
            throw BusinessException.conflict("PACKAGE_LABEL_CANCEL_UNKNOWN","取消结果未知，本地运单保持有效，请先到快递100核对");
        }
        return get(merchantId,fulfillmentId,packageId,waybillId);
    }

    public WaybillView reconcileCancel(long merchantId,long actor,long fulfillmentId,long packageId,long waybillId,
            String decision,String evidenceReference,String note) {
        validateResolutionEvidence(decision,evidenceReference,note,
                Set.of("CONFIRMED_CANCELLED","CONFIRMED_ACTIVE"));
        String normalizedDecision=decision.trim();
        return tx.execute(status->{
            PackageLocator locator=locate(merchantId,fulfillmentId,packageId);
            SalesOrderLock.byNumber(jdbc,merchantId,locator.orderNo(),"id",r->r.next()?r.getLong(1):null);
            if("CONFIRMED_ACTIVE".equals(normalizedDecision))
                orders.requireMultiWarehouseFulfillable(merchantId,locator.orderNo());
            Fulfillment task=lockFulfillment(merchantId,fulfillmentId,locator.orderId());
            PackageRow parcel=lockPackage(merchantId,fulfillmentId,packageId);
            CancelResolutionContext current=jdbc.query("""
                    SELECT status,cancel_status,label_order_id
                    FROM logistics_package_waybill
                    WHERE merchant_id=? AND fulfillment_id=? AND package_id=? AND id=? FOR UPDATE
                    """,r->r.next()?new CancelResolutionContext(r.getString(1),r.getString(2),r.getLong(3)):null,
                    merchantId,fulfillmentId,packageId,waybillId);
            if(current==null)throw BusinessException.notFound("PACKAGE_WAYBILL_NOT_FOUND","包裹运单不存在");
            if("CONFIRMED_CANCELLED".equals(normalizedDecision)
                    &&"VOID".equals(current.status())&&"SUCCESS".equals(current.cancelStatus()))
                return get(merchantId,fulfillmentId,packageId,waybillId);
            if(!"ACTIVE".equals(current.status())||!"UNKNOWN".equals(current.cancelStatus()))
                bad("PACKAGE_CANCEL_RECONCILE_STATE","只有取消结果未知的有效运单允许人工核对");
            if("CONFIRMED_CANCELLED".equals(normalizedDecision)) {
                int changed=jdbc.update("""
                        UPDATE logistics_package_waybill SET status='VOID',label_order_status='CANCELLED',
                        cancel_status='SUCCESS',cancelled_at=NOW(3),label_url=NULL,
                        provider_error_code=NULL,provider_error_message=NULL
                        WHERE merchant_id=? AND id=? AND status='ACTIVE' AND cancel_status='UNKNOWN'
                        """,merchantId,waybillId);
                if(changed!=1)bad("PACKAGE_CANCEL_RECONCILE_RACE","运单状态已变化，请刷新后重新核对");
                int labelChanged=jdbc.update("""
                        UPDATE logistics_package_label_order SET status='CANCELLED'
                        WHERE merchant_id=? AND id=? AND status='SUCCESS'
                        """,merchantId,current.labelOrderId());
                if(labelChanged!=1)bad("PACKAGE_CANCEL_LABEL_STATE","面单申请状态已变化，无法确认取消完成");
            } else {
                if(!"PACKED".equals(parcel.status())
                        ||!Set.of("PACKED","PARTIALLY_SHIPPED","PARTIALLY_SIGNED").contains(task.status()))
                    bad("PACKAGE_CANCEL_RECONCILE_SCOPE","包裹已不处于可继续履约状态，不能恢复有效运单");
                int changed=jdbc.update("""
                        UPDATE logistics_package_waybill SET cancel_status='FAILED',
                        provider_error_code='MANUAL_CONFIRMED_ACTIVE',
                        provider_error_message='人工核实快递100运单仍有效；可重新取消或继续发货'
                        WHERE merchant_id=? AND id=? AND status='ACTIVE' AND cancel_status='UNKNOWN'
                        """,merchantId,waybillId);
                if(changed!=1)bad("PACKAGE_CANCEL_RECONCILE_RACE","运单状态已变化，请刷新后重新核对");
            }
            logs.record(merchantId,actor,"LOGISTICS","PACKAGE_CANCEL_RECONCILED",
                    "LOGISTICS_PACKAGE_WAYBILL",waybillId,
                    "["+locator.orderNo()+"/"+locator.packageNo()+"] "
                            +resolutionDescription("取消核对",normalizedDecision,evidenceReference,note),null,null);
            log.info("[{}/{}] package cancel reconciled waybillId={} decision={}",
                    locator.orderNo(),locator.packageNo(),waybillId,normalizedDecision);
            return get(merchantId,fulfillmentId,packageId,waybillId);
        });
    }

    public WaybillView reconcilePrint(long merchantId,long actor,long fulfillmentId,long packageId,long waybillId,
            String decision,String evidenceReference,String note) {
        validateResolutionEvidence(decision,evidenceReference,note,
                Set.of("CONFIRMED_PRINTED","CONFIRMED_NOT_PRINTED"));
        String normalizedDecision=decision.trim();
        return tx.execute(status->{
            PackageLocator locator=locate(merchantId,fulfillmentId,packageId);
            SalesOrderLock.byNumber(jdbc,merchantId,locator.orderNo(),"id",r->r.next()?r.getLong(1):null);
            Fulfillment task=lockFulfillment(merchantId,fulfillmentId,locator.orderId());
            PackageRow parcel=lockPackage(merchantId,fulfillmentId,packageId);
            PrintResolutionContext current=jdbc.query("""
                    SELECT w.status,w.print_status,w.label_order_status,l.status,
                           JSON_UNQUOTE(JSON_EXTRACT(l.request_snapshot,'$.printType'))
                    FROM logistics_package_waybill w
                    JOIN logistics_package_label_order l ON l.merchant_id=w.merchant_id AND l.id=w.label_order_id
                    WHERE w.merchant_id=? AND w.fulfillment_id=? AND w.package_id=? AND w.id=? FOR UPDATE
                    """,r->r.next()?new PrintResolutionContext(r.getString(1),r.getString(2),r.getString(3),
                    r.getString(4),r.getString(5)):null,merchantId,fulfillmentId,packageId,waybillId);
            if(current==null)throw BusinessException.notFound("PACKAGE_WAYBILL_NOT_FOUND","包裹运单不存在");
            if("CONFIRMED_PRINTED".equals(normalizedDecision)&&"SUCCESS".equals(current.printStatus()))
                return get(merchantId,fulfillmentId,packageId,waybillId);
            if("CONFIRMED_NOT_PRINTED".equals(normalizedDecision)&&"FAILED".equals(current.printStatus()))
                return get(merchantId,fulfillmentId,packageId,waybillId);
            boolean cloudPending="PENDING".equals(current.printStatus())
                    &&Set.of("CLOUD","ORDERFIRST").contains(current.printType());
            if(!"ACTIVE".equals(current.status())||!"SUCCESS".equals(current.labelOrderStatus())
                    ||!"SUCCESS".equals(current.labelRequestStatus())||!"PACKED".equals(parcel.status())
                    ||!Set.of("PACKED","PARTIALLY_SHIPPED","PARTIALLY_SIGNED").contains(task.status())
                    ||(!"UNKNOWN".equals(current.printStatus())&&!cloudPending))
                bad("PACKAGE_PRINT_RECONCILE_STATE","只有打印结果未知，或云打印回调超时的未发货包裹允许人工核对");
            String next="CONFIRMED_PRINTED".equals(normalizedDecision)?"SUCCESS":"FAILED";
            String errorCode="SUCCESS".equals(next)?null:"MANUAL_PRINT_NOT_COMPLETED";
            String errorMessage="SUCCESS".equals(next)?null:"人工核实面单尚未打印成功；允许重新打印或取消";
            int changed=jdbc.update("""
                    UPDATE logistics_package_waybill SET print_status=?,provider_error_code=?,
                    provider_error_message=? WHERE merchant_id=? AND id=? AND status='ACTIVE'
                    AND print_status IN ('PENDING','UNKNOWN')
                    """,next,errorCode,errorMessage,merchantId,waybillId);
            if(changed!=1)bad("PACKAGE_PRINT_RECONCILE_RACE","打印状态已变化，请刷新后重新核对");
            logs.record(merchantId,actor,"LOGISTICS","PACKAGE_PRINT_RECONCILED",
                    "LOGISTICS_PACKAGE_WAYBILL",waybillId,
                    "["+locator.orderNo()+"/"+locator.packageNo()+"] "
                            +resolutionDescription("打印核对",normalizedDecision,evidenceReference,note),null,null);
            log.info("[{}/{}] package print reconciled waybillId={} decision={} printStatus={}",
                    locator.orderNo(),locator.packageNo(),waybillId,normalizedDecision,next);
            return get(merchantId,fulfillmentId,packageId,waybillId);
        });
    }

    public WaybillView confirmPrint(long merchantId,long actor,long fulfillmentId,long packageId,long waybillId,boolean providerPrint) {
        return tx.execute(status->{
            PackageLocator locator=locate(merchantId,fulfillmentId,packageId);
            SalesOrderLock.byNumber(jdbc,merchantId,locator.orderNo(),"id",r->r.next()?r.getLong(1):null);
            Fulfillment task=lockFulfillment(merchantId,fulfillmentId,locator.orderId());
            PackageRow parcel=lockPackage(merchantId,fulfillmentId,packageId);
            // FOR UPDATE OF w: never lock the shared carrier dictionary row.
            PrintContext c=jdbc.query("""
                    SELECT w.status,w.label_order_status,w.label_url,w.print_status,
                           JSON_UNQUOTE(JSON_EXTRACT(l.request_snapshot,'$.printType')),carrier.supports_label_template
                    FROM logistics_package_waybill w
                    JOIN logistics_package_label_order l ON l.merchant_id=w.merchant_id AND l.id=w.label_order_id
                    JOIN logistics_carrier carrier ON carrier.carrier_code=w.carrier_code
                    WHERE w.merchant_id=? AND w.fulfillment_id=? AND w.package_id=? AND w.id=? FOR UPDATE OF w
                    """,r->r.next()?new PrintContext(r.getString(1),r.getString(2),r.getString(3),
                    r.getString(4),r.getString(5),r.getBoolean(6)):null,merchantId,fulfillmentId,packageId,waybillId);
            if(c==null)throw BusinessException.notFound("PACKAGE_WAYBILL_NOT_FOUND","包裹运单不存在");
            if(!"ACTIVE".equals(c.status())||!"SUCCESS".equals(c.labelStatus())||!"PACKED".equals(parcel.status())
                    ||!Set.of("PACKED","PARTIALLY_SHIPPED","PARTIALLY_SIGNED").contains(task.status()))
                bad("PACKAGE_PRINT_STATE","当前包裹运单不允许确认打印");
            if(providerPrint) {
                if(!"NON".equals(c.printType()))
                    bad("PACKAGE_PROVIDER_PRINT_SCOPE","仅不返回模板且设置为 NON 的快递公司允许网点打印确认");
            } else {
                if(!Set.of("IMAGE","HTML").contains(c.printType())||!StringUtils.hasText(c.labelUrl()))
                    bad("PACKAGE_LOCAL_PRINT_SCOPE","仅有可用面单链接的 IMAGE/HTML 模式允许本地打印确认");
            }
            if("SUCCESS".equals(c.printStatus()))return get(merchantId,fulfillmentId,packageId,waybillId);
            if(c.printStatus()!=null&&!Set.of("PENDING","FAILED").contains(c.printStatus()))
                bad("PACKAGE_PRINT_UNKNOWN","打印状态未知，请先核对打印结果");
            jdbc.update("""
                    UPDATE logistics_package_waybill SET print_status='SUCCESS',provider_error_code=NULL,
                    provider_error_message=NULL WHERE merchant_id=? AND id=? AND status='ACTIVE'
                    """,merchantId,waybillId);
            logs.record(merchantId,actor,"LOGISTICS",providerPrint?"PACKAGE_PROVIDER_PRINT_CONFIRMED":"PACKAGE_LOCAL_PRINT_CONFIRMED",
                    "LOGISTICS_PACKAGE_WAYBILL",waybillId,
                    "["+locator.orderNo()+"/"+locator.packageNo()+"] "
                            +(providerPrint?"确认网点已打印包裹面单":"确认本地已打印包裹面单"),null,null);
            log.info("[{}/{}] package print confirmed waybillId={} providerPrint={}",
                    locator.orderNo(),locator.packageNo(),waybillId,providerPrint);
            return get(merchantId,fulfillmentId,packageId,waybillId);
        });
    }

    public WaybillView reprint(long merchantId,long actor,long fulfillmentId,long packageId,long waybillId) {
        if(!client.enabled())bad("KUAIDI100_LABEL_DISABLED","快递100电子面单 API 未启用");
        ReprintContext c=tx.execute(status->{
            PackageLocator locator=locate(merchantId,fulfillmentId,packageId);
            SalesOrderLock.byNumber(jdbc,merchantId,locator.orderNo(),"id",r->r.next()?r.getLong(1):null);
            Fulfillment task=lockFulfillment(merchantId,fulfillmentId,locator.orderId());
            PackageRow parcel=lockPackage(merchantId,fulfillmentId,packageId);
            ReprintContext row=jdbc.query("""
                    SELECT w.kuaidi100_task_id,w.account_id,w.carrier_code,w.status,w.print_status,
                           JSON_UNQUOTE(JSON_EXTRACT(l.request_snapshot,'$.printType')),
                           JSON_UNQUOTE(JSON_EXTRACT(l.request_snapshot,'$.printerSiid'))
                    FROM logistics_package_waybill w
                    JOIN logistics_package_label_order l ON l.merchant_id=w.merchant_id AND l.id=w.label_order_id
                    WHERE w.merchant_id=? AND w.fulfillment_id=? AND w.package_id=? AND w.id=? FOR UPDATE
                    """,r->r.next()?new ReprintContext(r.getString(1),r.getLong(2),r.getString(3),
                    r.getString(4),r.getString(5),r.getString(6),r.getString(7)):null,
                    merchantId,fulfillmentId,packageId,waybillId);
            if(row==null)throw BusinessException.notFound("PACKAGE_WAYBILL_NOT_FOUND","包裹运单不存在");
            if(!"ACTIVE".equals(row.status())||!"PACKED".equals(parcel.status())
                    ||!Set.of("PACKED","PARTIALLY_SHIPPED","PARTIALLY_SIGNED").contains(task.status())
                    ||!Set.of("CLOUD","ORDERFIRST").contains(row.printType())||!StringUtils.hasText(row.taskId()))
                bad("PACKAGE_REPRINT_SCOPE","仅未发货且支持云打印/先下单后打印的包裹运单允许平台复打");
            if("PENDING".equals(row.printStatus())||"UNKNOWN".equals(row.printStatus()))
                bad("PACKAGE_REPRINT_UNKNOWN","已有打印任务处理中或结果未知，请先核对");
            jdbc.update("UPDATE logistics_package_waybill SET print_status='PENDING' WHERE merchant_id=? AND id=?",
                    merchantId,waybillId);
            return row;
        });
        PackageLocator reprintLocator=locate(merchantId,fulfillmentId,packageId);
        log.info("[{}/{}] package label reprint started waybillId={} carrier={}",
                reprintLocator.orderNo(),reprintLocator.packageNo(),waybillId,c.carrierCode());
        try {
            client.reprint(c.taskId(),c.siid());
        } catch(Kuaidi100ElectronicWaybillClient.ProviderRejectedException rejected) {
            markPrint(merchantId,waybillId,"FAILED",rejected.providerCode(),rejected.getMessage());
            log.warn("[{}/{}] package label reprint rejected waybillId={} code={}: {}",
                    reprintLocator.orderNo(),reprintLocator.packageNo(),waybillId,
                    rejected.providerCode(),rejected.getMessage());
            throw BusinessException.conflict("PACKAGE_REPRINT_REJECTED","快递100拒绝复打："+rejected.getMessage());
        } catch(RuntimeException unknown) {
            markPrint(merchantId,waybillId,"UNKNOWN","NETWORK_UNKNOWN","复打结果未知，请先核对快递100");
            log.error("[{}/{}] package label reprint result UNKNOWN waybillId={}",
                    reprintLocator.orderNo(),reprintLocator.packageNo(),waybillId,unknown);
            throw BusinessException.conflict("PACKAGE_REPRINT_UNKNOWN","复打结果未知，请勿重复提交");
        }
        logs.record(merchantId,actor,"LOGISTICS","PACKAGE_LABEL_REPRINT","LOGISTICS_PACKAGE_WAYBILL",waybillId,
                "["+reprintLocator.orderNo()+"/"+reprintLocator.packageNo()+"] 提交包裹面单云打印复打",null,null);
        log.info("[{}/{}] package label reprint submitted waybillId={}",
                reprintLocator.orderNo(),reprintLocator.packageNo(),waybillId);
        return get(merchantId,fulfillmentId,packageId,waybillId);
    }

    public WaybillView reconcile(long merchantId,long actor,long fulfillmentId,long packageId,long labelOrderId) {
        if(!client.enabled())bad("KUAIDI100_LABEL_DISABLED","快递100电子面单 API 未启用");
        Reconcile c=tx.execute(status->{
            PackageLocator locator=locate(merchantId,fulfillmentId,packageId);
            SalesOrderLock.byNumber(jdbc,merchantId,locator.orderNo(),"id",r->r.next()?r.getLong(1):null);
            orders.requireMultiWarehouseFulfillable(merchantId,locator.orderNo());
            lockFulfillment(merchantId,fulfillmentId,locator.orderId());
            PackageRow parcel=lockPackage(merchantId,fulfillmentId,packageId);
            // Keep the shared lock order: order -> fulfillment -> package -> active waybill -> label order.
            Long active=jdbc.query("""
                    SELECT id FROM logistics_package_waybill WHERE merchant_id=? AND package_id=? AND status='ACTIVE' FOR UPDATE
                    """,r->r.next()?r.getLong(1):null,merchantId,packageId);
            Reconcile row=jdbc.query("""
                    SELECT l.id,l.provider_order_no,l.status,l.request_payload_ciphertext,l.tracking_no,
                           l.created_at,l.carrier_code,l.account_id
                    FROM logistics_package_label_order l
                    WHERE l.merchant_id=? AND l.fulfillment_id=? AND l.package_id=? AND l.id=? FOR UPDATE
                    """,r->r.next()?new Reconcile(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),
                    r.getString(5),r.getObject(6,LocalDateTime.class),r.getString(7),r.getLong(8),null):null,
                    merchantId,fulfillmentId,packageId,labelOrderId);
            if(row==null)throw BusinessException.notFound("PACKAGE_LABEL_ORDER_NOT_FOUND","包裹面单申请记录不存在");
            if(!Set.of("PENDING","UNKNOWN","SUCCESS").contains(row.status()))
                bad("PACKAGE_RECONCILE_STATE","当前申请状态不允许核对");
            if(row.createdAt()==null||row.createdAt().isBefore(LocalDateTime.now().minusHours(48)))
                bad("PACKAGE_RECONCILE_EXPIRED","已超过快递10048小时幂等核对窗口，请人工核实");
            if(!"PACKED".equals(parcel.status())||!StringUtils.hasText(row.payload()))
                bad("PACKAGE_RECONCILE_NOT_READY","包裹状态不允许核对或缺少加密原始请求");
            if(active!=null) {
                if("SUCCESS".equals(row.status()))return row.withWaybillId(active);
                bad("PACKAGE_RECONCILE_ACTIVE_WAYBILL","包裹已有有效运单，请先刷新，不得再次申请");
            }
            return row;
        });
        if(c.waybillId()!=null)return get(merchantId,fulfillmentId,packageId,c.waybillId());
        final Map<String,Object> parameters;
        try { parameters=json.readValue(cipher.decrypt(c.payload()),new TypeReference<Map<String,Object>>(){}); }
        catch(Exception ex){
            log.error("package label reconcile decrypt failed labelOrderId={} packageId={}",labelOrderId,packageId,ex);
            throw BusinessException.conflict("PACKAGE_RECONCILE_DECRYPT_FAILED","原始请求无法解密，请检查服务端密钥");
        }
        PackageLocator reconcileLocator=locate(merchantId,fulfillmentId,packageId);
        log.info("[{}/{}] package label reconcile started labelOrderId={} carrier={}",
                reconcileLocator.orderNo(),reconcileLocator.packageNo(),labelOrderId,c.carrierCode());
        final Kuaidi100ElectronicWaybillClient.LabelOrderResponse response;
        try { response=client.order(parameters); }
        catch(Kuaidi100ElectronicWaybillClient.ProviderRejectedException rejected) {
            markAttempt(merchantId,labelOrderId,"FAILED",rejected.providerCode(),rejected.getMessage(),null);
            log.warn("[{}/{}] package label reconcile rejected labelOrderId={} code={}: {}",
                    reconcileLocator.orderNo(),reconcileLocator.packageNo(),labelOrderId,
                    rejected.providerCode(),rejected.getMessage());
            throw BusinessException.conflict("PACKAGE_RECONCILE_REJECTED","快递100核对请求被拒绝："+rejected.getMessage());
        } catch(RuntimeException unknown) {
            markAttempt(merchantId,labelOrderId,"UNKNOWN","NETWORK_UNKNOWN","核对结果仍未知",null);
            log.error("[{}/{}] package label reconcile result still UNKNOWN labelOrderId={}",
                    reconcileLocator.orderNo(),reconcileLocator.packageNo(),labelOrderId,unknown);
            throw BusinessException.conflict("PACKAGE_RECONCILE_UNKNOWN","核对结果仍未知，请稍后再试");
        }
        if("SUCCESS".equals(c.status())&&!Objects.equals(c.trackingNo(),response.trackingNo()))
            throw BusinessException.conflict("PACKAGE_RECONCILE_TRACKING_MISMATCH","快递100返回运单号与原记录不一致，停止自动更新");
        PackageLocator locator=locate(merchantId,fulfillmentId,packageId);
        Prepared prepared=new Prepared(labelOrderId,fulfillmentId,packageId,locator.orderId(),locator.orderNo(),locator.packageNo(),locator.warehouseId(),"","",null,
                new Kuaidi100AccountService.SenderProfile(locator.warehouseId(),"","","","","","","",null),
                new Kuaidi100AccountService.ResolvedPolicy(0,c.carrierCode(),c.accountId(),1,null,null,"NON",null,null,null,null,"服装",null,Map.of(),"reconcile"),
                Map.of(),c.providerOrderNo(),"MANUAL",null);
        return persistReconciled(merchantId,actor,prepared,response);
    }

    private WaybillView persistReconciled(long merchantId,long actor,Prepared p,
            Kuaidi100ElectronicWaybillClient.LabelOrderResponse response) {
        // Reconciliation reuses the same state-safe persistence path. It is allowed only
        // after the package/order lock chain and the exact encrypted provider payload were verified.
        return persistSuccess(merchantId,actor,p,response);
    }

    public WaybillView syncTrack(long merchantId,long actor,long fulfillmentId,long packageId,long waybillId) {
        return syncTrack(merchantId,actor,fulfillmentId,packageId,waybillId,"STAFF");
    }

    /**
     * V45-3 W02: actorType distinguishes staff from consumer-triggered syncs.
     * sys_operation_log.operator_id is a foreign key to sys_staff, so a
     * customer id must never be written there (it would fail the FK or, worse,
     * be misattributed to the staff row with the same id). Consumer syncs skip
     * the operation log and are recorded in the application log with
     * actorType/customerId instead, matching the SINGLE consumer refresh path.
     */
    public WaybillView syncTrack(long merchantId,long actor,long fulfillmentId,long packageId,long waybillId,
            String actorType) {
        boolean consumer="CONSUMER".equals(actorType);
        if(!consumer&&!"STAFF".equals(actorType))
            throw BusinessException.badRequest("PACKAGE_TRACK_ACTOR_INVALID","轨迹查询操作者类型无效");
        if(logisticsGateway==null||!logisticsGateway.enabled())
            bad("KUAIDI100_TRACK_QUERY_DISABLED","快递100物流轨迹查询未启用");
        String syncKey=java.util.UUID.randomUUID().toString();
        TrackSyncInput input=tx.execute(status->{
            PackageLocator locator=locate(merchantId,fulfillmentId,packageId);
            SalesOrderLock.byNumber(jdbc,merchantId,locator.orderNo(),"id",r->r.next()?r.getLong(1):null);
            Fulfillment task=lockFulfillment(merchantId,fulfillmentId,locator.orderId());
            PackageRow parcel=lockPackage(merchantId,fulfillmentId,packageId);
            if(!Set.of("SHIPPED","SIGNED").contains(parcel.status())
                    ||!Set.of("SHIPPED","PARTIALLY_SHIPPED","SIGNED","PARTIALLY_SIGNED").contains(task.status()))
                bad("PACKAGE_TRACK_QUERY_SCOPE","仅已发货或已签收的包裹允许查询物流轨迹");
            TrackSyncInput row=jdbc.query("""
                    SELECT carrier_code,tracking_no
                    FROM logistics_package_waybill
                    WHERE merchant_id=? AND fulfillment_id=? AND package_id=? AND id=? AND status='ACTIVE'
                    FOR UPDATE
                    """,r->r.next()?new TrackSyncInput(r.getString(1),r.getString(2),null):null,
                    merchantId,fulfillmentId,packageId,waybillId);
            if(row==null)throw BusinessException.notFound("PACKAGE_WAYBILL_NOT_FOUND","有效包裹运单不存在");
            String recipientPhone=jdbc.query("""
                    SELECT recipient_phone_snapshot FROM sales_order WHERE merchant_id=? AND id=?
                    """,r->r.next()?r.getString(1):null,merchantId,locator.orderId());
            int changed=jdbc.update("""
                    UPDATE logistics_package_waybill SET sync_at=NOW(3),sync_key=?,sync_status='PENDING',
                    provider_error_code=NULL,provider_error_message=NULL
                    WHERE merchant_id=? AND id=? AND status='ACTIVE'
                      AND (sync_at IS NULL OR sync_at<DATE_SUB(NOW(3),INTERVAL 60 SECOND))
                    """,syncKey,merchantId,waybillId);
            if(changed!=1)bad("PACKAGE_TRACK_QUERY_LIMIT","物流轨迹查询间隔至少为60秒，请稍后重试");
            if(!consumer)logs.record(merchantId,actor,"LOGISTICS","PACKAGE_TRACK_QUERY_START",
                    "LOGISTICS_PACKAGE_WAYBILL",waybillId,
                    "["+locator.orderNo()+"/"+locator.packageNo()+"] 开始手动查询包裹物流轨迹",null,null);
            log.info("[{}/{}] package track sync started waybillId={} carrier={} trackingNo={} actorType={} actorId={}",
                    locator.orderNo(),locator.packageNo(),waybillId,row.carrierCode(),row.trackingNo(),actorType,actor);
            return new TrackSyncInput(row.carrierCode(),row.trackingNo(),recipientPhone);
        });
        String trackJson=null;
        String failure=null;
        java.util.List<com.jiejie.fahuo.app.wechat.WechatLogisticsGateway.Track> queried=null;
        try {
            queried=logisticsGateway.query(input.carrierCode(),input.trackingNo(),input.recipientPhone());
            if(queried==null)failure="快递100未返回物流轨迹";
            else trackJson=writeJson(queried);
        } catch(Exception ex) {
            failure=sanitize(ex.getMessage()==null?"快递100轨迹查询失败":ex.getMessage());
        }
        String result=trackJson;
        String error=failure;
        boolean signedObserved=queried!=null&&queried.stream().anyMatch(t->t.type()==300003);
        return tx.execute(status->{
            PackageLocator locator=locate(merchantId,fulfillmentId,packageId);
            SalesOrderLock.byNumber(jdbc,merchantId,locator.orderNo(),"id",r->r.next()?r.getLong(1):null);
            lockFulfillment(merchantId,fulfillmentId,locator.orderId());
            lockPackage(merchantId,fulfillmentId,packageId);
            int changed;
            if(result==null) {
                changed=jdbc.update("""
                        UPDATE logistics_package_waybill SET sync_status='FAILED',
                        provider_error_code='TRACK_QUERY_FAILED',provider_error_message=?
                        WHERE merchant_id=? AND fulfillment_id=? AND package_id=? AND id=?
                          AND status='ACTIVE' AND sync_key=?
                        """,error,merchantId,fulfillmentId,packageId,waybillId,syncKey);
            } else {
                changed=jdbc.update("""
                        UPDATE logistics_package_waybill SET sync_status='SUCCESS',track_json=CAST(? AS JSON),
                        track_at=NOW(3),provider_error_code=NULL,provider_error_message=NULL
                        WHERE merchant_id=? AND fulfillment_id=? AND package_id=? AND id=?
                          AND status='ACTIVE' AND sync_key=?
                        """,result,merchantId,fulfillmentId,packageId,waybillId,syncKey);
            }
            if(changed==1) {
                if(!consumer)logs.record(merchantId,actor,"LOGISTICS",
                        result==null?"PACKAGE_TRACK_QUERY_FAILED":"PACKAGE_TRACK_QUERY_SUCCESS",
                        "LOGISTICS_PACKAGE_WAYBILL",waybillId,
                        "["+locator.orderNo()+"/"+locator.packageNo()+"] "
                                +(result==null?"包裹物流轨迹查询失败："+error:"包裹物流轨迹查询成功"),null,null);
                if(result==null)log.warn("[{}/{}] package track sync failed waybillId={} actorType={} actorId={}: {}",
                        locator.orderNo(),locator.packageNo(),waybillId,actorType,actor,error);
                else log.info("[{}/{}] package track sync success waybillId={} signedObserved={} actorType={} actorId={}",
                        locator.orderNo(),locator.packageNo(),waybillId,signedObserved,actorType,actor);
                // Manual sync shares the callback's signed aggregation so a lost
                // callback can be repaired here. User-action path: an inconsistent
                // state throws and rolls back instead of silently half-advancing.
                if(result!=null&&signedObserved)
                    signedAggregator.aggregateSigned(merchantId,fulfillmentId,locator.orderId(),
                            locator.orderNo(),packageId,locator.packageNo(),
                            consumer?"CONSUMER_SYNC":"MANUAL_SYNC");
            } else {
                log.info("[{}/{}] package track sync result discarded (newer callback won) waybillId={}",
                        locator.orderNo(),locator.packageNo(),waybillId);
            }
            // A callback may replace sync_key while the HTTP query is in flight.
            // In that case its newer result wins and this stale response is discarded.
            return get(merchantId,fulfillmentId,packageId,waybillId);
        });
    }

    public WaybillView confirmShipped(long merchantId,long actor,long fulfillmentId,long packageId) {
        return tx.execute(status->{
            PackageLocator locator=locate(merchantId,fulfillmentId,packageId);
            SalesOrderLock.byNumber(jdbc,merchantId,locator.orderNo(),"id",r->r.next()?r.getLong(1):null);
            Fulfillment task=lockFulfillment(merchantId,fulfillmentId,locator.orderId());
            PackageRow parcel=lockPackage(merchantId,fulfillmentId,packageId);
            // FOR UPDATE OF w: never lock the shared carrier dictionary row.
            Shipment shipment=jdbc.query("""
                    SELECT w.id,w.carrier_code,w.tracking_no,w.status,w.label_order_status,w.print_status,
                           JSON_UNQUOTE(JSON_EXTRACT(l.request_snapshot,'$.printType')),c.supports_label_template,
                           w.cancel_status,l.status
                    FROM logistics_package_waybill w
                    JOIN logistics_package_label_order l ON l.merchant_id=w.merchant_id AND l.id=w.label_order_id
                    JOIN logistics_carrier c ON c.carrier_code=w.carrier_code
                    WHERE w.merchant_id=? AND w.fulfillment_id=? AND w.package_id=? AND w.status='ACTIVE'
                    FOR UPDATE OF w
                    """,r->r.next()?new Shipment(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),
                    r.getString(5),r.getString(6),r.getString(7),r.getBoolean(8),r.getString(9),r.getString(10)):null,
                    merchantId,fulfillmentId,packageId);
            // Idempotent repeat: an already shipped/signed package returns its
            // ACTIVE waybill without re-running guards or side effects. The
            // order/task/package locks above serialize concurrent callers, so
            // exactly one caller performs the transition and outbox insert.
            if(Set.of("SHIPPED","SIGNED").contains(parcel.status())) {
                if(shipment==null) {
                    log.error("[{}/{}] confirmShipped idempotent return impossible: package {} without ACTIVE waybill",
                            locator.orderNo(),parcel.packageNo(),parcel.status());
                    bad("PACKAGE_SHIP_WAYBILL_NOT_READY","已发货包裹缺少有效运单，请人工核实");
                }
                log.info("[{}/{}] confirmShipped idempotent return waybillId={} packageStatus={}",
                        locator.orderNo(),parcel.packageNo(),shipment.id(),parcel.status());
                return get(merchantId,fulfillmentId,packageId,shipment.id());
            }
            orders.requireMultiWarehouseFulfillable(merchantId,locator.orderNo());
            if(!"PACKED".equals(parcel.status())
                    ||!Set.of("PACKED","PARTIALLY_SHIPPED","PARTIALLY_SIGNED").contains(task.status()))
                bad("PACKAGE_SHIP_STATE","只有尚未发货的已打包包裹可以确认发货");
            if(shipment==null||!"ACTIVE".equals(shipment.status())||!"SUCCESS".equals(shipment.labelStatus())
                    ||!"SUCCESS".equals(shipment.labelOrderStatus())||"SUCCESS".equals(shipment.cancelStatus())
                    ||"PENDING".equals(shipment.cancelStatus())||"UNKNOWN".equals(shipment.cancelStatus())) {
                log.warn("[{}/{}] confirmShipped rejected: waybill not ready shipment={}",
                        locator.orderNo(),parcel.packageNo(),shipment==null?"none":shipment.id());
                bad("PACKAGE_SHIP_WAYBILL_NOT_READY","包裹没有可用的有效面单，或面单取消结果未知");
            }
            if(!"SUCCESS".equals(shipment.printStatus())) {
                log.warn("[{}/{}] confirmShipped rejected: print not confirmed waybillId={} printStatus={}",
                        locator.orderNo(),parcel.packageNo(),shipment.id(),shipment.printStatus());
                bad("PACKAGE_SHIP_PRINT_NOT_READY","面单尚未确认打印成功，禁止确认发货");
            }
            int changed=jdbc.update("""
                    UPDATE logistics_package SET status='SHIPPED'
                    WHERE merchant_id=? AND fulfillment_id=? AND id=? AND status='PACKED'
                    """,merchantId,fulfillmentId,packageId);
            if(changed!=1)bad("PACKAGE_SHIP_STATE_CHANGED","包裹状态已变化，发货未生效");
            // Always persist the subscription intent. If the provider is temporarily disabled,
            // the outbox remains PENDING and can be processed when the integration is enabled.
            int waybillChanged=jdbc.update("""
                    UPDATE logistics_package_waybill SET shipped_by=?,shipped_at=NOW(3),sync_status='PENDING'
                    WHERE merchant_id=? AND id=? AND status='ACTIVE'
                    """,actor,merchantId,shipment.id());
            if(waybillChanged!=1) {
                log.error("[{}/{}] confirmShipped waybill update matched 0 rows waybillId={}",
                        locator.orderNo(),parcel.packageNo(),shipment.id());
                throw new IllegalStateException("包裹运单状态已变化，发货未生效");
            }
            // Derive the task state from its packages (same rule as signed aggregation).
            List<String> packageStates=jdbc.query("""
                    SELECT status FROM logistics_package
                    WHERE merchant_id=? AND fulfillment_id=? AND status<>'CANCELLED'
                    ORDER BY id FOR UPDATE
                    """,(r,n)->r.getString(1),merchantId,fulfillmentId);
            boolean allShippedOrSigned=!packageStates.isEmpty()
                    &&packageStates.stream().allMatch(st->Set.of("SHIPPED","SIGNED").contains(st));
            boolean anySigned=packageStates.stream().anyMatch("SIGNED"::equals);
            String taskStatus=allShippedOrSigned?(anySigned?"PARTIALLY_SIGNED":"SHIPPED"):"PARTIALLY_SHIPPED";
            int taskChanged=jdbc.update("""
                    UPDATE order_fulfillment SET status=?
                    WHERE merchant_id=? AND id=? AND status IN ('PACKED','PARTIALLY_SHIPPED','PARTIALLY_SIGNED')
                    """,taskStatus,merchantId,fulfillmentId);
            if(taskChanged!=1) {
                log.error("[{}/{}] confirmShipped task transition to {} matched 0 rows from {}",
                        locator.orderNo(),parcel.packageNo(),taskStatus,task.status());
                throw new IllegalStateException("履约任务状态已变化，发货未生效");
            }
            jdbc.update("""
                    INSERT IGNORE INTO logistics_package_provider_job
                    (merchant_id,package_waybill_id,job_type,status,next_attempt_at)
                    VALUES(?,?,'TRACK_SUBSCRIBE','PENDING',NOW(3))
                    """,merchantId,shipment.id());
            // Aggregate at the warehouse-task level, not only over packages that already exist.
            // Another warehouse may still be WAITING/PICKING and have no package yet.
            List<String> taskStates=jdbc.query("""
                    SELECT status FROM order_fulfillment
                    WHERE merchant_id=? AND order_id=? AND status<>'CANCELLED'
                    ORDER BY id FOR UPDATE
                    """,(r,n)->r.getString(1),merchantId,locator.orderId());
            boolean allTasksShipped=!taskStates.isEmpty()&&taskStates.stream()
                    .allMatch(st->Set.of("SHIPPED","PARTIALLY_SIGNED","SIGNED").contains(st));
            boolean anyTaskShipped=taskStates.stream()
                    .anyMatch(st->Set.of("PARTIALLY_SHIPPED","SHIPPED","PARTIALLY_SIGNED","SIGNED").contains(st));
            String orderFulfillment=allTasksShipped?"SHIPPED":anyTaskShipped?"PARTIALLY_SHIPPED":null;
            if(orderFulfillment!=null) {
                // Read current state under the order lock to distinguish an
                // idempotent no-op (already at target) from a lost transition.
                String[] orderState=jdbc.query("""
                        SELECT order_status,fulfillment_status FROM sales_order
                        WHERE merchant_id=? AND id=? FOR UPDATE
                        """,r->r.next()?new String[]{r.getString(1),r.getString(2)}:null,
                        merchantId,locator.orderId());
                boolean alreadyAtTarget=orderState!=null&&orderFulfillment.equals(orderState[1])
                        &&(!"SHIPPED".equals(orderFulfillment)||"SHIPPED".equals(orderState[0]));
                if(!alreadyAtTarget) {
                    int orderChanged="SHIPPED".equals(orderFulfillment)
                        ?jdbc.update("""
                            UPDATE sales_order SET order_status='SHIPPED',fulfillment_status='SHIPPED'
                            WHERE merchant_id=? AND id=? AND order_status='PAID'
                              AND payment_status='PAID'
                              AND fulfillment_status IN ('UNFULFILLED','PACKED','PARTIALLY_SHIPPED')
                            """,merchantId,locator.orderId())
                        :jdbc.update("""
                            UPDATE sales_order SET fulfillment_status='PARTIALLY_SHIPPED'
                            WHERE merchant_id=? AND id=? AND order_status='PAID'
                              AND payment_status='PAID'
                              AND fulfillment_status IN ('UNFULFILLED','PACKED')
                            """,merchantId,locator.orderId());
                    if(orderChanged!=1) {
                        log.error("[{}/{}] confirmShipped order transition to {} matched 0 rows "
                                        + "(order_status={}, fulfillment_status={})",
                                locator.orderNo(),parcel.packageNo(),orderFulfillment,
                                orderState==null?null:orderState[0],orderState==null?null:orderState[1]);
                        throw new IllegalStateException("订单状态已变化，发货聚合未生效");
                    }
                }
            }
            logs.record(merchantId,actor,"SHIPPING","MULTI_PACKAGE_SHIPPED","LOGISTICS_PACKAGE",packageId,
                    "["+locator.orderNo()+"/"+parcel.packageNo()+"] 确认包裹发货 运单号 "+shipment.trackingNo(),null,null);
            log.info("[{}/{}] package shipped waybillId={} trackingNo={} taskStatus={} orderFulfillment={}",
                    locator.orderNo(),parcel.packageNo(),shipment.id(),shipment.trackingNo(),
                    taskStatus,orderFulfillment);
            return get(merchantId,fulfillmentId,packageId,shipment.id());
        });
    }

    public boolean applyLabelCallback(String taskId,String rawParam,String pushType,String type) {
        if(!StringUtils.hasText(taskId)||taskId.length()>64||!StringUtils.hasText(rawParam)||rawParam.length()>65536)return false;
        String kind=StringUtils.hasText(pushType)?pushType.trim():trim(type);
        String eventType="exception".equalsIgnoreCase(kind)?"LABEL_EXCEPTION":"LABEL_PRINT";
        String hash=sha256(eventType+"|"+taskId+"|"+rawParam);
        Long merchantId=jdbc.query("SELECT id FROM sys_merchant WHERE merchant_code=? AND status=1",
                r->r.next()?r.getLong(1):null,merchantCode);
        if(merchantId==null)return false;
        return Boolean.TRUE.equals(tx.execute(status->{
            PackageCallbackLocator locator=jdbc.query("""
                    SELECT f.id,f.order_id,o.order_no,p.id,p.package_no
                    FROM logistics_package_waybill w
                    JOIN logistics_package p ON p.merchant_id=w.merchant_id
                      AND p.fulfillment_id=w.fulfillment_id AND p.id=w.package_id
                    JOIN order_fulfillment f ON f.merchant_id=p.merchant_id AND f.id=p.fulfillment_id
                    JOIN sales_order o ON o.merchant_id=f.merchant_id AND o.id=f.order_id
                    WHERE w.merchant_id=? AND w.kuaidi100_task_id=? AND w.provider='KUAIDI100'
                      AND w.status='ACTIVE'
                    ORDER BY w.id DESC LIMIT 1
                    """,r->r.next()?new PackageCallbackLocator(r.getLong(1),r.getLong(2),r.getString(3),r.getLong(4),r.getString(5)):null,
                    merchantId,taskId);
            Long waybillId=null;
            if(locator!=null) {
                SalesOrderLock.byNumber(jdbc,merchantId,locator.orderNo(),"id",
                        r->r.next()?r.getLong(1):null);
                lockFulfillment(merchantId,locator.fulfillmentId(),locator.orderId());
                lockPackage(merchantId,locator.fulfillmentId(),locator.packageId());
                waybillId=jdbc.query("""
                        SELECT id FROM logistics_package_waybill
                        WHERE merchant_id=? AND fulfillment_id=? AND package_id=?
                          AND kuaidi100_task_id=? AND status='ACTIVE'
                        FOR UPDATE
                        """,r->r.next()?r.getLong(1):null,merchantId,locator.fulfillmentId(),
                        locator.packageId(),taskId);
            }
            int inserted=jdbc.update("""
                    INSERT IGNORE INTO logistics_callback_event
                    (merchant_id,event_type,event_hash,provider_task_id,event_status)
                    VALUES(?,?,?,?,?)
                    """,merchantId,eventType,hash,taskId,kind);
            if(inserted!=1) {
                String old=jdbc.query("SELECT event_status FROM logistics_callback_event WHERE merchant_id=? AND event_hash=?",
                        r->r.next()?r.getString(1):null,merchantId,hash);
                if("MATCHED".equals(old))return true;
                if(old==null||(!"UNMATCHED".equals(old)&&!"RECEIVED".equals(old)))return false;
            }
            if(waybillId==null) {
                jdbc.update("UPDATE logistics_callback_event SET event_status='UNMATCHED',processed_at=NULL WHERE merchant_id=? AND event_hash=?",
                        merchantId,hash);
                log.warn("package print callback unmatched taskId={} kind={}",taskId,kind);
                return false;
            }
            // Print callback guard: a late exception/unknown callback must never
            // downgrade a confirmed SUCCESS, and print state is frozen once the
            // package has shipped. Only PENDING/UNKNOWN/FAILED may transition,
            // and FAILED may only move to SUCCESS.
            String parcelStatus=jdbc.query("""
                    SELECT status FROM logistics_package
                    WHERE merchant_id=? AND fulfillment_id=? AND id=?
                    """,r->r.next()?r.getString(1):null,merchantId,locator.fulfillmentId(),locator.packageId());
            String currentPrint=jdbc.query("""
                    SELECT print_status FROM logistics_package_waybill WHERE merchant_id=? AND id=?
                    """,r->r.next()?r.getString(1):null,merchantId,waybillId);
            boolean printFrozen=Set.of("SHIPPED","SIGNED").contains(parcelStatus)
                    ||"SUCCESS".equals(currentPrint);
            if(printFrozen) {
                log.info("[{}/{}] print callback ignored (frozen) waybillId={} parcelStatus={} printStatus={} kind={}",
                        locator.orderNo(),locator.packageNo(),waybillId,parcelStatus,currentPrint,kind);
            } else if("exception".equalsIgnoreCase(kind)||"LABEL_EXCEPTION".equals(eventType)) {
                int changed=jdbc.update("""
                        UPDATE logistics_package_waybill SET print_status='FAILED',
                        provider_error_code='KUAIDI100_CALLBACK',
                        provider_error_message='快递100推送打印异常，请核对账号余额及订阅状态'
                        WHERE merchant_id=? AND id=? AND status='ACTIVE'
                          AND (print_status IS NULL OR print_status IN ('PENDING','UNKNOWN'))
                        """,merchantId,waybillId);
                log.warn("[{}/{}] print exception callback waybillId={} applied={}",
                        locator.orderNo(),locator.packageNo(),waybillId,changed==1);
            } else {
                try {
                    Map<String,Object> payload=json.readValue(rawParam,new TypeReference<Map<String,Object>>(){});
                    String remote=String.valueOf(payload.getOrDefault("status",""));
                    String state="200".equals(remote)?"SUCCESS":"201".equals(remote)?"FAILED":"UNKNOWN";
                    int changed=jdbc.update("""
                            UPDATE logistics_package_waybill SET print_status=?,provider_error_message=?
                            WHERE merchant_id=? AND id=? AND status='ACTIVE'
                              AND (print_status IS NULL OR print_status IN ('PENDING','UNKNOWN')
                                   OR (print_status='FAILED' AND ?='SUCCESS'))
                            """,state,trimToNull(String.valueOf(payload.getOrDefault("message",""))),
                            merchantId,waybillId,state);
                    log.info("[{}/{}] print callback waybillId={} remoteStatus={} printStatus={} applied={}",
                            locator.orderNo(),locator.packageNo(),waybillId,remote,state,changed==1);
                } catch(Exception ex) {
                    int changed=jdbc.update("""
                            UPDATE logistics_package_waybill SET print_status='UNKNOWN',
                            provider_error_message='快递100打印回调格式无法识别'
                            WHERE merchant_id=? AND id=? AND status='ACTIVE'
                              AND (print_status IS NULL OR print_status IN ('PENDING','UNKNOWN'))
                            """,merchantId,waybillId);
                    log.warn("[{}/{}] print callback unparsable waybillId={} applied={}",
                            locator.orderNo(),locator.packageNo(),waybillId,changed==1,ex);
                }
            }
            jdbc.update("UPDATE logistics_callback_event SET event_status='MATCHED',processed_at=NOW(3) WHERE merchant_id=? AND event_hash=?",
                    merchantId,hash);
            return true;
        }));
    }

    public WaybillView get(long merchantId,long fulfillmentId,long packageId,long waybillId) {
        WaybillView view=jdbc.query("""
                SELECT w.id,w.fulfillment_id,w.package_id,p.package_no,o.order_no,w.carrier_code,w.tracking_no,
                       w.status,w.label_url,w.label_order_status,w.print_status,w.cancel_status,w.kuaidi100_task_id,
                       w.provider_error_code,w.provider_error_message,w.label_created_at,w.shipped_at,w.cancelled_at,
                       l.id AS label_order_id,l.status AS request_status,w.sync_status,CAST(w.track_json AS CHAR),w.track_at,j.status
                FROM logistics_package_waybill w
                JOIN logistics_package p ON p.merchant_id=w.merchant_id AND p.fulfillment_id=w.fulfillment_id AND p.id=w.package_id
                JOIN order_fulfillment f ON f.merchant_id=p.merchant_id AND f.id=p.fulfillment_id
                JOIN sales_order o ON o.merchant_id=f.merchant_id AND o.id=f.order_id
                JOIN logistics_package_label_order l ON l.merchant_id=w.merchant_id AND l.id=w.label_order_id
                LEFT JOIN logistics_package_provider_job j ON j.merchant_id=w.merchant_id
                  AND j.package_waybill_id=w.id AND j.job_type='TRACK_SUBSCRIBE'
                WHERE w.merchant_id=? AND w.fulfillment_id=? AND w.package_id=? AND w.id=?
                """,r->r.next()?new WaybillView(r.getLong(1),r.getLong(2),r.getLong(3),r.getString(4),r.getString(5),
                r.getString(6),r.getString(7),r.getString(8),r.getString(9),r.getString(10),r.getString(11),
                r.getString(12),r.getString(13),r.getString(14),r.getString(15),r.getObject(16,LocalDateTime.class),
                r.getObject(17,LocalDateTime.class),r.getObject(18,LocalDateTime.class),r.getLong(19),r.getString(20),
                r.getString(21),r.getString(22),r.getObject(23,LocalDateTime.class),r.getString(24)):null,
                merchantId,fulfillmentId,packageId,waybillId);
        if(view==null)throw BusinessException.notFound("PACKAGE_WAYBILL_NOT_FOUND","包裹运单不存在");
        return view;
    }

    public List<LabelAttemptView> labelOrders(long merchantId,long fulfillmentId,long packageId) {
        return jdbc.query("""
                SELECT l.id,l.carrier_code,l.status,l.tracking_no,l.label_url,l.provider_code,l.provider_message,
                       JSON_UNQUOTE(JSON_EXTRACT(l.request_snapshot,'$.printType')),l.created_at,w.id
                FROM logistics_package_label_order l
                LEFT JOIN logistics_package_waybill w
                  ON w.merchant_id=l.merchant_id AND w.label_order_id=l.id
                WHERE l.merchant_id=? AND l.fulfillment_id=? AND l.package_id=?
                ORDER BY l.id DESC LIMIT 20
                """,(r,n)->new LabelAttemptView(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),
                r.getString(5),r.getString(6),r.getString(7),r.getString(8),
                r.getObject(9,LocalDateTime.class),r.getObject(10,Long.class)),
                merchantId,fulfillmentId,packageId);
    }

    public List<WaybillView> list(long merchantId,long fulfillmentId,long packageId) {
        return jdbc.query("""
                SELECT w.id,w.fulfillment_id,w.package_id,p.package_no,o.order_no,w.carrier_code,w.tracking_no,
                       w.status,w.label_url,w.label_order_status,w.print_status,w.cancel_status,w.kuaidi100_task_id,
                       w.provider_error_code,w.provider_error_message,w.label_created_at,w.shipped_at,w.cancelled_at,
                       l.id AS label_order_id,l.status AS request_status,w.sync_status,CAST(w.track_json AS CHAR),w.track_at,j.status
                FROM logistics_package_waybill w
                JOIN logistics_package p ON p.merchant_id=w.merchant_id AND p.fulfillment_id=w.fulfillment_id AND p.id=w.package_id
                JOIN order_fulfillment f ON f.merchant_id=p.merchant_id AND f.id=p.fulfillment_id
                JOIN sales_order o ON o.merchant_id=f.merchant_id AND o.id=f.order_id
                JOIN logistics_package_label_order l ON l.merchant_id=w.merchant_id AND l.id=w.label_order_id
                LEFT JOIN logistics_package_provider_job j ON j.merchant_id=w.merchant_id
                  AND j.package_waybill_id=w.id AND j.job_type='TRACK_SUBSCRIBE'
                WHERE w.merchant_id=? AND w.fulfillment_id=? AND w.package_id=? ORDER BY w.id DESC
                """,(r,n)->new WaybillView(r.getLong(1),r.getLong(2),r.getLong(3),r.getString(4),r.getString(5),
                r.getString(6),r.getString(7),r.getString(8),r.getString(9),r.getString(10),r.getString(11),
                r.getString(12),r.getString(13),r.getString(14),r.getString(15),r.getObject(16,LocalDateTime.class),
                r.getObject(17,LocalDateTime.class),r.getObject(18,LocalDateTime.class),r.getLong(19),r.getString(20),
                r.getString(21),r.getString(22),r.getObject(23,LocalDateTime.class),r.getString(24)),
                merchantId,fulfillmentId,packageId);
    }

    private Kuaidi100AccountService.SenderProfile senderForExisting() {
        return new Kuaidi100AccountService.SenderProfile(0,"","","","","","","",null);
    }

    private PackageLocator locate(long merchantId,long fulfillmentId,long packageId) {
        PackageLocator locator=jdbc.query("""
                SELECT f.order_id,o.order_no,f.warehouse_id,p.package_no
                FROM order_fulfillment f JOIN sales_order o ON o.merchant_id=f.merchant_id AND o.id=f.order_id
                JOIN logistics_package p ON p.merchant_id=f.merchant_id AND p.fulfillment_id=f.id
                WHERE f.merchant_id=? AND f.id=? AND p.id=?
                """,r->r.next()?new PackageLocator(r.getLong(1),r.getString(2),r.getLong(3),r.getString(4)):null,
                merchantId,fulfillmentId,packageId);
        if(locator==null)throw BusinessException.notFound("FULFILLMENT_PACKAGE_NOT_FOUND","多仓履约包裹不存在");
        return locator;
    }

    private Fulfillment lockFulfillment(long merchantId,long fulfillmentId,long orderId) {
        Fulfillment f=jdbc.query("""
                SELECT id,order_id,warehouse_id,status FROM order_fulfillment
                WHERE merchant_id=? AND id=? AND order_id=? FOR UPDATE
                """,r->r.next()?new Fulfillment(r.getLong(1),r.getLong(2),r.getLong(3),r.getString(4)):null,
                merchantId,fulfillmentId,orderId);
        if(f==null)throw BusinessException.notFound("FULFILLMENT_NOT_FOUND","仓库履约任务不存在");
        return f;
    }

    private PackageRow lockPackage(long merchantId,long fulfillmentId,long packageId) {
        PackageRow p=jdbc.query("""
                SELECT id,order_id,warehouse_id,package_no,status FROM logistics_package
                WHERE merchant_id=? AND fulfillment_id=? AND id=? FOR UPDATE
                """,r->r.next()?new PackageRow(r.getLong(1),r.getLong(2),r.getLong(3),r.getString(4),r.getString(5)):null,
                merchantId,fulfillmentId,packageId);
        if(p==null)throw BusinessException.notFound("FULFILLMENT_PACKAGE_NOT_FOUND","包裹不存在");
        return p;
    }

    private String providerOrderNo(long merchantId,long packageId,String carrier,String requestKey) {
        return "FHP"+Long.toString(merchantId,36)+"-"+Long.toString(packageId,36)+"-"+carrier+"-"+sha256(requestKey).substring(0,8);
    }

    private String recipientAddress(String snapshot) {
        try {
            Map<String,Object> address=json.readValue(snapshot,new TypeReference<Map<String,Object>>(){});
            return text(address,"province")+text(address,"city")+text(address,"district")+text(address,"detailAddress");
        } catch(Exception ex) { throw BusinessException.conflict("KUAIDI100_ADDRESS_INVALID","订单收货地址快照无法读取"); }
    }

    private void markAttempt(long merchantId,long id,String state,String code,String message,String response) {
        // Never overwrite a terminal SUCCESS/CANCELLED, and never erase a stored
        // response snapshot with a null from a later failure path.
        Integer changed=tx.execute(s->jdbc.update("""
                UPDATE logistics_package_label_order SET status=?,provider_code=?,provider_message=?,
                response_snapshot=COALESCE(?,response_snapshot)
                WHERE merchant_id=? AND id=? AND status IN ('PENDING','UNKNOWN')
                """,state,trimToNull(code),sanitize(message),response,merchantId,id));
        if(changed==null||changed!=1)
            log.warn("markAttempt skipped (terminal or missing) labelOrderId={} targetState={}",id,state);
    }

    private void markCancel(long merchantId,long id,String state,String code,String message) {
        // Only an in-flight PENDING cancel may resolve; a late failure must not
        // overwrite a confirmed SUCCESS/VOID.
        Integer changed=tx.execute(s->jdbc.update("""
                UPDATE logistics_package_waybill SET cancel_status=?,provider_error_code=?,provider_error_message=?
                WHERE merchant_id=? AND id=? AND status='ACTIVE' AND cancel_status='PENDING'
                """,state,trimToNull(code),sanitize(message),merchantId,id));
        if(changed==null||changed!=1)
            log.warn("markCancel skipped (not pending) waybillId={} targetState={}",id,state);
    }

    private void markPrint(long merchantId,long id,String state,String code,String message) {
        // Only an in-flight PENDING print may resolve; never downgrade SUCCESS.
        Integer changed=tx.execute(s->jdbc.update("""
                UPDATE logistics_package_waybill SET print_status=?,provider_error_code=?,provider_error_message=?
                WHERE merchant_id=? AND id=? AND status='ACTIVE' AND print_status='PENDING'
                """,state,trimToNull(code),sanitize(message),merchantId,id));
        if(changed==null||changed!=1)
            log.warn("markPrint skipped (not pending) waybillId={} targetState={}",id,state);
    }

    private String writeJson(Object value) {
        try{return json.writeValueAsString(value);}catch(Exception ex){throw new IllegalStateException("快递请求序列化失败",ex);}
    }
    private static void validate(CreateCommand c) {
        if(c==null||c.requestKey()==null||!c.requestKey().matches("[A-Za-z0-9_-]{16,36}")
                ||(c.carrierCode()!=null&&!c.carrierCode().isBlank()&&!c.carrierCode().matches("[A-Za-z0-9]{2,24}"))
                ||(c.weight()!=null&&(c.weight().signum()<=0||c.weight().compareTo(new BigDecimal("1000"))>0||c.weight().scale()>3))
                ||(c.cargo()!=null&&c.cargo().length()>96)||(c.remark()!=null&&c.remark().length()>255))
            throw BusinessException.badRequest("PACKAGE_LABEL_COMMAND_INVALID","包裹电子面单申请参数无效");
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
    private static void validateResolutionEvidence(String decision,String evidenceReference,String note,Set<String> allowed) {
        if(decision==null||!allowed.contains(decision.trim())
                ||evidenceReference==null||evidenceReference.trim().length()<6||evidenceReference.trim().length()>128
                ||note==null||note.trim().length()<8||note.trim().length()>255)
            throw BusinessException.badRequest("PACKAGE_RECONCILE_EVIDENCE_INVALID",
                    "核对结论无效；必须填写至少6位外部凭证编号和8至255字核实说明");
    }
    private static String resolutionDescription(String subject,String decision,String evidenceReference,String note) {
        String value="人工核实"+subject+"："+decision+"；外部凭证："+sanitize(evidenceReference)+"；说明："+sanitize(note);
        return value.length()>255?value.substring(0,255):value;
    }
    static boolean printStateBlocksCancellation(String printType,String printStatus) {
        // IMAGE/HTML and NON are manually printed. Their initial PENDING state means
        // "not yet confirmed", not an in-flight provider operation, so an unprinted
        // label may still be cancelled. CLOUD/ORDERFIRST must await provider callback.
        return "UNKNOWN".equals(printStatus)
                ||("PENDING".equals(printStatus)&&printType!=null
                   &&Set.of("CLOUD","ORDERFIRST").contains(printType));
    }
    private static void bad(String code,String message){throw BusinessException.conflict(code,message);}

    public record CreateCommand(String carrierCode,String requestKey,BigDecimal weight,String cargo,String remark) {}
    public record LabelAttemptView(long labelOrderId,String carrierCode,String status,String trackingNo,String labelUrl,
            String providerCode,String providerMessage,String printType,LocalDateTime createdAt,Long waybillId) {}
    public record WaybillView(long waybillId,long fulfillmentId,long packageId,String packageNo,String orderNo,
            String carrierCode,String trackingNo,String status,String labelUrl,String labelOrderStatus,String printStatus,
            String cancelStatus,String providerTaskId,String providerErrorCode,String providerErrorMessage,
            LocalDateTime labelCreatedAt,LocalDateTime shippedAt,LocalDateTime cancelledAt,long labelOrderId,String requestStatus,
            String syncStatus,String trackJson,LocalDateTime trackAt,String subscriptionStatus) {}
    private record PackageLocator(long orderId,String orderNo,long warehouseId,String packageNo) {}
    private record PackageCallbackLocator(long fulfillmentId,long orderId,String orderNo,long packageId,String packageNo) {}
    private record Fulfillment(long id,long orderId,long warehouseId,String status) {}
    private record PackageRow(long id,long orderId,long warehouseId,String packageNo,String status) {}
    private record OrderContext(long id,String orderNo,String orderStatus,String paymentStatus,String fulfillmentStatus,
            String recipientName,String recipientPhone,String addressSnapshot) {}
    private record Prepared(long labelOrderId,long fulfillmentId,long packageId,long orderId,String orderNo,String packageNo,long warehouseId,
            String recipientName,String recipientPhone,String addressSnapshot,Kuaidi100AccountService.SenderProfile sender,
            Kuaidi100AccountService.ResolvedPolicy policy,Map<String,String> credentials,String providerOrderNo,
            String selectionMode,Long existingWaybillId) {
        static Prepared existing(long id){return new Prepared(0,0,0,0,"","",0,"","",null,null,null,Map.of(),"","AUTO",id);}
    }
    private record TrackSyncInput(String carrierCode,String trackingNo,String recipientPhone) {}
    private record CancelResolutionContext(String status,String cancelStatus,long labelOrderId) {}
    private record PrintResolutionContext(String status,String printStatus,String labelOrderStatus,
            String labelRequestStatus,String printType) {}
    private record CancelContext(long id,String providerOrderNo,long accountId,String taskId,String carrierOrderNo,
            String carrierCode,String trackingNo,String status,String cancelStatus,String printStatus,String labelStatus,
            String expType,String printType) {}
    private record PrintContext(String status,String labelStatus,String labelUrl,String printStatus,String printType,boolean supportsTemplate) {}
    private record ReprintContext(String taskId,long accountId,String carrierCode,String status,String printStatus,String printType,String siid) {}
    private record Reconcile(long id,String providerOrderNo,String status,String payload,String trackingNo,
            LocalDateTime createdAt,String carrierCode,long accountId,Long waybillId) {
        Reconcile withWaybillId(long value){return new Reconcile(id,providerOrderNo,status,payload,trackingNo,createdAt,carrierCode,accountId,value);}
    }
    private record Shipment(long id,String carrierCode,String trackingNo,String status,String labelOrderStatus,
            String printStatus,String printType,boolean supportsTemplate,String cancelStatus,String labelStatus) {}
}
