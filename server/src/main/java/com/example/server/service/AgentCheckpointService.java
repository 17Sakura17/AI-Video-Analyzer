package com.example.server.service;

import com.example.server.dto.AgentState;
import com.example.server.source.ApprovedSources;
import com.example.server.dto.AgentFeedback;
import com.example.server.dto.AnalysisScope;
import com.example.server.dto.TaskStage;
import com.example.server.dto.VideoChunk;
import com.example.server.dto.VideoContext;
import com.example.server.repository.AgentCheckpointRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.example.server.utils.AnalysisTaskKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
public class AgentCheckpointService {

    private static final Logger log = LoggerFactory.getLogger(AgentCheckpointService.class);
    private static final int MAX_FEEDBACK_SAMPLES = 200;
    private static final Duration FEEDBACK_TTL = Duration.ofDays(30);

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final AgentCheckpointRepository checkpointRepository;

    private final ApprovedSources approved;

    public AgentCheckpointService(StringRedisTemplate redisTemplate,
                                  ObjectMapper objectMapper,
                                  AgentCheckpointRepository checkpointRepository, ApprovedSources approved) {
        this.approved = approved;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.checkpointRepository = checkpointRepository;
    }

    public VideoContext loadContext(Long mediaId) {
        return checkpointRepository.readPersistent(mediaId, mediaCheckpoint("context"), new TypeReference<>() {});
    }

    public AgentState loadResult(Long mediaId, String goal) {
        return loadResult(mediaId, goal, AnalysisScope.HISTORY);
    }

    public AgentState loadResult(Long mediaId, String goal, AnalysisScope scope) {
        AgentState state = checkpointRepository.read(mediaId, goalCheckpoint(goal, scope, "result"), goalKey(mediaId, goal, scope),
                "result", AgentState.class);
        return state != null && current(mediaId, goal, scope, state.plan()) ? state : null;
    }

    private boolean current(Long id, String goal, AnalysisScope scope, AgentState.AgentPlan plan) {
        SourcePlan route;
        if (scope.route() != null) route = scope.route().plan();
        else if (scope.key().isEmpty() || plan == null || plan.sources().isEmpty()) route = SourcePlan.legacy(goal);
        else route = new SourcePlan(Set.copyOf(plan.sources()), false);
        if (!route.online()) return plan == null || plan.snapshot().isEmpty();
        // An online request may legitimately fall back to video-only evidence. In that case
        // the saved snapshot is empty; it is still reusable until online data actually appears.
        return plan != null && plan.snapshot().equals(approved.version(id, route));
    }

    public AgentState.AgentPlan loadPlan(Long mediaId, String goal) {
        return loadPlan(mediaId, goal, AnalysisScope.HISTORY);
    }

    public AgentState.AgentPlan loadPlan(Long mediaId, String goal, AnalysisScope scope) {
        AgentState.AgentPlan plan = checkpointRepository.read(mediaId, goalCheckpoint(goal, scope, "plan"), goalKey(mediaId, goal, scope),
                "plan", AgentState.AgentPlan.class);
        return plan != null && current(mediaId, goal, scope, plan) ? plan : null;
    }

    public AgentState loadCriticState(Long mediaId, String goal) {
        return loadCriticState(mediaId, goal, AnalysisScope.HISTORY);
    }

    public AgentState loadCriticState(Long mediaId, String goal, AnalysisScope scope) {
        AgentState state = checkpointRepository.read(mediaId, goalCheckpoint(goal, scope, "criticState"), goalKey(mediaId, goal, scope),
                "criticState", AgentState.class);
        return state != null && current(mediaId, goal, scope, state.plan()) ? state : null;
    }

    public TaskStage loadStage(Long mediaId, String goal) {
        return loadStage(mediaId, goal, AnalysisScope.HISTORY);
    }

    public TaskStage loadStage(Long mediaId, String goal, AnalysisScope scope) {
        return checkpointRepository.readStage(
                mediaId, goalCheckpoint(goal, scope, "stage"), goalKey(mediaId, goal, scope));
    }

