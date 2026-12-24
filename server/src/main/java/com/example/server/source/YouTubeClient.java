package com.example.server.source;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

@Component
public class YouTubeClient {
    private static final Logger log = LoggerFactory.getLogger(YouTubeClient.class);
    public record Video(String title, String description, String author, long publishedAtMs) {}
    public record Comment(String commentId, String content, long likeCount, long publishedAtMs) {}
    public record Comments(String status, List<Comment> items) {}

    static final class Failure extends RuntimeException {
        Failure(String status) { super(status); }
    }

    private final ObjectMapper json;
    private final String key;
    private final int limit;
    private final HttpUrl base;
    private final int pageSize;
    private final OkHttpClient http;

    @Autowired
    public YouTubeClient(ObjectMapper json, @Value("${youtube.api-key:}") String key,
                         @Value("${youtube.max-comments:100}") int limit,
                         @Value("${youtube.page-size:100}") int pageSize,
                         @Value("${youtube.http-proxy:}") String proxy) {
        this(json, key, limit, pageSize, proxy, HttpUrl.get("https://youtube.googleapis.com/youtube/v3/"));
    }

    YouTubeClient(ObjectMapper json, String key, int limit, HttpUrl base) {
        this(json, key, limit, 100, "", base);
    }

    private YouTubeClient(ObjectMapper json, String key, int limit, int pageSize, String proxy, HttpUrl base) {
        this.json = json;
        this.key = key.trim();
        this.limit = Math.clamp(limit, 0, 1000);
        this.pageSize = Math.clamp(pageSize, 1, 100);
        this.base = base;
        var builder = new OkHttpClient.Builder()
                .connectTimeout(4, TimeUnit.SECONDS).callTimeout(10, TimeUnit.SECONDS)
                .followRedirects(false).retryOnConnectionFailure(false);
        if (!proxy.isBlank()) {
            HttpUrl address = HttpUrl.parse(proxy.trim());
            if (address == null || !address.scheme().equals("http") || !address.username().isEmpty()
                    || !address.password().isEmpty() || !address.encodedPath().equals("/")
                    || address.query() != null || address.fragment() != null) {
                throw new IllegalArgumentException("YOUTUBE_HTTP_PROXY 必须为不含认证信息的 HTTP 代理地址");
            }
            builder.proxy(new Proxy(Proxy.Type.HTTP, new InetSocketAddress(address.host(), address.port())));
        }
        http = builder.build();
    }

    public boolean configured() { return !key.isBlank(); }

    public Video video(String videoId) {
        JsonNode items = get(endpoint("videos").addQueryParameter("id", videoId)).path("items");
        if (items.isEmpty()) throw new Failure("UNAVAILABLE");
        JsonNode item = items.get(0);
        if (!videoId.equals(item.path("id").asText())) throw new Failure("FAILED");
        JsonNode snippet = item.path("snippet");
        return new Video(required(snippet, "title"), snippet.path("description").asText(""),
                required(snippet, "channelTitle"), published(snippet));
    }

    public Comments comments(String videoId) {
        if (limit == 0) return new Comments("SKIPPED", List.of());
        var results = new LinkedHashMap<String, Comment>();
        Set<String> tokens = new HashSet<>();
        String token = null;
        String status = "OK";
        try {
            do {
                // Avoid endless pagination even if the upstream returns unique empty pages.
                if (tokens.size() >= 20) throw new Failure("PAGE_LIMIT");
                int requested = Math.min(pageSize, limit - results.size());
                HttpUrl.Builder url = endpoint("commentThreads")
                        .addQueryParameter("videoId", videoId)
                        .addQueryParameter("textFormat", "plainText")
                        .addQueryParameter("order", "time")
                        .addQueryParameter("maxResults", String.valueOf(requested));
                if (token != null) url.addQueryParameter("pageToken", token);
                JsonNode page = get(url);
                int empty = 0;
                int duplicate = 0;
                for (JsonNode thread : page.path("items")) {
                    JsonNode comment = thread.path("snippet").path("topLevelComment");
                    JsonNode snippet = comment.path("snippet");
                    String id = required(comment, "id");
                    // Some public threads have an ID and publication time but no readable text.
                    // They must not abort the page or count towards the requested number of comments.
                    String content = snippet.path("textDisplay").asText("");
                    if (content.isBlank()) content = snippet.path("textOriginal").asText("");
                    if (content.isBlank()) {
                        empty++;
                        continue;
                    }
                    if (results.containsKey(id)) {
                        duplicate++;
                        continue;
                    }
                    results.put(id, new Comment(id, content, snippet.path("likeCount").asLong(), published(snippet)));
                    if (results.size() == limit) break;
                }
                log.info("youtube_comment_page page={} requested={} received={} empty={} duplicate={} unique={}",
                        tokens.size() + 1, requested, page.path("items").size(), empty, duplicate, results.size());
                token = page.path("nextPageToken").asText("");
                if (token.isBlank() || results.size() >= limit) break;
                if (!tokens.add(token)) throw new Failure("FAILED");
            } while (true);
        } catch (Failure e) {
            status = e.getMessage();
        } catch (RuntimeException e) {
            status = "FAILED";
        }
        return new Comments(status, List.copyOf(results.values()));
    }

    private HttpUrl.Builder endpoint(String resource) {
        return base.newBuilder().addPathSegment(resource).addQueryParameter("part", "snippet");
    }

    private JsonNode get(HttpUrl.Builder url) {
        if (!configured()) throw new Failure("NO_KEY");
        Request request = new Request.Builder().url(url.build()).header("X-Goog-Api-Key", key).build();
        try (Response response = http.newCall(request).execute()) {
            if (response.code() == 429) throw new Failure("QUOTA");
            if (response.code() == 404) throw new Failure("UNAVAILABLE");
            JsonNode body = json.readTree(response.body().byteStream());
            if (!response.isSuccessful()) {
                String reason = body.at("/error/errors/0/reason").asText();
                if ("commentsDisabled".equals(reason)) throw new Failure("DISABLED");
                if (Set.of("quotaExceeded", "dailyLimitExceeded",
                        "rateLimitExceeded", "userRateLimitExceeded").contains(reason)) throw new Failure("QUOTA");
                if (response.code() == 403 || "keyInvalid".equals(reason)) throw new Failure("DENIED");
                throw new Failure("FAILED");
            }
            if (!body.path("items").isArray()) throw new Failure("FAILED");
            return body;
        } catch (IOException e) {
            log.warn("youtube_request_failed type={}", e.getClass().getSimpleName());
            throw new Failure("FAILED");
        }
    }

    private static String required(JsonNode node, String field) {
        if (!node.path(field).isTextual() || node.path(field).asText().isBlank()) throw new Failure("FAILED");
        return node.path(field).asText();
    }

    private static long published(JsonNode snippet) {
        try {
            return Instant.parse(required(snippet, "publishedAt")).toEpochMilli();
        } catch (java.time.DateTimeException e) {
            throw new Failure("FAILED");
        }
    }
}
