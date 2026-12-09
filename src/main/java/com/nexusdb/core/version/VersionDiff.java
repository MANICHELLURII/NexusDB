package com.nexusdb.core.version;

import com.nexusdb.core.manifest.ChunkRef;
import com.nexusdb.core.manifest.FileManifest;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

public record VersionDiff(List<Entry> entries, long contentReused) {
    public VersionDiff {
        entries = List.copyOf(entries);
    }

    public enum Kind { ADDED, REMOVED, REUSED, CHANGED }

    // A missing side is null for an added or removed position.
    public record Entry(int index, Kind kind, ChunkRef before, ChunkRef after) {}

    public long count(Kind kind) {
        return entries.stream().filter(entry -> entry.kind() == kind).count();
    }

    public static VersionDiff compare(FileManifest before, FileManifest after) {
        List<ChunkRef> oldChunks = before.chunks();
        List<ChunkRef> newChunks = after.chunks();
        var oldContent = oldChunks.stream().collect(Collectors.toSet());
        var entries = new ArrayList<Entry>(Math.max(oldChunks.size(), newChunks.size()));
        for (int i = 0; i < Math.max(oldChunks.size(), newChunks.size()); i++) {
            ChunkRef oldChunk = i < oldChunks.size() ? oldChunks.get(i) : null;
            ChunkRef newChunk = i < newChunks.size() ? newChunks.get(i) : null;
            Kind kind;
            if (oldChunk == null) {
                kind = Kind.ADDED;
            } else if (newChunk == null) {
                kind = Kind.REMOVED;
            } else {
                kind = Objects.equals(oldChunk, newChunk) ? Kind.REUSED : Kind.CHANGED;
            }
            entries.add(new Entry(i, kind, oldChunk, newChunk));
        }
        return new VersionDiff(entries, newChunks.stream().filter(oldContent::contains).count());
    }
}
