package com.jiejie.fahuo.app.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.logistics.Kuaidi100ElectronicWaybillClient;
import com.jiejie.fahuo.app.logistics.Kuaidi100ValueAddedClient;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * V49: Kuaidi100 intercept / address-change.
 *
 * <p>Doc: https://api.kuaidi100.com/document/dianzimiandanlanjiejiekouwendang
 * (interceptOrder POST, cancelInterceptOrder GET, interceptStatus GET).
 * The intercept result is always asynchronous: the provider calls back
 * (sign = MD5(param+salt)) with interceptResult 0 failed / 1 success /
 * 2 intercepting / -1 cancelled, and retries up to 8 times if we do not
 * acknowledge. The local row is the source of truth for what the operator
 * sees; the final outcome is whatever the callback (or a status poll) says.
 *
 * <p>Support matrix (official parameter dictionary; carriers marked * in the
 * doc need a special configuration with Kuaidi100 tech support and will be
 * rejected by the provider until that is done):
 * MODIFY_ADDR: debangkuaidi, zhongtong, jtexpress, ems, youzhengguonei,
 * youzhengdsbk, yuantong*, shentong*.
 * RETURN_SEND_ADDR: zhongtong, jtexpress, jd, yuantong*, shentong*.
 * RETURN_SEND_STATION: zhongtong, zhongtongkuaiyun, yuantong*, shentong*.
 */
@Service
public class Kuaidi100InterceptService {
    private static final Logger log = LoggerFactory.getLogger(Kuaidi100InterceptService.class);

    public static final Map<String, Set<String>> SUPPORTED = Map.of(
            "MODIFY_ADDR", Set.of("debangkuaidi", "zhongtong", "jtexpress", "ems",
                    "youzhengguonei", "youzhengdsbk", "yuantong", "shentong"),
            "RETURN_SEND_ADDR", Set.of("zhongtong", "jtexpress", "jd", "yuantong", "shentong"),
            "RETURN_SEND_STATION", Set.of("zhongtong", "zhongtongkuaiyun", "yuantong", "shentong"));

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Kuaidi100AccountService accounts;
    private final Kuaidi100ValueAddedClient client;
    private final ObjectMapper json;
    private final String merchantCode;
    private final String interceptCallbackUrl;
    private final String callbackSalt;
    private final AdminAftersaleService aftersale;

