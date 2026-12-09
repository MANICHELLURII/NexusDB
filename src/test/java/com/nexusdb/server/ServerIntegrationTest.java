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
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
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
import org.testcontainers.containers.PostgreSQLContainer;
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
    static final PostgreSQLContainer<?> DATABASE = new PostgreSQLContainer<>("postgres:16-alpine");
    @TempDir static Path store;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcClient jdbc;
    @Autowired JwtEncoder tokens;

    @DynamicPropertySource
    static void configuration(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", DATABASE::getJdbcUrl);
        registry.add("spring.datasource.username", DATABASE::getUsername);
        registry.add("spring.datasource.password", DATABASE::getPassword);
        registry.add("nexus.storage-root", () -> store.toString());
        registry.add("nexus.max-upload-bytes", () -> LIMIT);
        registry.add("nexus.jwt-key-base64", () -> SIGNING_KEY);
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
        assertEquals(1, jdbc.sql("SELECT count(*) FROM flyway_schema_history WHERE success").query(Integer.class).single());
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
                        .issuedAt(expired.minusSeconds(10)).expiresAt(expired).claim("role", "USER").build())).getTokenValue();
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
    void ownerIsolationAndAdminRole() throws Exception {
        var owner = user();
        var guest = user();
        UUID object = create(owner, "private");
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
        mvc.perform(get(BASE + "/" + object).header(HttpHeaders.AUTHORIZATION, login(guest.name())))
                .andExpect(status().isOk());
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

    private org.springframework.context.ConfigurableApplicationContext restart() {
        return new SpringApplicationBuilder(NexusServer.class).profiles("server")
                .run("--server.port=0", "--spring.datasource.url=" + DATABASE.getJdbcUrl(),
                        "--spring.datasource.username=" + DATABASE.getUsername(),
                        "--spring.datasource.password=" + DATABASE.getPassword(),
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
