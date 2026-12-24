package com.example.server.dto;

import com.example.server.service.SourcePlan;
import java.util.Set;

public record RouteDecision(Strategy strategy, Set<SourceType> sources) {
    public enum Strategy { STUFF, PEC, MAP_REDUCE }

    public RouteDecision {
        if (strategy == null || sources == null || sources.isEmpty()) throw new IllegalArgumentException("路由无效");
        sources = Set.copyOf(sources);
    }

    public SourcePlan plan() {
        return new SourcePlan(sources, sources.contains(SourceType.COMMENT)
                && sources.stream().noneMatch(SourceType::timed));
    }
}
