package com.example.server.service;

import com.example.server.dto.AgentState;
import com.example.server.dto.SourceEvidence;
import com.example.server.dto.SourceType;
import com.example.server.source.ApprovedSources;
import com.example.server.dto.VideoChunk;
import com.example.server.dto.VideoContext;
import com.example.server.dto.VideoEvidenceHit;
import org.springframework.stereotype.Service;
import org.redisson.api.RedissonClient;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
public class LongVideoContextService {

    private static final long CHUNK_MS = 5 * 60 * 1000L;
    private static final int MAX_CONTEXT_CHARS = 24_000;

    private final AgentTelemetry telemetry;
    private final AgentCheckpointService checkpointService;
    private final VideoChunkingService chunkingService;
    private final VideoEvidenceRetrievalService retrievalService;

    private final ApprovedSources approved;
    private final RedissonClient locks;
    private final MediaService media;

    public LongVideoContextService(AgentTelemetry telemetry,
                                   AgentCheckpointService checkpointService,
                                   VideoChunkingService chunkingService,
                                   VideoEvidenceRetrievalService retrievalService, ApprovedSources approved,
                                   RedissonClient locks, MediaService media) {
        this.media = media;
        this.locks = locks;
        this.telemetry = telemetry;
        this.checkpointService = checkpointService;
        this.chunkingService = chunkingService;
        this.retrievalService = retrievalService;
        this.approved = approved;
    }

    public String sourceVersion(Long id, SourcePlan plan) {
        return approved.version(id, plan);
    }

    /**
     * Resolves the requested sources into usable and unusable sets. A source with no content,
     * no authorization, or no usable text is skipped instead of failing the whole task.
     */
    public SourceResolution resolve(Long mediaId, VideoContext context, SourcePlan requested) {
        ApprovedSources.Snapshot raw = requested.online()
                ? approved.read(mediaId, requested)
                : new ApprovedSources.Snapshot("", List.of());
        List<SourceEvidence> usableItems = raw.items().stream()
                .filter(item -> SourceSupport.usable(item.content()))
                .toList();
        ApprovedSources.Snapshot snapshot = new ApprovedSources.Snapshot(raw.version(), usableItems);
        Set<SourceType> available = EnumSet.noneOf(SourceType.class);
        Map<SourceType, String> unavailable = new EnumMap<>(SourceType.class);
        for (SourceType type : requested.sources()) {
            if (type.timed()) continue;
            boolean hasUsable = usableItems.stream().anyMatch(item -> item.sourceType() == type);
            if (hasUsable) available.add(type);
            else if (!tokenPresent(raw.version(), type))
                unavailable.put(type, "未获得处理授权、尚未采集完成或快照已过期");
            else
                unavailable.put(type, "没有可用的正文内容");
        }
        if (requested.sources().contains(SourceType.ASR)) {
            boolean usable = context.segments().stream()
                    .anyMatch(segment -> SourceSupport.usable(segment.transcript()));
            if (usable) available.add(SourceType.ASR);
            else unavailable.put(SourceType.ASR, "语音转写为空或内容过短");
        }
        if (requested.sources().contains(SourceType.OCR)) {
            boolean usable = context.segments().stream()
                    .anyMatch(segment -> segment.ocrTexts().stream().anyMatch(SourceSupport::usable));
            if (usable) available.add(SourceType.OCR);
            else unavailable.put(SourceType.OCR, "未识别到可用的画面文字或识别质量较低");
        }
        return new SourceResolution(requested, available, unavailable, snapshot);
    }

    private static boolean tokenPresent(String version, SourceType type) {
        return version != null && !version.isEmpty()
                && Arrays.stream(version.split(",")).anyMatch(token -> token.endsWith(":" + type.name()));
    }

    public VideoContext forExecutor(Long id,
                                    VideoContext context,
                                    AgentState.AgentPlan plan,
                                    SourceResolution resolution) {
        if (plan == null || plan.sources().isEmpty()) throw new IllegalArgumentException("计划没有可用来源");
        SourcePlan planSources = new SourcePlan(Set.copyOf(plan.sources()), resolution.requested().audienceFirst());
        VideoContext selected = select(id, context, context.userGoal(), planSources,
                resolution.snapshot(), resolution.requested());
        if (!plan.snapshot().equals(selected.snapshot())) throw new IllegalStateException("来源快照已变更");
        return selected;
    }

