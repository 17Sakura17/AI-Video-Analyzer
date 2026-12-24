package com.example.server.service;

import com.example.server.dto.AgentState;
import com.example.server.dto.AnalysisScope;
import com.example.server.dto.AnalysisResult;
import com.example.server.dto.SourceEvidence;
import com.example.server.dto.SourceType;
import com.example.server.dto.TaskStatus;
import com.example.server.dto.TaskStage;
import com.example.server.dto.VideoContext;
import com.example.server.utils.DeepSeekUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;

/** 受控 Agent 编排器：恢复状态、执行一轮分析、校验证据，再决定结束还是补跑。 */
@Service
public class AgentLoopService {

    private static final Logger log = LoggerFactory.getLogger(AgentLoopService.class);
    private static final int MAX_PLAN_TASKS = 5;

    private final DeepSeekUtils deepSeekUtils;
    private final LongVideoContextService longVideoContextService;
    private final AgentCheckpointService checkpointService;
    private final AgentTelemetry telemetry;
    private final EvidenceVerificationService evidenceVerificationService;
    private final TaskEventService taskEventService;
    private final int maxRounds;
    private final long maxDurationMs;
    private final long maxEstimatedTokens;
    private final double maxEstimatedCost;

    public AgentLoopService(DeepSeekUtils deepSeekUtils,
                            LongVideoContextService longVideoContextService,
                            AgentCheckpointService checkpointService,
                            AgentTelemetry telemetry,
                            EvidenceVerificationService evidenceVerificationService,
                            TaskEventService taskEventService,
                            @Value("${agent.budget.max-rounds:2}") int maxRounds,
                            @Value("${agent.budget.max-duration-ms:120000}") long maxDurationMs,
                            @Value("${agent.budget.max-estimated-tokens:50000}") long maxEstimatedTokens,
                            @Value("${agent.budget.max-estimated-cost:0}") double maxEstimatedCost) {
        this.deepSeekUtils = deepSeekUtils;
        this.longVideoContextService = longVideoContextService;
        this.checkpointService = checkpointService;
        this.telemetry = telemetry;
        this.evidenceVerificationService = evidenceVerificationService;
        this.taskEventService = taskEventService;
        if (maxRounds < 1 || maxDurationMs < 1 || maxEstimatedTokens < 1 || maxEstimatedCost < 0) {
            throw new IllegalArgumentException("Agent 终止预算配置无效");
        }
        this.maxRounds = maxRounds;
        this.maxDurationMs = maxDurationMs;
        this.maxEstimatedTokens = maxEstimatedTokens;
        this.maxEstimatedCost = maxEstimatedCost;
    }

    public AgentState run(VideoContext context) {
        return run(null, context, AnalysisScope.HISTORY);
    }

    public AgentState run(Long mediaId, VideoContext context) {
        return run(mediaId, context, AnalysisScope.HISTORY);
    }

    public AgentState run(Long mediaId, VideoContext context, AnalysisScope scope) {
        validateContext(context);
        return executeWithinBudget(() -> runWithinBudget(mediaId, context, scope));
    }

    /**
     * 让追问检索等 Agent 前置步骤与主循环共享同一个截止时间；嵌套调用会继承更早的 deadline。
     */
    public <T> T executeWithinBudget(Supplier<T> action) {
        try (AgentExecutionBudget.Scope ignored = AgentExecutionBudget.open(maxDurationMs)) {
            return action.get();
        } catch (BudgetExceededException e) {
            throw e;
        } catch (RuntimeException e) {
            AgentExecutionBudget.DeadlineExceededException deadline = findDeadline(e);
            if (deadline == null) throw e;
            telemetry.incrementCurrent("budgetTerminations", 1);
            throw new BudgetExceededException(deadline.getMessage(), e);
        }
    }

