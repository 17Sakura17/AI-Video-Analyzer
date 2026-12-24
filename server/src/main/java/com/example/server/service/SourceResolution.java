package com.example.server.service;

import com.example.server.dto.SourceType;
import com.example.server.source.ApprovedSources;

import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Result of checking which requested sources actually have usable evidence.
 * The requested set is kept for the final "数据来源说明"; the available set drives
 * Planner, Executor and Critic so unavailable sources are never treated as mandatory.
 */
public record SourceResolution(
        SourcePlan requested,
        Set<SourceType> available,
        Map<SourceType, String> unavailableReasons,
        ApprovedSources.Snapshot snapshot
) {
    public SourceResolution {
        if (requested == null) throw new IllegalArgumentException("requested source plan is required");
        Set<SourceType> copy = EnumSet.noneOf(SourceType.class);
        if (available != null) copy.addAll(available);
        available = Collections.unmodifiableSet(copy);
        Map<SourceType, String> reasons = new EnumMap<>(SourceType.class);
        if (unavailableReasons != null) reasons.putAll(unavailableReasons);
        unavailableReasons = Collections.unmodifiableMap(reasons);
        snapshot = snapshot == null ? new ApprovedSources.Snapshot("", List.of()) : snapshot;
    }

    public String snapshotVersion() {
        return snapshot.version();
    }

    public boolean hasAvailable() {
        return !available.isEmpty();
    }

    public SourcePlan availablePlan() {
        if (available.isEmpty()) throw new IllegalStateException("没有可用的有效证据来源");
        return new SourcePlan(available, requested.audienceFirst());
    }
}
