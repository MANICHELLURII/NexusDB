package com.nexusdb;

import com.nexusdb.application.LocalDemo;
import com.nexusdb.application.LocalObjectEngine;
import com.nexusdb.core.chunking.FixedSizeChunker;
import com.nexusdb.infrastructure.LocalChunkStore;
import com.nexusdb.infrastructure.LocalManifestStore;
import java.nio.file.Path;
import java.util.UUID;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;

@SpringBootApplication
public class NexusDbApplication implements CommandLineRunner {
    public static void main(String[] args) {
        try (var context = new SpringApplicationBuilder(NexusDbApplication.class).run(args)) {
            // The CLI exits after the selected operation.
        }
    }

    @Override
    public void run(String... args) throws Exception {
        if (args.length == 0) {
            System.out.println("Usage: demo [parent-directory] | put <store> <source> [chunk-size] | get <store> <id> <destination>");
            return;
        }
        switch (args[0]) {
            case "demo" -> {
                requireArity(args, 1, 2);
                LocalDemo.run(Path.of(args.length == 2 ? args[1] : "."));
            }
            case "put" -> {
                requireArity(args, 3, 4);
                int chunkSize = args.length == 4 ? Integer.parseInt(args[3]) : FixedSizeChunker.DEFAULT_CHUNK_SIZE;
                var manifest = engine(Path.of(args[1]), chunkSize).ingest(Path.of(args[2]));
                System.out.println("Manifest " + manifest.id() + " SHA-256 " + manifest.fileHash());
            }
            case "get" -> {
                requireArity(args, 4, 4);
                var manifest = engine(Path.of(args[1]), FixedSizeChunker.DEFAULT_CHUNK_SIZE)
                        .reconstruct(UUID.fromString(args[2]), Path.of(args[3]));
                System.out.println("Verified SHA-256 " + manifest.fileHash());
            }
            default -> throw new IllegalArgumentException("Unknown command: " + args[0]);
        }
    }

    private static void requireArity(String[] args, int min, int max) {
        if (args.length < min || args.length > max) {
            throw new IllegalArgumentException("Invalid argument count for " + args[0]);
        }
    }

    private static LocalObjectEngine engine(Path root, int chunkSize) {
        return new LocalObjectEngine(new LocalChunkStore(root), new LocalManifestStore(root),
                new FixedSizeChunker(chunkSize));
    }
}