    private AgentState runWithinBudget(Long mediaId, VideoContext context, AnalysisScope scope) {
        long runStartedNanos = System.nanoTime();
        AgentState savedState = mediaId == null ? null
                : checkpointService.loadCriticState(mediaId, context.userGoal(), scope);
        boolean terminalCheckpoint = savedState != null && savedState.result() != null
                && savedState.critique() != null
                && (savedState.round() >= maxRounds || savedState.critique().passed());
        if (terminalCheckpoint
                && isPlanValid(savedState.plan())
                && isResultValid(savedState.result())) {
            checkpointService.saveResult(mediaId, savedState, scope);
            telemetry.incrementCurrent("terminalCheckpointHits", 1);
            return savedState;
        }
        if (terminalCheckpoint) {
            telemetry.incrementCurrent("invalidTerminalCheckpointRepairs", 1);
            savedState = new AgentState(
                    savedState.goal(), savedState.plan(), savedState.result(), savedState.critique(), 0);
        }

        SourcePlan requested = scope.sources(context.userGoal());
        SourceResolution resolution = longVideoContextService.resolve(mediaId, context, requested);
        if (!resolution.hasAvailable()) {
            throw new com.example.server.task.TaskRunner.Rejected("没有可用的有效证据来源，无法完成分析");
        }
        SourcePlan route = resolution.availablePlan();
        var initial = new AgentState.AgentPlan(context.userGoal(), List.of(context.userGoal()))
                .routed(resolution.available(), resolution.snapshotVersion());
        VideoContext relevantContext = route.online()
                ? longVideoContextService.forExecutor(mediaId, context, initial, resolution)
                : longVideoContextService.selectRelevant(mediaId, context, route);
        if (relevantContext.segments().isEmpty() && relevantContext.evidence().isEmpty())
            throw new IllegalArgumentException("未检索到有效证据");
        if (scope.stuff()) return stuff(mediaId, relevantContext, initial, scope, resolution, savedState, runStartedNanos);
        AgentState.AgentPlan plan = resolvePlan(mediaId, relevantContext, savedState, scope, resolution);
        checkBudget(runStartedNanos, "Planner");
        if (mediaId != null) {
            taskEventService.publishAnalysis(mediaId, relevantContext.userGoal(), scope,
                    TaskStatus.of(TaskStatus.State.PROCESSING, "Planner 已完成任务拆解"),
                    TaskStage.PLAN_COMPLETED);
        }
        AgentState state = savedState == null
                ? new AgentState(relevantContext.userGoal(), plan, null, null, 0)
                : savedState;
        if (state.critique() != null && !state.critique().passed()) {
            relevantContext = contextForRetry(
                    mediaId, context, relevantContext, state.critique(), scope, resolution);
            plan = revisePlanForRetry(mediaId, relevantContext, plan, state.critique(), scope, resolution);
        }

        // Executor 草稿已经落盘时，MQ 重试直接从 Critic 接着走，避免重复生成整份产物。
        if (state.result() != null && state.critique() == null && state.round() > 0) {
            telemetry.incrementCurrent("criticCheckpointResumes", 1);
            checkBudget(runStartedNanos, "Executor Checkpoint");
            state = critiqueRound(mediaId, relevantContext, plan, state.result(), state.round(), scope, resolution, runStartedNanos);
            if (!state.critique().passed() && state.round() < maxRounds) {
                relevantContext = contextForRetry(
                        mediaId, context, relevantContext, state.critique(), scope, resolution);
                plan = revisePlanForRetry(mediaId, relevantContext, plan, state.critique(), scope, resolution);
            }
        }

        for (int round = state.round() + 1; round <= maxRounds && (state.critique() == null || !state.critique().passed()); round++) {
            checkBudget(runStartedNanos, "Agent Round " + round);
            state = executeRound(
                    mediaId, relevantContext, plan, state.critique(), round, runStartedNanos, scope, resolution);
            if (state.critique().passed()) break;
            if (round < maxRounds) {
                relevantContext = contextForRetry(
                        mediaId, context, relevantContext, state.critique(), scope, resolution);
                plan = revisePlanForRetry(mediaId, relevantContext, plan, state.critique(), scope, resolution);
            }
        }
        AnalysisResult sanitized = sanitizeResult(state.result(), relevantContext, state.critique(), resolution);
        if (sanitized == null) {
            throw new IllegalArgumentException("没有可用的有效证据，无法生成分析结果");
        }
        state = new AgentState(state.goal(), state.plan(), sanitized, state.critique(), state.round());
        validateResult(state.result());
        if (mediaId != null) {
            // Keep the resumable critic state aligned with the sanitized/published result.
            checkpointService.saveCriticState(mediaId, state, scope);
            checkpointService.saveResult(mediaId, state, scope);
        }
        return state;
    }

