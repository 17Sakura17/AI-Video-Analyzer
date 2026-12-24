package com.example.server.service;

import com.example.server.dto.*;
import com.example.server.service.LibraryReasoning.*;
import com.example.server.service.VideoLibraryService.*;
import com.example.server.service.VideoEvidenceRetrievalService.Query;
import com.example.server.utils.AnalysisTaskKeys;
import com.example.server.task.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;

@Service
public class LibraryAnalysisService {
    private final StringRedisTemplate legacyCache;
    public record Job(String id, Question request, TaskEvent event, Answer answer) {}
    private record Input(Member member, String label, VideoContext context, List<String> notes) {}
    record Part(List<Evidence> evidence, List<Point> points, List<String> notes) {}

    private final VideoLibraryService libraries;
    private final AnalysisDispatchService dispatch;
    private final TaskEventService events;
    private final TaskStore store;
    private final TaskQueue queue;
    private final TaskStages stages;
    private final StrategyRouter router;
    private final AgentLoopService loop;
    private final Executor workers;
    private final AiService ai;
    private final LongVideoContextService contexts;
    private final VideoEvidenceRetrievalService retrieval;
    private final LibraryReasoning reasoning;
    private final AgentTelemetry telemetry;
    @Value("${agent.budget.max-duration-ms:120000}") long duration;
    @Value("${agent.budget.max-estimated-tokens:50000}") long tokens;
    @Value("${agent.budget.max-estimated-cost:0}") double cost;
    @Value("${library.max-calls:12}") int calls;
    @Value("${library.context-chars:24000}") int maxChars;

    public LibraryAnalysisService(VideoLibraryService libraries, AnalysisDispatchService dispatch, TaskEventService events,
                                  TaskStore store, TaskQueue queue, TaskStages stages, StrategyRouter router,
                                  AgentLoopService loop,
                                  @Qualifier("libraryMapExecutor") Executor workers, AiService ai,
                                  LongVideoContextService contexts, VideoEvidenceRetrievalService retrieval,
                                  LibraryReasoning reasoning, AgentTelemetry telemetry, StringRedisTemplate legacyCache) {
        this.legacyCache = legacyCache;
        this.libraries = libraries;
        this.dispatch = dispatch;
        this.events = events;
        this.store = store;
        this.queue = queue;
        this.stages = stages;
        this.router = router;
        this.loop = loop;
        this.workers = workers;
        this.ai = ai;
        this.contexts = contexts;
        this.retrieval = retrieval;
        this.reasoning = reasoning;
        this.telemetry = telemetry;
    }

    public Job submit(long user, long library, Question request) {
        var task = dispatch.submit(user, new AnalysisDispatchService.Request(library, request, null));
        return status(user, library, task.id());
    }

    public Job status(long user, long library, String id) {
        if (id.matches("[a-f0-9]{64}")) {
            var job = store.decode(legacyCache.opsForValue().get("library:job:" + id), Job.class);
            if (job == null || !id.equals(job.id()) || !job.event().terminal()
                    || !id.equals(libraries.legacyKey(user, library, job.request())))
                throw new NoSuchElementException("历史分析已过期或权限已变更");
            return job;
        }
        var task = store.owned(user, id, VideoTask.Kind.ANALYSIS);
        var request = task.event().state() == TaskStatus.State.FAILED
                ? store.decode(task.request(), AnalysisDispatchService.Request.class) : dispatch.validate(task);
        if (!Objects.equals(request.library(), library)) throw new NoSuchElementException("任务不存在");
        return new Job(id, request.question(), task.event(), store.decode(task.result(), Answer.class));
    }

    public SseEmitter subscribe(long user, long library, String id) {
        status(user, library, id);
        return events.subscribeTask(id, () -> status(user, library, id).event());
    }

    LibraryBudget budget() { return new LibraryBudget(calls, tokens, cost, maxChars); }

    VideoTask.Outcome run(VideoTask task, AnalysisDispatchService.Request request) {
        var selection = libraries.select(task.user(), request.library(), request.question());
        if (!selection.key().equals(task.key())) throw new SecurityException("选择已改变");
        String trace = telemetry.start(-selection.library(), selection.key());
        telemetry.bind(trace);
        try {
            var budget = budget();
            var route = stages.resume(task.key(), "route:v1", RouteDecision.class, () ->
                    router.route(request.goal(), selection.members().stream().map(member ->
                            StrategyRouter.Input.of(member.file().getId(), member.version(),
                                    "COMPLETED".equals(member.file().getStatus()))).toList(), budget));
            libraries.validate(selection);
            queue.progress(task, TaskStage.VIDEO_CONTEXT, "按需解析各视频的语音和画面");
            var inputs = parallel(selection.members(), member -> prepare(selection, member, trace, route, budget));
            try (var ignored = AgentExecutionBudget.open(duration, budget)) {
                Answer answer = route.strategy() == RouteDecision.Strategy.PEC
                        ? pec(task, inputs.getFirst(), route, budget) : analyze(task, selection, inputs, trace, budget, route);
                libraries.validate(selection);
                boolean partial = !answer.notes().isEmpty();
                return new VideoTask.Outcome(answer, partial, partial ? "部分证据不足，请核对说明" : "分析完成");
            }
        } finally {
            telemetry.flush(trace);
            telemetry.clear();
        }
    }

