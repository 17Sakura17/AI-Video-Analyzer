package com.example.server.service;

import com.example.server.dto.*;
import com.example.server.task.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AnalysisStatusServiceTest {
    @Test void queuedRevisionNeverReturnsPreviousResultAndOfflineRecoveryUsesRequestedId() {
        var dispatch = mock(AnalysisDispatchService.class);
        var store = mock(TaskStore.class);
        var checkpoints = mock(AgentCheckpointService.class);
        var service = new AnalysisStatusService(checkpoints, dispatch, store, null);
        var queued = new VideoTask("new", "k", VideoTask.Kind.ANALYSIS, 3, "{}",
                TaskEvent.of(TaskStatus.of(TaskStatus.State.QUEUED,"new"), TaskStage.QUEUED),null,0,0);
        when(dispatch.single(3,7,"goal","new")).thenReturn(queued);
        assertEquals(queued.event(),service.current(3,7,"goal","new"));
        verifyNoInteractions(checkpoints);
        var done = new VideoTask("old", "k2", VideoTask.Kind.ANALYSIS, 3, "{}",
                TaskEvent.of(TaskStatus.completed(""),TaskStage.COMPLETED),"result",1,1);
        when(dispatch.single(3,7,"goal","old")).thenReturn(done);
        when(store.decode("result",AgentState.class)).thenReturn(new AgentState("goal",null,
                new AnalysisResult("old answer",null,null,null,null), null,1));
        assertTrue(service.current(3,7,"goal","old").result().contains("old answer"));
    }
}
