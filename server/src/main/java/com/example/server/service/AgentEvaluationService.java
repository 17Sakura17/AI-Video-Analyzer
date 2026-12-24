package com.example.server.service;

import com.example.server.dto.AgentFeedback;
import com.example.server.dto.SourceEvidence;
import com.example.server.source.ApprovedSources;
import com.example.server.dto.AgentState;
import com.example.server.dto.AnalysisScope;
import com.example.server.dto.AnalysisResult;
import com.example.server.dto.VideoContext;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class AgentEvaluationService {

    private final AgentCheckpointService checkpointService;
    private final EvidenceVerificationService evidenceVerificationService;

    private final ApprovedSources approved;

    public AgentEvaluationService(AgentCheckpointService checkpointService,
                                  EvidenceVerificationService evidenceVerificationService, ApprovedSources approved) {
        this.approved = approved;
        this.checkpointService = checkpointService;
        this.evidenceVerificationService = evidenceVerificationService;
    }

    public Map<String, Object> evaluate(Long mediaId, String goal) {
        return evaluate(mediaId, goal, AnalysisScope.HISTORY);
    }

    public Map<String, Object> evaluate(Long mediaId, String goal, AnalysisScope scope) {
        AnalysisScope resolvedScope = scope == null ? AnalysisScope.HISTORY : scope;
        VideoContext context = checkpointService.loadContext(mediaId);
        AgentState state = checkpointService.loadResult(mediaId, goal, resolvedScope);
        if (state == null) state = checkpointService.loadCriticState(mediaId, goal, resolvedScope);

        if (context != null && state != null && state.plan() != null && !state.plan().snapshot().isEmpty()) {
            SourcePlan plan = new SourcePlan(java.util.Set.copyOf(state.plan().sources()), false);
            var snapshot = approved.read(mediaId, plan);
            if (!state.plan().snapshot().equals(snapshot.version())) throw new IllegalStateException("来源快照失效");
            List<SourceEvidence> evidence = new java.util.ArrayList<>(snapshot.items());
            for (var segment : context.segments()) {
                for (var type : plan.sources()) {
                    if (type.timed()) evidence.add(SourceEvidence.video(mediaId, type, segment));
                }
            }
            context = new VideoContext(context.source(), goal, List.of(), evidence, snapshot.version());
        }

        List<AgentFeedback> feedback = checkpointService.loadFeedback(mediaId).stream()
                .filter(item -> goal.equals(item.goal()) || goal.equals(item.correctedGoal()))
                .filter(item -> java.util.Objects.equals(item.taskId(), resolvedScope.taskId()))
                .toList();

        Map<String, Object> metrics = new LinkedHashMap<>(evaluate(context, state));
        metrics.put("userAcceptanceRate", userAcceptanceRate(feedback));
        metrics.put("feedbackSamples", feedback.size());
        return metrics;
    }

    public Map<String, Object> evaluate(VideoContext context, AgentState state) {
        AnalysisResult result = state == null ? null : state.result();
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("structuredValid", structuredValid(result));
        metrics.put("timestampCoverageRate", timestampCoverageRate(context, result));
        metrics.put("evidenceSupportRate", evidenceSupportRate(context, result));
        metrics.put("claimEvidenceSupportRate", claimEvidenceSupportRate(context, result));
        metrics.put("criticPassed", state != null && state.critique() != null && state.critique().passed());
        return metrics;
    }

    private boolean structuredValid(AnalysisResult result) {
        return result != null
                && result.title() != null && !result.title().isBlank()
                && result.conclusions() != null && !result.conclusions().isEmpty()
                && result.evidence() != null && !result.evidence().isEmpty();
    }

    private double evidenceSupportRate(VideoContext context, AnalysisResult result) {
        if (context == null || result == null || result.evidence() == null || result.evidence().isEmpty()) return 0;
        long supported = result.evidence().stream()
                .filter(evidence -> evidenceVerificationService.supported(context, evidence))
                .count();
        return (double) supported / result.evidence().size();
    }

    private double timestampCoverageRate(VideoContext context, AnalysisResult result) {
        if (context == null || result == null || result.evidence().isEmpty()) return 0;
        var timed = result.evidence().stream().filter(e -> e.timestampMs() != null).toList();
        if (timed.isEmpty()) return 0;
        long covered = timed.stream()
                .filter(evidence -> evidenceVerificationService.timestampCovered(context, evidence))
                .count();
        return (double) covered / timed.size();
    }

    private double claimEvidenceSupportRate(VideoContext context, AnalysisResult result) {
        if (context == null || result == null || result.conclusions().isEmpty()) return 0;
        long supported = result.conclusions().stream()
                .filter(claim -> result.evidence().stream().anyMatch(
                        evidence -> evidenceVerificationService.supportsClaim(context, claim, evidence)))
                .count();
        return (double) supported / result.conclusions().size();
    }

    private double userAcceptanceRate(List<AgentFeedback> feedback) {
        List<AgentFeedback> rated = feedback.stream().filter(item -> item.rating() != null).toList();
        if (rated.isEmpty()) return 0;
        long accepted = rated.stream().filter(item -> item.rating() > 0).count();
        return (double) accepted / rated.size();
    }
}
