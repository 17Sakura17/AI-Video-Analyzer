package com.example.server.service;

import com.example.server.dto.VideoChunk;
import com.example.server.dto.VideoContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class VideoIndexFreshnessTest {
    private final AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
    private final VideoChunkingService chunker = mock(VideoChunkingService.class);
    private final VideoEvidenceRetrievalService retrieval = mock(VideoEvidenceRetrievalService.class);
    private final RedissonClient locks = mock(RedissonClient.class);
    private final RLock lock = mock(RLock.class);
    private final LongVideoContextService service = new LongVideoContextService(
            mock(AgentTelemetry.class), checkpoints, chunker, retrieval, null, locks, mock(MediaService.class));
    private final VideoContext speech = video(List.of());
    private final VideoContext both = video(List.of("补充字幕"));

    private VideoContext video(List<String> ocr) {
        return new VideoContext("file", "", List.of(
                new VideoContext.VideoSegment(0, 60_000, "讲解", ocr, List.of())));
    }

    private List<VideoChunk> index(VideoContext context, String version) {
        return List.of(new VideoChunk(0, 60_000, "摘要", List.of(), context.segments(), List.of(1d), version));
    }

    @BeforeEach void prepare() {
        when(locks.getLock(anyString())).thenReturn(lock);
        when(chunker.compatible(any())).thenAnswer(call ->
                "v2-current".equals(call.<VideoChunk>getArgument(0).indexVersion()));
    }

    @Test void validIndexNeedsNoLockOrContextReload() {
        var current = index(both, "v2-current");
        when(checkpoints.loadChunks(7L)).thenReturn(current);
        assertSame(current, service.resolveChunks(7L, both.withGoal("新问题"), null));
        verify(checkpoints, never()).loadContext(7L);
        verifyNoInteractions(lock, retrieval);
    }

    @Test void oldVersionRebuildsAgainstLatestContextAfterLock() {
        when(checkpoints.loadChunks(7L)).thenReturn(index(speech, "v1-old"));
        when(checkpoints.loadContext(7L)).thenReturn(both);
        var built = new VideoChunkingService.Build(null, index(both, "v2-current"), Map.of());
        when(chunker.build(eq(7L), same(both), isNull(), isNull(), any())).thenReturn(built);

        assertSame(built.chunks(), service.resolveChunks(7L, speech, null));
        var order = inOrder(lock, checkpoints, retrieval);
        order.verify(lock).lock();
        order.verify(checkpoints).loadContext(7L);
        order.verify(checkpoints).publishChunks(7L, built);
        order.verify(retrieval).index(7L, built.chunks());
        order.verify(lock).unlock();
    }

    @Test void missingOcrRejectsIndexButReusesConcurrentRepair() {
        var current = index(both, "v2-current");
        when(checkpoints.loadChunks(7L)).thenReturn(index(speech, "v2-current")).thenReturn(current);
        when(checkpoints.loadContext(7L)).thenReturn(both);
        assertSame(current, service.resolveChunks(7L, both, null));
        verify(lock).lock();
        verify(lock).unlock();
        verifyNoInteractions(retrieval);
    }

    @Test void removedContextCannotBeResurrectedByAnOldSearch() {
        assertThrows(VideoContextNotReadyException.class, () -> service.resolveChunks(7L, speech, null));
        verify(lock).unlock();
        verifyNoInteractions(retrieval);
    }
}
