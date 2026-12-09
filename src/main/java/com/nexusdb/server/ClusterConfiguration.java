package com.nexusdb.server;

import com.nexusdb.distributed.NodeClient;
import com.nexusdb.distributed.RemoteChunkStore;
import java.time.Duration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "nexus.cluster.enabled", havingValue = "true")
class ClusterConfiguration {
    @Bean(destroyMethod = "close")
    NodeClient nodeClient(ClusterSettings settings) {
        return new NodeClient(settings.secret(), Duration.ofMillis(settings.connectMillis()),
                Duration.ofMillis(settings.timeoutMillis()), settings.attempts(), settings.maxRequests());
    }

    @Bean
    RemoteChunkStore remoteChunkStore(PlacementRepository catalog, NodeClient client, ClusterSettings settings,
                                     StoreNamespace namespace) {
        catalog.initialize(settings);
        return new RemoteChunkStore(catalog, client);
    }
}
