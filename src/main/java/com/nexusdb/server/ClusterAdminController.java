package com.nexusdb.server;

import com.nexusdb.core.hashing.Sha256;
import com.nexusdb.distributed.StorageNode;
import io.swagger.v3.oas.annotations.Hidden;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.io.IOException;
import java.net.URI;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

@Hidden
@RestController
@RequestMapping("/internal/admin/storage")
@ConditionalOnProperty(name = "nexus.cluster.enabled", havingValue = "true")
class ClusterAdminController {
    private final ClusterOperations operations;
    private final RepairRepository repairs;
    private final ReplicaRepairWorker worker;
    private final GarbageCollector garbage;
    private final ClusterSettings settings;

    ClusterAdminController(ClusterOperations operations, RepairRepository repairs, ReplicaRepairWorker worker,
                           GarbageCollector garbage, ClusterSettings settings) {
        this.repairs = repairs;
        this.worker = worker;
        this.garbage = garbage;
        this.settings = settings;
        this.operations = operations;
    }

    record NodeChange(@NotNull URI address, @NotNull StorageNode.State state, @Min(1) long generation) {}

    @GetMapping("/topology")
    ClusterOperations.TopologyView topology() {
        return operations.view();
    }

    @PutMapping("/nodes/{id}")
    Map<String, Long> change(@PathVariable String id, @Valid @RequestBody NodeChange request) {
        long applied = operations.catalog.change(new StorageNode(id, request.address(), request.state()), request.generation());
        return Map.of("generation", applied);
    }

    @DeleteMapping("/nodes/{id}")
    Map<String, Long> remove(@PathVariable String id, @RequestParam @Min(1) long generation) {
        return Map.of("generation", operations.catalog.remove(id, generation));
    }

    @PostMapping("/migrations/plan")
    PlacementRepository.Plan plan(@RequestParam @Min(1) long generation,
                                  @RequestParam(defaultValue = "") String after,
                                  @RequestParam(defaultValue = "100") @Min(1) @Max(1000) int limit) {
        if (!after.isEmpty()) {
            Sha256.requireId(after);
        }
        return operations.catalog.plan(after, limit, generation);
    }

    @GetMapping("/migrations/{id}")
    PlacementRepository.Migration migration(@PathVariable UUID id) {
        return operations.catalog.migration(id);
    }

    @PostMapping("/migrations/{id}")
    PlacementRepository.Migration run(@PathVariable UUID id) throws IOException {
        return operations.run(id);
    }

    @GetMapping("/replicas/{hash}")
    java.util.List<com.nexusdb.distributed.PlacementCatalog.Replica> replicas(@PathVariable String hash) {
        return operations.catalog.replicas(Sha256.requireId(hash));
    }

    @GetMapping("/repairs")
    java.util.List<RepairRepository.Job> repairs() {
        return repairs.report();
    }

    @PostMapping("/repairs/run")
    Map<String, Integer> repairPass() {
        operations.catalog.requireOnline();
        return Map.of("completed", worker.tick());
    }

    @PostMapping("/repairs/{id}/retry")
    Map<String, Boolean> retry(@PathVariable UUID id) {
        return Map.of("queued", repairs.retryFailed(id));
    }

    @PostMapping("/gc")
    GarbageCollector.Report collect(@RequestParam(defaultValue = "true") boolean dryRun,
                                    @RequestParam(defaultValue = "256") @Min(1) @Max(1000) int limit) throws IOException {
        return garbage.collect(dryRun, limit);
    }

    @PostMapping("/maintenance/end")
    Map<String, Boolean> endMaintenance() {
        if (!settings.maintenance()) {
            throw new ApiFailure(org.springframework.http.HttpStatus.CONFLICT, "Use a maintenance coordinator");
        }
        operations.catalog.endMaintenance();
        return Map.of("maintenance", false);
    }
}
