package com.nexusdb.distributed;

import com.nexusdb.core.manifest.ChunkRef;
import java.util.Optional;

public interface PlacementCatalog {
    record Placement(ChunkRef chunk, StorageNode node) {}

    Topology topology();
    Optional<Placement> locate(String hash);
    Optional<Placement> record(ChunkRef chunk, StorageNode destination, long generation);
}
