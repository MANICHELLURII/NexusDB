package com.nexusdb.infrastructure;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;

import static java.nio.file.StandardOpenOption.WRITE;

public final class AtomicFiles {
    private AtomicFiles() {}

    public static void publishNew(Path destination, Writer writer) throws IOException {
        if (destination.getParent() == null) {
            throw new IOException("Publication requires a destination with a parent directory: " + destination);
        }
        try (var staged = new StagedFile(Files.createTempFile(destination.getParent(), ".pending-", ".tmp"))) {
            writer.write(staged.path());
            try (FileChannel channel = FileChannel.open(staged.path(), WRITE)) {
                channel.force(true);
            }
            // The complete file becomes visible without replacing an existing name.
            try {
                Files.createLink(destination, staged.path());
            } catch (UnsupportedOperationException e) {
                throw new IOException("Publication requires same-directory hard links: " + destination, e);
            }
        }
    }

    private record StagedFile(Path path) implements AutoCloseable {
        @Override
        public void close() throws IOException {
            Files.deleteIfExists(path);
        }
    }

    @FunctionalInterface
    public interface Writer {
        void write(Path path) throws IOException;
    }
}
