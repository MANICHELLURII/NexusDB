package com.nexusdb.server;

import com.nexusdb.core.manifest.ChunkRef;
import com.nexusdb.distributed.PlacementCatalog;
import com.nexusdb.distributed.StorageNode;
import com.nexusdb.distributed.Topology;
import java.net.URI;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
@ConditionalOnProperty(name = "nexus.cluster.enabled", havingValue = "true")
class PlacementRepository implements PlacementCatalog {
    private static final String LOCATION = """
            SELECT c.hash, c.size, n.id AS node_id, n.address, n.state
              FROM chunk_locations l JOIN chunks c ON l.hash = c.hash JOIN storage_nodes n ON n.id = l.node_id
            """;
    private final JdbcClient sql;
    private final AtomicReference<Topology> cached = new AtomicReference<>();

    PlacementRepository(JdbcClient sql) {
        this.sql = sql;
    }

    @Transactional
    public void initialize(ClusterSettings settings) {
        lock(true);
        sql.sql("""
                UPDATE store_identity SET replication_factor=:rf, write_quorum=:w
                WHERE singleton AND replication_factor IS NULL
                """).param("rf", settings.replicationFactor()).param("w", settings.writeQuorum()).update();
        boolean match = sql.sql("SELECT replication_factor=:rf AND write_quorum=:w FROM store_identity WHERE singleton")
                .param("rf", settings.replicationFactor()).param("w", settings.writeQuorum()).query(Boolean.class).single();
        if (!match) {
            throw new IllegalStateException("Configured RF and W differ from the persisted store policy");
        }
        if (settings.maintenance()) {
            sql.sql("UPDATE store_identity SET maintenance=true WHERE singleton").update();
        } else {
            requireOnline();
        }
        if (latest().isEmpty()) {
            var members = settings.seeds();
            if (members.isEmpty()) {
                throw new IllegalStateException("A new distributed store requires active storage nodes");
            }
            writeTopology(settings.virtualNodes(), members);
        }
    }

    @Override
    public Topology topology() {
        var head = latest().orElseThrow(() -> new IllegalStateException("No persisted topology"));
        var prior = cached.get();
        if (prior != null && prior.generation() == head.generation()) {
            return prior;
        }
        var members = sql.sql("""
                SELECT node_id, address, state FROM storage_topology_members WHERE generation = :generation ORDER BY node_id
                """).param("generation", head.generation()).query((row, i) -> node(row)).list();
        var observed = new Topology(head.generation(), head.virtualNodes(), members);
        cached.accumulateAndGet(observed, (old, snapshot) ->
                old != null && old.generation() > snapshot.generation() ? old : snapshot);
        return observed;
    }

    @Transactional
    public long change(StorageNode requested, long expected) {
        lock(true);
        requireOnline();
        Topology current = requireTopology(expected);
        var members = new java.util.TreeMap<>(current.nodes());
        var oldNode = members.get(requested.id());
        if (oldNode != null && !oldNode.address().equals(requested.address()) && ownsChunks(requested.id())) {
            throw new ApiFailure(HttpStatus.CONFLICT, "Drain authoritative chunks before changing a node address");
        }
        members.put(requested.id(), requested);
        return writeTopology(current.virtualNodes(), List.copyOf(members.values()));
    }

    @Transactional
    public long remove(String id, long expected) {
        StorageNode.requireId(id);
        lock(true);
        requireOnline();
        Topology current = requireTopology(expected);
        var members = new java.util.TreeMap<>(current.nodes());
        var node = members.get(id);
        if (node == null) {
            throw ApiFailure.missing();
        }
        if (node.state() == StorageNode.State.ACTIVE || ownsChunks(id) || removalWouldReduceLiveRedundancy(id)) {
            throw new ApiFailure(HttpStatus.CONFLICT, "Drain the node and migrate its chunks before removal");
        }
        members.remove(id);
        sql.sql("UPDATE storage_nodes SET state = 'UNAVAILABLE' WHERE id = :id").param("id", id).update();
        return writeTopology(current.virtualNodes(), List.copyOf(members.values()));
    }