    private Answer pec(VideoTask task, Input input, RouteDecision route, LibraryBudget budget) {
        var file = input.member().file();
        var allowed = EnumSet.copyOf(route.sources());
        var notes = new ArrayList<>(input.notes());
        if (!input.member().allowOnline() && allowed.removeIf(type -> !type.timed()))
            notes.add("该视频未授权知识库使用在线资料");
        if (allowed.isEmpty()) throw new TaskRunner.Rejected("没有可用的授权资料");
        var scope = new AnalysisScope(task.key(), task.id(), new RouteDecision(route.strategy(), allowed), task.attempts());
        var state = loop.run(file.getId(), input.context(), scope);
        var result = state.result();
        var resolved = contexts.resolve(file.getId(), input.context(), scope.route().plan());
        var originals = new ArrayList<>(resolved.snapshot().items());
        for (var segment : input.context().segments()) for (var type : allowed)
            if (type.timed()) originals.add(SourceEvidence.video(file.getId(), type, segment));
        var evidence = new ArrayList<Evidence>();
        var sections = new ArrayList<Section>();
        for (String claim : result.conclusions()) {
            var refs = new ArrayList<String>();
            for (var citation : result.evidence()) {
                if (!citation.claim().equals(claim) && result.conclusions().size() > 1) continue;
                for (var original : originals) {
                    boolean match = original.evidenceId().equals(citation.evidenceId())
                            || (original.startMs() != null && citation.timestampMs() != null
                            && original.startMs() <= citation.timestampMs() && citation.timestampMs() < original.endMs()
                            && citation.source().contains(original.sourceType().name()) && !original.content().isBlank());
                    if (!match) continue;
                    String ref = "V1E" + (evidence.size()+1);
                    evidence.add(new Evidence(ref, input.label(), file.getFilename(), original, 1));
                    refs.add(ref);
                }
            }
            if (!refs.isEmpty()) sections.add(new Section(result.title(), claim, refs));
        }
        if (sections.isEmpty()) throw new TaskRunner.Rejected("未获得可核验的引用");
        if (sections.size() < result.conclusions().size() || !state.critique().passed()) notes.add("部分结论未通过核验");
        resolved.unavailableReasons().forEach((type, reason) -> notes.add(type.label + "：" + reason));
        return new Answer("PEC", state.plan().tasks(), sections, evidence, notes, budget.calls(), budget.reserved());
    }

