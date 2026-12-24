package com.example.server.service;

import com.example.server.dto.VideoChunk;
import com.example.server.dto.VideoContext;
import com.example.server.utils.DeepSeekUtils;
import com.example.server.utils.EmbeddingUtils;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/** Plan the entire timeline before making the first summary request. */
@Service
public class VideoChunkingService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(VideoChunkingService.class);
    private final AnalysisVersions versions;
    private final SemanticChunkPlanner planner;

    private final DeepSeekUtils deepSeekUtils;
    private final EmbeddingUtils embeddingUtils;
    private final AgentTelemetry telemetry;

    public VideoChunkingService(DeepSeekUtils deepSeekUtils,
                                EmbeddingUtils embeddingUtils,
                                AgentTelemetry telemetry, SemanticChunkPlanner planner, AnalysisVersions versions) {
        this.versions = versions;
        this.planner = planner;
        this.deepSeekUtils = deepSeekUtils;
        this.embeddingUtils = embeddingUtils;
        this.telemetry = telemetry;
    }

    boolean compatible(VideoChunk chunk) {
        return chunk.indexVersion() != null && chunk.indexVersion().startsWith(versions.index() + "-");
    }

    public record Report(String version, ChunkSettings.Strategy strategy, String reason,
                         List<Long> endsMs, long elapsedMs, int windowBatches, int reusedWindows) {}

    record Build(Report report, List<VideoChunk> chunks, Map<String, List<Double>> windows) {}

    Build build(Long mediaId, VideoContext context, LibraryBudget budget, ChunkSettings.Strategy strategy,
                Supplier<Map<String, List<Double>>> cache) {
        var segments = context.segments().stream()
                .sorted(Comparator.comparingLong(VideoContext.VideoSegment::startMs))
                .toList();
        if (segments.isEmpty()) throw new VideoContextNotReadyException();
        var plan = planner.plan(new VideoContext(context.source(), "", segments), strategy, cache);
        String version = versions.index() + "-" + plan.strategy() + "-" + UUID.randomUUID();
        var report = new Report(version, plan.strategy(), plan.reason(), plan.ends(), plan.elapsedMs(),
                plan.batches(), plan.reused());
        log.info("video_chunk_plan mediaId={} {}", mediaId, report);
        telemetry.valueCurrent("chunkPlanMs", plan.elapsedMs());
        telemetry.valueCurrent("chunkWindowBatches", plan.batches());

        List<VideoChunk> chunks = new ArrayList<>();
        long start = 0;
        int cursor = 0;
        for (long end : plan.ends()) {
            int first = cursor;
            while (cursor < segments.size() && segments.get(cursor).startMs() < end) cursor++;
            var rawSegments = segments.subList(first, cursor);
            if (rawSegments.stream().noneMatch(s -> !s.transcript().isBlank()
                    || s.ocrTexts().stream().anyMatch(text -> !text.isBlank()))) {
                chunks.add(new VideoChunk(start, end, "", List.of(), rawSegments, List.of(), version));
                start = end;
                continue;
            }

            VideoChunk.ChunkSummary summary = summarize(rawSegments, budget);
            List<String> keywords = normalizeTexts(summary.keywords());
            String embeddingText = summary.segmentSummary() + "\n" + String.join(" ", keywords);
            chunks.add(new VideoChunk(
                    start,
                    end,
                    summary.segmentSummary(),
                    keywords,
                    rawSegments,
                    embed(embeddingText), version));
            start = end;
        }
        return new Build(report, List.copyOf(chunks), plan.vectors());
    }

    List<VideoChunk> repair(List<VideoChunk> chunks, LibraryBudget budget) {
        return chunks.stream().map(chunk -> {
            if (!chunk.segmentSummary().isBlank() && !chunk.embedding().isEmpty()) return chunk;
            if (chunk.rawSegments().stream().allMatch(s -> s.transcript().isBlank() && s.ocrTexts().isEmpty())) return chunk;
            var summary = chunk.segmentSummary().isBlank() ? summarize(chunk.rawSegments(), budget)
                    : new VideoChunk.ChunkSummary(chunk.segmentSummary(), chunk.keywords());
            var keywords = normalizeTexts(summary.keywords());
            return new VideoChunk(chunk.startMs(), chunk.endMs(), summary.segmentSummary(), keywords,
                    chunk.rawSegments(), embed(summary.segmentSummary() + "\n" + String.join(" ", keywords)), chunk.indexVersion());
        }).toList();
    }

    private VideoChunk.ChunkSummary summarize(List<VideoContext.VideoSegment> segments, LibraryBudget budget) {
        try {
            if (budget == null) return deepSeekUtils.summarizeChunk(segments);
            if (budget.allowSummary()) return deepSeekUtils.summarizeChunk(segments, budget);
            return extractiveSummary(segments);
        } catch (RuntimeException e) {
            telemetry.incrementCurrent("summaryFallbacks", 1);
            return extractiveSummary(segments);
        }
    }

    private VideoChunk.ChunkSummary extractiveSummary(List<VideoContext.VideoSegment> segments) {
        String rawText = segments.stream()
                .map(segment -> segment.transcript() + " "
                        + String.join(" ", normalizeTexts(segment.ocrTexts())))
                .filter(text -> !text.isBlank())
                .collect(java.util.stream.Collectors.joining(" "));
        String summary = rawText.length() <= 500 ? rawText : rawText.substring(0, 500);
        return new VideoChunk.ChunkSummary(summary, List.of());
    }

    private List<Double> embed(String text) {
        try {
            return embeddingUtils.embed(text);
        } catch (RuntimeException e) {
            telemetry.incrementCurrent("embeddingFallbacks", 1);
            return List.of();
        }
    }

    private List<String> normalizeTexts(List<String> values) {
        if (values == null) return List.of();
        return values.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(value -> !value.isBlank())
                .distinct()
                .toList();
    }
}
