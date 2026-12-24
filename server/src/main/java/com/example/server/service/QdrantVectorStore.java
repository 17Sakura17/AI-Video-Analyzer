package com.example.server.service;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.example.server.dto.VideoChunk;
import com.example.server.dto.SourceEvidence;
import java.util.Map;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
public class QdrantVectorStore {

    private static final Logger log = LoggerFactory.getLogger(QdrantVectorStore.class);
    private static final MediaType JSON_MEDIA_TYPE = MediaType.parse("application/json; charset=utf-8");

    private final boolean enabled;
    private final String baseUrl;
    private final String apiKey;
    private final String collection;
    private final AtomicBoolean collectionReady = new AtomicBoolean();
    private final OkHttpClient client = new OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build();

    public QdrantVectorStore(@Value("${vector.qdrant.enabled:true}") boolean enabled,
                             @Value("${vector.qdrant.url:http://localhost:6333}") String baseUrl,
                             @Value("${vector.qdrant.api-key:}") String apiKey,
                             @Value("${vector.qdrant.collection:video_chunks}") String collection) {
        if (!collection.matches("[A-Za-z0-9_-]{1,128}")) {
            throw new IllegalArgumentException("Qdrant collection name is invalid");
        }
        this.enabled = enabled;
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.apiKey = apiKey;
        this.collection = collection;
    }

    /** Reuse persisted vectors, including after a partial Qdrant write or collection loss. */
    void repair(Long id, List<VideoChunk> chunks) {
        if (!enabled) return;
        var valid = chunks.stream().filter(c -> !c.embedding().isEmpty()).toList();
        if (valid.isEmpty()) return;
        ensureCollection(valid.getFirst().embedding().size());
        for (int offset = 0; offset < valid.size(); offset += 128) {
            var batch = valid.subList(offset, Math.min(valid.size(), offset + 128));
            var body = JSONObject.of("ids", batch.stream().map(c -> pointId(id, c)).toList(),
                    "with_payload", false, "with_vector", false);
            try {
                String response = execute(request(baseUrl + "/collections/" + collection + "/points")
                        .post(RequestBody.create(body.toString(), JSON_MEDIA_TYPE)));
                var found = JSON.parseObject(response).getJSONArray("result");
                Set<String> ids = new HashSet<>();
                for (int i = 0; i < found.size(); i++) ids.add(found.getJSONObject(i).getString("id"));
                upsert(id, batch.stream().filter(c -> !ids.contains(pointId(id, c))).toList());
            } catch (RuntimeException ex) {
                collectionReady.set(false);
                throw ex;
            }
        }
    }

    public void upsert(Long mediaId, List<VideoChunk> chunks) {
        if (!enabled) return;
        List<VideoChunk> vectorized = chunks.stream().filter(chunk -> !chunk.embedding().isEmpty()).toList();
        if (vectorized.isEmpty()) return;
        try {
            ensureCollection(vectorized.get(0).embedding().size());
            JSONArray points = new JSONArray();
            for (VideoChunk chunk : vectorized) {
                JSONObject payload = new JSONObject();
                payload.put("mediaId", mediaId);
                payload.put("startMs", chunk.startTime());
                payload.put("endMs", chunk.endTime());
                if (chunk.indexVersion() != null) payload.put("chunkVersion", chunk.indexVersion());

                JSONObject point = new JSONObject();
                point.put("id", pointId(mediaId, chunk));
                point.put("vector", chunk.embedding());
                point.put("payload", payload);
                points.add(point);
            }
            JSONObject body = new JSONObject();
            body.put("points", points);
            execute(new Request.Builder()
                    .url(baseUrl + "/collections/" + collection + "/points?wait=true")
                    .put(RequestBody.create(body.toString(), JSON_MEDIA_TYPE)));
        } catch (RuntimeException e) {
            collectionReady.set(false);
            throw new IllegalStateException("Qdrant 分段向量写入失败", e);
        }
    }

    public List<VectorHit> search(Long mediaId, List<Double> queryEmbedding, int limit) {
        return search(mediaId, queryEmbedding, limit, null);
    }

