package com.jiejie.fahuo.app.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.logistics.Kuaidi100CredentialCipher;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.system.service.OperationLogService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Service
public class Kuaidi100AccountService {
    private static final Set<String> PAY_TYPES = Set.of("SHIPPER", "CONSIGNEE", "MONTHLY", "THIRDPARTY");
    private static final Set<String> PRINT_TYPES = Set.of("NON", "IMAGE", "HTML", "CLOUD", "ORDERFIRST");
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final OperationLogService logs;
    private final Kuaidi100CredentialCipher cipher;
    private final ObjectMapper json;

    public Kuaidi100AccountService(JdbcTemplate jdbc, PlatformTransactionManager manager,
            OperationLogService logs, Kuaidi100CredentialCipher cipher, ObjectMapper json) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(manager);
        this.logs = logs;
        this.cipher = cipher;
        this.json = json == null ? new ObjectMapper() : json;
    }

    public List<Carrier> carriers() {
        List<Carrier> base = jdbc.query("""
                SELECT carrier_code,carrier_name,supports_cod,supports_pay_on_delivery,
                       supports_insurance,supports_cancel,supports_child_waybill,supports_return_receipt,
                       supports_label_template
                FROM logistics_carrier WHERE status=1 ORDER BY sort_order,carrier_code
                """, (r,n) -> new Carrier(r.getString(1),r.getString(2),r.getBoolean(3),r.getBoolean(4),
                r.getBoolean(5),r.getBoolean(6),r.getBoolean(7),r.getBoolean(8),r.getBoolean(9),List.of(),List.of()));
        Map<String,List<String>> products = new LinkedHashMap<>();
        for (CarrierProduct row : jdbc.query("""
                SELECT p.carrier_code,p.exp_type FROM logistics_carrier_product p
                JOIN logistics_carrier c ON c.carrier_code=p.carrier_code
                WHERE c.status=1 AND p.status=1 ORDER BY c.sort_order,p.sort_order,p.id
                """,(r,n)->new CarrierProduct(r.getString(1),r.getString(2)))) {
            products.computeIfAbsent(row.carrierCode(),ignored->new ArrayList<>()).add(row.expType());
        }
        Map<String,List<CredentialField>> fields = new LinkedHashMap<>();
        for (CredentialRule row : jdbc.query("""
                SELECT f.carrier_code,f.field_code,f.field_label,f.is_required,f.default_value,f.sort_order
                FROM logistics_carrier_credential_field f
                JOIN logistics_carrier c ON c.carrier_code=f.carrier_code
                WHERE c.status=1 ORDER BY c.sort_order,f.sort_order,f.field_code
                """,(r,n)->new CredentialRule(r.getString(1),r.getString(2),r.getString(3),
                r.getBoolean(4),r.getString(5),r.getInt(6)))) {
            fields.computeIfAbsent(row.carrierCode(),ignored->new ArrayList<>()).add(
                    new CredentialField(row.fieldCode(),row.fieldLabel(),row.required(),row.defaultValue(),row.sortOrder()));
        }
        return base.stream().map(c->new Carrier(c.carrierCode(),c.carrierName(),c.supportsCod(),
                c.supportsPayOnDelivery(),c.supportsInsurance(),c.supportsCancel(),c.supportsChildWaybill(),
                c.supportsReturnReceipt(),c.supportsLabelTemplate(),products.getOrDefault(c.carrierCode(),List.of()),
                fields.getOrDefault(c.carrierCode(),List.of()))).toList();
    }

    public boolean supportsLabelTemplate(String carrierCode) {
        Integer value=jdbc.query("SELECT supports_label_template FROM logistics_carrier WHERE carrier_code=? AND status=1",
                r->r.next()?r.getInt(1):null,carrierCode);
        return Integer.valueOf(1).equals(value);
    }

    public List<AccountView> accounts(long merchantId, Long warehouseId) {
        if (warehouseId == null || warehouseId < 1) bad("KUAIDI100_WAREHOUSE_REQUIRED","请选择仓库");
        return jdbc.query("""
                SELECT a.id,a.warehouse_id,a.carrier_code,c.carrier_name,a.account_name,a.enabled,
                       (a.credentials_ciphertext IS NOT NULL AND a.credentials_ciphertext<>'') AS credential_configured,
                       a.created_at,a.updated_at
                FROM logistics_carrier_account a
                JOIN logistics_carrier c ON c.carrier_code=a.carrier_code
                WHERE a.merchant_id=? AND a.warehouse_id=?
                ORDER BY a.enabled DESC,c.sort_order,a.id
                """, (r,n) -> new AccountView(r.getLong(1),r.getLong(2),r.getString(3),r.getString(4),
                r.getString(5),r.getBoolean(6),r.getBoolean(7),
                r.getObject(8,LocalDateTime.class),r.getObject(9,LocalDateTime.class)),merchantId,warehouseId);
    }

    public AccountView saveAccount(long merchantId, long actor, AccountCommand command) {
        if (command == null || command.warehouseId() == null || command.warehouseId() < 1
                || command.carrierCode() == null || !command.carrierCode().matches("[a-z0-9]{2,24}")
                || command.accountName() == null || command.accountName().isBlank()
                || command.accountName().trim().length() > 96
                || command.enabled() == null) {
            bad("KUAIDI100_ACCOUNT_INVALID","快递账号参数无效");
        }
        if (!cipher.configured()) bad("KUAIDI100_CIPHER_NOT_CONFIGURED","服务器尚未配置快递账号加密密钥");
        Map<String,String> incoming = credentials(command.credentials());
        return tx.execute(status -> {
            requireWarehouse(merchantId,command.warehouseId());
            requireCarrier(command.carrierCode());
            Map<String,String> merged = new LinkedHashMap<>();
            if (command.id() != null) {
                AccountSecret old = jdbc.query("""
                        SELECT warehouse_id,carrier_code,credentials_ciphertext
                        FROM logistics_carrier_account WHERE merchant_id=? AND id=? FOR UPDATE
                        """,r->r.next()?new AccountSecret(r.getLong(1),r.getString(2),r.getString(3)):null,
                        merchantId,command.id());
                if (old == null) missingAccount();
                if (old.warehouseId()!=command.warehouseId() || !old.carrierCode().equals(command.carrierCode()))
                    bad("KUAIDI100_ACCOUNT_SCOPE","不允许跨仓库或跨快递公司修改账号");
                merged.putAll(decrypt(old.ciphertext()));
            }
            incoming.forEach((k,v)->{if(StringUtils.hasText(v))merged.put(k,v.trim());});
            validateRequiredCredentialFields(command.carrierCode(),merged);
            for (Map.Entry<String,String> entry:merged.entrySet()) {
                if (entry.getValue()!=null && entry.getValue().length()>256) bad("KUAIDI100_CREDENTIAL_INVALID","快递账号凭证字段过长");
            }
            final String encrypted = encrypt(merged);
            long id;
            if (command.id()==null) {
                jdbc.update("""
                        INSERT INTO logistics_carrier_account
                        (merchant_id,warehouse_id,carrier_code,account_name,credentials_ciphertext,enabled,created_by,updated_by)
                        VALUES(?,?,?,?,?,?,?,?)
                        """,merchantId,command.warehouseId(),command.carrierCode(),command.accountName().trim(),
                        encrypted,command.enabled()?1:0,actor,actor);
                id = Objects.requireNonNull(jdbc.queryForObject("SELECT LAST_INSERT_ID()",Long.class));
            } else {
                jdbc.update("""
                        UPDATE logistics_carrier_account
                        SET account_name=?,credentials_ciphertext=?,enabled=?,updated_by=?
                        WHERE merchant_id=? AND id=?
                        """,command.accountName().trim(),encrypted,command.enabled()?1:0,actor,merchantId,command.id());
                id = command.id();
                if (!command.enabled()) {
                    jdbc.update("UPDATE warehouse_logistics_policy SET enabled=0,updated_by=? WHERE merchant_id=? AND account_id=?",
                            actor,merchantId,id);
                }
            }
            logs.record(merchantId,actor,"LOGISTICS","SAVE_CARRIER_ACCOUNT","CARRIER_ACCOUNT",id,
                    "保存快递100网点账号（凭证加密存储）",null,null);
            return account(merchantId,id);
        });
    }

    public void disableAccount(long merchantId,long accountId,long actor) {
        tx.executeWithoutResult(status -> {
            int changed=jdbc.update("""
                    UPDATE logistics_carrier_account SET enabled=0,updated_by=?
                    WHERE merchant_id=? AND id=?
                    """,actor,merchantId,accountId);
            if(changed!=1) missingAccount();
            jdbc.update("UPDATE warehouse_logistics_policy SET enabled=0,updated_by=? WHERE merchant_id=? AND account_id=?",
                    actor,merchantId,accountId);
            logs.record(merchantId,actor,"LOGISTICS","DISABLE_CARRIER_ACCOUNT","CARRIER_ACCOUNT",accountId,
                    "停用快递100网点账号及关联策略",null,null);
        });
    }

    public SenderProfile sender(long merchantId,long warehouseId) {
        if(warehouseId<1) bad("KUAIDI100_WAREHOUSE_REQUIRED","请选择仓库");
        return jdbc.query("""
                SELECT warehouse_id,sender_name,sender_mobile,sender_company,province,city,district,detail_address,updated_at
                FROM warehouse_sender_profile WHERE merchant_id=? AND warehouse_id=?
                """,r->r.next()?new SenderProfile(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),
                r.getString(5),r.getString(6),r.getString(7),r.getString(8),r.getObject(9,LocalDateTime.class)):null,
                merchantId,warehouseId);
    }

    public SenderProfile saveSender(long merchantId,long actor,SenderCommand c) {
        if(c==null||c.warehouseId()==null||c.warehouseId()<1||blank(c.senderName(),64)
                ||c.senderMobile()==null||!c.senderMobile().replaceAll("[^0-9]","").matches("[0-9]{7,20}")
                ||(c.senderCompany()!=null&&c.senderCompany().length()>128)
                ||blank(c.province(),64)||blank(c.city(),64)||blank(c.district(),64)||blank(c.detailAddress(),255)) {
            bad("KUAIDI100_SENDER_INVALID","仓库寄件人姓名、电话及完整地址必须填写");
        }
        return tx.execute(status -> {
            requireWarehouse(merchantId,c.warehouseId());
            jdbc.update("""
                    INSERT INTO warehouse_sender_profile
                    (merchant_id,warehouse_id,sender_name,sender_mobile,sender_company,province,city,district,detail_address,updated_by)
                    VALUES(?,?,?,?,?,?,?,?,?,?)
                    ON DUPLICATE KEY UPDATE sender_name=VALUES(sender_name),sender_mobile=VALUES(sender_mobile),
                    sender_company=VALUES(sender_company),province=VALUES(province),city=VALUES(city),
                    district=VALUES(district),detail_address=VALUES(detail_address),updated_by=VALUES(updated_by)
                    """,merchantId,c.warehouseId(),c.senderName().trim(),c.senderMobile().replaceAll("[^0-9]",""),
                    trimToNull(c.senderCompany()),c.province().trim(),c.city().trim(),c.district().trim(),
                    c.detailAddress().trim(),actor);
            logs.record(merchantId,actor,"LOGISTICS","SAVE_SENDER_PROFILE","WAREHOUSE",c.warehouseId(),
                    "更新仓库电子面单寄件人资料",null,null);
            return sender(merchantId,c.warehouseId());
        });
    }

    public List<PolicyView> policies(long merchantId,long warehouseId) {
        if(warehouseId<1) bad("KUAIDI100_WAREHOUSE_REQUIRED","请选择仓库");
        return jdbc.query("""
                SELECT p.id,p.warehouse_id,p.carrier_code,c.carrier_name,p.account_id,a.account_name,
                       p.priority_no,p.auto_select,p.enabled,p.pay_type,p.exp_type,p.print_type,
                       p.template_id,p.child_template_id,p.back_template_id,p.printer_siid,
                       p.default_cargo,p.default_weight,p.updated_at
                FROM warehouse_logistics_policy p
                JOIN logistics_carrier c ON c.carrier_code=p.carrier_code
                JOIN logistics_carrier_account a ON a.merchant_id=p.merchant_id AND a.id=p.account_id
                WHERE p.merchant_id=? AND p.warehouse_id=?
                ORDER BY p.priority_no,p.id
                """,(r,n)->new PolicyView(r.getLong(1),r.getLong(2),r.getString(3),r.getString(4),
                r.getLong(5),r.getString(6),r.getInt(7),r.getBoolean(8),r.getBoolean(9),
                r.getString(10),r.getString(11),r.getString(12),r.getString(13),r.getString(14),
                r.getString(15),r.getString(16),r.getString(17),r.getBigDecimal(18),r.getObject(19,LocalDateTime.class)),
                merchantId,warehouseId);
    }

    public List<PolicyView> savePolicies(long merchantId,long actor,long warehouseId,List<PolicyCommand> commands) {
        if(commands==null||commands.isEmpty()||commands.size()>20) bad("KUAIDI100_POLICY_INVALID","每个仓库至少配置1条、最多20条快递策略");
        Set<String> carriers=new HashSet<>();Set<Integer> priorities=new HashSet<>();
        for(PolicyCommand c:commands) {
            if(c==null||c.accountId()==null||c.accountId()<1||c.carrierCode()==null
                    ||!carriers.add(c.carrierCode())||c.priorityNo()==null||c.priorityNo()<1||c.priorityNo()>99
                    ||!priorities.add(c.priorityNo())||c.autoSelect()==null||c.enabled()==null
                    ||c.payType()==null||!PAY_TYPES.contains(c.payType())
                    ||c.printType()==null||!PRINT_TYPES.contains(c.printType())
                    ||blank(c.defaultCargo(),96)||(c.expType()!=null&&c.expType().length()>96)
                    ||(c.templateId()!=null&&c.templateId().length()>96)
                    ||(c.childTemplateId()!=null&&c.childTemplateId().length()>96)
                    ||(c.backTemplateId()!=null&&c.backTemplateId().length()>96)
                    ||(c.printerSiid()!=null&&c.printerSiid().length()>96)
                    ||(c.defaultWeight()!=null&&c.defaultWeight().compareTo(BigDecimal.ZERO)<=0)) {
                bad("KUAIDI100_POLICY_INVALID","快递优先级、账号、付款方式或打印参数无效");
            }
            if(c.enabled() && Set.of("CLOUD","ORDERFIRST").contains(c.printType()) && !StringUtils.hasText(c.printerSiid()))
                bad("KUAIDI100_SIID_REQUIRED","云打印或先下单后打印模式必须配置打印设备SIID");
        }
        return tx.execute(status -> {
            // Replacing one warehouse's courier policy set is a warehouse-scoped config write.
            // Keep it exclusive for that warehouse only; ordinary order flows use FOR SHARE.
            var lockedWarehouse=WarehouseStockLocks.warehouseExclusive(jdbc,merchantId,warehouseId);
            if(lockedWarehouse==null)throw BusinessException.notFound("WAREHOUSE_NOT_FOUND","仓库不存在");
            if(lockedWarehouse.status()!=1)bad("WAREHOUSE_DISABLED","仓库已停用，不能配置快递账号");
            for(PolicyCommand c:commands) {
                Long valid=jdbc.query("""
                        SELECT id FROM logistics_carrier_account
                        WHERE merchant_id=? AND id=? AND warehouse_id=? AND carrier_code=? AND enabled=1
                        """,r->r.next()?r.getLong(1):null,merchantId,c.accountId(),warehouseId,c.carrierCode());
                if(valid==null) bad("KUAIDI100_POLICY_ACCOUNT_INVALID","策略绑定的账号不存在、已停用或与仓库/快递公司不匹配");
                requireCarrier(c.carrierCode());
                if(!supportsLabelTemplate(c.carrierCode())&&!"NON".equals(c.printType()))
                    bad("KUAIDI100_PROVIDER_PRINT_ONLY","该快递公司由网点打印且不返回面单模板，打印模式只能设置为NON");
            }
            jdbc.update("DELETE FROM warehouse_logistics_policy WHERE merchant_id=? AND warehouse_id=?",merchantId,warehouseId);
            for(PolicyCommand c:commands) {
                jdbc.update("""
                        INSERT INTO warehouse_logistics_policy
                        (merchant_id,warehouse_id,carrier_code,account_id,priority_no,auto_select,enabled,pay_type,exp_type,
                         print_type,template_id,child_template_id,back_template_id,printer_siid,default_cargo,default_weight,updated_by)
                        VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """,merchantId,warehouseId,c.carrierCode(),c.accountId(),c.priorityNo(),c.autoSelect()?1:0,
                        c.enabled()?1:0,c.payType(),trimToNull(c.expType()),c.printType(),trimToNull(c.templateId()),
                        trimToNull(c.childTemplateId()),trimToNull(c.backTemplateId()),trimToNull(c.printerSiid()),
                        c.defaultCargo().trim(),c.defaultWeight(),actor);
            }
            logs.record(merchantId,actor,"LOGISTICS","SAVE_WAREHOUSE_POLICY","WAREHOUSE",warehouseId,
                    "更新仓库快递优先级及产品/打印策略",null,null);
            return policies(merchantId,warehouseId);
        });
    }

    public List<ResolvedPolicy> resolvePolicies(long merchantId,long warehouseId,String requestedCarrier) {
        String carrier = requestedCarrier==null||requestedCarrier.isBlank()?null:requestedCarrier.trim().toLowerCase(Locale.ROOT);
        if(carrier!=null) requireCarrier(carrier);
        String sql = """
                SELECT p.id,p.carrier_code,p.account_id,p.priority_no,p.pay_type,p.exp_type,p.print_type,
                       p.template_id,p.child_template_id,p.back_template_id,p.printer_siid,p.default_cargo,p.default_weight,
                       a.credentials_ciphertext,a.account_name
                FROM warehouse_logistics_policy p
                JOIN logistics_carrier_account a ON a.merchant_id=p.merchant_id AND a.id=p.account_id
                WHERE p.merchant_id=? AND p.warehouse_id=? AND p.enabled=1 AND a.enabled=1
                """ + (carrier==null?" AND p.auto_select=1 ":" AND p.carrier_code=? ") + " ORDER BY p.priority_no,p.id";
        List<Object> args=new ArrayList<>(List.of(merchantId,warehouseId));
        if(carrier!=null) args.add(carrier);
        return jdbc.query(sql,(r,n)->new ResolvedPolicy(r.getLong(1),r.getString(2),r.getLong(3),r.getInt(4),
                r.getString(5),r.getString(6),r.getString(7),r.getString(8),r.getString(9),r.getString(10),
                r.getString(11),r.getString(12),r.getBigDecimal(13),decrypt(r.getString(14)),r.getString(15)),args.toArray());
    }

    public void validateCredentials(String carrierCode,Map<String,String> credentials) {
        if(carrierCode==null||carrierCode.isBlank())bad("KUAIDI100_CARRIER_REQUIRED","请选择快递公司");
        Map<String,String> copy=new LinkedHashMap<>();
        if(credentials!=null)copy.putAll(credentials);
        validateRequiredCredentialFields(carrierCode,copy);
    }

    private void validateRequiredCredentialFields(String carrierCode,Map<String,String> values) {
        List<CredentialRule> rules=jdbc.query("""
                SELECT carrier_code,field_code,field_label,is_required,default_value,sort_order
                FROM logistics_carrier_credential_field WHERE carrier_code=? ORDER BY sort_order,field_code
                """,(r,n)->new CredentialRule(r.getString(1),r.getString(2),r.getString(3),
                r.getBoolean(4),r.getString(5),r.getInt(6)),carrierCode);
        if(rules.isEmpty())bad("KUAIDI100_CREDENTIAL_SCHEMA_MISSING","该快递公司缺少账号参数字典，请先更新承运商字典");
        for(CredentialRule rule:rules) {
            String value=values.get(rule.fieldCode());
            if(!StringUtils.hasText(value)&&StringUtils.hasText(rule.defaultValue())) {
                value=rule.defaultValue();
                values.put(rule.fieldCode(),value);
            }
            if(rule.required()&&!StringUtils.hasText(value))
                bad("KUAIDI100_CREDENTIAL_FIELD_REQUIRED","请填写"+rule.fieldLabel()+"（"+rule.fieldCode()+"）");
            if(StringUtils.hasText(value)&&value.length()>256)
                bad("KUAIDI100_CREDENTIAL_INVALID",rule.fieldLabel()+"长度不能超过256个字符");
        }
    }

    public Map<String,String> credentialsForAccount(long merchantId,long accountId) {
        String ciphertext=jdbc.query("""
                SELECT credentials_ciphertext FROM logistics_carrier_account
                WHERE merchant_id=? AND id=?
                """,r->r.next()?r.getString(1):null,merchantId,accountId);
        if(ciphertext==null) missingAccount();
        return decrypt(ciphertext);
    }

    public AccountView account(long merchantId,long id) {
        AccountView row=jdbc.query("""
                SELECT a.id,a.warehouse_id,a.carrier_code,c.carrier_name,a.account_name,a.enabled,
                       (a.credentials_ciphertext IS NOT NULL AND a.credentials_ciphertext<>'') AS credential_configured,
                       a.created_at,a.updated_at
                FROM logistics_carrier_account a JOIN logistics_carrier c ON c.carrier_code=a.carrier_code
                WHERE a.merchant_id=? AND a.id=?
                """,r->r.next()?new AccountView(r.getLong(1),r.getLong(2),r.getString(3),r.getString(4),
                r.getString(5),r.getBoolean(6),r.getBoolean(7),r.getObject(8,LocalDateTime.class),
                r.getObject(9,LocalDateTime.class)):null,merchantId,id);
        if(row==null) missingAccount();
        return row;
    }

    private Map<String,String> credentials(CredentialsCommand c) {
        Map<String,String> map=new LinkedHashMap<>();
        if(c==null)return map;
        put(map,"partnerId",c.partnerId());put(map,"partnerKey",c.partnerKey());
        put(map,"partnerSecret",c.partnerSecret());put(map,"partnerName",c.partnerName());
        put(map,"net",c.net());put(map,"tbNet",c.tbNet());put(map,"code",c.code());put(map,"checkMan",c.checkMan());
        return map;
    }

    private Map<String,String> decrypt(String ciphertext) {
        try {
            return json.readValue(cipher.decrypt(ciphertext),new TypeReference<Map<String,String>>(){});
        } catch(Exception ex) {
            throw new IllegalStateException("快递网点账号密文无法读取，请核对加密密钥配置",ex);
        }
    }

    private String encrypt(Map<String,String> value) {
        try { return cipher.encrypt(json.writeValueAsString(value)); }
        catch(Exception ex) { throw new IllegalStateException("快递账号凭证序列化失败",ex); }
    }

    private void requireWarehouse(long merchantId,long warehouseId) {
        Integer active=jdbc.query("SELECT status FROM warehouse WHERE merchant_id=? AND id=?",
                r->r.next()?r.getInt(1):null,merchantId,warehouseId);
        if(active==null) throw BusinessException.notFound("WAREHOUSE_NOT_FOUND","仓库不存在");
        if(active!=1) bad("WAREHOUSE_DISABLED","仓库已停用，不能配置快递账号");
    }

    private void requireCarrier(String carrierCode) {
        Integer active=jdbc.query("SELECT status FROM logistics_carrier WHERE carrier_code=?",
                r->r.next()?r.getInt(1):null,carrierCode);
        if(active==null||active!=1) bad("KUAIDI100_CARRIER_UNSUPPORTED","快递100承运商字典不存在或已停用");
    }

    private static void put(Map<String,String> map,String key,String value) {
        if(StringUtils.hasText(value))map.put(key,value.trim());
    }
    private static boolean blank(String value,int max) { return value==null||value.isBlank()||value.trim().length()>max; }
    private static String trimToNull(String value) { return value==null||value.isBlank()?null:value.trim(); }
    private void bad(String code,String message) { throw BusinessException.badRequest(code,message); }
    private void missingAccount() { throw BusinessException.notFound("KUAIDI100_ACCOUNT_NOT_FOUND","快递网点账号不存在"); }

    public record Carrier(String carrierCode,String carrierName,boolean supportsCod,boolean supportsPayOnDelivery,
            boolean supportsInsurance,boolean supportsCancel,boolean supportsChildWaybill,boolean supportsReturnReceipt,
            boolean supportsLabelTemplate,List<String> productTypes,List<CredentialField> credentialFields) {}
    public record CredentialField(String fieldCode,String fieldLabel,boolean required,String defaultValue,int sortOrder) {}
    private record CarrierProduct(String carrierCode,String expType) {}
    private record CredentialRule(String carrierCode,String fieldCode,String fieldLabel,boolean required,
            String defaultValue,int sortOrder) {}
    public record CredentialsCommand(String partnerId,String partnerKey,String partnerSecret,String partnerName,
            String net,String tbNet,String code,String checkMan) {}
    public record AccountCommand(Long id,Long warehouseId,String carrierCode,String accountName,Boolean enabled,
            CredentialsCommand credentials) {}
    public record AccountView(long id,long warehouseId,String carrierCode,String carrierName,String accountName,
            boolean enabled,boolean credentialConfigured,LocalDateTime createdAt,LocalDateTime updatedAt) {}
    public record SenderCommand(Long warehouseId,String senderName,String senderMobile,String senderCompany,
            String province,String city,String district,String detailAddress) {}
    public record SenderProfile(long warehouseId,String senderName,String senderMobile,String senderCompany,
            String province,String city,String district,String detailAddress,LocalDateTime updatedAt) {}
    public record PolicyCommand(Long accountId,String carrierCode,Integer priorityNo,Boolean autoSelect,Boolean enabled,
            String payType,String expType,String printType,String templateId,String childTemplateId,String backTemplateId,
            String printerSiid,String defaultCargo,BigDecimal defaultWeight) {}
    public record PolicyView(long id,long warehouseId,String carrierCode,String carrierName,long accountId,String accountName,
            int priorityNo,boolean autoSelect,boolean enabled,String payType,String expType,String printType,String templateId,
            String childTemplateId,String backTemplateId,String printerSiid,String defaultCargo,BigDecimal defaultWeight,
            LocalDateTime updatedAt) {}
    public record ResolvedPolicy(long policyId,String carrierCode,long accountId,int priorityNo,String payType,String expType,
            String printType,String templateId,String childTemplateId,String backTemplateId,String printerSiid,String defaultCargo,
            BigDecimal defaultWeight,Map<String,String> credentials,String accountName) {}
    private record AccountSecret(long warehouseId,String carrierCode,String ciphertext) {}
}
