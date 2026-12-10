package com.nexusdb.server;

import com.nexusdb.operations.RequestTracing;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class StoreTelemetry {
    private static final List<String> GAUGES = List.of("postgres.up", "redis.up", "replicas.ready",
            "replicas.unhealthy", "chunks.under.replicated", "repairs.backlog", "repairs.failed",
            "migrations.pending", "migrations.done", "logical.bytes", "unique.bytes",
            "dedup.saved.bytes", "replica.catalog.bytes", "replication.extra.bytes", "maintenance");
    private final JdbcClient jdbc;
    private final StringRedisTemplate redis;
    private final ObjectProvider<ClusterOperations> cluster;
    private volatile Map<String, Long> snapshot = Map.of();

    StoreTelemetry(JdbcClient jdbc, StringRedisTemplate redis, ObjectProvider<ClusterOperations> cluster,
                   MeterRegistry registry) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.cluster = cluster;
        GAUGES.forEach(name -> Gauge.builder("nexus.store." + name, this,
                store -> store.snapshot.getOrDefault(name, -1L)).register(registry));
        Gauge.builder("nexus.trace.dropped", RequestTracing::dropped).register(registry);
    }

    @Scheduled(fixedDelayString = "${nexus.telemetry.interval-ms:15000}", initialDelay = 1000)
    void sample() {
        var next = new HashMap<String, Long>();
        try {
            var ops = cluster.getIfAvailable();
            var failed = ops == null ? List.of("@none") : ops.unreachable();
            jdbc.sql("""
                    WITH live AS (SELECT DISTINCT chunk_hash AS hash FROM manifest_chunks),
                    health AS (
                        SELECT l.hash, count(r.node_id) FILTER (WHERE r.state='READY'
                              AND n.state<>'UNAVAILABLE' AND n.id NOT IN (:failed)) AS copies
                        FROM live l LEFT JOIN chunk_replicas r ON r.hash=l.hash
                        LEFT JOIN storage_nodes n ON n.id=r.node_id GROUP BY l.hash
                    ), bytes AS (
                        SELECT
                            (SELECT coalesce(sum(m.size),0) FROM versions v JOIN manifests m ON m.id=v.manifest_id) logical,
                            (SELECT coalesce(sum(c.size),0) FROM live l JOIN chunks c ON c.hash=l.hash) unique_size,
                            (SELECT coalesce(sum(c.size),0) FROM live l JOIN chunks c ON c.hash=l.hash
                             JOIN chunk_replicas r ON r.hash=l.hash WHERE r.state='READY') replicas
                    )
                    SELECT logical, unique_size, replicas, payload_mode, maintenance,
                        (SELECT count(*) FROM health WHERE copies<replication_factor) under_rep,
                        (SELECT count(*) FROM chunk_replicas WHERE state='READY') ready,
                        (SELECT count(*) FROM chunk_replicas WHERE state<>'READY') unhealthy,
                        (SELECT count(*) FROM replica_repairs WHERE state IN ('QUEUED','RUNNING')) repair_backlog,
                        (SELECT count(*) FROM replica_repairs WHERE state='FAILED') repairs_failed,
                        (SELECT count(*) FROM chunk_migrations WHERE state='PENDING') migrations_pending,
                        (SELECT count(*) FROM chunk_migrations WHERE state='DONE') migrations_done
                    FROM store_identity CROSS JOIN bytes WHERE singleton
                    """).param("failed", failed).query((row, index) -> {
                long logical = row.getLong("logical");
                long unique = row.getLong("unique_size");
                long replicas = row.getLong("replicas");
                next.put("logical.bytes", logical);
                next.put("unique.bytes", unique);
                next.put("dedup.saved.bytes", Math.max(0, logical - unique));
                next.put("replica.catalog.bytes", replicas);
                next.put("replication.extra.bytes", Math.max(0, replicas - unique));
                next.put("chunks.under.replicated", row.getLong("under_rep"));
                next.put("replicas.ready", row.getLong("ready"));
                next.put("replicas.unhealthy", row.getLong("unhealthy"));
                next.put("repairs.backlog", row.getLong("repair_backlog"));
                next.put("repairs.failed", row.getLong("repairs_failed"));
                next.put("migrations.pending", row.getLong("migrations_pending"));
                next.put("migrations.done", row.getLong("migrations_done"));
                next.put("maintenance", row.getBoolean("maintenance") ? 1L : 0L);
                return true;
            }).list();
            next.put("postgres.up", 1L);
        } catch (org.springframework.dao.DataAccessException e) {
            next.put("postgres.up", 0L);
        }
        try {
            String pong = redis.execute((org.springframework.data.redis.core.RedisCallback<String>) connection -> connection.ping());
            next.put("redis.up", "PONG".equals(pong) ? 1L : 0L);
        } catch (org.springframework.dao.DataAccessException e) {
            next.put("redis.up", 0L);
        }
        snapshot = Map.copyOf(next);
    }
}