    private AgentState stuff(Long id, VideoContext context, AgentState.AgentPlan plan, AnalysisScope scope,
                             SourceResolution resolution, AgentState saved, long runStartedNanos) {
        requireCurrentSnapshot(id, context, plan);
        AnalysisResult draft = saved == null ? null : saved.result();
        if (draft == null) {
            publishStage(id, context.userGoal(), scope, "正在依据检索证据回答", TaskStage.EXECUTOR_STARTED);
            draft = deepSeekUtils.execute(context, plan, null, executorSourceInstruction(resolution, context));
            checkBudget(runStartedNanos, "Stuff");
        }
        var checks = enforceEvidenceBounds(context, draft,
                new AgentState.CriticResult(true, List.of(), List.of(), List.of(), List.of()));
        var safe = sanitizeResult(draft, context, checks, resolution);
        validateResult(safe);
        var state = new AgentState(context.userGoal(), plan, safe, checks, 1);
        if (id != null) {
            checkpointService.savePlan(id, context.userGoal(), scope, plan);
            checkpointService.saveResult(id, state, scope);
        }
        return state;
    }

    private AgentState.AgentPlan resolvePlan(Long mediaId,
                                             VideoContext context,
                                             AgentState savedState,
                                             AnalysisScope scope,
                                             SourceResolution resolution) {
        AgentState.AgentPlan plan = mediaId == null
                ? null
                : checkpointService.loadPlan(mediaId, context.userGoal(), scope);
        if (plan == null && savedState != null) plan = savedState.plan();
        boolean shouldPersist = false;
        String sourceInstruction = plannerSourceInstruction(resolution);
        if (plan == null) {
            plan = deepSeekUtils.plan(context, sourceInstruction);
            shouldPersist = true;
        }
        if (!isPlanValid(plan)) {
            plan = deepSeekUtils.repairPlan(context, plan, sourceInstruction);
            telemetry.incrementCurrent("planStructureRepairs", 1);
            shouldPersist = true;
        }
        validatePlan(plan);
        AgentState.AgentPlan routed = plan.routed(resolution.available(), resolution.snapshotVersion());
        if (!routed.equals(plan)) shouldPersist = true;
        plan = routed;
        if (mediaId != null && shouldPersist) {
            checkpointService.savePlan(mediaId, context.userGoal(), scope, plan);
        }
        return plan;
    }

    private AgentState executeRound(Long mediaId,
                                    VideoContext context,
                                    AgentState.AgentPlan plan,
                                    AgentState.CriticResult previousCritique,
                                    int round,
                                    long runStartedNanos,
                                    AnalysisScope scope,
                                    SourceResolution resolution) {
        publishStage(mediaId, context.userGoal(), scope,
                "Executor 正在按计划生成结构化产物", TaskStage.EXECUTOR_STARTED);
        requireCurrentSnapshot(mediaId, context, plan);
        AnalysisResult result = deepSeekUtils.execute(context, plan, previousCritique,
                executorSourceInstruction(resolution, context));
        AgentState draft = new AgentState(context.userGoal(), plan, result, null, round);
        if (mediaId != null) {
            checkpointService.saveExecutionState(mediaId, draft, scope);
            publishStage(mediaId, context.userGoal(), scope,
                    "Executor 草稿已保存，开始校验证据", TaskStage.EXECUTOR_COMPLETED);
        }
        checkBudget(runStartedNanos, "Executor");
        return critiqueRound(mediaId, context, plan, result, round, scope, resolution, runStartedNanos);
    }

    private void requireCurrentSnapshot(Long id, VideoContext context, AgentState.AgentPlan plan) {
        if (!plan.snapshot().isEmpty() && (!plan.snapshot().equals(context.snapshot())
                || !plan.snapshot().equals(longVideoContextService.sourceVersion(id, new SourcePlan(Set.copyOf(plan.sources()), false)))))
            throw new IllegalStateException("来源快照已变更");
    }