    private Topology requireTopology(long expected) {
        Topology topology = topology();
        if (topology.generation() != expected) {
            throw new ApiFailure(HttpStatus.CONFLICT, "Topology generation changed");
        }
        return topology;
    }

    private long writeTopology(int virtualNodes, List<StorageNode> nodes) {
        var candidate = new Topology(0, virtualNodes, nodes);
        if (nodes.size() > 64 || candidate.nodes().values().stream().noneMatch(n -> n.state() == StorageNode.State.ACTIVE)) {
            throw new ApiFailure(HttpStatus.CONFLICT, "A topology requires 1–64 nodes and at least one active node");
        }
        long generation = sql.sql("INSERT INTO storage_topologies(virtual_nodes) VALUES (:vn) RETURNING generation")
                .param("vn", virtualNodes).query(Long.class).single();
        for (var node : nodes) {
            sql.sql("""
                    INSERT INTO storage_nodes(id,address,state) VALUES (:id,:address,:state)
                    ON CONFLICT (id) DO UPDATE SET address = EXCLUDED.address, state = EXCLUDED.state
                    """).param("id", node.id()).param("address", node.address().toString())
                    .param("state", node.state().name()).update();
            sql.sql("""
                    INSERT INTO storage_topology_members(generation,node_id,address,state)
                    VALUES (:generation,:id,:address,:state)
                    """).param("generation", generation).param("id", node.id()).param("address", node.address().toString())
                    .param("state", node.state().name()).update();
        }
        return generation;
    }

    @Override
    public Optional<Placement> locate(String hash) {
        return sql.sql(LOCATION + " WHERE l.hash = :hash").param("hash", hash)
                .query((row, i) -> location(row)).optional();
    }

    @Override
    @Transactional
    public Optional<Placement> record(ChunkRef chunk, List<StorageNode> verified, long generation) {
        lock(false);
        requireOnline();
        var live = topology();
        if (live.generation() != generation || verified.isEmpty() || verified.stream().anyMatch(node ->
                node.state() != StorageNode.State.ACTIVE || !node.equals(live.nodes().get(node.id())))) {
            return Optional.empty();
        }
        sql.sql("INSERT INTO chunks(hash,size) VALUES (:hash,:size) ON CONFLICT (hash) DO NOTHING")
                .param("hash", chunk.hash()).param("size", chunk.size()).update();
        sql.sql("INSERT INTO chunk_locations(hash,node_id,topology_generation) VALUES (:hash,:node,:gen) ON CONFLICT (hash) DO NOTHING")
                .param("hash", chunk.hash()).param("node", verified.getFirst().id()).param("gen", generation).update();
        var placement = locate(chunk.hash()).orElseThrow();
        if (!placement.chunk().equals(chunk)) {
            throw new IllegalStateException("Chunk catalog has inconsistent length");
        }
        ready(chunk.hash(), verified.stream().map(StorageNode::id).distinct().toList());
        return Optional.of(placement);
    }

    @Override
    public List<Replica> replicas(String hash) {
        return sql.sql("""
                SELECT c.hash,c.size,r.state AS replica_state,r.revision,n.id AS node_id,n.address,n.state
                FROM chunk_replicas r JOIN chunks c ON c.hash=r.hash JOIN storage_nodes n ON n.id=r.node_id
                JOIN chunk_locations l ON l.hash=r.hash
                WHERE r.hash=:hash ORDER BY (l.node_id=n.id) DESC, n.id
                """).param("hash", hash).query((row, i) -> new Replica(
                        new ChunkRef(row.getString("hash"), row.getInt("size")), node(row),
                        ReplicaState.valueOf(row.getString("replica_state")), row.getLong("revision"))).list();
    }

    @Override
    public void observe(Replica replica, ReplicaState state) {
        sql.sql("""
                UPDATE chunk_replicas SET state=:state, observed_at=now(), revision=revision+1
                WHERE hash=:hash AND node_id=:node AND revision=:revision
                """).param("state", state.name()).param("hash", replica.chunk().hash())
                .param("node", replica.node().id()).param("revision", replica.revision()).update();
    }

