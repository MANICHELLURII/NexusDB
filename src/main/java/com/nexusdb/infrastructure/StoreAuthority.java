package com.nexusdb.infrastructure;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.UUID;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

public final class StoreAuthority {
    private StoreAuthority() {}

    public static void local(Path root) throws IOException {
        bind(root, "local", false);
    }

    public static void server(Path root, UUID databaseId) throws IOException {
        bind(root, "postgres:" + databaseId, true);
    }

    public static void node(Path root, String id) throws IOException {
        bind(root, "node:" + id, true);
    }

    private static void bind(Path root, String expected, boolean server) throws IOException {
        Path marker = root.resolve(".nexus-authority");
        try {
            verify(marker, expected);
            return;
        } catch (NoSuchFileException ignored) {
            // The initial binding is resolved by atomic no-clobber publication.
        }
        if (server && (Files.exists(root.resolve("manifests"), NOFOLLOW_LINKS)
                || Files.exists(root.resolve("versions"), NOFOLLOW_LINKS)
                || Files.exists(root.resolve("refs"), NOFOLLOW_LINKS))) {
            throw new IOException("Server mode requires a separate storage root from local metadata");
        }
        Files.createDirectories(root);
        try {
            AtomicFiles.publishNew(marker, stage -> Files.writeString(stage, expected, US_ASCII));
        } catch (FileAlreadyExistsException ignored) {
            verify(marker, expected);
        }
    }

    private static void verify(Path marker, String expected) throws IOException {
        try (var input = Files.newInputStream(marker, NOFOLLOW_LINKS)) {
            if (!expected.equals(new String(input.readNBytes(128), US_ASCII))) {
                throw new IOException("Storage root belongs to another metadata authority: " + marker.getParent());
            }
        }
    }
}
