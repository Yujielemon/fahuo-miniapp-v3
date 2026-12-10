package com.jiejie.fahuo.app.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.logistics.Kuaidi100ElectronicWaybillClient;
import com.jiejie.fahuo.app.logistics.Kuaidi100ValueAddedClient;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * V49: Kuaidi100 custom print — packing list (发货单).
 *
 * <p>Doc: https://api.kuaidi100.com/document/zi-ding-yi-da-yin-jie-kou-wen-dang
 * (method=custom on https://api.kuaidi100.com/label/order; reprint is
 * method=printOld within 2 days, up to 10 times; print status callback
 * carries taskId + status 200 success / 201 failure, sign=MD5(param+salt)).
 *
 * <p>The template placeholders the merchant must create in the Kuaidi100
 * backend ("打印模板 V2") are exactly the customParam keys sent here:
 * orderNo, recipientName, recipientPhone, recipientAddress, itemLines,
 * totalAmount, trackingNo, carrierName. Invoice printing is NOT done: the
 * order model has no tax number / invoice fields.
 */
@Service
public class Kuaidi100CustomPrintService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Kuaidi100ValueAddedClient client;
    private final ObjectMapper json;
    private final String tempid;
    private final String printType;
    private final String siid;
    private final String labelCallbackUrl;
    private final String callbackSalt;

    public Kuaidi100CustomPrintService(JdbcTemplate jdbc, PlatformTransactionManager manager,
            Kuaidi100ValueAddedClient client, ObjectMapper json,
            @Value("${fahuo.logistics.kuaidi100.custom-print-tempid:}") String tempid,
            @Value("${fahuo.logistics.kuaidi100.custom-print-type:IMAGE}") String printType,
            @Value("${fahuo.logistics.kuaidi100.custom-print-siid:}") String siid,
            @Value("${fahuo.logistics.kuaidi100.label-callback-url:}") String labelCallbackUrl,
            @Value("${fahuo.logistics.kuaidi100.salt:}") String callbackSalt) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(manager);
        this.client = client;
        this.json = json == null ? new ObjectMapper() : json;
        this.tempid = tempid == null ? "" : tempid.trim();
        this.printType = printType == null || printType.isBlank() ? "IMAGE" : printType.trim().toUpperCase();
        this.siid = siid == null ? "" : siid.trim();
        this.labelCallbackUrl = labelCallbackUrl == null ? "" : labelCallbackUrl.trim();
        this.callbackSalt = callbackSalt == null ? "" : callbackSalt.trim();
    }

    public PrintView printPackingList(long merchantId, long actor, long waybillId) {
        if (!StringUtils.hasText(tempid)) {
            throw BusinessException.conflict("KUAIDI100_CUSTOM_PRINT_TEMPLATE_MISSING",
                    "未配置自定义打印模板 ID（fahuo.logistics.kuaidi100.custom-print-tempid），请先在快递100后台创建发货单模板并配置");
        }
        if (!List.of("IMAGE", "HTML", "CLOUD").contains(printType)) {
            throw BusinessException.conflict("KUAIDI100_CUSTOM_PRINT_TYPE_INVALID", "自定义打印类型配置无效");
        }
        if ("CLOUD".equals(printType) && !StringUtils.hasText(siid)) {
            throw BusinessException.conflict("KUAIDI100_CUSTOM_PRINT_SIID_REQUIRED",
                    "云打印模式必须配置打印设备 SIID（fahuo.logistics.kuaidi100.custom-print-siid）");
        }
        if (client == null || !client.enabled()) {
            throw BusinessException.conflict("KUAIDI100_VALUE_ADDED_DISABLED",
                    "快递100增值接口未启用或缺少企业版 Key");
        }
        PackingContext context = loadContext(merchantId, waybillId);
        Map<String, Object> customParam = new LinkedHashMap<>();
        customParam.put("orderNo", context.orderNo());
        customParam.put("recipientName", context.recipientName());
        customParam.put("recipientPhone", context.recipientPhone());
        customParam.put("recipientAddress", context.recipientAddress());
        customParam.put("itemLines", context.itemLines());
        customParam.put("totalAmount", context.totalAmount() == null ? "" : context.totalAmount().toPlainString());
        customParam.put("trackingNo", context.trackingNo());
        customParam.put("carrierName", context.carrierName());
        Map<String, Object> param = new LinkedHashMap<>();
        // The custom-print doc's parameter table spells it "tempid"; the
        // label/order family (and both official SDKs) use "tempId". Send
        // tempId, matching the SDKs and the electronic-waybill order call.
        param.put("tempId", tempid);
        param.put("printType", printType);
        if ("CLOUD".equals(printType)) param.put("siid", siid);
        param.put("direction", "0");
        if (StringUtils.hasText(labelCallbackUrl) && StringUtils.hasText(callbackSalt)) {
            param.put("callBackUrl", labelCallbackUrl);
        }
        param.put("customParam", customParam);
        Kuaidi100ValueAddedClient.CustomPrintResult result;
        try {
            result = client.customPrint(param);
        } catch (Kuaidi100ElectronicWaybillClient.ProviderRejectedException rejected) {
            throw BusinessException.conflict("KUAIDI100_CUSTOM_PRINT_REJECTED",
                    "快递100拒绝自定义打印：" + rejected.getMessage());
        } catch (RuntimeException ex) {
            throw BusinessException.conflict("KUAIDI100_CUSTOM_PRINT_UNKNOWN",
                    "自定义打印结果未知，请先到快递100核对");
        }
        String customParamJson = writeJson(customParam);
        Long id = tx.execute(status -> {
            jdbc.update("""
                    INSERT INTO kuaidi100_custom_print_job
                    (merchant_id,waybill_id,order_no,print_type,template_id,provider_task_id,label_url,
                     status,provider_code,custom_param_json,created_by)
                    VALUES(?,?,?,?,?,?,?,'REQUESTED','200',CAST(? AS JSON),?)
                    """, merchantId, waybillId, context.orderNo(), printType, tempid,
                    result.taskId(), result.labelUrl(), customParamJson, actor);
            return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        });
        return get(merchantId, id);
    }

    public PrintView reprint(long merchantId, long actor, long printJobId) {
        PrintView job = get(merchantId, printJobId);
        if (!StringUtils.hasText(job.providerTaskId())) {
            throw BusinessException.conflict("KUAIDI100_CUSTOM_PRINT_NO_TASK", "该打印任务没有快递100任务编号，无法复打");
        }
        if (job.createdAt() != null && job.createdAt().isBefore(LocalDateTime.now().minusDays(2))) {
            throw BusinessException.conflict("KUAIDI100_CUSTOM_PRINT_REPRINT_EXPIRED",
                    "自定义打印任务提交超过 2 天，不支持复打");
        }
        if (client == null || !client.enabled()) {
            throw BusinessException.conflict("KUAIDI100_VALUE_ADDED_DISABLED",
                    "快递100增值接口未启用或缺少企业版 Key");
        }
        try {
            client.printOld(job.providerTaskId(), siid);
        } catch (Kuaidi100ElectronicWaybillClient.ProviderRejectedException rejected) {
            throw BusinessException.conflict("KUAIDI100_CUSTOM_PRINT_REJECTED",
                    "快递100拒绝自定义打印复打：" + rejected.getMessage());
        } catch (RuntimeException ex) {
            throw BusinessException.conflict("KUAIDI100_CUSTOM_PRINT_UNKNOWN",
                    "自定义打印复打结果未知，请先到快递100核对");
        }
        tx.executeWithoutResult(status -> jdbc.update("""
                UPDATE kuaidi100_custom_print_job SET status='REQUESTED',provider_message='已提交复打，等待打印回调'
                WHERE merchant_id=? AND id=?
                """, merchantId, printJobId));
        return get(merchantId, printJobId);
    }

    /**
     * Applies a custom-print status callback (taskId + status 200/201).
     * Returns false when no custom print job matches the provider task id.
     */
    public boolean applyPrintCallback(String taskId, String rawParam) {
        if (!StringUtils.hasText(taskId) || !StringUtils.hasText(rawParam)) return false;
        Map<String, Object> payload;
        try {
            payload = json.readValue(rawParam, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
        } catch (Exception ex) {
            return false;
        }
        String status = String.valueOf(payload.getOrDefault("status", ""));
        String mapped = "200".equals(status) ? "SUCCESS" : "201".equals(status) ? "FAILED" : "UNKNOWN";
        String message = payload.get("message") == null ? null : String.valueOf(payload.get("message"));
        return Boolean.TRUE.equals(tx.execute(txStatus -> {
            Long merchantId = jdbc.query("""
                    SELECT merchant_id FROM kuaidi100_custom_print_job WHERE provider_task_id=? LIMIT 1
                    """, r -> r.next() ? r.getLong(1) : null, taskId);
            if (merchantId == null) return false;
            int changed = jdbc.update("""
                    UPDATE kuaidi100_custom_print_job
                    SET status=?,provider_message=?
                    WHERE merchant_id=? AND provider_task_id=? AND status IN ('REQUESTED','UNKNOWN')
                    """, mapped, message == null || message.length() > 255 ? null : message, merchantId, taskId);
            return changed == 1;
        }));
    }

    public List<PrintView> list(long merchantId, long waybillId) {
        return jdbc.query("""
                SELECT id,waybill_id,order_no,print_type,template_id,provider_task_id,label_url,
                       status,provider_code,provider_message,created_at
                FROM kuaidi100_custom_print_job
                WHERE merchant_id=? AND waybill_id=? ORDER BY id DESC LIMIT 20
                """, (r, n) -> map(r), merchantId, waybillId);
    }

    private PrintView get(long merchantId, long id) {
        PrintView view = jdbc.query("""
                SELECT id,waybill_id,order_no,print_type,template_id,provider_task_id,label_url,
                       status,provider_code,provider_message,created_at
                FROM kuaidi100_custom_print_job WHERE merchant_id=? AND id=?
                """, (r, n) -> map(r), merchantId, id).stream().findFirst().orElse(null);
        if (view == null) throw BusinessException.notFound("KUAIDI100_CUSTOM_PRINT_NOT_FOUND", "自定义打印任务不存在");
        return view;
    }

    private PrintView map(java.sql.ResultSet r) throws java.sql.SQLException {
        return new PrintView(r.getLong(1), r.getLong(2), r.getString(3), r.getString(4),
                r.getString(5), r.getString(6), r.getString(7), r.getString(8), r.getString(9),
                r.getString(10), r.getObject(11, LocalDateTime.class));
    }

    private PackingContext loadContext(long merchantId, long waybillId) {
        ContextRow row = jdbc.query("""
                SELECT l.id,l.carrier_code,l.tracking_no,l.status,t.status,
                       o.id,o.order_no,o.recipient_name_snapshot,o.recipient_phone_snapshot,
                       CAST(o.address_snapshot AS CHAR),o.payable_amount
                FROM logistics_waybill l
                JOIN shipping_task t ON t.merchant_id=l.merchant_id AND t.id=l.task_id
                JOIN sales_order o ON o.merchant_id=t.merchant_id AND o.id=t.order_id
                WHERE l.merchant_id=? AND l.id=?
                """, r -> r.next() ? new ContextRow(r.getString(2), r.getString(3), r.getString(4),
                r.getString(5), r.getLong(6), r.getString(7), r.getString(8), r.getString(9),
                r.getString(10), r.getBigDecimal(11)) : null, merchantId, waybillId);
        if (row == null) throw BusinessException.notFound("LOGISTICS_NOT_FOUND", "物流运单不存在");
        if (!"ACTIVE".equals(row.waybillStatus())) {
            throw BusinessException.conflict("KUAIDI100_WAYBILL_STATE", "仅有效运单支持打印发货单");
        }
        Map<String, Object> address;
        try {
            address = json.readValue(row.addressSnapshot() == null ? "{}" : row.addressSnapshot(),
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
        } catch (Exception ex) {
            throw BusinessException.conflict("KUAIDI100_ADDRESS_INVALID", "订单收货地址快照无法读取，请先核对订单");
        }
        String recipientAddress = text(address, "province") + text(address, "city")
                + text(address, "district") + text(address, "detailAddress");
        List<String> lines = jdbc.query("""
                SELECT product_name_snapshot,sku_code_snapshot,quantity
                FROM sales_order_item WHERE merchant_id=? AND order_id=? ORDER BY id
                """, (r, n) -> (r.getString(1) == null ? "" : r.getString(1))
                + (r.getString(2) == null ? "" : " " + r.getString(2))
                + " x" + r.getInt(3), merchantId, row.orderId());
        String carrierName = jdbc.query("SELECT carrier_name FROM logistics_carrier WHERE carrier_code=?",
                r -> r.next() ? r.getString(1) : null, row.carrierCode());
        return new PackingContext(
                row.orderNo(),
                row.recipientName() == null ? "" : row.recipientName(),
                row.recipientPhone() == null ? "" : row.recipientPhone(),
                recipientAddress,
                String.join("\n", lines),
                row.payable(),
                row.trackingNo() == null ? "" : row.trackingNo(),
                carrierName == null ? row.carrierCode() : carrierName);
    }

    private record ContextRow(String carrierCode, String trackingNo, String waybillStatus, String taskStatus,
                              long orderId, String orderNo, String recipientName, String recipientPhone,
                              String addressSnapshot, BigDecimal payable) {}

    private String writeJson(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("自定义打印参数序列化失败", ex);
        }
    }

    private static String text(Map<String, Object> map, String key) {
        Object v = map.get(key);
        return v == null ? "" : String.valueOf(v);
    }

    private record PackingContext(String orderNo, String recipientName, String recipientPhone,
                                  String recipientAddress, String itemLines, BigDecimal totalAmount,
                                  String trackingNo, String carrierName) {}

    public record PrintView(long id, long waybillId, String orderNo, String printType, String templateId,
                            String providerTaskId, String labelUrl, String status, String providerCode,
                            String providerMessage, LocalDateTime createdAt) {}
}
