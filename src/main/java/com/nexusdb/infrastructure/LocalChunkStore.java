package com.nexusdb.infrastructure;

import com.nexusdb.core.hashing.Sha256;
import com.nexusdb.core.manifest.ChunkRef;
import com.nexusdb.core.storage.ChunkStore;
import com.nexusdb.exception.IntegrityException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

public final class LocalChunkStore implements ChunkStore {
    private final Path chunks;

    public LocalChunkStore(Path root) {
        chunks = root.toAbsolutePath().resolve("chunks");
    }

    @Override
    public ChunkRef put(byte[] data) throws IOException {
        ChunkRef.requireSize(data.length);
        byte[] snapshot = data.clone();
        ChunkRef reference = new ChunkRef(Sha256.hash(snapshot), snapshot.length);
        Path destination = path(reference.hash());
        if (Files.notExists(destination, NOFOLLOW_LINKS)) {
            return publish(reference, destination, temporary -> Files.write(temporary, snapshot));
        }
        verifyExisting(reference);
        return reference;
    }

    public ChunkRef putVerified(ChunkRef expected, InputStream source) throws IOException {
        Path destination = path(expected.hash());
        if (Files.isRegularFile(destination, NOFOLLOW_LINKS)) {
            verifyUpload(expected, source, OutputStream.nullOutputStream());
            verifyExisting(expected);
            return expected;
        }
        return publish(expected, destination, temporary -> stage(expected, source, temporary));
    }

    public void repairVerified(ChunkRef expected, InputStream source) throws IOException {
        Path destination = path(expected.hash());
        Files.createDirectories(destination.getParent());
        AtomicFiles.replaceAtomically(destination, staged -> stage(expected, source, staged));
    }

    public long delete(String hash) throws IOException {
        Path destination = path(hash);
        try {
            long bytes = Files.readAttributes(destination, java.nio.file.attribute.BasicFileAttributes.class, NOFOLLOW_LINKS).size();
            return Files.deleteIfExists(destination) ? bytes : 0;
        } catch (java.nio.file.NoSuchFileException e) {
            return 0;
        }
    }

    private static void stage(ChunkRef expected, InputStream source, Path temporary) throws IOException {
        try (var output = Files.newOutputStream(temporary)) {
            verifyUpload(expected, source, output);
        }
    }

    private static void verifyUpload(ChunkRef expected, InputStream source, OutputStream output) throws IOException {
        var digest = Sha256.digest();
        int remaining = expected.size();
        byte[] buffer = new byte[8192];
        while (remaining > 0) {
            int read = source.read(buffer, 0, Math.min(buffer.length, remaining));
            if (read == -1) {
                throw new IntegrityException("Truncated chunk upload");
            }
            digest.update(buffer, 0, read);
            output.write(buffer, 0, read);
            remaining -= read;
        }
        if (source.read() != -1 || !Sha256.finish(digest).equals(expected.hash())) {
            throw new IntegrityException("Chunk upload failed length or SHA-256 verification");
        }
    }

    private ChunkRef publish(ChunkRef ref, Path destination, AtomicFiles.Writer writer) throws IOException {
        Files.createDirectories(destination.getParent());
        try {
            AtomicFiles.publishNew(destination, writer);
        } catch (FileAlreadyExistsException e) {
            // The namespace operation arbitrates concurrent publication.
            verifyExisting(ref);
        }
        return ref;
    }

    private void verifyExisting(ChunkRef ref) throws IOException {
        try (var existing = openVerified(ref.hash())) {
            if (existing.size() != ref.size()) {
                throw new IntegrityException("Existing chunk has an incorrect size: " + ref.hash());
            }
        }
    }

    public VerifiedChunk openVerified(String hash) throws IOException {
        FileChannel channel = FileChannel.open(path(hash), NOFOLLOW_LINKS);
        InputStream input = Channels.newInputStream(channel);
        try {
            long size = channel.size();
            if (size < 1 || size > com.nexusdb.core.chunking.FixedSizeChunker.MAX_CHUNK_SIZE
                    || !Sha256.hash(input).equals(hash) || channel.size() != size) {
                throw new IntegrityException("Stored chunk failed verification: " + hash);
            }
            channel.position(0);
            return new VerifiedChunk((int) size, input);
        } catch (IOException | RuntimeException | Error failure) {
            try {
                channel.close();
            } catch (IOException close) {
                failure.addSuppressed(close);
            }
            throw failure;
        }
    }

    public record VerifiedChunk(int size, InputStream input) implements AutoCloseable {
        @Override
        public void close() throws IOException {
            input.close();
        }
    }

    @Override
    public InputStream open(String hash) throws IOException {
        return Files.newInputStream(path(hash), NOFOLLOW_LINKS);
    }

    private Path path(String hash) {
        Sha256.requireId(hash);
        return chunks.resolve(hash.substring(0, 2)).resolve(hash.substring(2, 4)).resolve(hash);
    }
}
