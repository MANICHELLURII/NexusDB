package com.nexusdb.infrastructure;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.WRITE;

public final class AtomicFiles {
    private AtomicFiles() {}

    public static void publishNew(Path destination, Writer writer) throws IOException {
        publish(destination, writer, staged -> {
            // The complete file becomes visible without replacing an existing name.
            try {
                Files.createLink(destination, staged);
            } catch (UnsupportedOperationException e) {
                throw new IOException("Publication requires same-directory hard links: " + destination, e);
            }
        });
    }

    static void replaceAtomically(Path destination, Writer writer) throws IOException {
        publish(destination, writer, staged -> {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedIOException("Interrupted before replacing reference: " + destination);
            }
            Files.move(staged, destination, ATOMIC_MOVE, REPLACE_EXISTING);
        });
    }

    private static void publish(Path destination, Writer writer, Writer publisher) throws IOException {
        if (destination.getParent() == null) {
            throw new IOException("Publication requires a destination with a parent directory: " + destination);
        }
        try (var staged = new StagedFile(Files.createTempFile(destination.getParent(), ".pending-", ".tmp"))) {
            writer.write(staged.path());
            try (FileChannel channel = FileChannel.open(staged.path(), WRITE)) {
                channel.force(true);
            }
            publisher.write(staged.path());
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
