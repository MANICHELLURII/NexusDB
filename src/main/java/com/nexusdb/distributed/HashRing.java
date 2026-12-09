package com.nexusdb.distributed;

import com.nexusdb.core.hashing.Sha256;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.TreeMap;

public final class HashRing {
    private final NavigableMap<Long, String> points;

    public HashRing(Collection<String> nodeIds, int virtualNodes) {
        if (virtualNodes < 1 || virtualNodes > 4096) {
            throw new IllegalArgumentException("Virtual nodes must be between 1 and 4096");
        }
        var ordered = new TreeMap<Long, String>(Long::compareUnsigned);
        for (String id : nodeIds.stream().distinct().sorted().toList()) {
            StorageNode.requireId(id);
            for (int vnode = 0; vnode < virtualNodes; vnode++) {
                String token = Sha256.hash(("nexus:ring:" + id + ":" + vnode).getBytes(StandardCharsets.US_ASCII));
                ordered.putIfAbsent(position(token), id);
            }
        }
        points = Collections.unmodifiableNavigableMap(ordered);
    }

    public Optional<String> route(String hash) {
        return successor(position(Sha256.requireId(hash)));
    }

    Optional<String> successor(long position) {
        var entry = points.ceilingEntry(position);
        if (entry == null) {
            entry = points.firstEntry();
        }
        return Optional.ofNullable(entry).map(Map.Entry::getValue);
    }

    public int points() {
        return points.size();
    }

    public static long position(String hash) {
        return Long.parseUnsignedLong(hash, 0, 16, 16);
    }
}