    public VideoContext selectRelevant(VideoContext context) {
        return selectRelevant(null, context);
    }

    public VideoContext selectRelevant(Long mediaId, VideoContext context) {
        return select(mediaId, context, context.userGoal(), SourcePlan.fallback(context.userGoal()));
    }

    public VideoContext selectRelevant(Long mediaId, VideoContext context, SourcePlan plan) {
        return select(mediaId, context, context.userGoal(), plan);
    }

    private VideoContext select(Long id, VideoContext context, String query, SourcePlan plan) {
        if (!plan.online()) return selectVideo(id, context, query, plan);
        return select(id, context, query, plan, approved.read(id, plan), plan);
    }

    private VideoContext select(Long id,
                                VideoContext context,
                                String query,
                                SourcePlan plan,
                                ApprovedSources.Snapshot snapshot,
                                SourcePlan versionPlan) {
        if (plan.online()) {
            List<SourceEvidence> hits = search(id, context, query, plan, snapshot, versionPlan);
            List<SourceEvidence> bounded = hits.stream().map(item -> {
                int limit = item.sourceType() == SourceType.COMMENT ? 1000 : 3000;
                if (item.content().length() <= limit) return item;
                return new SourceEvidence(item.evidenceId(), id, item.sourceType(), item.sourceId(),
                        item.content().substring(0, limit), item.startMs(), item.endMs(), item.publishedAtMs(),
                        item.platform(), item.platformVideoId());
            }).toList();
            return new VideoContext(context.source(), context.userGoal(), List.of(), bounded, snapshot.version(), context.gaps());
        }
        return selectVideo(id, context, query, plan);
    }

    private VideoContext selectVideo(Long id, VideoContext context, String query, SourcePlan plan) {
        List<VideoContext.VideoSegment> candidates = context.segments();
        if (!candidates.isEmpty() && candidates.getLast().endMs() > CHUNK_MS) {
            candidates = retrievalService.retrieve(id, query, resolveChunks(id, context, null), plan);
        }
        return withinBudget(context, project(candidates, plan));
    }

    private List<VideoContext.VideoSegment> project(List<VideoContext.VideoSegment> segments, SourcePlan plan) {
        if (plan.sources().size() == 2) return segments;
        boolean speech = plan.sources().contains(SourceType.ASR);
        return segments.stream().map(s -> new VideoContext.VideoSegment(s.startMs(), s.endMs(),
                        speech ? s.transcript() : "", speech ? List.of() : s.ocrTexts(), s.evidenceFrames()))
                .filter(s -> !s.transcript().isBlank() || !s.ocrTexts().isEmpty()).toList();
    }

    public List<VideoEvidenceHit> searchEvidence(Long mediaId, VideoContext context, SourcePlan plan) {
        var raw = approved.read(mediaId, plan);
        var snapshot = new ApprovedSources.Snapshot(raw.version(), raw.items().stream()
                .filter(item -> SourceSupport.usable(item.content())).toList());
        return search(mediaId, context, context.userGoal(), plan, snapshot).stream()
                .map(retrievalService::toHit).toList();
    }

    private List<SourceEvidence> search(Long id, VideoContext context, String query, SourcePlan plan,
                                        ApprovedSources.Snapshot snapshot) {
        return search(id, context, query, plan, snapshot, plan);
    }

    private List<SourceEvidence> search(Long id,
                                        VideoContext context,
                                        String query,
                                        SourcePlan plan,
                                        ApprovedSources.Snapshot snapshot,
                                        SourcePlan versionPlan) {
        List<VideoChunk> chunks = plan.video() ? resolveChunks(id, context, null) : List.of();
        var hits = retrievalService.search(id, query, chunks, plan, snapshot);
        if (!snapshot.version().equals(approved.version(id, versionPlan)))
            throw new IllegalStateException("来源数据已变更，请重新检索");
        return hits;
    }

