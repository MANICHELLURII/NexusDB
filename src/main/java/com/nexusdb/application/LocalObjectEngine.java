package com.nexusdb.application;

import com.nexusdb.core.chunking.FixedSizeChunker;
import com.nexusdb.core.hashing.Sha256;
import com.nexusdb.core.manifest.ChunkRef;
import com.nexusdb.core.manifest.FileManifest;
import com.nexusdb.core.manifest.ManifestStore;
import com.nexusdb.core.storage.ChunkStore;
import com.nexusdb.exception.IntegrityException;
import com.nexusdb.infrastructure.AtomicFiles;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.UUID;

public final class LocalObjectEngine {
    private final ChunkStore chunks;
    private final ManifestStore manifests;
    private final FixedSizeChunker chunker;

    public LocalObjectEngine(ChunkStore chunks, ManifestStore manifests, FixedSizeChunker chunker) {
        this.chunks = chunks;
        this.manifests = manifests;
        this.chunker = chunker;
    }

    public FileManifest ingest(Path source) throws IOException {
        FileManifest manifest;
        try (var input = Files.newInputStream(source)) {
            manifest = prepare(input, source.getFileName().toString());
        }
        manifests.save(manifest);
        return manifest;
    }

    public FileManifest prepare(InputStream source, String filename) throws IOException {
        var references = new ArrayList<ChunkRef>();
        var fileDigest = Sha256.digest();
        chunker.consume(source, data -> {
            if (references.size() == FileManifest.MAX_CHUNK_REFERENCES) {
                throw new IOException("File exceeds the manifest chunk reference limit");
            }
            references.add(chunks.put(data));
            fileDigest.update(data);
        });
        long size = references.stream().mapToLong(ChunkRef::size).sum();
        return new FileManifest(UUID.randomUUID(), filename, size, Instant.now(), references, Sha256.finish(fileDigest));
    }

    public FileManifest reconstruct(UUID id, Path destination) throws IOException {
        checkInterrupted();
        return reconstruct(manifests.load(id), destination);
    }

    FileManifest reconstruct(FileManifest manifest, Path destination) throws IOException {
        checkInterrupted();
        AtomicFiles.publishNew(destination.toAbsolutePath(), temporary -> {
            try (var output = Files.newOutputStream(temporary)) {
                writeVerified(manifest, output);
            }
        });
        return manifest;
    }

    public void writeVerified(FileManifest manifest, OutputStream destination) throws IOException {
        checkInterrupted();
        var fileDigest = Sha256.digest();
        var output = new DigestOutputStream(destination, fileDigest);
        byte[] buffer = new byte[8192];
        long size = 0;
        for (ChunkRef reference : manifest.chunks()) {
            size += copyVerifiedChunk(reference, output, buffer);
        }
        if (size != manifest.size() || !Sha256.finish(fileDigest).equals(manifest.fileHash())) {
            throw new IntegrityException("Reconstructed file disagrees with manifest: " + manifest.id());
        }
        checkInterrupted();
    }

    private long copyVerifiedChunk(ChunkRef reference, OutputStream output, byte[] buffer) throws IOException {
        checkInterrupted();
        var digest = Sha256.digest();
        long size = 0;
        InputStream source;
        try {
            source = chunks.open(reference.hash());
        } catch (NoSuchFileException e) {
            throw new IntegrityException("Missing chunk: " + reference.hash(), e);
        }
        try (source) {
            for (int read; (read = source.read(buffer)) != -1;) {
                checkInterrupted();
                size += read;
                if (size > reference.size()) {
                    throw new IntegrityException("Oversized chunk: " + reference.hash());
                }
                digest.update(buffer, 0, read);
                output.write(buffer, 0, read);
            }
        }
        if (size != reference.size() || !Sha256.finish(digest).equals(reference.hash())) {
            throw new IntegrityException("Corrupted chunk: " + reference.hash());
        }
        return size;
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("Restore interrupted before publication");
        }
    }
}
