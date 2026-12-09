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
    private final java.nio.file.Path migrationDirectory;
    private final Semaphore operations = new Semaphore(1);
    private volatile Map<String, Health> observed = Map.of();

    ClusterOperations(PlacementRepository catalog, NodeClient client, com.nexusdb.distributed.RemoteChunkStore initialized,
                      ServerSettings settings) {
        this.catalog = catalog;
        this.client = client;
        this.migrationDirectory = settings.storageRoot().resolve("migration-spool");
    }

    @Scheduled(fixedDelayString = "${nexus.cluster.health-millis:5000}", initialDelayString = "3000")
    void probe() {
        var current = new java.util.HashMap<String, Health>();
        for (StorageNode node : catalog.topology().nodes().values()) {
            current.put(node.id(), new Health(client.healthy(node), Instant.now()));
        }
        observed = Map.copyOf(current);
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
            var source = catalog.locate(job.hash())
                    .orElseThrow(() -> new IntegrityException("Migration source placement is absent"));
            var target = catalog.topology().nodes().get(job.target());
            if (target == null || target.state() != StorageNode.State.ACTIVE) {
                return catalog.finish(id, false);
            }
            if (!source.node().id().equals(target.id())) {
                client.copy(source.node(), target, new ChunkRef(job.hash(), job.size()), migrationDirectory);
            } else if (!client.presentAndVerified(target, source.chunk())) {
                throw new IntegrityException("Migration target no longer contains its authoritative bytes");
            }
            return catalog.finish(id, true);
        } finally {
            operations.release();
        }
    }
}
