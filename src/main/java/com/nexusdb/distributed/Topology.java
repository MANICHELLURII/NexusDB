package com.nexusdb.distributed;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

public final class Topology {
    private final long generation;
    private final int virtualNodes;
    private final Map<String, StorageNode> nodes;
    private final HashRing ring;

    public Topology(long generation, int virtualNodes, Collection<StorageNode> members) {
        this.generation = generation;
        this.virtualNodes = virtualNodes;
        var index = new TreeMap<String, StorageNode>();
        for (var member : members) {
            if (index.putIfAbsent(member.id(), member) != null) {
                throw new IllegalArgumentException("Duplicate storage node identifier");
            }
        }
        nodes = Map.copyOf(index);
        ring = new HashRing(index.values().stream().filter(node -> node.state() == StorageNode.State.ACTIVE)
                .map(StorageNode::id).toList(), virtualNodes);
    }

    public long generation() { return generation; }
    public int virtualNodes() { return virtualNodes; }
    public Map<String, StorageNode> nodes() { return nodes; }

    public java.util.List<StorageNode> route(String chunkHash, int replicas) {
        return ring.route(chunkHash, replicas).stream().map(nodes::get).toList();
    }

    public Optional<StorageNode> route(String chunkHash) {
        return ring.route(chunkHash).map(nodes::get);
    }
}
