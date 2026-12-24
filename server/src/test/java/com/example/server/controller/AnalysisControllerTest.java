package com.example.server.controller;

import com.example.server.dto.AgentFeedback;
import com.example.server.dto.AnalysisScope;
import com.example.server.entity.MediaFile;
import com.example.server.service.*;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AnalysisControllerTest {
    @Test
    void rebuildRequiresOwnershipExistingContextAndQuota() {
        var ai = mock(AiService.class);
        var dispatch = mock(AnalysisDispatchService.class);
        var media = mock(MediaService.class);
        var checkpoints = mock(AgentCheckpointService.class);
        var controller = new AnalysisController(ai, dispatch, checkpoints, null, null, media,
                null, null, null, null, Runnable::run);
        var strategy = ChunkSettings.Strategy.SEMANTIC;
        when(media.requireOwnedMedia(7L, 4L)).thenThrow(SecurityException.class);
        org.junit.jupiter.api.Assertions.assertThrows(SecurityException.class,
                () -> controller.rebuildChunks(7L, strategy, 4L));
        org.junit.jupiter.api.Assertions.assertThrows(VideoContextNotReadyException.class,
                () -> controller.rebuildChunks(7L, strategy, 3L));
        verifyNoInteractions(ai, dispatch);
        when(checkpoints.loadContext(7L)).thenReturn(new com.example.server.dto.VideoContext("file", "", List.of()));
        controller.rebuildChunks(7L, strategy, 3L).join();
        verify(dispatch).requireAiQuota(3L);
        verify(ai).rebuildChunks(7L, strategy);
    }

    @Test
    void revisionUsesOwnedMediaAndReturnsReceipt() {
        AiService ai = mock(AiService.class);
        AnalysisDispatchService dispatch = mock(AnalysisDispatchService.class);
        MediaService media = mock(MediaService.class);
        MediaFile owned = new MediaFile();
        when(media.requireOwnedMedia(7L, 3L)).thenReturn(owned);
        when(ai.revisionGoal(any())).thenReturn("goal");
        when(dispatch.submit(any(), anyString(), any()))
                .thenReturn(mock(com.example.server.task.VideoTask.class));
        AnalysisController controller = new AnalysisController(ai, dispatch,
                mock(AgentCheckpointService.class), mock(AgentEvaluationService.class),
                mock(AgentTelemetry.class), media, mock(TaskEventService.class),
                mock(AnalysisStatusService.class), mock(FactCheckService.class),
                mock(LibraryAnalysisService.class), Runnable::run);
        AgentFeedback feedback = new AgentFeedback(7L, "goal", "previous-task", null,
                null, null, null, List.of("new task"), null, null, null);

        assertEquals(202, controller.reviseAgentResult(feedback, 3L).getStatusCode().value());
        verify(dispatch).submit(owned, "goal", feedback);
    }
}
