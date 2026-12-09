package com.nexusdb.server;

import com.nexusdb.application.LocalObjectEngine;
import com.nexusdb.core.chunking.FixedSizeChunker;
import com.nexusdb.core.manifest.ManifestStore;
import com.nexusdb.infrastructure.LocalChunkStore;
import com.nexusdb.infrastructure.StoreAuthority;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import java.io.IOException;
import java.util.UUID;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;

@SpringBootApplication
@EnableConfigurationProperties({ServerSettings.class, RuntimeLimits.class})
@SecurityScheme(name = "bearer", type = SecuritySchemeType.HTTP, scheme = "bearer", bearerFormat = "JWT")
public class NexusServer {
    @Bean
    @DependsOnDatabaseInitialization
    StoreNamespace storeNamespace(ServerSettings settings, JdbcClient jdbc) throws IOException {
        UUID identity = jdbc.sql("SELECT id FROM store_identity WHERE singleton").query(UUID.class).single();
        StoreAuthority.server(settings.storageRoot().toAbsolutePath(), identity);
        return new StoreNamespace("nexus:" + identity + ":");
    }

    @Bean
    LocalObjectEngine payloadEngine(ServerSettings settings, ManifestStore manifests, StoreNamespace namespace) {
        return new LocalObjectEngine(new LocalChunkStore(settings.storageRoot()), manifests,
                new FixedSizeChunker(FixedSizeChunker.DEFAULT_CHUNK_SIZE));
    }
}
