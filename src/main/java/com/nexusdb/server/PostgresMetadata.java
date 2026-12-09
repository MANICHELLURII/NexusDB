package com.nexusdb.server;

import com.nexusdb.core.manifest.ChunkRef;
import com.nexusdb.core.manifest.FileManifest;
import com.nexusdb.exception.IntegrityException;
import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
class PostgresMetadata implements ServerMetadata {
    private static final String VERSION_QUERY = """
            SELECT v.id, v.parent_id, v.generation, v.created_at, v.message, v.manifest_id,
                   m.filename, m.size, m.file_hash
            FROM versions v JOIN manifests m ON m.id = v.manifest_id
            WHERE v.object_id = :object
            """;

    private final JdbcClient jdbc;
    private final ObjectRows objects;

    PostgresMetadata(JdbcClient jdbc, ObjectRows objects) {
        this.jdbc = jdbc;
        this.objects = objects;
    }

    @Override
    public ObjectInfo create(Actor actor, String name) {
        ObjectInfo result = new ObjectInfo(UUID.randomUUID(), name, null, now());
        int inserted = jdbc.sql("""
                INSERT INTO objects(id, owner_id, name, created_at) VALUES (:id, :owner, :name, :created)
                ON CONFLICT (owner_id, name) DO NOTHING
                """).param("id", result.id()).param("owner", actor.id()).param("name", name)
                .param("created", utc(result.createdAt())).update();
        if (inserted == 0) {
            throw new ApiFailure(HttpStatus.CONFLICT, "An object with this name already exists");
        }
        return result;
    }

    @Override
    public ObjectInfo object(Actor actor, UUID object) {
        return ObjectInfo.from((actor.admin() ? objects.findById(object) : objects.findByIdAndOwnerId(object, actor.id()))
                .orElseThrow(ApiFailure::missing));
    }

    @Override
    public Page<ObjectInfo> objects(Actor actor, int page, int size) {
        var request = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt", "id"));
        var rows = actor.admin() ? objects.findAllBy(request) : objects.findAllByOwnerId(actor.id(), request);
        return new Page<>(rows.getContent().stream().map(ObjectInfo::from).toList(), page, size, rows.hasNext());
    }

    @Override
    public Page<VersionInfo> history(Actor actor, UUID object, int page, int size) {
        object(actor, object);
        var rows = jdbc.sql(VERSION_QUERY + " ORDER BY v.generation DESC LIMIT :limit OFFSET :offset")
                .param("object", object).param("limit", size + 1).param("offset", (long) page * size)
                .query((row, index) -> versionRow(row).info()).list();
        return new Page<>(List.copyOf(rows.subList(0, Math.min(size, rows.size()))), page, size, rows.size() > size);
    }

    @Override
    public VersionData version(Actor actor, UUID object, UUID version) {
        object(actor, object);
        return jdbc.sql(VERSION_QUERY + " AND v.id = :id").param("object", object).param("id", version)
                .query((row, index) -> versionRow(row)).optional().orElseThrow(ApiFailure::missing);
    }

    @Override
    @Transactional
    public VersionInfo publish(Actor actor, UUID object, UUID expected, FileManifest manifest, String message) {
        UUID id = UUID.randomUUID();
        long generation = advance(actor, object, expected, id);
        save(manifest);
        return insertVersion(object, expected, message, id, generation, manifest.id(), manifest.filename(),
                manifest.size(), manifest.fileHash());
    }

    @Override
    @Transactional
    public VersionInfo rollback(Actor actor, UUID object, UUID expected, UUID target, String message) {
        VersionData historical = version(actor, object, target);
        UUID id = UUID.randomUUID();
        long generation = advance(actor, object, expected, id);
        VersionInfo source = historical.info();
        return insertVersion(object, expected, message, id, generation, historical.manifestId(),
                source.filename(), source.size(), source.sha256());
    }

