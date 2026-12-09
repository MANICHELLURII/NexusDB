package com.nexusdb.server;

import com.nexusdb.distributed.NodeClient;
import com.nexusdb.distributed.PlacementCatalog.ReplicaState;
import com.nexusdb.distributed.StorageNode;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Semaphore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

@Service
@ConditionalOnProperty(name = "nexus.cluster.enabled", havingValue = "true")
class GarbageCollector {
    record Report(boolean dryRun, int observed, int eligible, int deleted, long reclaimedBytes, int failures,
                  List<String> unavailableNodes) {}

    private final SweepCatalog sweep;
    private final PlacementRepository placements;
    private final NodeClient client;
    private final ClusterSettings settings;
    private final Path root;
    private final Semaphore running = new Semaphore(1);

    GarbageCollector(SweepCatalog sweep, PlacementRepository placements, NodeClient client,
                     ClusterSettings settings, ServerSettings server) {
        this.sweep = sweep;
        this.placements = placements;
        this.client = client;
        this.settings = settings;
        this.root = server.storageRoot().toAbsolutePath();
    }

    Report collect(boolean dryRun, int limit) throws IOException {
        if (!running.tryAcquire()) {
            throw new ApiFailure(HttpStatus.CONFLICT, "A garbage collection pass is already running");
        }
        try {
            if (!dryRun && (!settings.maintenance() || !placements.inMaintenance())) {
                throw new ApiFailure(HttpStatus.CONFLICT, "Destructive collection requires maintenance mode");
            }
            var unavailable = new java.util.ArrayList<String>();
            var topology = placements.topology();
            if (!dryRun) {
                for (var node : topology.nodes().values()) {
                    if (!client.maintenance(node)) {
                        throw new ApiFailure(HttpStatus.CONFLICT, "All registered nodes must be write-blocked for collection");
                    }
                }
            }
            int observed = 0;
            for (var node : topology.nodes().values()) {
                try {
                    for (var entry : client.inventory(node)) {
                        String kind = entry.stagingUpdatedMillis() == null ? "CHUNK" : "STAGE";
                        if (sweep.candidate(node.id(), kind, entry.name())) {
                            sweep.mark(node.id(), kind, entry.name(), entry.updatedMillis());
                            observed++;
                        }
                    }
                } catch (IOException e) {
                    unavailable.add(node.id());
                }
            }
            for (String directory : List.of("download-spool", "migration-spool")) {
                Path path = root.resolve(directory);
                if (Files.isDirectory(path, NOFOLLOW_LINKS)) {
                    try (var files = Files.list(path)) {
                        for (var file : (Iterable<Path>) files::iterator) {
                            String item = directory + "/" + file.getFileName();
                            if (SweepCatalog.localStage(item) && Files.isRegularFile(file, NOFOLLOW_LINKS)) {
                                try {
                                    sweep.mark("@coordinator", "STAGE", item,
                                            Files.getLastModifiedTime(file, NOFOLLOW_LINKS).toMillis());
                                    observed++;
                                } catch (java.nio.file.NoSuchFileException ignored) {
                                    // An active transfer closed its spool during discovery.
                                }
                            }
                        }
                    }
                }
            }

            var eligible = sweep.eligible(limit);
            int deleted = 0;
            int failures = 0;
            long reclaimed = 0;
            if (!dryRun) {
                for (var item : eligible) {
                    var outcome = sweep.delete(item);
                    if (outcome.completed()) {
                        deleted++;
                        reclaimed += outcome.reclaimed();
                    } else if (outcome.failed()) {
                        failures++;
                    }
                }
            }
            return new Report(dryRun, observed, eligible.size(), deleted, reclaimed, failures, List.copyOf(unavailable));
        } finally {
            running.release();
        }
    }
}

@Service
@ConditionalOnProperty(name = "nexus.cluster.enabled", havingValue = "true")
class SweepCatalog {
    record Item(String node, String kind, String name, long stamp) {}
    record Result(boolean completed, boolean failed, long reclaimed) {}

    private final JdbcClient sql;
    private final PlacementRepository placements;
    private final NodeClient client;
    private final ClusterSettings settings;
    private final Path root;
    private final MeterRegistry meters;

    SweepCatalog(JdbcClient sql, PlacementRepository placements, NodeClient client, ClusterSettings settings,
                 ServerSettings server, MeterRegistry meters) {
        this.sql = sql;
        this.placements = placements;
        this.client = client;
        this.settings = settings;
        this.root = server.storageRoot().toAbsolutePath();
        this.meters = meters;
    }

    boolean candidate(String node, String kind, String name) {
        if (kind.equals("STAGE")) {
            return true;
        }
        if (protectedByJob(name)) {
            return false;
        }
        if (!referenced(name)) {
            return true;
        }
        var primary = placements.locate(name);
        return primary.isPresent() && !primary.get().node().id().equals(node)
                && placements.topology().route(name, settings.replicationFactor()).stream()
                .noneMatch(target -> target.id().equals(node));
    }

    void mark(String node, String kind, String item, long stamp) {
        sql.sql("""
                INSERT INTO gc_candidates(node_id,kind,item,file_stamp) VALUES(:node,:kind,:item,:stamp)
                ON CONFLICT(node_id,kind,item) DO UPDATE SET last_seen=now(),
                    first_seen=CASE WHEN gc_candidates.file_stamp<>EXCLUDED.file_stamp
                                      OR gc_candidates.completed_at IS NOT NULL THEN now()
                                    ELSE gc_candidates.first_seen END,
                    completed_at=null, file_stamp=EXCLUDED.file_stamp
                """).param("node", node).param("kind", kind).param("item", item).param("stamp", stamp).update();
    }

