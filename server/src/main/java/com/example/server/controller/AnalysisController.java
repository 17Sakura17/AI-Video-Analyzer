package com.example.server.controller;

import com.example.server.common.ErrorCode;
import com.example.server.common.Result;
import com.example.server.dto.AgentFeedback;
import com.example.server.dto.AgentState;
import com.example.server.dto.AnalysisScope;
import com.example.server.service.AnalysisDispatchService.Receipt;
import com.example.server.task.VideoTask;
import com.example.server.dto.TaskEvent;
import com.example.server.dto.VideoEvidenceHit;
import com.example.server.entity.MediaFile;
import com.example.server.exception.BusinessException;
import com.example.server.service.AgentCheckpointService;
import com.example.server.service.FactCheckService;
import com.example.server.service.LibraryAnalysisService;
import com.example.server.service.AnalysisDispatchService;
import com.example.server.service.AnalysisStatusService;
import com.example.server.service.AgentEvaluationService;
import com.example.server.service.AgentTelemetry;
import com.example.server.service.AiService;
import com.example.server.service.ChunkSettings;
import com.example.server.service.VideoChunkingService;
import com.example.server.dto.SourceType;
import com.example.server.service.SourcePlan;
import com.example.server.service.AuthService;
import com.example.server.service.MediaService;
import com.example.server.service.TaskEventService;
import com.example.server.service.VideoContextNotReadyException;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Supplier;

@RestController
@RequestMapping("/analysis")
public class AnalysisController {

    private static final int MAX_GOAL_LENGTH = 500;

    private final AiService aiService;
    private final AnalysisDispatchService dispatchService;
    private final AgentCheckpointService checkpointService;
    private final AgentEvaluationService evaluationService;
    private final AgentTelemetry telemetry;
    private final MediaService mediaService;
    private final TaskEventService taskEventService;
    private final AnalysisStatusService statusService;
    private final Executor aiTaskExecutor;
    private final FactCheckService checks;
    private final LibraryAnalysisService libraries;

    public AnalysisController(AiService aiService,
                              AnalysisDispatchService dispatchService,
                              AgentCheckpointService checkpointService,
                              AgentEvaluationService evaluationService,
                              AgentTelemetry telemetry,
                              MediaService mediaService,
                              TaskEventService taskEventService,
                              AnalysisStatusService statusService,
                              FactCheckService checks, LibraryAnalysisService libraries,
                              @Qualifier("aiTaskExecutor") Executor aiTaskExecutor) {
        this.checks = checks;
        this.libraries = libraries;
        this.aiService = aiService;
        this.dispatchService = dispatchService;
        this.checkpointService = checkpointService;
        this.evaluationService = evaluationService;
        this.telemetry = telemetry;
        this.mediaService = mediaService;
        this.taskEventService = taskEventService;
        this.statusService = statusService;
        this.aiTaskExecutor = aiTaskExecutor;
    }

    @PostMapping("/ai")
    public ResponseEntity<Result<Receipt>> aiAnalyze(
            @RequestParam Long id,
            @RequestParam(defaultValue = "理解视频核心内容并生成结构化分析报告") String goal,
            @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
        String normalizedGoal = normalizeText(goal, "分析目标");
        MediaFile mediaFile = mediaService.requireOwnedMedia(id, userId);
        return submissionResponse(dispatchService.submit(mediaFile, normalizedGoal, null));
    }

    public record CheckRequest(Long id, String goal, String taskId, Long library, String job, boolean readOnly) {}

    // Triggered separately after the original SSE terminal event, including checkpoint hits.
    @PostMapping("/fact-check")
    public CompletableFuture<Result<String>> factCheck(
            @RequestBody CheckRequest request, @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
        return runInteractive(() -> {
            if (request.library() != null && request.job() != null) {
                var job = libraries.status(userId, request.library(), request.job());
                if (job.answer() == null) throw new IllegalArgumentException("分析尚未完成");
                String result = checks.library(userId, request.library(), job, request.readOnly());
                libraries.status(userId, request.library(), request.job());
                return result;
            }
            if (request.id() == null) throw new IllegalArgumentException("缺少视频编号");
            mediaService.requireOwnedMedia(request.id(), userId);
            String goal = normalizeText(request.goal(), "分析目标");
            var scope = dispatchService.scope(userId, request.id(), goal, request.taskId());
            var state = checkpointService.loadResult(request.id(), goal, scope);
            if (state == null || state.result() == null) throw new IllegalArgumentException("原回答不可用");
            String result = checks.single(userId, request.id(), goal, scope, state, request.readOnly());
            mediaService.requireOwnedMedia(request.id(), userId);
            if (!state.equals(checkpointService.loadResult(request.id(), goal, scope)))
                throw new IllegalArgumentException("原回答已变更");
            return result;
        });
    }

