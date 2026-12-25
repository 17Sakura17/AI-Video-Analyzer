package com.example.server.service;

import com.example.server.dto.VideoChunk;
import com.example.server.dto.SourceEvidence;
import com.example.server.dto.SourceType;
import com.example.server.source.ApprovedSources;
import com.example.server.dto.VideoContext;
import com.example.server.dto.VideoEvidenceHit;
import com.example.server.dto.VideoRetrievalIntent;
import com.example.server.utils.DeepSeekUtils;
import com.example.server.utils.EmbeddingUtils;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/** 查询感知的视频证据检索：语义召回负责“说了什么”，OCR 通道负责“画面写了什么”。 */
@Service
public class VideoEvidenceRetrievalService {

    private static final int TOP_K = 3;
    private static final int BATCH_SIZE = 16;
    private static final int MAX_SNIPPET_LENGTH = 180;

    private final DeepSeekUtils deepSeekUtils;
    private final EmbeddingUtils embeddingUtils;
    private final QdrantVectorStore vectorStore;
    private final AgentTelemetry telemetry;
    private SegmentWindowScoring libraryWindows;

    @Autowired
    void configureWindowScoring(@Value("${LIBRARY_WINDOW_SCORING:false}") boolean enabled,
                                SegmentWindowScoring scoring) {
        libraryWindows = enabled ? scoring : null;
    }

    @Value("${LIBRARY_QUERY_BIGRAMS:true}")
    boolean libraryQueryBigrams = true;

    public VideoEvidenceRetrievalService(DeepSeekUtils deepSeekUtils,
                                         EmbeddingUtils embeddingUtils,
                                         QdrantVectorStore vectorStore,
                                         AgentTelemetry telemetry) {
        this.deepSeekUtils = deepSeekUtils;
        this.embeddingUtils = embeddingUtils;
        this.vectorStore = vectorStore;
        this.telemetry = telemetry;
    }

    public List<VideoContext.VideoSegment> retrieve(Long mediaId, String goal, List<VideoChunk> chunks,
                                                     SourcePlan plan) {
        VideoRetrievalIntent intent = retrievalIntent(goal);
        return rank(mediaId, intent, embed(intent.semanticQuery()), chunks, plan, null).stream()
                .map(ScoredSegment::segment).toList();
    }

    public record Ranked(SourceEvidence item, double score) {}
    public record Query(VideoRetrievalIntent intent, List<Double> embedding, boolean chineseLibraryQuestion) {
        public Query(VideoRetrievalIntent intent, List<Double> embedding) {
            this(intent, embedding, false);
        }
    }

    public Query sharedQuery(String goal, List<String> dimensions) {
        List<String> terms = new ArrayList<>(fallbackTerms(goal));
        terms.addAll(dimensions);
        boolean chinese = dimensions.isEmpty() && goal != null
                && goal.codePoints().anyMatch(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN);
        if (libraryQueryBigrams && chinese) terms = queryPairs(goal, terms);
        return new Query(new VideoRetrievalIntent(goal, terms, terms), embed(goal), chinese);
    }

    // Preserve comparison dimensions and the original query vector.
    private static List<String> queryPairs(String goal, List<String> fallback) {
        var pairs = new LinkedHashSet<String>();
        for (String word : goal.split("[^\\p{L}\\p{N}]+")) {
            int[] cp = word.codePoints().toArray();
            for (int i = 0; i + 1 < cp.length; i++) {
                pairs.add(new String(cp, i, 2));
                if (pairs.size() == 16) return List.copyOf(pairs);
            }
        }
        return pairs.isEmpty() ? fallback : List.copyOf(pairs);
    }

    public List<SourceEvidence> search(Long mediaId, String query, List<VideoChunk> chunks,
                                       SourcePlan plan, ApprovedSources.Snapshot snapshot) {
        if (chunks.isEmpty() && snapshot.items().isEmpty()) return List.of();
        VideoRetrievalIntent intent = retrievalIntent(query);
        return rankEvidence(mediaId, new Query(intent, embed(intent.semanticQuery())), chunks, plan, snapshot, null)
                .stream().map(Ranked::item).toList();
    }

    public List<Ranked> ranked(Long mediaId, Query query, List<VideoChunk> chunks,
                               SourcePlan plan, ApprovedSources.Snapshot snapshot) {
        return rankEvidence(mediaId, query, chunks, plan, snapshot, libraryWindows);
    }

