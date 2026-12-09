package com.nexusdb.server;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.dao.DataAccessException;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
class RequestLimits {
    // Redis TIME gives cooperating processes one clock for refill. 0 allows the request.
    private static final DefaultRedisScript<Long> BUCKET = new DefaultRedisScript<>("""
            local t = redis.call('TIME')
            local now = t[1] * 1000 + math.floor(t[2] / 1000)
            local capacity = tonumber(ARGV[1])
            local rate = tonumber(ARGV[2])
            local state = redis.call('HMGET', KEYS[1], 'tokens', 'time')
            local previous = tonumber(state[2]) or now
            local at = math.max(previous, now)
            local tokens = math.min(capacity, (tonumber(state[1]) or capacity) + (at - previous) * rate / 1000)
            local retry = 0
            if tokens >= 1 then
                tokens = tokens - 1
            else
                retry = math.max(1, math.ceil((1 - tokens) / rate))
            end
            redis.call('HSET', KEYS[1], 'tokens', tokens, 'time', at)
            redis.call('PEXPIRE', KEYS[1], math.ceil(2000 * capacity / rate))
            return retry
            """, Long.class);

    private final StringRedisTemplate redis;
    private final RuntimeLimits limits;
    private final StoreNamespace namespace;
    private final MeterRegistry meter;
    private final AtomicLong retryAt = new AtomicLong();
    private final Cache<String, LocalBucket> fallback = Caffeine.newBuilder().maximumSize(10_000)
            .expireAfterAccess(Duration.ofMinutes(5)).build();
    private final LocalBucket aggregate;

    RequestLimits(StringRedisTemplate redis, RuntimeLimits limits, StoreNamespace namespace, MeterRegistry meter) {
        this.redis = redis;
        this.limits = limits;
        this.namespace = namespace;
        this.meter = meter;
        aggregate = new LocalBucket(limits.outagePerSecond(), limits.outagePerSecond());
    }

    @EventListener(ApplicationReadyEvent.class)
    void warmConnection() {
        try (var connection = redis.getRequiredConnectionFactory().getConnection()) {
            connection.ping();
        } catch (DataAccessException ignored) {
            meter.counter("nexus.rate.decision", "traffic", "startup", "outcome", "redis_error").increment();
        }
    }

    record Decision(HttpStatus status, long retryAfter) {
        static Decision from(long delay) {
            return delay == 0 ? new Decision(null, 0) : new Decision(HttpStatus.TOO_MANY_REQUESTS, delay);
        }
    }

    Decision allow(String key, boolean authentication) {
        String traffic = authentication ? "authentication" : "api";
        long retry = retryAt.get();
        long now = System.nanoTime();
        boolean attempt = retry == 0 || (retry - now <= 0
                && retryAt.compareAndSet(retry, now + Duration.ofSeconds(1).toNanos()));
        if (attempt) {
            try {
                Long delay = redis.execute(BUCKET, List.of(namespace.prefix() + "rate:" + traffic + ":" + key),
                        Integer.toString(authentication ? limits.authBurst() : limits.apiBurst()),
                        Integer.toString(authentication ? limits.authPerSecond() : limits.apiPerSecond()));
                if (delay != null) {
                    retryAt.set(0);
                    count(traffic, delay == 0 ? "allowed" : "rejected");
                    return Decision.from(delay);
                }
            } catch (DataAccessException ignored) {
                // Redis is optional for existing sessions. New authentication fails closed.
            }
            retryAt.set(System.nanoTime() + Duration.ofSeconds(1).toNanos());
            count(traffic, "redis_error");
        }
        if (authentication) {
            count(traffic, "blocked_outage");
            return new Decision(HttpStatus.SERVICE_UNAVAILABLE, 1);
        }
        long delay = aggregate.consume();
        if (delay == 0) {
            int rate = Math.min(limits.apiPerSecond(), limits.outagePerSecond());
            int capacity = Math.min(rate, limits.apiBurst());
            delay = fallback.get(key, ignored -> new LocalBucket(capacity, rate)).consume();
        }
        count(traffic, delay == 0 ? "fallback_allowed" : "fallback_rejected");
        return Decision.from(delay);
    }

    private void count(String traffic, String outcome) {
        meter.counter("nexus.rate.decision", "traffic", traffic, "outcome", outcome).increment();
    }

    private static final class LocalBucket {
        private final int capacity;
        private final int rate;
        private double tokens;
        private long last = System.nanoTime();

        LocalBucket(int capacity, int rate) {
            this.capacity = capacity;
            this.rate = rate;
            tokens = capacity;
        }

        synchronized long consume() {
            long now = System.nanoTime();
            tokens = Math.min(capacity, tokens + (now - last) * (rate / 1_000_000_000.0));
            last = now;
            if (tokens < 1) {
                return Math.max(1, (long) Math.ceil((1 - tokens) / rate));
            }
            tokens--;
            return 0;
        }
    }
}