    @PostMapping("/follow-up")
    public CompletableFuture<Result<String>> followUp(
            @RequestParam Long id,
            @RequestParam String question,
            @RequestParam(defaultValue = "false") boolean factCheck,
            @RequestParam(required = false) String goal,
            @RequestParam(required = false) String taskId,
            @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
        String normalizedQuestion = normalizeText(question, "追问内容");
        String normalizedGoal = goal == null || goal.isBlank()
                ? null : normalizeText(goal, "原始分析目标");
        mediaService.requireOwnedMedia(id, userId);
        requireVideoContext(id);
        dispatchService.requireAiQuota(userId);
        AnalysisScope analysisScope = dispatchService.scope(userId, id, normalizedGoal, taskId);
        if (factCheck) return runInteractive(() -> {
            var state = aiService.followUpState(id, normalizedGoal, normalizedQuestion, analysisScope);
            return state.result().toMarkdown() + checks.single(userId, id, normalizedQuestion, analysisScope, state, false);
        });
        return runInteractive(() -> aiService.followUp(
                id, normalizedGoal, normalizedQuestion, analysisScope));
    }

    @PostMapping("/rebuild-chunks")
    public CompletableFuture<Result<VideoChunkingService.Report>> rebuildChunks(
            @RequestParam Long id, @RequestParam ChunkSettings.Strategy strategy,
            @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
        mediaService.requireOwnedMedia(id, userId);
        requireVideoContext(id);
        dispatchService.requireAiQuota(userId);
        return runInteractive(() -> aiService.rebuildChunks(id, strategy));
    }

    @GetMapping("/evidence-search")
    public CompletableFuture<Result<List<VideoEvidenceHit>>> searchEvidence(
            @RequestParam Long id,
            @RequestParam String query,
            @RequestParam(required = false) java.util.Set<SourceType> sources,
            @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
        mediaService.requireOwnedMedia(id, userId);
        String normalizedQuery = normalizeText(query, "检索问题");
        SourcePlan plan = sources == null ? SourcePlan.fallback(normalizedQuery) : new SourcePlan(sources, false);
        if (plan.video()) requireVideoContext(id);
        dispatchService.requireAiQuota(userId);
        return runInteractive(() -> aiService.searchEvidence(id, normalizedQuery, plan));
    }

    @PostMapping("/agent-feedback")
    public Result<Void> agentFeedback(
            @Valid @RequestBody AgentFeedback feedback,
            @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
        ensureRating(feedback);
        mediaService.requireOwnedMedia(feedback.mediaId(), userId);
        checkpointService.saveFeedback(
                feedback.normalized());
        return Result.ok();
    }

    @PostMapping("/agent-revise")
    public ResponseEntity<Result<Receipt>> reviseAgentResult(
            @Valid @RequestBody AgentFeedback feedback,
            @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
        ensureRating(feedback);
        MediaFile mediaFile = mediaService.requireOwnedMedia(feedback.mediaId(), userId);
        String revisedGoal = aiService.revisionGoal(feedback);
        return submissionResponse(dispatchService.submit(mediaFile, revisedGoal, feedback));
    }

    @GetMapping("/agent-feedback")
    public Result<List<AgentFeedback>> agentFeedback(
            @RequestParam Long id,
            @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
        mediaService.requireOwnedMedia(id, userId);
        return Result.ok(checkpointService.loadFeedback(id));
    }

    @GetMapping("/agent-plan")
    public Result<AgentState.AgentPlan> agentPlan(
            @RequestParam Long id,
            @RequestParam String goal,
            @RequestParam(required = false) String taskId,
            @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
        mediaService.requireOwnedMedia(id, userId);
        return Result.ok(checkpointService.loadPlan(
                id, normalizeText(goal, "分析目标"), dispatchService.scope(userId, id, normalizeText(goal, "分析目标"), taskId)));
    }

