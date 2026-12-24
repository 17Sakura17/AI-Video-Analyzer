package com.example.server.dto;

import com.example.server.service.SourcePlan;

/** Immutable checkpoint namespace. Only the server may construct a task scope. */
public record AnalysisScope(String key, String taskId, RouteDecision route, int attempt) {
    public AnalysisScope(String key, String taskId, RouteDecision route) {
        this(key, taskId, route, 0);
    }

    public static final AnalysisScope HISTORY = new AnalysisScope("", null, null);

    public SourcePlan sources(String goal) {
        return route == null ? SourcePlan.fallback(goal) : route.plan();
    }

    public boolean stuff() {
        return route != null && route.strategy() == RouteDecision.Strategy.STUFF;
    }
}
