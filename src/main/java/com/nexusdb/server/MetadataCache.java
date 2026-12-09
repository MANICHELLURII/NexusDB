package com.nexusdb.server;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
class MetadataCache {
    private static final int MAX_ENTRY = 64 * 1024;

    enum Kind { OBJECT, HISTORY, VERSION }

    record Key(Kind kind, UUID owner, UUID object, String suffix) {
        static Key object(UUID owner, UUID object, long generation) {
            return new Key(Kind.OBJECT, owner, object, Long.toString(generation));
        }
    }

    record HeadAdvanced(UUID owner, UUID object, long previousGeneration) {}
    private record Entry(Object value, int weight) {}

    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final Cache<Key, Entry> local;
    private final Duration ttl;
    private final MeterRegistry meters;
    private final StoreNamespace namespace;

    MetadataCache(StringRedisTemplate redis, ObjectMapper json, RuntimeLimits limits,
                  MeterRegistry meters, StoreNamespace namespace) {
        this.redis = redis;
        this.json = json;
        this.meters = meters;
        this.namespace = namespace;
        ttl = Duration.ofSeconds(limits.cacheTtlSeconds());
        local = Caffeine.newBuilder().maximumWeight(limits.cacheLocalKib() * 1024L)
                .weigher((Key key, Entry entry) -> entry.weight())
                .expireAfterWrite(Duration.ofSeconds(Math.min(15, limits.cacheTtlSeconds())))
                .evictionListener((Key key, Entry entry, com.github.benmanes.caffeine.cache.RemovalCause cause) ->
                        meters.counter("nexus.cache.eviction", "cause", cause.name()).increment())
                .build();
    }

    <T> T get(Key key, Class<T> type, Supplier<T> load) {
        return get(key, json.constructType(type), load);
    }

    JavaType historyType() {
        return json.getTypeFactory().constructParametricType(ServerMetadata.Page.class, ServerMetadata.VersionInfo.class);
    }

    @SuppressWarnings("unchecked")
    <T> T get(Key key, JavaType type, Supplier<T> load) {
        var loaded = new AtomicBoolean();
        Entry entry = local.get(key, ignored -> {
            loaded.set(true);
            return readThrough(key, type, load);
        });
        if (!loaded.get()) {
            count("hit", key, "local");
        }
        return (T) entry.value();
    }

    private <T> Entry readThrough(Key key, JavaType type, Supplier<T> load) {
        String redisKey = redisKey(key);
        try {
            String value = redis.opsForValue().get(redisKey);
            if (value != null && value.length() <= MAX_ENTRY) {
                Object decoded = json.readValue(value, type);
                if (decoded != null) {
                    count("hit", key, "redis");
                    return new Entry(decoded, weight(value));
                }
            }
        } catch (DataAccessException | JsonProcessingException e) {
            count("error", key, "read");
        }
        count("miss", key, "redis");
        T value = meters.timer("nexus.cache.load", "kind", key.kind().name()).record(load);
        try {
            String encoded = json.writeValueAsString(value);
            if (weight(encoded) <= MAX_ENTRY) {
                redis.opsForValue().set(redisKey, encoded, ttl);
                return new Entry(value, weight(encoded));
            }
            return new Entry(value, Integer.MAX_VALUE);
        } catch (JsonProcessingException | DataAccessException e) {
            count("error", key, "write");
            // Preserve the short local cache during Redis outages, with a conservative weight.
            return new Entry(value, MAX_ENTRY);
        }
    }

    @TransactionalEventListener
    void invalidate(HeadAdvanced event) {
        Key previous = Key.object(event.owner(), event.object(), event.previousGeneration());
        local.invalidate(previous);
        try {
            redis.delete(redisKey(previous));
            count("invalidation", previous, "redis");
        } catch (DataAccessException e) {
            count("error", previous, "invalidate");
        }
    }

    private String redisKey(Key key) {
        return namespace.prefix() + "cache:" + key.kind() + ":" + key.owner() + ":" + key.object() + ":" + key.suffix();
    }

    private void count(String metric, Key key, String tier) {
        meters.counter("nexus.cache." + metric, "kind", key.kind().name(), "tier", tier).increment();
    }

    private static int weight(String encoded) {
        // Bound the serialized UTF-16 representation plus a fixed key/entry overhead estimate.
        return 256 + encoded.length() * 2;
    }
}
