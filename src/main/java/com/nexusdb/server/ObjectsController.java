package com.nexusdb.server;

import com.nexusdb.application.LocalObjectEngine;
import com.nexusdb.core.manifest.FileManifest;
import com.nexusdb.core.version.VersionDiff;
import com.nexusdb.distributed.RemoteChunkStore;
import org.springframework.beans.factory.ObjectProvider;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/objects")
@SecurityRequirement(name = "bearer")
class ObjectsController {
    private final ServerMetadata metadata;
    private final LocalObjectEngine payload;
    private final ServerSettings settings;
    private final TransferLimits transfers;
    private final ObjectProvider<RemoteChunkStore> remote;
    private final io.micrometer.core.instrument.Counter uploadBytes;
    private final io.micrometer.core.instrument.Counter downloadBytes;

    ObjectsController(ServerMetadata metadata, LocalObjectEngine payload, ServerSettings settings,
                      TransferLimits transfers, ObjectProvider<RemoteChunkStore> remote,
                      io.micrometer.core.instrument.MeterRegistry meters) {
        this.metadata = metadata;
        this.payload = payload;
        this.settings = settings;
        this.transfers = transfers;
        this.remote = remote;
        uploadBytes = meters.counter("nexus.transfer.payload.bytes", "direction", "upload");
        downloadBytes = meters.counter("nexus.transfer.payload.bytes", "direction", "download");
    }

    record CreateObject(@NotNull @Pattern(regexp = "[a-z0-9][a-z0-9_-]{0,63}") String name) {}
    record Rollback(@NotNull UUID versionId, @Size(max = 4096) String message) {}
    record DiffEntry(int index, VersionDiff.Kind kind) {}
    record Diff(long added, long removed, long reused, long changed, List<DiffEntry> positions) {}

    @PostMapping
    ResponseEntity<ServerMetadata.ObjectInfo> create(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody CreateObject request) {
        var result = metadata.create(Actor.from(jwt), request.name());
        return ResponseEntity.created(URI.create("/api/v1/objects/" + result.id())).eTag(tag(null)).body(result);
    }

    @GetMapping
    ServerMetadata.Page<ServerMetadata.ObjectInfo> list(@AuthenticationPrincipal Jwt jwt,
            @RequestParam(defaultValue = "0") @Min(0) @Max(1_000_000) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size,
            @RequestParam(defaultValue = "") @Pattern(regexp = "[a-z0-9_-]{0,64}") String q) {
        return metadata.objects(Actor.from(jwt), page, size, q);
    }

    @GetMapping("/{id}")
    ResponseEntity<ServerMetadata.ObjectInfo> get(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        var found = metadata.object(Actor.from(jwt), id);
        return ResponseEntity.ok().eTag(tag(found.headVersionId())).body(found);
    }

    @PostMapping(path = "/{id}/versions", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    @Operation(requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
            content = @Content(mediaType = MediaType.APPLICATION_OCTET_STREAM_VALUE,
                    schema = @Schema(type = "string", format = "binary"))))
    ResponseEntity<ServerMetadata.VersionInfo> upload(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            @RequestHeader(value = "X-Filename", defaultValue = "content.bin") String filename,
            @RequestHeader(value = "X-Commit-Message", required = false) @Size(max = 4096) String message,
            HttpServletRequest request) throws IOException {
        Actor actor = Actor.from(jwt);
        UUID expected = precondition(actor, id, ifMatch);
        validateFilename(filename);
        if (request.getContentLengthLong() > settings.maxUploadBytes()) {
            throw UploadLimit.tooLarge();
        }
        FileManifest manifest;
        try (var slot = transfers.enter(actor.id(), "upload");
             var input = new UploadLimit(request.getInputStream(), settings.maxUploadBytes())) {
            manifest = payload.prepare(input, filename);
        }
        var published = metadata.publish(actor, id, expected, manifest, message);
        uploadBytes.increment(manifest.size());
        return versionCreated(id, published);
    }

    @GetMapping("/{id}/versions")
    ServerMetadata.Page<ServerMetadata.VersionInfo> history(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id,
            @RequestParam(defaultValue = "0") @Min(0) @Max(1_000_000) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return metadata.history(Actor.from(jwt), id, page, size);
    }

