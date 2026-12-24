package com.example.server.source;

import com.example.server.source.YouTubeClient.Comment;
import com.example.server.source.YouTubeClient.Comments;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** One request per numbered page. No browser session, redirects, retries or reply expansion. */
@Component
public class BilibiliClient {
    private final ObjectMapper json;
    private final HttpUrl endpoint;
    private final int limit;
    private final int pages;
    private final long timeoutMs;
    private final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS)
            .followRedirects(false).retryOnConnectionFailure(false).build();

    @Autowired
    public BilibiliClient(ObjectMapper json, @Value("${bilibili.ingest-approved:false}") boolean ingest,
                          @Value("${bilibili.comments-approved:false}") boolean comments,
                          @Value("${bilibili.max-comments:100}") int limit,
                          @Value("${bilibili.max-pages:10}") int pages,
                          @Value("${bilibili.timeout-ms:30000}") long timeoutMs) {
        this(json, HttpUrl.get("https://api.bilibili.com/x/v2/reply"),
                ingest && comments ? limit : 0, pages, timeoutMs);
    }

    BilibiliClient(ObjectMapper json, HttpUrl endpoint, int limit, int pages, long timeoutMs) {
        this.json = json;
        this.endpoint = endpoint;
        this.limit = Math.clamp(limit, 0, 100);
        this.pages = Math.clamp(pages, 1, 20);
        this.timeoutMs = Math.clamp(timeoutMs, 100L, 120000L);
    }

    public Comments comments(String aid) {
        if (limit == 0) return new Comments("SKIPPED", List.of());
        if (aid == null || !aid.matches("[1-9][0-9]{0,18}")) return new Comments("UNKNOWN", List.of());
        var rows = new LinkedHashMap<String, Comment>();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        // Keep ps fixed: changing it on the last request changes the pn offset.
        int size = Math.min(20, limit);
        String status = "PAGE_LIMIT";
        try {
            for (int page = 1; page <= pages; page++) {
                JsonNode response = get(aid, page, size, deadline);
                JsonNode code = response.path("code");
                if (!code.isIntegralNumber() || !code.canConvertToInt()) {
                    status = "UNKNOWN";
                    break;
                }
                if (code.asInt() != 0) {
                    status = switch (code.asInt()) {
                        case -101, -403 -> "DENIED";
                        case 12002 -> "DISABLED";
                        case -412, -509 -> "RATE_LIMITED";
                        default -> "FAILED";
                    };
                    break;
                }
                JsonNode data = response.path("data");
                JsonNode replies = data.path("replies");
                JsonNode paging = data.path("page");
                long count = paging.path("count").asLong(-1);
                int actualSize = paging.path("size").asInt(size);
                if (paging.path("num").asInt(page) != page || actualSize <= 0 || !replies.isArray()) {
                    status = "UNKNOWN";
                    break;
                }
                if (replies.isEmpty()) {
                    status = page == 1 && count == 0 ? "EMPTY" : "UNKNOWN";
                    break;
                }
                for (JsonNode row : replies) {
                    String parent = row.path("parent_str").asText(row.path("parent").asText("0"));
                    String root = row.path("root_str").asText(row.path("root").asText("0"));
                    if (!"0".equals(parent) || !"0".equals(root) || !aid.equals(row.path("oid").asText(aid))) continue;
                    String id = row.path("rpid_str").asText(row.path("rpid").asText());
                    JsonNode message = row.path("content").path("message");
                    if (!message.isTextual()) continue;
                    String text = message.textValue().strip();
                    long seconds = row.path("ctime").asLong();
                    if (!id.matches("[1-9][0-9]{0,254}") || text.isBlank() || seconds <= 0
                            || seconds >= 253402300800L || text.getBytes(StandardCharsets.UTF_8).length > 65535) continue;
                    // Existing NOT NULL column. The Bilibili UI does not present this placeholder as a vote count.
                    rows.putIfAbsent(id, new Comment(id, text, 0, seconds * 1000));
                    if (rows.size() == limit) return new Comments("OK", List.copyOf(rows.values()));
                }
                if (count > 0 && (long) page * actualSize >= count) {
                    status = rows.isEmpty() ? "UNKNOWN" : "OK";
                    break;
                }
            }
        } catch (InterruptedIOException e) {
            status = "TIMEOUT";
        } catch (IOException | RuntimeException e) {
            status = "FAILED";
        }
        return new Comments(!rows.isEmpty() && !"OK".equals(status) ? "PARTIAL" : status, List.copyOf(rows.values()));
    }

    private JsonNode get(String aid, int page, int size, long deadline) throws IOException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0 || Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
        // 未登录时按时间排序（sort=0）返回空 page/replies；sort=2 可取得平台当前
        // 公开给访客的热门评论。后续页仍可能为空，由调用方记录为 PARTIAL。
        HttpUrl url = endpoint.newBuilder().addQueryParameter("type", "1").addQueryParameter("oid", aid)
                .addQueryParameter("pn", String.valueOf(page)).addQueryParameter("ps", String.valueOf(size))
                .addQueryParameter("sort", "2").addQueryParameter("nohot", "1").build();
        var call = http.newCall(new Request.Builder().url(url).build());
        call.timeout().timeout(remaining, TimeUnit.NANOSECONDS);
        try (var response = call.execute()) {
            if (response.code() == 401 || response.code() == 403) return json.createObjectNode().put("code", -403);
            if (response.code() == 429 || response.code() == 412) return json.createObjectNode().put("code", -412);
            if (!response.isSuccessful() || response.body() == null) throw new IOException();
            byte[] body = response.body().byteStream().readNBytes(4_194_305);
            if (body.length > 4_194_304) throw new IOException();
            return json.readTree(body);
        }
    }
}