    private long advance(Actor actor, UUID object, UUID expected, UUID next) {
        return jdbc.sql("""
                UPDATE objects SET head_version_id = :next, generation = generation + 1
                WHERE id = :object AND (:admin OR owner_id = :actor)
                  AND head_version_id IS NOT DISTINCT FROM CAST(:expected AS uuid)
                RETURNING generation
                """).param("next", next).param("object", object).param("admin", actor.admin())
                .param("actor", actor.id()).param("expected", expected).query(Long.class).optional()
                .orElseThrow(ApiFailure::stale);
    }

    private VersionInfo insertVersion(UUID object, UUID expected, String message, UUID id, long generation,
                                      UUID manifest, String filename, long size, String hash) {
        Instant created = now();
        jdbc.sql("""
                INSERT INTO versions(id, object_id, generation, manifest_id, parent_id, created_at, message)
                VALUES (:id, :object, :generation, :manifest, :parent, :created, :message)
                """).param("id", id).param("object", object).param("generation", generation)
                .param("manifest", manifest).param("parent", expected).param("created", utc(created))
                .param("message", message).update();
        return new VersionInfo(id, expected, generation, created, message, filename, size, hash);
    }

    @Override
    @Transactional
    public void save(FileManifest manifest) {
        jdbc.sql("""
                INSERT INTO manifests(id, filename, size, created_at, file_hash)
                VALUES (:id, :name, :size, :created, :hash)
                """).param("id", manifest.id()).param("name", manifest.filename()).param("size", manifest.size())
                .param("created", utc(manifest.createdAt())).param("hash", manifest.fileHash()).update();

        for (ChunkRef chunk : manifest.chunks().stream().distinct().sorted(Comparator.comparing(ChunkRef::hash)).toList()) {
            jdbc.sql("INSERT INTO chunks(hash, size) VALUES (:hash, :size) ON CONFLICT (hash) DO NOTHING")
                    .param("hash", chunk.hash()).param("size", chunk.size()).update();
        }
        for (int i = 0; i < manifest.chunks().size(); i++) {
            ChunkRef chunk = manifest.chunks().get(i);
            int written = jdbc.sql("""
                    INSERT INTO manifest_chunks(manifest_id, position, chunk_hash)
                    SELECT :id, :pos, hash FROM chunks WHERE hash = :hash AND size = :size
                    """).param("id", manifest.id()).param("pos", i).param("hash", chunk.hash())
                    .param("size", chunk.size()).update();
            if (written != 1) {
                throw new IllegalStateException("Chunk metadata has inconsistent size");
            }
        }
    }

    @Override
    public FileManifest load(UUID id) throws IOException {
        var header = jdbc.sql("SELECT filename, size, created_at, file_hash FROM manifests WHERE id = :id")
                .param("id", id).query((row, index) -> new Header(row.getString("filename"), row.getLong("size"),
                        time(row), row.getString("file_hash"))).optional()
                .orElseThrow(() -> new NoSuchFileException("Manifest " + id));
        var chunks = jdbc.sql("""
                SELECT r.position, c.hash, c.size FROM manifest_chunks r JOIN chunks c ON c.hash = r.chunk_hash
                WHERE r.manifest_id = :id ORDER BY r.position
                """).param("id", id).query((row, index) -> {
                    if (row.getInt("position") != index) {
                        throw new IllegalStateException("Noncontiguous manifest positions");
                    }
                    return new ChunkRef(row.getString("hash"), row.getInt("size"));
                }).list();
        try {
            return new FileManifest(id, header.filename(), header.size(), header.created(), chunks, header.hash());
        } catch (IllegalArgumentException e) {
            throw new IntegrityException("Invalid manifest metadata: " + id, e);
        }
    }

    private record Header(String filename, long size, Instant created, String hash) {}

    private static VersionData versionRow(ResultSet row) throws SQLException {
        return new VersionData(new VersionInfo(row.getObject("id", UUID.class),
                row.getObject("parent_id", UUID.class), row.getLong("generation"), time(row),
                row.getString("message"), row.getString("filename"), row.getLong("size"), row.getString("file_hash")),
                row.getObject("manifest_id", UUID.class));
    }

    private static Instant time(ResultSet row) throws SQLException {
        return row.getObject("created_at", OffsetDateTime.class).toInstant();
    }

    private static Instant now() {
        return Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
