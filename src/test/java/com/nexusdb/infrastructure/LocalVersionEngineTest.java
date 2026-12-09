package com.nexusdb.infrastructure;

import com.nexusdb.application.LocalObjectEngine;
import com.nexusdb.application.LocalVersionEngine;
import com.nexusdb.core.chunking.FixedSizeChunker;
import com.nexusdb.core.version.VersionDiff.Kind;
import com.nexusdb.core.version.VersionRecord;
import com.nexusdb.exception.IntegrityException;
import com.nexusdb.exception.VersionConflictException;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class LocalVersionEngineTest {
    private static final String NAME = "sample";
    private static final Optional<String> NO_MESSAGE = Optional.empty();
    @TempDir Path directory;

    @Test
    void sequentialVersionsAndRollbackSurviveReopen() throws Exception {
        var firstEngine = engine(directory);
        assertTrue(firstEngine.head(NAME).isEmpty());
        var first = firstEngine.commit(NAME, source("first", "11112222"), Optional.empty(), Optional.of("initial"));
        var second = firstEngine.commit(NAME, source("second", "11113333"), Optional.of(first.id()), NO_MESSAGE);
        var third = firstEngine.commit(NAME, source("third", "11114444"), Optional.of(second.id()), NO_MESSAGE);
        assertTrue(first.parentId().isEmpty());
        assertEquals(Optional.of("initial"), first.message());
        assertEquals(Optional.of(third), firstEngine.head(NAME));

        var reader = engine(directory);
        assertEquals(List.of(third, second, first), reader.history(NAME));
        Path output = directory.resolve("first-restore");
        reader.checkout(NAME, first.id(), output);
        assertEquals("11112222", Files.readString(output));
        assertEquals(4, countFiles(directory.resolve("chunks")));

        var rollback = reader.rollback(NAME, first.id(), third.id(), Optional.of("restore baseline"));
        assertEquals(first.manifestId(), rollback.manifestId());
        assertEquals(Optional.of(third.id()), rollback.parentId());
        assertEquals(List.of(rollback, third, second, first), engine(directory).history(NAME));
        Path restored = directory.resolve("rolled-back");
        reader.checkout(NAME, rollback.id(), restored);
        assertEquals(-1, Files.mismatch(output, restored));
        assertEquals(4, countFiles(directory.resolve("chunks")));
        assertEquals(3, countFiles(directory.resolve("manifests")));
    }

    @Test
    void computesPositionalDiffAndContentReuseAcrossPositions() throws Exception {
        var engine = engine(directory);
        var first = engine.commit(NAME, source("first", "111122223333"), Optional.empty(), NO_MESSAGE);
        var second = engine.commit(NAME, source("second", "2222222244441111"), Optional.of(first.id()), NO_MESSAGE);
        var diff = engine.diff(NAME, first.id(), second.id());
        assertEquals(1, diff.count(Kind.REUSED));
        assertEquals(2, diff.count(Kind.CHANGED));
        assertEquals(1, diff.count(Kind.ADDED));
        assertEquals(0, diff.count(Kind.REMOVED));
        assertEquals(3, diff.contentReused());
        assertEquals(1, engine.diff(NAME, second.id(), first.id()).count(Kind.REMOVED));
    }

    @Test
    void rejectsStaleExpectedVersionAndUnrelatedRollbackTarget() throws Exception {
        var engine = engine(directory);
        var first = engine.commit(NAME, source("first", "1111"), Optional.empty(), NO_MESSAGE);
        var second = engine.commit(NAME, source("second", "2222"), Optional.of(first.id()), NO_MESSAGE);
        var other = engine.commit("other", source("other", "3333"), Optional.empty(), NO_MESSAGE);
        var failure = assertThrows(VersionConflictException.class,
                () -> engine.commit(NAME, directory.resolve("absent"), Optional.of(first.id()), NO_MESSAGE));
        assertEquals(Optional.of(first.id()), failure.expected());
        assertEquals(Optional.of(second.id()), failure.actual());
        assertThrows(VersionConflictException.class, () -> engine.rollback(NAME, first.id(), first.id(), NO_MESSAGE));
        assertThrows(NoSuchFileException.class, () -> engine.rollback(NAME, other.id(), second.id(), NO_MESSAGE));
        assertEquals(List.of(second, first), engine.history(NAME));
    }

    @Test
    void competingThreadsHaveOneWinner() throws Exception {
        var first = engine(directory).commit(NAME, source("first", "base"), Optional.empty(), NO_MESSAGE);
        Path left = source("left", "left");
        Path right = source("right", "rght");
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> compete(directory, left, first.id(), start));
            var b = pool.submit(() -> compete(directory, right, first.id(), start));
            start.countDown();
            assertNotEquals(a.get(30, TimeUnit.SECONDS), b.get(30, TimeUnit.SECONDS));
        }
        assertEquals(2, engine(directory).history(NAME).size());
        assertEquals(2, countFiles(directory.resolve("versions")));
    }

    @Test
    void competingIndependentJvmsHaveOneWinner() throws Exception {
        var first = engine(directory).commit(NAME, source("initial", "base"), Optional.empty(), NO_MESSAGE);
        Path gate = directory.resolve("go");
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = classes(Worker.class) + File.pathSeparator + classes(LocalVersionEngine.class);
        var workers = new ArrayList<Process>();
        try {
            for (int i = 0; i < 2; i++) {
                workers.add(new ProcessBuilder(java, "-cp", classpath, Worker.class.getName(), directory.toString(),
                        first.manifestId().toString(), first.id().toString(), gate.toString(), Integer.toString(i))
                        .redirectErrorStream(true).redirectOutput(directory.resolve("worker-" + i + ".log").toFile())
                        .start());
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            for (int i = 0; i < workers.size(); i++) {
                while (!Files.exists(directory.resolve("ready-" + i))) {
                    assertTrue(workers.get(i).isAlive() && System.nanoTime() < deadline,
                            Files.readString(directory.resolve("worker-" + i + ".log")));
                    Thread.sleep(15);
                }
            }
            Files.createFile(gate);
            var exitCodes = new ArrayList<Integer>();
            for (Process process : workers) {
                assertTrue(process.waitFor(30, TimeUnit.SECONDS));
                exitCodes.add(process.exitValue());
            }
            exitCodes.sort(Integer::compareTo);
            assertEquals(List.of(0, 3), exitCodes, () -> {
                try {
                    return Files.readString(directory.resolve("worker-0.log"))
                            + Files.readString(directory.resolve("worker-1.log"));
                } catch (IOException e) {
                    return e.toString();
                }
            });
        } finally {
            for (Process process : workers) {
                if (process.isAlive()) {
                    process.destroyForcibly();
                    process.waitFor(5, TimeUnit.SECONDS);
                }
            }
        }
        assertEquals(2, engine(directory).history(NAME).size());
        assertEquals(2, countFiles(directory.resolve("versions")));
    }

    @Test
    void failedReferencePublicationLeavesOldHeadAndAnUnreachableRecord() throws Exception {
        var store = new LocalVersionStore(directory);
        var prior = engine(directory).commit(NAME, source("first", "1111"), Optional.empty(), NO_MESSAGE);
        var after = new VersionRecord(UUID.randomUUID(), NAME, prior.manifestId(), Optional.of(prior.id()),
                Instant.now(), NO_MESSAGE);
        var failing = new LocalVersionStore(directory, (path, id) -> AtomicFiles.replaceAtomically(path, temporary -> {
            Files.writeString(temporary, "partial");
            throw new IOException("injected reference write failure");
        }));
        assertThrows(IOException.class, () -> failing.compareAndAppend(after));
        assertEquals(Optional.of(prior), store.head(NAME));
        assertEquals(after, store.load(after.id()));
        assertEquals(List.of(prior), engine(directory).history(NAME));
        assertThrows(NoSuchFileException.class,
                () -> engine(directory).checkout(NAME, after.id(), directory.resolve("restore")));
        assertEquals(1, countFiles(directory.resolve("refs")));
        assertEquals(2, countFiles(directory.resolve("versions")));
        engine(directory).commit(NAME, source("next", "2222"), Optional.of(prior.id()), NO_MESSAGE);
        assertEquals(2, engine(directory).history(NAME).size());
    }

    @Test
    void rejectsCorruptParentsAndMissingManifests() throws Exception {
        var engine = engine(directory);
        var root = engine.commit(NAME, source("first", "1111"), Optional.empty(), NO_MESSAGE);
        var tip = engine.commit(NAME, source("second", "2222"), Optional.of(root.id()), NO_MESSAGE);
        Files.delete(directory.resolve("manifests").resolve(root.manifestId() + ".nxm"));
        assertThrows(IntegrityException.class,
                () -> engine.checkout(NAME, root.id(), directory.resolve("missing-manifest")));
        Path metadata = versionPath(tip.id());
        byte[] bytes = Files.readAllBytes(metadata);
        var other = engine.commit("other", source("third", "3333"), Optional.empty(), NO_MESSAGE);
        ByteBuffer.wrap(bytes).position(20 + 2 + NAME.length() + 16 + 1)
                .putLong(other.id().getMostSignificantBits()).putLong(other.id().getLeastSignificantBits());
        Files.write(metadata, bytes);
        assertThrows(IntegrityException.class, () -> engine.history(NAME));
        Files.delete(versionPath(other.id()));
        assertThrows(IntegrityException.class, () -> engine.history(NAME));
    }

    @ParameterizedTest
    @ValueSource(strings = {"../escape", "a/b", "Upper", ".hidden", "x:y"})
    void rejectsUnsafeObjectNames(String name) {
        assertThrows(IllegalArgumentException.class, () -> engine(directory).head(name));
    }

    @Test
    void rejectsInvalidIdentifiersAndSelfParent() {
        assertThrows(IllegalArgumentException.class, () -> VersionRecord.parseId("1-1-1-1-1"));
        assertThrows(IllegalArgumentException.class,
                () -> VersionRecord.parseId("D4F47206-6F16-4E7F-8FAF-30BD9C942BE2"));
        UUID id = UUID.randomUUID();
        assertThrows(IllegalArgumentException.class,
                () -> new VersionRecord(id, NAME, id, Optional.of(id), Instant.now(), NO_MESSAGE));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 19, 21})
    void rejectsTruncatedOrTrailingReferenceBytes(int length) throws Exception {
        var engine = engine(directory);
        engine.commit(NAME, source("first", "1111"), Optional.empty(), NO_MESSAGE);
        Path path = directory.resolve("refs").resolve("ref-" + NAME);
        Files.write(path, java.util.Arrays.copyOf(Files.readAllBytes(path), length));
        assertThrows(IntegrityException.class, () -> engine.head(NAME));
    }

    @Test
    void rejectsBadVersionMarkerAndMissingHeadRecord() throws Exception {
        var engine = engine(directory);
        var version = engine.commit(NAME, source("first", "1111"), Optional.empty(), NO_MESSAGE);
        Path path = versionPath(version.id());
        byte[] bytes = Files.readAllBytes(path);
        bytes[20 + 2 + NAME.length() + 16] = 2;
        Files.write(path, bytes);
        assertThrows(IntegrityException.class, () -> engine.head(NAME));
        Files.delete(path);
        assertThrows(IntegrityException.class, () -> engine.head(NAME));
    }

    private Path versionPath(UUID id) {
        return directory.resolve("versions").resolve(id + ".nxv");
    }

    private Path source(String name, String content) throws IOException {
        return Files.writeString(directory.resolve(name), content);
    }

    private static long countFiles(Path root) throws IOException {
        try (var files = Files.walk(root)) {
            return files.filter(Files::isRegularFile).count();
        }
    }

    private static String classes(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    private static boolean compete(Path root, Path source, UUID expected, CountDownLatch gate) throws Exception {
        gate.await();
        try {
            engine(root).commit(NAME, source, Optional.of(expected), NO_MESSAGE);
            return true;
        } catch (VersionConflictException e) {
            return false;
        }
    }

    private static LocalVersionEngine engine(Path root) {
        var manifests = new LocalManifestStore(root);
        var objects = new LocalObjectEngine(new LocalChunkStore(root), manifests, new FixedSizeChunker(4));
        return new LocalVersionEngine(objects, manifests, new LocalVersionStore(root));
    }

    public static class Worker {
        public static void main(String[] args) throws Exception {
            Path gate = Path.of(args[3]);
            Files.createFile(gate.resolveSibling("ready-" + args[4]));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!Files.exists(gate)) {
                if (System.nanoTime() >= deadline) {
                    throw new IOException("Start gate timed out");
                }
                Thread.sleep(10);
            }
            var candidate = new VersionRecord(UUID.randomUUID(), NAME, UUID.fromString(args[1]),
                    Optional.of(UUID.fromString(args[2])), Instant.now(), NO_MESSAGE);
            try {
                new LocalVersionStore(Path.of(args[0])).compareAndAppend(candidate);
            } catch (VersionConflictException e) {
                System.exit(3);
            }
        }
    }
}
