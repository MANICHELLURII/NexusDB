package com.nexusdb;

import com.nexusdb.application.LocalObjectEngine;
import com.nexusdb.core.chunking.FixedSizeChunker;
import com.nexusdb.core.hashing.Sha256;
import com.nexusdb.core.manifest.ChunkRef;
import com.nexusdb.core.storage.ChunkStore;
import com.nexusdb.infrastructure.AtomicFiles;
import com.nexusdb.infrastructure.LocalChunkStore;
import com.nexusdb.infrastructure.LocalManifestStore;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class LocalPublicationAuditTest {
    @TempDir Path directory;

    @Test
    void independentProcessesPublishOneCompleteChunk() throws Exception {
        Path source = directory.resolve("source");
        byte[] content = new byte[FixedSizeChunker.DEFAULT_CHUNK_SIZE];
        new java.util.Random(42).nextBytes(content);
        Files.write(source, content);
        Path store = directory.resolve("store");
        Path gate = directory.resolve("start");
        var workers = new ArrayList<Process>();
        try {
            String executable = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            String classpath = location(Worker.class) + File.pathSeparator + location(LocalChunkStore.class);
            for (int index = 0; index < 3; index++) {
                workers.add(new ProcessBuilder(executable, "-cp", classpath, Worker.class.getName(),
                        store.toString(), source.toString(), gate.toString(), Integer.toString(index))
                        .redirectErrorStream(true).redirectOutput(directory.resolve("worker-" + index + ".log").toFile())
                        .start());
            }
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            for (int index = 0; index < workers.size(); index++) {
                while (!Files.exists(directory.resolve("ready-" + index))) {
                    assertTrue(workers.get(index).isAlive() && System.nanoTime() < deadline,
                            Files.readString(directory.resolve("worker-" + index + ".log")));
                    Thread.sleep(15);
                }
            }
            Files.createFile(gate);
            for (int index = 0; index < workers.size(); index++) {
                Process worker = workers.get(index);
                assertTrue(worker.waitFor(30, TimeUnit.SECONDS), "Writer timed out");
                assertEquals(0, worker.exitValue(), Files.readString(directory.resolve("worker-" + index + ".log")));
            }
            try (var paths = Files.walk(store)) {
                assertEquals(1, paths.filter(Files::isRegularFile).count());
            }
            try (var input = new LocalChunkStore(store).open(Sha256.hash(content))) {
                assertArrayEquals(content, input.readAllBytes());
            }
        } finally {
            for (Process worker : workers) {
                if (worker.isAlive()) {
                    worker.destroyForcibly();
                    worker.waitFor(5, TimeUnit.SECONDS);
                }
            }
        }
    }

    @Test
    void streamsFileLargerThanChildHeap() throws Exception {
        Path source = directory.resolve("large");
        byte[] chunk = new byte[FixedSizeChunker.DEFAULT_CHUNK_SIZE];
        try (var output = Files.newOutputStream(source)) {
            for (int index = 0; index < 10; index++) {
                chunk[0] = (byte) index;
                output.write(chunk);
            }
        }
        String executable = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = location(Worker.class) + File.pathSeparator + location(LocalChunkStore.class);
        Path log = directory.resolve("streaming.log");
        Path destination = directory.resolve("restored");
        Process worker = new ProcessBuilder(executable, "-Xmx24m", "-cp", classpath, Worker.class.getName(),
                "round-trip", directory.resolve("store").toString(), source.toString(), destination.toString())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(worker.waitFor(60, TimeUnit.SECONDS), "Streaming round trip timed out");
            assertEquals(0, worker.exitValue(), Files.readString(log));
        } finally {
            if (worker.isAlive()) {
                worker.destroyForcibly();
                worker.waitFor(5, TimeUnit.SECONDS);
            }
        }
        assertEquals(-1, Files.mismatch(source, destination));
    }

    @Test
    void restoreNeverReplacesExistingDestination() throws Exception {
        var chunks = new LocalChunkStore(directory);
        var engine = engine(chunks);
        Path source = Files.writeString(directory.resolve("source"), "ABCDEF");
        var manifest = engine.ingest(source);
        Path existing = Files.writeString(directory.resolve("restore"), "keep");
        assertThrows(FileAlreadyExistsException.class, () -> engine.reconstruct(manifest.id(), existing));
        assertEquals("keep", Files.readString(existing));
        assertNoStagingFiles(directory);
    }

    @Test
    void interruptedRestoreClosesStreamAndRemovesStagingFile() throws Exception {
        var chunks = new LocalChunkStore(directory);
        var manifest = engine(chunks).ingest(Files.writeString(directory.resolve("source"), "ABCDEFGHI"));
        var closed = new java.util.concurrent.atomic.AtomicBoolean();
        var interruptedChunks = new ChunkStore() {
            @Override
            public ChunkRef put(byte[] data) throws IOException {
                return chunks.put(data);
            }

            @Override
            public InputStream open(String hash) throws IOException {
                InputStream delegate = chunks.open(hash);
                if (!hash.equals(manifest.chunks().getLast().hash())) {
                    return delegate;
                }
                return new java.io.FilterInputStream(delegate) {
                    @Override
                    public int read(byte[] buffer) throws IOException {
                        int count = super.read(buffer);
                        Thread.currentThread().interrupt();
                        return count;
                    }

                    @Override
                    public void close() throws IOException {
                        super.close();
                        closed.set(true);
                    }
                };
            }
        };
        Path destination = directory.resolve("restore");
        try {
            assertThrows(InterruptedIOException.class, () -> engine(interruptedChunks).reconstruct(manifest.id(), destination));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertTrue(closed.get());
        assertFalse(Files.exists(destination));
        assertNoStagingFiles(directory);
    }

    @Test
    void filesystemWithoutHardLinksFailsWithoutPublishingOrLeakingTemporaryData() throws Exception {
        try (var zip = FileSystems.newFileSystem(directory.resolve("unsupported.zip"), Map.of("create", "true"))) {
            Path root = zip.getPath("/");
            assertThrows(IOException.class, () ->
                    AtomicFiles.publishNew(root.resolve("final"), stage -> Files.writeString(stage, "finished")));
            try (var paths = Files.list(root)) {
                assertEquals(0, paths.count());
            }
        }
    }

    private LocalObjectEngine engine(ChunkStore chunks) {
        return new LocalObjectEngine(chunks, new LocalManifestStore(directory), new FixedSizeChunker(4));
    }

    private static String location(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    private static void assertNoStagingFiles(Path root) throws IOException {
        try (var paths = Files.walk(root)) {
            assertFalse(paths.anyMatch(path -> path.getFileName().toString().endsWith(".tmp")));
        }
    }

    public static class Worker {
        public static void main(String[] args) throws Exception {
            if (args[0].equals("round-trip")) {
                Path store = Path.of(args[1]);
                var engine = new LocalObjectEngine(new LocalChunkStore(store), new LocalManifestStore(store),
                        new FixedSizeChunker(FixedSizeChunker.DEFAULT_CHUNK_SIZE));
                var manifest = engine.ingest(Path.of(args[2]));
                engine.reconstruct(manifest.id(), Path.of(args[3]));
                return;
            }
            Path gate = Path.of(args[2]);
            byte[] data = Files.readAllBytes(Path.of(args[1]));
            Files.createFile(gate.resolveSibling("ready-" + args[3]));
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (!Files.exists(gate)) {
                if (System.nanoTime() >= deadline) {
                    throw new IOException("Publication barrier timed out");
                }
                Thread.sleep(10);
            }
            new LocalChunkStore(Path.of(args[0])).put(data);
        }
    }
}
