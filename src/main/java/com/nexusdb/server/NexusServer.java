package com.nexusdb.server;

import com.nexusdb.application.LocalObjectEngine;
import com.nexusdb.core.chunking.FixedSizeChunker;
import com.nexusdb.core.manifest.ManifestStore;
import com.nexusdb.distributed.RemoteChunkStore;
import org.springframework.beans.factory.ObjectProvider;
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
@EnableConfigurationProperties({ServerSettings.class, RuntimeLimits.class, ClusterSettings.class})
@SecurityScheme(name = "bearer", type = SecuritySchemeType.HTTP, scheme = "bearer", bearerFormat = "JWT")
public class NexusServer {
    @Bean
    @DependsOnDatabaseInitialization
    StoreNamespace storeNamespace(ServerSettings settings, JdbcClient jdbc, ClusterSettings cluster) throws IOException {
        String requested = cluster.enabled() ? "REMOTE" : "LOCAL";
        jdbc.sql("""
                UPDATE store_identity SET payload_mode = CASE WHEN EXISTS (SELECT 1 FROM chunks) THEN 'LOCAL' ELSE :mode END
                WHERE singleton AND payload_mode IS NULL
                """).param("mode", requested).update();
        if (!requested.equals(jdbc.sql("SELECT payload_mode FROM store_identity WHERE singleton").query(String.class).single())) {
            throw new IOException("The database is already bound to another payload mode");
        }
        UUID identity =  jdbc.sql("SELECT id FROM store_identity WHERE singleton").query(UUID.class).single();
        StoreAuthority.server(settings.storageRoot().toAbsolutePath(), identity);
        return new StoreNamespace("nexus:" + identity + ":");
    }

    @Bean
    LocalObjectEngine payloadEngine(ServerSettings settings, ManifestStore manifests, StoreNamespace namespace, ObjectProvider<RemoteChunkStore> remote) {
        var distributed = remote.getIfAvailable();
        var chunks = distributed != null ? distributed : new LocalChunkStore(settings.storageRoot());
        return new LocalObjectEngine(chunks, manifests,
                new FixedSizeChunker(FixedSizeChunker.DEFAULT_CHUNK_SIZE));
    }
}
