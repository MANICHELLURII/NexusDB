package com.nexusdb.distributed;

import com.nexusdb.core.manifest.ChunkRef;
import java.util.List;
import java.util.Optional;

public interface PlacementCatalog {
    record Placement(ChunkRef chunk, StorageNode node) {}
    enum ReplicaState { READY, MISSING, CORRUPT, UNREACHABLE }
    record Replica(ChunkRef chunk, StorageNode node, ReplicaState state, long revision) {}

    Topology topology();
    Optional<Placement> locate(String hash);
    List<Replica> replicas(String hash);
    Optional<Placement> record(ChunkRef chunk, List<StorageNode> verified, long generation);
    void observe(Replica replica, ReplicaState state);
}