    private AgentState critiqueRound(Long mediaId,
                                     VideoContext context,
                                     AgentState.AgentPlan plan,
                                     AnalysisResult result,
                                     int round,
                                     AnalysisScope scope,
                                     SourceResolution resolution,
                                     long runStartedNanos) {
        publishStage(mediaId, context.userGoal(), scope,
                "Critic 正在核验目标覆盖与时间戳证据", TaskStage.CRITIC_STARTED);
        requireCurrentSnapshot(mediaId, context, plan);
        AgentState.CriticResult critique = normalizeCritique(
                deepSeekUtils.critique(context, plan, result,
                        criticSourceInstruction(resolution, context)));
        checkBudget(runStartedNanos, "Critic");
        critique = filterUnavailableSourceRequirements(critique, resolution);
        critique = enforceStructureBounds(result, critique);
        critique = enforceEvidenceBounds(context, result, critique);
        telemetry.incrementCurrent("criticRounds", 1);
        if (critique.passed()) telemetry.incrementCurrent("criticPassed", 1);

        AgentState state = new AgentState(context.userGoal(), plan, result, critique, round);
        if (mediaId != null) {
            // Only publish a terminal checkpoint after Java has filtered unsupported claims.
            if (!critique.passed() && round < maxRounds) checkpointService.saveCriticState(mediaId, state, scope);
            String message;
            TaskStage stage;
            if (critique.passed()) {
                message = "Critic 校验通过，正在整理结构化结果";
                stage = TaskStage.CRITIC_PASSED;
            } else if (round >= maxRounds) {
                message = "Critic 达到最大校验轮次，将按实际可用证据生成结果并保留警告";
                stage = TaskStage.ANALYSIS_COMPLETED_WITH_WARNINGS;
            } else if (requiresEvidenceRefresh(critique)) {
                message = "Critic 发现证据缺口，正在定向补充证据";
                stage = TaskStage.CRITIC_RETRY_REQUIRED;
            } else {
                message = "Critic 发现目标覆盖或结构问题，正在按反馈重写";
                stage = TaskStage.CRITIC_RETRY_REQUIRED;
            }
            publishStage(mediaId, context.userGoal(), scope, message, stage);
        }
        return state;
    }

    private String plannerSourceInstruction(SourceResolution resolution) {
        Set<SourceType> unavailable = EnumSet.noneOf(SourceType.class);
        for (SourceType type : resolution.requested().sources()) {
            if (!resolution.available().contains(type)) unavailable.add(type);
        }
        StringBuilder instruction = new StringBuilder();
        instruction.append("本次可用的证据来源：").append(describeSources(resolution.available())).append("。");
        if (!unavailable.isEmpty()) {
            instruction.append("当前不可用或未采用的来源：")
                    .append(describeUnavailable(unavailable, resolution)).append("。");
        }
        instruction.append("来源是可选的候选证据，不要求覆盖每一种来源；");
        instruction.append("请只针对可用来源和用户问题中能够由当前证据回答的部分安排任务。");
        instruction.append("不要为不可用来源安排补证或要求重新检索，也不要把缺失来源作为必须完成的任务。");
        return instruction.toString();
    }

    private String executorSourceInstruction(SourceResolution resolution, VideoContext context) {
        return evidenceSourceInstruction(resolution, context, false);
    }

    private String criticSourceInstruction(SourceResolution resolution, VideoContext context) {
        return evidenceSourceInstruction(resolution, context, true);
    }

    private String evidenceSourceInstruction(SourceResolution resolution,
                                             VideoContext context,
                                             boolean forCritic) {
        Set<SourceType> present = presentSources(context);
        Set<SourceType> missing = EnumSet.noneOf(SourceType.class);
        for (SourceType type : resolution.requested().sources()) {
            if (!present.contains(type)) missing.add(type);
        }
        StringBuilder instruction = new StringBuilder();
        instruction.append("本次实际提供有效证据的来源：").append(describeSources(present)).append("。");
        if (!missing.isEmpty()) {
            instruction.append("当前不可用或未提供有效证据的来源：")
                    .append(describeUnavailable(missing, resolution)).append("。");
        }
        if (forCritic) {
            instruction.append("只校验 Draft 中实际使用的证据及对应结论；");
            instruction.append("不要要求为不可用或未使用的来源生成引用，也不要因此判定任务失败。");
            instruction.append("Draft 对证据不足的说明应予以接受。");
        } else {
            instruction.append("只使用 VideoContext 中实际提供的有效证据；");
            instruction.append("不要为不可用或没有证据的来源虚构或强行引用。");
            instruction.append("来源可选，不要求覆盖所有来源；若 OCR/ASR 文本明显残缺、噪声严重或无法支持用户问题，");
            instruction.append("不要勉强引用，应在对应位置明确说明证据不足。");
        }
        return instruction.toString();
    }

    private String describeUnavailable(Set<SourceType> types, SourceResolution resolution) {
        List<String> parts = new ArrayList<>();
        for (SourceType type : SourceType.values()) {
            if (!types.contains(type)) continue;
            String reason = resolution.unavailableReasons().get(type);
            if (reason == null) reason = "未检索到可用的有效证据";
            parts.add(describeSource(type) + "——" + reason);
        }
        return String.join("；", parts);
    }

