package com.nexusdb.server;

import com.nexusdb.infrastructure.VolumeLease;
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

    @Bean(destroyMethod = "close")
    VolumeLease coordinatorVolumeLease(ServerSettings settings, StoreNamespace namespace) throws java.io.IOException {
        return new VolumeLease(settings.storageRoot().toAbsolutePath(), ".coordinator-lock");
    }

    @Bean(destroyMethod = "close")
    RemoteChunkStore remoteChunkStore(PlacementRepository catalog, NodeClient client, ClusterSettings settings,
                                     VolumeLease lease) {
        catalog.initialize(settings);
        return new RemoteChunkStore(catalog, client, settings.replicationFactor(), settings.writeQuorum(), settings.writeWorkers());
    }

    @Bean
    org.springframework.web.servlet.config.annotation.WebMvcConfigurer maintenanceAdmission(
            PlacementRepository catalog, ClusterSettings settings) {
        return new org.springframework.web.servlet.config.annotation.WebMvcConfigurer() {
            @Override
            public void addInterceptors(org.springframework.web.servlet.config.annotation.InterceptorRegistry registry) {
                registry.addInterceptor(new org.springframework.web.servlet.HandlerInterceptor() {
                    @Override
                    public boolean preHandle(jakarta.servlet.http.HttpServletRequest request,
                                             jakarta.servlet.http.HttpServletResponse response, Object handler)
                            throws com.nexusdb.exception.StorageUnavailableException {
                        if (settings.maintenance() || catalog.inMaintenance()) {
                            throw new com.nexusdb.exception.StorageUnavailableException("Storage maintenance is active");
                        }
                        return true;
                    }
                }).addPathPatterns("/api/v1/objects", "/api/v1/objects/**");
            }
        };
    }
}
