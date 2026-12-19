package com.nexusdb.distributed;

import com.nexusdb.core.hashing.Sha256;
import com.nexusdb.core.manifest.ChunkRef;
import com.nexusdb.core.storage.ChunkStore;
import com.nexusdb.distributed.PlacementCatalog.Replica;
import com.nexusdb.distributed.PlacementCatalog.ReplicaState;
import com.nexusdb.exception.IntegrityException;
import com.nexusdb.exception.StorageBusyException;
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
            var outcomes = writeReplicas(desired, ref, snapshot);
            var verified = outcomes.stream().filter(ack -> ack.failure() == null).map(WriteResult::node).toList();
            // Catalog successful partial writes too. They remain unreferenced until a later attempt satisfies W.
            if (!verified.isEmpty() && catalog.record(ref, verified, topology.generation()).isEmpty()) {
                continue;
            }
            if (verified.size() < quorum) {
                long busy = outcomes.stream().filter(ack -> ack.failure() instanceof StorageBusyException).count();
                if (busy > 0 && outcomes.size() == verified.size() + busy) {
                    throw new StorageBusyException("Replica write capacity exhausted");
                }
                throw new StorageUnavailableException("Insufficient verified replica acknowledgements: "
                        + outcomes.stream().map(WriteResult::failure).filter(java.util.Objects::nonNull)
                                .map(IOException::getMessage).distinct().toList());
            }
            return ref;
        }
        throw new StorageUnavailableException("Storage topology changed during publication");
    }

    private record WriteResult(StorageNode node, IOException failure) {}

    private List<WriteResult> writeReplicas(List<StorageNode> desired, ChunkRef ref, byte[] data) throws IOException {
        var tasks = new ArrayList<Future<WriteResult>>();
        try {
            for (StorageNode node : desired) {
                tasks.add(writes.submit(com.nexusdb.operations.RequestTracing.propagate(() -> {
                    try {
                        client.put(node, ref, data);
                        return new WriteResult(node, null);
                    } catch (IOException e) {
                        return new WriteResult(node, e);
                    }
                })));
            }
            var verified = new ArrayList<WriteResult>();
            for (var task : tasks) {
                verified.add(task.get());
            }
            return verified;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            var failure = new InterruptedIOException("Interrupted awaiting replica acknowledgements");
            failure.initCause(e);
            throw failure;
        } catch (RejectedExecutionException e) {
            throw new StorageBusyException("Coordinator replica write queue full");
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
        var available = ordered(hash).stream().filter(replica -> !replica.node().id().equals(excludeNode)).toList();
        long deadline = client.failoverDeadline(available.size());
        Replica deferred = null;
        boolean busy = false;
        for (int index = 0; index < available.size(); index++) {
            if (deadline - System.nanoTime() <= 0) {
                break;
            }
            Replica replica = available.get(index);
            boolean probe = index == 0 && available.stream().skip(1)
                    .anyMatch(candidate -> candidate.state() == ReplicaState.READY
                            && candidate.node().state() != StorageNode.State.UNAVAILABLE);
            try {
                byte[] data = readReplica(replica, deadline, probe);
                if (data != null) {
                    return data;
                }
            } catch (NodeClient.ReplicaProbeTimeout e) {
                deferred = replica;
            } catch (StorageBusyException e) {
                busy = true;
            }
        }
        if (deferred != null && deadline - System.nanoTime() > 0) {
            byte[] data = readReplica(deferred, deadline, false);
            if (data != null) {
                return data;
            }
        }
        if (busy) {
            throw new StorageBusyException("Replica read capacity exhausted");
        }
        throw new StorageUnavailableException("No valid replica is currently reachable");
    }

    private byte[] readReplica(Replica replica, long deadline, boolean probe) throws IOException {
        try (var stream = client.openUntil(replica.node(), replica.chunk(), deadline, probe)) {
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
        } catch (StorageBusyException e) {
            throw e;
        } catch (StorageUnavailableException e) {
            catalog.observe(replica, ReplicaState.UNREACHABLE);
        }
        return null;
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
