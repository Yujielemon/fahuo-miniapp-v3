package com.jiejie.fahuo.app.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.logistics.Kuaidi100CredentialCipher;
import com.jiejie.fahuo.app.logistics.Kuaidi100ElectronicWaybillClient;
import com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsGateway;
import com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsHttpClient;
import com.jiejie.fahuo.app.wechat.WechatLogisticsGateway.Track;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.system.service.OperationLogService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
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
import java.util.UUID;

@Service
public class AdminPackageLogisticsService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final AdminOrderService orders;
    private final Kuaidi100AccountService accounts;
    private final Kuaidi100ElectronicWaybillClient client;
    private final Kuaidi100CredentialCipher cipher;
    private final Kuaidi100LogisticsGateway tracking;
    private final OperationLogService logs;
    private final ObjectMapper json;
    private final String labelCallbackUrl;
    private final String callbackSalt;

    public AdminPackageLogisticsService(JdbcTemplate jdbc, PlatformTransactionManager manager,
            AdminOrderService orders, Kuaidi100AccountService accounts,
            Kuaidi100ElectronicWaybillClient client, Kuaidi100CredentialCipher cipher,
            Kuaidi100LogisticsGateway tracking, OperationLogService logs, ObjectMapper json,
            @Value("${fahuo.logistics.kuaidi100.label-callback-url:}") String labelCallbackUrl,
            @Value("${fahuo.logistics.kuaidi100.salt:}") String callbackSalt) {
        this.jdbc=jdbc;
        this.tx=new TransactionTemplate(manager);
        this.orders=orders;
        this.accounts=accounts;
        this.client=client;
        this.cipher=cipher;
        this.tracking=tracking;
        this.logs=logs;
        this.json=json==null?new ObjectMapper():json;
        this.labelCallbackUrl=trim(labelCallbackUrl);
        this.callbackSalt=trim(callbackSalt);
    }

    public PackageView get(long merchantId,long fulfillmentId,long packageId) {
        PackageScope scope=requireScope(merchantId,fulfillmentId,packageId);
        List<CarrierOption> options=accounts.policies(merchantId,scope.warehouseId()).stream()
                .map(p->new CarrierOption(p.carrierCode(),p.carrierName(),p.accountId(),p.accountName(),
                        p.priorityNo(),p.autoSelect(),p.enabled(),p.printType(),p.expType(),p.defaultWeight()))
                .toList();
        WaybillView waybill=waybill(merchantId,fulfillmentId,packageId);
        List<LabelAttempt> attempts=attempts(merchantId,packageId);
        return new PackageView(scope.fulfillmentId(),scope.packageId(),scope.packageNo(),scope.orderNo(),
                scope.warehouseId(),scope.packageStatus(),scope.fulfillmentStatus(),scope.selectionMode(),
                scope.carrierCode(),scope.accountId(),options,waybill,attempts,
                "PACKED".equals(scope.packageStatus())&&printReady(waybill));
    }

    public PackageView selectCarrier(long merchantId,long actor,long fulfillmentId,long packageId,CarrierCommand command) {
        if(command==null||command.selectionMode()==null
                ||!Set.of("AUTO","MANUAL").contains(command.selectionMode()))
            bad("PACKAGE_CARRIER_INVALID","请选择自动选择或手动指定快递");
        tx.executeWithoutResult(status->{
            PackageScope scope=lockScope(merchantId,fulfillmentId,packageId);
            requirePackedPackage(scope);
            ensureNoWaybillOrPendingLabel(merchantId,packageId);
            String carrier=null;
            Long accountId=null;
            if("AUTO".equals(command.selectionMode())) {
                if(accounts.resolvePolicies(merchantId,scope.warehouseId(),null).isEmpty())
                    bad("KUAIDI100_POLICY_NOT_FOUND","该仓库没有启用自动选择的快递策略");
            } else {
                carrier=normalizeCarrier(command.carrierCode());
                if(command.accountId()==null||command.accountId()<1)
                    bad("PACKAGE_CARRIER_ACCOUNT_REQUIRED","手动选择快递时必须指定对应网点账号");
                boolean match=accounts.resolvePolicies(merchantId,scope.warehouseId(),carrier).stream()
                        .anyMatch(p->p.accountId()==command.accountId());
                if(!match)bad("PACKAGE_CARRIER_ACCOUNT_INVALID","所选快递账号未在本仓库启用或与快递公司不匹配");
                accountId=command.accountId();
            }
            jdbc.update("""
                    UPDATE logistics_package
                    SET selection_mode=?,carrier_code=?,account_id=?,carrier_selected_by=?,carrier_selected_at=NOW(3)
                    WHERE merchant_id=? AND fulfillment_id=? AND id=? AND status='PACKED'
                    """,command.selectionMode(),carrier,accountId,actor,merchantId,fulfillmentId,packageId);
            event(merchantId,scope,actor,"PACKAGE_CARRIER",
                    "包裹快递选择："+("AUTO".equals(command.selectionMode())?"自动策略":carrier+" / 账号 "+accountId));
            logs.record(merchantId,actor,"LOGISTICS","PACKAGE_CARRIER_SELECT","LOGISTICS_PACKAGE",packageId,
                    "设置包裹快递选择策略",null,null);
        });
        return get(merchantId,fulfillmentId,packageId);
    }

    public PackageView createLabel(long merchantId,long actor,long fulfillmentId,long packageId,CreateLabelCommand command) {
        validate(command);
        if(!client.enabled())bad("KUAIDI100_LABEL_DISABLED","快递100电子面单 API 未启用或缺少企业版 Key/Secret");
        PackageScope initial=requireScope(merchantId,fulfillmentId,packageId);
        requirePackedPackage(initial);
        List<Kuaidi100AccountService.ResolvedPolicy> candidates;
        if("MANUAL".equals(initial.selectionMode())) {
            if(initial.carrierCode()==null||initial.accountId()==null)
                bad("PACKAGE_CARRIER_REQUIRED","请先指定包裹快递公司和网点账号");
            candidates=accounts.resolvePolicies(merchantId,initial.warehouseId(),initial.carrierCode()).stream()
                    .filter(p->p.accountId()==initial.accountId()).toList();
        } else {
            candidates=accounts.resolvePolicies(merchantId,initial.warehouseId(),null);
        }
        if(candidates.isEmpty())bad("KUAIDI100_POLICY_NOT_FOUND","该包裹没有可用的快递100账号策略，请检查仓库快递配置");

        Kuaidi100ElectronicWaybillClient.ProviderRejectedException lastRejected=null;
        for(Kuaidi100AccountService.ResolvedPolicy candidate:candidates) {
            Prepared prepared=prepareAttempt(merchantId,actor,fulfillmentId,packageId,command,candidate);
            if(prepared.existingWaybillId()!=null)return get(merchantId,fulfillmentId,packageId);
            Map<String,Object> parameters;
            try {
                parameters=orderParameters(prepared,command);
                storeEncryptedRequest(merchantId,prepared.labelOrderId(),parameters);
            } catch(RuntimeException localFailure) {
                markAttempt(merchantId,prepared.labelOrderId(),"FAILED","LOCAL_VALIDATION",localFailure.getMessage());
                throw localFailure;
            }
            try {
                Kuaidi100ElectronicWaybillClient.LabelOrderResponse response=client.order(parameters);
                return persistSuccess(merchantId,actor,prepared,response);
            } catch(Kuaidi100ElectronicWaybillClient.ProviderRejectedException rejected) {
                markAttempt(merchantId,prepared.labelOrderId(),"FAILED",rejected.providerCode(),rejected.getMessage());
                lastRejected=rejected;
                if("MANUAL".equals(initial.selectionMode()))
                    throw BusinessException.conflict("KUAIDI100_LABEL_REJECTED","快递100拒绝下单："+sanitize(rejected.getMessage()));
            } catch(RuntimeException unknown) {
                markAttempt(merchantId,prepared.labelOrderId(),"UNKNOWN","NETWORK_UNKNOWN",
                        "下单结果未知，请先到快递100核对，不得直接重复下单");
                throw BusinessException.conflict("KUAIDI100_LABEL_UNKNOWN",
                        "快递100下单结果未知。系统已暂停自动重试，请先按包裹编号到快递100核对。");
            }
        }
        throw BusinessException.conflict("KUAIDI100_ALL_CARRIERS_REJECTED",
                lastRejected==null?"所有候选快递均未能下单":"所有候选快递均拒绝下单，最后原因："+sanitize(lastRejected.getMessage()));
    }

    private Prepared prepareAttempt(long merchantId,long actor,long fulfillmentId,long packageId,
            CreateLabelCommand command,Kuaidi100AccountService.ResolvedPolicy candidate) {
        String attemptKey=command.requestKey()+"-"+candidate.carrierCode();
        String providerOrderId=providerOrderId(merchantId,packageId,candidate.carrierCode(),command.requestKey());
        return tx.execute(status->{
            PackageScope scope=lockScope(merchantId,fulfillmentId,packageId);
            requirePackedPackage(scope);
            orders.requireMultiWarehousePackageFulfillable(merchantId,scope.orderNo());
            Integer itemCount=jdbc.queryForObject("""
                    SELECT COUNT(*) FROM logistics_package_item
                    WHERE merchant_id=? AND fulfillment_id=? AND package_id=?
                    """,Integer.class,merchantId,fulfillmentId,packageId);
            if(itemCount==null||itemCount<1)bad("PACKAGE_EMPTY","空包裹不能申请电子面单");

            Long active=jdbc.query("""
                    SELECT id FROM logistics_waybill
                    WHERE merchant_id=? AND fulfillment_id=? AND package_id=? AND status='ACTIVE' FOR UPDATE
                    """,r->r.next()?r.getLong(1):null,merchantId,fulfillmentId,packageId);
            if(active!=null) {
                String[] existing=jdbc.query("SELECT provider,carrier_code,account_id FROM logistics_waybill WHERE merchant_id=? AND id=?",
                        r->r.next()?new String[]{r.getString(1),r.getString(2),String.valueOf(r.getLong(3))}:null,
                        merchantId,active);
                if(existing!=null&&"KUAIDI100".equals(existing[0])
                        &&candidate.carrierCode().equals(existing[1])
                        &&String.valueOf(candidate.accountId()).equals(existing[2]))return Prepared.existing(active);
                bad("PACKAGE_ACTIVE_WAYBILL","包裹已有有效运单，请先核实并取消原运单");
            }
            Long pending=jdbc.query("""
                    SELECT id FROM logistics_label_order
                    WHERE merchant_id=? AND package_id=? AND status IN ('PENDING','UNKNOWN')
                    ORDER BY id DESC LIMIT 1 FOR UPDATE
                    """,r->r.next()?r.getLong(1):null,merchantId,packageId);
            if(pending!=null)bad("KUAIDI100_LABEL_IN_PROGRESS","该包裹已有下单中或结果未知的电子面单，请先核对");

            if("MANUAL".equals(scope.selectionMode())
                    &&(!candidate.carrierCode().equals(scope.carrierCode())||candidate.accountId()!=scope.accountId()))
                bad("KUAIDI100_POLICY_CHANGED","包裹人工指定的快递或账号已变化，请刷新后重试");
            Long policy=jdbc.query("""
                    SELECT id FROM warehouse_logistics_policy
                    WHERE merchant_id=? AND id=? AND warehouse_id=? AND carrier_code=? AND account_id=?
                      AND enabled=1 AND (?='MANUAL' OR auto_select=1)
                    FOR UPDATE
                    """,r->r.next()?r.getLong(1):null,merchantId,candidate.policyId(),scope.warehouseId(),
                    candidate.carrierCode(),candidate.accountId(),scope.selectionMode());
            if(policy==null)bad("KUAIDI100_POLICY_CHANGED","快递策略已变化，请刷新后重新申请");
            jdbc.update("""
                    UPDATE logistics_package SET carrier_code=?,account_id=?,carrier_selected_by=?,carrier_selected_at=NOW(3)
                    WHERE merchant_id=? AND fulfillment_id=? AND id=? AND status='PACKED'
                    """,candidate.carrierCode(),candidate.accountId(),actor,merchantId,fulfillmentId,packageId);
            Map<String,String> credentials=accounts.credentialsForAccount(merchantId,candidate.accountId());
            accounts.validateCredentials(candidate.carrierCode(),credentials);
            Kuaidi100AccountService.SenderProfile sender=accounts.sender(merchantId,scope.warehouseId());
            if(sender==null)bad("KUAIDI100_SENDER_NOT_CONFIGURED","请先为该仓库配置寄件人姓名、电话和完整地址");

            Long duplicate=jdbc.query("""
                    SELECT id FROM logistics_label_order WHERE merchant_id=? AND request_key=? FOR UPDATE
                    """,r->r.next()?r.getLong(1):null,merchantId,attemptKey);
            if(duplicate!=null) {
                Long oldPackage=jdbc.query("SELECT package_id FROM logistics_label_order WHERE merchant_id=? AND id=?",
                        r->r.next()?r.getObject(1,Long.class):null,merchantId,duplicate);
                if(!Objects.equals(oldPackage,packageId))
                    bad("KUAIDI100_REQUEST_KEY_CONFLICT","请求编号已被其他包裹使用，请生成新的请求编号");
                String oldStatus=jdbc.query("SELECT status FROM logistics_label_order WHERE merchant_id=? AND id=?",
                        r->r.next()?r.getString(1):null,merchantId,duplicate);
                if("SUCCESS".equals(oldStatus)) {
                    Long oldWaybill=jdbc.query("""
                            SELECT id FROM logistics_waybill WHERE merchant_id=? AND package_id=?
                              AND provider_order_no=? AND status='ACTIVE'
                            """,r->r.next()?r.getLong(1):null,merchantId,packageId,providerOrderId);
                    if(oldWaybill!=null)return Prepared.existing(oldWaybill);
                }
                bad("KUAIDI100_REQUEST_KEY_USED","该请求编号已有记录，请先核对原申请结果或使用新的请求编号");
            }

            Map<String,Object> snapshot=new LinkedHashMap<>();
            snapshot.put("fulfillmentId",fulfillmentId);
            snapshot.put("packageId",packageId);
            snapshot.put("warehouseId",scope.warehouseId());
            snapshot.put("carrierCode",candidate.carrierCode());
            snapshot.put("accountId",candidate.accountId());
            snapshot.put("payType",candidate.payType());
            snapshot.put("expType",candidate.expType());
            snapshot.put("printType",candidate.printType());
            snapshot.put("templateId",candidate.templateId());
            snapshot.put("printerSiid",candidate.printerSiid());
            jdbc.update("""
                    INSERT INTO logistics_label_order
                    (merchant_id,task_id,fulfillment_id,package_id,request_key,order_id,carrier_code,account_id,
                     status,request_snapshot,created_by)
                    VALUES(?,NULL,?,?,?,?,?,?,'PENDING',CAST(? AS JSON),?)
                    """,merchantId,fulfillmentId,packageId,attemptKey,providerOrderId,candidate.carrierCode(),
                    candidate.accountId(),writeJson(snapshot),actor);
            long labelOrderId=Objects.requireNonNull(jdbc.queryForObject("SELECT LAST_INSERT_ID()",Long.class));
            event(merchantId,scope,actor,"PACKAGE_LABEL","提交快递100电子面单申请："+candidate.carrierCode());
            logs.record(merchantId,actor,"LOGISTICS","PACKAGE_LABEL_SUBMIT","LOGISTICS_PACKAGE",packageId,
                    "提交包裹级快递100电子面单申请："+candidate.carrierCode(),null,null);
            return new Prepared(labelOrderId,fulfillmentId,packageId,scope.orderId(),scope.orderNo(),
                    scope.warehouseId(),scope.packageWeight(),scope.recipientName(),scope.recipientPhone(),
                    scope.addressSnapshot(),sender,candidate,credentials,providerOrderId,null);
        });
    }

    private Map<String,Object> orderParameters(Prepared prepared,CreateLabelCommand command) {
        Kuaidi100AccountService.ResolvedPolicy policy=prepared.policy();
        Map<String,String> credentials=prepared.credentials();
        Map<String,Object> p=new LinkedHashMap<>();
        put(p,"partnerId",credentials.get("partnerId"));
        put(p,"partnerKey",credentials.get("partnerKey"));
        put(p,"partnerSecret",credentials.get("partnerSecret"));
        put(p,"partnerName",credentials.get("partnerName"));
        put(p,"net",credentials.get("net"));
        put(p,"tbNet",credentials.get("tbNet"));
        put(p,"code",credentials.get("code"));
        put(p,"checkMan",credentials.get("checkMan"));
        p.put("kuaidicom",policy.carrierCode());

        Map<String,Object> receiver=new LinkedHashMap<>();
        receiver.put("name",prepared.recipientName());
        receiver.put("mobile",prepared.recipientPhone());
        receiver.put("printAddr",recipientAddress(prepared.addressSnapshot()));
        p.put("recMan",receiver);

        Kuaidi100AccountService.SenderProfile sender=prepared.sender();
        Map<String,Object> senderNode=new LinkedHashMap<>();
        senderNode.put("name",sender.senderName());
        senderNode.put("mobile",sender.senderMobile());
        senderNode.put("printAddr",sender.province()+sender.city()+sender.district()+sender.detailAddress());
        if(StringUtils.hasText(sender.senderCompany()))senderNode.put("company",sender.senderCompany());
        p.put("sendMan",senderNode);

        BigDecimal weight=command.weight()!=null?command.weight():
                (prepared.packageWeight()!=null?prepared.packageWeight():policy.defaultWeight());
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
                &&!platformAccount&&!StringUtils.hasText(policy.templateId()))
            bad("KUAIDI100_TEMPLATE_REQUIRED","当前网点账号必须配置快递100面单模板ID");
        if(Set.of("CLOUD","ORDERFIRST").contains(policy.printType())&&!StringUtils.hasText(policy.printerSiid()))
            bad("KUAIDI100_SIID_REQUIRED","云打印或先下单后打印模式必须配置打印设备SIID");
        if(Set.of("CLOUD","ORDERFIRST").contains(policy.printType())
                &&(!StringUtils.hasText(labelCallbackUrl)||!isHttps(labelCallbackUrl)||!StringUtils.hasText(callbackSalt)))
            bad("KUAIDI100_PRINT_CALLBACK_REQUIRED","云打印/先下单后打印必须配置HTTPS打印状态回调地址和回调Salt");
        put(p,"tempId",policy.templateId());
        put(p,"childTempId",policy.childTemplateId());
        put(p,"backTempId",policy.backTemplateId());
        put(p,"siid",policy.printerSiid());
        p.put("needChild","0");
        p.put("needBack","0");
        p.put("orderId",prepared.providerOrderId());
        p.put("reorder",false);
        if(StringUtils.hasText(labelCallbackUrl)&&isHttps(labelCallbackUrl)&&StringUtils.hasText(callbackSalt)) {
            p.put("callBackUrl",labelCallbackUrl);
            p.put("salt",callbackSalt);
        }
        return p;
    }

    private PackageView persistSuccess(long merchantId,long actor,Prepared prepared,
            Kuaidi100ElectronicWaybillClient.LabelOrderResponse response) {
        try {
            tx.executeWithoutResult(status->{
                PackageScope scope=lockScope(merchantId,prepared.fulfillmentId(),prepared.packageId());
                Long existing=jdbc.query("""
                        SELECT id FROM logistics_waybill
                        WHERE merchant_id=? AND fulfillment_id=? AND package_id=? AND status='ACTIVE' FOR UPDATE
                        """,r->r.next()?r.getLong(1):null,merchantId,prepared.fulfillmentId(),prepared.packageId());
                if(existing!=null) {
                    String[] current=jdbc.query("SELECT provider_order_no,tracking_no FROM logistics_waybill WHERE merchant_id=? AND id=?",
                            r->r.next()?new String[]{r.getString(1),r.getString(2)}:null,merchantId,existing);
                    if(current!=null&&Objects.equals(current[0],prepared.providerOrderId())
                            &&Objects.equals(current[1],response.trackingNo())) {
                        jdbc.update("""
                                UPDATE logistics_waybill SET label_url=COALESCE(?,label_url),
                                provider_error_code=NULL,provider_error_message=NULL
                                WHERE merchant_id=? AND id=?
                                """,response.labelUrl(),merchantId,existing);
                        jdbc.update("""
                                UPDATE logistics_label_order SET status='SUCCESS',tracking_no=?,kuaidi100_task_id=?,
                                kd_com_order_num=?,label_url=?,provider_code=?,provider_message=?
                                WHERE merchant_id=? AND id=?
                                """,response.trackingNo(),response.taskId(),response.carrierOrderNo(),response.labelUrl(),
                                response.providerCode(),response.providerMessage(),merchantId,prepared.labelOrderId());
                        return;
                    }
                    bad("PACKAGE_ACTIVE_WAYBILL","包裹已存在其他有效运单，禁止覆盖");
                }
                requirePackedPackage(scope);
                orders.requireMultiWarehousePackageFulfillable(merchantId,scope.orderNo());
                String printStatus=Set.of("IMAGE","HTML","CLOUD").contains(prepared.policy().printType())?"PENDING":null;
                jdbc.update("""
                        INSERT INTO logistics_waybill
                        (merchant_id,task_id,fulfillment_id,package_id,provider,provider_order_no,account_id,
                         kuaidi100_task_id,kd_com_order_num,carrier_code,tracking_no,status,created_by,label_url,
                         label_order_status,print_status,label_created_at)
                        VALUES(?,NULL,?,?,'KUAIDI100',?,?,?,?,?,?,'ACTIVE',?,?, 'SUCCESS',?,NOW(3))
                        """,merchantId,prepared.fulfillmentId(),prepared.packageId(),prepared.providerOrderId(),
                        prepared.policy().accountId(),response.taskId(),response.carrierOrderNo(),
                        prepared.policy().carrierCode(),response.trackingNo(),actor,response.labelUrl(),printStatus);
                jdbc.update("""
                        UPDATE logistics_label_order SET status='SUCCESS',tracking_no=?,kuaidi100_task_id=?,
                        kd_com_order_num=?,label_url=?,provider_code=?,provider_message=?,response_snapshot=CAST(? AS JSON)
                        WHERE merchant_id=? AND id=? AND package_id=?
                        """,response.trackingNo(),response.taskId(),response.carrierOrderNo(),response.labelUrl(),
                        response.providerCode(),response.providerMessage(),
                        writeJson(Map.of("trackingNo",response.trackingNo(),"taskId",response.taskId(),
                                "carrierOrderNo",response.carrierOrderNo()==null?"":response.carrierOrderNo(),
                                "labelUrl",response.labelUrl()==null?"":response.labelUrl())),
                        merchantId,prepared.labelOrderId(),prepared.packageId());
                jdbc.update("""
                        UPDATE logistics_package SET carrier_code=?,account_id=?,
                        carrier_selected_by=?,carrier_selected_at=COALESCE(carrier_selected_at,NOW(3))
                        WHERE merchant_id=? AND fulfillment_id=? AND id=?
                        """,prepared.policy().carrierCode(),prepared.policy().accountId(),actor,
                        merchantId,prepared.fulfillmentId(),prepared.packageId());
                event(merchantId,scope,actor,"PACKAGE_LABEL","快递100面单申请成功："+prepared.policy().carrierCode());
                logs.record(merchantId,actor,"LOGISTICS","PACKAGE_LABEL_SUCCESS","LOGISTICS_PACKAGE",prepared.packageId(),
                        "包裹级快递100电子面单申请成功："+prepared.policy().carrierCode(),null,null);
            });
        } catch(DuplicateKeyException ex) {
            throw BusinessException.conflict("KUAIDI100_LABEL_DUPLICATE","该包裹或运单号已存在有效运单，请查询原申请结果");
        }
        return get(merchantId,prepared.fulfillmentId(),prepared.packageId());
    }

    public PackageView reconcile(long merchantId,long actor,long fulfillmentId,long packageId,long labelOrderId) {
        if(!client.enabled())bad("KUAIDI100_LABEL_DISABLED","快递100电子面单 API 未启用");
        ReconcileRow row=tx.execute(status->{
            PackageScope scope=lockScope(merchantId,fulfillmentId,packageId);
            requirePackedPackage(scope);
            orders.requireMultiWarehousePackageFulfillable(merchantId,scope.orderNo());
            ReconcileRow value=jdbc.query("""
                    SELECT id,order_id,carrier_code,account_id,status,request_payload_ciphertext,
                           label_url,tracking_no,JSON_UNQUOTE(JSON_EXTRACT(request_snapshot,'$.printType')),created_at
                    FROM logistics_label_order
                    WHERE merchant_id=? AND fulfillment_id=? AND package_id=? AND id=? FOR UPDATE
                    """,r->r.next()?new ReconcileRow(r.getLong(1),r.getString(2),r.getString(3),r.getLong(4),
                    r.getString(5),r.getString(6),r.getString(7),r.getString(8),r.getString(9),
                    r.getObject(10,LocalDateTime.class)):null,merchantId,fulfillmentId,packageId,labelOrderId);
            if(value==null)throw BusinessException.notFound("KUAIDI100_LABEL_ORDER_NOT_FOUND","该包裹的电子面单申请记录不存在");
            if(!Set.of("PENDING","UNKNOWN","SUCCESS").contains(value.status()))
                bad("KUAIDI100_RECONCILE_STATE","只有处理中、结果未知或面单链接待生成的记录允许核对");
            if(value.createdAt()==null||value.createdAt().isBefore(LocalDateTime.now().minusHours(48)))
                bad("KUAIDI100_RECONCILE_EXPIRED","该申请已超过快递10048小时幂等核对窗口，请到快递100后台人工核实");
            Long active=jdbc.query("""
                    SELECT id FROM logistics_waybill
                    WHERE merchant_id=? AND fulfillment_id=? AND package_id=? AND status='ACTIVE' FOR UPDATE
                    """,r->r.next()?r.getLong(1):null,merchantId,fulfillmentId,packageId);
            if(active!=null) {
                String providerOrderNo=jdbc.query("SELECT provider_order_no FROM logistics_waybill WHERE merchant_id=? AND id=?",
                        r->r.next()?r.getString(1):null,merchantId,active);
                if(Objects.equals(providerOrderNo,value.providerOrderNo()))return value;
                bad("KUAIDI100_RECONCILE_ACTIVE_WAYBILL","包裹已有其他有效运单，禁止覆盖");
            }
            if(!StringUtils.hasText(value.requestPayloadCiphertext()))
                bad("KUAIDI100_RECONCILE_PAYLOAD_MISSING","缺少加密原始请求，无法安全核对，请到快递100后台人工核实");
            return value;
        });
        Long active=jdbc.query("""
                SELECT id FROM logistics_waybill WHERE merchant_id=? AND fulfillment_id=? AND package_id=?
                  AND provider_order_no=? AND status='ACTIVE'
                """,r->r.next()?r.getLong(1):null,merchantId,fulfillmentId,packageId,row.providerOrderNo());
        if(active!=null&&"SUCCESS".equals(row.status())&&StringUtils.hasText(row.labelUrl()))
            return get(merchantId,fulfillmentId,packageId);

        final Map<String,Object> parameters;
        try {
            parameters=json.readValue(cipher.decrypt(row.requestPayloadCiphertext()),new TypeReference<Map<String,Object>>(){});
        } catch(Exception ex) {
            throw BusinessException.conflict("KUAIDI100_RECONCILE_DECRYPT_FAILED","原始电子面单请求无法解密，请检查服务器加密密钥");
        }
        final Kuaidi100ElectronicWaybillClient.LabelOrderResponse response;
        try {
            response=client.order(parameters);
        } catch(Kuaidi100ElectronicWaybillClient.ProviderRejectedException rejected) {
            markAttempt(merchantId,labelOrderId,"FAILED",rejected.providerCode(),rejected.getMessage());
            throw BusinessException.conflict("KUAIDI100_RECONCILE_REJECTED","快递100核对请求被拒绝："+sanitize(rejected.getMessage()));
        } catch(RuntimeException unknown) {
            markAttempt(merchantId,labelOrderId,"UNKNOWN","NETWORK_UNKNOWN","核对结果仍未知，请稍后再试或到快递100后台核实");
            throw BusinessException.conflict("KUAIDI100_RECONCILE_UNKNOWN","快递100核对结果仍未知，未重复创建运单，请稍后再试");
        }
        if("SUCCESS".equals(row.status())&&StringUtils.hasText(row.trackingNo())
                &&!Objects.equals(row.trackingNo(),response.trackingNo()))
            throw BusinessException.conflict("KUAIDI100_RECONCILE_TRACKING_MISMATCH","快递100返回单号与原单号不一致，已停止自动更新");
        PackageScope scope=requireScope(merchantId,fulfillmentId,packageId);
        Prepared prepared=new Prepared(labelOrderId,fulfillmentId,packageId,scope.orderId(),scope.orderNo(),
                scope.warehouseId(),scope.packageWeight(),scope.recipientName(),scope.recipientPhone(),
                scope.addressSnapshot(),null,null,Map.of(),row.providerOrderNo(),null);
        String printType=row.printType();
        Kuaidi100AccountService.ResolvedPolicy policy=policySnapshot(merchantId,packageId,row.providerOrderNo(),
                row.carrierCode(),row.accountId(),printType);
        prepared=new Prepared(labelOrderId,fulfillmentId,packageId,scope.orderId(),scope.orderNo(),
                scope.warehouseId(),scope.packageWeight(),scope.recipientName(),scope.recipientPhone(),
                scope.addressSnapshot(),null,policy,Map.of(),row.providerOrderNo(),null);
        return persistSuccess(merchantId,actor,prepared,response);
    }

    private Kuaidi100AccountService.ResolvedPolicy policySnapshot(long merchantId,long packageId,String providerOrderNo,
            String carrierCode,long accountId,String printType) {
        Map<String,Object> snapshot=jdbc.query("""
                SELECT CAST(request_snapshot AS CHAR) FROM logistics_label_order
                WHERE merchant_id=? AND package_id=? AND order_id=?
                """,r->r.next()?readMap(r.getString(1)):null,merchantId,packageId,providerOrderNo);
        return new Kuaidi100AccountService.ResolvedPolicy(0,carrierCode,accountId,1,
                text(snapshot,"payType"),text(snapshot,"expType"),printType,text(snapshot,"templateId"),
                text(snapshot,"childTemplateId"),text(snapshot,"backTemplateId"),text(snapshot,"printerSiid"),
                "服装",null,Map.of(),"reconcile");
    }

    public PackageView cancelLabel(long merchantId,long actor,long fulfillmentId,long packageId,long waybillId,String reason) {
        if(reason==null||reason.isBlank()||reason.trim().length()>255)bad("KUAIDI100_CANCEL_REASON","请填写取消原因");
        if(!client.enabled())bad("KUAIDI100_LABEL_DISABLED","快递100电子面单 API 未启用");
        CancelContext context=tx.execute(status->{
            PackageScope scope=lockScope(merchantId,fulfillmentId,packageId);
            requirePackedPackage(scope);
            CancelContext row=jdbc.query("""
                    SELECT l.id,l.provider,l.provider_order_no,l.account_id,l.kd_com_order_num,l.carrier_code,
                           l.tracking_no,l.status,l.cancel_status,l.print_status,l.kuaidi100_task_id
                    FROM logistics_waybill l
                    WHERE l.merchant_id=? AND l.fulfillment_id=? AND l.package_id=? AND l.id=? FOR UPDATE
                    """,r->r.next()?new CancelContext(r.getLong(1),r.getString(2),r.getString(3),r.getLong(4),
                    r.getString(5),r.getString(6),r.getString(7),r.getString(8),r.getString(9),r.getString(10),
                    r.getString(11)):null,merchantId,fulfillmentId,packageId,waybillId);
            if(row==null)throw BusinessException.notFound("LOGISTICS_NOT_FOUND","包裹运单不存在");
            if("VOID".equals(row.status())&&"SUCCESS".equals(row.cancelStatus()))return row;
            if(!"KUAIDI100".equals(row.provider())||!"ACTIVE".equals(row.status()))
                bad("KUAIDI100_CANCEL_SCOPE","仅快递100创建的有效电子面单允许在线取消");
            Integer canCancel=jdbc.query("SELECT supports_cancel FROM logistics_carrier WHERE carrier_code=?",
                    r->r.next()?r.getInt(1):null,row.carrierCode());
            if(canCancel==null||canCancel!=1)
                bad("KUAIDI100_CARRIER_CANCEL_UNSUPPORTED","该快递公司未标记支持在线取消，请联系网点核实");
            if("PENDING".equals(row.cancelStatus())||"UNKNOWN".equals(row.cancelStatus()))
                bad("KUAIDI100_CANCEL_UNKNOWN","取消结果正在确认或未知，请先核对快递100，不要重复取消");
            if("PENDING".equals(row.printStatus())||"UNKNOWN".equals(row.printStatus()))
                bad("KUAIDI100_CANCEL_PRINT_UNKNOWN","打印结果正在确认或未知，请先核对打印状态后再取消");
            if(!jdbc.query("""
                    SELECT id FROM logistics_print_job
                    WHERE merchant_id=? AND waybill_id=? AND status='CLAIMED' FOR UPDATE
                    """,(r,n)->r.getLong(1),merchantId,waybillId).isEmpty())
                bad("KUAIDI100_CANCEL_PRINTING","面单打印任务正在执行，请先核实打印结果");
            jdbc.update("UPDATE logistics_waybill SET cancel_status='PENDING' WHERE merchant_id=? AND id=?",
                    merchantId,waybillId);
            return row;
        });
        if("VOID".equals(context.status())&&"SUCCESS".equals(context.cancelStatus()))
            return get(merchantId,fulfillmentId,packageId);
        final Map<String,Object> parameters;
        try {
            Map<String,String> credentials=accounts.credentialsForAccount(merchantId,context.accountId());
            Map<String,Object> values=new LinkedHashMap<>();
            put(values,"partnerId",credentials.get("partnerId"));
            put(values,"partnerKey",credentials.get("partnerKey"));
            put(values,"partnerSecret",credentials.get("partnerSecret"));
            put(values,"partnerName",credentials.get("partnerName"));
            put(values,"net",credentials.get("net"));
            put(values,"code",credentials.get("code"));
            put(values,"checkMan",credentials.get("checkMan"));
            values.put("kuaidicom",context.carrierCode());
            values.put("kuaidinum",context.trackingNo());
            put(values,"orderId",context.carrierOrderNo());
            values.put("reason",reason.trim());
            String expType=jdbc.query("""
                    SELECT JSON_UNQUOTE(JSON_EXTRACT(request_snapshot,'$.expType'))
                    FROM logistics_label_order WHERE merchant_id=? AND order_id=?
                    """,r->r.next()?r.getString(1):null,merchantId,context.providerOrderNo());
            put(values,"expType",expType);
            parameters=values;
        } catch(RuntimeException localFailure) {
            markCancel(merchantId,waybillId,"FAILED","LOCAL_CONFIG",localFailure.getMessage());
            throw BusinessException.conflict("KUAIDI100_CANCEL_CONFIG","取消请求准备失败，未调用快递100："+sanitize(localFailure.getMessage()));
        }
        try {
            client.cancel(parameters);
            tx.executeWithoutResult(status->{
                jdbc.update("""
                        UPDATE logistics_waybill SET status='VOID',label_order_status='CANCELLED',
                        cancel_status='SUCCESS',cancelled_at=NOW(3),label_pdf=NULL,label_url=NULL,
                        provider_error_code=NULL,provider_error_message=NULL
                        WHERE merchant_id=? AND id=? AND status='ACTIVE'
                        """,merchantId,waybillId);
                jdbc.update("""
                        UPDATE logistics_label_order SET status='CANCELLED'
                        WHERE merchant_id=? AND order_id=? AND package_id=?
                        """,merchantId,context.providerOrderNo(),packageId);
                PackageScope scope=lockScope(merchantId,fulfillmentId,packageId);
                event(merchantId,scope,actor,"PACKAGE_LABEL_CANCEL","快递100电子面单取消成功");
                logs.record(merchantId,actor,"LOGISTICS","PACKAGE_LABEL_CANCEL","LOGISTICS_PACKAGE",packageId,
                        "快递100包裹面单取消成功",null,null);
            });
            return get(merchantId,fulfillmentId,packageId);
        } catch(Kuaidi100ElectronicWaybillClient.ProviderRejectedException rejected) {
            markCancel(merchantId,waybillId,"FAILED",rejected.providerCode(),rejected.getMessage());
            throw BusinessException.conflict("KUAIDI100_CANCEL_REJECTED","快递100拒绝取消："+sanitize(rejected.getMessage()));
        } catch(RuntimeException unknown) {
            markCancel(merchantId,waybillId,"UNKNOWN","NETWORK_UNKNOWN","取消结果未知，请到快递100核对后再处理");
            throw BusinessException.conflict("KUAIDI100_CANCEL_UNKNOWN","快递100取消结果未知，请先到快递100核对");
        }
    }

    public PackageView reprint(long merchantId,long actor,long fulfillmentId,long packageId,long waybillId) {
        if(!client.enabled())bad("KUAIDI100_LABEL_DISABLED","快递100电子面单 API 未启用");
        PrintContext context=tx.execute(status->{
            PackageScope scope=lockScope(merchantId,fulfillmentId,packageId);
            requirePackedPackage(scope);
            PrintContext row=jdbc.query("""
                    SELECT l.provider,l.status,l.kuaidi100_task_id,l.print_status,p.status,
                           JSON_UNQUOTE(JSON_EXTRACT(lo.request_snapshot,'$.printType')),
                           JSON_UNQUOTE(JSON_EXTRACT(lo.request_snapshot,'$.printerSiid'))
                    FROM logistics_waybill l
                    JOIN logistics_package p ON p.merchant_id=l.merchant_id AND p.fulfillment_id=l.fulfillment_id AND p.id=l.package_id
                    JOIN logistics_label_order lo ON lo.merchant_id=l.merchant_id AND lo.order_id=l.provider_order_no
                    WHERE l.merchant_id=? AND l.fulfillment_id=? AND l.package_id=? AND l.id=?
                    FOR UPDATE
                    """,r->r.next()?new PrintContext(r.getString(1),r.getString(2),r.getString(3),
                    r.getString(4),r.getString(5),r.getString(6),r.getString(7)):null,
                    merchantId,fulfillmentId,packageId,waybillId);
            if(row==null)throw BusinessException.notFound("LOGISTICS_NOT_FOUND","包裹运单不存在");
            if(!"KUAIDI100".equals(row.provider())||!"ACTIVE".equals(row.waybillStatus())
                    ||!"PACKED".equals(row.packageStatus())||!StringUtils.hasText(row.taskId()))
                bad("KUAIDI100_REPRINT_SCOPE","仅未发货且存在快递100任务编号的包裹运单支持复打");
            if(!Set.of("IMAGE","CLOUD","ORDERFIRST").contains(row.printType()))
                bad("KUAIDI100_REPRINT_UNSUPPORTED","仅IMAGE、CLOUD或ORDERFIRST模式支持平台复打");
            if("PENDING".equals(row.printStatus())||"UNKNOWN".equals(row.printStatus()))
                bad("KUAIDI100_REPRINT_IN_PROGRESS","已有打印任务正在处理或结果未知，请先核对快递100打印状态");
            jdbc.update("""
                    UPDATE logistics_waybill SET print_status='PENDING',provider_error_code=NULL,
                    provider_error_message=NULL WHERE merchant_id=? AND id=? AND status='ACTIVE'
                    """,merchantId,waybillId);
            event(merchantId,scope,actor,"PACKAGE_PRINT","提交快递100包裹面单复打");
            logs.record(merchantId,actor,"LOGISTICS","PACKAGE_LABEL_REPRINT","LOGISTICS_PACKAGE",packageId,
                    "提交快递100包裹面单复打",null,null);
            return row;
        });
        try {
            client.reprint(context.taskId(),context.siid());
        } catch(Kuaidi100ElectronicWaybillClient.ProviderRejectedException rejected) {
            tx.executeWithoutResult(status->jdbc.update("""
                    UPDATE logistics_waybill SET print_status='FAILED',provider_error_code=?,provider_error_message=?
                    WHERE merchant_id=? AND id=? AND print_status='PENDING'
                    """,rejected.providerCode(),sanitize(rejected.getMessage()),merchantId,waybillId));
            throw BusinessException.conflict("KUAIDI100_REPRINT_REJECTED","快递100拒绝复打："+sanitize(rejected.getMessage()));
        } catch(RuntimeException unknown) {
            tx.executeWithoutResult(status->jdbc.update("""
                    UPDATE logistics_waybill SET print_status='UNKNOWN',provider_error_code='NETWORK_UNKNOWN',
                    provider_error_message='复打结果未知，请先核对快递100打印状态'
                    WHERE merchant_id=? AND id=? AND print_status='PENDING'
                    """,merchantId,waybillId));
            throw BusinessException.conflict("KUAIDI100_REPRINT_UNKNOWN","复打结果未知，请勿重复提交，先核对快递100打印状态");
        }
        return get(merchantId,fulfillmentId,packageId);
    }

    public PackageView confirmLocalPrint(long merchantId,long actor,long fulfillmentId,long packageId,long waybillId) {
        return confirmPrint(merchantId,actor,fulfillmentId,packageId,waybillId,true);
    }

    public PackageView confirmProviderPrint(long merchantId,long actor,long fulfillmentId,long packageId,long waybillId) {
        return confirmPrint(merchantId,actor,fulfillmentId,packageId,waybillId,false);
    }

    private PackageView confirmPrint(long merchantId,long actor,long fulfillmentId,long packageId,long waybillId,boolean local) {
        tx.executeWithoutResult(status->{
            PackageScope scope=lockScope(merchantId,fulfillmentId,packageId);
            requirePackedPackage(scope);
            PrintConfirmContext context=jdbc.query("""
                    SELECT l.provider,l.status,l.label_order_status,l.label_url,l.print_status,
                           JSON_UNQUOTE(JSON_EXTRACT(lo.request_snapshot,'$.printType')),c.supports_label_template
                    FROM logistics_waybill l
                    JOIN logistics_carrier c ON c.carrier_code=l.carrier_code
                    JOIN logistics_label_order lo ON lo.merchant_id=l.merchant_id AND lo.order_id=l.provider_order_no
                    WHERE l.merchant_id=? AND l.fulfillment_id=? AND l.package_id=? AND l.id=? FOR UPDATE
                    """,r->r.next()?new PrintConfirmContext(r.getString(1),r.getString(2),r.getString(3),
                    r.getString(4),r.getString(5),r.getString(6),r.getBoolean(7)):null,
                    merchantId,fulfillmentId,packageId,waybillId);
            if(context==null)throw BusinessException.notFound("LOGISTICS_NOT_FOUND","包裹运单不存在");
            if(!"KUAIDI100".equals(context.provider())||!"ACTIVE".equals(context.waybillStatus())
                    ||!"SUCCESS".equals(context.labelOrderStatus()))
                bad("KUAIDI100_PRINT_SCOPE","仅快递100成功申请且有效的包裹面单允许确认打印");
            if(local) {
                if(!Set.of("IMAGE","HTML").contains(context.printType())||!StringUtils.hasText(context.labelUrl()))
                    bad("KUAIDI100_LOCAL_PRINT_STATE","仅有面单链接的IMAGE/HTML本地打印模式允许确认");
            } else {
                if(context.supportsLabelTemplate()||!"NON".equals(context.printType()))
                    bad("KUAIDI100_PROVIDER_PRINT_STATE","仅网点自行打印且不返回面单模板的快递公司允许此确认");
            }
            if("SUCCESS".equals(context.printStatus()))return;
            if(context.printStatus()!=null&&!Set.of("PENDING","FAILED").contains(context.printStatus()))
                bad("KUAIDI100_PRINT_UNKNOWN","当前打印状态未知，请先核对实际打印结果");
            jdbc.update("""
                    UPDATE logistics_waybill SET print_status='SUCCESS',provider_error_code=NULL,
                    provider_error_message=NULL WHERE merchant_id=? AND id=? AND status='ACTIVE'
                    """,merchantId,waybillId);
            event(merchantId,scope,actor,"PACKAGE_PRINT",local?"员工确认完成本地包裹面单打印":"员工确认快递网点已处理包裹纸质面单");
            logs.record(merchantId,actor,"LOGISTICS","PACKAGE_PRINT_CONFIRM","LOGISTICS_PACKAGE",packageId,
                    local?"确认包裹本地打印完成":"确认包裹网点打印完成",null,null);
        });
        return get(merchantId,fulfillmentId,packageId);
    }

    public PackageView ship(long merchantId,long actor,long fulfillmentId,long packageId) {
        tx.executeWithoutResult(status->{
            PackageScope scope=lockScope(merchantId,fulfillmentId,packageId);
            if("SHIPPED".equals(scope.packageStatus())||"SIGNED".equals(scope.packageStatus()))return;
            requirePackedPackage(scope);
            orders.requireMultiWarehousePackageFulfillable(merchantId,scope.orderNo());
            Integer unresolved=jdbc.queryForObject("""
                    SELECT COUNT(*) FROM logistics_label_order
                    WHERE merchant_id=? AND package_id=? AND status IN ('PENDING','UNKNOWN')
                    """,Integer.class,merchantId,packageId);
            if(unresolved!=null&&unresolved>0)
                bad("PACKAGE_LABEL_UNKNOWN","包裹面单申请结果仍在处理中或未知，请先核对，禁止换单发货");
            ShipWaybill waybill=jdbc.query("""
                    SELECT l.id,l.provider,l.carrier_code,l.tracking_no,l.label_order_status,l.label_url,
                           l.print_status,l.cancel_status,JSON_UNQUOTE(JSON_EXTRACT(lo.request_snapshot,'$.printType'))
                    FROM logistics_waybill l
                    JOIN logistics_label_order lo ON lo.merchant_id=l.merchant_id AND lo.order_id=l.provider_order_no
                    WHERE l.merchant_id=? AND l.fulfillment_id=? AND l.package_id=? AND l.status='ACTIVE'
                    FOR UPDATE
                    """,r->r.next()?new ShipWaybill(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),
                    r.getString(5),r.getString(6),r.getString(7),r.getString(8),r.getString(9)):null,
                    merchantId,fulfillmentId,packageId);
            if(waybill==null||!"KUAIDI100".equals(waybill.provider()))
                bad("PACKAGE_WAYBILL_REQUIRED","每个包裹必须先申请并绑定有效的快递100电子面单");
            if("PENDING".equals(waybill.cancelStatus())||"UNKNOWN".equals(waybill.cancelStatus()))
                bad("PACKAGE_CANCEL_UNKNOWN","包裹面单取消结果仍在处理中或未知，请先核对后再发货");
            if(!"SUCCESS".equals(waybill.labelOrderStatus()))
                bad("PACKAGE_LABEL_NOT_READY","快递100电子面单尚未成功，请先核对申请结果");
            if(waybill.printType()!=null&&Set.of("IMAGE","HTML").contains(waybill.printType())&&!StringUtils.hasText(waybill.labelUrl()))
                bad("PACKAGE_LABEL_LINK_PENDING","电子面单链接仍在生成，请刷新面单后再确认发货");
            if(!"SUCCESS".equals(waybill.printStatus()))
                bad("PACKAGE_PRINT_PENDING","包裹面单尚未确认打印成功，请完成本地/网点打印或等待云打印回调成功");
            Integer pendingPrint=jdbc.queryForObject("""
                    SELECT COUNT(*) FROM logistics_print_job
                    WHERE merchant_id=? AND waybill_id=? AND status IN ('QUEUED','CLAIMED')
                    """,Integer.class,merchantId,waybill.id());
            if(pendingPrint!=null&&pendingPrint>0)
                bad("PACKAGE_PRINT_PENDING","包裹仍有未完成的打印任务，请先处理");
            Long duplicate=jdbc.query("""
                    SELECT id FROM logistics_waybill
                    WHERE merchant_id=? AND carrier_code=? AND tracking_no=? AND id<>? FOR UPDATE
                    """,r->r.next()?r.getLong(1):null,merchantId,waybill.carrierCode(),waybill.trackingNo(),waybill.id());
            if(duplicate!=null)bad("PACKAGE_WAYBILL_DUPLICATE","该运单号已绑定其他包裹");
            jdbc.update("""
                    UPDATE logistics_package SET status='SHIPPED',shipped_by=?,shipped_at=NOW(3)
                    WHERE merchant_id=? AND fulfillment_id=? AND id=? AND status='PACKED'
                    """,actor,merchantId,fulfillmentId,packageId);

            List<String> warehouseStates=jdbc.query("""
                    SELECT status FROM logistics_package
                    WHERE merchant_id=? AND fulfillment_id=? AND status<>'CANCELLED'
                    ORDER BY id FOR UPDATE
                    """,(r,n)->r.getString(1),merchantId,fulfillmentId);
            String fulfillmentStatus=PackageFulfillmentStatus.fulfillment(warehouseStates);
            jdbc.update("UPDATE order_fulfillment SET status=? WHERE merchant_id=? AND id=?",
                    fulfillmentStatus,merchantId,fulfillmentId);

            List<String> orderStates=jdbc.query("""
                    SELECT p.status FROM logistics_package p
                    JOIN order_fulfillment f ON f.merchant_id=p.merchant_id AND f.id=p.fulfillment_id
                    WHERE p.merchant_id=? AND f.order_id=? AND p.status<>'CANCELLED'
                    ORDER BY p.fulfillment_id,p.id FOR UPDATE
                    """,(r,n)->r.getString(1),merchantId,scope.orderId());
            String orderFulfillment=PackageFulfillmentStatus.order(orderStates);
            if("SHIPPED".equals(orderFulfillment)||"SIGNED".equals(orderFulfillment)) {
                jdbc.update("""
                        UPDATE sales_order SET order_status='SHIPPED',fulfillment_status=?
                        WHERE merchant_id=? AND id=? AND order_status='PAID'
                        """,orderFulfillment,merchantId,scope.orderId());
            } else {
                jdbc.update("""
                        UPDATE sales_order SET fulfillment_status=?
                        WHERE merchant_id=? AND id=? AND order_status='PAID'
                        """,orderFulfillment,merchantId,scope.orderId());
            }
            if(tracking!=null&&tracking.subscriptionEnabled()) {
                jdbc.update("""
                        INSERT IGNORE INTO logistics_provider_job
                        (merchant_id,waybill_id,job_type,status,next_attempt_at)
                        VALUES(?,?,'TRACK_SUBSCRIBE','PENDING',NOW(3))
                        """,merchantId,waybill.id());
            }
            event(merchantId,scope,actor,"PACKAGE_SHIP","包裹已确认发货："+waybill.carrierCode()+" / "+waybill.trackingNo());
            logs.record(merchantId,actor,"SHIPPING","PACKAGE_SHIP_CONFIRM","LOGISTICS_PACKAGE",packageId,
                    "确认包裹独立发货",null,null);
        });
        return get(merchantId,fulfillmentId,packageId);
    }

    public PackageView syncTrack(long merchantId,long actor,long fulfillmentId,long packageId) {
        if(tracking==null||!tracking.enabled())bad("KUAIDI100_TRACK_DISABLED","快递100物流轨迹查询未启用");
        TrackInput input=tx.execute(status->{
            PackageScope scope=lockScope(merchantId,fulfillmentId,packageId);
            if(!"SHIPPED".equals(scope.packageStatus())&&!"SIGNED".equals(scope.packageStatus()))
                bad("PACKAGE_TRACK_SCOPE","仅已发货包裹支持物流轨迹查询");
            TrackInput value=jdbc.query("""
                    SELECT l.id,l.carrier_code,l.tracking_no,o.recipient_phone_snapshot
                    FROM logistics_waybill l
                    JOIN sales_order o ON o.merchant_id=l.merchant_id AND o.id=?
                    WHERE l.merchant_id=? AND l.fulfillment_id=? AND l.package_id=?
                      AND l.status='ACTIVE' AND l.provider='KUAIDI100'
                    FOR UPDATE
                    """,r->r.next()?new TrackInput(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),null):null,
                    scope.orderId(),merchantId,fulfillmentId,packageId);
            if(value==null)throw BusinessException.notFound("LOGISTICS_NOT_FOUND","包裹没有有效的快递100运单");
            String key=UUID.randomUUID().toString();
            int changed=jdbc.update("""
                    UPDATE logistics_waybill SET sync_at=NOW(3),sync_key=?,sync_status='QUERYING'
                    WHERE merchant_id=? AND id=?
                      AND (sync_at IS NULL OR sync_at<DATE_SUB(NOW(3),INTERVAL 60 SECOND))
                    """,key,merchantId,value.waybillId());
            if(changed!=1)bad("LOGISTICS_SYNC_LIMIT","该包裹物流查询间隔至少60秒，请稍后再试");
            return value.withKey(key);
        });
        try {
            List<Track> tracks=tracking.query(input.carrierCode(),input.trackingNo(),input.recipientPhone());
            if(tracks==null||tracks.size()>200||tracks.stream().anyMatch(t->t==null||t.time()<=0||t.type()<0
                    ||t.description()==null||t.description().length()>120))
                throw new IllegalStateException("物流轨迹响应无效");
            String trackJson=json.writeValueAsString(tracks);
            jdbc.update("""
                    UPDATE logistics_waybill SET sync_status='SUCCESS',track_json=?,track_at=NOW(3)
                    WHERE merchant_id=? AND id=? AND sync_key=?
                    """,trackJson,merchantId,input.waybillId(),input.syncKey());
        } catch(Exception ex) {
            jdbc.update("""
                    UPDATE logistics_waybill SET sync_status='FAILED'
                    WHERE merchant_id=? AND id=? AND sync_key=?
                    """,merchantId,input.waybillId(),input.syncKey());
            throw BusinessException.conflict("LOGISTICS_SYNC_FAILED","物流轨迹查询失败，请稍后重试");
        }
        logs.record(merchantId,actor,"LOGISTICS","PACKAGE_TRACK_SYNC","LOGISTICS_PACKAGE",packageId,
                "同步包裹物流轨迹",null,null);
        return get(merchantId,fulfillmentId,packageId);
    }

    private PackageScope lockScope(long merchantId,long fulfillmentId,long packageId) {
        Long orderId=jdbc.query("""
                SELECT order_id FROM logistics_package
                WHERE merchant_id=? AND fulfillment_id=? AND id=?
                """,r->r.next()?r.getLong(1):null,merchantId,fulfillmentId,packageId);
        if(orderId==null)throw BusinessException.notFound("PACKAGE_NOT_FOUND","物流包裹不存在");
        jdbc.query("SELECT id FROM sales_order WHERE merchant_id=? AND id=? FOR UPDATE",
                r->r.next()?r.getLong(1):null,merchantId,orderId);
        jdbc.query("SELECT id FROM order_fulfillment WHERE merchant_id=? AND id=? FOR UPDATE",
                r->r.next()?r.getLong(1):null,merchantId,fulfillmentId);
        PackageScope scope=jdbc.query("""
                SELECT f.id,p.id,f.order_id,f.warehouse_id,o.order_no,p.package_no,p.status,f.status,
                       p.selection_mode,p.carrier_code,p.account_id,p.weight_kg,
                       o.recipient_name_snapshot,o.recipient_phone_snapshot,CAST(o.address_snapshot AS CHAR)
                FROM logistics_package p
                JOIN order_fulfillment f ON f.merchant_id=p.merchant_id AND f.id=p.fulfillment_id
                JOIN sales_order o ON o.merchant_id=f.merchant_id AND o.id=f.order_id
                WHERE p.merchant_id=? AND p.fulfillment_id=? AND p.id=? FOR UPDATE
                """,r->r.next()?new PackageScope(r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4),
                r.getString(5),r.getString(6),r.getString(7),r.getString(8),r.getString(9),
                r.getString(10),r.getObject(11,Long.class),r.getBigDecimal(12),
                r.getString(13),r.getString(14),r.getString(15)):null,merchantId,fulfillmentId,packageId);
        if(scope==null)throw BusinessException.notFound("PACKAGE_NOT_FOUND","物流包裹不存在");
        return scope;
    }

    private PackageScope requireScope(long merchantId,long fulfillmentId,long packageId) {
        PackageScope scope=jdbc.query("""
                SELECT f.id,p.id,f.order_id,f.warehouse_id,o.order_no,p.package_no,p.status,f.status,
                       p.selection_mode,p.carrier_code,p.account_id,p.weight_kg,
                       o.recipient_name_snapshot,o.recipient_phone_snapshot,CAST(o.address_snapshot AS CHAR)
                FROM logistics_package p
                JOIN order_fulfillment f ON f.merchant_id=p.merchant_id AND f.id=p.fulfillment_id
                JOIN sales_order o ON o.merchant_id=f.merchant_id AND o.id=f.order_id
                WHERE p.merchant_id=? AND p.fulfillment_id=? AND p.id=?
                """,r->r.next()?new PackageScope(r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4),
                r.getString(5),r.getString(6),r.getString(7),r.getString(8),r.getString(9),
                r.getString(10),r.getObject(11,Long.class),r.getBigDecimal(12),
                r.getString(13),r.getString(14),r.getString(15)):null,merchantId,fulfillmentId,packageId);
        if(scope==null)throw BusinessException.notFound("PACKAGE_NOT_FOUND","物流包裹不存在");
        return scope;
    }

    private void requirePackedPackage(PackageScope scope) {
        if(!"PACKED".equals(scope.packageStatus()))
            bad("PACKAGE_NOT_PACKED","只有已完成打包的包裹才能申请面单、打印或确认发货");
        if(!Set.of("PACKED","PARTIALLY_SHIPPED","PARTIALLY_SIGNED").contains(scope.fulfillmentStatus()))
            bad("PACKAGE_FULFILLMENT_STATE","仓库履约任务状态不允许继续处理包裹");
    }

    private void ensureNoWaybillOrPendingLabel(long merchantId,long packageId) {
        if(!jdbc.query("""
                SELECT id FROM logistics_waybill WHERE merchant_id=? AND package_id=? AND status='ACTIVE' FOR UPDATE
                """,(r,n)->r.getLong(1),merchantId,packageId).isEmpty())
            bad("PACKAGE_ACTIVE_WAYBILL","包裹已有有效运单，请先取消原面单");
        Integer pending=jdbc.queryForObject("""
                SELECT COUNT(*) FROM logistics_label_order
                WHERE merchant_id=? AND package_id=? AND status IN ('PENDING','UNKNOWN')
                """,Integer.class,merchantId,packageId);
        if(pending!=null&&pending>0)bad("KUAIDI100_LABEL_IN_PROGRESS","包裹已有处理中或结果未知的面单申请，请先核对");
    }

    private WaybillView waybill(long merchantId,long fulfillmentId,long packageId) {
        return jdbc.query("""
                SELECT l.id,l.provider,l.carrier_code,c.carrier_name,l.tracking_no,l.label_url,
                       l.label_order_status,l.print_status,l.cancel_status,l.kuaidi100_task_id,
                       l.provider_error_message,JSON_UNQUOTE(JSON_EXTRACT(lo.request_snapshot,'$.printType')),
                       c.supports_label_template,c.supports_cancel,l.created_at,l.sync_status,l.track_json,l.track_at
                FROM logistics_waybill l
                JOIN logistics_carrier c ON c.carrier_code=l.carrier_code
                JOIN logistics_label_order lo ON lo.merchant_id=l.merchant_id AND lo.order_id=l.provider_order_no
                WHERE l.merchant_id=? AND l.fulfillment_id=? AND l.package_id=? AND l.status='ACTIVE'
                ORDER BY l.id DESC LIMIT 1
                """,r->r.next()?new WaybillView(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),
                r.getString(5),r.getString(6),r.getString(7),r.getString(8),r.getString(9),r.getString(10),
                r.getString(11),r.getString(12),r.getBoolean(13),r.getBoolean(14),r.getObject(15,LocalDateTime.class),
                r.getString(16),readTracks(r.getString(17)),r.getObject(18,LocalDateTime.class)):null,
                merchantId,fulfillmentId,packageId);
    }

    private List<LabelAttempt> attempts(long merchantId,long packageId) {
        return jdbc.query("""
                SELECT l.id,l.carrier_code,l.status,l.tracking_no,l.label_url,l.provider_code,l.provider_message,
                       JSON_UNQUOTE(JSON_EXTRACT(l.request_snapshot,'$.printType')),w.print_status,l.created_at,w.id
                FROM logistics_label_order l
                LEFT JOIN logistics_waybill w ON w.merchant_id=l.merchant_id AND w.package_id=l.package_id
                    AND w.provider_order_no=l.order_id AND w.provider='KUAIDI100'
                WHERE l.merchant_id=? AND l.package_id=?
                ORDER BY l.id DESC LIMIT 10
                """,(r,n)->new LabelAttempt(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),
                r.getString(5),r.getString(6),r.getString(7),r.getString(8),r.getString(9),
                r.getObject(10,LocalDateTime.class),r.getObject(11,Long.class)),merchantId,packageId);
    }

    private List<Track> readTracks(String value) {
        if(!StringUtils.hasText(value))return List.of();
        try {
            List<Track> tracks=json.readValue(value,new TypeReference<List<Track>>(){});
            return tracks==null?List.of():tracks;
        } catch(Exception ex) {
            return List.of();
        }
    }

    private boolean printReady(WaybillView waybill) {
        if(waybill==null||!"SUCCESS".equals(waybill.labelOrderStatus())||!"SUCCESS".equals(waybill.printStatus()))
            return false;
        if(Set.of("IMAGE","HTML").contains(waybill.printType())&&!StringUtils.hasText(waybill.labelUrl()))
            return false;
        return true;
    }

    private void storeEncryptedRequest(long merchantId,long labelOrderId,Map<String,Object> parameters) {
        int changed=jdbc.update("""
                UPDATE logistics_label_order SET request_payload_ciphertext=?
                WHERE merchant_id=? AND id=? AND status='PENDING'
                """,cipher.encrypt(writeJson(parameters)),merchantId,labelOrderId);
        if(changed!=1)bad("KUAIDI100_REQUEST_STATE","电子面单请求状态已变化，请刷新后重试");
    }

    private void markAttempt(long merchantId,long id,String state,String code,String message) {
        tx.executeWithoutResult(status->jdbc.update("""
                UPDATE logistics_label_order SET status=?,provider_code=?,provider_message=?
                WHERE merchant_id=? AND id=? AND status IN ('PENDING','UNKNOWN')
                """,state,trimToNull(code),sanitize(message),merchantId,id));
    }

    private void markCancel(long merchantId,long waybillId,String state,String code,String message) {
        tx.executeWithoutResult(status->jdbc.update("""
                UPDATE logistics_waybill SET cancel_status=?,provider_error_code=?,provider_error_message=?
                WHERE merchant_id=? AND id=? AND status='ACTIVE'
                """,state,trimToNull(code),sanitize(message),merchantId,waybillId));
    }

    private void event(long merchantId,PackageScope scope,long actor,String action,String note) {
        jdbc.update("""
                INSERT INTO order_fulfillment_event
                (merchant_id,fulfillment_id,order_id,warehouse_id,operator_id,actor_type,action,note)
                VALUES(?,?,?,?,?,'STAFF',?,?)
                """,merchantId,scope.fulfillmentId(),scope.orderId(),scope.warehouseId(),actor,action,sanitize(note));
    }

    private String recipientAddress(String snapshot) {
        try {
            Map<String,Object> address=json.readValue(snapshot,new TypeReference<Map<String,Object>>(){});
            return text(address,"province")+text(address,"city")+text(address,"district")+text(address,"detailAddress");
        } catch(Exception ex) {
            throw BusinessException.conflict("KUAIDI100_ADDRESS_INVALID","订单收货地址快照无法读取，请先核对订单");
        }
    }

    private String providerOrderId(long merchantId,long packageId,String carrier,String requestKey) {
        return "FH"+Long.toString(merchantId,36)+"-"+Long.toString(packageId,36)+"-"+carrier+"-"+sha256(requestKey).substring(0,8);
    }

    private String writeJson(Object value) {
        try{return json.writeValueAsString(value);}
        catch(Exception ex){throw new IllegalStateException("物流请求快照序列化失败",ex);}
    }

    private Map<String,Object> readMap(String value) {
        try{return json.readValue(value,new TypeReference<Map<String,Object>>(){});}
        catch(Exception ex){throw new IllegalStateException("物流请求快照无法解析",ex);}
    }

    private static String text(Map<String,Object> map,String key) {
        Object value=map==null?null:map.get(key);
        return value==null?"":String.valueOf(value);
    }

    private static String normalizeCarrier(String code) {
        if(code==null||code.isBlank())bad("PACKAGE_CARRIER_REQUIRED","请选择快递公司");
        try{return Kuaidi100LogisticsHttpClient.toKuaidi100Code(code.trim());}
        catch(IllegalArgumentException ex){bad("PACKAGE_CARRIER_INVALID","快递公司编码无效");return null;}
    }

    private static void validate(CreateLabelCommand c) {
        if(c==null||c.requestKey()==null||!c.requestKey().matches("[A-Za-z0-9_-]{16,36}")
                ||(c.weight()!=null&&(c.weight().compareTo(BigDecimal.ZERO)<=0
                    ||c.weight().compareTo(new BigDecimal("1000"))>0||c.weight().scale()>3))
                ||(c.cargo()!=null&&c.cargo().length()>96)||(c.remark()!=null&&c.remark().length()>255))
            throw BusinessException.badRequest("KUAIDI100_LABEL_COMMAND_INVALID","包裹电子面单申请参数无效");
    }

    private static void put(Map<String,Object> map,String key,String value) {
        if(StringUtils.hasText(value))map.put(key,value.trim());
    }

    private static String trim(String value){return value==null?"":value.trim();}
    private static String trimToNull(String value){return value==null||value.isBlank()?null:value.trim();}
    private static String sanitize(String value){
        if(value==null)return null;
        String safe=value.replaceAll("[\\r\\n\\t]+"," ").trim();
        return safe.length()>200?safe.substring(0,200):safe;
    }
    private static String sha256(String value) {
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8)));}
        catch(Exception ex){throw new IllegalStateException(ex);}
    }
    private static boolean isHttps(String value) {
        try {
            java.net.URI uri=java.net.URI.create(value);
            return "https".equalsIgnoreCase(uri.getScheme())&&StringUtils.hasText(uri.getHost())
                    &&"api.kuaidi100.com".equalsIgnoreCase(uri.getHost());
        } catch(Exception ex){return false;}
    }
    private static void bad(String code,String message){throw BusinessException.badRequest(code,message);}

    private record PackageScope(long fulfillmentId,long packageId,long orderId,long warehouseId,String orderNo,
            String packageNo,String packageStatus,String fulfillmentStatus,String selectionMode,String carrierCode,
            Long accountId,BigDecimal packageWeight,String recipientName,String recipientPhone,String addressSnapshot) {}
    private record Prepared(long labelOrderId,long fulfillmentId,long packageId,long orderId,String orderNo,long warehouseId,
            BigDecimal packageWeight,String recipientName,String recipientPhone,String addressSnapshot,
            Kuaidi100AccountService.SenderProfile sender,Kuaidi100AccountService.ResolvedPolicy policy,
            Map<String,String> credentials,String providerOrderId,Long existingWaybillId) {
        static Prepared existing(long id){return new Prepared(0,0,0,0,"",0,null,"","",null,null,null,Map.of(),"",id);}
    }
    private record ReconcileRow(long id,String providerOrderNo,String carrierCode,long accountId,String status,
            String requestPayloadCiphertext,String labelUrl,String trackingNo,String printType,LocalDateTime createdAt) {}
    private record CancelContext(long id,String provider,String providerOrderNo,long accountId,String carrierOrderNo,
            String carrierCode,String trackingNo,String status,String cancelStatus,String printStatus,String taskId) {}
    private record PrintContext(String provider,String waybillStatus,String taskId,String printStatus,
            String packageStatus,String printType,String siid) {}
    private record PrintConfirmContext(String provider,String waybillStatus,String labelOrderStatus,String labelUrl,
            String printStatus,String printType,boolean supportsLabelTemplate) {}
    private record ShipWaybill(long id,String provider,String carrierCode,String trackingNo,String labelOrderStatus,
            String labelUrl,String printStatus,String cancelStatus,String printType) {}
    private record TrackInput(long waybillId,String carrierCode,String trackingNo,String recipientPhone,String syncKey) {
        TrackInput withKey(String key){return new TrackInput(waybillId,carrierCode,trackingNo,recipientPhone,key);}
    }

    public record CarrierCommand(String selectionMode,String carrierCode,Long accountId) {}
    public record CreateLabelCommand(String requestKey,BigDecimal weight,String cargo,String remark) {}
    public record CarrierOption(String carrierCode,String carrierName,long accountId,String accountName,
            int priorityNo,boolean autoSelect,boolean enabled,String printType,String expType,BigDecimal defaultWeight) {}
    public record WaybillView(long id,String provider,String carrierCode,String carrierName,String trackingNo,String labelUrl,
            String labelOrderStatus,String printStatus,String cancelStatus,String providerTaskId,String providerErrorMessage,
            String printType,boolean supportsLabelTemplate,boolean supportsCancel,LocalDateTime createdAt,
            String syncStatus,List<Track> tracks,LocalDateTime trackAt) {}
    public record LabelAttempt(long id,String carrierCode,String status,String trackingNo,String labelUrl,
            String providerCode,String providerMessage,String printType,String printStatus,LocalDateTime createdAt,Long waybillId) {}
    public record PackageView(long fulfillmentId,long packageId,String packageNo,String orderNo,long warehouseId,
            String packageStatus,String fulfillmentStatus,String selectionMode,String carrierCode,Long accountId,
            List<CarrierOption> carrierOptions,WaybillView waybill,List<LabelAttempt> attempts,boolean canShip) {}
}