    private String describeSources(Set<SourceType> types) {
        List<String> names = new ArrayList<>();
        for (SourceType type : SourceType.values()) {
            if (types.contains(type)) names.add(describeSource(type));
        }
        return names.isEmpty() ? "无" : String.join("、", names);
    }

    private String describeSource(SourceType type) {
        return type.name() + "（" + type.label + "）";
    }

    private Set<SourceType> presentSources(VideoContext context) {
        Set<SourceType> present = EnumSet.noneOf(SourceType.class);
        if (context == null) return present;
        for (SourceEvidence item : context.evidence()) {
            if (item != null && item.sourceType() != null) present.add(item.sourceType());
        }
        for (VideoContext.VideoSegment segment : context.segments()) {
            if (SourceSupport.usable(segment.transcript())) present.add(SourceType.ASR);
            if (segment.ocrTexts().stream().anyMatch(SourceSupport::usable)) present.add(SourceType.OCR);
        }
        return present;
    }

    private AgentState.CriticResult filterUnavailableSourceRequirements(AgentState.CriticResult critique,
                                                                        SourceResolution resolution) {
        if (critique == null || critique.missingRequirements().isEmpty()) return critique;
        Set<SourceType> unavailable = EnumSet.noneOf(SourceType.class);
        for (SourceType type : resolution.requested().sources()) {
            if (!resolution.available().contains(type)) unavailable.add(type);
        }
        if (unavailable.isEmpty()) return critique;
        List<String> kept = critique.missingRequirements().stream()
                .filter(requirement -> !onlyUnavailableSourceRequirement(
                        requirement, resolution.available(), unavailable))
                .toList();
        if (kept.size() == critique.missingRequirements().size()) return critique;
        return new AgentState.CriticResult(critique.passed(), critique.feedback(), kept,
                critique.unsupportedClaims(), critique.requiredTimestamps());
    }

    private boolean onlyUnavailableSourceRequirement(String requirement,
                                                     Set<SourceType> available,
                                                     Set<SourceType> unavailable) {
        if (requirement == null || requirement.isBlank()) return false;
        boolean mentionsUnavailable = unavailable.stream().anyMatch(type -> mentionsSource(requirement, type));
        return mentionsUnavailable && available.stream().noneMatch(type -> mentionsSource(requirement, type));
    }

    private boolean mentionsSource(String requirement, SourceType type) {
        String text = requirement.toLowerCase(Locale.ROOT);
        return switch (type) {
            case ASR -> text.contains("asr") || text.contains("视频语音") || text.contains("语音")
                    || text.contains("转写") || text.contains("视频原文");
            case OCR -> text.contains("ocr") || text.contains("画面文字") || text.contains("画面")
                    || text.contains("字幕") || text.contains("视频原文");
            case TITLE -> text.contains("title") || text.contains("作者标题") || text.contains("标题");
            case DESCRIPTION -> text.contains("description") || text.contains("作者简介") || text.contains("简介");
            case COMMENT -> text.contains("comment") || text.contains("观众观点") || text.contains("评论")
                    || text.contains("观众");
        };
    }

    private AnalysisResult sanitizeResult(AnalysisResult result,
                                          VideoContext context,
                                          AgentState.CriticResult critique,
                                          SourceResolution resolution) {
        if (result == null) return null;
        List<AnalysisResult.Evidence> validEvidence = result.evidence().stream()
                .filter(evidence -> evidenceVerificationService.supported(context, evidence))
                .toList();
        if (validEvidence.isEmpty()) return null;
        List<String> validConclusions = result.conclusions().stream()
                .filter(claim -> !rejectedByCritic(claim, critique))
                .filter(claim -> validEvidence.stream().anyMatch(evidence ->
                        evidenceVerificationService.supportsClaim(context, claim, evidence)))
                .toList();
        if (validConclusions.isEmpty()) return null;
        List<AnalysisResult.Evidence> finalEvidence = validEvidence.stream()
                .filter(evidence -> validConclusions.stream().anyMatch(claim ->
                        evidenceVerificationService.supportsClaim(context, claim, evidence)))
                .toList();
        if (finalEvidence.isEmpty()) return null;
        // 标题、建议和附加段落没有逐条引用。部分发布时只保留能核对出处的内容。
        var gaps = context.warnings(resolution.requested().sources());
        boolean filtered = !critique.passed() || validConclusions.size() != result.conclusions().size()
                || finalEvidence.size() != result.evidence().size();
        boolean partial = filtered || !resolution.unavailableReasons().isEmpty() || !gaps.isEmpty();
        var notes = buildSourceNotes(finalEvidence, resolution, context);
        notes.addAll(gaps);
        if (filtered) notes.add("部分内容未通过核验，仅展示有可核对引用的结论。");
        return new AnalysisResult(partial ? "视频分析（部分完成）" : result.title(),
                validConclusions, finalEvidence, partial ? List.of() : result.suggestions(),
                partial ? List.of() : result.sections(), notes, partial);
    }

