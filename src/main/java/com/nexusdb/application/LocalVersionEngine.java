package com.nexusdb.application;

import com.nexusdb.core.manifest.FileManifest;
import com.nexusdb.core.manifest.ManifestStore;
import com.nexusdb.core.version.VersionDiff;
import com.nexusdb.core.version.VersionRecord;
import com.nexusdb.core.version.VersionStore;
import com.nexusdb.exception.IntegrityException;
import com.nexusdb.exception.VersionConflictException;
import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

public final class LocalVersionEngine {
    private final LocalObjectEngine objects;
    private final ManifestStore manifests;
    private final VersionStore versions;

    public LocalVersionEngine(LocalObjectEngine objects, ManifestStore manifests, VersionStore versions) {
        this.objects = objects;
        this.manifests = manifests;
        this.versions = versions;
    }

    public VersionRecord commit(String name, Path source, Optional<UUID> expected, Optional<String> message)
            throws IOException {
        preflight(name, expected, message);
        UUID manifest = objects.ingest(source).id();
        return append(name, expected, message, manifest);
    }

    public Optional<VersionRecord> head(String name) throws IOException {
        return versions.head(VersionRecord.requireName(name));
    }

    public List<VersionRecord> history(String name) throws IOException {
        var history = new ArrayList<VersionRecord>();
        var seen = new HashSet<UUID>();
        Optional<VersionRecord> current = head(name);
        while (current.isPresent()) {
            VersionRecord entry = current.orElseThrow();
            if (!entry.objectName().equals(name) || !seen.add(entry.id())) {
                throw new IntegrityException("Invalid parent chain for " + name + " at " + entry.id());
            }
            history.add(entry);
            if (entry.parentId().isEmpty()) {
                break;
            }
            UUID parent = entry.parentId().orElseThrow();
            try {
                current = Optional.of(versions.load(parent));
            } catch (NoSuchFileException e) {
                throw new IntegrityException("Missing parent version " + parent + " for " + entry.id(), e);
            }
        }
        return List.copyOf(history);
    }

    public FileManifest checkout(String name, UUID id, Path destination) throws IOException {
        VersionRecord version = find(history(name), name, id);
        return objects.reconstruct(manifest(version), destination);
    }

    public VersionRecord rollback(String name, UUID target, UUID expected, Optional<String> message) throws IOException {
        Optional<UUID> expectedHead = Optional.of(expected);
        preflight(name, expectedHead, message);
        VersionRecord historical = find(history(name), name, target);
        manifest(historical);
        return append(name, expectedHead, message, historical.manifestId());
    }

    public VersionDiff diff(String name, UUID before, UUID after) throws IOException {
        List<VersionRecord> history = history(name);
        return VersionDiff.compare(manifest(find(history, name, before)), manifest(find(history, name, after)));
    }

    private FileManifest manifest(VersionRecord version) throws IOException {
        try {
            return manifests.load(version.manifestId());
        } catch (NoSuchFileException e) {
            throw new IntegrityException("Missing manifest for version " + version.id(), e);
        }
    }

    private void preflight(String name, Optional<UUID> expected, Optional<String> message) throws IOException {
        Objects.requireNonNull(expected);
        VersionRecord.requireName(name);
        VersionRecord.requireMessage(message);
        Optional<UUID> current = head(name).map(VersionRecord::id);
        if (!expected.equals(current)) {
            throw new VersionConflictException(name, expected, current);
        }
    }

    private VersionRecord append(String name, Optional<UUID> expected, Optional<String> message, UUID manifest)
            throws IOException {
        var record = new VersionRecord(UUID.randomUUID(), name, manifest, expected, Instant.now(), message);
        versions.compareAndAppend(record);
        return record;
    }

    private static VersionRecord find(List<VersionRecord> history, String name, UUID id) throws NoSuchFileException {
        Objects.requireNonNull(id);
        return history.stream().filter(version -> version.id().equals(id)).findFirst()
                .orElseThrow(() -> new NoSuchFileException("Version " + id + " is not in the history of " + name));
    }
}
