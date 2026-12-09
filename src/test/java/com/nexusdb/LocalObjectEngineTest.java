package com.nexusdb;

import com.nexusdb.application.LocalObjectEngine;
import com.nexusdb.core.chunking.FixedSizeChunker;
import com.nexusdb.core.hashing.Sha256;
import com.nexusdb.core.manifest.ChunkRef;
import com.nexusdb.core.manifest.FileManifest;
import com.nexusdb.exception.IntegrityException;
import com.nexusdb.infrastructure.LocalChunkStore;
import com.nexusdb.infrastructure.LocalManifestStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class LocalObjectEngineTest {
    @TempDir Path temporary;
    private Path root;
    private LocalObjectEngine engine;

    @BeforeEach
    void setup() {
        root = temporary.resolve("storage");
        engine = engine(4);
    }

    @ParameterizedTest
    @CsvSource({"0, 0, 0", "3, 1, 3", "4, 1, 4", "8, 2, 4", "10, 3, 2"})
    void roundTripsBinaryFilesAfterReopen(int length, int count, int lastSize) throws Exception {
        byte[] bytes = new byte[length];
        new Random(17).nextBytes(bytes);
        Path source = Files.write(temporary.resolve("sourcé.bin"), bytes);
        FileManifest manifest = engine.ingest(source);
        assertEquals(count, manifest.chunks().size());
        if (count > 0) {
            assertEquals(lastSize, manifest.chunks().getLast().size());
        }
        assertEquals(length, manifest.size());
        assertEquals("sourcé.bin", manifest.filename());
        assertEquals(Sha256.hash(bytes), manifest.fileHash());
        assertEquals(manifest, new LocalManifestStore(root).load(manifest.id()));
        assertThrows(UnsupportedOperationException.class, () -> manifest.chunks().clear());

        Path restored = temporary.resolve("restored.bin");
        assertEquals(manifest, engine(7).reconstruct(manifest.id(), restored));
        assertArrayEquals(bytes, Files.readAllBytes(restored));
        assertNoTemporaryFiles();
    }

    @Test
    void crossesDefaultFourMiBBoundary() throws Exception {
        byte[] bytes = new byte[4 * 1024 * 1024 + 17];
        new Random(23).nextBytes(bytes);
        Path source = Files.write(temporary.resolve("large.bin"), bytes);
        FileManifest manifest = engine(FixedSizeChunker.DEFAULT_CHUNK_SIZE).ingest(source);
        assertEquals(List.of(4 * 1024 * 1024, 17), manifest.chunks().stream().map(ChunkRef::size).toList());
        Path restored = temporary.resolve("restored.bin");
        engine.reconstruct(manifest.id(), restored);
        assertEquals(-1, Files.mismatch(source, restored));
    }

    @Test
    void preservesRepeatedReferencesAndDeduplicatesAcrossFiles() throws Exception {
        var first = ingest("first", "ABCDABCD1234");
        var second = ingest("second", "ABCD5678");
        assertEquals(first.chunks().get(0), first.chunks().get(1));
        assertEquals(first.chunks().get(0), second.chunks().get(0));
        assertEquals(3, chunkCount());
        Path restored = temporary.resolve("restored");
        engine.reconstruct(first.id(), restored);
        assertEquals("ABCDABCD1234", Files.readString(restored));
    }

    @Test
    void detectsMissingChunkAndKeepsExistingDestination() throws Exception {
        var manifest = ingest("source", "ABCDEFGH");
        Files.delete(chunkPath(manifest.chunks().getLast()));
        Path destination = Files.writeString(temporary.resolve("existing"), "keep");
        IntegrityException failure = assertThrows(IntegrityException.class,
                () -> engine.reconstruct(manifest.id(), destination));
        assertTrue(failure.getMessage().contains("Missing chunk"));
        assertEquals("keep", Files.readString(destination));
        assertNoTemporaryFiles();
    }

    @Test
    void detectsCorruptionAndRefusesToOverwriteExistingChunk() throws Exception {
        var manifest = ingest("source", "ABCDEFGH");
        Path chunk = chunkPath(manifest.chunks().getLast());
        Files.writeString(chunk, "bad!");
        Path destination = temporary.resolve("missing");
        assertThrows(IntegrityException.class, () -> engine.reconstruct(manifest.id(), destination));
        assertFalse(Files.exists(destination));
        assertThrows(IntegrityException.class, () -> ingest("duplicate", "EFGH"));
        assertEquals("bad!", Files.readString(chunk));
        assertNoTemporaryFiles();
    }

    @Test
    void verifiesWholeFileDigestEvenWhenAllChunksAreValid() throws Exception {
        var original = ingest("source", "ABCDEFGH");
        var bad = new FileManifest(UUID.randomUUID(), original.filename(), original.size(), Instant.now(),
                original.chunks().reversed(), original.fileHash());
        new LocalManifestStore(root).save(bad);
        Path destination = temporary.resolve("missing");
        assertThrows(IntegrityException.class, () -> engine.reconstruct(bad.id(), destination));
        assertFalse(Files.exists(destination));
        assertNoTemporaryFiles();
    }

    @Test
    void rejectsTruncatedManifest() throws Exception {
        var manifest = ingest("source", "ABCD");
        Path file = root.resolve("manifests").resolve(manifest.id() + ".nxm");
        Files.write(file, new byte[] {0x4E, 0x58, 0x4D, 0x31});
        assertThrows(IntegrityException.class, () -> new LocalManifestStore(root).load(manifest.id()));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"../outside", "aa/bb", "ABCDEF", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaag"})
    void rejectsInvalidChunkIdentifiers(String hash) {
        assertThrows(IllegalArgumentException.class, () -> new LocalChunkStore(root).open(hash));
    }

    @Test
    void concurrentDuplicateWritesPublishOnlyOneCompleteChunk() throws Exception {
        byte[] content = new byte[128 * 1024];
        new Random(37).nextBytes(content);
        var start = new CountDownLatch(1);
        var writers = new ArrayList<Future<ChunkRef>>();
        try (var executor = Executors.newFixedThreadPool(8)) {
            for (int i = 0; i < 8; i++) {
                writers.add(executor.submit(() -> {
                    var store = new LocalChunkStore(root);
                    start.await();
                    ChunkRef reference = store.put(content);
                    try (var input = store.open(reference.hash())) {
                        assertArrayEquals(content, input.readAllBytes());
                    }
                    return reference;
                }));
            }
            start.countDown();
            for (var writer : writers) {
                assertEquals(new ChunkRef(Sha256.hash(content), content.length), writer.get(15, TimeUnit.SECONDS));
            }
        }
        assertEquals(1, chunkCount());
        assertNoTemporaryFiles();
    }

    @Test
    void duplicateManifestPublicationCleansStagingFile() throws Exception {
        var manifest = ingest("source", "ABCD");
        var store = new LocalManifestStore(root);
        assertThrows(java.nio.file.FileAlreadyExistsException.class, () -> store.save(manifest));
        assertEquals(manifest, store.load(manifest.id()));
        assertNoTemporaryFiles();
    }

    private LocalObjectEngine engine(int size) {
        return new LocalObjectEngine(new LocalChunkStore(root), new LocalManifestStore(root), new FixedSizeChunker(size));
    }

    private FileManifest ingest(String name, String content) throws Exception {
        return engine.ingest(Files.writeString(temporary.resolve(name), content));
    }

    private Path chunkPath(ChunkRef reference) {
        String hash = reference.hash();
        return root.resolve("chunks").resolve(hash.substring(0, 2)).resolve(hash.substring(2, 4)).resolve(hash);
    }

    private long chunkCount() throws Exception {
        try (var paths = Files.walk(root.resolve("chunks"))) {
            return paths.filter(Files::isRegularFile).count();
        }
    }

    private void assertNoTemporaryFiles() throws Exception {
        try (var paths = Files.walk(temporary)) {
            assertFalse(paths.anyMatch(path -> path.getFileName().toString().endsWith(".tmp")));
        }
    }
}
