package com.nexusdb.server;

import com.nexusdb.core.manifest.ChunkRef;
import com.nexusdb.distributed.NodeClient;
import com.nexusdb.distributed.StorageNode;
import com.nexusdb.distributed.Topology;
import com.nexusdb.exception.IntegrityException;
import com.nexusdb.exception.StorageUnavailableException;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(name = "nexus.cluster.enabled", havingValue = "true")
class ClusterOperations {
    record Health(boolean reachable, Instant checkedAt) {}
    record TopologyView(long generation, int virtualNodes, List<StorageNode> nodes, Map<String, Health> observed,
                        List<PlacementRepository.Distribution> distribution) {}

    final PlacementRepository catalog;
    final NodeClient client;
    private final com.nexusdb.distributed.RemoteChunkStore replicas;
    private final io.micrometer.core.instrument.MeterRegistry meters;
    private final Semaphore operations = new Semaphore(1);
    private volatile Map<String, Health> observed = Map.of();

    ClusterOperations(PlacementRepository catalog, NodeClient client, com.nexusdb.distributed.RemoteChunkStore replicas,
                      io.micrometer.core.instrument.MeterRegistry meters) {
        this.catalog = catalog;
        this.client = client;
        this.replicas = replicas;
        this.meters = meters;
        meters.counter("nexus.storage.migrations", "outcome", "failed");
    }

    @Scheduled(fixedDelayString = "${nexus.cluster.health-millis:5000}", initialDelayString = "3000")
    void probe() {
        var current = new java.util.HashMap<String, Health>();
        for (StorageNode node : catalog.topology().nodes().values()) {
            current.put(node.id(), new Health(client.healthy(node), Instant.now()));
        }
        observed = Map.copyOf(current);
    }

    boolean reachable(String node) {
        Health sampled = observed.get(node);
        return sampled == null || sampled.reachable();
    }

    List<String> unreachable() {
        var nodes = observed.entrySet().stream().filter(e -> !e.getValue().reachable()).map(Map.Entry::getKey).toList();
        return nodes.isEmpty() ? List.of("@none") : nodes;
    }

    TopologyView view() {
        Topology topology = catalog.topology();
        return new TopologyView(topology.generation(), topology.virtualNodes(),
                topology.nodes().values().stream().sorted(java.util.Comparator.comparing(StorageNode::id)).toList(),
                observed, catalog.distribution());
    }

    PlacementRepository.Migration run(UUID id) throws IOException {
        if (!operations.tryAcquire()) {
            throw new StorageUnavailableException("A migration is already running");
        }
        try {
            var job = catalog.finish(id, false);
            if (!job.state().equals("PENDING")) {
                return job;
            }
            var target = catalog.topology().nodes().get(job.target());
            if (target == null || target.state() != StorageNode.State.ACTIVE) {
                return catalog.finish(id, false);
            }
            var ref = new ChunkRef(job.hash(), job.size());
            boolean verified;
            try {
                verified = client.presentAndVerified(target, ref);
            } catch (IntegrityException e) {
                verified = false;
            }
            if (!verified) {
                client.repair(target, ref, replicas.read(job.hash(), target.id()));
            }
            var result = catalog.finish(id, true);
            if (result.state().equals("DONE")) {
                meters.counter("nexus.storage.migrations", "outcome", "completed").increment();
            }
            return result;
        } catch (IOException | org.springframework.dao.DataAccessException failure) {
            meters.counter("nexus.storage.migrations", "outcome", "failed").increment();
            throw failure;
        } finally {
            operations.release();
        }
    }
}