    public List<VectorHit> search(Long mediaId, List<Double> queryEmbedding, int limit, String version) {
        if (!enabled || queryEmbedding.isEmpty()) return List.of();
        try {
            ensureCollection(queryEmbedding.size());
            JSONObject generation = version == null
                    ? JSONObject.of("is_empty", JSONObject.of("key", "chunkVersion"))
                    : match("chunkVersion", version);
            JSONObject filter = JSONObject.of("must", List.of(match("mediaId", mediaId), generation),
                    "must_not", List.of(match("kind", "source")));
            JSONArray points = query(queryEmbedding, limit, filter);
            if (points == null) return List.of();
            List<VectorHit> hits = new ArrayList<>(points.size());
            for (int i = 0; i < points.size(); i++) {
                JSONObject point = points.getJSONObject(i);
                JSONObject payload = point.getJSONObject("payload");
                if (payload == null) continue;
                hits.add(new VectorHit(
                        payload.getLongValue("startMs"),
                        payload.getLongValue("endMs"),
                        point.getDoubleValue("score")));
            }
            return hits;
        } catch (RuntimeException e) {
            collectionReady.set(false);
            throw new IllegalStateException("Qdrant 语义检索失败", e);
        }
    }

    private JSONObject match(String key, Object value) {
        return JSONObject.of("key", key, "match", JSONObject.of("value", value));
    }

    void removePreviousChunks(Long mediaId, String activeVersion) {
        if (!enabled || activeVersion == null) return;
        JSONObject filter = JSONObject.of("must", List.of(match("mediaId", mediaId)),
                "must_not", List.of(match("kind", "source"), match("chunkVersion", activeVersion)));
        execute(new Request.Builder().url(baseUrl + "/collections/" + collection + "/points/delete?wait=true")
                .post(RequestBody.create(JSONObject.of("filter", filter).toString(), JSON_MEDIA_TYPE)));
    }

    private JSONArray query(List<Double> embedding, int limit, JSONObject filter) {
        JSONObject body = JSONObject.of("query", embedding, "filter", filter, "limit", limit, "with_payload", true);
        String response = execute(new Request.Builder()
                .url(baseUrl + "/collections/" + collection + "/points/query")
                .post(RequestBody.create(body.toString(), JSON_MEDIA_TYPE)));
        return JSON.parseObject(response).getJSONObject("result").getJSONArray("points");
    }

    public Map<String, Double> sourceScores(Long mediaId, String grant, List<Double> embedding) {
        Map<String, Double> scores = new HashMap<>();
        if (!enabled || embedding.isEmpty()) return scores;
        ensureCollection(embedding.size());
        JSONObject filter = JSONObject.of("must", List.of(match("mediaId", mediaId),
                match("kind", "source"), match("grant", grant)));
        // At most 1000 comments per snapshot. Missing IDs also identify points needing backfill.
        JSONArray points = query(embedding, 1000, filter);
        for (int i = 0; i < points.size(); i++) {
            JSONObject point = points.getJSONObject(i);
            scores.put(point.getString("id"), point.getDoubleValue("score"));
        }
        return scores;
    }

    public boolean enabled() { return enabled; }

    public void upsertSources(String grant, List<SourceEvidence> items, List<List<Double>> embeddings) {
        if (!enabled || items.isEmpty()) return;
        ensureCollection(embeddings.getFirst().size());
        JSONArray points = new JSONArray();
        for (int i = 0; i < items.size(); i++) {
            SourceEvidence item = items.get(i);
            JSONObject payload = new JSONObject();
            payload.put("mediaId", item.mediaId());
            payload.put("kind", "source");
            payload.put("sourceType", item.sourceType().name());
            payload.put("grant", grant);
            payload.put("platform", item.platform());
            payload.put("platformVideoId", item.platformVideoId());
            payload.put("sourceId", item.sourceId());
            payload.put("publishedAtMs", item.publishedAtMs());
            points.add(JSONObject.of("id", item.evidenceId(), "vector", embeddings.get(i), "payload", payload));
        }
        execute(new Request.Builder().url(baseUrl + "/collections/" + collection + "/points?wait=true")
                .put(RequestBody.create(JSONObject.of("points", points).toString(), JSON_MEDIA_TYPE)));
    }

