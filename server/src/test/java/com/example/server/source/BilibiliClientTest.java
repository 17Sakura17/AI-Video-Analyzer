package com.example.server.source;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import okhttp3.HttpUrl;
import org.junit.jupiter.api.*;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class BilibiliClientTest {
    private final ConcurrentLinkedQueue<String> responses = new ConcurrentLinkedQueue<>();
    private final List<HttpUrl> calls = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private HttpUrl url;

    @BeforeEach void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        url = HttpUrl.get("http://127.0.0.1:" + server.getAddress().getPort() + "/x/v2/reply");
        server.createContext("/", exchange -> {
            try (exchange) {
                calls.add(url.resolve(exchange.getRequestURI().toString()));
                String result = responses.remove();
                if ("slow".equals(result)) {
                    try { Thread.sleep(1000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
                byte[] bytes = result.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders("403".equals(result) ? 403 : 200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
    }

    @AfterEach void stop() { server.stop(0); }

    private BilibiliClient client(int limit, int pages) {
        return new BilibiliClient(new ObjectMapper(), url, limit, pages, 3000);
    }

    private String row(long n) {
        return """
                {"rpid":%d,"parent":0,"oid":99,"ctime":1700000000,"like":50,"member":{"uname":"hidden"},
                 "content":{"message":" 测试正文 "},"replies":[{"rpid":1000,"content":{"message":"回复"}}]}
                """.formatted(n);
    }

    private String page(int count, String rows) {
        return """
                {"code":0,"data":{"page":{"count":%d},"replies":[%s]}}
                """.formatted(count, rows);
    }

    @Test void stopsAt100BeforeSixthPage() {
        for (int p = 0; p < 6; p++) responses.add(page(120, IntStream.rangeClosed(p * 20 + 1, p * 20 + 20)
                .mapToObj(this::row).collect(Collectors.joining(","))));
        var result = client(100, 10).comments("99");
        assertEquals("OK", result.status());
        assertEquals(100, result.items().size());
        assertEquals("100", result.items().getLast().commentId());
        assertEquals(5, calls.size());
        for (int i = 0; i < calls.size(); i++) {
            assertEquals(String.valueOf(i + 1), calls.get(i).queryParameter("pn"));
            assertEquals("20", calls.get(i).queryParameter("ps"));
            assertEquals("99", calls.get(i).queryParameter("oid"));
            assertEquals("2", calls.get(i).queryParameter("sort"));
        }
    }

    @Test void skipsDuplicatesBlanksRepliesAndInvalidDatesAcrossPages() {
        String first = row(9007199254740995L);
        responses.add(page(30, String.join(",", first, row(2).replace("测试正文", ""),
                row(3).replace("1700000000", "0"), row(4).replace("\"parent\":0", "\"parent\":42"))));
        responses.add(page(30, first + "," + row(5)));
        var result = client(2, 10).comments("99");
        assertEquals(List.of(new YouTubeClient.Comment("9007199254740995", "测试正文", 0, 1700000000000L),
                new YouTubeClient.Comment("5", "测试正文", 0, 1700000000000L)), result.items());
        assertEquals(2, calls.size());
    }

    @Test void emptyFailureUnknownAndPartialAreDistinct() {
        responses.addAll(List.of(page(0, ""), page(20, ""), "{}", "{\"code\":-101}", "403", "bad json",
                "{\"code\":12002}", page(60, row(12)), "{\"code\":-101}"));
        var client = client(100, 10);
        for (var expected : List.of("EMPTY", "UNKNOWN", "UNKNOWN", "DENIED", "DENIED", "FAILED", "DISABLED"))
            assertEquals(expected, client.comments("99").status());
        var result = client.comments("99");
        assertEquals("PARTIAL", result.status());
        assertEquals("12", result.items().getFirst().commentId());
    }

    @Test void pageBudgetAndAuthorization() {
        assertEquals("SKIPPED", new BilibiliClient(new ObjectMapper(), false, true, 100, 10, 3000)
                .comments("99").status());
        assertEquals("SKIPPED", new BilibiliClient(new ObjectMapper(), true, false, 100, 10, 3000)
                .comments("99").status());
        assertEquals("UNKNOWN", client(100, 2).comments(null).status());
        assertTrue(calls.isEmpty());
        responses.addAll(List.of(page(500, row(1)), page(500, row(1))));
        assertEquals("PARTIAL", client(100, 2).comments("99").status());
        assertEquals(2, calls.size());
    }

    @Test void stopsAtEndAndSkipsNestedOrUnrelatedRows() {
        responses.add(page(3, String.join(",", row(1).replace("\"oid\":99", "\"oid\":998"),
                row(2).replace("\"parent\":0", "\"root\":99"), row(3))));
        var result = client(100, 10).comments("99");
        assertEquals("OK", result.status());
        assertEquals(1, result.items().size());
        assertEquals("3", result.items().getFirst().commentId());
        assertEquals(1, calls.size());
    }

    @Test void emptyTextCannotCauseAnUnboundedLoop() {
        String invalid = page(200, row(1).replace("测试正文", ""));
        responses.addAll(List.of(invalid, invalid, invalid));
        assertEquals("PAGE_LIMIT", client(100, 2).comments("99").status());
        assertEquals(2, calls.size());
    }

    @Test void timeout() {
        responses.add("slow");
        assertEquals("TIMEOUT", new BilibiliClient(new ObjectMapper(), url, 100, 10, 200).comments("99").status());
    }

    @Test void timeoutPreservesPreviousPage() {
        responses.addAll(List.of(page(100, row(1)), "slow"));
        var result = new BilibiliClient(new ObjectMapper(), url, 100, 10, 500).comments("99");
        assertEquals("PARTIAL", result.status());
        assertEquals(1, result.items().size());
    }
}
