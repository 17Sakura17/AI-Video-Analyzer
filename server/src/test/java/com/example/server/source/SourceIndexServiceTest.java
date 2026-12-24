package com.example.server.source;

import com.example.server.dto.SourceEvidence;
import com.example.server.dto.SourceType;
import com.example.server.service.AgentTelemetry;
import com.example.server.service.QdrantVectorStore;
import com.example.server.service.SourcePlan;
import com.example.server.utils.EmbeddingUtils;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class SourceIndexServiceTest {
    private final ApprovedSources approved = mock(ApprovedSources.class);
    private final EmbeddingUtils embeddings = mock(EmbeddingUtils.class);
    private final QdrantVectorStore vectors = mock(QdrantVectorStore.class);
    private final AgentTelemetry telemetry = mock(AgentTelemetry.class);
    private final SourceIndexService service = new SourceIndexService(approved, embeddings, vectors, telemetry, null);

    private static final String GRANT = "33:YOUTUBE:82jE-yvB8xU:100:COMMENT";

    private List<SourceEvidence> comments(int count) {
        List<SourceEvidence> items = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            items.add(SourceEvidence.online(33L, SourceType.COMMENT, GRANT, "c" + i, "评论" + i, (long) i,
                    "YOUTUBE", "82jE-yvB8xU"));
        }
        return items;
    }

    private void stubEmbedding() {
        when(embeddings.embedBatch(anyList())).thenAnswer(invocation -> {
            List<?> texts = invocation.getArgument(0);
            List<List<Double>> result = new ArrayList<>();
            for (int i = 0; i < texts.size(); i++) result.add(List.of(1.0, 0.0));
            return result;
        });
    }

    @Test
    void embedsOnlyMissingCommentsInBatches() {
        List<SourceEvidence> items = comments(33);
        when(approved.read(eq(33L), any(SourcePlan.class))).thenReturn(new ApprovedSources.Snapshot(GRANT, items));
        when(vectors.enabled()).thenReturn(true);
        when(vectors.sourcePointIds(33L, GRANT))
                .thenReturn(Set.of(items.get(0).evidenceId(), items.get(1).evidenceId()));
        stubEmbedding();

        assertEquals(31, service.indexMedia(33L));
        verify(embeddings, times(2)).embedBatch(anyList());
        verify(vectors, times(2)).upsertSources(eq(GRANT), anyList(), anyList());
        verify(telemetry).incrementCurrent("sourceVectorsIndexed", 31L);
    }

    @Test
    void existingPointsSkipEmbedding() {
        List<SourceEvidence> items = comments(3);
        when(approved.read(eq(33L), any(SourcePlan.class))).thenReturn(new ApprovedSources.Snapshot(GRANT, items));
        when(vectors.enabled()).thenReturn(true);
        when(vectors.sourcePointIds(33L, GRANT)).thenReturn(
                items.stream().map(SourceEvidence::evidenceId).collect(Collectors.toSet()));

        assertEquals(0, service.indexMedia(33L));
        verify(embeddings, never()).embedBatch(anyList());
        verify(vectors, never()).upsertSources(any(), any(), any());
    }

    @Test
    void snapshotEventIndexesAfterCollection() {
        List<SourceEvidence> items = comments(2);
        when(approved.read(eq(33L), any(SourcePlan.class))).thenReturn(new ApprovedSources.Snapshot(GRANT, items));
        when(vectors.enabled()).thenReturn(true);
        when(vectors.sourcePointIds(33L, GRANT)).thenReturn(Set.of());
        stubEmbedding();

        service.onSnapshotChanged(new ApprovedSources.Changed(33L));
        verify(vectors).upsertSources(eq(GRANT), anyList(), anyList());
    }
}
