package com.nexusdb.server;

import com.nexusdb.core.hashing.Sha256;
import com.nexusdb.infrastructure.StoreAuthority;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.springframework.data.redis.core.StringRedisTemplate;
import io.micrometer.core.instrument.MeterRegistry;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@Testcontainers
@ActiveProfiles("server")
@SpringBootTest(classes = NexusServer.class)
@AutoConfigureMockMvc
class ServerIntegrationTest {
    private static final int LIMIT = 4 * 1024 * 1024 + 17;
    private static final String BASE = "/api/v1/objects";
    private static final String PASSWORD = UUID.randomUUID().toString();
    private static final String SIGNING_KEY = key();

    @Container
    static final PostgreSQLContainer DATABASE = new PostgreSQLContainer("postgres@sha256:a0aa83bb6b608d6d3471e79745b6be0fd25f09d1ae6a2ad87bb4b0074816ffbf");
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis@sha256:7f7d30b7fdd09467bac58198a1f166dd69789d348d4fe859cccb20e0cf287fbe").withExposedPorts(6379)
            .waitingFor(Wait.forListeningPort());
    @TempDir static Path store;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcClient jdbc;
    @Autowired JwtEncoder tokens;
    @Autowired StringRedisTemplate redis;
    @Autowired StoreNamespace namespace;
    @Autowired RuntimeLimits limits;
    @Autowired MeterRegistry meters;
    @Autowired ReconciliationEndpoint reconciliation;

