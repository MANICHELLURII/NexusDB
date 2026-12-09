package com.nexusdb.infrastructure;

import com.nexusdb.core.version.VersionRecord;
import com.nexusdb.core.version.VersionStore;
import com.nexusdb.exception.IntegrityException;
import com.nexusdb.exception.VersionConflictException;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UTFDataFormatException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.IntStream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;

public final class LocalVersionStore implements VersionStore {
    private static final int VERSION_MAGIC = 0x4E585631; // NXV1
    private static final int REFERENCE_MAGIC = 0x4E585231; // NXR1
    private static final int MAX_VERSION_BYTES = 16 * 1024;
    // File locks are JVM-wide. A stripe keyed by name also covers aliases of the same store.
    private static final ReentrantLock[] JVM_LOCKS = IntStream.range(0, 64)
            .mapToObj(index -> new ReentrantLock()).toArray(ReentrantLock[]::new);

    private final Path versions;
    private final Path references;
    private final Path locks;
    private final ReferencePublisher publisher;

    public LocalVersionStore(Path root) {
        this(root, LocalVersionStore::publishReference);
    }

    LocalVersionStore(Path root, ReferencePublisher publisher) {
        Path base = root.toAbsolutePath();
        versions = base.resolve("versions");
        references = base.resolve("refs");
        locks = base.resolve("ref-locks");
        this.publisher = publisher;
    }

    @Override
    public Optional<VersionRecord> head(String objectName) throws IOException {
        Path path = referencePath(objectName);
        StoreAuthority.local(references.getParent());
        UUID id;
        try (var input = new DataInputStream(Files.newInputStream(path, NOFOLLOW_LINKS))) {
            if (input.readInt() != REFERENCE_MAGIC) {
                throw new IntegrityException("Invalid reference header for " + objectName);
            }
            id = readId(input);
            requireEnd(input, "reference " + objectName);
        } catch (NoSuchFileException e) {
            return Optional.empty();
        } catch (EOFException e) {
            throw new IntegrityException("Truncated reference for " + objectName, e);
        }

        try {
            VersionRecord version = load(id);
            if (!version.objectName().equals(objectName)) {
                throw new IntegrityException("Reference points to a different object: " + objectName);
            }
            return Optional.of(version);
        } catch (NoSuchFileException e) {
            throw new IntegrityException("Reference points to missing version " + id, e);
        }
    }

    @Override
    public VersionRecord load(UUID id) throws IOException {
        StoreAuthority.local(versions.getParent());
        try (var channel = FileChannel.open(versionPath(id), NOFOLLOW_LINKS);
             var input = new DataInputStream(new BufferedInputStream(Channels.newInputStream(channel)))) {
            if (channel.size() > MAX_VERSION_BYTES || input.readInt() != VERSION_MAGIC || !id.equals(readId(input))) {
                throw new IntegrityException("Invalid version header or length: " + id);
            }
            String objectName = input.readUTF();
            UUID manifest = readId(input);
            Optional<UUID> parent = readPresence(input) ? Optional.of(readId(input)) : Optional.empty();
            long epochSecond = input.readLong();
            int nano = input.readInt();
            if (nano < 0 || nano >= 1_000_000_000) {
                throw new IntegrityException("Invalid version timestamp: " + id);
            }
            Optional<String> message = readPresence(input) ? Optional.of(input.readUTF()) : Optional.empty();
            requireEnd(input, "version " + id);
            return new VersionRecord(id, objectName, manifest, parent, Instant.ofEpochSecond(epochSecond, nano), message);
        } catch (EOFException | UTFDataFormatException | IllegalArgumentException | DateTimeException e) {
            throw new IntegrityException("Malformed version record: " + id, e);
        }
    }

    @Override
    public void compareAndAppend(VersionRecord version) throws IOException {
        String name = version.objectName();
        StoreAuthority.local(versions.getParent());
        ReentrantLock local = JVM_LOCKS[Math.floorMod(name.hashCode(), JVM_LOCKS.length)];
        try {
            local.lockInterruptibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            var failure = new InterruptedIOException("Interrupted waiting for reference lock: " + name);
            failure.initCause(e);
            throw failure;
        }
        try {
            Files.createDirectories(locks);
            Path lockPath = locks.resolve("lock-" + name);
            try (var channel = FileChannel.open(lockPath, CREATE, WRITE, NOFOLLOW_LINKS);
                 var lock = channel.lock()) {
                Optional<UUID> current = head(name).map(VersionRecord::id);
                if (!current.equals(version.parentId())) {
                    throw new VersionConflictException(name, version.parentId(), current);
                }
                Files.createDirectories(versions);
                Files.createDirectories(references);
                AtomicFiles.publishNew(versionPath(version.id()), stage -> writeVersion(stage, version));
                publisher.publish(referencePath(name), version.id());
            }
        } finally {
            local.unlock();
        }
    }

    private static void writeVersion(Path path, VersionRecord version) throws IOException {
        try (var output = new DataOutputStream(Files.newOutputStream(path))) {
            output.writeInt(VERSION_MAGIC);
            writeId(output, version.id());
            output.writeUTF(version.objectName());
            writeId(output, version.manifestId());
            output.writeBoolean(version.parentId().isPresent());
            if (version.parentId().isPresent()) {
                writeId(output, version.parentId().orElseThrow());
            }
            output.writeLong(version.createdAt().getEpochSecond());
            output.writeInt(version.createdAt().getNano());
            output.writeBoolean(version.message().isPresent());
            if (version.message().isPresent()) {
                output.writeUTF(version.message().orElseThrow());
            }
        }
    }

    private static void publishReference(Path path, UUID id) throws IOException {
        AtomicFiles.replaceAtomically(path, stage -> {
            try (var output = new DataOutputStream(Files.newOutputStream(stage))) {
                output.writeInt(REFERENCE_MAGIC);
                writeId(output, id);
            }
        });
    }

    private static boolean readPresence(DataInputStream input) throws IOException {
        int flag = input.readUnsignedByte();
        if (flag > 1) {
            throw new IntegrityException("Invalid optional field marker in version record");
        }
        return flag == 1;
    }

    private static void requireEnd(DataInputStream input, String description) throws IOException {
        if (input.read() != -1) {
            throw new IntegrityException("Unexpected trailing bytes in " + description);
        }
    }

    private static UUID readId(DataInputStream input) throws IOException {
        return new UUID(input.readLong(), input.readLong());
    }

    private static void writeId(DataOutputStream output, UUID id) throws IOException {
        output.writeLong(id.getMostSignificantBits());
        output.writeLong(id.getLeastSignificantBits());
    }

    private Path versionPath(UUID id) {
        return versions.resolve(id.toString() + ".nxv");
    }

    private Path referencePath(String name) {
        return references.resolve("ref-" + VersionRecord.requireName(name));
    }

    @FunctionalInterface
    interface ReferencePublisher {
        void publish(Path reference, UUID id) throws IOException;
    }
}