    /** Existing point IDs for one authorized snapshot grant, used for incremental indexing. */
    public Set<String> sourcePointIds(Long mediaId, String grant) {
        if (!enabled) return Set.of();
        JSONObject filter = JSONObject.of("must", List.of(match("mediaId", mediaId),
                match("kind", "source"), match("grant", grant)));
        Set<String> ids = new HashSet<>();
        Object offset = null;
        for (int page = 0; page < 20; page++) {
            JSONObject body = JSONObject.of("filter", filter, "limit", 256,
                    "with_payload", false, "with_vector", false);
            if (offset != null) body.put("offset", offset);
            String response = execute(new Request.Builder()
                    .url(baseUrl + "/collections/" + collection + "/points/scroll")
                    .post(RequestBody.create(body.toString(), JSON_MEDIA_TYPE)));
            JSONObject result = JSON.parseObject(response).getJSONObject("result");
            if (result == null) break;
            JSONArray points = result.getJSONArray("points");
            if (points != null) {
                for (int i = 0; i < points.size(); i++) {
                    JSONObject point = points.getJSONObject(i);
                    if (point != null && point.getString("id") != null) ids.add(point.getString("id"));
                }
            }
            offset = result.get("next_page_offset");
            if (offset == null || offset.toString().isBlank()) break;
        }
        return ids;
    }

    public void removeObsoleteSources(Set<String> active) {
        if (!enabled) return;
        JSONObject filter = JSONObject.of("must", List.of(match("kind", "source")));
        if (!active.isEmpty()) filter.put("must_not", List.of(JSONObject.of(
                "key", "grant", "match", JSONObject.of("any", active))));
        Request request = request(baseUrl + "/collections/" + collection + "/points/delete?wait=true")
                .post(RequestBody.create(JSONObject.of("filter", filter).toString(), JSON_MEDIA_TYPE)).build();
        try (Response response = client.newCall(request).execute()) {
            if (!response.isSuccessful() && response.code() != 404)
                throw new IllegalStateException("Qdrant cleanup HTTP " + response.code());
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Qdrant cleanup failed", e);
        }
    }

    public void deleteMedia(Long mediaId) {
        if (!enabled) return;
        try {
            JSONObject match = new JSONObject();
            match.put("value", mediaId);
            JSONObject condition = new JSONObject();
            condition.put("key", "mediaId");
            condition.put("match", match);
            JSONObject filter = new JSONObject();
            filter.put("must", List.of(condition));
            JSONObject body = new JSONObject();
            body.put("filter", filter);
            execute(new Request.Builder()
                    .url(baseUrl + "/collections/" + collection + "/points/delete?wait=true")
                    .post(RequestBody.create(body.toString(), JSON_MEDIA_TYPE)));
        } catch (RuntimeException e) {
            log.warn("qdrant_media_cleanup_failed mediaId={}", mediaId, e);
        }
    }

    private void ensureCollection(int vectorSize) {
        if (collectionReady.get()) return;
        synchronized (collectionReady) {
            if (collectionReady.get()) return;
            Request.Builder lookup = request(baseUrl + "/collections/" + collection).get();
            try (Response response = client.newCall(lookup.build()).execute()) {
                if (response.isSuccessful()) {
                    collectionReady.set(true);
                    return;
                }
                if (response.code() != 404) {
                    throw new IllegalStateException("Qdrant collection lookup failed: " + response.code());
                }
            } catch (Exception e) {
                throw new IllegalStateException("Qdrant collection lookup failed", e);
            }

            JSONObject vectors = new JSONObject();
            vectors.put("size", vectorSize);
            vectors.put("distance", "Cosine");
            JSONObject body = new JSONObject();
            body.put("vectors", vectors);
            execute(request(baseUrl + "/collections/" + collection)
                    .put(RequestBody.create(body.toString(), JSON_MEDIA_TYPE)));
            collectionReady.set(true);
        }
    }

    private String execute(Request.Builder request) {
        try (Response response = client.newCall(withApiKey(request).build()).execute()) {
            String body = response.body() == null ? "" : response.body().string();
            if (!response.isSuccessful()) {
                throw new IllegalStateException("Qdrant API failed: " + response.code() + " " + body);
            }
            return body;
        } catch (Exception e) {
            throw new IllegalStateException("Qdrant request failed", e);
        }
    }

    private Request.Builder request(String url) {
        return withApiKey(new Request.Builder().url(url));
    }

    private Request.Builder withApiKey(Request.Builder request) {
        if (!apiKey.isBlank()) request.header("api-key", apiKey);
        return request;
    }

    private String pointId(Long mediaId, VideoChunk chunk) {
        String source = mediaId + ":" + chunk.startTime() + ":" + chunk.endTime();
        if (chunk.indexVersion() != null) source += ":" + chunk.indexVersion();
        return UUID.nameUUIDFromBytes(source.getBytes(StandardCharsets.UTF_8)).toString();
    }

    public record VectorHit(long startMs, long endMs, double score) {
    }
}
