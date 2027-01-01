package com.jiejie.fahuo.app.logistics;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * V49 test double for the Kuaidi100 value-added client.
 *
 * <p>Never touches the real Kuaidi100 API and consumes no real test quota:
 * every provider call is answered in-process. Each operation can be scripted
 * per test as SUCCESS, REJECT (a definitive provider rejection) or TIMEOUT
 * (a network failure whose outcome is UNKNOWN to the caller). Call counts and
 * the last request parameters are recorded for assertions.
 *
 * <p>Lives in the test sources on purpose: production code must never depend on it.
 */
public class FakeKuaidi100ValueAddedClient extends Kuaidi100ValueAddedClient {

    public enum Mode { SUCCESS, REJECT, TIMEOUT }

    public volatile Mode detectMode = Mode.SUCCESS;
    public volatile Mode etaMode = Mode.SUCCESS;
    public volatile Mode priceMode = Mode.SUCCESS;
    public volatile Mode reachableMode = Mode.SUCCESS;
    public volatile Mode mapTrackMode = Mode.SUCCESS;
    public volatile Mode customPrintMode = Mode.SUCCESS;
    public volatile Mode backOrderMode = Mode.SUCCESS;
    public volatile Mode interceptMode = Mode.SUCCESS;
    public volatile Mode cancelInterceptMode = Mode.SUCCESS;
    public volatile Mode interceptStatusMode = Mode.SUCCESS;
    public volatile Mode smsMode = Mode.SUCCESS;

    /** Carriers for which estimatePrice pretends no price is available. */
    public final java.util.Set<String> priceUnsupportedCarriers = ConcurrentHashMap.newKeySet();
    /** Carriers for which reachable pretends the carrier is unreachable. */
    public final java.util.Set<String> unreachableCarriers = ConcurrentHashMap.newKeySet();
    /** Tracking numbers for which detectCarrier returns no candidate. */
    public final java.util.Set<String> detectEmptyNumbers = ConcurrentHashMap.newKeySet();
    /** When true, backOrder returns no files (SF attachments not ready yet). */
    public volatile boolean backOrderEmpty;

    public final AtomicInteger detectCalls = new AtomicInteger();
    public final AtomicInteger etaCalls = new AtomicInteger();
    public final AtomicInteger priceCalls = new AtomicInteger();
    public final AtomicInteger reachableCalls = new AtomicInteger();
    public final AtomicInteger mapTrackCalls = new AtomicInteger();
    public final AtomicInteger customPrintCalls = new AtomicInteger();
    public final AtomicInteger backOrderCalls = new AtomicInteger();
    public final AtomicInteger interceptCalls = new AtomicInteger();
    public final AtomicInteger cancelInterceptCalls = new AtomicInteger();
    public final AtomicInteger interceptStatusCalls = new AtomicInteger();
    public final AtomicInteger smsCalls = new AtomicInteger();

    public volatile Map<String, Object> lastCustomPrintParams;
    public volatile Map<String, Object> lastBackOrderParams;
    public volatile Map<String, Object> lastInterceptParams;
    public volatile Map<String, Object> lastEtaParams;
    public volatile Map<String, Object> lastReachableParams;
    public volatile Map<String, Object> lastInterceptStatusParams;
    public volatile String lastSmsPhone;
    public volatile String lastSmsTid;
    public volatile Map<String, String> lastSmsContent;
    public volatile String lastMapTrackCom;
    public volatile String lastMapTrackNum;

    private final ObjectMapper json = new ObjectMapper();

    public FakeKuaidi100ValueAddedClient() {
        super("fake-key", "fake-secret", "fake-customer",
                "https://api.kuaidi100.com/label/order",
                "https://api.kuaidi100.com/stdio/autoNumber",
                "https://api.kuaidi100.com/stdio/estimatePrice",
                "https://api.kuaidi100.com/reachable.do",
                "https://poll.kuaidi100.com/poll/maptrack.do",
                "https://apisms.kuaidi100.com/sms/send.do",
                "1", new ObjectMapper());
    }

    @Override
    public boolean enabled() {
        return true;
    }

    private void failIf(Mode mode) {
        if (mode == Mode.REJECT) {
            throw new Kuaidi100ElectronicWaybillClient.ProviderRejectedException("400", "测试用拒绝");
        }
        if (mode == Mode.TIMEOUT) {
            throw new RuntimeException("模拟网络超时");
        }
    }

    @Override
    public List<CarrierCandidate> detectCarrier(String trackingNo) {
        detectCalls.incrementAndGet();
        failIf(detectMode);
        if (trackingNo == null || detectEmptyNumbers.contains(trackingNo)) {
            return List.of();
        }
        return List.of(
                new CarrierCandidate("SF", "shunfeng", "顺丰速运"),
                new CarrierCandidate("ZTO", "zhongtong", "中通快递"));
    }

    @Override
    public EtaResult estimateTime(Map<String, Object> parameters) {
        etaCalls.incrementAndGet();
        lastEtaParams = parameters;
        failIf(etaMode);
        return new EtaResult("2026-12-12 18:00:00", "2", "30", "12",
                "济南市", "北京市", json.createArrayNode());
    }

