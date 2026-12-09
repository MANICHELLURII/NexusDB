package com.nexusdb.server;

import com.nexusdb.core.hashing.Sha256;
import com.nexusdb.core.manifest.ChunkRef;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.FileVisitResult;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

@Component
@Endpoint(id = "reconciliation")
class ReconciliationEndpoint {
    private static final int MAX_DETAILS = 1_000;
    private static final Pattern CHUNK_NAME = Pattern.compile("[0-9a-f]{64}");
    private final ReconciliationCatalog catalog;
    private final Path root;
    private final RuntimeLimits limits;
    private final MeterRegistry meters;
    private final org.springframework.beans.factory.ObjectProvider<ClusterOperations> remote;
    private final org.springframework.beans.factory.ObjectProvider<RepairRepository> repairs;
    private final Semaphore active = new Semaphore(1);

    ReconciliationEndpoint(ReconciliationCatalog catalog, ServerSettings settings, RuntimeLimits limits,
                           MeterRegistry meters, org.springframework.beans.factory.ObjectProvider<ClusterOperations> remote, org.springframework.beans.factory.ObjectProvider<RepairRepository> repairs) {
        this.catalog = catalog;
        this.root = settings.storageRoot().toAbsolutePath();
        this.limits = limits;
        this.meters = meters;
        this.remote = remote;
        this.repairs = repairs;
    }

    enum Kind { ORPHAN_CHUNK, MISSING_CHUNK, CORRUPTED_CHUNK, INCONSISTENT_MANIFEST, STAGING_FILE,
        MISSING_PLACEMENT, UNAVAILABLE_NODE, INCOMPLETE_MIGRATION, RETAINED_COPY, MISSING_REPLICA, CORRUPT_REPLICA, FAILED_REPAIR, INCOMPLETE_REPAIR }
    enum State { CONFIRMED, CANDIDATE, POTENTIALLY_TRANSIENT }
    record Finding(Kind kind, State state, String item) {}
    record Report(Instant started, Instant completed, long referencedChunks, Map<String, Long> counts,
                  List<Finding> findings, boolean detailsTruncated) {}

