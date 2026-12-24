package com.example.server.service;

import com.example.server.dto.*;
import com.example.server.task.*;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Service
public class AnalysisStatusService {
    private final AgentCheckpointService checkpoints;
    private final AnalysisDispatchService dispatch;
    private final TaskStore store;
    private final TaskEventService events;

    public AnalysisStatusService(AgentCheckpointService checkpoints, AnalysisDispatchService dispatch,
                                 TaskStore store, TaskEventService events) {
        this.checkpoints = checkpoints;
        this.dispatch = dispatch;
        this.store = store;
        this.events = events;
    }

    public TaskEvent current(long user, long media, String goal, String id) {
        VideoTask task = dispatch.single(user, media, goal, id);
        if (task == null) {
            var state = checkpoints.loadResult(media, goal);
            return state == null ? TaskEvent.of(TaskStatus.of(TaskStatus.State.NOT_STARTED, "尚未提交"), null)
                    : TaskEvent.of(TaskStatus.completed(state), TaskStage.COMPLETED);
        }
        if (task.result() == null) return task.event();
        AgentState result = store.decode(task.result(), AgentState.class);
        return new TaskEvent(task.event().state(), TaskStatus.completed(result).result(),
                task.event().message(), task.event().stage());
    }

    public SseEmitter subscribe(long user, long media, String goal, String id) {
        var task = dispatch.single(user, media, goal, id);
        String key = task == null ? "history-" + media : task.id();
        return events.subscribeTask(key, () -> current(user, media, goal, key.startsWith("history-") ? null : key));
    }
}
