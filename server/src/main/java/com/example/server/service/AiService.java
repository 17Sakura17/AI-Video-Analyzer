package com.example.server.service;

import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.example.server.dto.AgentFeedback;
import com.example.server.dto.SourceType;
import java.util.Objects;
import java.util.TreeMap;
import com.example.server.dto.AgentState;
import com.example.server.dto.AnalysisScope;
import com.example.server.dto.RouteDecision;
import com.example.server.dto.TaskStatus;
import com.example.server.dto.TaskStage;
import com.example.server.dto.VideoContext;
import com.example.server.dto.VideoEvidenceHit;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.utils.AnalysisTaskKeys;
import com.example.server.utils.DeepSeekUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** 视频分析的应用层入口，负责串起上下文构建、AgentLoop 和结果落库。 */
@Service
public class AiService {

    private static final Logger log = LoggerFactory.getLogger(AiService.class);
    /**
     * 等待同一视频上下文构建完成的窗口。ASR + 关键帧 OCR 是分钟级作业，取 5 分钟可以覆盖
     * 绝大多数并发争用；超出后不再本地死等，改由 RocketMQ 重投（见 resolveContext）。
     */
    private static final long CONTEXT_LOCK_WAIT_SECONDS = 300;
    /** 内容级归属索引的有效期，与结果复用键保持同一量级。 */
    private static final Duration CONTEXT_OWNER_TTL = Duration.ofDays(7);
    /** 追问历史在 Redis 中的前缀。 */
    private static final String FOLLOW_UP_HISTORY_KEY_PREFIX = "followup:history:";
    /** 每个视频最多保留的追问轮数。 */
    private static final int FOLLOW_UP_HISTORY_MAX = 10;
    /** 追问历史的保留时间。 */
    private static final Duration FOLLOW_UP_HISTORY_TTL = Duration.ofDays(7);

    private final MediaFileMapper mediaFileMapper;
    private final VideoContextService videoContextService;
    private final LongVideoContextService longVideoContextService;
    private final AgentLoopService agentLoopService;
    private final AgentCheckpointService checkpointService;
    private final AgentTelemetry telemetry;
    private final MediaService mediaService;
    private final TaskEventService taskEventService;
    private final RedissonClient redissonClient;
    private final StringRedisTemplate redisTemplate;
    private final DeepSeekUtils deepSeekUtils;
    private final AnalysisVersions versions;
    private final ObjectMapper objectMapper;

    public AiService(MediaFileMapper mediaFileMapper,
                     VideoContextService videoContextService,
                     LongVideoContextService longVideoContextService,
                     AgentLoopService agentLoopService,
                     AgentCheckpointService checkpointService,
                     AgentTelemetry telemetry,
                     MediaService mediaService,
                     TaskEventService taskEventService,
                     RedissonClient redissonClient,
                     StringRedisTemplate redisTemplate,
                     DeepSeekUtils deepSeekUtils,
                     ObjectMapper objectMapper, AnalysisVersions versions) {
        this.versions = versions;
        this.mediaFileMapper = mediaFileMapper;
        this.videoContextService = videoContextService;
        this.longVideoContextService = longVideoContextService;
        this.agentLoopService = agentLoopService;
        this.checkpointService = checkpointService;
        this.telemetry = telemetry;
        this.mediaService = mediaService;
        this.taskEventService = taskEventService;
        this.redissonClient = redissonClient;
        this.redisTemplate = redisTemplate;
        this.deepSeekUtils = deepSeekUtils;
        this.objectMapper = objectMapper;
    }

    public void asyncAnalyze(Long mediaId, String userGoal) {
        asyncAnalyze(mediaId, userGoal, AnalysisScope.HISTORY);
    }

