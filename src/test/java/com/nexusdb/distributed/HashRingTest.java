package com.nexusdb.distributed;

import com.nexusdb.core.hashing.Sha256;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class HashRingTest {
    private static final List<String> NODES = List.of("alpha", "beta", "gamma");
    private static final List<String> HASHES = IntStream.range(0, 12_000)
            .mapToObj(i -> Sha256.hash(("ring-test-" + i).getBytes(StandardCharsets.US_ASCII))).toList();

    @Test
    void deterministicSuccessorAndUnsignedWraparound() {
        var a = new HashRing(NODES, 128);
        var b = new HashRing(NODES.reversed(), 128);
        assertEquals(384, a.points());
        assertEquals(a.successor(0), a.successor(-1L));
        assertTrue(new HashRing(List.of(), 128).route(HASHES.getFirst()).isEmpty());
        for (String hash : HASHES) {
            assertEquals(a.route(hash), b.route(hash));
        }
    }

    @Test
    void virtualNodesBalanceRoutingAndMembershipChangesAreSelective() {
        var before = new HashRing(NODES, 128);
        var after = new HashRing(List.of("alpha", "beta", "gamma", "delta"), 128);
        Map<String, Long> counts = HASHES.stream().collect(Collectors.groupingBy(h -> before.route(h).orElseThrow(),
                Collectors.counting()));
        assertEquals(3, counts.size());
        assertTrue(counts.values().stream().mapToLong(n -> Math.abs(n - 4000L)).max().orElseThrow() < 1000);
        long changed = 0;
        for (String hash : HASHES) {
            var old = before.route(hash);
            var next = after.route(hash);
            if (!old.equals(next)) {
                assertEquals("delta", next.orElseThrow());
                changed++;
            }
        }
        assertTrue(changed > 1800 && changed < 4200);
    }

    @Test
    void topologyReadersObserveCompleteImmutableSnapshots() throws Exception {
        var alpha = node("alpha", StorageNode.State.ACTIVE);
        var beta = node("beta", StorageNode.State.ACTIVE);
        var a = new Topology(1, 128, List.of(alpha, node("beta", StorageNode.State.DRAINING)));
        var b = new Topology(2, 128, List.of(node("alpha", StorageNode.State.UNAVAILABLE), beta));
        var active = new AtomicReference<>(a);
        try (var workers = Executors.newFixedThreadPool(5)) {
            var publisher = workers.submit(() -> {
                for (int i = 0; i < 20_000; i++) {
                    active.set(i % 2 == 0 ? a : b);
                }
            });
            var readers = IntStream.range(0, 4).mapToObj(i -> workers.submit(() -> {
                for (int j = 0; j < 4_000; j++) {
                    Topology snapshot = active.get();
                    assertEquals(snapshot.generation() == 1 ? alpha : beta, snapshot.route(HASHES.get(j)).orElseThrow());
                }
            })).toList();
            publisher.get();
            for (var reader : readers) {
                reader.get();
            }
        }
        assertThrows(UnsupportedOperationException.class, () -> a.nodes().clear());
    }

    private static StorageNode node(String id, StorageNode.State state) {
        return new StorageNode(id, URI.create("http://" + id + ":8090"), state);
    }
}