    @GetMapping(value = "/{id}/versions/{versionId}/content", produces = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    void download(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @PathVariable UUID versionId,
                  HttpServletResponse response) throws IOException {
        var actor = Actor.from(jwt);
        var version = metadata.version(actor, id, versionId);
        var manifest = metadata.load(version.manifestId());
        try (var slot = transfers.enter(actor.id(), "download")) {
            verifiedDownload(response, versionId, manifest);
        }
    }

    private void verifiedDownload(HttpServletResponse response, UUID versionId, FileManifest manifest) throws IOException {
        // Verify before committing a success response, without buffering the file on the heap.
        var spool = Files.createDirectories(settings.storageRoot().resolve("download-spool"));
        var temporary = Files.createTempFile(spool, "download-", ".tmp");
        try {
            try (var output = Files.newOutputStream(temporary)) {
                payload.writeVerified(manifest, output);
            }
            response.setContentType(MediaType.APPLICATION_OCTET_STREAM_VALUE);
            response.setContentLengthLong(manifest.size());
            response.setHeader(HttpHeaders.ETAG, tag(versionId));
            response.setHeader(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                    .filename(manifest.filename(), StandardCharsets.UTF_8).build().toString());
            downloadBytes.increment(Files.copy(temporary, response.getOutputStream()));
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    @PostMapping("/{id}/rollback")
    ResponseEntity<ServerMetadata.VersionInfo> rollback(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            @Valid @RequestBody Rollback request) throws IOException {
        Actor actor = Actor.from(jwt);
        UUID expected = precondition(actor, id, ifMatch);
        var distributed = remote.getIfAvailable();
        if (distributed != null) {
            try (var slot = transfers.enter(actor.id(), "rollback")) {
                var target = metadata.version(actor, id, request.versionId());
                for (var chunk : metadata.load(target.manifestId()).chunks().stream().distinct().toList()) {
                    distributed.verify(chunk);
                }
            }
        }
        return versionCreated(id, metadata.rollback(actor, id, expected, request.versionId(), request.message()));
    }

    @GetMapping("/{id}/diff")
    Diff diff(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @RequestParam UUID before,
              @RequestParam UUID after) throws IOException {
        Actor actor = Actor.from(jwt);
        var oldVersion = metadata.version(actor, id, before);
        var newVersion = metadata.version(actor, id, after);
        var diff = VersionDiff.compare(metadata.load(oldVersion.manifestId()), metadata.load(newVersion.manifestId()));
        return new Diff(diff.count(VersionDiff.Kind.ADDED), diff.count(VersionDiff.Kind.REMOVED),
                diff.count(VersionDiff.Kind.REUSED), diff.count(VersionDiff.Kind.CHANGED),
                diff.entries().stream().map(entry -> new DiffEntry(entry.index(), entry.kind())).toList());
    }

    private UUID precondition(Actor actor, UUID id, String ifMatch) {
        UUID actual = metadata.authoritativeHead(actor, id);
        if (ifMatch == null) {
            throw new ApiFailure(HttpStatus.PRECONDITION_REQUIRED, "Supply If-Match with the current object ETag");
        }
        if (!Objects.equals(tag(actual), ifMatch.trim())) {
            throw ApiFailure.stale();
        }
        return actual;
    }

    private static ResponseEntity<ServerMetadata.VersionInfo> versionCreated(UUID id, ServerMetadata.VersionInfo version) {
        return ResponseEntity.created(URI.create("/api/v1/objects/" + id + "/versions/" + version.id() + "/content"))
                .eTag(tag(version.id())).body(version);
    }

    private static String tag(UUID head) {
        return "\"" + (head == null ? "empty" : head.toString()) + "\"";
    }

    private static void validateFilename(String filename) {
        if (filename.isBlank() || filename.length() > 255 || filename.equals(".") || filename.equals("..")
                || filename.contains("/") || filename.contains("\\") || filename.chars().anyMatch(Character::isISOControl)) {
            throw new ApiFailure(HttpStatus.BAD_REQUEST, "Invalid filename");
        }
    }
}