    public void asyncAnalyze(Long mediaId, String userGoal, AnalysisScope scope) {
        AnalysisScope resolvedScope = scope == null ? AnalysisScope.HISTORY : scope;
        String traceId = telemetry.start(mediaId, userGoal, resolvedScope);
        telemetry.bind(traceId);
        TaskStage currentStage = TaskStage.VIDEO_CONTEXT;
        MediaFile mediaFile = mediaFileMapper.selectById(mediaId);
        if (mediaFile == null) {
            telemetry.flush(traceId);
            telemetry.clear();
            throw new IllegalArgumentException("media does not exist: " + mediaId);
        }

        try {
            AgentState agentState = checkpointService.loadResult(mediaId, userGoal, resolvedScope);
            if (agentState != null && agentState.result() != null) {
                persistResult(mediaFile, agentState, null);
                telemetry.increment(traceId, "checkpointHits", 1);
                return;
            }

            VideoContext videoContext = resolvedScope.sources(userGoal).video()
                    ? resolveContext(mediaFile, userGoal, traceId, resolvedScope)
                    : new VideoContext("sources", userGoal, List.of());
            currentStage = TaskStage.AGENT_LOOP;
            taskEventService.publishAnalysis(mediaId, userGoal, resolvedScope,
                    TaskStatus.of(TaskStatus.State.PROCESSING, "多模态上下文已就绪，Agent 开始分析"),
                    TaskStage.AGENT_LOOP);
            long agentStarted = System.nanoTime();
            try {
                agentState = agentLoopService.run(mediaId, videoContext, resolvedScope);
                telemetry.stage(traceId, TaskStage.AGENT_LOOP.name(), agentStarted, true);
            } catch (RuntimeException e) {
                telemetry.stage(traceId, TaskStage.AGENT_LOOP.name(), agentStarted, false);
                throw e;
            }
            persistResult(mediaFile, agentState, videoContext.transcriptText());
            log.info("agent_analysis_completed traceId={} mediaId={} rounds={}",
                    traceId, mediaId, agentState.round());
        } catch (Exception e) {
            try {
                checkpointService.saveFailure(mediaId, userGoal, resolvedScope, currentStage, e);
            } catch (RuntimeException checkpointError) {
                e.addSuppressed(checkpointError);
                log.error("agent_failure_checkpoint_write_failed traceId={} mediaId={}",
                        traceId, mediaId, checkpointError);
            }
            log.error("agent_analysis_failed traceId={} mediaId={}", traceId, mediaId, e);
            if (e instanceof AgentLoopService.BudgetExceededException budgetExceeded) {
                throw budgetExceeded;
            }
            throw new IllegalStateException("AI analysis failed", e);
        } finally {
            telemetry.flush(traceId);
            telemetry.clear();
        }
    }

    VideoContext resolveContext(MediaFile file, String goal, String trace, AnalysisScope scope) {
        return resolveContext(file, goal, trace, scope, null);
    }