    private <T,R> List<R> parallel(List<T> values, Function<T,R> action) {
        var futures = new ArrayList<CompletableFuture<R>>();
        try {
            for (T item : values) futures.add(CompletableFuture.supplyAsync(() -> action.apply(item), workers));
        } finally {
            // A partial queue rejection must not leave workers charging a task already marked failed.
            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).join();
        }
        return futures.stream().map(CompletableFuture::join).toList();
    }

    private Input prepare(Selection selection, Member member, String trace, RouteDecision route, LibraryBudget budget) {
        var file = member.file();
        String label = "视频" + (selection.request().mediaIds().indexOf(file.getId()) + 1);
        String question = selection.request().question();
        var notes = new ArrayList<String>();
        VideoContext context = new VideoContext("library", question, List.of());
        if (route.plan().video()) {
            if (!"COMPLETED".equals(file.getStatus())) notes.add(label + "原片未就绪，缺少语音和画面");
            else {
                var raw = ai.resolveContext(file, "library-" + selection.key(), trace, new AnalysisScope(selection.key(), null, route), budget);
                context = raw.withGoal(question);
                raw.warnings(route.plan().sources()).forEach(note -> notes.add(label + "：" + note));
            }
        }
        return new Input(member, label, context, notes);
    }

    private Answer analyze(VideoTask task, Selection selection, List<Input> inputs, String trace, LibraryBudget budget, RouteDecision route) {
        String question = selection.request().question();
        boolean compare = route.strategy() == RouteDecision.Strategy.MAP_REDUCE;
        Plan plan = new Plan(List.of());
        libraries.validate(selection);
        if (compare) {
            queue.progress(task, TaskStage.AGENT_LOOP, "Planner 正在确定统一对比维度");
            plan = stages.resume(task.key(), "plan:v3", Plan.class, () -> reasoning.plan(question, budget));
        }
        final Plan shared = plan;
        queue.progress(task, TaskStage.RETRIEVAL, compare ? "正在按统一维度并行检索和提取观点" : "正在跨视频检索和排序证据");
        Query query = retrieval.sharedQuery(question, plan.dimensions());
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(AgentExecutionBudget.remainingMillis());
        var parts = parallel(inputs, input -> {
            telemetry.bind(trace);
            try (var scope = AgentExecutionBudget.open(Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())))) {
                return retrieve(selection, input, shared, query, budget, route.plan());
            } finally {
                telemetry.clear();
            }
        });
        var notes = parts.stream().flatMap(p -> p.notes().stream()).distinct().toList();
        var evidence = merge(parts, compare);
        if (evidence.isEmpty()) throw new TaskRunner.Rejected("没有可用的证据。" + String.join("；", notes));
        var points = parts.stream().flatMap(p -> p.points().stream()).toList();
        return reasoning.answer(question, shared, points, evidence, notes, budget,
                msg -> queue.progress(task, msg.startsWith("Critic") ? TaskStage.CRITIC_STARTED : TaskStage.EXECUTOR_STARTED, msg),
                () -> libraries.validate(selection), stages, task);
    }

    private Part retrieve(Selection selection, Input input, Plan plan, Query query, LibraryBudget budget, SourcePlan requested) {
        if (input.context() == null) return new Part(List.of(), List.of(), input.notes());
        long id = input.member().file().getId();
        String version = "";
        boolean compare = !plan.dimensions().isEmpty();
        var notes = new ArrayList<>(input.notes());
        if (!input.member().allowOnline() && requested.online()) {
            notes.add(input.label() + "的在线资料未获跨视频使用许可");
            if (!requested.video()) return new Part(List.of(), List.of(), notes);
            requested = new SourcePlan(requested.sources().stream().filter(SourceType::timed)
                    .collect(java.util.stream.Collectors.toSet()), false);
        }
        SourceResolution sources = contexts.resolve(id, input.context(), requested);
        sources.unavailableReasons().forEach((type, reason) -> notes.add(input.label() + " · " + type.label + "：" + reason));
        if (!sources.hasAvailable()) {
            notes.add(input.label() + "没有可用来源，已跳过");
            return new Part(List.of(), List.of(), notes);
        }
        libraries.validate(selection);
        List<VideoChunk> chunks = List.of();
        if (sources.availablePlan().video()) {
            chunks = contexts.resolveChunks(id, input.context(), budget);
            if (!chunks.isEmpty() && chunks.getFirst().indexVersion() != null)
                version = chunks.getFirst().indexVersion();
        }
        if (!compare) return extract(selection, input, plan, query, budget, notes, chunks, sources);
        var ready = chunks;
        String key = "map:v3:" + id + ":" + AnalysisTaskKeys.goalDigest(store.encode(
                List.of(plan, version, sources.snapshotVersion(), sources.available(), input.label())));
        return stages.resume(selection.key(), key, Part.class,
                () -> extract(selection, input, plan, query, budget, notes, ready, sources));
    }

    private Part extract(Selection selection, Input input, Plan plan, Query query, LibraryBudget budget,
                         List<String> notes, List<VideoChunk> chunks, SourceResolution sources) {
        long id = input.member().file().getId();
        boolean compare = !plan.dimensions().isEmpty();
        var hits = retrieval.ranked(id, query, chunks, sources.availablePlan(), sources.snapshot());
        var evidence = new ArrayList<Evidence>();
        var seen = new HashSet<String>();
        for (var hit : hits) {
            var item = hit.item();
            if (!SourceSupport.usable(item.content()) || !seen.add(item.sourceType() + ":" + item.content().strip())) continue;
            String ref = "V" + (selection.request().mediaIds().indexOf(id) + 1) + "E" + (evidence.size() + 1);
            evidence.add(new Evidence(ref, input.label(), input.member().file().getFilename(), item, hit.score()));
        }
        if (evidence.isEmpty()) notes.add(input.label() + "未检索到有效证据");
        if (!compare || evidence.isEmpty()) return new Part(evidence, List.of(), notes);
        libraries.validate(selection);
        var points = reasoning.extract(selection.request().question(), plan, evidence, budget);
        if (points.isEmpty()) notes.add(input.label() + "未提取到可核验的相关观点");
        var selected = evidence.stream().filter(e -> points.stream().anyMatch(p -> p.ref().equals(e.ref()))).toList();
        return new Part(selected, points, notes);
    }

    static List<Evidence> merge(List<Part> parts, boolean compare) {
        var sorted = parts.stream().flatMap(p -> p.evidence().stream())
                .sorted(Comparator.comparingDouble(Evidence::score).reversed()).toList();
        var seen = new HashSet<String>();
        return sorted.stream().filter(e -> seen.add(compare ? e.ref()
                : e.original().sourceType() + ":" + e.original().content().strip().replaceAll("\\s+", " "))).toList();
    }

}
