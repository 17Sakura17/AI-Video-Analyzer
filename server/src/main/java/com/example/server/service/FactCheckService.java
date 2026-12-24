package com.example.server.service;

import com.example.server.dto.*;
import com.example.server.service.FactChecker.*;
import com.example.server.utils.AnalysisTaskKeys;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.redisson.api.RedissonClient;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
public class FactCheckService {
    private final FactChecker checker;
    private final FactCheckSettings cfg;
    private final JdbcTemplate db;
    private final RedissonClient locks;
    private final ObjectMapper json;
    private final AgentTelemetry traces;
    private final AnalysisDispatchService quota;

    FactCheckService(FactChecker checker, FactCheckSettings cfg, JdbcTemplate db, RedissonClient locks,
                     ObjectMapper json, AgentTelemetry traces, AnalysisDispatchService quota) {
        this.checker = checker;
        this.cfg = cfg;
        this.db = db;
        this.locks = locks;
        this.json = json;
        this.traces = traces;
        this.quota = quota;
    }

    record Input(long user, Long library, List<Long> ids, String scope, String question, String answer,
                 List<Video> videos, long usedTokens, double usedCost, int remainingCalls, boolean restricted) {}

    public String single(long user, long media, String question, AnalysisScope scope, AgentState state, boolean readOnly) {
        try {
            var result = state.result();
            var trace = traces.latest(media, question, scope);
            long tokens = 0;
            if (trace.get("counters") instanceof Map<?,?> counters)
                for (String name : List.of("inputTokensEstimated", "outputTokensEstimated"))
                    if (counters.get(name) instanceof Number n) tokens += n.longValue();
            double cost = trace.get("estimatedCost") instanceof Number n ? n.doubleValue() : 0;
            List<Video> videos = new ArrayList<>();
            boolean restricted = state.plan() != null && !state.plan().snapshot().isBlank()
                    || state.goal().contains("当前追问：") && SourcePlan.legacy(state.goal().split("当前追问：", 2)[0]).online();
            for (var e : result.evidence()) {
                if (!Set.of("ASR","OCR","ASR+OCR").contains(e.source().toUpperCase(Locale.ROOT))) restricted = true;
                videos.add(new Video("E" + (videos.size()+1), "本视频", media, e.timestampMs(), e.content()));
            }
            return run(new Input(user, null, List.of(media), scope.key(), question, result.toMarkdown(),
                    videos, tokens, cost, 2, restricted), readOnly);
        } catch (Exception ex) {
            return failure(readOnly);
        }
    }

    public String library(long user, long library, LibraryAnalysisService.Job job, boolean readOnly) {
        try {
            var a = job.answer();
            var videos = a.evidence().stream().map(e -> new Video(e.ref(), e.video(), e.original().mediaId(),
                    e.original().startMs(), e.original().content())).toList();
            boolean restricted = a.evidence().stream().anyMatch(e -> !e.original().sourceType().timed());
            double cost = a.reservedTokens() * Math.max(cfg.inputPrice, cfg.outputPrice) / 1_000_000d;
            return run(new Input(user, library, job.request().mediaIds(), job.id(), job.request().question(),
                    json.writeValueAsString(a.sections()), videos, a.reservedTokens(), cost,
                    cfg.calls - a.calls(), restricted), readOnly);
        } catch (Exception ex) {
            return failure(readOnly);
        }
    }

    private String failure(boolean readOnly) {
        return readOnly ? "" : Report.of("核查服务或存储暂不可用，未完成核查。", List.of()).markdown();
    }

    private String run(Input data, boolean readOnly) throws Exception {
        // A report produced under a different search policy must not bypass the current limits.
        String digest = AnalysisTaskKeys.goalDigest(json.writeValueAsString(List.of(data.user, data.ids, data.scope,
                data.question, data.answer, data.videos, data.restricted, cfg.facts, cfg.queries, cfg.searches,
                cfg.results, cfg.fetches, cfg.chars, cfg.searchUrl, cfg.fetchUrl)));
        var lock = locks.getLock("fact:job:" + digest);
        if (!lock.tryLock()) return readOnly ? "" : Report.of("相同回答正在核查，请稍后查看。", List.of()).markdown();
        try {
            var rows = db.queryForList("""
                    SELECT report FROM fact_checks WHERE task_digest=? AND user_id=?
                    AND checked_at >= TIMESTAMPADD(SECOND, ?, CURRENT_TIMESTAMP(3))
                    """, String.class, digest, data.user, -Math.max(0, cfg.cacheSeconds));
            if (!rows.isEmpty()) {
                Report prior = json.readValue(rows.getFirst(), Report.class);
                if (readOnly || (cfg.enabled && !cfg.key.isBlank() && prior.message().isEmpty())) return prior.markdown();
            }
            if (readOnly) return "";
            Report report = evaluate(data);
            var ids = data.ids;
            String payload = json.writeValueAsString(report);
            db.update("""
                    INSERT INTO fact_checks(task_digest,user_id,library_id,media_1,media_2,media_3,report)
                    VALUES(?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE report=?, checked_at=CURRENT_TIMESTAMP(3)
                    """, digest, data.user, data.library, ids.getFirst(), ids.size()>1 ? ids.get(1) : null,
                    ids.size()>2 ? ids.get(2) : null, payload, payload);
            return report.markdown();
        } finally {
            lock.unlock();
        }
    }

    private Report evaluate(Input data) {
        if (!cfg.enabled) return Report.of("服务端已关闭联网核查。", List.of());
        if (cfg.key.isBlank()) return Report.of("未配置 DeepSeek 官方搜索 API Key，未进行联网核查。", List.of());
        if (data.restricted) return Report.of("回答涉及平台资料，当前授权范围不允许用于联网核查。", List.of());
        long tokens = cfg.tokens - data.usedTokens;
        double cost = cfg.cost - data.usedCost;
        if (tokens <= 0 || (cfg.cost > 0 && cost <= 0) || data.remainingCalls < 2 || cfg.timeoutMs <= 0)
            return Report.of("剩余任务预算不足，已跳过核查。", List.of());
        try {
            quota.requireAiQuota(data.user);
        } catch (RuntimeException ex) {
            return Report.of("AI 请求额度不足或暂不可用，已跳过核查。", List.of());
        }
        try (var scope = AgentExecutionBudget.open(Math.min(cfg.duration, Math.min(30000, cfg.timeoutMs)))) {
            var budget = new LibraryBudget(2, tokens, cost, cfg.context);
            var report = checker.check(data.user, data.question, data.answer, data.videos, budget);
            AgentExecutionBudget.check("事实核查");
            return report;
        } catch (AgentExecutionBudget.DeadlineExceededException ex) {
            return Report.of("核查超时，已停止本次核查。", List.of());
        } catch (LibraryBudget.Exhausted ex) {
            return Report.of("核查所需的上下文、令牌或费用超过剩余任务预算。", List.of());
        } catch (Exception ex) {
            return Report.of("核查模型或联网服务异常，无法得出可靠结论。", List.of());
        }
    }
}
