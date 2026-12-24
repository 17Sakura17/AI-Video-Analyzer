package com.example.server.service;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("chunk")
public record ChunkSettings(Strategy strategy, long windowMs, long minMs, long targetMs,
                            long maxMs, long fixedMs, double threshold, double countFactor,
                            long durationLimitMs, long timeoutMs, int batchSize, int dimensions) {
    public enum Strategy { FIXED, SEMANTIC }

    public ChunkSettings {
        // Upstream evidence is indivisible at one minute resolution.
        if (strategy == null || windowMs < 60_000 || windowMs % 60_000 != 0
                || minMs < windowMs || targetMs < minMs || maxMs < targetMs
                || minMs % windowMs != 0 || targetMs % windowMs != 0 || maxMs % windowMs != 0
                || fixedMs < 60_000 || fixedMs % 60_000 != 0
                || !(threshold >= -1 && threshold <= 1) || !Double.isFinite(countFactor) || countFactor <= 0
                || durationLimitMs <= 0 || timeoutMs <= 0 || batchSize <= 0 || dimensions <= 0)
            throw new IllegalArgumentException("Invalid chunk settings");
    }
}
