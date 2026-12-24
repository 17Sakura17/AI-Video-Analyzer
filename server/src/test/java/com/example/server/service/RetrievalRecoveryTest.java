package com.example.server.service;

import com.example.server.dto.*;
import com.example.server.utils.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RetrievalRecoveryTest {
    final QdrantVectorStore qdrant = mock(QdrantVectorStore.class);
    final EmbeddingUtils embedding = mock(EmbeddingUtils.class);
    final DeepSeekUtils model = mock(DeepSeekUtils.class);
    final AgentTelemetry trace = mock(AgentTelemetry.class);
    final VideoEvidenceRetrievalService retrieval = new VideoEvidenceRetrievalService(model, embedding, qdrant, trace);
    final SourcePlan plan = SourcePlan.fallback("example");
    VideoChunk chunk(long time, String content, List<Double> vector) {
        var s = new VideoContext.VideoSegment(time,time+100,content,List.of(),List.of());
        return new VideoChunk(time,time+100,content,List.of(),List.of(s),vector,"v2-a");
    }

    @Test void qdrantFailureUsesLocalCosineWithoutWindowReranking() {
        var chunks = List.of(chunk(0,"unmatched",List.of(0d,1d)),chunk(100,"other",List.of(1d,0d)));
        when(embedding.embed(anyString())).thenReturn(List.of(1d,0d));
        when(qdrant.search(eq(1L), anyList(), eq(6), eq("v2-a"))).thenThrow(new IllegalStateException());
        assertEquals(100,retrieval.retrieve(1L,"example",chunks,plan).getFirst().startMs());
        verify(trace).incrementCurrent("vectorStoreFallbacks",1);
        verify(embedding).embed(anyString());
    }

    @Test void embeddingFailureKeepsLexicalRankingAndSkipsRemoteSearch() {
        var chunks = List.of(chunk(0,"unmatched",List.of(1d,0d)),chunk(100,"example",List.of(0d,1d)));
        when(embedding.embed(anyString())).thenThrow(new IllegalStateException());
        assertEquals(100,retrieval.retrieve(1L,"example",chunks,plan).getFirst().startMs());
        verifyNoInteractions(qdrant);
    }

    @Test void missingIndexDoesNotReparseOrRegenerateValidVectors() {
        var checkpoint = mock(AgentCheckpointService.class);
        var chunks = List.of(chunk(0,"first",List.of(1d,0d)),chunk(100,"second",List.of()));
        when(checkpoint.loadChunks(1L)).thenReturn(chunks);
        when(embedding.embed(anyString())).thenReturn(List.of(0d,1d));
        var contexts = new LongVideoContextService(trace,checkpoint,
                new VideoChunkingService(model,embedding,trace,null, new AnalysisVersions("ctx", "v2", "test")),retrieval,null,null,null);
        contexts.ensureIndex(1L,new VideoContext("file","goal",chunks.stream()
                .flatMap(c -> c.rawSegments().stream()).toList()),null,null);
        verify(embedding).embed("second\n");
        verifyNoInteractions(model);
        verify(checkpoint).saveChunks(eq(1L),argThat(list -> list.getLast().embedding().equals(List.of(0d,1d))));
        verify(qdrant).repair(eq(1L),anyList());
    }
}