    private boolean rejectedByCritic(String conclusion, AgentState.CriticResult critique) {
        if (conclusion == null || critique == null) return false;
        String claim = conclusion.strip();
        if (claim.isEmpty()) return false;
        for (String rejected : safeList(critique.unsupportedClaims())) {
            if (rejected == null || rejected.isBlank()) continue;
            String reason = rejected.strip();
            if (reason.equals(claim) || reason.startsWith(claim) || claim.startsWith(reason)) return true;
            int common = 0;
            int limit = Math.min(Math.min(claim.length(), reason.length()), 40);
            while (common < limit && claim.charAt(common) == reason.charAt(common)) common++;
            if (common >= Math.min(24, claim.length())) return true;
        }
        return false;
    }

    private List<String> buildSourceNotes(List<AnalysisResult.Evidence> evidence,
                                          SourceResolution resolution,
                                          VideoContext context) {
        Set<SourceType> used = usedSources(evidence);
        Set<SourceType> present = presentSources(context);
        List<String> notes = new ArrayList<>();
        notes.add("本次使用：" + describeSources(used) + "。");
        for (SourceType type : SourceType.values()) {
            if (used.contains(type)) continue;
            if (!resolution.requested().sources().contains(type)) {
                notes.add(describeSource(type) + "：本次问题未请求该来源。");
                continue;
            }
            String reason = resolution.unavailableReasons().get(type);
            if (reason != null) {
                notes.add(describeSource(type) + "：不可用——" + reason + "。");
            } else if (!present.contains(type)) {
                notes.add(describeSource(type) + "：未采用——未检索到可用的有效证据。");
            } else if (type == SourceType.OCR) {
                notes.add(describeSource(type)
                        + "：未采用——画面文字识别质量较低或无法形成可核验的有效引用，本次分析未采用 OCR 证据。");
            } else {
                notes.add(describeSource(type) + "：未采用——已提供有效证据，但本次未形成可核验的引用。");
            }
        }
        return notes;
    }

    private Set<SourceType> usedSources(List<AnalysisResult.Evidence> citations) {
        Set<SourceType> used = EnumSet.noneOf(SourceType.class);
        for (AnalysisResult.Evidence evidence : citations) {
            String source = evidence.source();
            if (source == null) continue;
            String normalized = source.trim().toUpperCase(Locale.ROOT);
            if ("ASR+OCR".equals(normalized)) {
                used.add(SourceType.ASR);
                used.add(SourceType.OCR);
                continue;
            }
            try {
                used.add(SourceType.valueOf(normalized));
            } catch (IllegalArgumentException ignored) {
                // Unknown sources are already rejected by evidence verification.
            }
        }
        return used;
    }

    private void validateContext(VideoContext context) {
        if (context == null || context.userGoal() == null || context.userGoal().isBlank()
                || context.segments() == null
                || context.segments().stream().anyMatch(java.util.Objects::isNull)) {
            throw new IllegalArgumentException("Agent 需要目标和至少一个视频片段");
        }
    }

    private void validatePlan(AgentState.AgentPlan plan) {
        if (!isPlanValid(plan)) {
            throw new IllegalStateException("Planner 返回了无效任务列表");
        }
    }

    private boolean isPlanValid(AgentState.AgentPlan plan) {
        return plan != null && plan.understoodGoal() != null && !plan.understoodGoal().isBlank()
                && plan.tasks() != null && !plan.tasks().isEmpty()
                && plan.tasks().size() <= MAX_PLAN_TASKS
                && plan.tasks().stream().noneMatch(
                task -> task == null || task.isBlank() || task.length() > 500);
    }

    private void validateResult(AnalysisResult result) {
        if (!isResultValid(result)) {
            throw new IllegalStateException("Executor 未生成完整结构化结果");
        }
    }

    private boolean isResultValid(AnalysisResult result) {
        boolean commonFieldsValid = result != null
                && result.title() != null && !result.title().isBlank()
                && result.conclusions() != null && !result.conclusions().isEmpty()
                && result.evidence() != null && !result.evidence().isEmpty();
        return commonFieldsValid;
    }

