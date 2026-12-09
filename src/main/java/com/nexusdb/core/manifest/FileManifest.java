package com.nexusdb.core.manifest;

import com.nexusdb.core.hashing.Sha256;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

public record FileManifest(UUID id, String filename, long size, Instant createdAt,
                           List<ChunkRef> chunks, String fileHash) {
    public static final int MAX_CHUNK_REFERENCES = 65_536;

    public FileManifest {
        Objects.requireNonNull(id);
        Objects.requireNonNull(filename);
        Objects.requireNonNull(createdAt);
        if (size < 0 || chunks.size() > MAX_CHUNK_REFERENCES) {
            throw new IllegalArgumentException("Invalid file size or too many chunk references");
        }
        chunks = List.copyOf(chunks);
        Sha256.requireId(fileHash);
        if (size != chunks.stream().mapToLong(ChunkRef::size).sum()) {
            throw new IllegalArgumentException("File size disagrees with its chunk references");
        }
    }
}
