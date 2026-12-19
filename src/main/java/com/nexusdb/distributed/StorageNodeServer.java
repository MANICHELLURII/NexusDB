package com.nexusdb.distributed;

import com.nexusdb.core.manifest.ChunkRef;
import com.nexusdb.exception.IntegrityException;
import com.nexusdb.infrastructure.LocalChunkStore;
import com.nexusdb.infrastructure.StoreAuthority;
import com.nexusdb.infrastructure.VolumeLease;
import com.nexusdb.operations.RequestTracing;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

public final class StorageNodeServer implements AutoCloseable {
    static final String CHUNKS = "/internal/chunks";
    static final String ID_HEADER = "X-Nexus-Node";
    private final String id;
    private final byte[] authorization;
    private final Path chunks;
    private final boolean maintenance;
    private final LocalChunkStore store;
    private final HttpServer http;
    private final ExecutorService workers;
    private final Semaphore transfers;
    private final int concurrency;
    private final VolumeLease lease;
    private boolean closed;

    public StorageNodeServer(String id, Path root, InetSocketAddress listen, String secret, int concurrency)
            throws IOException {
        this(id, root, listen, secret, concurrency, false);
    }

    public StorageNodeServer(String id, Path root, InetSocketAddress listen, String secret, int concurrency,
                             boolean maintenance) throws IOException {
        this.maintenance = maintenance;
        this.id =  StorageNode.requireId(id);
        this.authorization = serviceAuthorization(secret);
        if (concurrency < 1 || concurrency > 64) {
            throw new IllegalArgumentException("Node workers must be between 1 and 64");
        }
        root = root.toAbsolutePath().normalize();
        StoreAuthority.node(root, id);
        this.chunks = root.resolve("chunks");
        this.store = new LocalChunkStore(root);
        lease = new VolumeLease(root, ".node-lock");
        try {
            http = HttpServer.create(listen, 64);
        } catch (IOException | RuntimeException e) {
            lease.close();
            throw e;
        }
        this.concurrency = concurrency;
        transfers = new Semaphore(concurrency);
        // The HTTP connection cap bounds handlers. Only admitted handlers perform disk I/O.
        workers = Executors.newVirtualThreadPerTaskExecutor();
        http.setExecutor(workers);
        http.createContext("/", this::handle);
        http.start();
    }

    public static void run() throws IOException {
        // Configure the JDK transport before creating its first server in this process.
        System.setProperty("jdk.httpserver.maxConnections", "96");
        System.setProperty("sun.net.httpserver.maxIdleConnections", "64");
        System.setProperty("sun.net.httpserver.maxReqTime", "45");
        System.setProperty("sun.net.httpserver.maxRspTime", "45");
        System.setProperty("sun.net.httpserver.maxReqHeaderSize", "16384");
        System.setProperty("sun.net.httpserver.nodelay", "true");
        var env = System.getenv();
        if (env.containsKey("NEXUS_OTLP_TRACES_ENDPOINT")) {
            RequestTracing.dropped();
        }
        var node = new StorageNodeServer(env.get("NEXUS_NODE_ID"), Path.of(env.getOrDefault("NEXUS_NODE_ROOT", "node-storage")),
                new InetSocketAddress(env.getOrDefault("NEXUS_NODE_BIND", "127.0.0.1"),
                        Integer.parseInt(env.getOrDefault("NEXUS_NODE_PORT", "8090"))),
                env.get("NEXUS_NODE_SECRET"), Integer.parseInt(env.getOrDefault("NEXUS_NODE_WORKERS", "8")),
                Boolean.parseBoolean(env.getOrDefault("NEXUS_NODE_MAINTENANCE", "false")));
        Runtime.getRuntime().addShutdownHook(new Thread(node::close, "storage-node-shutdown"));
    }

    static byte[] serviceAuthorization(String secret) {
        if (secret == null || !secret.matches("[A-Za-z0-9+/=_-]{32,256}")) {
            throw new IllegalArgumentException("The storage service requires a random internal token");
        }
        return ("Bearer " + secret).getBytes(StandardCharsets.US_ASCII);
    }