    List<Item> eligible(int limit) {
        return sql.sql("""
                SELECT node_id,kind,item,file_stamp FROM gc_candidates WHERE completed_at IS NULL
                AND first_seen <= now()-make_interval(secs=>:grace)
                AND file_stamp <= extract(epoch from now()-make_interval(secs=>:grace))*1000
                ORDER BY first_seen,node_id,item LIMIT :limit
                """).param("grace", settings.gcGraceSeconds()).param("limit", limit)
                .query((row, i) -> new Item(row.getString(1), row.getString(2), row.getString(3), row.getLong(4))).list();
    }

    @Transactional
    public Result delete(Item item) {
        // Exclusive even between sweeping workers. The lock spans the recheck and the bounded node RPC.
        placements.lock(true);
        if (!settings.maintenance() || !placements.inMaintenance()) {
            return new Result(false, false, 0);
        }
        boolean unchanged = sql.sql("""
                SELECT EXISTS(SELECT 1 FROM gc_candidates WHERE node_id=:node AND kind=:kind
                 AND item=:item AND file_stamp=:stamp AND completed_at IS NULL
                 AND first_seen<=now()-make_interval(secs=>:grace))
                """).param("node", item.node()).param("kind", item.kind()).param("item", item.name())
                .param("stamp", item.stamp()).param("grace", settings.gcGraceSeconds()).query(Boolean.class).single();
        if (!unchanged || !candidate(item.node(), item.kind(), item.name())) {
            return new Result(false, false, 0);
        }
        try {
            long removed = item.node().equals("@coordinator") && item.kind().equals("STAGE")
                    ? deleteLocal(item) : deleteRemote(item);
            if (removed < 0) {
                return new Result(false, false, 0);
            }
            if (item.kind().equals("CHUNK")) {
                sql.sql("""
                        UPDATE chunk_replicas SET state='MISSING', revision=revision+1, observed_at=now()
                        WHERE hash=:hash AND node_id=:node
                        """).param("hash", item.name()).param("node", item.node()).update();
            }
            audit(item, "DELETED", removed);
            meters.counter("nexus.storage.gc.reclaimed.bytes").increment(removed);
            return new Result(true, false, removed);
        } catch (IOException e) {
            audit(item, "FAILED", 0);
            return new Result(false, true, 0);
        }
    }

    private long deleteRemote(Item item) throws IOException {
        var node = placements.topology().nodes().get(item.node());
        if (node == null) {
            return -1;
        }
        if (!client.maintenance(node)) {
            throw new IOException("Node is not write-blocked");
        }
        if (item.kind().equals("CHUNK") && referenced(item.name())) {
            int verified = 0;
            for (var replica : placements.replicas(item.name())) {
                if (!replica.node().id().equals(item.node()) && replica.state() == ReplicaState.READY
                        && replica.node().state() != StorageNode.State.UNAVAILABLE) {
                    try {
                        if (client.presentAndVerified(replica.node(), replica.chunk())) {
                            verified++;
                        }
                    } catch (IOException ignored) {
                        // Unverified alternatives never contribute to the deletion threshold.
                    }
                    if (verified >= settings.replicationFactor()) {
                        break;
                    }
                }
            }
            if (verified < settings.replicationFactor()) {
                return -1;
            }
        }
        return client.delete(node, item.kind(), item.name());
    }

    private long deleteLocal(Item item) throws IOException {
        if (!localStage(item.name())) {
            return -1;
        }
        Path path = root.resolve(item.name());
        try {
            var attributes = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class, NOFOLLOW_LINKS);
            if (!attributes.isRegularFile() || attributes.lastModifiedTime().toMillis() != item.stamp()) {
                return -1;
            }
            return Files.deleteIfExists(path) ? attributes.size() : 0;
        } catch (java.nio.file.NoSuchFileException e) {
            return 0;
        }
    }

    static boolean localStage(String item) {
        return item.matches("(download-spool/download-|migration-spool/[.]pending-)[0-9]+[.]tmp");
    }

    private boolean referenced(String hash) {
        return sql.sql("SELECT EXISTS(SELECT 1 FROM manifest_chunks WHERE chunk_hash=:hash)")
                .param("hash", hash).query(Boolean.class).single();
    }

    private boolean protectedByJob(String hash) {
        return sql.sql("""
                SELECT EXISTS(SELECT 1 FROM chunk_migrations WHERE hash=:hash AND state='PENDING')
                    OR EXISTS(SELECT 1 FROM replica_repairs WHERE hash=:hash AND state IN ('QUEUED','RUNNING'))
                """).param("hash", hash).query(Boolean.class).single();
    }

    private void audit(Item item, String outcome, long bytes) {
        sql.sql("""
                UPDATE gc_candidates SET attempts=attempts+1, reclaimed=:bytes,
                 completed_at=CASE WHEN :outcome='DELETED' THEN now() ELSE null END,
                 last_error=CASE WHEN :outcome='FAILED' THEN 'DELETE_FAILED' ELSE null END
                WHERE node_id=:node AND kind=:kind AND item=:item
                """).param("node", item.node()).param("kind", item.kind()).param("item", item.name())
                .param("outcome", outcome).param("bytes", bytes).update();
        sql.sql("""
                INSERT INTO gc_audit(node_id,kind,item,outcome,reclaimed) VALUES(:node,:kind,:item,:outcome,:bytes)
                """).param("node", item.node()).param("kind", item.kind()).param("item", item.name())
                .param("outcome", outcome).param("bytes", bytes).update();
        meters.counter("nexus.storage.gc.deletions", "outcome", outcome).increment();
    }
}
