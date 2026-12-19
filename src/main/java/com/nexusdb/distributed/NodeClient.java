package com.nexusdb.distributed;

import com.nexusdb.core.hashing.Sha256;
import com.nexusdb.core.manifest.ChunkRef;
import com.nexusdb.exception.IntegrityException;
import com.nexusdb.exception.StorageBusyException;
import com.nexusdb.exception.StorageUnavailableException;
import java.io.BufferedReader;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import static java.net.http.HttpRequest.BodyPublishers;
import static java.nio.charset.StandardCharsets.US_ASCII;

public final class NodeClient implements AutoCloseable {
    private final HttpClient http;
    private final ScheduledThreadPoolExecutor deadlines;
    private final Semaphore permits;
    private final Duration timeout;
    private final int attempts;
    private final String authorization;

    public NodeClient(String secret, Duration connectTimeout, Duration timeout, int attempts, int concurrency) {
        if (attempts < 1 || attempts > 5 || concurrency < 2 || timeout.toMillis() < 1) {
            throw new IllegalArgumentException("Invalid internal transport limits");
        }
        authorization = new String(StorageNodeServer.serviceAuthorization(secret), US_ASCII);
        this.attempts = attempts;
        this.timeout = timeout;
        permits = new Semaphore(concurrency, true);
        deadlines = new ScheduledThreadPoolExecutor(1, task -> Thread.ofPlatform().daemon().name("node-deadline").unstarted(task));
        deadlines.setRemoveOnCancelPolicy(true);
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    public void put(StorageNode node, ChunkRef ref, byte[] bytes) throws IOException {
        publish(node, ref, () -> BodyPublishers.ofByteArray(bytes));
    }

    public void copy(StorageNode source, StorageNode target, ChunkRef ref, Path stagingDirectory) throws IOException {
        Path staged = Files.createTempFile(Files.createDirectories(stagingDirectory), ".pending-", ".tmp");
        try {
            try (InputStream stream = open(source, ref); var output = Files.newOutputStream(staged)) {
                stream.transferTo(output);
            }
            retry(() -> {
                putOnce(target, ref, BodyPublishers.ofFile(staged));
                return null;
            });
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    private void publish(StorageNode node, ChunkRef ref, Supplier<HttpRequest.BodyPublisher> body) throws IOException {
        retry(() -> {
            putOnce(node, ref, body.get());
            return null;
        });
    }

    private void putOnce(StorageNode node, ChunkRef ref, HttpRequest.BodyPublisher body) throws IOException {
        try (var response = send(node, "PUT", chunkPath(ref), body)) {
            require(response, node, 204);
        }
    }

    public InputStream open(StorageNode node, ChunkRef ref) throws IOException {
        return retry(() -> openOnce(node, ref));
    }

    public InputStream openOnce(StorageNode node, ChunkRef ref) throws IOException {
        return openUntil(node, ref, System.nanoTime() + timeout.toNanos());
    }

    public long failoverDeadline(int replicas) {
        return System.nanoTime() + timeout.toNanos() * Math.max(2, Math.min(8, replicas));
    }

    public InputStream openUntil(StorageNode node, ChunkRef ref, long deadline) throws IOException {
        return openUntil(node, ref, deadline, false);
    }

    InputStream openUntil(StorageNode node, ChunkRef ref, long deadline, boolean probe) throws IOException {
        var response = send(node, "GET", chunkPath(ref), BodyPublishers.noBody(), false, deadline, probe);
        try {
            if (response.status() == 404) {
                throw new java.nio.file.NoSuchFileException("Replica missing");
            }
            require(response, node, 200);
            requireLength(response, ref);
            return new VerifiedResponse(response.body(), ref);
        } catch (IOException | RuntimeException e) {
            try {
                response.close();
            } catch (IOException close) {
                e.addSuppressed(close);
            }
            throw e;
        }
    }

    public void repair(StorageNode node, ChunkRef ref, byte[] bytes) throws IOException {
        retry(() -> {
            try (var response = send(node, "PUT", chunkPath(ref), BodyPublishers.ofByteArray(bytes), true)) {
                require(response, node, 204);
                return null;
            }
        });
    }

    public boolean maintenance(StorageNode node) throws IOException {
        try (var response = send(node, "GET", "/internal/health", BodyPublishers.noBody())) {
            require(response, node, 200);
            return response.maintenance();
        }
    }

    public long delete(StorageNode node, String kind, String item) throws IOException {
        String path;
        if (kind.equals("CHUNK")) {
            path = StorageNodeServer.CHUNKS + "/" + Sha256.requireId(item);
        } else {
            if (!item.matches("[.]pending-[0-9]+[.]tmp")) {
                throw new IllegalArgumentException("Invalid staging identifier");
            }
            path = "/internal/staging/" + item;
        }
        try (var response = send(node, "DELETE", path, BodyPublishers.noBody())) {
            require(response, node, 204);
            return response.deleted();
        }
    }

    public boolean presentAndVerified(StorageNode node, ChunkRef ref) throws IOException {
        return retry(() -> {
            try (var response = send(node, "HEAD", chunkPath(ref), BodyPublishers.noBody())) {
                if (response.status() == 404) {
                    return false;
                }
                require(response, node, 200);
                requireLength(response, ref);
                return true;
            }
        });
    }

    public boolean healthy(StorageNode node) {
        try (var response = send(node, "GET", "/internal/health", BodyPublishers.noBody())) {
            return response.status() == 200;
        } catch (IOException e) {
            return false;
        }
    }

    public record InventoryEntry(String name, Long stagingUpdatedMillis, long updatedMillis) {}

    public List<InventoryEntry> inventory(StorageNode node) throws IOException {
        return retry(() -> {
            try (var response = send(node, "GET", StorageNodeServer.CHUNKS, BodyPublishers.noBody());
                 var lines = new BufferedReader(new InputStreamReader(response.body(), US_ASCII))) {
                require(response, node, 200);
                var items = new ArrayList<InventoryEntry>();
                for (String line; (line = lines.readLine()) != null;) {
                    if (items.size() == 100_000) {
                        throw new IOException("Inventory exceeds the operator scan limit");
                    }
                    if (line.startsWith("stage ")) {
                        String[] fields = line.split(" ", 3);
                        if (fields.length != 3 || !fields[2].matches("[.]pending-[0-9]+[.]tmp")) {
                            throw new IntegrityException("Invalid storage staging inventory");
                        }
                        items.add(new InventoryEntry(fields[2], Long.parseLong(fields[1]), Long.parseLong(fields[1])));
                    } else {
                        String[] fields = line.split(" ", 3);
                        if (fields.length != 3 || !fields[0].equals("chunk")) {
                            throw new IntegrityException("Invalid chunk inventory");
                        }
                        items.add(new InventoryEntry(Sha256.requireId(fields[2]), null, Long.parseLong(fields[1])));
                    }
                }
                return List.copyOf(items);
            } catch (IllegalArgumentException e) {
                throw new IntegrityException("Invalid storage inventory", e);
            }
        });
    }

    private WireResponse send(StorageNode node, String method, String path, HttpRequest.BodyPublisher body)
            throws IOException {
        return send(node, method, path, body, false);
    }

    private WireResponse send(StorageNode node, String method, String path, HttpRequest.BodyPublisher body,
                              boolean repair) throws IOException {
        return send(node, method, path, body, repair, System.nanoTime() + timeout.toNanos());
    }

    private WireResponse send(StorageNode node, String method, String path, HttpRequest.BodyPublisher body,
                              boolean repair, long budget) throws IOException {
        return send(node, method, path, body, repair, budget, false);
    }

    private WireResponse send(StorageNode node, String method, String path, HttpRequest.BodyPublisher body,
                              boolean repair, long budget, boolean probe) throws IOException {
        long deadline = System.nanoTime() + Math.min(timeout.toNanos(), budget - System.nanoTime());
        long headerDeadline = probe
                ? System.nanoTime() + Math.min(remaining(deadline), TimeUnit.MILLISECONDS.toNanos(350)) : deadline;
        if (node.state() == StorageNode.State.UNAVAILABLE) {
            throw new StorageUnavailableException("Authoritative storage node is unavailable");
        }
        try {
            if (!permits.tryAcquire(remaining(headerDeadline), TimeUnit.NANOSECONDS)) {
                if (probe) {
                    throw new ReplicaProbeTimeout();
                }
                throw new StorageBusyException("Coordinator transport permits exhausted");
            }
        } catch (InterruptedException e) {
            throw interrupted(e);
        }
        boolean handedOff = false;
        try (var trace = com.nexusdb.operations.RequestTracing.client("storage." + method)) {
            long headerTime = headerDeadline - System.nanoTime();
            if (probe && headerTime <= 0) {
                throw new ReplicaProbeTimeout();
            }
            var request = HttpRequest.newBuilder(node.address().resolve(path)).timeout(Duration.ofNanos(remaining(headerDeadline)))
                    .header("Authorization", authorization).header("traceparent", trace.header()).method(method, body);
            if (repair) {
                request.header("X-Nexus-Repair", "true");
            }
            var response = http.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
            trace.status(response.statusCode());
            if (!node.id().equals(response.headers().firstValue(StorageNodeServer.ID_HEADER).orElse(""))) {
                response.body().close();
                throw new StorageUnavailableException("Storage node identity or credentials could not be verified");
            }
            if (response.statusCode() == 429) {
                response.body().close();
                throw new StorageBusyException("Storage node transfer permits exhausted");
            }
            if (deadline - System.nanoTime() <= 0) {
                response.body().close();
                throw new StorageUnavailableException("Storage request exceeded its deadline");
            }
            long bodyDeadline = probe
                    ? Math.min(deadline, headerDeadline + TimeUnit.MILLISECONDS.toNanos(400)) : deadline;
            var download = new TimedBody(response.body(), bodyDeadline, probe);
            handedOff = true;
            return new WireResponse(response.statusCode(), response.headers().firstValueAsLong("Content-Length"), download,
                    response.headers().firstValue("X-Nexus-Node-Mode").filter("maintenance"::equals).isPresent(),
                    response.headers().firstValueAsLong("X-Nexus-Deleted-Bytes").orElse(0));
        } catch (InterruptedException e) {
            throw interrupted(e);
        } catch (ReplicaProbeTimeout | StorageBusyException e) {
            throw e;
        } catch (HttpTimeoutException e) {
            if (probe) {
                throw new ReplicaProbeTimeout();
            }
            throw new StorageUnavailableException("Internal storage connection timed out", e);
        } catch (IOException e) {
            throw new StorageUnavailableException("Internal storage connection failed", e);
        } finally {
            if (!handedOff) {
                permits.release();
            }
        }
    }

    static final class ReplicaProbeTimeout extends IOException {
        private static final long serialVersionUID = 1L;
    }

    private static long remaining(long deadline) throws StorageUnavailableException {
        long nanos = deadline - System.nanoTime();
        if (nanos <= 0) {
            throw new StorageUnavailableException("Storage request exceeded its deadline");
        }
        return nanos;
    }

    private static void require(WireResponse response, StorageNode node, int expected) throws IOException {
        if (response.status() == expected) {
            return;
        }
        if (response.status() == 404 || response.status() == 422) {
            throw new IntegrityException("Storage node " + node.id() + " reported missing or invalid chunk data");
        }
        throw new StorageUnavailableException("Storage node " + node.id() + " could not complete the request");
    }

    private static void requireLength(WireResponse response, ChunkRef ref) throws IntegrityException {
        if (response.length().orElse(-1) != ref.size()) {
            throw new IntegrityException("Remote chunk length does not match the catalog");
        }
    }

    private <T> T retry(NetworkCall<T> call) throws IOException {
        StorageUnavailableException last = null;
        for (int attempt = 0; attempt < attempts; attempt++) {
            try {
                return call.run();
            } catch (StorageBusyException e) {
                throw e;
            } catch (StorageUnavailableException e) {
                last = e;
            }
        }
        throw last;
    }

    private static InterruptedIOException interrupted(InterruptedException e) {
        Thread.currentThread().interrupt();
        var result = new InterruptedIOException("Interrupted during internal storage request");
        result.initCause(e);
        return result;
    }

    private static String chunkPath(ChunkRef ref) {
        return StorageNodeServer.CHUNKS + "/" + ref.hash();
    }

    private final class TimedBody extends FilterInputStream {
        private final AtomicBoolean closed = new AtomicBoolean();
        private final java.util.concurrent.ScheduledFuture<?> timer;
        private final boolean probe;
        private volatile boolean timedOut;

        TimedBody(InputStream body, long deadline, boolean probe) {
            super(body);
            this.probe = probe;
            timer = deadlines.schedule(() -> {
                timedOut = true;
                try {
                    closeBody();
                } catch (IOException ignored) {
                    // The application reader receives a retryable deadline failure.
                }
            }, Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) == -1 ? -1 : Byte.toUnsignedInt(one[0]);
        }

        @Override
        public int read(byte[] buffer, int offset, int count) throws IOException {
            checkDeadline();
            int read;
            try {
                read = in.read(buffer, offset, count);
            } catch (IOException e) {
                checkDeadline();
                throw new StorageUnavailableException("Storage response stream was interrupted", e);
            }
            checkDeadline();
            return read;
        }

        private void checkDeadline() throws IOException {
            if (timedOut) {
                if (probe) {
                    throw new ReplicaProbeTimeout();
                }
                throw new StorageUnavailableException("Storage response body exceeded its deadline");
            }
        }

        @Override
        public void close() throws IOException {
            timer.cancel(false);
            closeBody();
        }

        private void closeBody() throws IOException {
            if (closed.compareAndSet(false, true)) {
                try {
                    super.close();
                } finally {
                    permits.release();
                }
            }
        }
    }

    private static final class VerifiedResponse extends FilterInputStream {
        private final ChunkRef ref;
        private final java.security.MessageDigest digest = Sha256.digest();
        private int remaining;

        VerifiedResponse(InputStream source, ChunkRef ref) {
            super(source);
            this.ref = ref;
            remaining = ref.size();
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) == -1 ? -1 : Byte.toUnsignedInt(one[0]);
        }

        @Override
        public int read(byte[] buffer, int offset, int count) throws IOException {
            int read = in.read(buffer, offset, count);
            if (read == -1 && remaining != 0 || read > remaining) {
                throw new IntegrityException("Remote chunk length is invalid");
            }
            if (read > 0) {
                digest.update(buffer, offset, read);
                remaining -= read;
                if (remaining == 0 && !Sha256.finish(digest).equals(ref.hash())) {
                    throw new IntegrityException("Remote chunk SHA-256 is invalid");
                }
            }
            return read;
        }
    }

    private record WireResponse(int status, java.util.OptionalLong length, InputStream body, boolean maintenance, long deleted) implements AutoCloseable {
        @Override
        public void close() throws IOException { body.close(); }
    }

    @FunctionalInterface
    private interface NetworkCall<T> {
        T run() throws IOException;
    }

    @Override
    public void close() {
        http.shutdownNow();
        deadlines.shutdownNow();
    }
}