    VideoContext resolveContext(MediaFile mediaFile, String userGoal, String traceId, AnalysisScope scope, LibraryBudget budget) {
        long id = mediaFile.getId();
        String hash = AnalysisTaskKeys.normalizeContentHash(id, mediaFile.getContentHash());
        String version = versions.context() + ":" + hash;
        String ownerKey = mediaFile.getUserId() + ":" + version;
        var requested = scope.sources(userGoal).sources();
        RLock contextLock = redissonClient.getLock(AnalysisTaskKeys.contextLock(hash));
        boolean locked = false;
        try {
            locked = contextLock.tryLock(CONTEXT_LOCK_WAIT_SECONDS, TimeUnit.SECONDS);
            if (!locked) throw new IllegalStateException("上下文仍在构建，请稍后重试");
            var current = mediaService.requireOwnedMedia(id, mediaFile.getUserId());
            if (!Objects.equals(current.getContentHash(), mediaFile.getContentHash()))
                throw new SecurityException("原片已变更");
            VideoContext existing = verifiedContext(mediaFile, version);
            Long shared = null;
            if (existing == null && !hash.startsWith("media-")) {
                shared = contextOwner(ownerKey);
                if (shared == null || shared == id) shared = mediaFileMapper.findContextOwner(mediaFile.getUserId(), hash, id);
                MediaFile owner = shared == null ? null : mediaFileMapper.selectById(shared);
                if (owner != null && Objects.equals(owner.getUserId(), mediaFile.getUserId())
                        && hash.equalsIgnoreCase(owner.getContentHash()) && "COMPLETED".equals(owner.getStatus())) {
                    var candidate = verifiedContext(owner, version);
                    if (candidate != null) {
                        existing = reusableContext(mediaFile.getFilePath(), candidate);
                        checkpointService.saveContext(id, existing, version);
                        telemetry.increment(traceId, "contextContentReuses", 1);
                    }
                }
            }
            var segments = existing == null ? List.<VideoContext.VideoSegment>of() : existing.segments();
            boolean speech = requested.contains(SourceType.ASR) && segments.stream().noneMatch(s -> !s.transcript().isBlank());
            boolean screen = requested.contains(SourceType.OCR) && segments.stream().noneMatch(s -> !s.evidenceFrames().isEmpty() || !s.ocrTexts().isEmpty());
            if (speech || screen) {
                taskEventService.publishAnalysis(id, userGoal, scope, TaskStatus.of(TaskStatus.State.PROCESSING,
                        "正在提取所需的语音和画面"), TaskStage.VIDEO_CONTEXT);
                VideoContext added;
                try {
                    added = videoContextService.build(mediaFile.getFilePath(), userGoal, traceId, speech, screen);
                } catch (IllegalStateException failure) {
                    // A failed supplemental branch must not erase an already usable modality.
                    boolean usable = segments.stream().anyMatch(s ->
                            (requested.contains(SourceType.ASR) && SourceSupport.usable(s.transcript()))
                            || (requested.contains(SourceType.OCR) && s.ocrTexts().stream().anyMatch(SourceSupport::usable)));
                    if (!usable || Thread.currentThread().isInterrupted()) throw failure;
                    log.warn("supplementary_modality_unavailable mediaId={}", id, failure);
                    var partial = existing.withGoal(userGoal);
                    longVideoContextService.ensureIndex(id, partial, shared, budget);
                    return partial;
                }
                existing = combine(existing, added);
                try { checkpointService.saveContext(id, existing, version); }
                catch (RuntimeException e) { videoContextService.deleteEvidenceFrames(added); throw e; }
                shared = null;
            } else telemetry.increment(traceId, "contextCheckpointHits", 1);
            rememberContextOwner(ownerKey, id);
            var context = existing.withGoal(userGoal);
            longVideoContextService.ensureIndex(id, context, shared, budget);
            return context;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待视频上下文构建锁被中断", e);
        } finally {
            if (locked && contextLock.isHeldByCurrentThread()) contextLock.unlock();
        }
    }

    private VideoContext verifiedContext(MediaFile file, String version) {
        String saved = checkpointService.contentVersion(file.getId());
        if (saved != null && !version.equals(saved)) return null;
        VideoContext context = checkpointService.loadContext(file.getId());
        return context != null && context.source().equals(file.getFilePath()) ? context : null;
    }

    static VideoContext combine(VideoContext previous, VideoContext added) {
        if (previous == null) return added;
        var segments = new TreeMap<Long, VideoContext.VideoSegment>();
        previous.segments().forEach(s -> segments.put(s.startMs(), s));
        added.segments().forEach(s -> segments.merge(s.startMs(), s, (a, b) -> new VideoContext.VideoSegment(
                a.startMs(), Math.max(a.endMs(), b.endMs()), b.transcript().isBlank() ? a.transcript() : b.transcript(),
                b.ocrTexts().isEmpty() ? a.ocrTexts() : b.ocrTexts(),
                b.evidenceFrames().isEmpty() ? a.evidenceFrames() : b.evidenceFrames())));
        // 补充某个来源时只替换该来源的缺失记录，保留另一来源的原有提示。
        boolean speech = added.segments().stream().anyMatch(s -> !s.transcript().isBlank());
        boolean screen = added.segments().stream().anyMatch(s -> !s.evidenceFrames().isEmpty() || !s.ocrTexts().isEmpty());
        var gaps = new java.util.ArrayList<>(previous.gaps());
        gaps.removeIf(g -> g.source() == SourceType.ASR ? speech : screen);
        gaps.addAll(added.gaps());
        return new VideoContext(added.source(), added.userGoal(), List.copyOf(segments.values()),
                List.of(), "", gaps);
    }