    private AgentState.CriticResult enforceEvidenceBounds(VideoContext context,
                                                           AnalysisResult result,
                                                           AgentState.CriticResult critique) {
        critique = normalizeCritique(critique);
        boolean hasDeclaredProblems = !critique.feedback().isEmpty()
                || !critique.missingRequirements().isEmpty()
                || !critique.unsupportedClaims().isEmpty()
                || !critique.requiredTimestamps().isEmpty();
        if (critique.passed() && hasDeclaredProblems) {
            critique = new AgentState.CriticResult(
                    false,
                    critique.feedback(),
                    critique.missingRequirements(),
                    critique.unsupportedClaims(),
                    critique.requiredTimestamps());
        }
        if (!critique.passed()
                && critique.feedback().isEmpty()
                && critique.missingRequirements().isEmpty()
                && critique.unsupportedClaims().isEmpty()
                && critique.requiredTimestamps().isEmpty()) {
            critique = new AgentState.CriticResult(
                    false,
                    List.of("重新检查目标覆盖、结构完整性和证据绑定"),
                    List.of(), List.of(), List.of());
        }
        if (result == null || result.evidence() == null || result.evidence().isEmpty()) return critique;
        List<AnalysisResult.Evidence> invalidEvidence = result.evidence().stream()
                .filter(evidence -> !evidenceVerificationService.supported(context, evidence))
                .toList();
        List<String> unsupportedClaims = result.conclusions().stream()
                .filter(claim -> result.evidence().stream().noneMatch(
                        evidence -> evidenceVerificationService.supportsClaim(context, claim, evidence)))
                .toList();
        // Coverage of every requested source is intentionally not enforced here.
        // Only evidence and conclusions actually used by the draft are validated.
        if (invalidEvidence.isEmpty() && unsupportedClaims.isEmpty()) return critique;

        List<String> unsupported = new ArrayList<>(critique.unsupportedClaims());
        unsupportedClaims.stream()
                .filter(claim -> !unsupported.contains(claim))
                .forEach(unsupported::add);
        invalidEvidence.stream()
                .map(evidence -> "无法核验证据来源、归属或原文 " + evidence.source() + " " + evidence.evidenceId())
                .forEach(unsupported::add);
        List<String> feedback = new ArrayList<>(critique.feedback());
        feedback.add("为每条结论绑定可核验的原文，在线证据不得标视频时间");
        List<Long> requiredTimestamps = new ArrayList<>(critique.requiredTimestamps());
        invalidEvidence.stream()
                .map(AnalysisResult.Evidence::timestampMs)
                .filter(timestamp -> timestamp != null && !requiredTimestamps.contains(timestamp))
                .forEach(requiredTimestamps::add);
        return new AgentState.CriticResult(
                false,
                feedback,
                critique.missingRequirements(),
                unsupported,
                requiredTimestamps);
    }

    private AgentState.CriticResult enforceStructureBounds(AnalysisResult result,
                                                            AgentState.CriticResult critique) {
        critique = normalizeCritique(critique);
        List<String> feedback = new ArrayList<>(critique.feedback());
        if (result == null || result.title() == null || result.title().isBlank()) {
            feedback.add("补充明确的产物标题");
        }
        if (result == null || result.conclusions() == null || result.conclusions().isEmpty()) {
            feedback.add("补充覆盖 Planner 任务的核心结论");
        }
        if (result == null || result.evidence() == null || result.evidence().isEmpty()) {
            feedback.add("为核心结论补充对应来源的证据");
        }
        if (feedback.equals(critique.feedback())) return critique;
        return new AgentState.CriticResult(
                false,
                feedback,
                critique.missingRequirements(),
                critique.unsupportedClaims(),
                critique.requiredTimestamps());
    }

    private VideoContext contextForRetry(Long mediaId,
                                         VideoContext fullContext,
                                         VideoContext selectedContext,
                                         AgentState.CriticResult critique,
                                         AnalysisScope scope,
                                         SourceResolution resolution) {
        if (!requiresEvidenceRefresh(critique)) {
            telemetry.incrementCurrent("criticRewriteOnlyRetries", 1);
            return selectedContext;
        }
        telemetry.incrementCurrent("criticEvidenceRefreshes", 1);
        VideoContext refined = longVideoContextService.refineForCritique(
                mediaId, fullContext, selectedContext, critique, resolution);
        refined = new VideoContext(refined.source(), refined.userGoal(), refined.segments(),
                refined.evidence(), resolution.snapshotVersion(), refined.gaps());
        publishStage(mediaId, fullContext.userGoal(), scope,
                "已按 Critic 反馈补充定向证据", TaskStage.EVIDENCE_REFRESHED);
        return refined;
    }

