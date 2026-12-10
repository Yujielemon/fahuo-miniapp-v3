package com.jiejie.fahuo.app.logistics;

import com.jiejie.fahuo.app.wechat.WechatLogisticsGateway.Track;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * V47 test double for the Kuaidi100 track query/subscribe gateway.
 *
 * <p>Never touches the real Kuaidi100 API and consumes no real test quota.
 * Query results and subscribe failures are scripted per test; a blocking
 * latch lets the callback-vs-manual-query concurrency test hold a query
 * in flight. Lives in the test sources on purpose.
 */
public class FakeKuaidi100LogisticsGateway implements Kuaidi100LogisticsGateway {

    private volatile List<Track> tracksToReturn = List.of(
            new Track(1_700_000_000L, 1, "fake track event"));
    private volatile RuntimeException queryFailure;
    private volatile RuntimeException subscribeFailure;

    private final AtomicInteger queryCalls = new AtomicInteger();
    private final AtomicInteger subscribeCalls = new AtomicInteger();
    private volatile CountDownLatch queryEntered = new CountDownLatch(0);
    private volatile CountDownLatch queryRelease = new CountDownLatch(0);

    @Override
    public boolean enabled() {
        return true;
    }

    @Override
    public boolean subscriptionEnabled() {
        return true;
    }

    @Override
    public boolean callbackEnabled() {
        return true;
    }

    public void setTracksToReturn(List<Track> tracks) {
        this.tracksToReturn = tracks == null ? List.of() : List.copyOf(tracks);
    }

    public void setQueryFailure(RuntimeException failure) {
        this.queryFailure = failure;
    }

    public void setSubscribeFailure(RuntimeException failure) {
        this.subscribeFailure = failure;
    }

    public int queryCalls() {
        return queryCalls.get();
    }

    public int subscribeCalls() {
        return subscribeCalls.get();
    }

    public void blockQuery() {
        queryEntered = new CountDownLatch(1);
        queryRelease = new CountDownLatch(1);
    }

    public boolean awaitQuery() throws InterruptedException {
        return queryEntered.await(15, TimeUnit.SECONDS);
    }

    public void releaseQuery() {
        queryRelease.countDown();
    }

    @Override
    public List<Track> query(String carrierCode, String trackingNo, String recipientPhone) {
        queryCalls.incrementAndGet();
        queryEntered.countDown();
        try {
            if (!queryRelease.await(20, TimeUnit.SECONDS)) {
                throw new IllegalStateException("fake gateway query release timeout");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("fake gateway query interrupted", ex);
        }
        if (queryFailure != null) {
            throw queryFailure;
        }
        return tracksToReturn;
    }

    @Override
    public void subscribe(String carrierCode, String trackingNo, String recipientPhone, String toAddress) {
        subscribeCalls.incrementAndGet();
        if (subscribeFailure != null) {
            throw subscribeFailure;
        }
    }

    @Override
    public boolean verifyCallbackSign(String rawParam, String sign) {
        return true;
    }

    @Override
    public CallbackPayload parseCallback(String rawParam) {
        throw new UnsupportedOperationException("test uses applyKuaidi100Callback directly");
    }
}
