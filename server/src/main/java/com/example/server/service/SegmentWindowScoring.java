package com.example.server.service;

import com.example.server.dto.VideoChunk;
import com.example.server.dto.VideoContext.VideoSegment;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Read-only W30 feature for stage two. A missing score is distinct from a valid cosine of zero. */
@Component
final class SegmentWindowScoring {
    private final AgentCheckpointService checkpoints;
    private final ChunkSettings settings;
    private final String versionPrefix;
    private final String model;

    SegmentWindowScoring(AgentCheckpointService checkpoints, ChunkSettings settings,
                         AnalysisVersions versions, @Value("${ai.embedding.model}") String model) {
        this.checkpoints = checkpoints;
        this.settings = settings;
        this.versionPrefix = versions.index() + "-SEMANTIC-";
        this.model = model;
    }

    Map<VideoSegment, Double> similarities(Long mediaId, List<Double> query,
                                           List<VideoChunk> chunks, List<VideoChunk> selected) {
        if (mediaId == null || !valid(query) || chunks.isEmpty()) return Map.of();
        String version = chunks.getFirst().indexVersion();
        if (version == null || !version.startsWith(versionPrefix)
                || chunks.stream().anyMatch(c -> !version.equals(c.indexVersion()))) return Map.of();

        var candidates = Collections.newSetFromMap(new IdentityHashMap<VideoSegment, Boolean>());
        selected.stream().flatMap(c -> c.rawSegments().stream())
                .filter(s -> SourceSupport.usable(s.transcript())).forEach(candidates::add);
        if (candidates.isEmpty()) return Map.of();

        // Group the full timeline before filtering. A window may contain multiple segments.
        var timeline = chunks.stream().flatMap(c -> c.rawSegments().stream())
                .sorted(Comparator.comparingLong(VideoSegment::startMs));
        var windows = SemanticChunkPlanner.windows(timeline, settings.windowMs());
        var scores = new IdentityHashMap<VideoSegment, Double>();
        try {
            AgentExecutionBudget.check("读取分块窗口向量");
            var cached = checkpoints.loadWindowVectors(mediaId);
            if (cached == null || cached.isEmpty()) return Map.of();
            for (var segments : windows.values()) {
                // At least one usable ASR is required, so input() cannot select its OCR fallback.
                if (segments.stream().noneMatch(candidates::contains)) continue;
                String text = SemanticChunkPlanner.input(segments);
                var vector = cached.get(SemanticChunkPlanner.windowKey(model, text));
                if (!valid(vector)) continue;
                double value = VideoEvidenceRetrievalService.cosine(query, vector);
                if (Double.isFinite(value)) {
                    for (var s : segments) if (candidates.contains(s)) scores.put(s, value);
                }
            }
        } catch (AgentExecutionBudget.DeadlineExceededException | java.util.concurrent.CancellationException e) {
            throw e;
        } catch (RuntimeException e) {
            if (Thread.currentThread().isInterrupted()) throw e;
            // An unavailable or corrupt checkpoint must never trigger an embedding request.
            return Map.of();
        }
        return scores;
    }

    private boolean valid(List<Double> vector) {
        if (vector == null || vector.size() != settings.dimensions()) return false;
        double norm = 0;
        for (Double x : vector) {
            if (x == null) return false;
            norm += x * x;
        }
        return norm > 0 && Double.isFinite(norm);
    }
}
