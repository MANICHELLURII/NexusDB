package com.nexusdb.server;

import com.nexusdb.core.manifest.ChunkRef;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Repository
class ReconciliationCatalog {
    record Snapshot(List<ChunkRef> referenced, List<UUID> inconsistentManifests) {}

    private final JdbcClient jdbc;

    ReconciliationCatalog(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Snapshot snapshot() {
        List<ChunkRef> references = jdbc.sql("""
                SELECT c.hash, c.size FROM chunks c WHERE EXISTS (
                    SELECT 1 FROM manifest_chunks r WHERE r.chunk_hash = c.hash
                )
                """).query((row, index) -> new ChunkRef(row.getString("hash"), row.getInt("size"))).list();
        List<UUID> inconsistent = jdbc.sql("""
                SELECT m.id FROM manifests m
                LEFT JOIN manifest_chunks r ON r.manifest_id = m.id
                LEFT JOIN chunks c ON c.hash = r.chunk_hash
                GROUP BY m.id
                HAVING coalesce(sum(c.size), 0) <> m.size
                    OR (count(r.position) > 0 AND max(r.position) + 1 <> count(r.position))
                    OR (m.size = 0 AND m.file_hash <> 'e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855')
                """).query(UUID.class).list();
        return new Snapshot(references, inconsistent);
    }

    boolean nowReferenced(String hash) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM manifest_chunks WHERE chunk_hash = :hash)")
                .param("hash", hash).query(Boolean.class).single();
    }
}