    @Override
    public List<PriceCombo> estimatePrice(String kuaidicom, String recAddr, String sendAddr, BigDecimal weight) {
        priceCalls.incrementAndGet();
        failIf(priceMode);
        if (kuaidicom != null && priceUnsupportedCarriers.contains(kuaidicom)) {
            return List.of();
        }
        if ("shunfeng".equals(kuaidicom)) {
            return List.of(new PriceCombo("标准快递", "顺丰标快", new BigDecimal("23.00")));
        }
        if ("zhongtong".equals(kuaidicom)) {
            return List.of(new PriceCombo("标准快递", "中通标快", new BigDecimal("12.00")));
        }
        return List.of(new PriceCombo("标准快递", "标准快递", new BigDecimal("15.00")));
    }

    @Override
    public ReachableResult reachable(Map<String, Object> parameters) {
        reachableCalls.incrementAndGet();
        lastReachableParams = parameters;
        failIf(reachableMode);
        String code = parameters == null ? null : String.valueOf(parameters.get("kuaidicom"));
        if (code != null && unreachableCarriers.contains(code)) {
            return new ReachableResult(code, false, "测试用不可达");
        }
        return new ReachableResult(code, true, null);
    }

    @Override
    public MapTrackResult mapTrack(String com, String num, String phone, String from, String to) {
        mapTrackCalls.incrementAndGet();
        lastMapTrackCom = com;
        lastMapTrackNum = num;
        failIf(mapTrackMode);
        List<MapNode> nodes = List.of(
                new MapNode(1765400000L, "快件已揽收", "济南市", 117.12, 36.65),
                new MapNode(1765480000L, "快件运输中", "北京市", 116.41, 39.90));
        return new MapTrackResult("https://map.kuaidi100.com/trail/TEST", nodes, json.createArrayNode());
    }

    @Override
    public CustomPrintResult customPrint(Map<String, Object> parameters) {
        customPrintCalls.incrementAndGet();
        lastCustomPrintParams = parameters;
        failIf(customPrintMode);
        return new CustomPrintResult("PRINT-TASK-1", "https://print.kuaidi100.com/short/TEST");
    }

    @Override
    public void printOld(String taskId, String siid) {
        customPrintCalls.incrementAndGet();
        failIf(customPrintMode);
    }

    @Override
    public List<AttachmentFile> backOrder(Map<String, Object> parameters) {
        backOrderCalls.incrementAndGet();
        lastBackOrderParams = parameters;
        failIf(backOrderMode);
        if (backOrderEmpty) {
            return List.of();
        }
        return List.of(
                new AttachmentFile("1", "回单.jpg", "https://file.kuaidi100.com/backOrder/TEST.jpg"));
    }

    @Override
    public com.fasterxml.jackson.databind.JsonNode interceptOrder(Map<String, Object> parameters) {
        interceptCalls.incrementAndGet();
        lastInterceptParams = parameters;
        failIf(interceptMode);
        ObjectNode data = json.createObjectNode();
        data.put("taskId", "INTERCEPT-TASK-1");
        ObjectNode root = json.createObjectNode();
        root.put("success", true);
        root.put("code", "200");
        root.set("data", data);
        return root;
    }

    @Override
    public com.fasterxml.jackson.databind.JsonNode cancelInterceptOrder(Map<String, Object> parameters) {
        cancelInterceptCalls.incrementAndGet();
        failIf(cancelInterceptMode);
        ObjectNode data = json.createObjectNode();
        data.put("taskId", "INTERCEPT-TASK-1");
        ObjectNode root = json.createObjectNode();
        root.put("code", "200");
        root.set("data", data);
        return root;
    }

    @Override
    public com.fasterxml.jackson.databind.JsonNode interceptStatus(Map<String, Object> parameters) {
        interceptStatusCalls.incrementAndGet();
        lastInterceptStatusParams = parameters;
        failIf(interceptStatusMode);
        ObjectNode data = json.createObjectNode();
        data.put("status", "INTERCEPT_SUCCESS");
        data.put("desc", "拦截成功");
        data.put("returnKuaidiNum", "RT123456789");
        ObjectNode root = json.createObjectNode();
        root.put("success", true);
        root.put("code", "200");
        root.set("data", data);
        return root;
    }

    @Override
    public void sendSms(String phone, String seller, String tid, Map<String, String> content, String outOrder) {
        smsCalls.incrementAndGet();
        lastSmsPhone = phone;
        lastSmsTid = tid;
        lastSmsContent = content;
        failIf(smsMode);
    }

    /** Resets per-test scripting and counters. */
    public void reset() {
        detectMode = etaMode = priceMode = reachableMode = mapTrackMode = customPrintMode
                = backOrderMode = interceptMode = cancelInterceptMode = interceptStatusMode
                = smsMode = Mode.SUCCESS;
        priceUnsupportedCarriers.clear();
        unreachableCarriers.clear();
        detectEmptyNumbers.clear();
        backOrderEmpty = false;
        detectCalls.set(0);
        etaCalls.set(0);
        priceCalls.set(0);
        reachableCalls.set(0);
        mapTrackCalls.set(0);
        customPrintCalls.set(0);
        backOrderCalls.set(0);
        interceptCalls.set(0);
        cancelInterceptCalls.set(0);
        interceptStatusCalls.set(0);
        smsCalls.set(0);
        lastCustomPrintParams = null;
        lastBackOrderParams = null;
        lastInterceptParams = null;
        lastEtaParams = null;
        lastReachableParams = null;
        lastInterceptStatusParams = null;
        lastSmsPhone = null;
        lastSmsTid = null;
        lastSmsContent = null;
        lastMapTrackCom = null;
        lastMapTrackNum = null;
    }
}
