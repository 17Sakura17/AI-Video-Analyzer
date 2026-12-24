package com.example.server.service;

import com.example.server.dto.VideoChunk;
import com.example.server.dto.VideoContext;
import com.example.server.dto.VideoContext.VideoSegment;
import com.example.server.utils.DeepSeekUtils;
import com.example.server.utils.EmbeddingUtils;
import okhttp3.Call;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;

import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import static com.example.server.service.ChunkSettings.Strategy.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SemanticChunkPlannerTest {
    private static final long MIN = 60000;
    private final EmbeddingUtils embedding = mock(EmbeddingUtils.class);
    private final VideoDurationProbe probe = mock(VideoDurationProbe.class);
    private final AgentTelemetry telemetry = mock(AgentTelemetry.class);
    private final DeepSeekUtils llm = mock(DeepSeekUtils.class);

    private SemanticChunkPlanner planner(long timeout, double factor) {
        return new SemanticChunkPlanner(new ChunkSettings(SEMANTIC, MIN, 3*MIN, 5*MIN, 8*MIN,
                5*MIN, 0.6, factor, 60*MIN, timeout, 16, 2), embedding, probe, "test");
    }

    private VideoContext context(int minutes) {
        when(probe.durationMs(any(), anyLong())).thenReturn(minutes*MIN);
        var segments = IntStream.range(0, minutes).mapToObj(i ->
                new VideoSegment(i*MIN, (i+1)*MIN, i == 6 ? "" : "asr" + i,
                        List.of("ocr" + i), List.of())).toList();
        return new VideoContext("fixture", "", segments);
    }

    private void topics(java.util.function.IntFunction<List<Double>> vector) {
        when(embedding.embedBatch(anyList(), any())).thenAnswer(inv -> {
            List<String> inputs = inv.getArgument(0);
            return inputs.stream().map(text -> {
                int i = Integer.parseInt(text.substring(3));
                assertEquals(i == 6 ? "ocr6" : "asr" + i, text);
                return vector.apply(i);
            }).toList();
        });
    }

    @Test
    void topicChangesCoverageCacheAndSharedIndex() {
        topics(i -> i < 4 || i >= 10 ? List.of(1d,0d) : List.of(0d,1d));
        var context = context(13);
        var planner = planner(10000, 1.5);
        when(llm.summarizeChunk(anyList())).thenReturn(new VideoChunk.ChunkSummary("summary", List.of("key")));
        var service = new VideoChunkingService(llm, embedding, telemetry, planner, new AnalysisVersions("ctx", "v2", "test"));
        var checkpoints = mock(AgentCheckpointService.class);
        when(checkpoints.loadContext(7L)).thenReturn(context);
        var locks = mock(RedissonClient.class);
        when(locks.getLock(anyString())).thenReturn(mock(RLock.class));
        var retrieval = mock(VideoEvidenceRetrievalService.class);
        var contexts = new LongVideoContextService(telemetry, checkpoints, service, retrieval, null, locks, mock(MediaService.class));
        var chunks = contexts.resolveChunks(7L, context, null);
        assertEquals(List.of(4*MIN,10*MIN,13*MIN), chunks.stream().map(VideoChunk::endMs).toList());
        assertEquals(context.segments(), chunks.stream().flatMap(c -> c.rawSegments().stream()).toList());
        assertEquals(List.of(0L,4*MIN,10*MIN), chunks.stream().map(VideoChunk::startMs).toList());
        when(checkpoints.loadChunks(7L)).thenReturn(chunks);
        assertSame(chunks, contexts.resolveChunks(7L, context, mock(LibraryBudget.class)));
        contexts.selectRelevant(7L, context);
        verify(retrieval).index(7L, chunks);
        verify(llm, times(3)).summarizeChunk(anyList());
        verify(embedding, times(3)).embed("summary\nkey");
        verify(embedding).embedBatch(anyList(), any());
        var captured = org.mockito.ArgumentCaptor.forClass(VideoChunkingService.Build.class);
        verify(checkpoints).publishChunks(eq(7L), captured.capture());
        var cached = planner.plan(context, SEMANTIC, captured.getValue()::windows);
        assertEquals(13, cached.reused());
        assertEquals(0, cached.batches());
        assertEquals(captured.getValue().report().endsMs(), cached.ends());
        var partial = new HashMap<>(captured.getValue().windows());
        partial.remove(partial.keySet().iterator().next());
        assertEquals(12, planner.plan(context, SEMANTIC, () -> partial).reused());
        verify(embedding).embedBatch(argThat(list -> list.size() == 1), any());
    }

    @Test
    void capMergesMostSimilarLegalNeighborsOrFallsBack() {
        topics(i -> i < 3 ? List.of(1d,0d) : i < 6 ? List.of(0d,1d) : List.of(0.9,0.4));
        var ctx = context(9);
        assertEquals(List.of(3*MIN,9*MIN), planner(10000, 1).plan(ctx, SEMANTIC, Map::of).ends());
        var fallback = planner(10000, 0.5).plan(ctx, SEMANTIC, Map::of);
        assertEquals("count_limit", fallback.reason());
        assertEquals(List.of(5*MIN,9*MIN), fallback.ends());
    }

    @Test
    void lengthsAcrossAllDurationsAndBatchCounts() {
        topics(i -> i % 3 == 0 ? List.of(1d,0d) : List.of(0d,1d));
        var planner = planner(10000, 1.5);
        for (int n = 1; n <= 60; n++) {
            var ctx = context(n);
            long duration = n*MIN-37;
            when(probe.durationMs(any(), anyLong())).thenReturn(duration);
            var plan = planner.plan(ctx, SEMANTIC, Map::of);
            assertEquals(SEMANTIC, plan.strategy());
            assertTrue(plan.ends().size() <= Math.ceil(Math.ceil(n/5.0)*1.5));
            long from = 0;
            for (long end : plan.ends()) {
                assertTrue(end - from <= 8*MIN && (end - from >= 3*MIN || duration < 3*MIN));
                from = end;
            }
            assertEquals(duration, from);
            if (n == 60) assertEquals(4, plan.batches());
        }
    }

    @Test
    void sparseLongVideoAndFixedBaselineSkipModel() {
        var planner = planner(10000, 1.5);
        var ctx = context(10);
        when(probe.durationMs(any(), anyLong())).thenReturn(60*MIN+1);
        assertEquals("duration_limit", planner.plan(ctx, SEMANTIC, Map::of).reason());
        when(probe.durationMs(any(), anyLong())).thenReturn(0L);
        assertEquals("duration_unknown", planner.plan(ctx, SEMANTIC, Map::of).reason());
        assertEquals(List.of(5*MIN,10*MIN), planner.plan(ctx, FIXED, Map::of).ends());
        verifyNoInteractions(embedding);
    }

    @Test
    void invalidAndFailedBatchesNeverGenerateSpeculativeSummaries() {
        var planner = planner(10000, 1.5);
        var ctx = context(17);
        for (var invalid : List.of(List.of(0d,0d), List.of(Double.NaN,1d), List.of(1d),
                List.of(1d,Double.POSITIVE_INFINITY))) {
            reset(embedding);
            topics(i -> i == 16 ? invalid : List.of(1d,0d));
            assertEquals("invalid_vector", planner.plan(ctx, SEMANTIC, Map::of).reason());
        }
        reset(embedding);
        when(embedding.embedBatch(anyList(), any())).thenThrow(new IllegalStateException());
        when(llm.summarizeChunk(anyList())).thenReturn(new VideoChunk.ChunkSummary("summary", List.of()));
        var build = new VideoChunkingService(llm, embedding, telemetry, planner, new AnalysisVersions("ctx", "v2", "test"))
                .build(1L, ctx, null, SEMANTIC, Map::of);
        assertEquals("embedding_failed", build.report().reason());
        assertEquals(List.of(5*MIN,10*MIN,15*MIN,17*MIN), build.report().endsMs());
        verify(llm, times(4)).summarizeChunk(anyList());
    }

    @Test
    void cancelsInFlightHttpAndStopsBeforeSecondBatch() throws Exception {
        var call = mock(Call.class);
        when(call.timeout()).thenReturn(new okio.Timeout());
        var interrupted = new CountDownLatch(1);
        when(embedding.embedBatch(anyList(), any())).thenAnswer(inv -> {
            Consumer<Call> register = inv.getArgument(1);
            register.accept(call);
            try { Thread.sleep(5000); }
            catch (InterruptedException e) { interrupted.countDown(); }
            return List.of();
        });
        var plan = planner(250, 1.5).plan(context(25), SEMANTIC, Map::of);
        assertEquals("timeout", plan.reason());
        assertTrue(plan.elapsedMs() < 1500);
        assertEquals(FIXED, plan.strategy());
        assertTrue(interrupted.await(1, TimeUnit.SECONDS));
        verify(call).cancel();
        verify(embedding).embedBatch(anyList(), any());
    }
}