    @DynamicPropertySource
    static void configuration(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", DATABASE::getJdbcUrl);
        registry.add("spring.datasource.username", DATABASE::getUsername);
        registry.add("spring.datasource.password", DATABASE::getPassword);
        registry.add("spring.data.redis.host", ServerIntegrationTest::redisHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("spring.data.redis.connect-timeout", () -> "2s");
        registry.add("spring.data.redis.timeout", () -> "750ms");
        registry.add("nexus.storage-root", () -> store.toString());
        registry.add("nexus.max-upload-bytes", () -> LIMIT);
        registry.add("nexus.jwt-key-base64", () -> SIGNING_KEY);
    }

    private static String redisHost() {
        return REDIS.getHost().equals("localhost") ? "127.0.0.1" : REDIS.getHost();
    }

    @BeforeEach
    void warmRedisConnection() {
        try (var connection = redis.getRequiredConnectionFactory().getConnection()) {
            assertEquals("PONG", connection.ping());
        }
    }

    @Test
    void documentationAndHealthAreAvailable() throws Exception {
        mvc.perform(get("/actuator/health/readiness")).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
        mvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
                .andExpect(jsonPath("$.paths['/api/v1/objects/{id}/versions'].post").exists())
                .andExpect(jsonPath("$.components.securitySchemes.bearer.scheme").value("bearer"));
        mvc.perform(get("/swagger-ui.html")).andExpect(status().is3xxRedirection());
    }

    @Test
    void migrationsAndConstraints() {
        assertEquals(3, jdbc.sql("SELECT count(*) FROM flyway_schema_history WHERE success").query(Integer.class).single());
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                jdbc.sql("INSERT INTO chunks(hash, size) VALUES ('invalid', 0)").update());
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                jdbc.sql("INSERT INTO objects(id, owner_id, name, created_at) VALUES (gen_random_uuid(), gen_random_uuid(), 'missing-owner', now())")
                        .update());
    }

    @Test
    void loginAndTokenValidation() throws Exception {
        var owner = user();
        mvc.perform(get(BASE).header(HttpHeaders.AUTHORIZATION, owner.bearer())).andExpect(status().isOk());
        mvc.perform(get(BASE).header(HttpHeaders.AUTHORIZATION, "Bearer invalid"))
                .andExpect(status().isUnauthorized()).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        mvc.perform(get(BASE)).andExpect(status().isUnauthorized());
        String[] pieces = owner.bearer().split("\\.");
        char substitute = pieces[2].charAt(0) == 'a' ? 'b' : 'a';
        String malformedSignature = pieces[0] + "." + pieces[1] + "." + substitute + pieces[2].substring(1);
        mvc.perform(get(BASE).header(HttpHeaders.AUTHORIZATION, malformedSignature)).andExpect(status().isUnauthorized());
        Instant expired = Instant.now().minusSeconds(30);
        String token = tokens.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(),
                JwtClaimsSet.builder().issuer("nexusdb").subject(owner.id().toString())
                        .audience(List.of("nexusdb-api")).issuedAt(expired.minusSeconds(10)).expiresAt(expired).claim("role", "USER").build())).getTokenValue();
        mvc.perform(get(BASE).header(HttpHeaders.AUTHORIZATION, "Bearer " + token)).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("username", owner.name(), "password", UUID.randomUUID().toString()))))
                .andExpect(status().isUnauthorized());
        String stored = jdbc.sql("SELECT password_hash FROM accounts WHERE id = :id").param("id", owner.id())
                .query(String.class).single();
        assertTrue(stored.startsWith("$2"));
        assertNotEquals(PASSWORD, stored);
    }

    @Test
    void rejectsWrongAudienceAndDoesNotEchoUntrustedCorrelationId() throws Exception {
        var owner = user();
        Instant now = Instant.now();
        String foreign = tokens.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(),
                JwtClaimsSet.builder().issuer("nexusdb").audience(List.of("foreign-service"))
                        .subject(owner.id().toString()).issuedAt(now).expiresAt(now.plusSeconds(30))
                        .claim("role", "USER").build())).getTokenValue();
        mvc.perform(get(BASE).header(HttpHeaders.AUTHORIZATION, "Bearer " + foreign).header("X-Request-ID", "untrusted"))
                .andExpect(status().isUnauthorized())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().string("X-Request-ID", org.hamcrest.Matchers.matchesPattern("[0-9a-f]{32}")));
    }

    @Test
    void ownerIsolationAndAdminRole() throws Exception {
        var owner = user();
        var guest = user();
        UUID object = create(owner, "private");
        mvc.perform(get(BASE + "?q=riva&size=1").header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].name").value("private"))
                .andExpect(jsonPath("$.hasMore").value(false));
        mvc.perform(get(BASE + "?q=riva").header(HttpHeaders.AUTHORIZATION, guest.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
        UUID version = upload(owner, object, "\"empty\"", new byte[]{1, 2, 3}, null);
        for (String path : new String[]{"", "/versions", "/versions/" + version + "/content",
                "/diff?before=" + version + "&after=" + version}) {
            mvc.perform(get(BASE + "/" + object + path).header(HttpHeaders.AUTHORIZATION, guest.bearer()))
                    .andExpect(status().isNotFound()).andExpect(jsonPath("$.detail").value("Resource not found"));
        }
        mvc.perform(get(BASE).header(HttpHeaders.AUTHORIZATION, guest.bearer()))
                .andExpect(jsonPath("$.items").isEmpty());
        mvc.perform(post(BASE + "/" + object + "/versions").header(HttpHeaders.AUTHORIZATION, guest.bearer())
                        .contentType(MediaType.APPLICATION_OCTET_STREAM).content(new byte[]{1}))
                .andExpect(status().isNotFound());
        mvc.perform(post(BASE + "/" + object + "/rollback").header(HttpHeaders.AUTHORIZATION, guest.bearer())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"versionId\":\"" + version + "\"}"))
                .andExpect(status().isNotFound());
        jdbc.sql("UPDATE accounts SET role = 'ADMIN' WHERE id = :id").param("id", guest.id()).update();
        String admin = login(guest.name());
        mvc.perform(get(BASE + "/" + object).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk());
        mvc.perform(get("/actuator/prometheus").header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isForbidden());
        jdbc.sql("UPDATE accounts SET role = 'USER' WHERE id = :id").param("id", guest.id()).update();
        mvc.perform(get(BASE + "/" + object).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void multiChunkUploadHistoricalDownloadRollbackDiffAndPagination() throws Exception {
        var owner = user();
        UUID object = create(owner, "sample");
        create(owner, "another");
        mvc.perform(get(BASE + "?size=1").header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.hasMore").value(true))
                .andExpect(jsonPath("$.items.length()").value(1));
        byte[] first = new byte[LIMIT];
        new Random(23).nextBytes(first);
        byte[] second = first.clone();
        second[second.length - 1] ^= 1;
        UUID a = upload(owner, object, "\"empty\"", first, null);
        UUID b = upload(owner, object, quote(a), second, null);
        byte[] restored = mvc.perform(get(BASE + "/" + object + "/versions/" + a + "/content")
                        .header(HttpHeaders.AUTHORIZATION, owner.bearer())).andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.ETAG, quote(a))).andReturn().getResponse().getContentAsByteArray();
        assertEquals(Sha256.hash(first), Sha256.hash(restored));
        mvc.perform(get(BASE + "/" + object + "/versions?page=1&size=1").header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(jsonPath("$.items[0].id").value(a.toString())).andExpect(jsonPath("$.hasMore").value(false));
        mvc.perform(get(BASE + "/" + object + "/diff?before=" + a + "&after=" + b)
                        .header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(jsonPath("$.reused").value(1)).andExpect(jsonPath("$.changed").value(1))
                .andExpect(jsonPath("$.positions[0].hash").doesNotExist())
                .andExpect(jsonPath("$.contentReused").doesNotExist());
        var rolled = mvc.perform(post(BASE + "/" + object + "/rollback")
                        .header(HttpHeaders.AUTHORIZATION, owner.bearer()).header(HttpHeaders.IF_MATCH, quote(b))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"versionId\":\"" + a + "\"}"))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.parentId").value(b.toString()))
                .andExpect(jsonPath("$.sha256").value(Sha256.hash(first))).andReturn();
        assertNotEquals(a, id(rolled));
        assertEquals(3, jdbc.sql("SELECT count(*) FROM versions WHERE object_id = :id").param("id", object)
                .query(Integer.class).single());
    }

    @Test
    void statusCodesAndUploadLimits() throws Exception {
        var owner = user();
        UUID object = create(owner, "limits");
        mvc.perform(post(BASE).header(HttpHeaders.AUTHORIZATION, owner.bearer()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"limits\"}")).andExpect(status().isConflict());
        mvc.perform(post(BASE + "/" + object + "/versions").header(HttpHeaders.AUTHORIZATION, owner.bearer())
                        .contentType(MediaType.APPLICATION_OCTET_STREAM).content(new byte[]{1}))
                .andExpect(status().isPreconditionRequired());
        mvc.perform(uploadRequest(owner, object, "\"wrong\"", new byte[]{1}, null))
                .andExpect(status().isPreconditionFailed());
        mvc.perform(uploadRequest(owner, object, "\"empty\"", new byte[LIMIT + 1], null))
                .andExpect(status().isPayloadTooLarge());
        mvc.perform(get(BASE + "?size=101").header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isBadRequest());
        mvc.perform(get(BASE + "/" + object).header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(header().string(HttpHeaders.ETAG, "\"empty\""));
    }

    @Test
    void concurrentExpectedHeadUpdatesCommitOnce() throws Exception {
        var owner = user();
        UUID object = create(owner, "race");
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> race(owner, object, start, new byte[]{22}));
            var b = pool.submit(() -> race(owner, object, start, new byte[]{23}));
            start.countDown();
            assertEquals(java.util.Set.of(201, 412), java.util.Set.of(a.get(30, TimeUnit.SECONDS), b.get(30, TimeUnit.SECONDS)));
        }
        assertEquals(1, jdbc.sql("SELECT count(*) FROM versions WHERE object_id = :id").param("id", object)
                .query(Integer.class).single());
    }

    @Test
    void databaseFailureRollsBackHeadAndMetadataButLeavesChunk() throws Exception {
        var owner = user();
        UUID object = create(owner, "failure");
        int count = jdbc.sql("SELECT count(*) FROM manifests").query(Integer.class).single();
        byte[] data = UUID.randomUUID().toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        String hash = Sha256.hash(data);
        jdbc.sql("ALTER TABLE versions ADD CONSTRAINT test_failure CHECK (message <> 'inject-db-failure')").update();
        try {
            mvc.perform(uploadRequest(owner, object, "\"empty\"", data, "inject-db-failure"))
                    .andExpect(status().isInternalServerError());
        } finally {
            jdbc.sql("ALTER TABLE versions DROP CONSTRAINT test_failure").update();
        }
        assertEquals(count, jdbc.sql("SELECT count(*) FROM manifests").query(Integer.class).single());
        assertEquals(0, jdbc.sql("SELECT count(*) FROM chunks WHERE hash = :hash").param("hash", hash)
                .query(Integer.class).single());
        assertTrue(Files.isRegularFile(store.resolve("chunks").resolve(hash.substring(0, 2))
                .resolve(hash.substring(2, 4)).resolve(hash)));
        mvc.perform(get(BASE + "/" + object).header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(header().string(HttpHeaders.ETAG, "\"empty\""));
    }

    @Test
    void restartPreservesMetadataAndFilesystemBinding() throws Exception {
        var owner = user();
        byte[] bytes = {11, 12, 13};
        UUID object;
        UUID version;
        try (var first = restart()) {
            var metadata = first.getBean(ServerMetadata.class);
            var actor = new Actor(owner.id(), false);
            object = metadata.create(actor, "restart").id();
            var engine = first.getBean(com.nexusdb.application.LocalObjectEngine.class);
            version = metadata.publish(actor, object, null,
                    engine.prepare(new java.io.ByteArrayInputStream(bytes), "restart.bin"), null).id();
        }
        try (var second = restart()) {
            var metadata = second.getBean(ServerMetadata.class);
            var actor = new Actor(owner.id(), false);
            assertEquals(version, metadata.object(actor, object).headVersionId());
            var manifest = metadata.load(metadata.version(actor, object, version).manifestId());
            var output = new java.io.ByteArrayOutputStream();
            second.getBean(com.nexusdb.application.LocalObjectEngine.class).writeVerified(manifest, output);
            assertArrayEquals(bytes, output.toByteArray());
        }
        assertThrows(IOException.class, () -> StoreAuthority.local(store));
        assertThrows(IOException.class, () -> StoreAuthority.server(store, UUID.randomUUID()));
    }

    @Test
    void cacheIsOwnershipScopedAndInvalidatesOnCommittedHead() throws Exception {
        var owner = user();
        var outsider = user();
        UUID object = create(owner, "cache");
        String path = BASE + "/" + object;
        String before = namespace.prefix() + "cache:OBJECT:" + owner.id() + ":" + object + ":0";
        mvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(header().string(HttpHeaders.ETAG, "\"empty\""));
        assertNotNull(redis.opsForValue().get(before));
        double hits = counter("nexus.cache.hit", "kind", "OBJECT", "tier", "local");
        mvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, owner.bearer())).andExpect(status().isOk());
        assertTrue(counter("nexus.cache.hit", "kind", "OBJECT", "tier", "local") > hits);
        mvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, outsider.bearer())).andExpect(status().isNotFound());
        UUID version = upload(owner, object, "\"empty\"", new byte[]{12, 21, 33}, null);
        assertNull(redis.opsForValue().get(before));
        // Simulate an old reader repopulating an obsolete key after the commit.
        redis.opsForValue().set(before, "unusable old generation");
        mvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(header().string(HttpHeaders.ETAG, quote(version)));
        mvc.perform(uploadRequest(owner, object, "\"empty\"", new byte[]{21}, null))
                .andExpect(status().isPreconditionFailed());
        redis.delete(before);

        var fs = path + "/versions/" + version + "/content";
        mvc.perform(get(fs).header(HttpHeaders.AUTHORIZATION, owner.bearer())).andExpect(status().isOk());
        String versionKey = namespace.prefix() + "cache:VERSION:" + owner.id() + ":" + object + ":" + version;
        assertNotNull(redis.opsForValue().get(versionKey));
        assertTrue(redis.getExpire(versionKey) > 0);
        mvc.perform(get(fs).header(HttpHeaders.AUTHORIZATION, outsider.bearer())).andExpect(status().isNotFound());
    }

    @Test
    void redisOutageBlocksAuthenticationAndExistingSessionsRecover() throws Exception {
        var owner = user();
        UUID object = create(owner, "outage");
        var docker = org.testcontainers.DockerClientFactory.instance().client();
        docker.pauseContainerCmd(REDIS.getContainerId()).exec();
        try {
            mvc.perform(get(BASE + "/" + object).header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                    .andExpect(status().isOk());
            mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsBytes(Map.of("username", owner.name(), "password", PASSWORD))))
                    .andExpect(status().isServiceUnavailable()).andExpect(header().string(HttpHeaders.RETRY_AFTER, "1"));
        } finally {
            docker.unpauseContainerCmd(REDIS.getContainerId()).exec();
        }
        for (int attempt = 0; attempt < 20; attempt++) {
            var response = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsBytes(Map.of("username", owner.name(), "password", PASSWORD))))
                    .andReturn().getResponse();
            if (response.getStatus() == 200) {
                return;
            }
            assertEquals(503, response.getStatus());
            Thread.sleep(250);
        }
        fail("Authentication did not recover");
    }

    @Test
    void redisBucketIsAtomicAndHttpRejectionsCarryRetryAfter() throws Exception {
        String testKey = UUID.randomUUID().toString();
        var small = new RuntimeLimits(60, 1024, 1, 1, 1000, 4, 1, 10, 10, 5, 300);
        var bucket = new RequestLimits(redis, small, namespace, meters);
        var gate = new CountDownLatch(1);
        var running = new java.util.ArrayList<java.util.concurrent.Future<RequestLimits.Decision>>();
        try (var pool = Executors.newFixedThreadPool(16)) {
            for (int i = 0; i < 16; i++) {
                running.add(pool.submit(() -> {
                    gate.await();
                    return bucket.allow(testKey, true);
                }));
            }
            gate.countDown();
            int allowed = 0;
            for (var task : running) {
                var decision = task.get(20, TimeUnit.SECONDS);
                if (decision.status() == null) {
                    allowed++;
                } else {
                    assertEquals(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS, decision.status());
                    assertTrue(decision.retryAfter() >= 1);
                }
            }
            assertTrue(allowed >= 4 && allowed <= 5, "Allowed " + allowed + " concurrent requests");
        }

        var owner = user();
        String rate = namespace.prefix() + "rate:api:" + owner.id();
        redis.opsForHash().putAll(rate, Map.of("tokens", "0", "time", Long.toString(System.currentTimeMillis() + 60_000)));
        try {
            mvc.perform(get(BASE).header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                    .andExpect(status().isTooManyRequests()).andExpect(header().string(HttpHeaders.RETRY_AFTER, "1"));
        } finally {
            redis.delete(rate);
        }
    }

    @Test
    void reconciliationDetectsConfirmedDamageAndSeparatesUploadCandidates() throws Exception {
        var owner = user();
        UUID object = create(owner, "scan");
        byte[] missing = UUID.randomUUID().toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] corrupted = UUID.randomUUID().toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        UUID first = upload(owner, object, "\"empty\"", missing, null);
        UUID second = upload(owner, object, quote(first), corrupted, null);
        String missingHash = Sha256.hash(missing);
        String corruptedHash = Sha256.hash(corrupted);
        Files.delete(chunkPath(missingHash));
        corrupted[0] ^= 1;
        Files.write(chunkPath(corruptedHash), corrupted);
        jdbc.sql("UPDATE manifests SET size = size + 1 WHERE id = (SELECT manifest_id FROM versions WHERE id = :id)")
                .param("id", second).update();

        var chunks = new com.nexusdb.infrastructure.LocalChunkStore(store);
        var recent = chunks.put(UUID.randomUUID().toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        var older = chunks.put(UUID.randomUUID().toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        Files.setLastModifiedTime(chunkPath(older.hash()), java.nio.file.attribute.FileTime.from(
                Instant.now().minusSeconds(limits.scanGraceSeconds() + 30)));
        Path stage = Files.createTempFile(store.resolve("chunks"), ".pending-scan-", ".tmp");
        Files.setLastModifiedTime(stage, java.nio.file.attribute.FileTime.from(
                Instant.now().minusSeconds(limits.scanGraceSeconds() + 30)));

        var report = reconciliation.scan();
        assertTrue(report.counts().getOrDefault("MISSING_CHUNK:CONFIRMED", 0L) >= 1);
        assertTrue(report.counts().getOrDefault("CORRUPTED_CHUNK:CONFIRMED", 0L) >= 1);
        assertTrue(report.counts().getOrDefault("INCONSISTENT_MANIFEST:CONFIRMED", 0L) >= 1);
        assertTrue(report.findings().stream().anyMatch(f -> f.item().endsWith(recent.hash())
                && f.state() == ReconciliationEndpoint.State.POTENTIALLY_TRANSIENT));
        assertTrue(report.findings().stream().anyMatch(f -> f.item().endsWith(older.hash())
                && f.state() == ReconciliationEndpoint.State.CANDIDATE));
        assertTrue(report.findings().stream().anyMatch(f -> f.item().endsWith(stage.getFileName().toString())
                && f.kind() == ReconciliationEndpoint.Kind.STAGING_FILE));
        assertTrue(Files.exists(chunkPath(older.hash())) && Files.exists(stage));
        mvc.perform(get("/actuator/reconciliation").header(HttpHeaders.AUTHORIZATION, owner.bearer()))
                .andExpect(status().isForbidden());
    }

    private Path chunkPath(String hash) {
        return store.resolve("chunks").resolve(hash.substring(0, 2)).resolve(hash.substring(2, 4)).resolve(hash);
    }

    private double counter(String name, String... tags) {
        var counter = meters.find(name).tags(tags).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    void distributedPlacementSurvivesRestartAndResumesANetworkInterruptedMove() throws Exception {
        String database = "m5_" + UUID.randomUUID().toString().replace("-", "");
        jdbc.sql("CREATE DATABASE " + database).update();
        Path fixture = Files.createTempDirectory(store, "distributed-");
        String secret = UUID.randomUUID().toString();
        var started = new java.util.HashMap<String, com.nexusdb.distributed.StorageNodeServer>();
        var ports = new java.util.HashMap<String, Integer>();
        try {
            for (String name : List.of("alpha", "beta", "gamma")) {
                var node = startNode(name, fixture, 0, secret);
                started.put(name, node);
                ports.put(name, node.port());
            }
            String seeds = ports.entrySet().stream().sorted(Map.Entry.comparingByKey())
                    .map(entry -> entry.getKey() + "=http://127.0.0.1:" + entry.getValue())
                    .collect(java.util.stream.Collectors.joining(","));
            UUID object;
            UUID chosenVersion;
            byte[] chosenBytes;
            long generation;
            String targetId;
            try (var context = distributed(database, fixture.resolve("coordinator"), seeds, secret)) {
                JdbcClient db = context.getBean(JdbcClient.class);
                var operations = context.getBean(ClusterOperations.class);
                var catalog = operations.catalog;
                var engine = context.getBean(com.nexusdb.application.LocalObjectEngine.class);
                var metadata = context.getBean(ServerMetadata.class);
                UUID owner = UUID.randomUUID();
                db.sql("INSERT INTO accounts(id, username, password_hash, role) VALUES(:id,'dist-owner',:hash,'USER')")
                        .param("id", owner).param("hash", "x".repeat(60)).update();
                var actor = new Actor(owner, false);
                object = metadata.create(actor, "distributed").id();

                var ring = catalog.topology();
                var candidates = new java.util.TreeMap<String, byte[]>();
                for (int i = 0; i < 10_000 && candidates.size() < 3; i++) {
                    byte[] payload = ("distributed-" + i).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    String selected = ring.route(Sha256.hash(payload)).orElseThrow().id();
                    candidates.putIfAbsent(selected, payload);
                }
                assertEquals(3, candidates.size());
                UUID parent = null;
                var byNode = new java.util.HashMap<String, ServerMetadata.VersionInfo>();
                for (var entry : candidates.entrySet()) {
                    var manifest = engine.prepare(new java.io.ByteArrayInputStream(entry.getValue()), "distributed.bin");
                    var version = metadata.publish(actor, object, parent, manifest, null);
                    byNode.put(entry.getKey(), version);
                    parent = version.id();
                    assertEquals(entry.getKey(), catalog.locate(manifest.chunks().getFirst().hash()).orElseThrow().node().id());
                }
                assertEquals(3, catalog.distribution().size());
                chosenBytes = candidates.get("alpha");
                chosenVersion = byNode.get("alpha").id();
                var alpha = ring.nodes().get("alpha");
                var missing = new byte[]{88, 90, 55};
                var impossible = new com.nexusdb.core.manifest.FileManifest(UUID.randomUUID(), "absent.bin", missing.length,
                        Instant.now(), List.of(new com.nexusdb.core.manifest.ChunkRef(Sha256.hash(missing), missing.length)), Sha256.hash(missing));
                UUID expected = parent;
                assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
                        () -> metadata.publish(actor, object, expected, impossible, null));
                assertEquals(expected, metadata.authoritativeHead(actor, object));

                generation = catalog.change(new com.nexusdb.distributed.StorageNode(alpha.id(), alpha.address(),
                        com.nexusdb.distributed.StorageNode.State.DRAINING), ring.generation());
                var job = catalog.plan("", 100, generation).migrations().stream()
                        .filter(entry -> entry.source().equals("alpha")).findFirst().orElseThrow();
                targetId = job.target();
                started.remove(targetId).close();
                assertThrows(com.nexusdb.exception.StorageUnavailableException.class, () -> operations.run(job.id()));
                assertEquals("PENDING", catalog.migration(job.id()).state());
                assertEquals("alpha", catalog.locate(job.hash()).orElseThrow().node().id());
                var outageManifest = metadata.load(metadata.version(actor, object, byNode.get(targetId).id()).manifestId());
                assertThrows(com.nexusdb.exception.StorageUnavailableException.class,
                        () -> engine.writeVerified(outageManifest, java.io.OutputStream.nullOutputStream()));
                assertThrows(com.nexusdb.exception.StorageUnavailableException.class,
                        () -> engine.prepare(new java.io.ByteArrayInputStream(candidates.get(targetId)), "unavailable.bin"));
                assertEquals(expected, metadata.authoritativeHead(actor, object));

                started.put(targetId, startNode(targetId, fixture, ports.get(targetId), secret));
                var manifest = metadata.load(metadata.version(actor, object, chosenVersion).manifestId());
                try (var workers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                    var readers = java.util.stream.IntStream.range(0, 6).mapToObj(index -> workers.submit(() -> {
                        var output = new java.io.ByteArrayOutputStream();
                        engine.writeVerified(manifest, output);
                        assertArrayEquals(chosenBytes, output.toByteArray());
                        return true;
                    })).toList();
                    assertEquals("DONE", operations.run(job.id()).state());
                    for (var reader : readers) {
                        assertTrue(reader.get(15, TimeUnit.SECONDS));
                    }
                }
                assertEquals("DONE", operations.run(job.id()).state());
                assertEquals(targetId, catalog.locate(job.hash()).orElseThrow().node().id());
                assertTrue(operations.client.presentAndVerified(alpha, manifest.chunks().getFirst()));
            }
            try (var restarted = distributed(database, fixture.resolve("coordinator"), seeds, secret)) {
                var operations = restarted.getBean(ClusterOperations.class);
                assertEquals(generation, operations.catalog.topology().generation());
                assertEquals(targetId, operations.catalog.locate(Sha256.hash(chosenBytes)).orElseThrow().node().id());
                assertEquals(com.nexusdb.distributed.StorageNode.State.DRAINING,
                        operations.catalog.topology().nodes().get("alpha").state());
                var metadata = restarted.getBean(ServerMetadata.class);
                UUID owner = restarted.getBean(JdbcClient.class)
                        .sql("SELECT id FROM accounts WHERE username='dist-owner'").query(UUID.class).single();
                var historical = metadata.version(new Actor(owner, false), object, chosenVersion);
                var output = new java.io.ByteArrayOutputStream();
                restarted.getBean(com.nexusdb.application.LocalObjectEngine.class)
                        .writeVerified(metadata.load(historical.manifestId()), output);
                assertArrayEquals(chosenBytes, output.toByteArray());
            }
        } finally {
            started.values().forEach(com.nexusdb.distributed.StorageNodeServer::close);
        }
    }

    private static com.nexusdb.distributed.StorageNodeServer startNode(String name, Path fixture, int port, String token)
            throws IOException {
        return new com.nexusdb.distributed.StorageNodeServer(name, fixture.resolve(name),
                new java.net.InetSocketAddress("127.0.0.1", port), token, 4);
    }

    private org.springframework.context.ConfigurableApplicationContext distributed(String database, Path root,
                                                                                        String seeds, String secret) {
        String url = "jdbc:postgresql://" + DATABASE.getHost() + ":" + DATABASE.getMappedPort(5432) + "/" + database;
        return new SpringApplicationBuilder(NexusServer.class).profiles("server")
                .run("--server.port=0", "--spring.datasource.url=" + url,
                        "--spring.datasource.username=" + DATABASE.getUsername(),
                        "--spring.datasource.password=" + DATABASE.getPassword(),
                        "--spring.data.redis.host=" + redisHost(), "--spring.data.redis.port=" + REDIS.getMappedPort(6379),
                        "--spring.data.redis.connect-timeout=2s", "--spring.data.redis.timeout=750ms",
                        "--nexus.storage-root=" + root, "--nexus.jwt-key-base64=" + SIGNING_KEY,
                        "--nexus.cluster.enabled=true", "--nexus.cluster.nodes=" + seeds, "--nexus.cluster.secret=" + secret,
                        "--nexus.cluster.timeout-millis=1500", "--nexus.cluster.connect-millis=500",
                        "--nexus.cluster.replication-factor=1", "--nexus.cluster.write-quorum=1",
                        "--nexus.cluster.repair-enabled=false");
    }

    @Test
    void replicaFailureRepairAndMaintenanceCollectionPreserveHistory() throws Exception {
        String database = "m6_" + UUID.randomUUID().toString().replace("-", "");
        jdbc.sql("CREATE DATABASE " + database).update();
        Path fixture = Files.createTempDirectory(store, "replicated-");
        String secret = UUID.randomUUID().toString();
        var running = new java.util.HashMap<String, com.nexusdb.distributed.StorageNodeServer>();
        var ports = new java.util.TreeMap<String, Integer>();
        byte[] original = "replicated historical content".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String hash = Sha256.hash(original);
        byte[] later = "replicated newer content".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] orphan = {5, 18, 62, 100};
        String orphanHash = Sha256.hash(orphan);
        String orphanNode = "gamma";
        UUID owner = UUID.randomUUID();
        Actor actor = new Actor(owner, false);
        UUID object;
        UUID first;
        UUID second;
        String primary;
        String partner;
        UUID abandonedJob;
        try {
            for (String node : List.of("alpha", "beta", "gamma")) {
                var server = startNode(node, fixture, 0, secret);
                running.put(node, server);
                ports.put(node, server.port());
            }
            String seeds = ports.entrySet().stream().map(entry -> entry.getKey() + "=http://127.0.0.1:" + entry.getValue())
                    .collect(java.util.stream.Collectors.joining(","));
            try (var online = replicated(database, fixture, seeds, secret, false)) {
                var db = online.getBean(JdbcClient.class);
                var metadata = online.getBean(ServerMetadata.class);
                var placements = online.getBean(PlacementRepository.class);
                var objects = online.getBean(com.nexusdb.application.LocalObjectEngine.class);
                var operations = online.getBean(ClusterOperations.class);
                var jobs = online.getBean(RepairRepository.class);
                db.sql("INSERT INTO accounts(id,username,password_hash,role) VALUES(:id,'replica-owner',:hash,'USER')")
                        .param("id", owner).param("hash", "x".repeat(60)).update();
                object = metadata.create(actor, "replicated").id();
                var targets = placements.topology().route(hash, 2);
                String firstTarget = targets.getFirst().id();
                running.remove(firstTarget).close();
                assertThrows(com.nexusdb.exception.StorageUnavailableException.class,
                        () -> objects.prepare(new java.io.ByteArrayInputStream(original), "original.bin"));
                assertEquals(1, placements.replicas(hash).size());
                assertNull(metadata.authoritativeHead(actor, object));
                assertEquals(0, db.sql("SELECT count(*) FROM versions").query(Integer.class).single());

                var ref = new com.nexusdb.core.manifest.ChunkRef(hash, original.length);
                var incomplete = new com.nexusdb.core.manifest.FileManifest(UUID.randomUUID(), "no-ack.bin",
                        original.length, Instant.now(), List.of(ref), hash);
                assertThrows(org.springframework.dao.DataAccessException.class,
                        () -> metadata.publish(actor, object, null, incomplete, null));
                assertNull(metadata.authoritativeHead(actor, object));

                running.put(firstTarget, startNode(firstTarget, fixture, ports.get(firstTarget), secret));
                var manifest = objects.prepare(new java.io.ByteArrayInputStream(original), "original.bin");
                first = metadata.publish(actor, object, null, manifest, null).id();
                assertEquals(2, placements.replicas(hash).stream().map(r -> r.node().id()).distinct().count());
                primary = placements.locate(hash).orElseThrow().node().id();
                partner = targets.stream().map(com.nexusdb.distributed.StorageNode::id)
                        .filter(node -> !node.equals(primary)).findFirst().orElseThrow();

                running.remove(primary).close();
                assertContent(objects, manifest, original);
                assertTrue(placements.replicas(hash).stream().anyMatch(r -> r.node().id().equals(primary)
                        && r.state() == com.nexusdb.distributed.PlacementCatalog.ReplicaState.UNREACHABLE));
                running.remove(partner).close();
                assertThrows(com.nexusdb.exception.StorageUnavailableException.class,
                        () -> objects.writeVerified(manifest, java.io.OutputStream.nullOutputStream()));
                running.put(primary, startNode(primary, fixture, ports.get(primary), secret));
                running.put(partner, startNode(partner, fixture, ports.get(partner), secret));

                Path primaryPath = nodeChunk(fixture, primary, hash);
                var corrupt = original.clone();
                corrupt[0] ^= 1;
                Files.write(primaryPath, corrupt);
                for (var replica : placements.replicas(hash)) {
                    placements.observe(replica, com.nexusdb.distributed.PlacementCatalog.ReplicaState.READY);
                }
                assertContent(objects, manifest, original);
                assertTrue(placements.replicas(hash).stream().anyMatch(r -> r.node().id().equals(primary)
                        && r.state() == com.nexusdb.distributed.PlacementCatalog.ReplicaState.CORRUPT));
                jobs.enqueue(hash, primary, placements.topology().generation());
                var claimed = jobs.claim().orElseThrow();
                abandonedJob = claimed.id();
                assertTrue(jobs.claim().isEmpty());

                var client = operations.client;
                var orphanRef = new com.nexusdb.core.manifest.ChunkRef(orphanHash, orphan.length);
                client.put(placements.topology().nodes().get(orphanNode), orphanRef, orphan);
                Path staging = fixture.resolve(orphanNode).resolve("chunks").resolve(".pending-123456.tmp");
                Files.write(staging, new byte[]{1, 2, 3});
                var gc = online.getBean(GarbageCollector.class);
                try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                    var upload = executor.submit(() -> metadata.publish(actor, object, first,
                            objects.prepare(new java.io.ByteArrayInputStream(later), "later.bin"), null).id());
                    var report = gc.collect(true, 256);
                    assertTrue(report.dryRun());
                    assertEquals(0, report.reclaimedBytes());
                    assertTrue(Files.exists(nodeChunk(fixture, orphanNode, orphanHash)));
                    second = upload.get(15, TimeUnit.SECONDS);
                }
                assertThrows(ApiFailure.class, () -> gc.collect(false, 256));
            }

            try (var resumed = replicated(database, fixture, seeds, secret, false)) {
                var db = resumed.getBean(JdbcClient.class);
                var jobs = resumed.getBean(RepairRepository.class);
                var placements = resumed.getBean(PlacementRepository.class);
                var worker = resumed.getBean(ReplicaRepairWorker.class);
                db.sql("UPDATE replica_repairs SET lease_until=now()-interval '1 second' WHERE id=:id")
                        .param("id", abandonedJob).update();
                assertTrue(worker.tick() >= 1);
                assertEquals(hash, Sha256.hash(Files.readAllBytes(nodeChunk(fixture, primary, hash))));
                assertEquals("DONE", db.sql("SELECT state FROM replica_repairs WHERE id=:id")
                        .param("id", abandonedJob).query(String.class).single());
                assertEquals(2, db.sql("SELECT attempts FROM replica_repairs WHERE id=:id")
                        .param("id", abandonedJob).query(Integer.class).single());

                var before = placements.topology();
                var primaryNode = before.nodes().get(primary);
                long generation = placements.change(new com.nexusdb.distributed.StorageNode(primary,
                        primaryNode.address(), com.nexusdb.distributed.StorageNode.State.DRAINING), before.generation());
                var plan = placements.plan("", 100, generation).migrations().stream()
                        .filter(job -> job.hash().equals(hash)).findFirst().orElseThrow();
                try (var tasks = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                    var moved = tasks.submit(() -> resumed.getBean(ClusterOperations.class).run(plan.id()));
                    var repaired = tasks.submit(worker::tick);
                    assertEquals("DONE", moved.get(15, TimeUnit.SECONDS).state());
                    repaired.get(15, TimeUnit.SECONDS);
                }
                assertTrue(placements.replicas(hash).stream().filter(r ->
                        r.state() == com.nexusdb.distributed.PlacementCatalog.ReplicaState.READY).count() >= 2);
            }

            for (String node : ports.keySet()) {
                if (!node.equals(orphanNode)) {
                    running.remove(node).close();
                    running.put(node, maintenanceNode(fixture, node, ports.get(node), secret));
                }
            }
            try (var maintenance = replicated(database, fixture, seeds, secret, true)) {
                var db = maintenance.getBean(JdbcClient.class);
                var gc = maintenance.getBean(GarbageCollector.class);
                var sweep = maintenance.getBean(SweepCatalog.class);
                assertThrows(ApiFailure.class, () -> gc.collect(false, 256));
                var pending = sweep.eligible(256).stream().filter(i -> i.name().equals(orphanHash) && i.node().equals(orphanNode))
                        .findFirst().orElseThrow();
                assertTrue(sweep.delete(pending).failed());
                running.remove(orphanNode).close();
                running.put(orphanNode, maintenanceNode(fixture, orphanNode, ports.get(orphanNode), secret));

                var result = gc.collect(false, 256);
                assertTrue(result.reclaimedBytes() >= orphan.length + 3);
                assertEquals(0, result.failures());
                assertFalse(Files.exists(nodeChunk(fixture, orphanNode, orphanHash)));
                assertEquals(java.util.Set.of("FAILED", "DELETED"), new java.util.HashSet<>(db.sql(
                        "SELECT outcome FROM gc_audit WHERE item=:hash").param("hash", orphanHash).query(String.class).list()));
                var objects = maintenance.getBean(com.nexusdb.application.LocalObjectEngine.class);
                var metadata = maintenance.getBean(ServerMetadata.class);
                assertContent(objects, metadata.load(metadata.version(actor, object, first).manifestId()), original);
                assertContent(objects, metadata.load(metadata.version(actor, object, second).manifestId()), later);
                maintenance.getBean(PlacementRepository.class).endMaintenance();
            }
        } finally {
            running.values().forEach(com.nexusdb.distributed.StorageNodeServer::close);
        }
    }

    private static Path nodeChunk(Path root, String node, String hash) {
        return root.resolve(node).resolve("chunks").resolve(hash.substring(0, 2))
                .resolve(hash.substring(2, 4)).resolve(hash);
    }

    private static void assertContent(com.nexusdb.application.LocalObjectEngine objects,
                                      com.nexusdb.core.manifest.FileManifest manifest, byte[] expected) throws IOException {
        var output = new java.io.ByteArrayOutputStream();
        objects.writeVerified(manifest, output);
        assertEquals(Sha256.hash(expected), Sha256.hash(output.toByteArray()));
    }

    private static com.nexusdb.distributed.StorageNodeServer maintenanceNode(Path root, String node, int port, String token)
            throws IOException {
        return new com.nexusdb.distributed.StorageNodeServer(node, root.resolve(node),
                new java.net.InetSocketAddress("127.0.0.1", port), token, 4, true);
    }

    private org.springframework.context.ConfigurableApplicationContext replicated(String database, Path root,
                                                                                       String seeds, String secret,
                                                                                       boolean maintenance) {
        String url = "jdbc:postgresql://" + DATABASE.getHost() + ":" + DATABASE.getMappedPort(5432) + "/" + database;
        return new SpringApplicationBuilder(NexusServer.class).profiles("server")
                .run("--server.port=0", "--spring.datasource.url=" + url,
                        "--spring.datasource.username=" + DATABASE.getUsername(),
                        "--spring.datasource.password=" + DATABASE.getPassword(),
                        "--spring.data.redis.host=" + redisHost(), "--spring.data.redis.port=" + REDIS.getMappedPort(6379),
                        "--spring.data.redis.connect-timeout=2s", "--spring.data.redis.timeout=750ms",
                        "--nexus.storage-root=" + root.resolve("coordinator"), "--nexus.jwt-key-base64=" + SIGNING_KEY,
                        "--nexus.cluster.enabled=true", "--nexus.cluster.nodes=" + seeds, "--nexus.cluster.secret=" + secret,
                        "--nexus.cluster.timeout-millis=1500", "--nexus.cluster.connect-millis=500",
                        "--nexus.cluster.repair-enabled=false", "--nexus.cluster.repair-lease-seconds=120",
                        "--nexus.cluster.gc-grace-seconds=0", "--nexus.cluster.maintenance=" + maintenance);
    }

    private org.springframework.context.ConfigurableApplicationContext restart() {
        return new SpringApplicationBuilder(NexusServer.class).profiles("server")
                .run("--server.port=0", "--spring.datasource.url=" + DATABASE.getJdbcUrl(),
                        "--spring.datasource.username=" + DATABASE.getUsername(),
                        "--spring.datasource.password=" + DATABASE.getPassword(),
                        "--spring.data.redis.host=" + redisHost(),
                        "--spring.data.redis.connect-timeout=2s", "--spring.data.redis.timeout=750ms",
                        "--spring.data.redis.port=" + REDIS.getMappedPort(6379),
                        "--nexus.storage-root=" + store, "--nexus.jwt-key-base64=" + SIGNING_KEY);
    }

    private int race(User owner, UUID id, CountDownLatch start, byte[] data) throws Exception {
        start.await();
        return mvc.perform(uploadRequest(owner, id, "\"empty\"", data, null)).andReturn().getResponse().getStatus();
    }

    private record User(UUID id, String name, String bearer) {}

    private User user() throws Exception {
        String name = "user-" + UUID.randomUUID();
        var response = mvc.perform(post("/api/v1/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("username", name, "password", PASSWORD))))
                .andExpect(status().isCreated()).andReturn();
        return new User(id(response), name, login(name));
    }

    private String login(String name) throws Exception {
        return "Bearer " + json.readTree(mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("username", name, "password", PASSWORD))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray()).get("accessToken").asText();
    }

    private UUID create(User user, String name) throws Exception {
        return id(mvc.perform(post(BASE).header(HttpHeaders.AUTHORIZATION, user.bearer())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"" + name + "\"}"))
                .andExpect(status().isCreated()).andExpect(header().string(HttpHeaders.ETAG, "\"empty\"")).andReturn());
    }

    private UUID upload(User user, UUID object, String etag, byte[] body, String message) throws Exception {
        return id(mvc.perform(uploadRequest(user, object, etag, body, message)).andExpect(status().isCreated()).andReturn());
    }

    private static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder uploadRequest(
            User user, UUID object, String etag, byte[] body, String message) {
        var request = post(BASE + "/" + object + "/versions").header(HttpHeaders.AUTHORIZATION, user.bearer())
                .header(HttpHeaders.IF_MATCH, etag).contentType(MediaType.APPLICATION_OCTET_STREAM).content(body);
        return message == null ? request : request.header("X-Commit-Message", message);
    }

    private UUID id(MvcResult result) throws IOException {
        return UUID.fromString(json.readTree(result.getResponse().getContentAsByteArray()).get("id").asText());
    }

    private static String quote(UUID id) {
        return "\"" + id + "\"";
    }

    private static String key() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }
}
