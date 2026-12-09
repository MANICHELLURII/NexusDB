package com.nexusdb.core.chunking;

import java.io.IOException;
import java.io.InputStream;

public final class FixedSizeChunker {
    public static final int DEFAULT_CHUNK_SIZE = 4 * 1024 * 1024;
    public static final int MAX_CHUNK_SIZE = 16 * 1024 * 1024;
    private final int chunkSize;

    public FixedSizeChunker(int chunkSize) {
        if (chunkSize <= 0 || chunkSize > MAX_CHUNK_SIZE) {
            throw new IllegalArgumentException("Chunk size must be in [1, " + MAX_CHUNK_SIZE + "]");
        }
        this.chunkSize = chunkSize;
    }

    public void consume(InputStream input, ChunkConsumer consumer) throws IOException {
        while (true) {
            byte[] chunk = input.readNBytes(chunkSize);
            if (chunk.length == 0) {
                return;
            }
            consumer.accept(chunk);
        }
    }

    @FunctionalInterface
    public interface ChunkConsumer {
        void accept(byte[] chunk) throws IOException;
    }
}