    private List<Ranked> rankEvidence(Long mediaId, Query query, List<VideoChunk> chunks,
                                      SourcePlan plan, ApprovedSources.Snapshot snapshot,
                                      SegmentWindowScoring windows) {
        VideoRetrievalIntent intent = query.intent();
        List<Double> embedding = query.embedding();
        if (embedding == null || embedding.stream().anyMatch(x -> x == null || !Double.isFinite(x))) {
            embedding = List.of();
        }
        List<Ranked> candidates = new ArrayList<>();
        if (!chunks.isEmpty()) {
            for (ScoredSegment hit : rank(mediaId, intent, embedding, chunks, plan, windows)) {
                for (SourceType type : plan.sources()) {
                    if (!type.timed()) continue;
                    SourceEvidence item = SourceEvidence.video(mediaId, type, hit.segment());
                    if (item.content().isBlank()) continue;
                    double lexical = termScore(intent.keywords(), item.content());
                    if (type == SourceType.OCR) lexical = Math.max(lexical, hit.visualScore());
                    candidates.add(new Ranked(item, (hit.score() * 0.7 + lexical * 0.3) * plan.weight(type)));
                }
            }
        }
        for (String grant : snapshot.version().split(",")) {
            if (grant.isBlank()) continue;
            SourceType type = SourceType.valueOf(grant.substring(grant.lastIndexOf(':') + 1));
            if (!plan.sources().contains(type)) continue;
            List<SourceEvidence> items = snapshot.items().stream().filter(e -> e.sourceType() == type).toList();
            Map<String, Double> scores = onlineScores(mediaId, grant, embedding, items);
            for (SourceEvidence item : items) {
                double score = scores.getOrDefault(item.evidenceId(), 0.0) * 0.6
                        + termScore(intent.keywords(), item.content()) * 0.4;
                candidates.add(new Ranked(item, score * plan.weight(type)));
            }
        }
        Map<SourceType, Integer> used = new java.util.EnumMap<>(SourceType.class);
        candidates.sort(Comparator.comparingDouble(Ranked::score).reversed());
        List<Ranked> selected = new ArrayList<>();
        for (Ranked hit : candidates) {
            SourceType type = hit.item().sourceType();
            int rank = used.merge(type, 1, Integer::sum);
            if (rank > plan.quota(type)) continue;
            selected.add(hit);
            telemetry.valueCurrent("retrievalScore." + type + "." + rank, hit.score());
            telemetry.valueCurrent("retrievalQuota." + type, plan.quota(type));
        }
        return List.copyOf(selected);
    }

    private Map<String, Double> onlineScores(Long id, String grant, List<Double> query, List<SourceEvidence> items) {
        Map<String, Double> scores = new LinkedHashMap<>();
        if (!vectorStore.enabled() || query.isEmpty() || items.isEmpty()) return scores;
        try {
            scores.putAll(vectorStore.sourceScores(id, grant, query));
            List<SourceEvidence> missing = items.stream().filter(e -> !scores.containsKey(e.evidenceId())).toList();
            for (int i = 0; i < missing.size(); i += BATCH_SIZE) {
                AgentExecutionBudget.check("来源向量批次");
                List<SourceEvidence> batch = missing.subList(i, Math.min(missing.size(), i + BATCH_SIZE));
                List<List<Double>> vectors = embeddingUtils.embedBatch(batch.stream()
                        .map(item -> item.content().substring(0, Math.min(2000, item.content().length()))).toList());
                for (int j = 0; j < batch.size(); j++)
                    scores.put(batch.get(j).evidenceId(), cosine(query, vectors.get(j)));
                vectorStore.upsertSources(grant, batch, vectors);
            }
        } catch (AgentExecutionBudget.DeadlineExceededException e) {
            throw e;
        } catch (RuntimeException e) {
            telemetry.incrementCurrent("vectorStoreFallbacks", 1);
        }
        return scores;
    }

    public VideoEvidenceHit toHit(SourceEvidence item) {
        return new VideoEvidenceHit(item.startMs(), item.endMs(), item.sourceType().name(),
                abbreviate(item.content()), item.sourceType() == SourceType.ASR ? item.content() : "",
                item.sourceType() == SourceType.OCR ? item.content().lines().toList() : List.of(),
                item.evidenceId(), item.mediaId(), item.sourceId(), item.publishedAtMs(),
                item.platform(), item.platformVideoId());
    }

