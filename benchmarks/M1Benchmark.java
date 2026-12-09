import com.nexusdb.application.LocalObjectEngine;
import com.nexusdb.core.chunking.FixedSizeChunker;
import com.nexusdb.core.hashing.Sha256;
import com.nexusdb.core.manifest.FileManifest;
import com.nexusdb.infrastructure.LocalChunkStore;
import com.nexusdb.infrastructure.LocalManifestStore;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public final class M1Benchmark {
    private static final int MIB = 1024 * 1024;
    private static final int CHUNK = FixedSizeChunker.DEFAULT_CHUNK_SIZE;

    private enum Scenario {
        A(25, new int[] {0, 0}, 1, 25),
        B(25, new int[] {0, 1}, 1, 30),
        C(25, new int[] {0, 2}, 1, 50),
        D(25, new int[] {0, 0, 0, 0}, 4, 25),
        E(128, new int[] {0}, 1, 128),
        WARMUP(4, new int[] {0, 0}, 2, 4);

        final int chunksPerFile;
        final int[] variants;
        final int writers;
        final int uniqueChunks;

        Scenario(int chunksPerFile, int[] variants, int writers, int uniqueChunks) {
            this.chunksPerFile = chunksPerFile;
            this.variants = variants;
            this.writers = writers;
            this.uniqueChunks = uniqueChunks;
        }
    }

    public static void main(String[] args) throws Exception {
        Scenario scenario = Scenario.valueOf(args[0]);
        Path directory = Files.createDirectories(Path.of(args[1])).toRealPath();
        run(Scenario.WARMUP, directory);
        Result result = run(scenario, directory);
        System.out.printf(Locale.ROOT, "case=%s output=%s heap_max_bytes=%d jvm_args=%s java=%s os=%s %s %s cpus=%d%n",
                scenario, Files.getFileStore(directory), Runtime.getRuntime().maxMemory(),
                ManagementFactory.getRuntimeMXBean().getInputArguments(), Runtime.version(),
                System.getProperty("os.name"), System.getProperty("os.version"), System.getProperty("os.arch"),
                Runtime.getRuntime().availableProcessors());
        System.out.println("case,logical_bytes,unique_chunk_bytes,logical_per_unique,ingest_seconds,ingest_MiB_per_second,"
                + "restore_seconds,restore_MiB_per_second,chunk_bytes,ingest_writers,restore_workers,verified_files");
        System.out.printf(Locale.ROOT, "%s,%d,%d,%.4f,%.6f,%.2f,%.6f,%.2f,%d,%d,1,%d%n",
                scenario, result.logical(), result.unique(), (double) result.logical() / result.unique(),
                result.ingestSeconds(), result.logical() / (MIB * result.ingestSeconds()),
                result.restoreSeconds(), result.logical() / (MIB * result.restoreSeconds()), CHUNK,
                scenario.writers, result.hashes().size());
        for (int i = 0; i < result.hashes().size(); i++) {
            System.out.printf("verified_sha256[%d]=%s%n", i, result.hashes().get(i));
        }
    }

    private static Result run(Scenario scenario, Path directory) throws Exception {
        Path run = Files.createTempDirectory(directory, "m1-benchmark-");
        try {
            var sources = new ArrayList<Path>();
            for (int variant : scenario.variants) {
                Path source = run.resolve("source-" + sources.size());
                generate(source, scenario.chunksPerFile, variant);
                sources.add(source);
            }
            Path store = run.resolve("storage");
            var writer = engine(store);
            var ingestion = ingest(writer, sources, scenario.writers);

            var reader = engine(store);
            var restored = new ArrayList<Path>();
            for (int i = 0; i < sources.size(); i++) {
                restored.add(run.resolve("restored-" + i));
            }
            long start = System.nanoTime();
            for (int i = 0; i < sources.size(); i++) {
                reader.reconstruct(ingestion.manifests().get(i).id(), restored.get(i));
            }
            double restoreSeconds = secondsSince(start);

            long unique = 0;
            try (var paths = Files.walk(store.resolve("chunks"))) {
                for (Path chunk : (Iterable<Path>) paths.filter(Files::isRegularFile)::iterator) {
                    unique = Math.addExact(unique, Files.size(chunk));
                }
            }
            if (unique != (long) scenario.uniqueChunks * CHUNK) {
                throw new IOException("Unexpected unique payload size for " + scenario + ": " + unique);
            }

            var hashes = new ArrayList<String>();
            long logical = 0;
            for (int i = 0; i < sources.size(); i++) {
                logical = Math.addExact(logical, Files.size(sources.get(i)));
                String expected = hash(sources.get(i));
                if (!expected.equals(hash(restored.get(i)))
                        || !expected.equals(ingestion.manifests().get(i).fileHash())) {
                    throw new IOException("SHA-256 mismatch for " + sources.get(i));
                }
                hashes.add(expected);
            }
            return new Result(logical, unique, ingestion.seconds(), restoreSeconds, List.copyOf(hashes));
        } finally {
            // Only the fresh run directory owned by this invocation is removed.
            Files.walkFileTree(run, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path path, IOException failure) throws IOException {
                    if (failure != null) {
                        throw failure;
                    }
                    Files.delete(path);
                    return FileVisitResult.CONTINUE;
                }
            });
        }
    }

    private static Ingestion ingest(LocalObjectEngine writer, List<Path> sources, int writers) throws Exception {
        var manifests = new ArrayList<FileManifest>();
        if (writers == 1) {
            long start = System.nanoTime();
            for (Path source : sources) {
                manifests.add(writer.ingest(source));
            }
            return new Ingestion(manifests, secondsSince(start));
        }
        try (var executor = Executors.newFixedThreadPool(writers)) {
            var ready = new CountDownLatch(writers);
            var startGate = new CountDownLatch(1);
            var results = new ArrayList<Future<FileManifest>>();
            for (Path source : sources) {
                results.add(executor.submit(() -> {
                    ready.countDown();
                    startGate.await();
                    return writer.ingest(source);
                }));
            }
            ready.await();
            long start = System.nanoTime();
            startGate.countDown();
            for (var result : results) {
                manifests.add(result.get());
            }
            return new Ingestion(manifests, secondsSince(start));
        }
    }

    private static void generate(Path source, int chunks, int variant) throws IOException {
        byte[] block = new byte[64 * 1024];
        try (var output = new BufferedOutputStream(Files.newOutputStream(source))) {
            for (int index = 0; index < chunks; index++) {
                // Variant 1 substitutes aligned indices 0, 5, 10, 15 and 20.
                boolean changed = variant == 2 || (variant == 1 && index % 5 == 0);
                var random = new Random(0x4E455855534442L + index + (changed ? 10_000 : 0));
                for (int written = 0; written < CHUNK; written += block.length) {
                    random.nextBytes(block);
                    output.write(block);
                }
            }
        }
    }

    private static String hash(Path path) throws IOException {
        try (var input = Files.newInputStream(path)) {
            return Sha256.hash(input);
        }
    }

    private static LocalObjectEngine engine(Path root) {
        return new LocalObjectEngine(new LocalChunkStore(root), new LocalManifestStore(root), new FixedSizeChunker(CHUNK));
    }

    private static double secondsSince(long start) {
        return (System.nanoTime() - start) / 1_000_000_000.0;
    }

    private record Ingestion(List<FileManifest> manifests, double seconds) {}

    private record Result(long logical, long unique, double ingestSeconds, double restoreSeconds, List<String> hashes) {}
}