    public VideoContext refineForCritique(Long mediaId,
                                          VideoContext fullContext,
                                          VideoContext selectedContext,
                                          AgentState.CriticResult critique,
                                          SourceResolution resolution) {
        SourcePlan plan = resolution.availablePlan();
        String critiqueQuery = critiqueQuery(fullContext.userGoal(), critique);
        if (plan.online()) {
            var selected = select(mediaId, fullContext, critiqueQuery, plan, resolution.snapshot(), resolution.requested());
            if (!plan.video() || critique == null || critique.requiredTimestamps().isEmpty()) return selected;
            var evidence = new LinkedHashMap<String, SourceEvidence>();
            for (var segment : fullContext.segments()) {
                if (critique.requiredTimestamps().stream().noneMatch(t -> nearSegment(t, segment))) continue;
                for (var type : plan.sources()) if (type.timed()) {
                    var item = SourceEvidence.video(mediaId, type, segment);
                    if (!item.content().isBlank() && evidence.size() < 4) evidence.put(item.evidenceId(), item);
                }
            }
            selected.evidence().forEach(item -> evidence.putIfAbsent(item.evidenceId(), item));
            return new VideoContext(selected.source(), selected.userGoal(), List.of(),
                    List.copyOf(evidence.values()), selected.snapshot(), selected.gaps());
        }
        Map<String, VideoContext.VideoSegment> segments = new LinkedHashMap<>();
        List<Long> requiredTimestamps = critique == null ? List.of() : critique.requiredTimestamps();
        fullContext.segments().stream()
                .filter(segment -> requiredTimestamps.stream().anyMatch(timestamp ->
                        nearSegment(timestamp, segment)))
                .forEach(segment -> segments.put(segmentKey(segment), segment));

        VideoContext retryContext = select(mediaId, fullContext, critiqueQuery, plan);
        retryContext.segments().forEach(segment -> segments.putIfAbsent(segmentKey(segment), segment));
        selectedContext.segments().forEach(segment -> segments.putIfAbsent(segmentKey(segment), segment));
        return withinBudget(fullContext, project(new ArrayList<>(segments.values()), plan));
    }

    private String critiqueQuery(String goal, AgentState.CriticResult critique) {
        if (critique == null) return goal;
        return String.join("\n",
                goal,
                String.join(" ", critique.feedback() == null ? List.of() : critique.feedback()),
                String.join(" ", critique.missingRequirements() == null ? List.of() : critique.missingRequirements()),
                String.join(" ", critique.unsupportedClaims() == null ? List.of() : critique.unsupportedClaims()));
    }

    private String segmentKey(VideoContext.VideoSegment segment) {
        return segment.startMs() + ":" + segment.endMs();
    }

    private VideoContext withinBudget(VideoContext context,
                                      List<VideoContext.VideoSegment> candidates) {
        List<VideoContext.VideoSegment> selected = new ArrayList<>();
        int usedChars = 0;
        for (VideoContext.VideoSegment segment : candidates) {
            int segmentChars = segment.transcript().length()
                    + segment.ocrTexts().stream().mapToInt(String::length).sum();
            if (!selected.isEmpty() && usedChars + segmentChars > MAX_CONTEXT_CHARS) continue;
            selected.add(segment);
            usedChars += segmentChars;
        }
        telemetry.incrementCurrent("contextSegmentsDropped", candidates.size() - selected.size());
        telemetry.valueCurrent("contextChars", usedChars);
        selected.sort(Comparator.comparingLong(VideoContext.VideoSegment::startMs));
        return new VideoContext(context.source(), context.userGoal(), selected, List.of(), "", context.gaps());
    }

    private boolean nearSegment(long timestamp, VideoContext.VideoSegment segment) {
        long margin = Math.max(60_000L, segment.endMs() - segment.startMs());
        return timestamp >= Math.max(0, segment.startMs() - margin)
                && timestamp < segment.endMs() + margin;
    }

