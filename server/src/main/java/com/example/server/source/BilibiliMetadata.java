package com.example.server.source;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.HttpUrl;

import java.io.IOException;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** BiliBiliIE returns a BV ID, with an optional _pN suffix for multi-part videos. */
public record BilibiliMetadata(String videoId, String aid, YouTubeClient.Video video) {
    private static final Pattern ARCHIVE = Pattern.compile("bilibili ([1-9][0-9]{0,18})_part([1-9][0-9]*)");
    private static final Pattern PART_ID = Pattern.compile("BV[A-Za-z0-9]{10}(?:_p[1-9][0-9]{0,6})?");
    private static final Pattern VIDEO_PATH = Pattern.compile("/video/(BV[A-Za-z0-9]{10}|av[0-9]+)/?");
    private static final ObjectMapper JSON = new ObjectMapper();

    public static boolean isPlatform(String value) {
        HttpUrl url = HttpUrl.parse(value);
        if (url == null) return false;
        String host = url.host().replaceFirst("[.]$", "");
        return host.equals("bilibili.com") || host.endsWith(".bilibili.com")
                || host.equals("b23.tv") || host.endsWith(".b23.tv");
    }

    public static String canonical(String id) {
        if (!PART_ID.matcher(id).matches()) throw new IllegalArgumentException("无效的 B 站视频 ID");
        return "https://www.bilibili.com/video/" + id.replace("_p", "?p=");
    }

    public static boolean supports(String value) {
        HttpUrl url = HttpUrl.parse(value);
        if (url == null || url.port() != HttpUrl.defaultPort(url.scheme())
                || url.queryParameterValues("p").size() > 1
                || url.queryParameter("p") != null && !url.queryParameter("p").matches("[1-9][0-9]{0,6}")
                || !url.username().isEmpty() || !url.password().isEmpty() || value.length() > 4096) return false;
        return switch (url.host().toLowerCase(Locale.ROOT)) {
            case "bilibili.com", "www.bilibili.com", "m.bilibili.com" ->
                    VIDEO_PATH.matcher(url.encodedPath()).matches();
            case "b23.tv" -> url.encodedPath().matches("/[a-zA-Z0-9]+/?");
            default -> false;
        };
    }

    public static BilibiliMetadata parse(String url, String json) throws IOException {
        if (!supports(url) || json == null || json.isBlank() || json.strip().contains("\n")) return null;
        JsonNode info = JSON.readTree(json);
        if (!"BiliBili".equalsIgnoreCase(info.path("extractor_key").asText())) return null;

        String id = info.path("id").asText("");
        String title = info.path("title").asText("");
        if (!PART_ID.matcher(id).matches() || title.isBlank()) return null;
        HttpUrl input = HttpUrl.get(url);
        Matcher path = VIDEO_PATH.matcher(input.encodedPath());
        if (path.matches() && path.group(1).startsWith("BV") && !id.startsWith(path.group(1))) return null;
        String part = input.queryParameter("p");
        if (!input.host().equals("b23.tv")) {
            String expected = part == null ? "1" : part;
            if (id.contains("_p") ? !id.endsWith("_p" + expected) : !"1".equals(expected)) return null;
        }
        long seconds = info.path("timestamp").asLong(0);
        long published = seconds > 0 && seconds < 253402300800L ? seconds * 1000L : 0;
        // yt-dlp 2026.12.06 exposes aid only in the legacy archive key. Never guess from a BV.
        Matcher archive = ARCHIVE.matcher(info.path("_old_archive_ids").path(0).asText(""));
        String expectedPart = id.contains("_p") ? id.substring(id.indexOf("_p") + 2) : "1";
        String aid = archive.matches() && archive.group(2).equals(expectedPart) ? archive.group(1) : null;
        if (aid != null && path.matches() && path.group(1).startsWith("av") && !path.group(1).substring(2).equals(aid))
            return null;
        return new BilibiliMetadata(id, aid, new YouTubeClient.Video(title, info.path("description").asText(""),
                info.path("uploader").asText(null), published));
    }
}
