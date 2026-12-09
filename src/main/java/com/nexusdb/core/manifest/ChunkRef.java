package com.nexusdb.core.manifest;

import com.nexusdb.core.chunking.FixedSizeChunker;
import com.nexusdb.core.hashing.Sha256;

public record ChunkRef(String hash, int size) {
    public ChunkRef {
        Sha256.requireId(hash);
        requireSize(size);
    }

    public static void requireSize(int size) {
        if (size <= 0 || size > FixedSizeChunker.MAX_CHUNK_SIZE) {
            throw new IllegalArgumentException("Chunk size must be in [1, " + FixedSizeChunker.MAX_CHUNK_SIZE + "]");
        }
    }
}