    public void saveStage(Long mediaId, String goal, TaskStage stage) {
        saveStage(mediaId, goal, AnalysisScope.HISTORY, stage);
    }

    public void saveStage(Long mediaId, String goal, AnalysisScope scope, TaskStage stage) {
        String key = goalKey(mediaId, goal, scope);
        checkpointRepository.writeStage(mediaId, goalCheckpoint(goal, scope, "stage"), key, stage);
        rememberGoalKey(mediaId, key);
    }

    public List<VideoChunk> loadChunks(Long mediaId) {
        List<VideoChunk> active = checkpointRepository.readPersistent(mediaId, "media:chunks:v2",
                new TypeReference<>() {});
        if (active != null) return active;
        return checkpointRepository.read(
                mediaId,
                mediaCheckpoint("chunks"),
                checkpointKey(mediaId),
                "chunks",
                new TypeReference<List<VideoChunk>>() { });
    }

    public String contentVersion(Long mediaId) {
        return checkpointRepository.readPersistent(mediaId, "media:context-version", new TypeReference<>() {});
    }

    @Transactional
    public void saveContext(Long mediaId, VideoContext context, String version) {
        checkpointRepository.writePersistent(mediaId, "media:context-version", version);
        saveContext(mediaId, context);
    }

    public void saveChunks(Long id, List<VideoChunk> chunks) {
        checkpointRepository.writePersistent(id, "media:chunks:v2", chunks);
    }

    public void saveContext(Long mediaId, VideoContext context) {
        VideoContext reusableContext = new VideoContext(context.source(), "", context.segments(),
                List.of(), "", context.gaps());
        checkpointRepository.write(mediaId, mediaCheckpoint("context"), mediaCheckpoint("stage"),
                checkpointKey(mediaId), "context", TaskStage.CONTEXT_COMPLETED, reusableContext);
    }

    public Map<String, List<Double>> loadWindowVectors(Long mediaId) {
        Map<String, List<Double>> vectors = checkpointRepository.readPersistent(mediaId,
                "media:windows:v1", new TypeReference<>() {});
        return vectors == null ? Map.of() : vectors;
    }

    @Transactional
    public void publishChunks(Long mediaId, VideoChunkingService.Build build) {
        if (!build.windows().isEmpty())
            checkpointRepository.writePersistent(mediaId, "media:windows:v1", build.windows());
        checkpointRepository.writePersistent(mediaId, "media:chunk-report:v2", build.report());
        checkpointRepository.writePersistent(mediaId, "media:chunks:v2", build.chunks());
        checkpointRepository.writeStage(mediaId, mediaCheckpoint("stage"), checkpointKey(mediaId),
                TaskStage.CHUNKS_COMPLETED);
    }

    public void saveResult(Long mediaId, AgentState state) {
        saveResult(mediaId, state, AnalysisScope.HISTORY);
    }

    public void saveResult(Long mediaId, AgentState state, AnalysisScope scope) {
        if (!current(mediaId, state.goal(), scope, state.plan())) throw new IllegalStateException("来源快照失效");
        TaskStage stage = state.critique() != null && state.critique().passed()
                ? TaskStage.ANALYSIS_COMPLETED : TaskStage.ANALYSIS_COMPLETED_WITH_WARNINGS;
        String key = goalKey(mediaId, state.goal(), scope);
        checkpointRepository.write(mediaId, goalCheckpoint(state.goal(), scope, "result"),
                goalCheckpoint(state.goal(), scope, "stage"),
                key, "result", stage, state);
        rememberGoalKey(mediaId, key);
    }

    public void savePlan(Long mediaId, String goal, AgentState.AgentPlan plan) {
        savePlan(mediaId, goal, AnalysisScope.HISTORY, plan);
    }

    public void savePlan(Long mediaId, String goal, AnalysisScope scope, AgentState.AgentPlan plan) {
        String key = goalKey(mediaId, goal, scope);
        checkpointRepository.write(mediaId, goalCheckpoint(goal, scope, "plan"), goalCheckpoint(goal, scope, "stage"),
                key, "plan", TaskStage.PLAN_COMPLETED, plan);
        rememberGoalKey(mediaId, key);
    }

