package com.nexusdb.distributed;

import com.nexusdb.core.hashing.Sha256;
import com.nexusdb.core.manifest.ChunkRef;
import com.nexusdb.core.storage.ChunkStore;
import com.nexusdb.distributed.PlacementCatalog.Replica;
import com.nexusdb.distributed.PlacementCatalog.ReplicaState;
import com.nexusdb.exception.IntegrityException;
import com.nexusdb.exception.StorageUnavailableException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.file.NoSuchFileException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public final class RemoteChunkStore implements ChunkStore, AutoCloseable {
    private final PlacementCatalog catalog;
    private final NodeClient client;
    private final int factor;
    private final int quorum;
    private final ThreadPoolExecutor writes;

    public RemoteChunkStore(PlacementCatalog catalog, NodeClient client, int factor, int quorum, int workers) {
        this.catalog = catalog;
        this.client = client;
        this.factor = factor;
        this.quorum = quorum;
        writes = new ThreadPoolExecutor(workers, workers, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(workers * 4), new ThreadPoolExecutor.AbortPolicy());
    }

    @Override
    public ChunkRef put(byte[] data) throws IOException {
        ChunkRef.requireSize(data.length);
        byte[] snapshot = data.clone();
        var ref = new ChunkRef(Sha256.hash(snapshot), snapshot.length);
        for (int round = 0; round < 3; round++) {
            Topology topology = catalog.topology();
            List<StorageNode> desired = topology.route(ref.hash(), factor);
            if (desired.size() < quorum) {
                throw new StorageUnavailableException("Not enough active storage nodes for the write threshold");
            }
            List<StorageNode> verified = writeReplicas(desired, ref, snapshot);
            // Catalog successful partial writes too. They remain unreferenced until a later attempt satisfies W.
            if (!verified.isEmpty() && catalog.record(ref, verified, topology.generation()).isEmpty()) {
                continue;
            }
            if (verified.size() < quorum) {
                throw new StorageUnavailableException("Insufficient verified replica acknowledgements");
            }
            return ref;
        }
        throw new StorageUnavailableException("Storage topology changed during publication");
    }

    private List<StorageNode> writeReplicas(List<StorageNode> desired, ChunkRef ref, byte[] data) throws IOException {
        var tasks = new ArrayList<Future<StorageNode>>();
        try {
            for (StorageNode node : desired) {
                tasks.add(writes.submit(com.nexusdb.operations.RequestTracing.propagate(() -> {
                    try {
                        client.put(node, ref, data);
                        return node;
                    } catch (IOException e) {
                        return null;
                    }
                })));
            }
            var verified = new ArrayList<StorageNode>();
            for (var task : tasks) {
                var node = task.get();
                if (node != null) {
                    verified.add(node);
                }
            }
            return verified;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            var failure = new InterruptedIOException("Interrupted awaiting replica acknowledgements");
            failure.initCause(e);
            throw failure;
        } catch (RejectedExecutionException e) {
            throw new StorageUnavailableException("Replica write admission is full", e);
        } catch (ExecutionException e) {
            throw new StorageUnavailableException("Replica worker failed", e.getCause());
        } finally {
            tasks.forEach(task -> task.cancel(true));
        }
    }

    public void verify(ChunkRef ref) throws IOException {
        int verified = 0;
        for (Replica replica : ordered(ref.hash())) {
            try {
                boolean present = replica.chunk().equals(ref) && client.presentAndVerified(replica.node(), ref);
                catalog.observe(replica, present ? ReplicaState.READY : ReplicaState.MISSING);
                if (present && ++verified >= quorum) {
                    return;
                }
            } catch (IntegrityException e) {
                catalog.observe(replica, ReplicaState.CORRUPT);
            } catch (StorageUnavailableException e) {
                catalog.observe(replica, ReplicaState.UNREACHABLE);
            }
        }
        throw new StorageUnavailableException("Insufficient readable replicas for the write threshold");
    }

    @Override
    public InputStream open(String hash) throws IOException {
        return new ByteArrayInputStream(read(Sha256.requireId(hash), null));
    }

    public byte[] read(String hash, String excludeNode) throws IOException {
        var available = ordered(hash);
        long deadline = client.failoverDeadline(available.size());
        for (Replica replica : available) {
            if (deadline - System.nanoTime() <= 0) {
                break;
            }
            if (!replica.node().id().equals(excludeNode)) {
                try (var stream = client.openUntil(replica.node(), replica.chunk(), deadline)) {
                    byte[] data = new byte[replica.chunk().size()];
                    if (stream.readNBytes(data, 0, data.length) != data.length || stream.read() != -1) {
                        throw new IntegrityException("Incomplete replica");
                    }
                    if (replica.state() != ReplicaState.READY) {
                        catalog.observe(replica, ReplicaState.READY);
                    }
                    return data;
                } catch (NoSuchFileException e) {
                    catalog.observe(replica, ReplicaState.MISSING);
                } catch (IntegrityException e) {
                    catalog.observe(replica, ReplicaState.CORRUPT);
                } catch (StorageUnavailableException e) {
                    catalog.observe(replica, ReplicaState.UNREACHABLE);
                }
            }
        }
        throw new StorageUnavailableException("No valid replica is currently reachable");
    }

    private List<Replica> ordered(String hash) {
        return catalog.replicas(hash).stream().sorted(Comparator
                .comparing((Replica r) -> r.node().state() == StorageNode.State.UNAVAILABLE)
                .thenComparing(r -> r.state() != ReplicaState.READY))
                .toList();
    }

    @Override
    public void close() {
        writes.shutdownNow();
    }
}
