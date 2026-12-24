package com.example.server.service;

import com.example.server.utils.AnalysisTaskKeys;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;

@Component
class DeepSeekSearch {
    record Page(String title, String url, String text, String date, int authority, double score) {}
    record Batch(Map<String, List<Page>> hits, Map<String, String> bodies, Set<String> errors) {}
    private final FactCheckSettings config;
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final ExecutorService pool;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();

    DeepSeekSearch(FactCheckSettings config, StringRedisTemplate redis, ObjectMapper json) {
        this.config = config;
        this.redis = redis;
        this.json = json;
        this.pool = Executors.newFixedThreadPool(Math.clamp(config.concurrency, 1, 3));
    }

    @PreDestroy
    void close() {
        pool.shutdownNow();
        http.shutdownNow();
    }

    Batch collect(long user, List<List<String>> plans) {
        var errors = new ConcurrentSkipListSet<String>();
        var queries = plans.stream().limit(Math.clamp(config.facts, 1, 3))
                .flatMap(q -> q.stream().limit(Math.clamp(config.queries, 1, 2)))
                .distinct().limit(Math.clamp(config.searches, 0, 6)).toList();
        var hits = parallel(queries, q -> search(user, q), errors, "搜索");
        // Fetch only when a claim's best hit has little context. Never follow URLs supplied by the model.
        var targets = plans.stream().limit(Math.clamp(config.facts, 1, 3))
                .map(plan -> ranked(plan, hits).stream().findFirst())
                .flatMap(Optional::stream).filter(p -> p.text().length() < 250)
                .map(Page::url).distinct().limit(Math.clamp(config.fetches, 0, 3)).toList();
        var bodies = parallel(targets, url -> {
            String body = post(config.fetchUrl, Map.of("url", url)).path("content").asText("");
            if (body.isBlank()) throw new IllegalStateException();
            return clip(body, 1400);
        }, errors, "正文抓取");
        return new Batch(hits, bodies, errors);
    }

    static List<Page> ranked(List<String> queries, Map<String, List<Page>> hits) {
        Set<String> seen = new HashSet<>();
        return queries.stream().flatMap(q -> hits.getOrDefault(q, List.of()).stream())
                .sorted(Comparator.comparingDouble((Page p) -> p.score() + (p.authority() >= 3 ? .5 : 0)).reversed())
                .filter(p -> seen.add(p.url())).limit(5).toList();
    }

    private <T> Map<String,T> parallel(List<String> keys, Function<String,T> work, Set<String> errors, String operation) {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(AgentExecutionBudget.remainingMillis());
        Map<String,T> values = new ConcurrentHashMap<>();
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (String key : keys) futures.add(pool.submit(() -> {
                long left = TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime());
                if (left <= 0) {
                    errors.add(operation + "超时");
                    return;
                }
                try (var scope = AgentExecutionBudget.open(left)) {
                    values.put(key, work.apply(key));
                } catch (RuntimeException ex) {
                    errors.add(operation + (ex instanceof ProviderFailure ? ex.getMessage() : "失败"));
                }
            }));
            for (var f : futures) f.get(AgentExecutionBudget.remainingMillis(), TimeUnit.MILLISECONDS);
            AgentExecutionBudget.check(operation);
            return values;
        } catch (TimeoutException ex) {
            throw new AgentExecutionBudget.DeadlineExceededException(operation);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        } catch (ExecutionException ex) {
            throw new IllegalStateException(ex);
        } finally {
            futures.forEach(f -> f.cancel(true));
        }
    }

    private List<Page> search(long user, String query) {
        int count = Math.clamp(config.results, 1, 5);
        String key = "fact:search:" + user + ":" + AnalysisTaskKeys.goalDigest(config.searchUrl + "|" + count + "|" + query);
        if (config.cacheSeconds > 0) {
            try {
                String cached = redis.opsForValue().get(key);
                if (cached != null) return Arrays.stream(json.readValue(cached, Page[].class))
                        .filter(p -> safe(p.url())).limit(count).toList();
            } catch (Exception ignored) { /* Cache miss */ }
        }
        AgentExecutionBudget.check("读取搜索缓存");
        JsonNode results = post(config.searchUrl, Map.of("query", query, "count", count, "need_content", false)).path("results");
        if (!results.isArray()) throw new ProviderFailure("响应无效");
        List<Page> pages = new ArrayList<>();
        for (JsonNode r : results) {
            String url = r.path("url").asText("");
            double score = r.path("rerank_score").asDouble();
            if (!safe(url) || score < 1.5 || score > 3) continue;
            String summary = r.path("summary").asText("");
            if (summary.isBlank()) summary = r.path("snippet").asText("");
            pages.add(new Page(clip(r.path("title").asText(""), 90), url, clip(summary, 650),
                    clip(r.path("date").asText(""), 35), r.path("authority").asInt(-1), score));
            if (pages.size() == count) break;
        }
        if (config.cacheSeconds > 0) {
            try {
                redis.opsForValue().set(key, json.writeValueAsString(pages), Duration.ofSeconds(config.cacheSeconds));
            } catch (Exception ignored) { /* Search remains usable without cache */ }
        }
        return pages;
    }

    static boolean safe(String url) {
        try {
            URI uri = URI.create(url);
            String host = uri.getHost();
            return url.length() <= 8192 && Set.of("https", "http").contains(uri.getScheme())
                    && uri.getUserInfo() == null && host != null && host.matches("(?i)[a-z0-9.-]+\\.[a-z][a-z0-9-]+")
                    && !host.matches("(?i).*\\.(local|localhost|internal|lan)");
        } catch (RuntimeException e) { return false; }
    }

    static String clip(String value, int limit) {
        if (value == null) return "";
        if (value.length() <= limit) return value;
        return value.substring(0, Character.isHighSurrogate(value.charAt(limit - 1)) ? limit - 1 : limit);
    }

    private JsonNode post(String endpoint, Map<String,?> body) {
        try {
            long ms = Math.min(config.httpMs, AgentExecutionBudget.remainingMillis());
            var request = HttpRequest.newBuilder(URI.create(endpoint)).timeout(Duration.ofMillis(ms))
                    .header("Authorization", "Bearer " + config.key.strip()).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
            var reply = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (reply.statusCode() != 200) throw new ProviderFailure("失败（HTTP " + reply.statusCode() + "）");
            return json.readTree(reply.body());
        } catch (HttpTimeoutException ex) {
            throw new ProviderFailure("超时");
        } catch (IOException ex) {
            throw new ProviderFailure("连接或响应异常");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ProviderFailure("中断");
        }
    }

    private static class ProviderFailure extends RuntimeException {
        ProviderFailure(String message) { super(message); }
    }
}
