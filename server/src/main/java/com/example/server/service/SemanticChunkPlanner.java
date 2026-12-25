package com.example.server.service;

import com.example.server.dto.VideoContext;
import com.example.server.dto.VideoContext.VideoSegment;
import com.example.server.utils.EmbeddingUtils;
import okhttp3.Call;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static com.example.server.service.ChunkSettings.Strategy.*;

@Component
@EnableConfigurationProperties(ChunkSettings.class)
class SemanticChunkPlanner {
    record Plan(ChunkSettings.Strategy strategy, String reason, List<Long> ends,
                Map<String, List<Double>> vectors, long elapsedMs, int batches, int reused) {}

    private final ChunkSettings cfg;
    private final EmbeddingUtils embedding;
    private final VideoDurationProbe probe;
    private final String model;

    SemanticChunkPlanner(ChunkSettings cfg, EmbeddingUtils embedding, VideoDurationProbe probe,
                         @Value("${ai.embedding.model}") String model) {
        this.cfg = cfg;
        this.embedding = embedding;
        this.probe = probe;
        this.model = model;
    }

    Plan plan(VideoContext context, ChunkSettings.Strategy requested,
              Supplier<Map<String, List<Double>>> cached) {
        var run = new Attempt(context);
        var strategy = requested == null ? cfg.strategy() : requested;
        var task = new FutureTask<>(() -> run.compute(strategy, cached));
        Thread.startVirtualThread(task);
        try {
            return task.get(run.remaining(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            run.cancel(task);
            return run.fixed("timeout");
        } catch (InterruptedException e) {
            run.cancel(task);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("分块已中断", e);
        } catch (ExecutionException e) {
            return run.fixed(run.remaining() <= 0 ? "timeout" : run.failure);
        }
    }

    // One deadline for the entire attempt, including slow reads, all batches and CPU work.
    private final class Attempt {
        final long start = System.nanoTime();
        final long deadline = start + TimeUnit.MILLISECONDS.toNanos(
                Math.min(cfg.timeoutMs(), AgentExecutionBudget.remainingMillis()));
        final AtomicReference<Call> active = new AtomicReference<>();
        final VideoContext context;
        volatile long duration;
        volatile int batches, reused;
        String failure = "duration_unknown";

        Attempt(VideoContext context) {
            this.context = context;
            duration = context.segments().stream().mapToLong(VideoSegment::endMs).max().orElseThrow();
        }

        long remaining() { return deadline - System.nanoTime(); }

        void check() throws TimeoutException {
            if (remaining() <= 0 || Thread.currentThread().isInterrupted()) throw new TimeoutException();
        }

        void cancel(FutureTask<?> task) {
            Call call = active.get();
            task.cancel(true);
            if (call == null) call = active.get();
            if (call != null) call.cancel();
        }

        Plan fixed(String reason) {
            long end = duration;
            var ends = new ArrayList<Long>();
            for (long t = cfg.fixedMs(); t < end; t += cfg.fixedMs()) ends.add(t);
            ends.add(end);
            return result(FIXED, reason, ends, Map.of());
        }

        Plan result(ChunkSettings.Strategy strategy, String reason, List<Long> ends,
                    Map<String, List<Double>> vectors) {
            return new Plan(strategy, reason, List.copyOf(ends), vectors,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), batches, reused);
        }

        Plan compute(ChunkSettings.Strategy strategy, Supplier<Map<String, List<Double>>> cached) throws Exception {
            check();
            long measured = probe.durationMs(context.source(), cfg.timeoutMs());
            long last = context.segments().getLast().startMs();
            if (measured > last) duration = measured;
            check();
            if (strategy == FIXED) return fixed("configured");
            if (duration > cfg.durationLimitMs()) return fixed("duration_limit");
            if (measured <= last) return fixed("duration_unknown");
            if (duration < 2 * cfg.minMs() && duration <= cfg.maxMs())
                return result(SEMANTIC, "single", List.of(duration), Map.of());

            failure = "window_cache";
            Map<String, List<Double>> previous = cached.get();
            var windows = windows(context.segments().stream(), cfg.windowMs());
            var keys = new TreeMap<Long, String>();
            var inputs = new LinkedHashMap<String, String>();
            var vectors = new HashMap<String, List<Double>>();
            for (var window : windows.entrySet()) {
                check();
                String text = input(window.getValue());
                if (text.isBlank()) continue;
                String key = windowKey(model, text);
                keys.put(window.getKey(), key);
                if (previous.containsKey(key)) {
                    failure = "invalid_vector";
                    vectors.put(key, unit(previous.get(key)));
                    reused++;
                } else inputs.put(key, text);
            }
            if (keys.size() < 2) return fixed("insufficient_text");
            var missing = new ArrayList<>(inputs.keySet());
            for (int i = 0; i < missing.size(); i += cfg.batchSize()) {
                check();
                var batch = missing.subList(i, Math.min(missing.size(), i + cfg.batchSize()));
                failure = "embedding_failed";
                batches++;
                var response = embedding.embedBatch(batch.stream().map(inputs::get).toList(), call -> {
                    active.set(call);
                    long nanos = remaining();
                    if (nanos <= 0 || Thread.currentThread().isInterrupted()) call.cancel();
                    else call.timeout().timeout(nanos, TimeUnit.NANOSECONDS);
                });
                check();
                active.set(null);
                failure = "invalid_vector";
                if (response == null || response.size() != batch.size()) return fixed(failure);
                for (int j = 0; j < batch.size(); j++) vectors.put(batch.get(j), unit(response.get(j)));
            }
            failure = "constraints";
            var similarity = new HashMap<Long, Double>();
            for (var entry : keys.entrySet()) {
                check();
                String prior = keys.get(entry.getKey() - cfg.windowMs());
                if (prior == null) continue;
                var a = vectors.get(prior);
                var b = vectors.get(entry.getValue());
                double cosine = 0;
                for (int i = 0; i < a.size(); i++) cosine += a.get(i) * b.get(i);
                similarity.put(entry.getKey(), cosine);
            }
            if (similarity.isEmpty()) return fixed("no_neighbors");
            List<Long> ends = boundaries(similarity);
            check();
            if (ends.isEmpty()) return fixed("count_limit");
            return result(SEMANTIC, "", ends, vectors);
        }

        List<Long> boundaries(Map<Long, Double> similarity) throws TimeoutException {
            List<Long> ends = new ArrayList<>();
            long from = 0;
            while (from < duration) {
                check();
                long target = from + cfg.targetMs();
                long limit = Math.min(from + cfg.maxMs(), duration - cfg.minMs());
                long cut = 0;
                double best = cfg.threshold();
                for (long t = from + cfg.minMs(); t <= limit; t += cfg.windowMs()) {
                    double score = similarity.getOrDefault(t, 1.0);
                    if (score < best || (cut != 0 && score == best && Math.abs(t - target) < Math.abs(cut - target))) {
                        best = score;
                        cut = t;
                    }
                }
                if (cut == 0) {
                    if (duration - from <= cfg.maxMs() && target > limit) cut = duration;
                    else if (limit < from + cfg.minMs()) cut = from + cfg.maxMs(); // unavoidable short tail
                    else cut = Math.min(target, limit / cfg.windowMs() * cfg.windowMs());
                }
                ends.add(cut);
                from = cut;
            }

            int cap = (int) Math.ceil(Math.ceil((double) duration / cfg.fixedMs()) * cfg.countFactor());
            while (ends.size() > cap) {
                check();
                int remove = -1;
                double best = Double.NEGATIVE_INFINITY;
                for (int i = 0; i + 1 < ends.size(); i++) {
                    long left = i == 0 ? 0 : ends.get(i - 1);
                    if (ends.get(i + 1) - left > cfg.maxMs()) continue;
                    // Compare the two facing windows; missing evidence has lowest priority.
                    double score = similarity.getOrDefault(ends.get(i), -2.0);
                    if (score > best) {
                        remove = i;
                        best = score;
                    }
                }
                if (remove < 0) return List.of();
                ends.remove(remove);
            }
            return ends;
        }
    }

    // A segment belongs to the window containing its start, even if it crosses the boundary.
    static Map<Long, List<VideoSegment>> windows(java.util.stream.Stream<VideoSegment> timeline, long windowMs) {
        return timeline.collect(Collectors.groupingBy(
                s -> s.startMs() / windowMs * windowMs, TreeMap::new, Collectors.toList()));
    }

    static String windowKey(String model, String text) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest((model + "\n" + text).getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String input(List<VideoSegment> segments) {
        String text = segments.stream().map(VideoSegment::transcript).filter(SourceSupport::usable)
                .collect(Collectors.joining("\n"));
        if (text.isBlank()) text = segments.stream().flatMap(s -> s.ocrTexts().stream())
                .filter(SourceSupport::usable).distinct().collect(Collectors.joining("\n"));
        return text.substring(0, text.offsetByCodePoints(0, Math.min(2000, text.codePointCount(0, text.length()))));
    }

    private List<Double> unit(List<Double> vector) {
        if (vector == null || vector.size() != cfg.dimensions()) throw new IllegalArgumentException();
        double sum = 0;
        for (double x : vector) sum += x * x;
        if (sum == 0 || !Double.isFinite(sum)) throw new IllegalArgumentException();
        double norm = Math.sqrt(sum);
        return vector.stream().map(x -> x / norm).toList();
    }
}