    public Kuaidi100InterceptService(JdbcTemplate jdbc, PlatformTransactionManager manager,
            Kuaidi100AccountService accounts, Kuaidi100ValueAddedClient client, ObjectMapper json,
            @Value("${fahuo.consumer.merchant-code:fahuo}") String merchantCode,
            @Value("${fahuo.logistics.kuaidi100.intercept-callback-url:}") String interceptCallbackUrl,
            @Value("${fahuo.logistics.kuaidi100.salt:}") String callbackSalt) {
        this(jdbc,manager,accounts,client,json,merchantCode,interceptCallbackUrl,callbackSalt,null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public Kuaidi100InterceptService(JdbcTemplate jdbc, PlatformTransactionManager manager,
            Kuaidi100AccountService accounts, Kuaidi100ValueAddedClient client, ObjectMapper json,
            @Value("${fahuo.consumer.merchant-code:fahuo}") String merchantCode,
            @Value("${fahuo.logistics.kuaidi100.intercept-callback-url:}") String interceptCallbackUrl,
            @Value("${fahuo.logistics.kuaidi100.salt:}") String callbackSalt,
            AdminAftersaleService aftersale) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(manager);
        this.accounts = accounts;
        this.client = client;
        this.json = json == null ? new ObjectMapper() : json;
        this.merchantCode = merchantCode;
        this.interceptCallbackUrl = interceptCallbackUrl == null ? "" : interceptCallbackUrl.trim();
        this.callbackSalt = callbackSalt == null ? "" : callbackSalt.trim();
        this.aftersale = aftersale;
    }

    /**
     * V51 P1: MULTI package waybills cannot be intercepted online yet (the
     * provider intercept API is wired to SINGLE logistics_waybill rows).
     * Fail explicitly instead of silently doing nothing; staff intercept via
     * the carrier outlet and the return then goes through aftersale.
     */
    public InterceptView requestPackageIntercept(long merchantId, long actor, long packageWaybillId,
            InterceptCommand command) {
        String orderNo = jdbc.query("""
                SELECT o.order_no FROM logistics_package_waybill w
                JOIN logistics_package p ON p.merchant_id=w.merchant_id
                  AND p.fulfillment_id=w.fulfillment_id AND p.id=w.package_id
                JOIN sales_order o ON o.merchant_id=p.merchant_id AND o.id=p.order_id
                WHERE w.merchant_id=? AND w.id=?
                """, r -> r.next() ? r.getString(1) : null, merchantId, packageWaybillId);
        if (orderNo == null) throw BusinessException.notFound("LOGISTICS_NOT_FOUND", "包裹运单不存在");
        log.warn("[{}] package waybill {} intercept requested but unsupported actor={}",
                orderNo, packageWaybillId, actor);
        throw BusinessException.conflict("KUAIDI100_INTERCEPT_PACKAGE_UNSUPPORTED",
                "多仓包裹运单暂不支持在线拦截，请联系快递网点拦截，退回后走售后验收退款");
    }

    // A successful return-type intercept auto-creates the return-refund
    // aftersale case (RETURN_SENT, refund after inspection). Idempotent:
    // an existing active case is reused by createSystemReturnCase.
    private void linkInterceptReturnCase(long merchantId, InterceptView view) {
        if (aftersale == null || !"SUCCESS".equals(view.status())
                || !Set.of("RETURN_SEND_ADDR", "RETURN_SEND_STATION").contains(view.interceptType())) {
            return;
        }
        Long orderId = jdbc.query("SELECT id FROM sales_order WHERE merchant_id=? AND order_no=?",
                r -> r.next() ? r.getLong(1) : null, merchantId, view.orderNo());
        if (orderId == null) {
            log.error("[{}] intercept success but order not found, no aftersale case", view.orderNo());
            return;
        }
        String returnTracking = StringUtils.hasText(view.returnTrackingNo())
                ? view.returnTrackingNo() : view.trackingNo();
        Long caseId = aftersale.createSystemReturnCase(merchantId, orderId, "INTERCEPT",
                view.carrierCode(), returnTracking, "快递拦截退回，验收后退款");
        if (caseId == null) {
            // V6-22: not linked. createSystemReturnCase left a traceable
            // manual-review record (other active case, historical refund,
            // funding conflict, ...); never report another case's id as
            // the linkage result.
            log.warn("[{}] intercept return NOT auto-linked, manual review recorded returnTracking={}",
                    view.orderNo(), returnTracking);
            return;
        }
        log.info("[{}] intercept return linked aftersale caseId={} returnTracking={}",
                view.orderNo(), caseId, returnTracking);
    }

    /**
     * V6-22:补建 sweep for successful return intercepts whose aftersale
     * linkage never landed — callback linkage threw, or nobody polled the
     * status afterwards. Runs on a schedule so recovery does not depend on
     * a later status query. Rows already routed to manual review for a
     * reason staff must decide (historical refund, funding conflict, ...)
     * are skipped; an ACTIVE_CASE_OTHER row is retried because the other
     * case may have finished since, and is marked DONE once the intercept
     * case exists. Idempotent via createSystemReturnCase reuse.
     */
    @org.springframework.scheduling.annotation.Scheduled(
            fixedDelayString = "${fahuo.logistics.kuaidi100.intercept-link-retry-ms:300000}",
            initialDelayString = "${fahuo.logistics.kuaidi100.intercept-link-retry-initial-ms:60000}")
    public int retryInterceptReturnLinkage() {
        if (aftersale == null) return 0;
        List<long[]> candidates = jdbc.query("""
                SELECT i.merchant_id, i.id, o.id
                FROM kuaidi100_intercept_order i
                JOIN sales_order o ON o.merchant_id=i.merchant_id AND o.order_no=i.order_no
                WHERE i.status='SUCCESS'
                  AND i.intercept_type IN ('RETURN_SEND_ADDR','RETURN_SEND_STATION')
                  AND i.updated_at < DATE_SUB(NOW(3), INTERVAL 1 MINUTE)
                  AND NOT EXISTS (SELECT 1 FROM aftersale_case c
                                  WHERE c.merchant_id=i.merchant_id AND c.order_id=o.id
                                    AND c.source='INTERCEPT')
                  AND NOT EXISTS (SELECT 1 FROM aftersale_manual_review r
                                  WHERE r.merchant_id=i.merchant_id AND r.order_id=o.id
                                    AND r.source='INTERCEPT' AND r.status='PENDING'
                                    AND r.reason_code<>'ACTIVE_CASE_OTHER')
                ORDER BY i.id LIMIT 50
                """, (r, n) -> new long[]{r.getLong(1), r.getLong(2), r.getLong(3)});
        int linked = 0;
        for (long[] candidate : candidates) {
            try {
                linkInterceptReturnCase(candidate[0], get(candidate[0], candidate[1]));
                Long caseId = jdbc.query("""
                        SELECT id FROM aftersale_case
                        WHERE merchant_id=? AND order_id=? AND source='INTERCEPT'
                        ORDER BY id DESC LIMIT 1
                        """, r -> r.next() ? r.getLong(1) : null, candidate[0], candidate[2]);
                if (caseId != null) {
                    linked++;
                    jdbc.update("""
                            UPDATE aftersale_manual_review
                            SET status='DONE', resolved_at=NOW(3), updated_at=NOW(3)
                            WHERE merchant_id=? AND order_id=? AND source='INTERCEPT' AND status='PENDING'
                            """, candidate[0], candidate[2]);
                }
            } catch (RuntimeException ex) {
                log.error("intercept return linkage retry failed interceptId={}", candidate[1], ex);
            }
        }
        if (!candidates.isEmpty())
            log.info("intercept return linkage retry candidates={} linked={}", candidates.size(), linked);
        return linked;
    }

    public InterceptView requestIntercept(long merchantId, long actor, long waybillId, InterceptCommand command) {
        if (command == null || command.interceptType() == null
                || !SUPPORTED.containsKey(command.interceptType())) {
            throw BusinessException.badRequest("KUAIDI100_INTERCEPT_TYPE_INVALID", "拦截类型无效");
        }
        String type = command.interceptType();
        if ("MODIFY_ADDR".equals(type)) {
            if (command.newRecipientName() == null || command.newRecipientName().isBlank()
                    || command.newRecipientName().trim().length() > 64
                    || (command.newRecipientMobile() == null || command.newRecipientMobile().isBlank())
                    || command.newRecipientAddress() == null || command.newRecipientAddress().isBlank()
                    || command.newRecipientAddress().trim().length() > 255) {
                throw BusinessException.badRequest("KUAIDI100_INTERCEPT_ADDRESS_INVALID",
                        "修改地址须提供新收件人姓名、手机号和完整地址");
            }
        }
        if (command.reason() != null && command.reason().length() > 255) {
            throw BusinessException.badRequest("KUAIDI100_INTERCEPT_REASON_INVALID", "拦截原因不能超过255字");
        }
        WaybillContext waybill = loadWaybill(merchantId, waybillId);
        if (!SUPPORTED.get(type).contains(waybill.carrierCode())) {
            throw BusinessException.badRequest("KUAIDI100_INTERCEPT_UNSUPPORTED",
                    "该快递公司不支持" + type + "拦截");
        }
        if (Set.of("zhongtong", "jtexpress").contains(waybill.carrierCode())
                && !StringUtils.hasText(interceptCallbackUrl)) {
            throw BusinessException.conflict("KUAIDI100_INTERCEPT_CALLBACK_REQUIRED",
                    "中通、极兔拦截必须配置拦截回调地址（fahuo.logistics.kuaidi100.intercept-callback-url）");
        }
        Long active = jdbc.query("""
                SELECT id FROM kuaidi100_intercept_order
                WHERE merchant_id=? AND waybill_id=? AND status IN ('REQUESTED','INTERCEPTING')
                """, r -> r.next() ? r.getLong(1) : null, merchantId, waybillId);
        if (active != null) {
            throw BusinessException.conflict("KUAIDI100_INTERCEPT_IN_PROGRESS",
                    "该运单已有进行中的拦截申请，请先查询状态或取消后再发起");
        }
        Map<String, Object> param = buildInterceptParams(merchantId, waybill, command);
        String requestJson = writeJson(param);
        // Insert the row first (same pattern as label orders): a network failure
        // after the provider call must still leave a row the operator can poll
        // with interceptStatus instead of silently losing the intercept.
        Long id = tx.execute(status -> {
            Long existing = jdbc.query("""
                    SELECT id FROM kuaidi100_intercept_order
                    WHERE merchant_id=? AND waybill_id=? AND status IN ('REQUESTED','INTERCEPTING')
                    FOR UPDATE
                    """, r -> r.next() ? r.getLong(1) : null, merchantId, waybillId);
            if (existing != null) {
                throw BusinessException.conflict("KUAIDI100_INTERCEPT_IN_PROGRESS",
                        "该运单已有进行中的拦截申请，请先查询状态或取消后再发起");
            }
            jdbc.update("""
                    INSERT INTO kuaidi100_intercept_order
                    (merchant_id,waybill_id,order_no,carrier_code,tracking_no,intercept_type,status,
                     provider_code,provider_message,request_json,created_by)
                    VALUES(?,?,?,?,?,?, 'REQUESTED',NULL,'拦截申请提交中',CAST(? AS JSON),?)
                    """, merchantId, waybillId, waybill.orderNo(), waybill.carrierCode(), waybill.trackingNo(),
                    type, requestJson, actor);
            return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        });
        try {
            client.interceptOrder(param);
        } catch (Kuaidi100ElectronicWaybillClient.ProviderRejectedException rejected) {
            tx.executeWithoutResult(status -> jdbc.update("""
                    UPDATE kuaidi100_intercept_order
                    SET status='FAILED',provider_code=?,provider_message=?
                    WHERE merchant_id=? AND id=? AND status='REQUESTED'
                    """, rejected.providerCode(), sanitize(rejected.getMessage()), merchantId, id));
            throw BusinessException.conflict("KUAIDI100_INTERCEPT_REJECTED",
                    "快递100拒绝拦截申请：" + rejected.getMessage());
        } catch (RuntimeException ex) {
            tx.executeWithoutResult(status -> jdbc.update("""
                    UPDATE kuaidi100_intercept_order
                    SET provider_message='拦截申请结果未知，请先到快递100核对后再处理'
                    WHERE merchant_id=? AND id=? AND status='REQUESTED'
                    """, merchantId, id));
            throw BusinessException.conflict("KUAIDI100_INTERCEPT_UNKNOWN",
                    "拦截申请结果未知，请勿重复提交，先到快递100核对");
        }
        tx.executeWithoutResult(status -> jdbc.update("""
                UPDATE kuaidi100_intercept_order
                SET provider_code='200',provider_message='拦截申请已受理，等待快递公司回调'
                WHERE merchant_id=? AND id=? AND status='REQUESTED'
                """, merchantId, id));
        return get(merchantId, id);
    }

    public InterceptView interceptStatus(long merchantId, long waybillId) {
        InterceptView latest = latest(merchantId, waybillId);
        if (latest == null) {
            throw BusinessException.notFound("KUAIDI100_INTERCEPT_NOT_FOUND", "该运单没有拦截记录");
        }
        if (Set.of("SUCCESS", "FAILED", "CANCELLED").contains(latest.status())) {
            linkInterceptReturnCase(merchantId, latest);
            return latest;
        }
        Map<String, Object> param = new LinkedHashMap<>();
        param.put("kuaidicom", latest.carrierCode());
        param.put("kuaidinum", latest.trackingNo());
        JsonNode root;
        try {
            root = client.interceptStatus(param);
        } catch (Kuaidi100ElectronicWaybillClient.ProviderRejectedException rejected) {
            // 4028: the callback has not arrived yet — normal, retry later.
            if ("4028".equals(rejected.providerCode())) {
                return latest;
            }
            if ("4029".equals(rejected.providerCode())) {
                throw BusinessException.conflict("KUAIDI100_INTERCEPT_STATUS_UNSUPPORTED",
                        "该快递公司不支持拦截状态查询，请等待拦截回调");
            }
            throw BusinessException.conflict("KUAIDI100_INTERCEPT_STATUS_FAILED",
                    "拦截状态查询失败：" + rejected.getMessage());
        }
        JsonNode data = root.path("data");
        if (!data.isObject()) return latest;
        String providerStatus = text(data, "status");
        String desc = text(data, "desc");
        String returnNo = text(data, "returnKuaidiNum");
        String mapped = switch (providerStatus) {
            case "INTERCEPT_SUCCESS" -> "SUCCESS";
            case "INTERCEPT_FAIL" -> "FAILED";
            case "INTERCEPTING" -> "INTERCEPTING";
            case "INTERCEPT_CANCEL" -> "CANCELLED";
            default -> null;
        };
        if (mapped == null) return latest;
        tx.executeWithoutResult(status -> jdbc.update("""
                UPDATE kuaidi100_intercept_order
                SET status=?,intercept_result_desc=?,return_tracking_no=?
                WHERE merchant_id=? AND id=? AND status IN ('REQUESTED','INTERCEPTING')
                """, mapped, desc, returnNo, merchantId, latest.id()));
        InterceptView updated = get(merchantId, latest.id());
        linkInterceptReturnCase(merchantId, updated);
        return updated;
    }

    public InterceptView cancelIntercept(long merchantId, long actor, long waybillId, String reason) {
        InterceptView latest = latest(merchantId, waybillId);
        if (latest == null) {
            throw BusinessException.notFound("KUAIDI100_INTERCEPT_NOT_FOUND", "该运单没有拦截记录");
        }
        if (!Set.of("REQUESTED", "INTERCEPTING").contains(latest.status())) {
            throw BusinessException.conflict("KUAIDI100_INTERCEPT_STATE",
                    "只有进行中的拦截申请可以取消");
        }
        Map<String, Object> param = new LinkedHashMap<>();
        param.put("kuaidicom", latest.carrierCode());
        param.put("kuaidinum", latest.trackingNo());
        WaybillContext waybill = loadWaybill(merchantId, waybillId);
        Map<String, String> credentials = credentialsFor(merchantId, waybill);
        // Per the cancel doc: yuantong needs partnerId+partnerKey, jd needs
        // partnerId, zhongtong needs orderId.
        put(param, "partnerId", credentials.get("partnerId"));
        if ("yuantong".equals(latest.carrierCode())) put(param, "partnerKey", credentials.get("partnerKey"));
        if ("zhongtong".equals(latest.carrierCode())) param.put("orderId", waybill.providerOrderNo());
        if (StringUtils.hasText(reason)) param.put("remark", reason.trim());
        try {
            client.cancelInterceptOrder(param);
        } catch (Kuaidi100ElectronicWaybillClient.ProviderRejectedException rejected) {
            throw BusinessException.conflict("KUAIDI100_INTERCEPT_CANCEL_REJECTED",
                    "快递100拒绝取消拦截：" + rejected.getMessage());
        } catch (RuntimeException ex) {
            throw BusinessException.conflict("KUAIDI100_INTERCEPT_CANCEL_UNKNOWN",
                    "取消拦截结果未知，请到快递100核对");
        }
        tx.executeWithoutResult(status -> jdbc.update("""
                UPDATE kuaidi100_intercept_order SET status='CANCELLED',provider_message='拦截申请已取消'
                WHERE merchant_id=? AND id=? AND status IN ('REQUESTED','INTERCEPTING')
                """, merchantId, latest.id()));
        return get(merchantId, latest.id());
    }

    public List<InterceptView> list(long merchantId, long waybillId) {
        loadWaybill(merchantId, waybillId);
        return jdbc.query("""
                SELECT id,waybill_id,order_no,carrier_code,tracking_no,intercept_type,status,
                       provider_code,provider_message,intercept_result,intercept_result_desc,
                       return_tracking_no,created_at,updated_at
                FROM kuaidi100_intercept_order
                WHERE merchant_id=? AND waybill_id=? ORDER BY id DESC LIMIT 20
                """, (r, n) -> map(r), merchantId, waybillId);
    }

    /**
     * Applies an intercept callback. The callback carries no merchant id, so
     * the merchant is resolved from the configured merchant code (single
     * merchant deployment, same as the label print callback). Returns false
     * when the callback does not match a pending intercept row, so the caller
     * can answer 503 and let the provider retry.
     */
    public boolean applyInterceptCallback(String rawParam, String sign) {
        if (!StringUtils.hasText(rawParam) || rawParam.length() > 65536) return false;
        // Fail closed, same as the label/logistics callbacks: without a
        // configured salt the signature cannot be verified, so the callback
        // must be rejected instead of trusted. The endpoint is permitAll,
        // so this check is the only authentication it has.
        if (!StringUtils.hasText(callbackSalt)) {
            log.warn("Rejected Kuaidi100 intercept callback: callback salt not configured");
            return false;
        }
        if (!StringUtils.hasText(sign) || !verify(rawParam, sign, callbackSalt)) {
            log.warn("Rejected Kuaidi100 intercept callback due to invalid signature");
            return false;
        }
        JsonNode root;
        try {
            root = json.readTree(rawParam);
        } catch (Exception ex) {
            return false;
        }
        String com = text(root, "kuaidicom");
        String num = text(root, "kuaidinum");
        if (!StringUtils.hasText(com) || !StringUtils.hasText(num) || !root.has("interceptResult")) {
            return false;
        }
        int result = root.path("interceptResult").asInt(Integer.MIN_VALUE);
        String mapped = switch (result) {
            case 1 -> "SUCCESS";
            case 0 -> "FAILED";
            case 2 -> "INTERCEPTING";
            case -1 -> "CANCELLED";
            default -> null;
        };
        if (mapped == null) return false;
        long[] linked = new long[]{-1L, -1L};
        boolean applied = Boolean.TRUE.equals(tx.execute(status -> {
            Long merchantId = jdbc.query("SELECT id FROM sys_merchant WHERE merchant_code=? AND status=1",
                    r -> r.next() ? r.getLong(1) : null, merchantCode);
            if (merchantId == null) return false;
            Long id = jdbc.query("""
                    SELECT id FROM kuaidi100_intercept_order
                    WHERE merchant_id=? AND carrier_code=? AND tracking_no=?
                      AND status IN ('REQUESTED','INTERCEPTING')
                    ORDER BY id DESC LIMIT 1 FOR UPDATE
                    """, r -> r.next() ? r.getLong(1) : null, merchantId, com, num);
            if (id == null) return false;
            jdbc.update("""
                    UPDATE kuaidi100_intercept_order
                    SET status=?,intercept_result=?,intercept_result_desc=?,return_tracking_no=?,
                        callback_json=CAST(? AS JSON)
                    WHERE merchant_id=? AND id=?
                    """, mapped, result, text(root, "interceptResultDesc"), text(root, "returnKuaidiNum"),
                    rawParam, merchantId, id);
            linked[0] = merchantId;
            linked[1] = id;
            return true;
        }));
        if (applied && linked[0] > 0) {
            try {
                linkInterceptReturnCase(linked[0], get(linked[0], linked[1]));
            } catch (RuntimeException ex) {
                // The intercept result is stored; case creation is retried on
                // the next status poll. Do not fail the callback ack.
                log.error("intercept return aftersale linkage failed interceptId={}", linked[1], ex);
            }
        }
        return applied;
    }

    private Map<String, Object> buildInterceptParams(long merchantId, WaybillContext waybill,
            InterceptCommand command) {
        Map<String, String> credentials = credentialsFor(merchantId, waybill);
        Map<String, Object> param = new LinkedHashMap<>();
        param.put("kuaidicom", waybill.carrierCode());
        param.put("kuaidinum", waybill.trackingNo());
        param.put("interceptType", command.interceptType());
        put(param, "partnerId", credentials.get("partnerId"));
        put(param, "partnerKey", credentials.get("partnerKey"));
        put(param, "net", credentials.get("net"));
        if (StringUtils.hasText(command.reason())) param.put("reason", command.reason().trim());
        param.put("orderId", waybill.providerOrderNo());
        if ("MODIFY_ADDR".equals(command.interceptType())) {
            Map<String, Object> recMan = new LinkedHashMap<>();
            recMan.put("name", command.newRecipientName().trim());
            recMan.put("mobile", command.newRecipientMobile().trim());
            recMan.put("printAddr", command.newRecipientAddress().trim());
            if (StringUtils.hasText(command.newRecipientCompany())) {
                recMan.put("company", command.newRecipientCompany().trim());
            }
            param.put("recManInfo", recMan);
        }
        if (StringUtils.hasText(callbackSalt)) param.put("salt", callbackSalt);
        if (StringUtils.hasText(interceptCallbackUrl)) param.put("callbackUrl", interceptCallbackUrl);
        return param;
    }

    private Map<String, String> credentialsFor(long merchantId, WaybillContext waybill) {
        if (waybill.accountId() != null) {
            return accounts.credentialsForAccount(merchantId, waybill.accountId());
        }
        List<Kuaidi100AccountService.ResolvedPolicy> policies =
                accounts.resolvePolicies(merchantId, waybill.warehouseId(), waybill.carrierCode());
        if (policies.isEmpty()) {
            throw BusinessException.conflict("KUAIDI100_POLICY_NOT_FOUND",
                    "该仓库没有配置此快递公司的可用电子面单账号，无法发起拦截");
        }
        return accounts.credentialsForAccount(merchantId, policies.get(0).accountId());
    }

    private WaybillContext loadWaybill(long merchantId, long waybillId) {
        WaybillContext row = jdbc.query("""
                SELECT l.id,l.provider,l.provider_order_no,l.account_id,l.carrier_code,l.tracking_no,
                       l.status,t.status,t.warehouse_id,o.order_no
                FROM logistics_waybill l
                JOIN shipping_task t ON t.merchant_id=l.merchant_id AND t.id=l.task_id
                JOIN sales_order o ON o.merchant_id=t.merchant_id AND o.id=t.order_id
                WHERE l.merchant_id=? AND l.id=?
                """, r -> r.next() ? new WaybillContext(r.getLong(1), r.getString(2), r.getString(3),
                r.getObject(4, Long.class), r.getString(5), r.getString(6), r.getString(7),
                r.getString(8), r.getLong(9), r.getString(10)) : null, merchantId, waybillId);
        if (row == null) throw BusinessException.notFound("LOGISTICS_NOT_FOUND", "物流运单不存在");
        if (!"ACTIVE".equals(row.waybillStatus()) || !"SHIPPED".equals(row.taskStatus())) {
            throw BusinessException.conflict("KUAIDI100_INTERCEPT_SCOPE",
                    "仅已发货的有效运单可以发起拦截；已签收或已作废的运单不能拦截");
        }
        return row;
    }

    private InterceptView latest(long merchantId, long waybillId) {
        loadWaybill(merchantId, waybillId);
        return jdbc.query("""
                SELECT id,waybill_id,order_no,carrier_code,tracking_no,intercept_type,status,
                       provider_code,provider_message,intercept_result,intercept_result_desc,
                       return_tracking_no,created_at,updated_at
                FROM kuaidi100_intercept_order
                WHERE merchant_id=? AND waybill_id=? ORDER BY id DESC LIMIT 1
                """, (r, n) -> map(r), merchantId, waybillId).stream().findFirst().orElse(null);
    }

    private InterceptView get(long merchantId, long id) {
        InterceptView view = jdbc.query("""
                SELECT id,waybill_id,order_no,carrier_code,tracking_no,intercept_type,status,
                       provider_code,provider_message,intercept_result,intercept_result_desc,
                       return_tracking_no,created_at,updated_at
                FROM kuaidi100_intercept_order WHERE merchant_id=? AND id=?
                """, (r, n) -> map(r), merchantId, id).stream().findFirst().orElse(null);
        if (view == null) throw BusinessException.notFound("KUAIDI100_INTERCEPT_NOT_FOUND", "拦截记录不存在");
        return view;
    }

    private InterceptView map(java.sql.ResultSet r) throws java.sql.SQLException {
        return new InterceptView(r.getLong(1), r.getLong(2), r.getString(3), r.getString(4),
                r.getString(5), r.getString(6), r.getString(7), r.getString(8), r.getString(9),
                r.getObject(10, Integer.class), r.getString(11), r.getString(12),
                r.getObject(13, LocalDateTime.class), r.getObject(14, LocalDateTime.class));
    }

    private static boolean verify(String param, String sign, String salt) {
        try {
            String expected = md5(param + salt);
            String actual = sign.trim().toLowerCase(Locale.ROOT);
            return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                    actual.getBytes(StandardCharsets.UTF_8));
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private static String md5(String value) {
        try {
            byte[] bytes = MessageDigest.getInstance("MD5").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(32);
            for (byte b : bytes) out.append(String.format("%02x", b));
            return out.toString();
        } catch (Exception ex) {
            throw new IllegalStateException("MD5 unavailable", ex);
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || value.isNull() ? null : value.asText(null);
    }

    private static void put(Map<String, Object> map, String key, String value) {
        if (StringUtils.hasText(value)) map.put(key, value.trim());
    }

    private static String sanitize(String value) {
        if (value == null) return null;
        String safe = value.replaceAll("[\\r\\n\\t]+", " ").trim();
        return safe.length() > 200 ? safe.substring(0, 200) : safe;
    }

    private String writeJson(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("拦截请求序列化失败", ex);
        }
    }

    private record WaybillContext(long id, String provider, String providerOrderNo, Long accountId,
                                  String carrierCode, String trackingNo, String waybillStatus,
                                  String taskStatus, long warehouseId, String orderNo) {}

    public record InterceptCommand(String interceptType, String reason, String newRecipientName,
                                   String newRecipientMobile, String newRecipientAddress,
                                   String newRecipientCompany) {}
    public record InterceptView(long id, long waybillId, String orderNo, String carrierCode, String trackingNo,
                                String interceptType, String status, String providerCode, String providerMessage,
                                Integer interceptResult, String interceptResultDesc, String returnTrackingNo,
                                LocalDateTime createdAt, LocalDateTime updatedAt) {}
}
