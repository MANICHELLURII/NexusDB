package com.nexusdb.infrastructure;

import com.nexusdb.core.chunking.FixedSizeChunker;
import com.nexusdb.core.hashing.Sha256;
import com.nexusdb.core.manifest.ChunkRef;
import com.nexusdb.core.manifest.FileManifest;
import com.nexusdb.core.manifest.ManifestStore;
import com.nexusdb.exception.IntegrityException;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.UTFDataFormatException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.UUID;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

public final class LocalManifestStore implements ManifestStore {
    private static final int MAGIC = 0x4E584D31; // ASCII NXM1
    private static final int HASH_LENGTH = 64;
    private static final int REFERENCE_BYTES = Short.BYTES + HASH_LENGTH + Integer.BYTES;
    private static final int FIXED_HEADER_TAIL = 2 * Long.BYTES + 2 * Integer.BYTES + Short.BYTES + HASH_LENGTH;
    private final Path manifests;

    public LocalManifestStore(Path root) {
        manifests = root.toAbsolutePath().resolve("manifests");
    }

    @Override
    public void save(FileManifest manifest) throws IOException {
        StoreAuthority.local(manifests.getParent());
        Files.createDirectories(manifests);
        AtomicFiles.publishNew(path(manifest.id()), temporary -> {
            try (var output = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(temporary)))) {
                output.writeInt(MAGIC);
                output.writeLong(manifest.id().getMostSignificantBits());
                output.writeLong(manifest.id().getLeastSignificantBits());
                output.writeUTF(manifest.filename());
                output.writeLong(manifest.size());
                output.writeLong(manifest.createdAt().getEpochSecond());
                output.writeInt(manifest.createdAt().getNano());
                output.writeUTF(manifest.fileHash());
                output.writeInt(manifest.chunks().size());
                for (ChunkRef chunk : manifest.chunks()) {
                    output.writeUTF(chunk.hash());
                    output.writeInt(chunk.size());
                }
            }
        });
    }

    @Override
    public FileManifest load(UUID id) throws IOException {
        StoreAuthority.local(manifests.getParent());
        try (var channel = FileChannel.open(path(id), NOFOLLOW_LINKS);
             var input = new DataInputStream(Channels.newInputStream(channel))) {
            if (input.readInt() != MAGIC || !id.equals(new UUID(input.readLong(), input.readLong()))) {
                throw new IntegrityException("Invalid manifest header: " + id);
            }
            long filenamePosition = channel.position();
            int filenameLength = input.readUnsignedShort();
            if (channel.size() - channel.position() < filenameLength + FIXED_HEADER_TAIL) {
                throw new IntegrityException("Manifest filename exceeds available header bytes: " + id);
            }
            channel.position(filenamePosition);
            String filename = input.readUTF();
            long size = input.readLong();
            long epochSecond = input.readLong();
            int nano = input.readInt();
            String fileHash = readHash(input);
            int count = input.readInt();
            if (count < 0 || count > FileManifest.MAX_CHUNK_REFERENCES
                    || size < count || size > (long) count * FixedSizeChunker.MAX_CHUNK_SIZE
                    || nano < 0 || nano >= 1_000_000_000) {
                throw new IntegrityException("Invalid manifest fields: " + id);
            }
            if (channel.size() - channel.position() != (long) count * REFERENCE_BYTES) {
                throw new IntegrityException("Manifest reference length does not match file length: " + id);
            }
            var createdAt = Instant.ofEpochSecond(epochSecond, nano);
            var chunks = new ArrayList<ChunkRef>(count);
            long remaining = size;
            try (var references = new DataInputStream(new BufferedInputStream(input))) {
                for (int i = 0; i < count; i++) {
                    var chunk = new ChunkRef(readHash(references), references.readInt());
                    remaining -= chunk.size();
                    if (remaining < 0) {
                        throw new IntegrityException("Chunk sizes exceed manifest file size: " + id);
                    }
                    chunks.add(chunk);
                }
                if (remaining != 0 || references.read() != -1) {
                    throw new IntegrityException("Invalid manifest size or trailing bytes: " + id);
                }
            }
            return new FileManifest(id, filename, size, createdAt, chunks, fileHash);
        } catch (EOFException | UTFDataFormatException | IllegalArgumentException | DateTimeException e) {
            throw new IntegrityException("Malformed manifest: " + id, e);
        }
    }

    private static String readHash(DataInputStream input) throws IOException {
        if (input.readUnsignedShort() != HASH_LENGTH) {
            throw new IllegalArgumentException("Invalid manifest hash length");
        }
        byte[] bytes = new byte[HASH_LENGTH];
        input.readFully(bytes);
        return Sha256.requireId(new String(bytes, US_ASCII));
    }

    private Path path(UUID id) {
        return manifests.resolve(id.toString() + ".nxm");
    }
}