    private Long contextOwner(String contentHash) {
        try {
            String value = redisTemplate.opsForValue().get(AnalysisTaskKeys.contextOwner(contentHash));
            return value == null ? null : Long.valueOf(value);
        } catch (NumberFormatException e) {
            redisTemplate.delete(AnalysisTaskKeys.contextOwner(contentHash));
            return null;
        } catch (RuntimeException e) {
            // 复用只是省钱优化，Redis 故障时退回正常构建，不能因此让分析失败。
            log.warn("context_owner_read_failed contentHash={}", contentHash, e);
            return null;
        }
    }

    private void rememberContextOwner(String contentHash, Long mediaId) {
        try {
            redisTemplate.opsForValue().set(
                    AnalysisTaskKeys.contextOwner(contentHash),
                    String.valueOf(mediaId),
                    CONTEXT_OWNER_TTL);
        } catch (RuntimeException e) {
            log.warn("context_owner_write_failed contentHash={} mediaId={}", contentHash, mediaId, e);
        }
    }

    public String followUp(Long mediaId, String originalGoal, String question) {
        return followUp(mediaId, originalGoal, question, AnalysisScope.HISTORY);
    }

    public String followUp(Long mediaId,
                           String originalGoal,
                           String question,
                           AnalysisScope scope) {
        return followUpState(mediaId, originalGoal, question, scope).result().toMarkdown();
    }

    public AgentState followUpState(Long mediaId, String originalGoal, String question, AnalysisScope scope) {
        AnalysisScope resolvedScope = scope == null ? AnalysisScope.HISTORY : scope;
        VideoContext context = checkpointService.loadContext(mediaId);
        if (context == null) throw new VideoContextNotReadyException();

        String traceId = telemetry.start(mediaId, question, resolvedScope);
        telemetry.bind(traceId);
        try {
            return agentLoopService.executeWithinBudget(() -> {
                var request = SourcePlan.request(question);
                var plan = request.fallback();
                // Old turns are free text. Their facts cannot be reliably separated by source.
                String priorGoal = request.restricted() ? null : originalGoal;
                AgentState previous = priorGoal == null
                        ? null : checkpointService.loadResult(mediaId, priorGoal, resolvedScope);
                String historyKey = followUpHistoryKey(mediaId, originalGoal, resolvedScope);
                List<String> history = request.restricted() ? List.of() : loadFollowUpHistory(historyKey, mediaId);
                String evidenceSummary = plan.online() ? "" : retrieveEvidenceWithFunctionCalling(mediaId, context, question, plan);
                String followUpGoal = contextualQuestion(priorGoal, previous, question, history, evidenceSummary);
                VideoContext followUpContext = context.withGoal(followUpGoal);
                var route = new RouteDecision(RouteDecision.Strategy.PEC, plan.sources());
                AgentState answer = agentLoopService.run(
                        mediaId, followUpContext, new AnalysisScope(AnalysisTaskKeys.goalDigest(historyKey + followUpGoal), null, route));
                if (!plan.online()) saveFollowUpHistory(historyKey, mediaId, question, answer.result().toMarkdown());
                return answer;
            });
        } finally {
            telemetry.flush(traceId);
            telemetry.clear();
        }
    }