    public int port() {
        return http.getAddress().getPort();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getRawPath();
            String method = exchange.getRequestMethod();
            if (path.equals("/ready") && method.equals("GET")) {
                status(exchange, 200);
                return;
            }
            if (path.equals("/metrics") && method.equals("GET")
                    && Boolean.parseBoolean(System.getenv("NEXUS_NODE_METRICS_ENABLED"))) {
                metrics(exchange);
                return;
            }
            String header = exchange.getRequestHeaders().getFirst("Authorization");
            if (header == null || !MessageDigest.isEqual(authorization, header.getBytes(StandardCharsets.US_ASCII))) {
                status(exchange, 401);
                return;
            }
            exchange.getResponseHeaders().set(ID_HEADER, id);
            exchange.getResponseHeaders().set("X-Nexus-Node-Mode", maintenance ? "maintenance" : "online");
            if (exchange.getRequestURI().getRawQuery() != null) {
                status(exchange, 400);
                return;
            }
            if (path.equals("/internal/health") && method.equals("GET")) {
                status(exchange, 200);
                return;
            }
            String operation = path.startsWith(CHUNKS + "/") ? "chunk"
                    : path.equals(CHUNKS) ? "inventory" : "node";
            try (var trace = RequestTracing.node(operation, exchange.getRequestHeaders().getFirst("traceparent"))) {
                if (admitTransfer(method)) {
                    try {
                        dispatch(exchange, path, method);
                    } finally {
                        transfers.release();
                    }
                } else {
                    exchange.getResponseHeaders().set("Connection", "close");
                    exchange.getResponseHeaders().set("Retry-After", "1");
                    status(exchange, 429);
                }
                trace.status(exchange.getResponseCode());
            }
        }
    }

    private boolean admitTransfer(String method) {
        if (!method.equals("GET") && !method.equals("HEAD")) {
            return transfers.tryAcquire();
        }
        try {
            return transfers.tryAcquire(500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void dispatch(HttpExchange exchange, String path, String method) throws IOException {
            try {
                if (path.equals(CHUNKS) && method.equals("GET")) {
                    inventory(exchange);
                } else if (path.startsWith("/internal/staging/") && method.equals("DELETE")) {
                    deleteStage(exchange, path.substring("/internal/staging/".length()));
                } else if (path.startsWith(CHUNKS + "/")) {
                    handleChunk(exchange, method, path.substring(CHUNKS.length() + 1));
                } else {
                    status(exchange, 404);
                }
            } catch (IllegalArgumentException e) {
                respondIfOpen(exchange, 400);
            } catch (NoSuchFileException e) {
                respondIfOpen(exchange, 404);
            } catch (IntegrityException e) {
                respondIfOpen(exchange, 422);
            } catch (IOException e) {
                respondIfOpen(exchange, 503);
            }
    }

    private void metrics(HttpExchange exchange) throws IOException {
        var disk = Files.getFileStore(chunks.getParent());
        var text = "nexus_node_capacity_bytes " + disk.getTotalSpace() + "\n"
                + "nexus_node_available_bytes " + disk.getUsableSpace() + "\n"
                + "nexus_node_active_workers " + (concurrency - transfers.availablePermits()) + "\n"
                + "nexus_node_queue_depth " + transfers.getQueueLength() + "\n"
                + "nexus_trace_dropped_total " + RequestTracing.dropped() + "\n";
        byte[] body = text.getBytes(StandardCharsets.US_ASCII);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; version=0.0.4");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
    }

    private void handleChunk(HttpExchange exchange, String method, String hash) throws IOException {
        com.nexusdb.core.hashing.Sha256.requireId(hash);
        switch (method) {
            case "PUT" -> {
                if (maintenance) {
                    status(exchange, 503);
                    return;
                }
                var lengths = exchange.getRequestHeaders().get("Content-Length");
                if (lengths == null || lengths.size() != 1
                        || exchange.getRequestHeaders().containsKey("Transfer-Encoding")) {
                    status(exchange, 411);
                    return;
                }
                int length = Integer.parseInt(lengths.getFirst());
                var ref = new ChunkRef(hash, length);
                if ("true".equals(exchange.getRequestHeaders().getFirst("X-Nexus-Repair"))) {
                    store.repairVerified(ref, exchange.getRequestBody());
                } else {
                    store.putVerified(ref, exchange.getRequestBody());
                }
                status(exchange, 204);
            }
            case "GET", "HEAD" -> {
                try (var verified = store.openVerified(hash)) {
                    exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
                    exchange.getResponseHeaders().set("Content-Length", Integer.toString(verified.size()));
                    if (method.equals("HEAD")) {
                        status(exchange, 200);
                    } else {
                        exchange.sendResponseHeaders(200, verified.size());
                        verified.input().transferTo(exchange.getResponseBody());
                    }
                }
            }
            case "DELETE" -> {
                if (!maintenance) {
                    status(exchange, 503);
                    return;
                }
                deleted(exchange, store.delete(hash));
            }
            default -> status(exchange, 405);
        }
    }

    private void deleteStage(HttpExchange exchange, String name) throws IOException {
        if (!maintenance) {
            status(exchange, 503);
            return;
        }
        if (!name.matches("[.]pending-[0-9]+[.]tmp")) {
            throw new IllegalArgumentException("Invalid staging identifier");
        }
        long bytes = 0;
        if (Files.isDirectory(chunks, NOFOLLOW_LINKS)) {
            try (var matches = Files.find(chunks, 3, (path, attrs) ->
                    attrs.isRegularFile() && path.getFileName().toString().equals(name))) {
                var paths = matches.limit(2).toList();
                if (paths.size() > 1) {
                    throw new IntegrityException("Ambiguous staging identifier");
                }
                if (paths.size() == 1) {
                    Path path = paths.getFirst();
                    bytes = Files.size(path);
                    if (!Files.deleteIfExists(path)) {
                        bytes = 0;
                    }
                }
            }
        }
        deleted(exchange, bytes);
    }

    private static void deleted(HttpExchange exchange, long bytes) throws IOException {
        exchange.getResponseHeaders().set("X-Nexus-Deleted-Bytes", Long.toString(bytes));
        status(exchange, 204);
    }

    private void inventory(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=us-ascii");
        exchange.sendResponseHeaders(200, 0);
        if (Files.isDirectory(chunks, NOFOLLOW_LINKS)) {
            try (var files = Files.walk(chunks)) {
                for (Path path : (Iterable<Path>) files.filter(candidate -> Files.isRegularFile(candidate, NOFOLLOW_LINKS))::iterator) {
                    String name = path.getFileName().toString();
                    if (name.matches("[.]pending-[0-9]+[.]tmp")) {
                        try {
                            long stamp = Files.getLastModifiedTime(path, NOFOLLOW_LINKS).toMillis();
                            exchange.getResponseBody().write(("stage " + stamp + " " + name + "\n").getBytes(StandardCharsets.US_ASCII));
                        } catch (NoSuchFileException ignored) {
                            // A cooperating writer just published or cleaned up its stage.
                        }
                        continue;
                    }
                    Path relative = chunks.relativize(path);
                    if (relative.getNameCount() == 3 && name.matches("[0-9a-f]{64}")
                            && relative.getName(0).toString().equals(name.substring(0, 2))
                            && relative.getName(1).toString().equals(name.substring(2, 4))) {
                        try {
                            long stamp = Files.getLastModifiedTime(path, NOFOLLOW_LINKS).toMillis();
                            exchange.getResponseBody().write(("chunk " + stamp + " " + name + "\n").getBytes(StandardCharsets.US_ASCII));
                        } catch (NoSuchFileException ignored) {
                            // The inventory is a best-effort snapshot.
                        }
                    }
                }
            }
        }
    }

    private static void respondIfOpen(HttpExchange exchange, int code) throws IOException {
        if (exchange.getResponseCode() == -1) {
            status(exchange, code);
        }
    }

    private static void status(HttpExchange exchange, int code) throws IOException {
        exchange.sendResponseHeaders(code, -1);
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        http.stop(1);
        workers.shutdownNow();
        try {
            if (workers.awaitTermination(5, TimeUnit.SECONDS)) {
                lease.close();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            org.slf4j.LoggerFactory.getLogger(StorageNodeServer.class).warn("node_volume_lease_close_failed");
        }
    }
}
