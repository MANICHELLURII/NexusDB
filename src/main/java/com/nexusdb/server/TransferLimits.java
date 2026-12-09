package com.nexusdb.server;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.io.InterruptedIOException;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
class TransferLimits {
    private final RuntimeLimits limits;
    private final MeterRegistry metrics;
    private final Semaphore active;
    private final Semaphore admitted;
    private final ConcurrentHashMap<UUID, Integer> users = new ConcurrentHashMap<>();

    TransferLimits(ServerSettings settings, RuntimeLimits limits, MeterRegistry metrics) {
        int maximum = settings.maxConcurrentTransfers();
        this.limits = limits;
        this.metrics = metrics;
        active = new Semaphore(maximum, true);
        admitted = new Semaphore(maximum + limits.transferQueue());
        metrics.gauge("nexus.storage.transfers.available", active, Semaphore::availablePermits);
        metrics.gauge("nexus.storage.transfers.waiting", active, Semaphore::getQueueLength);
    }

    Slot enter(UUID user, String direction) throws InterruptedIOException {
        if (!admitted.tryAcquire()) {
            throw overloaded(direction, "queue");
        }
        boolean acquired = false;
        boolean handedOff = false;
        try {
            acquired = active.tryAcquire(limits.transferWaitMillis(), TimeUnit.MILLISECONDS);
            if (!acquired) {
                throw overloaded(direction, "timeout");
            }
            boolean[] accepted = {false};
            users.compute(user, (key, count) -> {
                if (count == null || count < limits.perUserTransfers()) {
                    accepted[0] = true;
                    return count == null ? 1 : count + 1;
                }
                return count;
            });
            if (!accepted[0]) {
                throw overloaded(direction, "user");
            }
            handedOff = true;
            Timer.Sample sample = Timer.start(metrics);
            return () -> {
                try {
                    sample.stop(metrics.timer("nexus.storage.transfer", "direction", direction));
                } finally {
                    users.computeIfPresent(user, (key, count) -> count == 1 ? null : count - 1);
                    active.release();
                    admitted.release();
                }
            };
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            var failure = new InterruptedIOException("Interrupted waiting for a transfer slot");
            failure.initCause(e);
            throw failure;
        } finally {
            if (!handedOff) {
                if (acquired) {
                    active.release();
                }
                admitted.release();
            }
        }
    }

    private ApiFailure overloaded(String direction, String reason) {
        metrics.counter("nexus.storage.rejected", "direction", direction, "reason", reason).increment();
        return new ApiFailure(HttpStatus.TOO_MANY_REQUESTS, "Transfer capacity exceeded");
    }

    @FunctionalInterface
    interface Slot extends AutoCloseable {
        @Override
        void close();
    }
}