    public VideoChunkingService.Report rebuildChunks(Long id, ChunkSettings.Strategy strategy) {
        return longVideoContextService.rebuild(id, strategy);
    }

    public List<VideoEvidenceHit> searchEvidence(Long mediaId, String query, SourcePlan plan) {
        VideoContext context = plan.video() ? checkpointService.loadContext(mediaId) : null;
        if (plan.video() && context == null) throw new VideoContextNotReadyException();

        String traceId = telemetry.start(mediaId, query);
        telemetry.bind(traceId);
        long started = System.nanoTime();
        try {
            VideoContext searchContext = context == null
                    ? new VideoContext("media:" + mediaId, query, List.of())
                    : new VideoContext(context.source(), query, context.segments());
            List<VideoEvidenceHit> hits =
                    longVideoContextService.searchEvidence(mediaId, searchContext, plan);
            telemetry.stage(traceId, TaskStage.RETRIEVAL.name(), started, true);
            return hits;
        } catch (RuntimeException e) {
            telemetry.stage(traceId, TaskStage.RETRIEVAL.name(), started, false);
            throw e;
        } finally {
            telemetry.flush(traceId);
            telemetry.clear();
        }
    }

    public void stageRevision(AgentFeedback feedback) {
        stageRevision(feedback, AnalysisScope.HISTORY);
    }

    public void stageRevision(AgentFeedback feedback, AnalysisScope scope) {
        AnalysisScope resolvedScope = scope == null ? AnalysisScope.HISTORY : scope;
        AgentFeedback normalized = feedback.normalized();
        checkpointService.saveFeedback(normalized);

        String goal = normalized.correctedGoal() == null || normalized.correctedGoal().isBlank()
                ? normalized.goal()
                : normalized.correctedGoal().trim();
        AgentState.AgentPlan correctedPlan = normalized.correctedTasks().isEmpty()
                ? null
                : new AgentState.AgentPlan(goal, normalized.correctedTasks());
        SourcePlan route = resolvedScope.sources(goal);
        if (correctedPlan != null && route.online()) {
            correctedPlan = correctedPlan.routed(route.sources(),
                    longVideoContextService.sourceVersion(normalized.mediaId(), route));
        }
        checkpointService.stageRevision(normalized.mediaId(), goal, resolvedScope, correctedPlan);
    }

    public String revisionGoal(AgentFeedback feedback) {
        AgentFeedback normalized = feedback.normalized();
        return normalized.correctedGoal() == null || normalized.correctedGoal().isBlank()
                ? normalized.goal()
                : normalized.correctedGoal();
    }

    public void cancelStagedRevision(Long mediaId, String goal) {
        cancelStagedRevision(mediaId, goal, AnalysisScope.HISTORY);
    }

    public void cancelStagedRevision(Long mediaId, String goal, AnalysisScope scope) {
        checkpointService.cancelStagedRevision(mediaId, goal, scope);
    }

    public boolean reuseResult(Long mediaId, Long sourceMediaId, AgentState state) {
        return reuseResult(mediaId, sourceMediaId, state, AnalysisScope.HISTORY);
    }

    public boolean reuseResult(Long mediaId, Long sourceMediaId, AgentState state, AnalysisScope scope) {
        MediaFile mediaFile = mediaFileMapper.selectById(mediaId);
        if (mediaFile == null) throw new IllegalArgumentException("media does not exist: " + mediaId);

        if (!mediaId.equals(sourceMediaId) && (SourcePlan.legacy(state.goal()).online()
                || (state.plan() != null && !state.plan().snapshot().isEmpty()))) return false;
        if (!mediaId.equals(sourceMediaId)) {
            var original = mediaFileMapper.selectById(sourceMediaId);
            if (original == null || mediaFile.getUserId() == null || !mediaFile.getUserId().equals(original.getUserId())
                    || !"COMPLETED".equals(original.getStatus()) || !"COMPLETED".equals(mediaFile.getStatus())
                    || !AnalysisTaskKeys.normalizeContentHash(mediaId, mediaFile.getContentHash()).equals(
                    AnalysisTaskKeys.normalizeContentHash(sourceMediaId, original.getContentHash()))) return false;
        }
        VideoContext sourceContext = checkpointService.loadContext(sourceMediaId);
        if (sourceContext == null) return false;
        if (!mediaId.equals(sourceMediaId)) {
            checkpointService.saveContext(mediaId, reusableContext(mediaFile.getFilePath(), sourceContext));
        }
        checkpointService.saveResult(mediaId, new AgentState(
                state.goal(), state.plan(), state.result(), state.critique(), state.round()), scope);
        persistResult(mediaFile, state, null);
        return true;
    }

