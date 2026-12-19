package com.nexusdb.distributed;

import com.nexusdb.core.hashing.Sha256;
import com.nexusdb.core.manifest.ChunkRef;
import com.nexusdb.exception.IntegrityException;
import com.nexusdb.exception.StorageUnavailableException;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class NodeProtocolTest {
    @TempDir Path root;
    private final String secret = UUID.randomUUID().toString();

    @Test
    void slowUploadLeavesReadinessResponsiveAndRejectsExtraTransferExplicitly() throws Exception {
        byte[] bytes = "data".getBytes(StandardCharsets.US_ASCII);
        var ref = new ChunkRef(Sha256.hash(bytes), bytes.length);
        try (var server = new StorageNodeServer("alpha", root.resolve("pressured"), loopback(), secret, 1);
             var client = HttpClient.newHttpClient();
             var caller = new java.net.Socket("127.0.0.1", server.port())) {
            caller.setSoTimeout(3000);
            var node = node("alpha", server.port());
            var path = "/internal/chunks/" + ref.hash();
            caller.getOutputStream().write(("PUT " + path + " HTTP/1.1\r\nHost: localhost\r\n"
                    + "Authorization: Bearer " + secret + "\r\nContent-Length: 4\r\n"
                    + "Connection: close\r\n\r\nd").getBytes(StandardCharsets.US_ASCII));
            var chunk = HttpRequest.newBuilder(node.address().resolve(path)).timeout(Duration.ofSeconds(2))
                    .header("Authorization", "Bearer " + secret).GET().build();
            HttpResponse<Void> rejected = null;
            for (int step = 0; step < 20; step++) {
                rejected = client.send(chunk, HttpResponse.BodyHandlers.discarding());
                if (rejected.statusCode() == 429) {
                    break;
                }
                Thread.sleep(25);
            }
            assertNotNull(rejected);
            assertEquals(429, rejected.statusCode());
            assertEquals("1", rejected.headers().firstValue("Retry-After").orElseThrow());
            var readiness = HttpRequest.newBuilder(node.address().resolve("/ready"))
                    .timeout(Duration.ofSeconds(2)).GET().build();
            assertEquals(200, client.send(readiness, HttpResponse.BodyHandlers.discarding()).statusCode());
            caller.getOutputStream().write("ata".getBytes(StandardCharsets.US_ASCII));
            var response = new java.io.BufferedReader(new java.io.InputStreamReader(caller.getInputStream(),
                    StandardCharsets.US_ASCII));
            assertTrue(response.readLine().contains("204"));
            assertEquals(200, client.send(chunk, HttpResponse.BodyHandlers.discarding()).statusCode());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void slowReplicaDoesNotDelayVerifiedAlternateOrMarkPreferredUnreachable(boolean sendHeaders) throws Exception {
        byte[] bytes = "payload".getBytes(StandardCharsets.US_ASCII);
        var ref = new ChunkRef(Sha256.hash(bytes), bytes.length);
        var stall = new CountDownLatch(1);
        var awaitingHeaders = new CountDownLatch(1);
        var preferred = HttpServer.create(loopback(), 8);
        preferred.createContext("/internal/chunks/", exchange -> {
            try (exchange) {
                if (sendHeaders) {
                    exchange.getResponseHeaders().set(StorageNodeServer.ID_HEADER, "primary");
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes[0]);
                    exchange.getResponseBody().flush();
                }
                awaitingHeaders.countDown();
                try {
                    stall.await(8, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        preferred.start();
        try (var backup = new StorageNodeServer("backup", root.resolve("backup"), loopback(), secret, 2);
             var client = new NodeClient(secret, Duration.ofSeconds(1), Duration.ofSeconds(4), 1, 4)) {
            var primary = new PlacementCatalog.Replica(ref, node("primary", preferred.getAddress().getPort()),
                    PlacementCatalog.ReplicaState.READY, 1);
            var secondary = new PlacementCatalog.Replica(ref, node("backup", backup.port()),
                    PlacementCatalog.ReplicaState.READY, 1);
            client.put(secondary.node(), ref, bytes);
            var catalog = mock(PlacementCatalog.class);
            when(catalog.replicas(ref.hash())).thenReturn(List.of(primary, secondary));
            try (var remote = new RemoteChunkStore(catalog, client, 2, 2, 2)) {
                assertTimeout(Duration.ofSeconds(3), () -> assertArrayEquals(bytes, remote.read(ref.hash(), null)));
                assertEquals(0, awaitingHeaders.getCount());
                verify(catalog, never()).observe(primary, PlacementCatalog.ReplicaState.UNREACHABLE);
            }
        } finally {
            stall.countDown();
            preferred.stop(0);
        }
    }

    @Test
    void authenticatesAndVerifiesUploadsDownloadsAndRetainedCopies() throws Exception {
        try (var source = new StorageNodeServer("alpha", root.resolve("a"), loopback(), secret, 2);
             var dest = new StorageNodeServer("beta", root.resolve("b"), loopback(), secret, 2);
             var http = HttpClient.newHttpClient();
             var client = new NodeClient(secret, Duration.ofSeconds(1), Duration.ofSeconds(3), 2, 8)) {
            var a = node("alpha", source.port());
            var b = node("beta", dest.port());
            byte[] data = new byte[900_000];
            new Random(218).nextBytes(data);
            var ref = new ChunkRef(Sha256.hash(data), data.length);
            URI uri = a.address().resolve("/internal/chunks/" + ref.hash());
            assertEquals(401, http.send(HttpRequest.newBuilder(uri).GET().build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode());
            assertEquals(400, http.send(HttpRequest.newBuilder(a.address().resolve("/internal/chunks/..%2Foutside"))
                            .header("Authorization", "Bearer " + secret).GET().build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode());

            client.put(a, ref, data);
            client.put(a, ref, data);
            Path sourceFile = chunk(root.resolve("a"), ref.hash());
            assertEquals(1, client.inventory(a).size());
            byte[] invalid = data.clone();
            invalid[0] ^= 1;
            assertThrows(IntegrityException.class, () -> client.put(a, ref, invalid));
            assertArrayEquals(data, Files.readAllBytes(sourceFile));

            client.copy(a, b, ref, root.resolve("stage"));
            try (var input = client.open(b, ref)) {
                assertArrayEquals(data, input.readAllBytes());
            }
            assertTrue(Files.isRegularFile(sourceFile));
            Files.write(chunk(root.resolve("b"), ref.hash()), invalid);
            assertThrows(IntegrityException.class, () -> client.open(b, ref));
            assertThrows(IntegrityException.class, () -> client.put(b, ref, data));
        }
    }

    @Test
    void enforcesBodyDeadlineAndChecksEndToEndHashEvenWithMatchingLength() throws Exception {
        var stub = HttpServer.create(loopback(), 8);
        byte[] legitimate = "good".getBytes(StandardCharsets.US_ASCII);
        var ref = new ChunkRef(Sha256.hash(legitimate), 4);
        var pause = new java.util.concurrent.CountDownLatch(1);
        var wrong = new java.util.concurrent.atomic.AtomicBoolean();
        stub.createContext("/internal/chunks/", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set(StorageNodeServer.ID_HEADER, "stub");
                exchange.sendResponseHeaders(200, 4);
                if (wrong.get()) {
                    exchange.getResponseBody().write("evil".getBytes(StandardCharsets.US_ASCII));
                } else {
                    exchange.getResponseBody().write('g');
                    exchange.getResponseBody().flush();
                    try {
                        pause.await(4, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        });
        stub.start();
        try (var client = new NodeClient(secret, Duration.ofSeconds(1), Duration.ofMillis(900), 1, 4)) {
            var node = node("stub", stub.getAddress().getPort());
            long start = System.nanoTime();
            try (var input = client.open(node, ref)) {
                assertThrows(StorageUnavailableException.class, input::readAllBytes);
            }
            assertTrue(System.nanoTime() - start < Duration.ofSeconds(3).toNanos());
            wrong.set(true);
            pause.countDown();
            try (var input = client.open(node, ref)) {
                assertThrows(IntegrityException.class, input::readAllBytes);
            }
        } finally {
            pause.countDown();
            stub.stop(0);
        }
    }

    @Test
    void maintenanceCannotOpenAnAlreadyActiveNodeVolume() throws Exception {
        var volume = root.resolve("exclusive");
        try (var ordinary = new StorageNodeServer("alpha", volume, loopback(), secret, 1)) {
            assertThrows(java.io.IOException.class,
                    () -> new StorageNodeServer("alpha", volume, loopback(), secret, 1, true));
        }
        try (var maintenance = new StorageNodeServer("alpha", volume, loopback(), secret, 1, true)) {
            assertTrue(maintenance.port() > 0);
        }
    }

    private static InetSocketAddress loopback() {
        return new InetSocketAddress("127.0.0.1", 0);
    }

    private static StorageNode node(String name, int port) {
        return new StorageNode(name, URI.create("http://127.0.0.1:" + port), StorageNode.State.ACTIVE);
    }

    private static Path chunk(Path root, String hash) {
        return root.resolve("chunks").resolve(hash.substring(0, 2)).resolve(hash.substring(2, 4)).resolve(hash);
    }
}