    private List<ScoredSegment> rank(Long mediaId, VideoRetrievalIntent intent,
                                     List<Double> queryEmbedding, List<VideoChunk> chunks, SourcePlan plan,
                                     SegmentWindowScoring windows) {
        if (chunks.isEmpty()) return List.of();
        Map<String, Double> vectorScores = vectorScores(mediaId, queryEmbedding, chunks.getFirst().indexVersion());
        List<ScoredChunk> rankedChunks = chunks.stream()
                .filter(chunk -> chunk.rawSegments().stream().anyMatch(segment ->
                        (plan.sources().contains(SourceType.ASR) && !segment.transcript().isBlank())
                        || (plan.sources().contains(SourceType.OCR) && !normalizedOcrTexts(segment).isEmpty())))
                .map(chunk -> new ScoredChunk(
                        chunk, score(intent, queryEmbedding, vectorScores, chunk, plan)))
                .sorted(Comparator.comparingDouble(ScoredChunk::score).reversed())
                .limit(TOP_K)
                .toList();
        if (!rankedChunks.isEmpty()) {
            telemetry.valueCurrent("retrievalTopScore",
                    rankedChunks.get(0).score());
            telemetry.incrementCurrent("retrievalChunks", rankedChunks.size());
        }
        // Only the library path may use cached speech, after Top-K selection.
        Map<VideoContext.VideoSegment, Double> similarities = windows == null || rankedChunks.isEmpty()
                || !plan.sources().contains(SourceType.ASR) ? Map.of()
                : windows.similarities(mediaId, queryEmbedding, chunks,
                        rankedChunks.stream().map(ScoredChunk::chunk).toList());
        return rankedChunks.stream()
                .flatMap(chunk -> chunk.chunk().rawSegments().stream()
                        .map(segment -> scoreSegment(intent, chunk.score(), segment, plan, similarities.get(segment))))
                .sorted(Comparator.comparingDouble(ScoredSegment::score).reversed()
                        .thenComparingLong(result -> result.segment().startMs()))
                .toList();
    }

    void repairIndex(Long mediaId, List<VideoChunk> chunks) {
        try { vectorStore.repair(mediaId, chunks); }
        catch (RuntimeException e) { telemetry.incrementCurrent("vectorStoreFallbacks", 1); }
    }

    public void index(Long mediaId, List<VideoChunk> chunks) {
        try {
            vectorStore.upsert(mediaId, chunks);
            if (!chunks.isEmpty()) vectorStore.removePreviousChunks(mediaId, chunks.getFirst().indexVersion());
            telemetry.incrementCurrent("vectorStoreWrites", chunks.size());
        } catch (RuntimeException e) {
            // 向量库挂了仍可走内存向量和关键词，别让检索基础设施拖垮分析主链路。
            telemetry.incrementCurrent("vectorStoreFallbacks", 1);
        }
    }

    private double score(VideoRetrievalIntent intent,
                         List<Double> queryEmbedding,
                         Map<String, Double> vectorScores,
                         VideoChunk chunk, SourcePlan plan) {
        Double remoteScore = vectorScores.get(chunkKey(chunk));
        double semanticScore = remoteScore == null
                ? cosine(queryEmbedding, chunk.embedding())
                : remoteScore;
        if (!plan.sources().contains(SourceType.ASR)) {
            String visual = visualText(chunk);
            return semanticScore * 0.4 + 0.6 * Math.max(termScore(intent.keywords(), visual),
                    termScore(intent.visualKeywords(), visual));
        }
        if (!plan.sources().contains(SourceType.OCR)) {
            String speech = chunk.rawSegments().stream().map(VideoContext.VideoSegment::transcript)
                    .collect(java.util.stream.Collectors.joining(" "));
            return semanticScore * 0.4 + termScore(intent.keywords(), speech) * 0.6;
        }
        return semanticScore * 0.6
                + termScore(intent.keywords(), searchableText(chunk)) * 0.25
                + termScore(intent.visualKeywords(), visualText(chunk)) * 0.15;
    }

    private Map<String, Double> vectorScores(Long mediaId, List<Double> queryEmbedding, String version) {
        Map<String, Double> scores = new LinkedHashMap<>();
        if (mediaId == null || queryEmbedding.isEmpty()) return scores;
        try {
            vectorStore.search(mediaId, queryEmbedding, TOP_K * 2, version).forEach(hit ->
                    scores.put(hit.startMs() + ":" + hit.endMs(), hit.score()));
        } catch (RuntimeException e) {
            telemetry.incrementCurrent("vectorStoreFallbacks", 1);
        }
        return scores;
    }

