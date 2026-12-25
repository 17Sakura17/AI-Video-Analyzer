package com.example.server.service;

import com.example.server.dto.SourceEvidence;
import com.example.server.dto.VideoChunk;
import com.example.server.dto.VideoContext;
import com.example.server.dto.VideoContext.VideoSegment;
import com.example.server.service.VideoEvidenceRetrievalService.Ranked;
import com.example.server.source.ApprovedSources.Snapshot;
import com.example.server.utils.DeepSeekUtils;
import com.example.server.utils.EmbeddingUtils;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static com.example.server.dto.SourceType.*;
import static com.example.server.service.ChunkSettings.Strategy.SEMANTIC;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.*;

/** Frozen RAG100 inputs, real planner and retrieval code, in-memory infrastructure only. */
class Rag100WindowScoringTest {
    private final Path root = Path.of("../evaluation/rag100");
    private final PhaseSixTest fixture = new PhaseSixTest();
    private final ChunkSettings cfg = new ChunkSettings(SEMANTIC, 60_000, 180_000, 300_000,
            480_000, 300_000, .6, 1.5, 3_600_000, 10_000, 16, 1024);
    private final AnalysisVersions versions = new AnalysisVersions(cfg, "fixture", fixture.model, "fixture");

    private JsonNode read(String name) throws IOException {
        return fixture.json.readTree(root.resolve(name + ".json").toFile());
    }

    private void loadVectors() throws IOException {
        var bytes = ByteBuffer.wrap(Files.readAllBytes(root.resolve("data/bge-m3.f32"))).order(ByteOrder.LITTLE_ENDIAN);
        for (String file : List.of("sources", "chunk_inputs", "query_inputs")) {
            for (var key : read("data/" + file)) {
                var vector = new ArrayList<Double>(cfg.dimensions());
                for (int i = 0; i < cfg.dimensions(); i++) vector.add((double) bytes.getFloat());
                fixture.vectors.put(key.asText(), vector);
            }
        }
        assertFalse(bytes.hasRemaining());
    }

    private List<VideoChunk> chunks(long id, List<VideoSegment> segments, JsonNode rows) {
        var chunks = new ArrayList<VideoChunk>();
        for (var c : rows) {
            if (c.get("video").asLong() != id || !"SEMANTIC".equals(c.get("strategy").asText())) continue;
            int start = c.get("start").asInt(), end = c.get("end").asInt();
            String summary = c.get("summary").asText();
            var terms = new ArrayList<String>();
            c.get("keywords").forEach(k -> terms.add(k.asText()));
            var vector = fixture.vectors.get(summary + "\n" + String.join(" ", terms));
            assertNotNull(vector);
            chunks.add(new VideoChunk(start * 60_000L, end * 60_000L, summary, terms,
                    segments.subList(start, end), vector, versions.index() + "-SEMANTIC-fixture"));
        }
        return chunks;
    }

    @Test void frozenQuestionsPreserveBaselineAndReproduceWindowRanking() throws IOException {
        assumeTrue(Files.isDirectory(root), "Standalone server checkout without the RAG100 fixtures");
        loadVectors();
        fixture.llm = mock(DeepSeekUtils.class);
        var baseline = new HashMap<String, JsonNode>();
        for (var row : read("results/run")) {
            if ("C2".equals(row.path("group").asText())) baseline.put(row.get("id").asText(), row);
        }
        var windows = read("../rag100-w30/rankings");
        var questions = read("data/questions");
        var rows = read("data/chunks");
        var tested = new HashSet<String>();
        for (var v : read("data/videos")) {
            long id = v.get("id").asLong();
            var segs = new ArrayList<VideoSegment>();
            for (var s : v.get("segments")) {
                long start = s.get("minute").asLong() * 60_000L;
                segs.add(new VideoSegment(start, start + 60_000, s.get("asr").asText(),
                        List.of(s.get("ocr").asText()), List.of()));
            }
            var chunks = chunks(id, segs, rows);
            var probe = mock(VideoDurationProbe.class);
            when(probe.durationMs(anyString(), anyLong())).thenReturn(1_800_000L);
            var embedding = mock(EmbeddingUtils.class);
            when(embedding.embedBatch(anyList(), any())).thenAnswer(call ->
                    call.<List<String>>getArgument(0).stream().map(fixture.vectors::get).toList());
            var planner = new SemanticChunkPlanner(cfg, embedding, probe, fixture.model);
            var plan = planner.plan(new VideoContext("fixture", "", segs), SEMANTIC, Map::of);
            assertEquals(SEMANTIC, plan.strategy(), plan.reason());
            assertEquals(chunks.stream().map(VideoChunk::endMs).toList(), plan.ends());
            var online = new ArrayList<SourceEvidence>();
            online.add(SourceEvidence.online(id, TITLE, "fixture", "T", v.get("title").asText(), null));
            online.add(SourceEvidence.online(id, DESCRIPTION, "fixture", "D", v.get("description").asText(), null));
            int n = 0;
            for (var item : v.get("comments")) {
                online.add(SourceEvidence.online(id, COMMENT, "fixture", "C" + (++n), item.asText(), null));
            }
            var snapshot = new Snapshot("fixture:TITLE,fixture:DESCRIPTION,fixture:COMMENT", online);
            var service = fixture.service(new PhaseSixTest.Media(id, "", Map.of(), List.of(), chunks, snapshot));
            var cache = mock(AgentCheckpointService.class);
            var scoring = new SegmentWindowScoring(cache, cfg, versions, fixture.model);
            for (var q : questions) {
                if (q.get("video").asLong() != id) continue;
                String key = q.get("id").asText(), text = q.get("text").asText();
                assertTrue(tested.add(key));
                var sources = SourcePlan.fallback(text);
                var query = service.sharedQuery(text, List.of());
                service.configureWindowScoring(false, scoring);
                var control = service.ranked(id, query, chunks, sources, snapshot);
                compare(key, baseline.get(key), control);
                service.configureWindowScoring(true, scoring);
                when(cache.loadWindowVectors(id)).thenReturn(plan.vectors());
                var ranked = service.ranked(id, query, chunks, sources, snapshot);
                compare(key, windows.get(key), ranked);

                // Hold query planning constant to compare entry points, not live LLM rewrites.
                when(fixture.llm.planRetrieval(text)).thenReturn(query.intent());
                assertEquals(ranked.stream().map(Ranked::item).toList(),
                        service.search(id, text, chunks, sources, snapshot), key);

                when(cache.loadWindowVectors(id)).thenReturn(Map.of());
                assertEquals(control, service.ranked(id, query, chunks, sources, snapshot), key);
                assertEquals(control.stream().map(Ranked::item).toList(),
                        service.search(id, text, chunks, sources, snapshot), key);
            }
        }
        assertEquals(100, tested.size());
        verify(fixture.llm, times(2 * tested.size())).planRetrieval(anyString());
        assertEquals(baseline.keySet(), tested);
        assertEquals(tested.size(), windows.size());
    }

    private static void compare(String id, JsonNode expected, List<Ranked> hits) {
        assertNotNull(expected, id);
        assertEquals(expected.get("order").size(), Math.min(5, hits.size()), id);
        for (int i = 0; i < Math.min(5, hits.size()); i++) {
            var hit = hits.get(i);
            var e = hit.item();
            String code = e.sourceType().timed() ? (e.sourceType() == ASR ? "A" : "O") + e.startMs() / 60_000 : e.sourceId();
            assertEquals(expected.get("order").get(i).asText(), code, id);
            assertEquals(expected.get("scores").get(i).asDouble(), hit.score(), 1e-12, id);
        }
    }
}
