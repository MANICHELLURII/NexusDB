package com.nexusdb.operations;

import tools.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/** Bounded, best-effort OTLP/HTTP JSON traces. Only fixed operation names and status codes are exported. */
public final class RequestTracing {
    private static final ThreadLocal<Scope> CURRENT = new ThreadLocal<>();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ArrayBlockingQueue<Finished> QUEUE = new ArrayBlockingQueue<>(1024);
    private static final LongAdder DROPPED = new LongAdder();
    private static final String COORDINATOR = "nexusdb-coordinator";
    private static final String NODE = "nexusdb-storage-node";
    private static final URI ENDPOINT = endpoint(System.getenv("NEXUS_OTLP_TRACES_ENDPOINT"));
    private static final double SAMPLE = sample(System.getenv().getOrDefault("NEXUS_TRACE_SAMPLE", "0.1"));

    static {
        if (ENDPOINT != null) {
            Thread.ofPlatform().daemon().name("nexus-otlp").start(RequestTracing::export);
        }
    }

    private RequestTracing() {}

    public static Scope ingress(String operation) {
        return new Scope(COORDINATOR, operation, 2, id(), "", ENDPOINT != null && ThreadLocalRandom.current().nextDouble() < SAMPLE);
    }

    public static Scope node(String operation, String parent) {
        if (parent != null && parent.matches("00-[0-9a-f]{32}-[0-9a-f]{16}-0[01]")
                && !parent.substring(3, 35).equals("0".repeat(32))
                && !parent.substring(36, 52).equals("0".repeat(16))) {
            return new Scope(NODE, operation, 2, parent.substring(3, 35), parent.substring(36, 52), parent.endsWith("1"));
        }
        return new Scope(NODE, operation, 2, id(), "", false);
    }

    public static Scope client(String operation) {
        var parent = CURRENT.get();
        return parent == null ? new Scope(COORDINATOR, operation, 3, id(), "", false)
                : new Scope(COORDINATOR, operation, 3, parent.traceId, parent.spanId, parent.sampled);
    }

    public static <T> Callable<T> propagate(Callable<T> task) {
        var parent = CURRENT.get();
        return () -> {
            var previous = CURRENT.get();
            set(parent);
            try {
                return task.call();
            } finally {
                set(previous);
            }
        };
    }

    public static long dropped() {
        return DROPPED.sum();
    }

    public static final class Scope implements AutoCloseable {
        private final String service;
        private final String operation;
        private final int kind;
        private final String traceId;
        private final String spanId = id().substring(0, 16);
        private final String parentId;
        private final boolean sampled;
        private final Scope previous = CURRENT.get();
        private final long start = epochNanos();
        private final long elapsedFrom = System.nanoTime();
        private int status = 500;

        private Scope(String service, String operation, int kind, String traceId, String parentId, boolean sampled) {
            this.service = service;
            this.operation = operation;
            this.kind = kind;
            this.traceId = traceId;
            this.parentId = parentId;
            this.sampled = sampled;
            set(this);
        }

        public String traceId() {
            return traceId;
        }

        public String header() {
            return "00-" + traceId + "-" + spanId + (sampled ? "-01" : "-00");
        }

        public void status(int status) {
            this.status = status < 100 ? 500 : status;
        }

        @Override
        public void close() {
            long elapsed = System.nanoTime() - elapsedFrom;
            if (kind == 2) {
                LoggerFactory.getLogger("nexus.requests").atInfo()
                        .addKeyValue("operation", operation).addKeyValue("status", status)
                        .addKeyValue("duration_ms", elapsed / 1_000_000).log("request_completed");
            }
            if (sampled && ENDPOINT != null && !QUEUE.offer(new Finished(service, operation, kind, traceId,
                    spanId, parentId, start, start + elapsed, status))) {
                DROPPED.increment();
            }
            set(previous);
        }
    }

    private record Finished(String service, String operation, int kind, String traceId, String spanId,
                            String parent, long start, long end, int status) {
        Map<String, ?> resourceSpan() {
            var span = new java.util.HashMap<String, Object>();
            span.put("traceId", traceId);
            span.put("spanId", spanId);
            if (!parent.isEmpty()) {
                span.put("parentSpanId", parent);
            }
            span.put("name", operation);
            span.put("kind", kind);
            span.put("startTimeUnixNano", Long.toString(start));
            span.put("endTimeUnixNano", Long.toString(end));
            span.put("attributes", List.of(Map.of("key", "http.response.status_code", "value", Map.of("intValue", status))));
            if (status >= 500) {
                span.put("status", Map.of("code", 2));
            }
            return Map.of("resource", Map.of("attributes", List.of(Map.of("key", "service.name",
                    "value", Map.of("stringValue", service)))), "scopeSpans", List.of(Map.of("spans", List.of(span))));
        }
    }

    private static void export() {
        try (var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()) {
            while (!Thread.currentThread().isInterrupted()) {
                var batch = new ArrayList<Finished>(64);
                batch.add(QUEUE.take());
                QUEUE.drainTo(batch, 63);
                try {
                    String payload = JSON.writeValueAsString(Map.of("resourceSpans", batch.stream().map(Finished::resourceSpan).toList()));
                    var request = HttpRequest.newBuilder(ENDPOINT).timeout(Duration.ofSeconds(3))
                            .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(payload)).build();
                    int status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
                    if (status != 200) {
                        DROPPED.add(batch.size());
                    }
                } catch (java.io.IOException e) {
                    DROPPED.add(batch.size());
                    TimeUnit.MILLISECONDS.sleep(250);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void set(Scope scope) {
        if (scope == null) {
            CURRENT.remove();
            MDC.remove("trace_id");
            MDC.remove("span_id");
        } else {
            CURRENT.set(scope);
            MDC.put("trace_id", scope.traceId);
            MDC.put("span_id", scope.spanId);
        }
    }

    private static String id() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    private static long epochNanos() {
        var now = Instant.now();
        return now.getEpochSecond() * 1_000_000_000L + now.getNano();
    }

    private static URI endpoint(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        URI endpoint = URI.create(value);
        if (!List.of("http", "https").contains(endpoint.getScheme()) || endpoint.getHost() == null
                || endpoint.getUserInfo() != null || endpoint.getQuery() != null || endpoint.getFragment() != null) {
            throw new IllegalArgumentException("Invalid OTLP trace endpoint");
        }
        return endpoint;
    }

    private static double sample(String value) {
        double parsed = Double.parseDouble(value);
        if (!(parsed >= 0 && parsed <= 1)) {
            throw new IllegalArgumentException("Trace sample rate must be between zero and one");
        }
        return parsed;
    }
}