    public void saveCriticState(Long mediaId, AgentState state) {
        saveCriticState(mediaId, state, AnalysisScope.HISTORY);
    }

    public void saveCriticState(Long mediaId, AgentState state, AnalysisScope scope) {
        TaskStage stage = state.critique() != null && state.critique().passed()
                ? TaskStage.CRITIC_PASSED : TaskStage.CRITIC_RETRY_REQUIRED;
        String key = goalKey(mediaId, state.goal(), scope);
        checkpointRepository.write(mediaId, goalCheckpoint(state.goal(), scope, "criticState"),
                goalCheckpoint(state.goal(), scope, "stage"),
                key, "criticState", stage, state);
        rememberGoalKey(mediaId, key);
    }

    public void saveExecutionState(Long mediaId, AgentState state) {
        saveExecutionState(mediaId, state, AnalysisScope.HISTORY);
    }

    public void saveExecutionState(Long mediaId, AgentState state, AnalysisScope scope) {
        String key = goalKey(mediaId, state.goal(), scope);
        checkpointRepository.write(mediaId,
                goalCheckpoint(state.goal(), scope, "criticState"),
                goalCheckpoint(state.goal(), scope, "stage"),
                key, "criticState", TaskStage.EXECUTOR_COMPLETED, state);
        rememberGoalKey(mediaId, key);
    }

    public void stageRevision(Long mediaId, String goal, AgentState.AgentPlan plan) {
        stageRevision(mediaId, goal, AnalysisScope.HISTORY, plan);
    }

    public void stageRevision(Long mediaId, String goal, AnalysisScope scope, AgentState.AgentPlan plan) {
        String key = revisionKey(mediaId, goal, scope);
        checkpointRepository.writeStandalone(
                mediaId,
                revisionCheckpoint(goal, scope),
                key,
                "revision",
                TaskStage.REVISION_PENDING,
                new RevisionCheckpoint(plan, false));
        rememberGoalKey(mediaId, key);
    }

    public boolean beginStagedRevision(Long mediaId, String goal) {
        return beginStagedRevision(mediaId, goal, AnalysisScope.HISTORY);
    }

    public boolean isRevisionPending(Long mediaId, String goal, AnalysisScope scope) {
        RevisionCheckpoint revision = checkpointRepository.read(mediaId, revisionCheckpoint(goal, scope),
                revisionKey(mediaId, goal, scope), "revision", RevisionCheckpoint.class);
        return revision != null && !revision.applied();
    }

    @Transactional
    public boolean beginStagedRevision(Long mediaId, String goal, AnalysisScope scope) {
        String key = revisionKey(mediaId, goal, scope);
        RevisionCheckpoint revision = checkpointRepository.read(
                mediaId, revisionCheckpoint(goal, scope), key, "revision", RevisionCheckpoint.class);
        if (revision == null) return false;
        if (revision.applied()) return true;

        checkpointRepository.deleteByPrefix(mediaId, goalCheckpoint(goal, scope, ""));
        redisTemplate.delete(goalKey(mediaId, goal, scope));
        if (revision.plan() != null) savePlan(mediaId, goal, scope, revision.plan());
        checkpointRepository.writeStandalone(
                mediaId,
                revisionCheckpoint(goal, scope),
                key,
                "revision",
                TaskStage.REVISION_APPLIED,
                new RevisionCheckpoint(revision.plan(), true));
        return true;
    }

    public void completeStagedRevision(Long mediaId, String goal, AnalysisScope scope) {
        checkpointRepository.delete(
                mediaId, revisionCheckpoint(goal, scope), revisionKey(mediaId, goal, scope));
    }

    public void cancelStagedRevision(Long mediaId, String goal) {
        cancelStagedRevision(mediaId, goal, AnalysisScope.HISTORY);
    }

    public void cancelStagedRevision(Long mediaId, String goal, AnalysisScope scope) {
        checkpointRepository.delete(
                mediaId, revisionCheckpoint(goal, scope), revisionKey(mediaId, goal, scope));
    }

