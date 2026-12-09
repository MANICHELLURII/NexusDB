package com.nexusdb.server;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("nexus")
public record ServerSettings(@NotNull Path storageRoot,
                             @Min(1) @Max(274877906944L) long maxUploadBytes,
                             @Min(1) @Max(256) int maxConcurrentTransfers, @NotBlank String jwtKeyBase64, @NotNull Duration tokenTtl) {
    @Override
    public String toString() {
        return "ServerSettings[storageRoot=" + storageRoot + ", maxUploadBytes=" + maxUploadBytes
                + ", maxConcurrentTransfers=" + maxConcurrentTransfers + ", tokenTtl=" + tokenTtl + "]";
    }
}
