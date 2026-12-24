package com.example.server.source;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import okhttp3.HttpUrl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.junit.jupiter.api.Assertions.*;

class YouTubeClientTest {
    private static final String ID = "Abcd0123_-Z";
    private static final String ITEM = """
            {"id":"thread","snippet":{"topLevelComment":{"id":"%s","snippet":{
            "textDisplay":"示例 <b>用户评论</b>","likeCount":9,"publishedAt":"2025-01-02T00:00:00Z"}}}}
            """;
    private final String key = UUID.randomUUID().toString();
    private final ConcurrentLinkedQueue<Reply> replies = new ConcurrentLinkedQueue<>();
    private final List<HttpUrl> requests = new ArrayList<>();
    private HttpServer server;
    private HttpUrl base;
    private record Reply(int code, String body) {}

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        base = HttpUrl.get("http://127.0.0.1:" + server.getAddress().getPort() + "/youtube/v3/");
        server.createContext("/", exchange -> {
            try (exchange) {
                requests.add(base.resolve(exchange.getRequestURI().toString()));
                if (!key.equals(exchange.getRequestHeaders().getFirst("X-Goog-Api-Key"))) {
                    exchange.sendResponseHeaders(403, -1);
                    return;
                }
                Reply reply = replies.remove();
                byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(reply.code(), bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
    }

    @AfterEach
    void stop() { server.stop(0); }

    private YouTubeClient client(int limit) {
        return new YouTubeClient(new ObjectMapper(), key, limit, base);
    }

    @Test
    void recognizesOnlyVideoLinks() {
        for (String prefix : List.of("youtu.be/", "www.youtube.com/watch?v=", "m.youtube.com/shorts/",
                "youtube.com/live/", "www.youtube-nocookie.com/embed/")) {
            String link = "https://" + prefix + ID;
            assertEquals(new YouTubeLink(ID, link), YouTubeLink.parse(link));
        }
        assertNull(YouTubeLink.parse("https://youtube.com.invalid/watch?v=" + ID));
        assertNull(YouTubeLink.parse("https://www.bilibili.com/video/test"));
        assertThrows(IllegalArgumentException.class, () -> YouTubeLink.parse("https://youtube.com/watch?v=x"));
    }

    @Test
    void mapsVideoSnippetAndKeepsKeyOutOfUrl() {
        replies.add(new Reply(200, """
                {"items":[{"id":"Abcd0123_-Z","snippet":{"title":"标题","description":"说明",
                "channelTitle":"作者","publishedAt":"2025-01-01T00:00:00Z"}}]}
                """));
        assertEquals(new YouTubeClient.Video("标题","说明","作者",1735689600000L), client(5).video(ID));
        assertEquals("/youtube/v3/videos", requests.getFirst().encodedPath());
        assertEquals(ID, requests.getFirst().queryParameter("id"));
        assertFalse(requests.getFirst().toString().contains(key));
    }

    @Test
    void paginatesDeduplicatesAndStopsAtLimit() {
        replies.add(new Reply(200, """
                {"nextPageToken":"a+b/=","items":[%s]}
                """.formatted(ITEM.formatted("a"))));
        replies.add(new Reply(200, """
                {"nextPageToken":"unused","items":[%s,%s,%s]}
                """.formatted(ITEM.formatted("a"), ITEM.formatted("A"), ITEM.formatted("extra"))));
        var result = client(2).comments(ID);
        assertEquals("OK", result.status());
        assertEquals(2, result.items().size());
        assertEquals(new YouTubeClient.Comment("A", "示例 <b>用户评论</b>", 9, 1735776000000L), result.items().getLast());
        assertEquals(2, requests.size());
        assertEquals("2", requests.getFirst().queryParameter("maxResults"));
        assertEquals("1", requests.getLast().queryParameter("maxResults"));
        assertEquals("a+b/=", requests.getLast().queryParameter("pageToken"));
        assertEquals("plainText", requests.getFirst().queryParameter("textFormat"));
        assertEquals(ID, requests.getFirst().queryParameter("videoId"));
    }

    @Test
    void retainsPartialCommentsOnQuotaFailure() {
        replies.add(new Reply(200, """
                {"nextPageToken":"more","items":[%s]}
                """.formatted(ITEM.formatted("a"))));
        replies.add(new Reply(403, "{\"error\":{\"errors\":[{\"reason\":\"quotaExceeded\"}]}}"));
        var result = client(250).comments(ID);
        assertEquals("100", requests.getFirst().queryParameter("maxResults"));
        assertEquals("QUOTA", result.status());
        assertEquals(1, result.items().size());
    }

    @Test
    void handlesDisabledUnavailableInvalidResponseAndRateLimit() {
        replies.add(new Reply(403, "{\"error\":{\"errors\":[{\"reason\":\"commentsDisabled\"}]}}"));
        replies.add(new Reply(200, "{\"items\":[]}"));
        replies.add(new Reply(500, "bad gateway"));
        replies.add(new Reply(429, "{}"));
        var api = client(1);
        assertEquals("DISABLED", api.comments(ID).status());
        assertEquals("UNAVAILABLE", assertThrows(YouTubeClient.Failure.class, () -> api.video(ID)).getMessage());
        assertEquals("FAILED", api.comments(ID).status());
        assertEquals("QUOTA", api.comments(ID).status());
    }

    @Test
    void rejectsRepeatingPageTokens() {
        var repeat = new Reply(200, "{\"nextPageToken\":\"loop\",\"items\":[]}");
        replies.add(repeat);
        replies.add(repeat);
        assertEquals("FAILED", client(10).comments(ID).status());
        assertEquals(2, requests.size());
    }

    @Test
    void noKeyOrZeroLimitSendsNothing() {
        assertEquals("SKIPPED", client(0).comments(ID).status());
        assertEquals("NO_KEY", new YouTubeClient(new ObjectMapper(), "", 100, base).comments(ID).status());
        assertTrue(requests.isEmpty());
    }
}