    @ReadOperation
    public Report scan() throws IOException {
        if (!active.tryAcquire()) {
            throw new ApiFailure(HttpStatus.TOO_MANY_REQUESTS, "A reconciliation scan is already running");
        }
        Timer.Sample time = Timer.start(meters);
        try {
            Instant started = Instant.now();
            Instant cutoff = started.minusSeconds(limits.scanGraceSeconds());
            var snapshot = catalog.snapshot();
            var report = new Findings();
            var known = snapshot.referenced().stream().map(ChunkRef::hash).collect(Collectors.toSet());
            for (var id : snapshot.inconsistentManifests()) {
                report.add(Kind.INCONSISTENT_MANIFEST, State.CONFIRMED, id.toString());
            }
            var cluster = remote.getIfAvailable();
            if (cluster == null) {
                for (ChunkRef ref : snapshot.referenced()) {
                    inspectReferenced(ref, report);
                }
            } else {
                inspectCluster(cluster, snapshot, cutoff, report);
            }
            for (String directory : cluster == null ? List.of("chunks", "download-spool") : List.of("download-spool", "migration-spool")) {
                Path path = root.resolve(directory);
                if (Files.isDirectory(path, NOFOLLOW_LINKS)) {
                    Files.walkFileTree(path, new SimpleFileVisitor<>() {
                        @Override
                        public FileVisitResult visitFile(Path entry, BasicFileAttributes attrs) throws IOException {
                            if (attrs.isRegularFile()) {
                                inspectDisk(entry, known, cutoff, report);
                            }
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFileFailed(Path entry, IOException failure) throws IOException {
                            if (failure instanceof NoSuchFileException) {
                                return FileVisitResult.CONTINUE;
                            }
                            throw failure;
                        }
                    });
                }
            }
            return new Report(started, Instant.now(), known.size(), Map.copyOf(report.counts),
                    List.copyOf(report.details), report.total > MAX_DETAILS);
        } finally {
            active.release();
            time.stop(meters.timer("nexus.storage.reconciliation"));
        }
    }

    private void inspectCluster(ClusterOperations cluster, ReconciliationCatalog.Snapshot snapshot, Instant cutoff,
                                Findings report) throws IOException {
        var unreachable = new java.util.HashSet<String>();
        for (var node : cluster.catalog.topology().nodes().values()) {
            try {
                for (var entry : cluster.client.inventory(node)) {
                    if (entry.stagingUpdatedMillis() != null) {
                        report.add(Kind.STAGING_FILE, Instant.ofEpochMilli(entry.stagingUpdatedMillis()).isBefore(cutoff)
                                ? State.CANDIDATE : State.POTENTIALLY_TRANSIENT, node.id() + "/" + entry.name());
                    } else {
                        boolean referenced = catalog.nowReferenced(entry.name());
                        boolean recorded = cluster.catalog.replicas(entry.name()).stream()
                                .anyMatch(replica -> replica.node().id().equals(node.id()));
                        if (!referenced) {
                            report.add(Kind.ORPHAN_CHUNK, State.CANDIDATE, node.id() + "/" + entry.name());
                        } else if (!recorded) {
                            report.add(Kind.RETAINED_COPY, State.CANDIDATE, node.id() + "/" + entry.name());
                        }
                    }
                }
            } catch (com.nexusdb.exception.StorageUnavailableException e) {
                unreachable.add(node.id());
                report.add(Kind.UNAVAILABLE_NODE, State.POTENTIALLY_TRANSIENT, node.id());
            }
        }
        for (ChunkRef ref : snapshot.referenced()) {
            var locations = cluster.catalog.replicas(ref.hash());
            if (locations.isEmpty()) {
                report.add(Kind.MISSING_PLACEMENT, State.CONFIRMED, ref.hash());
            }
            for (var replica : locations) {
                if (unreachable.contains(replica.node().id())) {
                    continue;
                }
                String identity = replica.node().id() + "/" + ref.hash();
                try {
                    if (!cluster.client.presentAndVerified(replica.node(), ref)) {
                        report.add(Kind.MISSING_REPLICA, State.CONFIRMED, identity);
                    }
                } catch (com.nexusdb.exception.IntegrityException e) {
                    report.add(Kind.CORRUPT_REPLICA, State.CONFIRMED, identity);
                } catch (com.nexusdb.exception.StorageUnavailableException e) {
                    unreachable.add(replica.node().id());
                    report.add(Kind.UNAVAILABLE_NODE, State.POTENTIALLY_TRANSIENT, replica.node().id());
                }
            }
        }
        for (var job : repairs.getObject().report()) {
            if (job.state().equals("FAILED")) {
                report.add(Kind.FAILED_REPAIR, State.CONFIRMED, job.id().toString());
            } else if (job.state().equals("QUEUED") || job.state().equals("RUNNING")) {
                report.add(Kind.INCOMPLETE_REPAIR, State.CANDIDATE, job.id().toString());
            }
        }
        var pending = cluster.catalog.pending();
        pending.forEach(job -> report.add(Kind.INCOMPLETE_MIGRATION, State.CANDIDATE, job.id().toString()));
        long extra = cluster.catalog.pendingCount() - pending.size();
        if (extra > 0) {
            report.total += extra;
            report.counts.merge("INCOMPLETE_MIGRATION:CANDIDATE", extra, Long::sum);
        }
    }

    private void inspectReferenced(ChunkRef ref, Findings report) throws IOException {
        Path path = chunkPath(ref.hash());
        try {
            var before = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
            if (!before.isRegularFile()) {
                report.add(Kind.CORRUPTED_CHUNK, State.CONFIRMED, ref.hash());
                return;
            }
            boolean valid = before.size() == ref.size();
            if (valid) {
                try (var input = Files.newInputStream(path, NOFOLLOW_LINKS)) {
                    valid = Sha256.hash(input).equals(ref.hash());
                }
            }
            var after = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
            if (before.size() != after.size() || !before.lastModifiedTime().equals(after.lastModifiedTime())
                    || !Objects.equals(before.fileKey(), after.fileKey())) {
                report.add(Kind.CORRUPTED_CHUNK, State.POTENTIALLY_TRANSIENT, ref.hash());
            } else if (!valid) {
                report.add(Kind.CORRUPTED_CHUNK, State.CONFIRMED, ref.hash());
            }
        } catch (NoSuchFileException e) {
            // An existing committed reference cannot legitimately precede its chunk publication.
            report.add(Kind.MISSING_CHUNK, Files.notExists(path, NOFOLLOW_LINKS)
                    ? State.CONFIRMED : State.POTENTIALLY_TRANSIENT, ref.hash());
        }
    }

    private void inspectDisk(Path entry, java.util.Set<String> known, Instant cutoff, Findings report) throws IOException {
        String filename = entry.getFileName().toString();
        boolean staging = filename.endsWith(".tmp") && (filename.startsWith(".pending-") || filename.startsWith("download-"));
        boolean orphan = !staging && CHUNK_NAME.matcher(filename).matches() && entry.equals(chunkPath(filename))
                && !known.contains(filename) && !catalog.nowReferenced(filename);
        if (staging || orphan) {
            try {
                var written = Files.getLastModifiedTime(entry, NOFOLLOW_LINKS).toInstant();
                report.add(staging ? Kind.STAGING_FILE : Kind.ORPHAN_CHUNK,
                        written.isBefore(cutoff) ? State.CANDIDATE : State.POTENTIALLY_TRANSIENT,
                        root.relativize(entry).toString().replace('\\', '/'));
            } catch (NoSuchFileException ignored) {
                // The active publisher removed the temporary entry or completed cleanup.
            }
        }
    }

    private Path chunkPath(String hash) {
        return root.resolve("chunks").resolve(hash.substring(0, 2)).resolve(hash.substring(2, 4)).resolve(hash);
    }

    private static final class Findings {
        private final Map<String, Long> counts = new LinkedHashMap<>();
        private final List<Finding> details = new ArrayList<>();
        private long total;

        void add(Kind kind, State state, String item) {
            counts.merge(kind.name() + ":" + state.name(), 1L, Long::sum);
            total++;
            if (details.size() < MAX_DETAILS) {
                details.add(new Finding(kind, state, item));
            }
        }
    }
}
