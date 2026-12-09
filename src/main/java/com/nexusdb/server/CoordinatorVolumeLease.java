package com.nexusdb.server;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Path;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;

final class CoordinatorVolumeLease implements AutoCloseable {
    private final FileChannel channel;
    private final FileLock lock;

    CoordinatorVolumeLease(Path root) throws IOException {
        channel = FileChannel.open(root.resolve(".coordinator-lock"), CREATE, WRITE, NOFOLLOW_LINKS);
        try {
            lock = channel.tryLock();
            if (lock == null) {
                throw new IOException("Coordinator volume is already active");
            }
        } catch (IOException | RuntimeException failure) {
            channel.close();
            if (failure instanceof OverlappingFileLockException) {
                throw new IOException("Coordinator volume is already active", failure);
            }
            throw failure;
        }
    }

    @Override
    public void close() throws IOException {
        try (channel; lock) {
            // Release the lock before closing the channel and keep its pathname stable.
        }
    }
}
