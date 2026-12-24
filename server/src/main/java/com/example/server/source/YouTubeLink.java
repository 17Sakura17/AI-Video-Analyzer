package com.example.server.source;

import okhttp3.HttpUrl;

import java.util.List;
import java.util.Set;

public record YouTubeLink(String videoId, String originalUrl) {
    private static final Set<String> HOSTS = Set.of("youtube.com", "youtube-nocookie.com", "youtu.be");

    /** 非 YouTube 链接继续交给原有下载器。YouTube 只接受可明确定位的单视频链接。 */
    public static YouTubeLink parse(String value) {
        HttpUrl url = HttpUrl.parse(value);
        if (url == null) return null;
        String host = url.host().replaceFirst("[.]$", "");
        if (HOSTS.stream().noneMatch(domain -> host.equals(domain) || host.endsWith("." + domain))) return null;
        List<String> path = url.pathSegments();
        String id = null;
        if (host.endsWith("youtu.be")) id = path.getFirst();
        else if (path.getFirst().equals("watch")) id = url.queryParameter("v");
        else if (path.size() >= 2 && Set.of("shorts", "live", "embed", "v").contains(path.getFirst())) {
            id = path.get(1);
        }
        if (id == null || !id.matches("[A-Za-z0-9_-]{11}") || value.length() > 4096
                || !url.username().isEmpty() || !url.password().isEmpty()) {
            throw new IllegalArgumentException("请提供有效的 YouTube 单视频链接");
        }
        return new YouTubeLink(id, value);
    }
}
