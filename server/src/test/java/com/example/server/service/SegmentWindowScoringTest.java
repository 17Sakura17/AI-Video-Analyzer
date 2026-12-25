package com.example.server.service;

import com.example.server.dto.AgentState;
import com.example.server.dto.SourceEvidence;
import com.example.server.dto.SourceType;
import com.example.server.dto.VideoChunk;
import com.example.server.dto.VideoContext;
import com.example.server.dto.VideoContext.VideoSegment;
import com.example.server.dto.VideoRetrievalIntent;
import com.example.server.service.VideoEvidenceRetrievalService.Query;
import com.example.server.service.VideoEvidenceRetrievalService.Ranked;
import com.example.server.source.ApprovedSources;
import com.example.server.source.ApprovedSources.Snapshot;
import com.example.server.utils.DeepSeekUtils;
import com.example.server.utils.EmbeddingUtils;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.mock.env.MockEnvironment;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.example.server.dto.SourceType.ASR;
import static com.example.server.dto.SourceType.OCR;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SegmentWindowScoringTest {
    private static final String VERSION = "v1-SEMANTIC-test";
    private static final List<Double> QUERY = List.of(1d, 0d);
    private static final List<Double> ORTHOGONAL = List.of(0d, 1d);
    private static final SourcePlan SPEECH = new SourcePlan(Set.of(ASR), false);
    private static final SourcePlan BOTH = new SourcePlan(Set.of(ASR, OCR), false);
    private static final Snapshot EMPTY = new Snapshot("", List.of());
    private static final VideoRetrievalIntent INTENT = new VideoRetrievalIntent("query", List.of("query"), List.of("query"));

    private final AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
    private final EmbeddingUtils embeddings = mock(EmbeddingUtils.class);
    private final DeepSeekUtils model = mock(DeepSeekUtils.class);
    private final VideoEvidenceRetrievalService retrieval = new VideoEvidenceRetrievalService(
            model, embeddings, mock(QdrantVectorStore.class), mock(AgentTelemetry.class));
    private final SegmentWindowScoring scoring = new SegmentWindowScoring(checkpoints,
            new ChunkSettings(ChunkSettings.Strategy.SEMANTIC, 60_000, 180_000, 300_000, 480_000,
                    300_000, .6, 1.5, 3_600_000, 10_000, 16, 2),
            new AnalysisVersions("ctx", "v1", "task"), "model");

    private static String key(String text) {
        return SemanticChunkPlanner.windowKey("model", text);
    }

    private static VideoSegment segment(long start, String speech) {
        return new VideoSegment(start, start + 10_000, speech, List.of("unrelated"), List.of());
    }

    private static VideoChunk chunk(String version, VideoSegment... segments) {
        return new VideoChunk(0, 180_000, "", List.of(), List.of(segments), ORTHOGONAL, version);
    }

    private List<Ranked> run(VideoChunk chunk, SourcePlan plan, List<Double> query) {
        return retrieval.ranked(1L, new Query(INTENT, query), List.of(chunk), plan, EMPTY);
    }

    private List<Ranked> springRanking(MockEnvironment env, VideoChunk c) {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.setEnvironment(env);
            context.registerBean(DeepSeekUtils.class, () -> model);
            context.registerBean(EmbeddingUtils.class, () -> embeddings);
            context.registerBean(QdrantVectorStore.class, () -> mock(QdrantVectorStore.class));
            context.registerBean(AgentTelemetry.class, () -> mock(AgentTelemetry.class));
            context.registerBean(SegmentWindowScoring.class, () -> scoring);
            context.register(VideoEvidenceRetrievalService.class);
            context.refresh();
            var service = context.getBean(VideoEvidenceRetrievalService.class);
            var chunks = List.of(c);
            var ranked = service.ranked(1L, service.sharedQuery("query", List.of()), chunks, SPEECH, EMPTY);
            // With no lexical hits, all three paths must agree on the best speech segment.
            long start = ranked.getFirst().item().startMs();
            assertEquals(start, service.search(1L, "ask", chunks, SPEECH, EMPTY).getFirst().startMs().longValue());
            assertEquals(start, service.retrieve(1L, "ask", chunks, SPEECH).getFirst().startMs());
            return ranked;
        }
    }

    @Test void springEnablesWindowScoringWhenUnsetAndHonorsExplicitOptOut() {
        var c = chunk(VERSION, segment(0, "first"), segment(60_000, "second"));
        when(model.planRetrieval("ask")).thenReturn(INTENT);
        when(embeddings.embed("query")).thenReturn(QUERY);
        when(checkpoints.loadWindowVectors(1L)).thenReturn(Map.of(key("second"), QUERY));
        var enabled = springRanking(new MockEnvironment(), c);
        assertEquals(60_000L, enabled.getFirst().item().startMs().longValue());
        verify(checkpoints, times(3)).loadWindowVectors(1L);

        var disabled = springRanking(new MockEnvironment().withProperty("LIBRARY_WINDOW_SCORING", "false"), c);
        assertEquals(0L, disabled.getFirst().item().startMs().longValue());
        assertEquals(run(c, SPEECH, QUERY), disabled);
        verifyNoMoreInteractions(checkpoints);
    }

    @Test void searchAndRetrieveRespectRestrictionsAndRecoverFromMissingOrInvalidInputs() {
        var chunks = List.of(chunk(VERSION, segment(0, "first"), segment(60_000, "second")));
        retrieval.configureWindowScoring(true, scoring);
        when(model.planRetrieval("ask")).thenReturn(INTENT);
        when(embeddings.embed("query")).thenReturn(QUERY);
        var screen = new SourcePlan(Set.of(OCR), false);
        var hits = retrieval.search(1L, "ask", chunks, screen, EMPTY);
        assertEquals(List.of(OCR, OCR), hits.stream().map(SourceEvidence::sourceType).toList());
        retrieval.retrieve(1L, "ask", chunks, screen);
        verifyNoInteractions(checkpoints);

        when(checkpoints.loadWindowVectors(1L)).thenReturn(Map.of()).thenThrow(new IllegalStateException("offline"));
        assertEquals(0L, retrieval.search(1L, "ask", chunks, SPEECH, EMPTY).getFirst().startMs().longValue());
        assertEquals(0L, retrieval.retrieve(1L, "ask", chunks, SPEECH).getFirst().startMs());
        verify(checkpoints, times(2)).loadWindowVectors(1L);
        when(embeddings.embed("query")).thenReturn(List.of(1d, Double.NaN));
        assertEquals(0L, retrieval.search(1L, "ask", chunks, SPEECH, EMPTY).getFirst().startMs().longValue());
        assertEquals(0L, retrieval.retrieve(1L, "ask", chunks, SPEECH).getFirst().startMs());
        verifyNoMoreInteractions(checkpoints);
    }

    private LongVideoContextService contexts(VideoContext video, ApprovedSources approved) {
        var chunk = new VideoChunk(0, video.segments().getLast().endMs(), "", List.of(),
                video.segments(), ORTHOGONAL, VERSION);
        var chunking = mock(VideoChunkingService.class);
        when(chunking.compatible(chunk)).thenReturn(true);
        when(checkpoints.loadChunks(1L)).thenReturn(List.of(chunk));
        retrieval.configureWindowScoring(true, scoring);
        return new LongVideoContextService(mock(AgentTelemetry.class), checkpoints, chunking, retrieval,
                approved, null, null);
    }

    @Test void shortVideoContextDoesNotStartRetrievalJustToScoreWindows() {
        var full = new VideoContext("video", "ask", List.of(segment(0, "first"), segment(60_000, "second")));
        var service = new LongVideoContextService(mock(AgentTelemetry.class), checkpoints,
                mock(VideoChunkingService.class), retrieval, null, null, null);
        retrieval.configureWindowScoring(true, scoring);
        assertEquals(full.segments(), service.selectRelevant(1L, full, BOTH).segments());
        verifyNoInteractions(checkpoints, model, embeddings);
    }

    @Test void pecRecomputesSimilarityForFeedbackButKeepsRequiredTimestampsFirst() {
        // Only one segment fits the 24,000 character budget.
        var first = segment(0, "甲".repeat(12_001));
        var middle = segment(180_000, "乙".repeat(12_001));
        var last = segment(360_000, "丙".repeat(12_001));
        var full = new VideoContext("video", "ask", List.of(first, middle, last));
        var service = contexts(full, null);
        var sources = service.resolve(1L, full, SPEECH);
        when(checkpoints.loadWindowVectors(1L)).thenReturn(Map.of(
                key(SemanticChunkPlanner.input(List.of(first))), List.of(-1d, 0d),
                key(SemanticChunkPlanner.input(List.of(middle))), QUERY,
                key(SemanticChunkPlanner.input(List.of(last))), ORTHOGONAL));
        when(model.planRetrieval("ask")).thenReturn(INTENT);
        when(model.planRetrieval(contains("missing"))).thenReturn(
                new VideoRetrievalIntent("retry", List.of(), List.of()));
        when(embeddings.embed("query")).thenReturn(QUERY);
        when(embeddings.embed("retry")).thenReturn(ORTHOGONAL);

        var initial = service.selectRelevant(1L, full, SPEECH);
        assertEquals(List.of(180_000L), initial.segments().stream().map(VideoSegment::startMs).toList());
        var feedback = new AgentState.CriticResult(false, List.of("missing"), null, null, List.of());
        var retry = service.refineForCritique(1L, full, initial, feedback, sources);
        assertEquals(List.of(360_000L), retry.segments().stream().map(VideoSegment::startMs).toList());
        var required = new AgentState.CriticResult(false, List.of("missing"), null, null, List.of(0L));
        var pinned = service.refineForCritique(1L, full, initial, required, sources);
        assertEquals(List.of(0L), pinned.segments().stream().map(VideoSegment::startMs).toList());
        verify(checkpoints, times(3)).loadWindowVectors(1L);
        verify(embeddings).embed("query");
        verify(embeddings, times(2)).embed("retry");
        verifyNoMoreInteractions(embeddings);
    }

    @Test void evidenceSearchAndMixedPecUseRewrittenQueryAndPreserveOnlineEvidence() {
        var full = new VideoContext("video", "ask", List.of(segment(0, "first"), segment(60_000, "second")));
        var approved = mock(ApprovedSources.class);
        var service = contexts(full, approved);
        var plan = new SourcePlan(Set.of(ASR, SourceType.COMMENT), false);
        var comment = SourceEvidence.online(1L, SourceType.COMMENT, "fixture", "C1", "audience", null);
        var snapshot = new Snapshot("fixture:COMMENT", List.of(comment));
        when(approved.read(1L, plan)).thenReturn(snapshot);
        when(approved.version(1L, plan)).thenReturn(snapshot.version());
        when(model.planRetrieval("ask")).thenReturn(INTENT);
        when(embeddings.embed("query")).thenReturn(QUERY);
        when(checkpoints.loadWindowVectors(1L)).thenReturn(Map.of(key("second"), QUERY));

        var hits = service.searchEvidence(1L, full, plan);
        assertEquals(60_000L, hits.getFirst().startMs().longValue());
        var sources = service.resolve(1L, full, plan);
        var goal = new AgentState.AgentPlan("ask", List.of("compare")).routed(sources.available(), sources.snapshotVersion());
        var selected = service.forExecutor(1L, full, goal, sources);
        assertEquals(60_000L, selected.evidence().getFirst().startMs().longValue());
        assertTrue(selected.evidence().contains(comment));
        verify(approved, times(2)).version(1L, plan);
        verify(checkpoints, times(2)).loadWindowVectors(1L);
        verify(embeddings, times(2)).embed("query");
        verifyNoMoreInteractions(embeddings);
    }

    @Test void sharedQueryReadsOnceAndOnlyHitsTheMatchingWindow() {
        var c = chunk(VERSION, segment(0, "first"), segment(60_000, "second"));
        when(embeddings.embed("query")).thenReturn(QUERY);
        when(checkpoints.loadWindowVectors(1L)).thenReturn(Map.of(key("second"), QUERY));
        retrieval.configureWindowScoring(true, scoring);
        var q = retrieval.sharedQuery("query", List.of());
        var hits = retrieval.ranked(1L, q, List.of(c), SPEECH, EMPTY);
        assertEquals(60_000L, hits.getFirst().item().startMs().longValue());
        assertEquals(.30 * .70, hits.getFirst().score(), 1e-12);
        assertEquals(0d, hits.getLast().score());
        verify(checkpoints).loadWindowVectors(1L);
        verify(embeddings).embed("query");
        verifyNoMoreInteractions(embeddings, checkpoints);
    }

    @Test void usesChronologicalInputAndCodePointTruncationAcrossMultipleSegments() {
        var first = segment(2_000, "开头");
        var second = segment(55_000, "中".repeat(1996) + "𠀀末尾");
        var frame = segment(20_000, "");
        var next = segment(60_000, "next");
        var c = chunk(VERSION, next, second, frame, first);
        when(checkpoints.loadWindowVectors(1L)).thenReturn(Map.of(
                key("开头\n" + "中".repeat(1996) + "𠀀"), QUERY, key("next"), ORTHOGONAL));
        var scores = scoring.similarities(1L, QUERY, List.of(c), List.of(c));
        assertEquals(3, scores.size());
        assertEquals(1d, scores.get(first).doubleValue());
        assertEquals(1d, scores.get(second).doubleValue());
        assertEquals(0d, scores.get(next).doubleValue());
        assertFalse(scores.containsKey(frame));
    }

    @Test void sourceRestrictionsAndUnusableSpeechSkipWindowReads() {
        var c = chunk(VERSION, segment(0, "speech"));
        var screen = new SourcePlan(Set.of(OCR), false);
        var ocr = run(c, screen, QUERY);
        retrieval.configureWindowScoring(true, scoring);
        assertEquals(ocr, run(c, screen, QUERY));
        run(chunk(VERSION, segment(0, "---")), BOTH, QUERY);
        run(chunk(VERSION, segment(0, "")), BOTH, QUERY);
        run(chunk("old-SEMANTIC-test", segment(0, "speech")), SPEECH, QUERY);
        run(chunk("v1-FIXED-test", segment(0, "speech")), SPEECH, QUERY);
        run(chunk(null, segment(0, "speech")), SPEECH, QUERY);
        verifyNoInteractions(checkpoints);
    }

    @Test void missingInvalidOrMismatchedVectorsPreserveScoresAndOrder() {
        var c = chunk(VERSION, segment(0, "query"), segment(60_000, "second"));
        var baseline = run(c, BOTH, QUERY);
        retrieval.configureWindowScoring(true, scoring);
        for (List<Double> bad : List.of(List.<Double>of(), List.of(1d), List.of(0d, 0d),
                List.of(1d, Double.NaN), List.of(Double.POSITIVE_INFINITY, 0d), Arrays.asList(null, 1d))) {
            assertEquals(baseline, run(c, BOTH, bad));
            when(checkpoints.loadWindowVectors(1L)).thenReturn(Map.of(key("query"), bad));
            assertEquals(baseline, run(c, BOTH, QUERY));
        }
        when(checkpoints.loadWindowVectors(1L)).thenReturn(Map.of(
                SemanticChunkPlanner.windowKey("old", "query"), QUERY, key("unrelated"), QUERY))
                .thenReturn(Map.of()).thenReturn(null).thenThrow(new IllegalStateException("offline"));
        for (int i = 0; i < 4; i++) assertEquals(baseline, run(c, BOTH, QUERY));
        verifyNoInteractions(embeddings);
    }

    @Test void mixedPlanExposesSharedSegmentBoostEvenForUnrelatedFrames() {
        var c = chunk(VERSION, segment(0, "speech"));
        when(checkpoints.loadWindowVectors(1L)).thenReturn(Map.of(key("speech"), QUERY));
        var baseline = run(c, BOTH, QUERY);
        retrieval.configureWindowScoring(true, scoring);
        var hits = run(c, BOTH, QUERY);
        assertEquals(0d, score(baseline, OCR));
        assertEquals(.30 * .70, score(hits, ASR), 1e-12);
        assertEquals(.30 * .70 * .95, score(hits, OCR), 1e-12);
    }

    @Test void deadlineIsNotSwallowedAsACacheMiss() {
        retrieval.configureWindowScoring(true, scoring);
        when(checkpoints.loadWindowVectors(1L)).thenThrow(new AgentExecutionBudget.DeadlineExceededException("expired"));
        assertThrows(AgentExecutionBudget.DeadlineExceededException.class,
                () -> run(chunk(VERSION, segment(0, "speech")), SPEECH, QUERY));
    }

    private static double score(List<Ranked> hits, SourceType type) {
        return hits.stream().filter(h -> h.item().sourceType() == type).findFirst().orElseThrow().score();
    }
}
