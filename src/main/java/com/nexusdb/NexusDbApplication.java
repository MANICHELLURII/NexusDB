package com.nexusdb;

import com.nexusdb.application.LocalDemo;
import com.nexusdb.application.LocalObjectEngine;
import com.nexusdb.application.LocalVersionEngine;
import com.nexusdb.core.chunking.FixedSizeChunker;
import com.nexusdb.core.version.VersionDiff;
import com.nexusdb.core.version.VersionRecord;
import com.nexusdb.infrastructure.LocalChunkStore;
import com.nexusdb.infrastructure.LocalManifestStore;
import com.nexusdb.infrastructure.LocalVersionStore;
import com.nexusdb.infrastructure.StoreAuthority;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Optional;
import com.nexusdb.server.NexusServer;
import java.util.UUID;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.data.redis.autoconfigure.DataRedisRepositoriesAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.logging.LoggingInitializationContext;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.core.env.StandardEnvironment;

@SpringBootConfiguration
@EnableAutoConfiguration(exclude = {DataSourceAutoConfiguration.class, DataRedisAutoConfiguration.class,
        DataRedisRepositoriesAutoConfiguration.class})
public class NexusDbApplication implements CommandLineRunner {
    public static void main(String[] args) throws IOException {
        if (args.length > 0 && args[0].equals("storage-node")) {
            var logging = LoggingSystem.get(NexusDbApplication.class.getClassLoader());
            logging.beforeInitialize();
            logging.initialize(new LoggingInitializationContext(new StandardEnvironment()), "classpath:node-logback.xml", null);
            com.nexusdb.distributed.StorageNodeServer.run();
            return;
        }
        if (args.length > 0 && args[0].equals("server")) {
            new SpringApplicationBuilder(NexusServer.class).profiles("server").run(Arrays.copyOfRange(args, 1, args.length));
            return;
        }
        String[] localArgs = args.length > 0 && args[0].equals("local")
                ? Arrays.copyOfRange(args, 1, args.length) : args;
        try (var context = new SpringApplicationBuilder(NexusDbApplication.class)
                .web(WebApplicationType.NONE).run(localArgs)) {
            // The CLI exits after the selected operation.
        }
    }

    @Override
    public void run(String... args) throws Exception {
        if (args.length == 0) {
            System.out.println("Usage: demo [parent-directory] | put <store> <source> [chunk-size] | get <store> <id> <destination>");
            System.out.println("""
                    Version commands:
                      commit <store> <object> <source> <expected-head|none> [message]
                      head <store> <object>
                      history <store> <object>
                      checkout <store> <object> <version> <destination>
                      rollback <store> <object> <version> <expected-head> [message]
                      diff <store> <object> <before> <after>""");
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
            case "commit" -> {
                requireArity(args, 5, 6);
                var expected = args[4].equals("none") ? Optional.<UUID>empty() : Optional.of(VersionRecord.parseId(args[4]));
                printVersion(versionEngine(Path.of(args[1])).commit(args[2], Path.of(args[3]), expected, message(args)));
            }
            case "head" -> {
                requireArity(args, 3, 3);
                var head = versionEngine(Path.of(args[1])).head(args[2]);
                System.out.println(head.map(version -> version.id().toString()).orElse("none"));
            }
            case "history" -> {
                requireArity(args, 3, 3);
                for (VersionRecord version : versionEngine(Path.of(args[1])).history(args[2])) {
                    printVersion(version);
                }
            }
            case "checkout" -> {
                requireArity(args, 5, 5);
                var manifest = versionEngine(Path.of(args[1]))
                        .checkout(args[2], VersionRecord.parseId(args[3]), Path.of(args[4]));
                System.out.println("Verified SHA-256 " + manifest.fileHash());
            }
            case "rollback" -> {
                requireArity(args, 5, 6);
                printVersion(versionEngine(Path.of(args[1])).rollback(args[2], VersionRecord.parseId(args[3]),
                        VersionRecord.parseId(args[4]), message(args)));
            }
            case "diff" -> {
                requireArity(args, 5, 5);
                var diff = versionEngine(Path.of(args[1]))
                        .diff(args[2], VersionRecord.parseId(args[3]), VersionRecord.parseId(args[4]));
                System.out.printf("added=%d removed=%d reused=%d changed=%d content-reused=%d%n",
                        diff.count(VersionDiff.Kind.ADDED), diff.count(VersionDiff.Kind.REMOVED),
                        diff.count(VersionDiff.Kind.REUSED), diff.count(VersionDiff.Kind.CHANGED), diff.contentReused());
                for (var entry : diff.entries()) {
                    System.out.printf("%d %s %s -> %s%n", entry.index(), entry.kind(), entry.before(), entry.after());
                }
            }
            default -> throw new IllegalArgumentException("Unknown command: " + args[0]);
        }
    }

    private static void requireArity(String[] args, int min, int max) {
        if (args.length < min || args.length > max) {
            throw new IllegalArgumentException("Invalid argument count for " + args[0]);
        }
    }

    private static Optional<String> message(String[] args) {
        return args.length == 6 ? Optional.of(args[5]) : Optional.empty();
    }

    private static void printVersion(VersionRecord version) {
        System.out.printf("%s parent=%s manifest=%s created=%s%s%n", version.id(),
                version.parentId().map(UUID::toString).orElse("none"), version.manifestId(), version.createdAt(),
                version.message().map(message -> " message=" + message).orElse(""));
    }

    private static LocalVersionEngine versionEngine(Path root) {
        var manifests = new LocalManifestStore(root);
        var objects = new LocalObjectEngine(new LocalChunkStore(root), manifests,
                new FixedSizeChunker(FixedSizeChunker.DEFAULT_CHUNK_SIZE));
        return new LocalVersionEngine(objects, manifests, new LocalVersionStore(root));
    }

    private static LocalObjectEngine engine(Path root, int chunkSize) throws IOException {
        StoreAuthority.local(root.toAbsolutePath());
        return new LocalObjectEngine(new LocalChunkStore(root), new LocalManifestStore(root),
                new FixedSizeChunker(chunkSize));
    }
}
