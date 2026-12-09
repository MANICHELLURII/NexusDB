package com.nexusdb.distributed;

import com.nexusdb.core.hashing.Sha256;
import com.nexusdb.core.manifest.ChunkRef;
import com.nexusdb.core.storage.ChunkStore;
import com.nexusdb.exception.IntegrityException;
import com.nexusdb.exception.StorageUnavailableException;
import java.io.IOException;
import java.io.InputStream;

public final class RemoteChunkStore implements ChunkStore {
    private final PlacementCatalog catalog;
    private final NodeClient client;

    public RemoteChunkStore(PlacementCatalog catalog, NodeClient client) {
        this.catalog = catalog;
        this.client = client;
    }

    @Override
    public ChunkRef put(byte[] data) throws IOException {
        ChunkRef.requireSize(data.length);
        byte[] snapshot = data.clone();
        var ref = new ChunkRef(Sha256.hash(snapshot), snapshot.length);
        for (int round = 0; round < 3; round++) {
            var current = catalog.locate(ref.hash());
            if (current.isPresent()) {
                verifyPlacement(current.orElseThrow(), ref, snapshot);
                return ref;
            }
            Topology topology = catalog.topology();
            StorageNode destination = topology.route(ref.hash())
                    .orElseThrow(() -> new StorageUnavailableException("No active storage nodes"));
            client.put(destination, ref, snapshot);
            var published = catalog.record(ref, destination, topology.generation());
            if (published.isPresent()) {
                var winner = published.orElseThrow();
                if (!winner.node().id().equals(destination.id())) {
                    verifyPlacement(winner, ref, snapshot);
                } else if (!winner.chunk().equals(ref)) {
                    throw new IntegrityException("Stored placement has inconsistent chunk metadata");
                }
                return ref;
            }
        }
        throw new StorageUnavailableException("Storage topology changed during publication");
    }

    private void verifyPlacement(PlacementCatalog.Placement placement, ChunkRef ref, byte[] snapshot) throws IOException {
        if (!placement.chunk().equals(ref)) {
            throw new IntegrityException("Stored placement has inconsistent chunk metadata");
        }
        client.put(placement.node(), ref, snapshot);
    }

    public void verify(ChunkRef ref) throws IOException {
        var placement = authoritative(ref.hash());
        if (!placement.chunk().equals(ref) || !client.presentAndVerified(placement.node(), ref)) {
            throw new IntegrityException("Authoritative chunk content is missing or has inconsistent metadata");
        }
    }

    @Override
    public InputStream open(String hash) throws IOException {
        var placement = authoritative(hash);
        return client.open(placement.node(), placement.chunk());
    }

    private PlacementCatalog.Placement authoritative(String hash) throws IntegrityException {
        return catalog.locate(Sha256.requireId(hash))
                .orElseThrow(() -> new IntegrityException("Committed chunk has no authoritative placement"));
    }

}