    void ready(String hash, String node) {
        ready(hash, List.of(node));
    }

    private void ready(String hash, List<String> nodes) {
        sql.sql("""
                INSERT INTO chunk_replicas(hash,node_id)
                SELECT :hash, node_id FROM unnest(ARRAY[:nodes]::text[]) AS nodes(node_id) ORDER BY node_id
                ON CONFLICT (hash,node_id) DO UPDATE SET state='READY', observed_at=now(),
                                                       revision=chunk_replicas.revision+1
                """).param("hash", hash).param("nodes", nodes).update();
    }

    boolean inMaintenance() {
        return sql.sql("SELECT maintenance FROM store_identity WHERE singleton").query(Boolean.class).single();
    }

    void requireOnline() {
        if (inMaintenance()) {
            throw new ApiFailure(HttpStatus.SERVICE_UNAVAILABLE, "Storage maintenance is active");
        }
    }

    @Transactional
    public void endMaintenance() {
        lock(true);
        sql.sql("UPDATE store_identity SET maintenance=false WHERE singleton").update();
    }

    private boolean removalWouldReduceLiveRedundancy(String node) {
        return sql.sql("""
                SELECT exists(SELECT 1 FROM chunk_replicas r
                    WHERE r.node_id=:node AND EXISTS(SELECT 1 FROM manifest_chunks m WHERE m.chunk_hash=r.hash)
                    AND (SELECT count(*) FROM chunk_replicas o JOIN storage_nodes n ON n.id=o.node_id
                         WHERE o.hash=r.hash AND o.node_id<>:node AND o.state='READY' AND n.state<>'UNAVAILABLE')
                        < (SELECT replication_factor FROM store_identity WHERE singleton))
                """).param("node", node).query(Boolean.class).single();
    }

    record Migration(UUID id, String hash, int size, String source, String target, long generation, String state) {}
    record Plan(long generation, List<Migration> migrations, String nextAfter) {}
    record Distribution(String node, long chunks, long bytes) {}

    @Transactional
    public Plan plan(String after, int limit, long generation) {
        lock(false);
        requireOnline();
        Topology topology = requireTopology(generation);
        List<Placement> page = sql.sql(LOCATION + " WHERE l.hash > :after ORDER BY l.hash LIMIT :limit")
                .param("after", after).param("limit", limit).query((row, i) -> location(row)).list();
        var moves = new java.util.ArrayList<Migration>();
        for (var entry : page) {
            var destination = topology.route(entry.chunk().hash()).orElseThrow();
            if (!destination.id().equals(entry.node().id())) {
                sql.sql("""
                        INSERT INTO chunk_migrations(id,hash,source_node,target_node,topology_generation)
                        VALUES (:id,:hash,:source,:target,:gen)
                        ON CONFLICT (hash,source_node,target_node,topology_generation) DO NOTHING
                        """).param("id", UUID.randomUUID()).param("hash", entry.chunk().hash())
                        .param("source", entry.node().id()).param("target", destination.id()).param("gen", generation).update();
                moves.add(sql.sql(MIGRATION + " WHERE m.hash=:hash AND m.source_node=:source AND m.target_node=:target AND m.topology_generation=:gen")
                        .param("hash", entry.chunk().hash()).param("source", entry.node().id())
                        .param("target", destination.id()).param("gen", generation).query((row, i) -> migration(row)).single());
            }
        }
        return new Plan(generation, List.copyOf(moves), page.size() == limit ? page.getLast().chunk().hash() : null);
    }

    private static final String MIGRATION = """
            SELECT m.id, m.hash, c.size, m.source_node, m.target_node, m.topology_generation, m.state
              FROM chunk_migrations m JOIN chunks c ON c.hash = m.hash
            """;

    Migration migration(UUID id) {
        return sql.sql(MIGRATION + " WHERE m.id=:id").param("id", id)
                .query((row, i) -> migration(row)).optional().orElseThrow(ApiFailure::missing);
    }

