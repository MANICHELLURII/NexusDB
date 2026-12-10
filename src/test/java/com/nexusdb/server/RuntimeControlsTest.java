package com.nexusdb.server;

import tools.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.HttpStatus;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RuntimeControlsTest {
    private final RuntimeLimits limits = new RuntimeLimits(60, 1024, 1, 0, 100, 4, 1, 10, 10, 5, 300);

    @Test
    void transferCapacityIsBoundedAndReleased() throws Exception {
        var settings = new ServerSettings(Path.of("."), 1024, 2, "unused", Duration.ofMinutes(1));
        var transfers = new TransferLimits(settings, limits, new SimpleMeterRegistry());
        UUID owner = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        try (var first = transfers.enter(owner, "upload")) {
            assertEquals(HttpStatus.TOO_MANY_REQUESTS,
                    assertThrows(ApiFailure.class, () -> transfers.enter(owner, "download")).status);
            try (var other = transfers.enter(second, "download")) {
                assertEquals(HttpStatus.TOO_MANY_REQUESTS,
                        assertThrows(ApiFailure.class, () -> transfers.enter(UUID.randomUUID(), "upload")).status);
            }
            try (var reused = transfers.enter(second, "upload")) {
                assertNotNull(reused);
            }
        }
        try (var reused = transfers.enter(owner, "download")) {
            assertNotNull(reused);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void cacheCoalescesConcurrentMissesAndScopesByOwnerAndGeneration() throws Exception {
        var redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> operations = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(operations);
        var registry = new SimpleMeterRegistry();
        var cache = new MetadataCache(redis, tools.jackson.databind.json.JsonMapper.builder().findAndAddModules().build(),
                limits, registry, new StoreNamespace("test:"));
        UUID owner = UUID.randomUUID();
        UUID object = UUID.randomUUID();
        var key = MetadataCache.Key.object(owner, object, 0);
        var old = new ServerMetadata.ObjectInfo(object, "object", null, Instant.EPOCH);
        var current = new ServerMetadata.ObjectInfo(object, "object", UUID.randomUUID(), Instant.EPOCH);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();

        try (var pool = Executors.newFixedThreadPool(8)) {
            var responses = new ArrayList<java.util.concurrent.Future<ServerMetadata.ObjectInfo>>();
            for (int index = 0; index < 8; index++) {
                responses.add(pool.submit(() -> cache.get(key, ServerMetadata.ObjectInfo.class, () -> {
                    calls.incrementAndGet();
                    started.countDown();
                    try {
                        if (!release.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Reader timed out");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                    return old;
                })));
            }
            assertTrue(started.await(5, TimeUnit.SECONDS));
            release.countDown();
            for (var response : responses) {
                assertEquals(old, response.get(5, TimeUnit.SECONDS));
            }
        }
        assertEquals(1, calls.get());
        assertEquals(1, registry.counter("nexus.cache.miss", "kind", "OBJECT", "tier", "redis").count());
        assertEquals(7, registry.counter("nexus.cache.hit", "kind", "OBJECT", "tier", "local").count());
        assertEquals(current, cache.get(MetadataCache.Key.object(owner, object, 1),
                ServerMetadata.ObjectInfo.class, () -> current));
        assertEquals(current, cache.get(MetadataCache.Key.object(UUID.randomUUID(), object, 0),
                ServerMetadata.ObjectInfo.class, () -> current));
    }
}
