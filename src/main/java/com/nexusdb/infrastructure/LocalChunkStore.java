package com.nexusdb.infrastructure;

import com.nexusdb.core.hashing.Sha256;
import com.nexusdb.core.manifest.ChunkRef;
import com.nexusdb.core.storage.ChunkStore;
import com.nexusdb.exception.IntegrityException;
import java.io.IOException;
import java.io.InputStream;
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
            Files.createDirectories(destination.getParent());
            try {
                AtomicFiles.publishNew(destination, temporary -> Files.write(temporary, snapshot));
                return reference;
            } catch (FileAlreadyExistsException e) {
                // The namespace operation arbitrates concurrent publication.
            }
        }
        try (var existing = FileChannel.open(destination, NOFOLLOW_LINKS)) {
            if (existing.size() != reference.size()
                    || !Sha256.hash(Channels.newInputStream(existing)).equals(reference.hash())) {
                throw new IntegrityException("Existing chunk is corrupt: " + reference.hash());
            }
        }
        return reference;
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
