package com.example.server.service;

import com.example.server.dto.*;
import com.example.server.task.*;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class AnalysisWorker implements TaskRunner.Handler {
    private final AnalysisDispatchService dispatch;
    private final AiService ai;
    private final AgentCheckpointService checkpoints;
    private final FailedAnalysisTaskService failures;
    private final LibraryAnalysisService library;
    private final StrategyRouter router;
    private final TaskStages stages;
    private final TaskQueue queue;

    public AnalysisWorker(AnalysisDispatchService dispatch, AiService ai, AgentCheckpointService checkpoints,
                          FailedAnalysisTaskService failures, LibraryAnalysisService library,
                          StrategyRouter router, TaskStages stages, TaskQueue queue) {
        this.dispatch = dispatch;
        this.ai = ai;
        this.checkpoints = checkpoints;
        this.failures = failures;
        this.library = library;
        this.router = router;
        this.stages = stages;
        this.queue = queue;
    }

    @Override public VideoTask.Outcome execute(VideoTask task) {
        var request = dispatch.validate(task);
        queue.progress(task, TaskStage.CONSUMING, "正在选择推理策略及证据来源");
        if (request.library() != null) return library.run(task, request);
        long id = request.media();
        String goal = request.goal();
        var route = stages.resume(task.key(), "route:v1", RouteDecision.class, () -> {
            var inputs = List.of(StrategyRouter.Input.of(id, dispatch.snapshot(id), true));
            var decision = router.route(goal, inputs, library.budget());
            return request.revision() == null ? decision
                    : new RouteDecision(RouteDecision.Strategy.PEC, decision.sources());
        });
        AnalysisScope scope = new AnalysisScope(task.key(), task.id(), route, task.attempts());
        dispatch.validate(task);
        AgentState result = checkpoints.loadResult(id, goal, scope);
        if (result == null) {
            if (request.revision() != null && checkpoints.loadPlan(id, goal, scope) == null) {
                ai.stageRevision(request.revision(), scope);
                if (!checkpoints.beginStagedRevision(id, goal, scope))
                    throw new IllegalStateException("修订任务状态不存在");
            }
            queue.progress(task, TaskStage.VIDEO_CONTEXT, "正在准备所需证据");
            ai.asyncAnalyze(id, goal, scope);
            result = checkpoints.loadResult(id, goal, scope);
        }
        if (result == null || result.result() == null) throw new IllegalStateException("分析结果未保存");
        dispatch.validate(task);
        if (request.revision() != null) checkpoints.completeStagedRevision(id, goal, scope);
        boolean partial = result.critique() == null || !result.critique().passed()
                || result.result().partial();
        return new VideoTask.Outcome(result, partial, partial ? "部分证据不足，请核对来源说明" : "分析完成");
    }

    @Override public boolean reusable(VideoTask task) {
        try {
            dispatch.validate(task);
            return task.result() != null;
        } catch (IllegalArgumentException | SecurityException | java.util.NoSuchElementException invalid) {
            return false;
        }
    }

    @Override public void failed(VideoTask task, Throwable error) {
        failures.record(task, error);
    }
}