    private VideoContext reusableContext(String targetSource, VideoContext sourceContext) {
        return new VideoContext(targetSource, "", sourceContext.segments().stream()
                .map(segment -> new VideoContext.VideoSegment(
                        segment.startMs(),
                        segment.endMs(),
                        segment.transcript(),
                        segment.ocrTexts(),
                        segment.evidenceFrames().isEmpty()
                                ? java.util.List.of()
                                : java.util.List.of(targetSource + "#timestampMs=" + segment.startMs())))
                .toList(), List.of(), "", sourceContext.gaps());
    }

    private String contextualQuestion(String originalGoal, AgentState previous, String question, List<String> history, String evidenceSummary) {
        StringBuilder sb = new StringBuilder("这是对同一视频的继续追问。请依据本次允许使用的证据回答当前问题。\n");
        if (originalGoal != null && !originalGoal.isBlank()) {
            sb.append("原始目标：").append(originalGoal).append("\n");
        }
        if (previous != null && previous.result() != null) {
            String previousResult = previous.result().toMarkdown();
            if (previousResult.length() > 4_000) previousResult = previousResult.substring(0, 4_000);
            sb.append("已有分析：").append(previousResult).append("\n");
        }
        if (history != null && !history.isEmpty()) {
            sb.append("历史对话：\n");
            for (String item : history) {
                sb.append(item).append("\n");
            }
        }
        if (evidenceSummary != null && !evidenceSummary.isBlank()) {
            sb.append("Function Calling 检索到的证据：\n").append(evidenceSummary).append("\n");
        }
        sb.append("当前追问：").append(question);
        return sb.toString();
    }

    private List<String> loadFollowUpHistory(String key, Long mediaId) {
        try {
            List<String> history = redisTemplate.opsForList().range(key, 0, FOLLOW_UP_HISTORY_MAX - 1);
            return history == null ? List.of() : history;
        } catch (Exception e) {
            log.warn("读取追问历史失败 mediaId={}", mediaId, e);
            return List.of();
        }
    }

    private void saveFollowUpHistory(String key, Long mediaId, String question, String answer) {
        try {
            String entry = "问：" + question + "\n答：" + answer;
            redisTemplate.opsForList().rightPush(key, entry);
            redisTemplate.opsForList().trim(key, -FOLLOW_UP_HISTORY_MAX, -1);
            redisTemplate.expire(key, FOLLOW_UP_HISTORY_TTL);
        } catch (Exception e) {
            log.warn("保存追问历史失败 mediaId={}", mediaId, e);
        }
    }

    private String followUpHistoryKey(Long mediaId, String originalGoal, AnalysisScope scope) {
        String scopedGoal = originalGoal == null || originalGoal.isBlank()
                ? "__FOLLOW_UP_WITHOUT_ORIGINAL_GOAL__"
                : originalGoal;
        return FOLLOW_UP_HISTORY_KEY_PREFIX + mediaId + ":"
                + AnalysisTaskKeys.goalDigest(scopedGoal, scope);
    }

