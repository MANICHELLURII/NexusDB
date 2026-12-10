package com.nexusdb.server;

import com.nexusdb.core.manifest.ChunkRef;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
@ConditionalOnProperty(name = "nexus.cluster.enabled", havingValue = "true")
class RepairRepository {
    record Job(UUID id, String hash, String target, long generation, String state, int attempts,
               UUID lease, OffsetDateTime leaseUntil, String lastError) {}

    private final JdbcClient sql;
    private final PlacementRepository placements;
    private final ClusterSettings settings;

    RepairRepository(JdbcClient sql, PlacementRepository placements, ClusterSettings settings) {
        this.sql = sql;
        this.placements = placements;
        this.settings = settings;
    }

    List<ChunkRef> live(String after) {
        return sql.sql("""
                SELECT c.hash,c.size FROM chunks c WHERE c.hash>:after
                AND EXISTS(SELECT 1 FROM manifest_chunks m WHERE m.chunk_hash=c.hash)
                ORDER BY c.hash LIMIT 24
                """).param("after", after)
                .query((row, i) -> new ChunkRef(row.getString("hash"), row.getInt("size"))).list();
    }

    void enqueue(String hash, String target, long generation) {
        sql.sql("""
                INSERT INTO replica_repairs(id,hash,target,generation,state)
                VALUES (:id,:hash,:target,:gen,'QUEUED')
                ON CONFLICT (hash,target,generation) DO UPDATE
                SET state='QUEUED', attempts=0, available_at=now(), last_error=null
                WHERE replica_repairs.state='DONE' AND NOT EXISTS(
                  SELECT 1 FROM chunk_replicas WHERE hash=:hash AND node_id=:target AND state='READY')
                """).param("id", UUID.randomUUID()).param("hash", hash).param("target", target)
                .param("gen", generation).update();
    }

    @Transactional
    public Optional<Job> claim() {
        placements.lock(false);
        if (placements.inMaintenance()) {
            return Optional.empty();
        }
        long generation = placements.topology().generation();
        sql.sql("""
                UPDATE replica_repairs SET state='SUPERSEDED', lease=null, lease_until=null
                WHERE generation<>:gen AND (state='QUEUED' OR (state='RUNNING' AND lease_until<=now()))
                """).param("gen", generation).update();
        sql.sql("""
                UPDATE replica_repairs SET state='FAILED', last_error='LEASE_EXPIRED', lease=null, lease_until=null
                WHERE state='RUNNING' AND lease_until<=now() AND attempts>=:limit
                """).param("limit", settings.repairAttempts()).update();
        return sql.sql("""
                WITH next AS (
                  SELECT id FROM replica_repairs
                  WHERE generation=:gen AND attempts<:limit
                    AND (state='QUEUED' AND available_at<=now() OR state='RUNNING' AND lease_until<=now())
                  ORDER BY available_at,id LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                UPDATE replica_repairs r SET state='RUNNING', attempts=r.attempts+1, lease=:lease,
                    lease_until=now()+make_interval(secs=>:seconds)
                FROM next WHERE r.id=next.id RETURNING r.*
                """).param("gen", generation).param("limit", settings.repairAttempts())
                .param("lease", UUID.randomUUID()).param("seconds", settings.repairLeaseSeconds())
                .query(RepairRepository::job).optional();
    }

    @Transactional
    public boolean complete(Job job) {
        placements.lock(false);
        if (placements.inMaintenance()) {
            return false;
        }
        var live = placements.topology();
        var node = live.nodes().get(job.target());
        if (live.generation() != job.generation() || node == null
                || node.state() != com.nexusdb.distributed.StorageNode.State.ACTIVE) {
            settle(job, "SUPERSEDED", null, 0);
            return false;
        }
        if (settle(job, "DONE", null, 0) == 0) {
            return false;
        }
        placements.ready(job.hash(), job.target());
        return true;
    }

    void fail(Job job, String reason) {
        boolean exhausted = job.attempts() >= settings.repairAttempts();
        int delay = Math.min(300, 1 << Math.min(10, job.attempts()));
        settle(job, exhausted ? "FAILED" : "QUEUED", reason, delay);
    }

    List<Job> report() {
        return sql.sql("SELECT * FROM replica_repairs WHERE state<>'DONE' ORDER BY available_at,id LIMIT 1000")
                .query(RepairRepository::job).list();
    }

    @Transactional
    public boolean retryFailed(UUID id) {
        placements.lock(false);
        placements.requireOnline();
        return sql.sql("""
                UPDATE replica_repairs SET state='QUEUED', attempts=0, available_at=now(), last_error=null
                WHERE id=:id AND state='FAILED' AND generation=:gen
                """).param("id", id).param("gen", placements.topology().generation()).update() == 1;
    }

    private int settle(Job job, String state, String error, int delay) {
        return sql.sql("""
                UPDATE replica_repairs SET state=:state, last_error=:error, lease=null, lease_until=null,
                    available_at=now()+make_interval(secs=>:delay)
                WHERE id=:id AND state='RUNNING' AND lease=:lease AND lease_until>clock_timestamp()
                """).param("state", state).param("error", error).param("delay", delay)
                .param("id", job.id()).param("lease", job.lease()).update();
    }

    private static Job job(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        return new Job(row.getObject("id", UUID.class), row.getString("hash"), row.getString("target"),
                row.getLong("generation"), row.getString("state"), row.getInt("attempts"),
                row.getObject("lease", UUID.class), row.getObject("lease_until", OffsetDateTime.class),
                row.getString("last_error"));
    }
}
