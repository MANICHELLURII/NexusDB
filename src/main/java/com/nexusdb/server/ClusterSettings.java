package com.nexusdb.server;

import com.nexusdb.distributed.StorageNode;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.net.URI;
import java.util.Arrays;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("nexus.cluster")
record ClusterSettings(boolean enabled, String nodes, String secret, @Min(1) @Max(4096) int virtualNodes,
                       @Min(1) @Max(5) int attempts, @Min(2) @Max(256) int maxRequests,
                       @Min(100) @Max(60000) int timeoutMillis,
                       @Min(100) @Max(30000) int connectMillis) {
    List<StorageNode> seeds() {
        if (nodes == null || nodes.isBlank()) {
            return List.of();
        }
        return Arrays.stream(nodes.split(",")).map(String::trim).map(entry -> {
            String[] parts = entry.split("=", 2);
            if (parts.length != 2) {
                throw new IllegalArgumentException("Use id=http://host:port for each storage node");
            }
            return new StorageNode(parts[0], URI.create(parts[1]), StorageNode.State.ACTIVE);
        }).toList();
    }

    @Override
    public String toString() {
        return "ClusterSettings[enabled=" + enabled + ", virtualNodes=" + virtualNodes + "]";
    }
}
