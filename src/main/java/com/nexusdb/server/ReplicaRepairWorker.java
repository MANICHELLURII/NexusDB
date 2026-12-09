package com.nexusdb.server;

import com.nexusdb.core.manifest.ChunkRef;
import com.nexusdb.distributed.NodeClient;
import com.nexusdb.distributed.PlacementCatalog.ReplicaState;
import com.nexusdb.distributed.RemoteChunkStore;
import com.nexusdb.distributed.StorageNode;
import com.nexusdb.exception.IntegrityException;
import com.nexusdb.exception.StorageUnavailableException;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.util.HashMap;
import java.util.concurrent.Semaphore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(name = "nexus.cluster.enabled", havingValue = "true")
class ReplicaRepairWorker {
    private final RepairRepository jobs;
    private final PlacementRepository catalog;
    private final RemoteChunkStore chunks;
    private final NodeClient client;
    private final ClusterSettings settings;
    private final ClusterOperations cluster;
    private final MeterRegistry meters;
    private final Semaphore running = new Semaphore(1);
    private String cursor = "";

    ReplicaRepairWorker(RepairRepository jobs, PlacementRepository catalog, RemoteChunkStore chunks,
                        NodeClient client, ClusterSettings settings, ClusterOperations cluster, MeterRegistry meters) {
        this.jobs = jobs;
        this.catalog = catalog;
        this.chunks = chunks;
        this.client = client;
        this.settings = settings;
        this.cluster = cluster;
        this.meters = meters;
    }

    @Scheduled(fixedDelayString = "${nexus.cluster.repair-interval-millis:3000}", initialDelayString = "3000")
    void scheduled() {
        if (settings.repairEnabled() && !settings.maintenance()) {
            tick();
        }
    }

    int tick() {
        if (!running.tryAcquire()) {
            return 0;
        }
        try {
            if (catalog.inMaintenance()) {
                return 0;
            }
            discover();
            int completed = 0;
            for (int i = 0; i < 24; i++) {
                var claimed = jobs.claim();
                if (claimed.isEmpty()) {
                    break;
                }
                if (repair(claimed.orElseThrow())) {
                    completed++;
                }
            }
            return completed;
        } finally {
            running.release();
        }
    }

    private void discover() {
        var page = jobs.live(cursor);
        var topology = catalog.topology();
        for (ChunkRef chunk : page) {
            var known = new HashMap<String, ReplicaState>();
            catalog.replicas(chunk.hash()).forEach(replica -> known.put(replica.node().id(), replica.state()));
            var candidates = topology.route(chunk.hash(), topology.nodes().size()).stream()
                    .filter(node -> cluster.reachable(node.id())).limit(settings.replicationFactor()).toList();
            for (StorageNode node : candidates) {
                if (known.get(node.id()) != ReplicaState.READY) {
                    jobs.enqueue(chunk.hash(), node.id(), topology.generation());
                }
            }
        }
        cursor = page.size() == 24 ? page.getLast().hash() : "";
    }

    private boolean repair(RepairRepository.Job job) {
        var sample = io.micrometer.core.instrument.Timer.start(meters);
        try {
            var topology = catalog.topology();
            var node = topology.nodes().get(job.target());
            if (topology.generation() != job.generation() || node == null || node.state() != StorageNode.State.ACTIVE) {
                jobs.complete(job);
                return false;
            }
            var ref = catalog.locate(job.hash()).orElseThrow().chunk();
            boolean verified;
            try {
                verified = client.presentAndVerified(node, ref);
            } catch (IntegrityException e) {
                verified = false;
            }
            if (!verified) {
                byte[] data = chunks.read(job.hash(), job.target());
                client.repair(node, ref, data);
            }
            if (jobs.complete(job)) {
                meters.counter("nexus.storage.repairs", "outcome", "completed").increment();
                meters.counter("nexus.storage.repaired.bytes").increment(ref.size());
                return true;
            }
            return false;
        } catch (IOException e) {
            jobs.fail(job, e instanceof StorageUnavailableException ? "UNAVAILABLE" : "VERIFICATION_FAILED");
            meters.counter("nexus.storage.repairs", "outcome", "failed_attempt").increment();
            return false;
        } finally {
            sample.stop(meters.timer("nexus.storage.repair.duration"));
        }
    }
}