    /** Read-only namespaces used before unified task IDs. Never accepted on submission. */
    @GetMapping("/history")
    public Result<java.util.Map<String, AgentState>> history(@RequestParam Long id, @RequestParam String goal,
            @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
        mediaService.requireOwnedMedia(id, userId);
        String normalized = normalizeText(goal, "分析目标");
        var entries = new java.util.LinkedHashMap<String, AgentState>();
        for (String archive : List.of("GENERAL", "LEARNING", "REVIEW", "CREATION")) {
            AnalysisScope scope = "GENERAL".equals(archive) ? AnalysisScope.HISTORY : new AnalysisScope(archive, null, null);
            AgentState state = checkpointService.loadResult(id, normalized, scope);
            if (state != null) entries.put(archive, state);
        }
        return Result.ok(entries);
    }

    @GetMapping("/analysis-status")
    public Result<TaskEvent> analysisStatus(
            @RequestParam Long id,
            @RequestParam String goal,
            @RequestParam(required = false) String taskId,
            @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
        mediaService.requireOwnedMedia(id, userId);
        String normalizedGoal = normalizeText(goal, "分析目标");
        return Result.ok(statusService.current(userId, id, normalizedGoal, taskId));
    }

    @GetMapping(value = "/analysis-events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter analysisEvents(
            @RequestParam Long id,
            @RequestParam String goal,
            @RequestParam(required = false) String taskId,
            @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
        mediaService.requireOwnedMedia(id, userId);
        String normalizedGoal = normalizeText(goal, "分析目标");
        return statusService.subscribe(userId, id, normalizedGoal, taskId);
    }

    @GetMapping("/agent-evaluation")
    public Result<Map<String, Object>> agentEvaluation(
            @RequestParam Long id,
            @RequestParam String goal,
            @RequestParam(required = false) String taskId,
            @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
        mediaService.requireOwnedMedia(id, userId);
        return Result.ok(evaluationService.evaluate(
                id, normalizeText(goal, "分析目标"), dispatchService.scope(userId, id, normalizeText(goal, "分析目标"), taskId)));
    }

    @GetMapping("/agent-trace")
    public Result<Map<String, Object>> agentTrace(
            @RequestParam Long id,
            @RequestParam String goal,
            @RequestParam(required = false) String taskId,
            @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
        mediaService.requireOwnedMedia(id, userId);
        return Result.ok(telemetry.latest(
                id, normalizeText(goal, "分析目标"), dispatchService.scope(userId, id, normalizeText(goal, "分析目标"), taskId)));
    }

    /**
     * 请求参数的规整 + 校验：既做 trim 归一（结果参与幂等 key 计算，不能省），
     * 又限制长度。请求体（DTO）改用 Bean Validation，参数这里保留是因为它承担了归一职责。
     */
    private String normalizeText(String value, String field) {
        if (value == null || value.isBlank() || value.length() > MAX_GOAL_LENGTH) {
            throw new IllegalArgumentException(field + "不能为空且不能超过 " + MAX_GOAL_LENGTH + " 字");
        }
        return value.trim();
    }

    private void ensureRating(AgentFeedback feedback) {
        Integer rating = feedback.rating();
        if (rating != null && rating != -1 && rating != 1) {
            throw new BusinessException(ErrorCode.INVALID_ARGUMENT, "rating 只能是 -1 或 1");
        }
    }

    private void requireVideoContext(Long mediaId) {
        if (checkpointService.loadContext(mediaId) == null) {
            throw new VideoContextNotReadyException();
        }
    }

    private <T> CompletableFuture<Result<T>> runInteractive(Supplier<T> action) {
        try {
            return CompletableFuture.supplyAsync(() -> Result.ok(action.get()), aiTaskExecutor);
        } catch (RejectedExecutionException e) {
            throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "AI 请求较多，请稍后再试");
        }
    }

    /**
     * 异步任务受理返回 202 Accepted：明确告诉客户端“已接单、结果稍后轮询/订阅”，
     * 与同步完成的 200 区分开，便于前端区分“已完成”“已受理”“需重试”三种状态。
     */
    private ResponseEntity<Result<Receipt>> submissionResponse(VideoTask task) {
        var receipt = Result.ok(new Receipt(task.id(), task.event()));
        return task.terminal() ? ResponseEntity.ok(receipt) : ResponseEntity.accepted().body(receipt);
    }
}
