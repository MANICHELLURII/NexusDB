package com.nexusdb.application;

import com.nexusdb.core.chunking.FixedSizeChunker;
import com.nexusdb.core.hashing.Sha256;
import com.nexusdb.infrastructure.LocalChunkStore;
import com.nexusdb.infrastructure.LocalManifestStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

public final class LocalDemo {
    private LocalDemo() {}

    public static void run(Path parent) throws IOException {
        Path demo = Files.createTempDirectory(parent.toAbsolutePath(), "nexusdb-demo-");
        Path root = demo.resolve("storage");
        Path first = Files.writeString(demo.resolve("first.bin"), "ABCD1234", StandardCharsets.US_ASCII);
        Path second = Files.writeString(demo.resolve("second.bin"), "ABCD5678", StandardCharsets.US_ASCII);

        var writer = engine(root);
        var firstManifest = writer.ingest(first);
        var secondManifest = writer.ingest(second);
        long logical = Math.addExact(Files.size(first), Files.size(second));
        long physical = 0;
        try (var paths = Files.walk(root.resolve("chunks"))) {
            for (Path chunk : (Iterable<Path>) paths.filter(Files::isRegularFile)::iterator) {
                physical += Files.size(chunk);
            }
        }

        var reader = engine(root);
        Path restoredFirst = demo.resolve("restored-first.bin");
        Path restoredSecond = demo.resolve("restored-second.bin");
        reader.reconstruct(firstManifest.id(), restoredFirst);
        reader.reconstruct(secondManifest.id(), restoredSecond);

        System.out.println("Demo directory: " + demo.normalize());
        System.out.println("Logical bytes: " + logical);
        System.out.println("Unique physical chunk bytes (file lengths): " + physical);
        System.out.printf(Locale.ROOT, "Deduplication savings: %d bytes (%.2f%%)%n",
                logical - physical, 100.0 * (logical - physical) / logical);
        verify(first, restoredFirst);
        verify(second, restoredSecond);
    }

    private static LocalObjectEngine engine(Path root) {
        return new LocalObjectEngine(new LocalChunkStore(root), new LocalManifestStore(root), new FixedSizeChunker(4));
    }

    private static void verify(Path source, Path restored) throws IOException {
        try (var original = Files.newInputStream(source); var reconstructed = Files.newInputStream(restored)) {
            String expected = Sha256.hash(original);
            if (!expected.equals(Sha256.hash(reconstructed)) || Files.mismatch(source, restored) != -1) {
                throw new IOException("Demo verification failed for " + source.getFileName());
            }
            System.out.println(source.getFileName() + " verified SHA-256 " + expected);
        }
    }
}
