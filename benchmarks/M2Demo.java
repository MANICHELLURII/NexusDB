import com.nexusdb.application.LocalObjectEngine;
import com.nexusdb.application.LocalVersionEngine;
import com.nexusdb.core.chunking.FixedSizeChunker;
import com.nexusdb.core.hashing.Sha256;
import com.nexusdb.core.version.VersionDiff.Kind;
import com.nexusdb.core.version.VersionRecord;
import com.nexusdb.infrastructure.LocalChunkStore;
import com.nexusdb.infrastructure.LocalManifestStore;
import com.nexusdb.infrastructure.LocalVersionStore;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Random;
import java.util.UUID;

public final class M2Demo {
    private static final String OBJECT = "sample";
    private static final int CHUNK = FixedSizeChunker.DEFAULT_CHUNK_SIZE;
    private static final int CHUNKS_PER_FILE = 25;

    public static void main(String[] args) throws IOException {
        Path run = Files.createTempDirectory(Files.createDirectories(Path.of(args[0])), "m2-demo-");
        Path store = run.resolve("storage");
        System.out.println("run=" + run.toAbsolutePath());
        System.out.printf("chunk_bytes=%d heap_max_bytes=%d%n", CHUNK, Runtime.getRuntime().maxMemory());

        var sources = new ArrayList<Path>();
        for (int round = 0; round < 3; round++) {
            Path source = run.resolve("input-" + round + ".bin");
            generate(source, round);
            sources.add(source);
        }

        var writer = engine(store);
        var versions = new ArrayList<VersionRecord>();
        Optional<UUID> expected = Optional.empty();
        long logical = 0;
        for (int i = 0; i < sources.size(); i++) {
            Path source = sources.get(i);
            String label = "commit-" + (i + 1);
            Optional<UUID> parent = expected;
            var version = timed(label, () -> writer.commit(OBJECT, source, parent, Optional.of(label)));
            versions.add(version);
            expected = Optional.of(version.id());
            logical += Files.size(source);
        }
        long unique = uniqueBytes(store);
        require(unique == 35L * CHUNK, "Unexpected unique bytes before rollback");
        printStorage("three-versions", logical, unique);

        var reader = engine(store);
        var first = versions.get(0);
        var second = versions.get(1);
        var third = versions.get(2);
        require(timed("head", () -> reader.head(OBJECT)).orElseThrow().equals(third), "Incorrect head");
        require(timed("history", () -> reader.history(OBJECT)).equals(List.of(third, second, first)), "Incorrect history");
        var diff = timed("diff", () -> reader.diff(OBJECT, second.id(), third.id()));
        require(diff.count(Kind.REUSED) == 20 && diff.count(Kind.CHANGED) == 5, "Unexpected version diff");
        System.out.printf("diff_reused=%d diff_changed=%d%n", diff.count(Kind.REUSED), diff.count(Kind.CHANGED));

        for (int i = 0; i < versions.size(); i++) {
            restoreAndVerify(reader, versions.get(i), sources.get(i), run, "checkout-" + (i + 1));
        }

        var rollback = timed("rollback", () -> reader.rollback(OBJECT, first.id(), third.id(), Optional.of("baseline")));
        require(rollback.manifestId().equals(first.manifestId()), "Rollback did not reuse the manifest");
        require(reader.history(OBJECT).equals(List.of(rollback, third, second, first)), "Rollback rewrote history");
        restoreAndVerify(reader, rollback, sources.getFirst(), run, "checkout-rollback");
        long afterRollback = uniqueBytes(store);
        require(afterRollback == unique, "Rollback created chunk payload");
        printStorage("with-rollback", logical + Files.size(sources.getFirst()), afterRollback);
    }

    private static void restoreAndVerify(LocalVersionEngine engine, VersionRecord version, Path source,
                                         Path run, String label) throws IOException {
        Path output = run.resolve(label + ".bin");
        var manifest = timed(label, () -> engine.checkout(OBJECT, version.id(), output));
        String expected = hash(source);
        require(expected.equals(hash(output)) && expected.equals(manifest.fileHash()), "SHA-256 mismatch: " + label);
        System.out.printf("%s sha256=%s%n", label, expected);
    }

    private static LocalVersionEngine engine(Path root) {
        var manifests = new LocalManifestStore(root);
        var objects = new LocalObjectEngine(new LocalChunkStore(root), manifests, new FixedSizeChunker(CHUNK));
        return new LocalVersionEngine(objects, manifests, new LocalVersionStore(root));
    }

    private static void generate(Path path, int round) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        try (var output = new BufferedOutputStream(Files.newOutputStream(path))) {
            for (int position = 0; position < CHUNKS_PER_FILE; position++) {
                int revision = round >= 1 && position < 5 ? 1 : 0;
                if (round >= 2 && position >= 5 && position < 10) {
                    revision = 2;
                }
                var random = new Random(0x4E455855534442L + position + 10_000L * revision);
                for (int written = 0; written < CHUNK; written += buffer.length) {
                    random.nextBytes(buffer);
                    output.write(buffer);
                }
            }
        }
    }

    private static String hash(Path path) throws IOException {
        try (var input = Files.newInputStream(path)) {
            return Sha256.hash(input);
        }
    }

    private static long uniqueBytes(Path store) throws IOException {
        long bytes = 0;
        try (var files = Files.walk(store.resolve("chunks"))) {
            for (Path chunk : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator) {
                bytes += Files.size(chunk);
            }
        }
        return bytes;
    }

    private static void printStorage(String label, long logical, long unique) {
        System.out.printf(Locale.ROOT, "%s logical_bytes=%d unique_chunk_bytes=%d saved_bytes=%d saved_percent=%.2f%n",
                label, logical, unique, logical - unique, 100.0 * (logical - unique) / logical);
    }

    private static void require(boolean condition, String failure) throws IOException {
        if (!condition) {
            throw new IOException(failure);
        }
    }

    private static <T> T timed(String label, Operation<T> operation) throws IOException {
        long start = System.nanoTime();
        T result = operation.run();
        System.out.printf(Locale.ROOT, "%s ms=%.3f%n", label, (System.nanoTime() - start) / 1_000_000.0);
        return result;
    }

    @FunctionalInterface
    private interface Operation<T> {
        T run() throws IOException;
    }
}