    private ScoredSegment scoreSegment(VideoRetrievalIntent intent,
                                       double chunkScore,
                                       VideoContext.VideoSegment segment, SourcePlan plan, Double windowCosine) {
        double transcriptScore = plan.sources().contains(SourceType.ASR)
                ? termScore(intent.keywords(), segment.transcript()) : 0;
        String visual = String.join(" ", normalizedOcrTexts(segment));
        double visualScore = plan.sources().contains(SourceType.OCR) ? termScore(intent.visualKeywords(), visual) : 0;
        if (!plan.sources().contains(SourceType.ASR)) visualScore = Math.max(visualScore, termScore(intent.keywords(), visual));
        double score = windowCosine == null
                ? chunkScore * 0.55 + transcriptScore * 0.25 + visualScore * 0.20
                : chunkScore * 0.30 + windowCosine * 0.30 + transcriptScore * 0.25 + visualScore * 0.15;
        return new ScoredSegment(segment, score, visualScore);
    }

    private String searchableText(VideoChunk chunk) {
        return String.join(" ",
                chunk.segmentSummary(),
                String.join(" ", chunk.keywords()),
                chunk.rawSegments().stream()
                        .map(VideoContext.VideoSegment::transcript)
                        .collect(java.util.stream.Collectors.joining(" ")));
    }

    private String visualText(VideoChunk chunk) {
        return chunk.rawSegments().stream()
                .flatMap(segment -> normalizedOcrTexts(segment).stream())
                .collect(java.util.stream.Collectors.joining(" "));
    }

    private List<String> normalizedOcrTexts(VideoContext.VideoSegment segment) {
        return segment.ocrTexts().stream()
                .filter(java.util.Objects::nonNull)
                .map(String::trim)
                .filter(text -> !text.isBlank())
                .distinct()
                .toList();
    }

    private double termScore(List<String> terms, String content) {
        String normalizedContent = normalize(content);
        List<String> normalizedTerms = terms.stream()
                .map(this::normalize)
                .filter(term -> !term.isBlank())
                .distinct()
                .toList();
        long matched = normalizedTerms.stream().filter(normalizedContent::contains).count();
        return normalizedTerms.isEmpty() ? 0 : (double) matched / normalizedTerms.size();
    }

    static double cosine(List<Double> left, List<Double> right) {
        if (left.size() != right.size() || left.isEmpty()) return 0;
        double dot = 0;
        double leftLength = 0;
        double rightLength = 0;
        for (int i = 0; i < left.size(); i++) {
            dot += left.get(i) * right.get(i);
            leftLength += left.get(i) * left.get(i);
            rightLength += right.get(i) * right.get(i);
        }
        if (leftLength == 0 || rightLength == 0) return 0;
        return dot / (Math.sqrt(leftLength) * Math.sqrt(rightLength));
    }

    private VideoRetrievalIntent retrievalIntent(String goal) {
        try {
            VideoRetrievalIntent intent = deepSeekUtils.planRetrieval(goal);
            if (!intent.semanticQuery().isBlank()) return intent;
        } catch (RuntimeException e) {
            telemetry.incrementCurrent("retrievalIntentFallbacks", 1);
        }
        return new VideoRetrievalIntent(goal, fallbackTerms(goal), fallbackTerms(goal));
    }

    private List<Double> embed(String text) {
        try {
            return embeddingUtils.embed(text);
        } catch (RuntimeException e) {
            telemetry.incrementCurrent("embeddingFallbacks", 1);
            return List.of();
        }
    }

    private String chunkKey(VideoChunk chunk) {
        return chunk.startTime() + ":" + chunk.endTime();
    }

    private List<String> fallbackTerms(String query) {
        if (query == null || query.isBlank()) return List.of();
        List<String> terms = java.util.Arrays.stream(query.trim().split("[\\s，。！？、,.;:：；!?]+"))
                .map(String::trim)
                .filter(term -> term.length() >= 2)
                .distinct()
                .limit(8)
                .toList();
        return terms.isEmpty() ? List.of(query.trim()) : terms;
    }

    private String normalize(String value) {
        return value == null ? "" : value.toLowerCase().replaceAll("\\s+", "");
    }

    private String abbreviate(String value) {
        String normalized = value == null ? "" : value.replaceAll("\\s+", " ").trim();
        return normalized.length() <= MAX_SNIPPET_LENGTH
                ? normalized
                : normalized.substring(0, MAX_SNIPPET_LENGTH) + "...";
    }

    private record ScoredChunk(VideoChunk chunk, double score) {
    }

    private record ScoredSegment(
            VideoContext.VideoSegment segment,
            double score,
            double visualScore
    ) {
    }
}
