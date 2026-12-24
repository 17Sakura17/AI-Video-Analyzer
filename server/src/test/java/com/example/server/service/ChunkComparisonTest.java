package com.example.server.service;

import com.example.server.dto.VideoContext;
import com.example.server.utils.DeepSeekUtils;
import com.example.server.utils.EmbeddingUtils;
import com.example.server.utils.MinioUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.nio.file.Path;
import java.util.Map;

import static com.example.server.service.ChunkSettings.Strategy.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Opt in only with a locally authored, approved fixture. Each pass allows at most three LLM calls. */
class ChunkComparisonTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "CHUNK_LIVE_FIXTURE", matches = ".+")
    void compare() throws Exception {
        var dir = Path.of(System.getenv("CHUNK_LIVE_FIXTURE"));
        var json = new ObjectMapper();
        var context = json.readValue(dir.resolve("fixture.json").toFile(), VideoContext.class);
        var storage = mock(MinioUtils.class);
        when(storage.isManagedFile(context.source())).thenReturn(true);
        when(storage.readableSource(context.source())).thenReturn(dir.resolve("phase5.mp4").toString());
        var cfg = new ChunkSettings(SEMANTIC, 60000, 180000, 300000, 480000, 300000,
                0.6, 1.5, 3600000, 10000, 16, 1024);
        var env = System.getenv();
        String key = env.get("SILICONFLOW_API_KEY");
        String url = env.get("SILICONFLOW_BASE_URL");
        String model = env.get("EMBEDDING_MODEL");
        var embedding = new EmbeddingUtils(key, url, model);
        var planner = new SemanticChunkPlanner(cfg, embedding, new VideoDurationProbe(storage, ""), model);
        var telemetry = mock(AgentTelemetry.class);
        var executor = new ThreadPoolTaskExecutor();
        executor.initialize();
        try {
            var llm = new DeepSeekUtils(key, url, env.get("LLM_MODEL"),
                    Boolean.valueOf(env.get("LLM_ENABLE_THINKING")), 45, 0, 0, 0, telemetry, json, executor);
            var service = new VideoChunkingService(llm, embedding, telemetry, planner, new AnalysisVersions("ctx", "v2", "test"));
            for (var strategy : java.util.List.of(SEMANTIC, FIXED)) {
                var budget = new LibraryBudget(12, 50000, 0, 24000);
                long start = System.nanoTime();
                var build = service.build(1L, context, budget, strategy, Map::of);
                long count = build.chunks().stream().filter(c -> !c.embedding().isEmpty()).count();
                System.out.printf("LIVE %s summaries=%d vectors=%d totalMs=%d%n", build.report(),
                        budget.calls(), count, (System.nanoTime() - start) / 1000000);
                assertEquals(strategy, build.report().strategy());
                assertEquals(build.chunks().size(), count);
                assertEquals(context.segments(), build.chunks().stream().flatMap(c -> c.rawSegments().stream()).toList());
                verify(telemetry, never()).incrementCurrent(eq("summaryFallbacks"), anyLong());
                if (strategy == SEMANTIC) {
                    var cached = planner.plan(context, SEMANTIC, build::windows);
                    assertEquals(build.report().endsMs(), cached.ends());
                    assertEquals(0, cached.batches());
                    System.out.printf("REUSE windows=%d timeMs=%d%n", cached.reused(), cached.elapsedMs());
                }
            }
        } finally {
            executor.shutdown();
        }
    }
}
