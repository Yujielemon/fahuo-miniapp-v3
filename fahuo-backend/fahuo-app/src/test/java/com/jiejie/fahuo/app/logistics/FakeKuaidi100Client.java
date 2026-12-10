package com.jiejie.fahuo.app.logistics;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * V47 test double for the Kuaidi100 electronic-waybill client.
 *
 * <p>Never touches the real Kuaidi100 API and consumes no real test quota:
 * every provider call is answered in-process. Each operation can be scripted
 * per test as SUCCESS, REJECT (a definitive provider rejection) or TIMEOUT
 * (a network failure whose outcome is UNKNOWN to the caller). Blocking latches
 * support the concurrency tests that hold a provider call in flight.
 *
 * <p>Lives in the test sources on purpose: production code must never depend on it.
 */
public class FakeKuaidi100Client extends Kuaidi100ElectronicWaybillClient {

    public enum Mode { SUCCESS, REJECT, TIMEOUT }

    private volatile Mode orderMode = Mode.SUCCESS;
    private volatile Mode cancelMode = Mode.SUCCESS;
    private volatile Mode reprintMode = Mode.SUCCESS;
    private final Map<String, Mode> orderModeByCarrier = new java.util.concurrent.ConcurrentHashMap<>();

    private volatile String nextTrackingNo = "SFV47TEST0001";
    private volatile String nextTaskId = "KD-V47-TEST-1";
    private volatile String nextCarrierOrderNo = "SF-CARRIER-ORDER-1";
    private volatile String nextLabelUrl;
    private volatile String rejectCode = "40001";
    private volatile String rejectMessage = "fake provider rejected";

    private final AtomicInteger orderCalls = new AtomicInteger();
    private final AtomicInteger cancelCalls = new AtomicInteger();
    private final AtomicInteger reprintCalls = new AtomicInteger();
    private final List<Map<String, Object>> orderParameters = new ArrayList<>();

    private volatile CountDownLatch orderEntered = new CountDownLatch(0);
    private volatile CountDownLatch orderRelease = new CountDownLatch(0);
    private volatile CountDownLatch cancelEntered = new CountDownLatch(0);
    private volatile CountDownLatch cancelRelease = new CountDownLatch(0);

    public FakeKuaidi100Client() {
        super(false, "", "", "https://api.kuaidi100.com/label/order",
                "https://api.kuaidi100.com/label/order",
                "https://api.kuaidi100.com/label/order", new ObjectMapper());
    }

    @Override
    public boolean enabled() {
        return true;
    }

    public void setOrderMode(Mode mode) { this.orderMode = mode; }
    public void setOrderModeForCarrier(String carrierCode, Mode mode) {
        if (carrierCode == null) {
            this.orderMode = mode;
        } else {
            orderModeByCarrier.put(carrierCode, mode);
        }
    }
    public void setCancelMode(Mode mode) { this.cancelMode = mode; }
    public void setReprintMode(Mode mode) { this.reprintMode = mode; }
    public void setNextTrackingNo(String trackingNo) { this.nextTrackingNo = trackingNo; }
    public void setNextTaskId(String taskId) { this.nextTaskId = taskId; }
    public void setNextCarrierOrderNo(String carrierOrderNo) { this.nextCarrierOrderNo = carrierOrderNo; }
    public void setNextLabelUrl(String labelUrl) { this.nextLabelUrl = labelUrl; }
    public void setReject(String code, String message) {
        this.rejectCode = code;
        this.rejectMessage = message;
    }

    public int orderCalls() { return orderCalls.get(); }
    public int cancelCalls() { return cancelCalls.get(); }
    public int reprintCalls() { return reprintCalls.get(); }

    public synchronized List<Map<String, Object>> orderParameters() {
        return List.copyOf(orderParameters);
    }

    public void blockOrder() {
        orderEntered = new CountDownLatch(1);
        orderRelease = new CountDownLatch(1);
    }

    public boolean awaitOrder() throws InterruptedException {
        return orderEntered.await(15, TimeUnit.SECONDS);
    }

    public void releaseOrder() {
        orderRelease.countDown();
    }

    public void blockCancel() {
        cancelEntered = new CountDownLatch(1);
        cancelRelease = new CountDownLatch(1);
    }

    public boolean awaitCancel() throws InterruptedException {
        return cancelEntered.await(15, TimeUnit.SECONDS);
    }

    public boolean awaitCancel(long timeout, TimeUnit unit) throws InterruptedException {
        return cancelEntered.await(timeout, unit);
    }

    public void releaseCancel() {
        cancelRelease.countDown();
    }

    @Override
    public LabelOrderResponse order(Map<String, Object> parameters) {
        orderCalls.incrementAndGet();
        orderEntered.countDown();
        awaitLatch(orderRelease, "order");
        synchronized (this) {
            orderParameters.add(Map.copyOf(parameters));
        }
        return switch (orderModeByCarrier.getOrDefault(
                String.valueOf(parameters.getOrDefault("kuaidicom", "")), orderMode)) {
            case SUCCESS -> new LabelOrderResponse(
                    nextTrackingNo, nextTaskId, nextCarrierOrderNo, nextLabelUrl,
                    null, null, null, "200", "success");
            case REJECT -> throw new ProviderRejectedException(rejectCode, rejectMessage);
            case TIMEOUT -> throw new IllegalStateException("快递100电子面单网络请求失败；如为下单请求，结果需要人工核对");
        };
    }

    @Override
    public void cancel(Map<String, Object> parameters) {
        cancelCalls.incrementAndGet();
        cancelEntered.countDown();
        awaitLatch(cancelRelease, "cancel");
        switch (cancelMode) {
            case SUCCESS -> { }
            case REJECT -> throw new ProviderRejectedException(rejectCode, rejectMessage);
            case TIMEOUT -> throw new IllegalStateException("快递100电子面单网络请求失败；如为取消请求，结果需要人工核对");
        }
    }

    @Override
    public void reprint(String taskId, String siid) {
        reprintCalls.incrementAndGet();
        switch (reprintMode) {
            case SUCCESS -> { }
            case REJECT -> throw new ProviderRejectedException(rejectCode, rejectMessage);
            case TIMEOUT -> throw new IllegalStateException("快递100电子面单网络请求失败；如为复打请求，结果需要人工核对");
        }
    }

    private static void awaitLatch(CountDownLatch latch, String action) {
        try {
            if (!latch.await(20, TimeUnit.SECONDS)) {
                throw new IllegalStateException("fake provider " + action + " release timeout");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("fake provider " + action + " interrupted", ex);
        }
    }
}