    /** 与 ASR/OCR 共用内容锁。缺失或过期的索引可能需要重新摘要和向量化。 */
    void ensureIndex(Long id, VideoContext context, Long shared, LibraryBudget budget) {
        var chunks = checkpointService.loadChunks(id);
        if (chunks == null && shared != null) {
            var reusable = checkpointService.loadChunks(shared);
            if (currentIndex(reusable, context, true)) {
                chunks = reusable.stream().map(c -> new VideoChunk(c.startMs(), c.endMs(), c.segmentSummary(),
                        c.keywords(), context.segments().stream().filter(s -> s.startMs() >= c.startMs()
                        && s.startMs() < c.endMs()).toList(), c.embedding(), c.indexVersion())).toList();
                checkpointService.saveChunks(id, chunks);
            }
        }
        if (!currentIndex(chunks, context, false)) {
            publish(id, context, budget, null);
            return;
        }
        var repaired = chunkingService.repair(chunks, budget);
        if (!chunks.equals(repaired)) checkpointService.saveChunks(id, repaired);
        retrievalService.repairIndex(id, repaired);
    }

    // 同内容的另一媒体会重写帧地址；本媒体必须逐段完全匹配，不能只看分块是否存在。
    private boolean currentIndex(List<VideoChunk> chunks, VideoContext context, boolean shared) {
        if (chunks == null || chunks.isEmpty() || !chunkingService.compatible(chunks.getFirst())) return false;
        String version = chunks.getFirst().indexVersion();
        var segments = context.segments().iterator();
        for (var chunk : chunks) {
            if (!version.equals(chunk.indexVersion())) return false;
            for (var raw : chunk.rawSegments()) {
                if (!segments.hasNext()) return false;
                var current = segments.next();
                if (raw.startMs() != current.startMs() || raw.endMs() != current.endMs()
                        || !raw.transcript().equals(current.transcript()) || !raw.ocrTexts().equals(current.ocrTexts())
                        || (!shared && !raw.evidenceFrames().equals(current.evidenceFrames()))) return false;
            }
        }
        return !segments.hasNext();
    }

    private org.redisson.api.RLock contentLock(Long id) {
        String hash = com.example.server.utils.AnalysisTaskKeys.normalizeContentHash(id, media.contentHash(id));
        return locks.getLock(com.example.server.utils.AnalysisTaskKeys.contextLock(hash));
    }

    List<VideoChunk> resolveChunks(Long mediaId, VideoContext context, LibraryBudget budget) {
        if (context.segments().isEmpty()) return List.of();
        if (mediaId == null) return chunkingService.build(null, context, budget, null, Map::of).chunks();
        var chunks = checkpointService.loadChunks(mediaId);
        if (currentIndex(chunks, context, false)) {
            telemetry.incrementCurrent("chunkCheckpointHits", 1);
            return chunks;
        }
        var lock = contentLock(mediaId);
        lock.lock();
        try {
            // 等锁时可能已补录其他来源或清理了媒体，不能把旧请求的快照重新发布。
            var latest = checkpointService.loadContext(mediaId);
            if (latest == null || !latest.source().equals(context.source())) throw new VideoContextNotReadyException();
            chunks = checkpointService.loadChunks(mediaId);
            if (currentIndex(chunks, latest, false)) return chunks;
            return publish(mediaId, latest, budget, null).chunks();
        } finally {
            lock.unlock();
        }
    }

    VideoChunkingService.Report rebuild(Long id, ChunkSettings.Strategy strategy) {
        var lock = contentLock(id);
        if (!lock.tryLock()) throw new IllegalStateException("索引正在建立中");
        try {
            var context = checkpointService.loadContext(id);
            if (context == null) throw new VideoContextNotReadyException();
            return publish(id, context, null, strategy).report();
        } finally {
            lock.unlock();
        }
    }

    private VideoChunkingService.Build publish(Long id, VideoContext context, LibraryBudget budget,
                                                ChunkSettings.Strategy strategy) {
        var build = chunkingService.build(id, context, budget, strategy, () -> checkpointService.loadWindowVectors(id));
        checkpointService.publishChunks(id, build);
        retrievalService.index(id, build.chunks());
        return build;
    }
}
