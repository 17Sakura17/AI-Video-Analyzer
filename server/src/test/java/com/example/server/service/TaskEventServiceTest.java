package com.example.server.service;

import com.example.server.dto.AnalysisScope;
import com.example.server.dto.TaskStage;
import com.example.server.dto.TaskStatus;
import com.example.server.dto.TaskEvent;
import com.example.server.task.TaskQueue;
import com.example.server.task.TaskStore;
import com.example.server.task.VideoTask;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

class TaskEventServiceTest {
    @Test void queueAndAgentProgressPublishOnlyAfterMatchingAttemptWasUpdated() {
        var redis = mock(StringRedisTemplate.class);
        var store = mock(TaskStore.class);
        var events = new TaskEventService(redis, new ObjectMapper(), store);
        var queue = new TaskQueue(store, redis, null, events, "analysis", "imports");
        var stale = new VideoTask("id", "key", VideoTask.Kind.ANALYSIS, 1, "{}", null, null, 1, 1);
        var stage = TaskStage.CONSUMING;
        queue.progress(stale, stage, "stale");
        verify(store).progress("id", 1, stage, "stale");
        verifyNoInteractions(redis);
        when(store.progress("id", 2, stage, "fresh")).thenReturn(true);
        events.publishAnalysis(7L, "goal", new AnalysisScope("key", "id", null, 2),
                TaskStatus.of(TaskStatus.State.PROCESSING, "fresh"), stage);
        verify(redis).convertAndSend(eq(TaskEventService.REDIS_CHANNEL), contains("fresh"));
        events.publishAnalysis(7L, "goal", AnalysisScope.HISTORY, TaskStatus.of(TaskStatus.State.PROCESSING, "history"), stage);
        verify(redis).convertAndSend(eq(TaskEventService.REDIS_CHANNEL), contains("history"));
        verify(store, times(2)).progress(anyString(), anyInt(), any(), anyString());
    }

    @Test
    void completionDuringInitialSnapshotIsDeliveredAndCannotBeOverwrittenByStaleSnapshot() throws Exception {
        TaskEventService events = new TaskEventService(mock(StringRedisTemplate.class), new ObjectMapper(), mock(com.example.server.task.TaskStore.class));
        var mvc = MockMvcBuilders.standaloneSetup(new EventController(events)).build();
        MvcResult result = mvc.perform(get("/racing-events")).andReturn();
        mvc.perform(asyncDispatch(result));
        String body = result.getResponse().getContentAsString();
        assertTrue(body.contains("fresh completion"));
        assertFalse(body.contains("stale processing"));
    }

    @Test
    void completedSubscriberDoesNotRemoveAReopenedOrDifferentTaskStream() throws Exception {
        TaskEventService events = new TaskEventService(mock(StringRedisTemplate.class), new ObjectMapper(), mock(com.example.server.task.TaskStore.class));
        var mvc = MockMvcBuilders.standaloneSetup(new EventController(events)).build();
        MvcResult first = mvc.perform(get("/events").param("id", "")).andReturn();
        MvcResult learning = mvc.perform(get("/events").param("id", "other")).andReturn();
        events.publishAnalysis(7L, "goal", AnalysisScope.HISTORY, TaskStatus.completed("first result"), TaskStage.COMPLETED);
        mvc.perform(asyncDispatch(first));
        assertFalse(learning.getResponse().getContentAsString().contains("first result"));

        MvcResult reopened = mvc.perform(get("/events").param("id", "")).andReturn();
        events.publishAnalysis(7L, "goal", AnalysisScope.HISTORY, TaskStatus.completed("second result"), TaskStage.COMPLETED);
        mvc.perform(asyncDispatch(reopened));
        assertTrue(reopened.getResponse().getContentAsString().contains("second result"));
        events.publishAnalysis(7L, "goal", new AnalysisScope("other", null, null), TaskStatus.completed("learning result"), TaskStage.COMPLETED);
        mvc.perform(asyncDispatch(learning));
        assertTrue(learning.getResponse().getContentAsString().contains("learning result"));
    }

    @RestController
    static class EventController {
        private final TaskEventService events;
        EventController(TaskEventService events) { this.events = events; }
        @GetMapping(value = "/racing-events", produces = "text/event-stream")
        SseEmitter racingEvents() {
            return events.subscribe(7L, TaskEventService.ANALYSIS, "goal", AnalysisScope.HISTORY, () -> {
                events.publishAnalysis(7L, "goal", TaskStatus.completed("fresh completion"), TaskStage.COMPLETED);
                return TaskEvent.of(TaskStatus.of(TaskStatus.State.PROCESSING, "stale processing"), TaskStage.CONSUMING);
            });
        }
        @GetMapping(value = "/events", produces = "text/event-stream")
        SseEmitter events(@RequestParam String id) {
            return events.subscribe(7L, TaskEventService.ANALYSIS, "goal", new AnalysisScope(id, null, null),
                    TaskStatus.of(TaskStatus.State.PROCESSING, "running"), TaskStage.CONSUMING);
        }
    }
}
