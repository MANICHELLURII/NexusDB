package com.nexusdb;

import com.nexusdb.core.chunking.FixedSizeChunker;
import com.nexusdb.core.hashing.Sha256;
import com.nexusdb.core.manifest.ChunkRef;
import com.nexusdb.core.manifest.FileManifest;
import com.nexusdb.exception.IntegrityException;
import com.nexusdb.infrastructure.LocalManifestStore;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class LocalManifestAuditTest {
    private static final String HASH = Sha256.hash(new byte[] {1});
    @TempDir Path directory;

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidFields")
    void rejectsMalformedFields(String field, int offset, byte[] replacement) throws Exception {
        var store = new LocalManifestStore(directory);
        UUID id = saveFixture(store);
        Path path = directory.resolve("manifests").resolve(id + ".nxm");
        byte[] bytes = Files.readAllBytes(path);
        System.arraycopy(replacement, 0, bytes, offset, replacement.length);
        Files.write(path, bytes);
        assertThrows(IntegrityException.class, () -> store.load(id), field);
    }

    // The fixture filename is one ASCII byte and both hashes have 64 ASCII bytes.
    static Stream<Arguments> invalidFields() {
        return Stream.of(
                Arguments.of("magic", 0, new byte[] {0}),
                Arguments.of("embedded ID", 4, new byte[] {0, 0, 0, 0}),
                Arguments.of("malformed filename encoding", 22, new byte[] {(byte) 0xFF}),
                Arguments.of("negative file size", 23, ByteBuffer.allocate(8).putLong(-1).array()),
                Arguments.of("reference size sum", 23, ByteBuffer.allocate(8).putLong(2).array()),
                Arguments.of("invalid timestamp", 39, integer(1_000_000_000)),
                Arguments.of("oversized hash field", 43, new byte[] {(byte) 0xFF, (byte) 0xFF}),
                Arguments.of("invalid whole-file hash", 45, new byte[] {'G'}),
                Arguments.of("negative reference count", 109, integer(-1)),
                Arguments.of("excessive reference count", 109, integer(Integer.MAX_VALUE)),
                Arguments.of("reference hash field length", 113, new byte[] {0, 63}),
                Arguments.of("zero chunk size", 179, integer(0)),
                Arguments.of("oversized chunk size", 179, integer(FixedSizeChunker.MAX_CHUNK_SIZE + 1)));
    }

    @ParameterizedTest
    @ValueSource(ints = {22, 96, 112, 182, 184})
    void rejectsTruncationAndTrailingBytes(int length) throws Exception {
        var store = new LocalManifestStore(directory);
        UUID id = saveFixture(store);
        Path path = directory.resolve("manifests").resolve(id + ".nxm");
        Files.write(path, Arrays.copyOf(Files.readAllBytes(path), length));
        assertThrows(IntegrityException.class, () -> store.load(id));
    }

    @Test
    void rejectsInvalidSizesAtConstruction() {
        assertThrows(IllegalArgumentException.class, () -> new FixedSizeChunker(0));
        assertThrows(IllegalArgumentException.class, () -> new FixedSizeChunker(Integer.MAX_VALUE));
        assertThrows(IllegalArgumentException.class, () -> new ChunkRef(HASH, -1));
        assertThrows(IllegalArgumentException.class,
                () -> new FileManifest(UUID.randomUUID(), "x", -1, Instant.EPOCH, List.of(), HASH));
    }

    private static UUID saveFixture(LocalManifestStore store) throws Exception {
        UUID id = UUID.fromString("61d38d09-b2f4-4df9-9c1b-ddd4777a1da3");
        store.save(new FileManifest(id, "x", 1, Instant.EPOCH, List.of(new ChunkRef(HASH, 1)), HASH));
        return id;
    }

    private static byte[] integer(int value) {
        return ByteBuffer.allocate(4).putInt(value).array();
    }
}
