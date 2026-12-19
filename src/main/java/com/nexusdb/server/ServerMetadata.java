package com.nexusdb.server;

import com.nexusdb.core.manifest.FileManifest;
import com.nexusdb.core.manifest.ManifestStore;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

interface ServerMetadata extends ManifestStore {
    record ObjectInfo(UUID id, String name, UUID headVersionId, Instant createdAt) {
        static ObjectInfo from(StoredObject value) {
            return new ObjectInfo(value.id, value.name, value.headVersionId, value.createdAt);
        }
    }

    record VersionInfo(UUID id, UUID parentId, long generation, Instant createdAt, String message,
                       String filename, long size, String sha256) {}
    record VersionData(VersionInfo info, UUID manifestId) {}
    record Page<T>(List<T> items, int page, int size, boolean hasMore) {}

    ObjectInfo create(Actor actor, String name);
    ObjectInfo object(Actor actor, UUID objectId);
    UUID authoritativeHead(Actor actor, UUID objectId);
    default Page<ObjectInfo> objects(Actor actor, int page, int size) {
        return objects(actor, page, size, "");
    }
    Page<ObjectInfo> objects(Actor actor, int page, int size, String query);
    Page<VersionInfo> history(Actor actor, UUID objectId, int page, int size);
    VersionData version(Actor actor, UUID objectId, UUID versionId);
    VersionInfo publish(Actor actor, UUID objectId, UUID expected, FileManifest manifest, String message);
    VersionInfo rollback(Actor actor, UUID objectId, UUID expected, UUID target, String message);
}
