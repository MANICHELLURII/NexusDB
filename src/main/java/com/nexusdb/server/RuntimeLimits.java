package com.nexusdb.server;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("nexus.runtime")
record RuntimeLimits(@Min(1) @Max(3600) int cacheTtlSeconds, @Min(64) @Max(65536) int cacheLocalKib,
                     @Min(1) @Max(256) int perUserTransfers, @Min(0) @Max(1024) int transferQueue,
                     @Min(1) @Max(60000) int transferWaitMillis,
                     @Min(1) @Max(100000) int authBurst, @Min(1) @Max(10000) int authPerSecond,
                     @Min(1) @Max(100000) int apiBurst, @Min(1) @Max(10000) int apiPerSecond,
                     @Min(1) @Max(10000) int outagePerSecond, @Min(0) @Max(86400) int scanGraceSeconds) {}
