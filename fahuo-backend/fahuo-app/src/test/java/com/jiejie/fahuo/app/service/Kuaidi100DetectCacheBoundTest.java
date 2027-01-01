package com.jiejie.fahuo.app.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.logistics.FakeKuaidi100ValueAddedClient;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Issue #101 V6-16: the carrier-detect cache must stay bounded in a
 * long-lived process. Expired entries used to linger forever and every new
 * tracking number added a permanent key (unbounded high-cardinality growth).
 */
class Kuaidi100DetectCacheBoundTest {

    private Kuaidi100ValueAddedService service(FakeKuaidi100ValueAddedClient client,
            AtomicLong clock) {
        return new Kuaidi100ValueAddedService(null, client, null, new ObjectMapper(), clock::get);
    }

    @Test
    void detectCacheEvictsEldestBeyondCapacity() {
        FakeKuaidi100ValueAddedClient client = new FakeKuaidi100ValueAddedClient();
        Kuaidi100ValueAddedService service = service(client, new AtomicLong(1_000_000L));
        int max = Kuaidi100ValueAddedService.DETECT_CACHE_MAX_ENTRIES;
        int total = max + 200;
        for (int i = 0; i < total; i++) {
            assertFalse(service.detect("V6BNUM" + i).isEmpty());
        }
        assertEquals(total, client.detectCalls.get());
        assertTrue(service.detectCacheSize() <= max,
                "cache size " + service.detectCacheSize() + " exceeds " + max);

        // The most recent entry is still cached: no new provider call.
        service.detect("V6BNUM" + (total - 1));
        assertEquals(total, client.detectCalls.get());
        // The eldest entry was evicted: detecting it again calls the provider.
        service.detect("V6BNUM0");
        assertEquals(total + 1, client.detectCalls.get());
        assertTrue(service.detectCacheSize() <= max);
    }

    @Test
    void detectCacheExpiresAndSweepsExpiredEntries() {
        FakeKuaidi100ValueAddedClient client = new FakeKuaidi100ValueAddedClient();
        AtomicLong clock = new AtomicLong(1_000_000L);
        Kuaidi100ValueAddedService service = service(client, clock);
        service.detect("SF1234567890");
        service.detect("SF1234567890");
        assertEquals(1, client.detectCalls.get());
        assertEquals(1, service.detectCacheSize());

        // Past the TTL the entry is not served and is swept on the next
        // insert instead of lingering as a permanent key.
        clock.addAndGet(61_000L);
        service.detect("ZTO1234567890");
        assertEquals(2, client.detectCalls.get());
        assertEquals(1, service.detectCacheSize());
        service.detect("SF1234567890");
        assertEquals(3, client.detectCalls.get());
    }

    @Test
    void detectCacheStaysBoundedUnderConcurrentHighCardinality() throws Exception {
        FakeKuaidi100ValueAddedClient client = new FakeKuaidi100ValueAddedClient();
        Kuaidi100ValueAddedService service = service(client, new AtomicLong(1_000_000L));
        int threads = 8;
        int perThread = 400;
        var pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch go = new CountDownLatch(1);
            var futures = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int t = 0; t < threads; t++) {
                int base = t * perThread;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    if (!go.await(10, TimeUnit.SECONDS)) throw new AssertionError("start timeout");
                    for (int i = 0; i < perThread; i++) {
                        assertFalse(service.detect("V6BCONC" + (base + i)).isEmpty());
                        // Repeated hot key interleaved with the cold stream.
                        assertFalse(service.detect("V6BHOTKEY").isEmpty());
                    }
                    return null;
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            go.countDown();
            for (var future : futures) future.get(60, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertTrue(service.detectCacheSize()
                        <= Kuaidi100ValueAddedService.DETECT_CACHE_MAX_ENTRIES,
                "cache size " + service.detectCacheSize() + " exceeds cap");
    }
}