    @Transactional
    public Migration finish(UUID id, boolean verifiedTarget) {
        lock(false);
        requireOnline();
        var job = sql.sql(MIGRATION + " WHERE m.id=:id FOR UPDATE OF m").param("id", id)
                .query((row, i) -> migration(row)).optional().orElseThrow(ApiFailure::missing);
        if (!job.state().equals("PENDING")) {
            return job;
        }
        var live = topology();
        var current = locate(job.hash()).orElseThrow();
        String state;
        if (job.generation() != live.generation() || !live.route(job.hash()).map(StorageNode::id)
                .filter(job.target()::equals).isPresent()) {
            state = "SUPERSEDED";
        } else if (!current.node().id().equals(job.source()) && !current.node().id().equals(job.target())) {
            state = "SUPERSEDED";
        } else if (!verifiedTarget) {
            return job;
        } else if (current.node().id().equals(job.target())) {
            state = "DONE";
        } else {
            int written = sql.sql("""
                    UPDATE chunk_locations SET node_id=:target, topology_generation=:gen
                    WHERE hash=:hash AND node_id=:source
                    """).param("target", job.target()).param("gen", job.generation())
                    .param("hash", job.hash()).param("source", job.source()).update();
            state = written == 1 || locate(job.hash()).map(Placement::node).map(StorageNode::id)
                    .filter(job.target()::equals).isPresent() ? "DONE" : "SUPERSEDED";
        }
        if (state.equals("DONE")) {
            ready(job.hash(), job.target());
        }
        sql.sql("UPDATE chunk_migrations SET state=:state, completed_at=now() WHERE id=:id")
                .param("id", id).param("state", state).update();
        return migration(id);
    }

    List<Distribution> distribution() {
        return sql.sql("""
                SELECT n.id, count(l.hash) AS count, coalesce(sum(c.size),0) AS bytes
                FROM storage_nodes n LEFT JOIN chunk_locations l ON l.node_id=n.id
                LEFT JOIN chunks c ON c.hash=l.hash GROUP BY n.id ORDER BY n.id
                """).query((row, i) -> new Distribution(row.getString("id"), row.getLong("count"), row.getLong("bytes"))).list();
    }

    List<Migration> pending() {
        return sql.sql(MIGRATION + " WHERE m.state = 'PENDING' ORDER BY m.created_at, m.id LIMIT 1000")
                .query((row, i) -> migration(row)).list();
    }

    long pendingCount() {
        return sql.sql("SELECT count(*) FROM chunk_migrations WHERE state='PENDING'").query(Long.class).single();
    }

    private boolean ownsChunks(String id) {
        return sql.sql("SELECT exists(SELECT 1 FROM chunk_locations WHERE node_id=:id)").param("id", id)
                .query(Boolean.class).single();
    }

    private Optional<Generation> latest() {
        return sql.sql("SELECT generation, virtual_nodes FROM storage_topologies ORDER BY generation DESC LIMIT 1")
                .query((row, i) -> new Generation(row.getLong(1), row.getInt(2))).optional();
    }

    void lock(boolean exclusive) {
        sql.sql("SELECT id FROM store_identity WHERE singleton FOR " + (exclusive ? "UPDATE" : "SHARE"))
                .query(UUID.class).single();
    }

    private record Generation(long generation, int virtualNodes) {}

    private static StorageNode node(ResultSet row) throws SQLException {
        return new StorageNode(row.getString("node_id"), URI.create(row.getString("address")),
                StorageNode.State.valueOf(row.getString("state")));
    }

    private static Placement location(ResultSet row) throws SQLException {
        return new Placement(new ChunkRef(row.getString("hash"), row.getInt("size")), node(row));
    }

    private static Migration migration(ResultSet row) throws SQLException {
        return new Migration(row.getObject("id", UUID.class), row.getString("hash"), row.getInt("size"),
                row.getString("source_node"), row.getString("target_node"), row.getLong("topology_generation"),
                row.getString("state"));
    }
}