    private boolean requiresEvidenceRefresh(AgentState.CriticResult critique) {
        return critique != null
                && (!safeList(critique.requiredTimestamps()).isEmpty()
                || !safeList(critique.missingRequirements()).isEmpty()
                || !safeList(critique.unsupportedClaims()).isEmpty());
    }

    private AgentState.AgentPlan revisePlanForRetry(Long mediaId,
                                                    VideoContext context,
                                                    AgentState.AgentPlan currentPlan,
                                                    AgentState.CriticResult critique,
                                                    AnalysisScope scope,
                                                    SourceResolution resolution) {
        if (critique == null || safeList(critique.missingRequirements()).isEmpty()) return currentPlan;

        try {
            AgentState.AgentPlan revisedPlan = deepSeekUtils.replan(
                    context, currentPlan, critique,
                    plannerSourceInstruction(resolution));
            validatePlan(revisedPlan);
            revisedPlan = revisedPlan.routed(resolution.available(), resolution.snapshotVersion());
            telemetry.incrementCurrent("planRevisions", 1);
            if (mediaId != null) {
                checkpointService.savePlan(mediaId, context.userGoal(), scope, revisedPlan);
                taskEventService.publishAnalysis(mediaId, context.userGoal(), scope,
                        TaskStatus.of(TaskStatus.State.PROCESSING, "Planner 根据 Critic 反馈补充了遗漏任务"),
                        TaskStage.PLAN_COMPLETED);
            }
            return revisedPlan;
        } catch (RuntimeException e) {
            telemetry.incrementCurrent("planRevisionFallbacks", 1);
            log.warn("agent_replan_failed mediaId={}, fallback to current plan", mediaId, e);
            return currentPlan;
        }
    }

    private void publishStage(Long mediaId,
                              String goal,
                              AnalysisScope scope,
                              String message,
                              TaskStage stage) {
        if (mediaId == null) return;
        taskEventService.publishAnalysis(mediaId, goal, scope,
                TaskStatus.of(TaskStatus.State.PROCESSING, message), stage);
    }

    private void checkBudget(long startedNanos, String completedStage) {
        AgentExecutionBudget.check(completedStage);
        long elapsedMs = (System.nanoTime() - startedNanos) / 1_000_000;
        AgentTelemetry.BudgetUsage usage = telemetry.currentUsage();
        String reason = null;
        if (elapsedMs > maxDurationMs) {
            reason = "Agent 超过最大执行时长 " + maxDurationMs + "ms";
        } else if (usage.estimatedTokens() > maxEstimatedTokens) {
            reason = "Agent 超过最大 Token 预算 " + maxEstimatedTokens;
        } else if (maxEstimatedCost > 0 && usage.estimatedCost() > maxEstimatedCost) {
            reason = "Agent 超过最大成本预算 " + maxEstimatedCost;
        }
        if (reason == null) return;
        telemetry.incrementCurrent("budgetTerminations", 1);
        throw new BudgetExceededException(completedStage + " 后终止：" + reason);
    }

    public static class BudgetExceededException extends IllegalStateException {
        public BudgetExceededException(String message) {
            super(message);
        }

        public BudgetExceededException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private AgentExecutionBudget.DeadlineExceededException findDeadline(Throwable error) {
        Throwable current = error;
        for (int depth = 0; current != null && depth < 16; depth++) {
            if (current instanceof AgentExecutionBudget.DeadlineExceededException deadline) {
                return deadline;
            }
            if (current.getCause() == current) break;
            current = current.getCause();
        }
        return null;
    }

    private AgentState.CriticResult normalizeCritique(AgentState.CriticResult critique) {
        if (critique == null) {
            return new AgentState.CriticResult(
                    false, List.of("Critic 未返回有效结果"),
                    List.of(), List.of(), List.of());
        }
        return new AgentState.CriticResult(
                critique.passed(),
                safeList(critique.feedback()),
                safeList(critique.missingRequirements()),
                safeList(critique.unsupportedClaims()),
                safeList(critique.requiredTimestamps()));
    }

    private <T> List<T> safeList(List<T> values) {
        return values == null ? List.of() : values;
    }

}