    public void saveFeedback(AgentFeedback feedback) {
        try {
            redisTemplate.opsForList().rightPush(
                    feedbackKey(feedback.mediaId()), objectMapper.writeValueAsString(feedback.normalized()));
            redisTemplate.opsForList().trim(feedbackKey(feedback.mediaId()), -MAX_FEEDBACK_SAMPLES, -1);
            redisTemplate.expire(feedbackKey(feedback.mediaId()), FEEDBACK_TTL);
        } catch (Exception e) {
            throw new IllegalStateException("保存 Agent 用户反馈失败", e);
        }
    }

    public List<AgentFeedback> loadFeedback(Long mediaId) {
        List<String> values = redisTemplate.opsForList().range(feedbackKey(mediaId), 0, -1);
        if (values == null) return List.of();
        return values.stream().map(value -> {
            try {
                return objectMapper.readValue(value, AgentFeedback.class);
            } catch (Exception e) {
                log.warn("agent_feedback_deserialize_failed mediaId={}", mediaId, e);
                return null;
            }
        }).filter(java.util.Objects::nonNull).toList();
    }

    public void saveFailure(Long mediaId, String goal, TaskStage failedStage, Exception error) {
        saveFailure(mediaId, goal, AnalysisScope.HISTORY, failedStage, error);
    }

    public void saveFailure(Long mediaId, String goal, AnalysisScope scope, TaskStage failedStage, Exception error) {
        String key = goalKey(mediaId, goal, scope);
        checkpointRepository.writeStage(
                mediaId, goalCheckpoint(goal, scope, "stage"), key, TaskStage.FAILED);
        redisTemplate.opsForHash().put(key, "failedStage", failedStage.name());
        redisTemplate.opsForHash().put(key, "errorType", error.getClass().getSimpleName());
        redisTemplate.expire(key, Duration.ofDays(7));
        rememberGoalKey(mediaId, key);
    }

    public void deleteMedia(Long mediaId) {
        checkpointRepository.deleteByMediaId(mediaId);
        try {
            Set<String> goalKeys = redisTemplate.opsForSet().members(goalIndexKey(mediaId));
            List<String> keys = new ArrayList<>();
            keys.add(checkpointKey(mediaId));
            keys.add(feedbackKey(mediaId));
            keys.add(goalIndexKey(mediaId));
            if (goalKeys != null) keys.addAll(goalKeys);
            redisTemplate.delete(keys);
        } catch (RuntimeException e) {
            log.warn("agent_checkpoint_cache_cleanup_failed mediaId={}", mediaId, e);
        }
    }

    private void rememberGoalKey(Long mediaId, String key) {
        try {
            redisTemplate.opsForSet().add(goalIndexKey(mediaId), key);
            redisTemplate.expire(goalIndexKey(mediaId), Duration.ofDays(7));
        } catch (RuntimeException e) {
            log.warn("agent_checkpoint_index_write_failed mediaId={} key={}", mediaId, key, e);
        }
    }

    private String checkpointKey(Long mediaId) {
        return "agent:checkpoint:" + mediaId;
    }

    private String goalKey(Long mediaId, String goal, AnalysisScope scope) {
        return checkpointKey(mediaId) + ":goal:" + AnalysisTaskKeys.goalDigest(goal, scope);
    }

    private String feedbackKey(Long mediaId) {
        return "agent:feedback:" + mediaId;
    }

    private String revisionKey(Long mediaId, String goal, AnalysisScope scope) {
        return goalKey(mediaId, goal, scope) + ":revision";
    }

    private String revisionCheckpoint(String goal, AnalysisScope scope) {
        return "revision:" + AnalysisTaskKeys.goalDigest(goal, scope);
    }

    private String goalIndexKey(Long mediaId) {
        return checkpointKey(mediaId) + ":goals";
    }

    private String mediaCheckpoint(String field) {
        return "media:" + field;
    }

    private String goalCheckpoint(String goal, AnalysisScope scope, String field) {
        return "goal:" + AnalysisTaskKeys.goalDigest(goal, scope) + ":" + field;
    }

    private record RevisionCheckpoint(AgentState.AgentPlan plan, boolean applied) {
    }
}