    /**
     * 轻量 Function Calling：让模型通过 searchEvidence 工具检索视频证据，
     * 再把检索结果摘要返回给上层。任何异常都不会阻断追问主流程。
     */
    private String retrieveEvidenceWithFunctionCalling(Long mediaId, VideoContext context, String question, SourcePlan plan) {
        try {
            ToolSpecification searchTool = ToolSpecification.builder()
                    .name("searchEvidence")
                    .description("在视频的时间轴证据中检索与问题相关的片段，返回时间戳、语音文字和 OCR 文本。")
                    .parameters(JsonObjectSchema.builder()
                            .addStringProperty("query", "检索关键词或问题描述")
                            .required("query")
                            .build())
                    .build();

            String systemPrompt = """
                    你是视频证据检索助手。根据用户的追问，调用 searchEvidence 工具检索相关视频证据。
                    如果一次检索不够，可以多次调用。最后用简短中文总结检索到的证据要点。
                    """;
            String userPrompt = "当前追问：" + question;

            return deepSeekUtils.chatWithTools(
                    "FOLLOW_UP_RETRIEVAL",
                    systemPrompt,
                    userPrompt,
                    List.of(searchTool),
                    arguments -> {
                        String query = extractQuery(arguments);
                        VideoContext searchContext = new VideoContext(
                                context.source(), query, context.segments());
                        List<VideoEvidenceHit> hits = longVideoContextService.searchEvidence(mediaId, searchContext, plan);
                        return formatHits(hits);
                    },
                    3
            );
        } catch (AgentExecutionBudget.DeadlineExceededException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Function Calling 检索证据失败，跳过增强检索 mediaId={}", mediaId, e);
            return "";
        }
    }

    private String extractQuery(String arguments) {
        try {
            JsonNode node = objectMapper.readTree(arguments);
            JsonNode query = node.get("query");
            return query == null ? "" : query.asText();
        } catch (Exception e) {
            log.warn("解析 searchEvidence 参数失败: {}", arguments, e);
            return "";
        }
    }

    private String formatHits(List<VideoEvidenceHit> hits) {
        if (hits == null || hits.isEmpty()) {
            return "未检索到相关证据";
        }
        StringBuilder sb = new StringBuilder();
        int limit = Math.min(hits.size(), 5);
        for (int i = 0; i < limit; i++) {
            VideoEvidenceHit hit = hits.get(i);
            sb.append(i + 1).append(". [")
                    .append(hit.startMs()).append("ms-").append(hit.endMs()).append("ms] ")
                    .append(hit.snippet() == null ? "" : hit.snippet()).append("\n");
            if (hit.transcript() != null && !hit.transcript().isBlank()) {
                sb.append("语音：").append(hit.transcript()).append("\n");
            }
            if (hit.ocrTexts() != null && !hit.ocrTexts().isEmpty()) {
                sb.append("OCR：").append(String.join(" ", hit.ocrTexts())).append("\n");
            }
        }
        return sb.toString();
    }

    private void persistResult(MediaFile mediaFile, AgentState agentState, String transcript) {
        if (agentState.result() == null) throw new IllegalStateException("Agent 未生成分析结果");
        MediaFile update = new MediaFile();
        update.setId(mediaFile.getId());
        if (agentState.plan() == null || agentState.plan().snapshot().isEmpty()) {
            update.setAiSummary(agentState.result().toMarkdown());
            mediaFileMapper.updateById(update);
        }
        // Do not write back the stale transcript loaded before the long-running analysis.
        // Preserve the existing analysis-to-transcript behavior without overwriting
        // a separate transcription that completed while the Agent was running.
        if (transcript != null && !transcript.isBlank()) {
            MediaFile transcriptUpdate = new MediaFile();
            transcriptUpdate.setTranscriptText(transcript);
            mediaFileMapper.update(transcriptUpdate, new UpdateWrapper<MediaFile>()
                    .eq("id", mediaFile.getId())
                    .and(query -> query.isNull("transcript_text").or().eq("transcript_text", "")));
        }
        mediaService.invalidateUserList(mediaFile.getUserId());
    }
}
