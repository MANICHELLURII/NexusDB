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
import java.util.function.Supplier;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.context.ApplicationEventPublisher;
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

    private final MetadataCache cache;
    private final MeterRegistry meters;
    private final ApplicationEventPublisher events;

    PostgresMetadata(JdbcClient jdbc, ObjectRows objects, MetadataCache cache, MeterRegistry meters,
                     ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.objects = objects;
        this.cache = cache;
        this.meters = meters;
        this.events = events;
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
        var row = measure("authority", () -> authorizedObject(actor, object,
                "owner_id, head_version_id, generation, name, created_at").query((result, index) ->
                new ObjectAuthority(authorityRow(result), result.getString("name"), time(result)))
                .optional().orElseThrow(ApiFailure::missing));
        var scope = row.scope();
        return cache.get(MetadataCache.Key.object(scope.owner(), object, scope.generation()), ObjectInfo.class,
                () -> new ObjectInfo(object, row.name(), scope.head(), row.createdAt()));
    }

    @Override
    public UUID authoritativeHead(Actor actor, UUID object) {
        return authority(actor, object).head();
    }

    private Authority authority(Actor actor, UUID object) {
        return measure("authority", () -> authorizedObject(actor, object, "owner_id, head_version_id, generation")
                .query((row, index) -> authorityRow(row)).optional().orElseThrow(ApiFailure::missing));
    }

    private JdbcClient.StatementSpec authorizedObject(Actor actor, UUID object, String columns) {
        var query = jdbc.sql("SELECT " + columns + " FROM objects WHERE id = :id"
                + (actor.admin() ? "" : " AND owner_id = :owner")).param("id", object);
        return actor.admin() ? query : query.param("owner", actor.id());
    }

    private record ObjectAuthority(Authority scope, String name, Instant createdAt) {}

    private record Authority(UUID owner, UUID head, long generation) {}

    private static Authority authorityRow(ResultSet row) throws SQLException {
        return new Authority(row.getObject("owner_id", UUID.class), row.getObject("head_version_id", UUID.class),
                row.getLong("generation"));
    }

    private <T> T measure(String operation, Supplier<T> query) {
        return meters.timer("nexus.db.operations", "operation", operation).record(query);
    }

    @Override
    public Page<ObjectInfo> objects(Actor actor, int page, int size, String query) {
        var request = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt", "id"));
        var rows = query.isEmpty()
                ? (actor.admin() ? objects.findAllBy(request) : objects.findAllByOwnerId(actor.id(), request))
                : (actor.admin() ? objects.findAllByNameContaining(query, request)
                        : objects.findAllByOwnerIdAndNameContaining(actor.id(), query, request));
        return new Page<>(rows.getContent().stream().map(ObjectInfo::from).toList(), page, size, rows.hasNext());
    }

    @Override
    public Page<VersionInfo> history(Actor actor, UUID object, int page, int size) {
        var scope = authority(actor, object);
        var key = new MetadataCache.Key(MetadataCache.Kind.HISTORY, scope.owner(), object,
                scope.generation() + ":" + page + ":" + size);
        return cache.get(key, cache.historyType(), () -> measure("history", () -> {
            var rows = jdbc.sql(VERSION_QUERY
                            + " AND v.generation <= :generation ORDER BY v.generation DESC LIMIT :limit OFFSET :offset")
                    .param("object", object).param("generation", scope.generation())
                    .param("limit", size + 1).param("offset", (long) page * size)
                    .query((row, index) -> versionRow(row).info()).list();
            return new Page<>(List.copyOf(rows.subList(0, Math.min(size, rows.size()))), page, size, rows.size() > size);
        }));
    }

    @Override
    public VersionData version(Actor actor, UUID object, UUID version) {
        var scope = authority(actor, object);
        var key = new MetadataCache.Key(MetadataCache.Kind.VERSION, scope.owner(), object, version.toString());
        return cache.get(key, VersionData.class, () -> readVersion(object, version));
    }

    private VersionData readVersion(UUID object, UUID version) {
        return measure("version", () -> jdbc.sql(VERSION_QUERY + " AND v.id = :id")
                .param("object", object).param("id", version)
                .query((row, index) -> versionRow(row)).optional().orElseThrow(ApiFailure::missing));
    }

    @Override
    @Transactional
    public VersionInfo publish(Actor actor, UUID object, UUID expected, FileManifest manifest, String message) {
        UUID id = UUID.randomUUID();
        var advanced = advance(actor, object, expected, id);
        save(manifest);
        var version = insertVersion(object, expected, message, id, advanced.generation(), manifest.id(),
                manifest.filename(), manifest.size(), manifest.fileHash());
        events.publishEvent(new MetadataCache.HeadAdvanced(advanced.owner(), object, advanced.generation() - 1));
        return version;
    }

    @Override
    @Transactional
    public VersionInfo rollback(Actor actor, UUID object, UUID expected, UUID target, String message) {
        authority(actor, object);
        VersionData historical = readVersion(object, target);
        UUID id = UUID.randomUUID();
        var advanced = advance(actor, object, expected, id);
        VersionInfo source = historical.info();
        var version = insertVersion(object, expected, message, id, advanced.generation(), historical.manifestId(),
                source.filename(), source.size(), source.sha256());
        events.publishEvent(new MetadataCache.HeadAdvanced(advanced.owner(), object, advanced.generation() - 1));
        return version;
    }

    private Authority advance(Actor actor, UUID object, UUID expected, UUID next) {
        return measure("advance", () -> jdbc.sql("""
                UPDATE objects SET head_version_id = :next, generation = generation + 1
                WHERE id = :object AND (:admin OR owner_id = :actor)
                  AND head_version_id IS NOT DISTINCT FROM CAST(:expected AS uuid)
                RETURNING owner_id, head_version_id, generation
                """).param("next", next).param("object", object).param("admin", actor.admin())
                .param("actor", actor.id()).param("expected", expected).query((row, index) -> authorityRow(row)).optional()
                .orElseThrow(ApiFailure::stale));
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
