package com.example.server.dto;

import java.util.List;

/** 用户可直接跳转和核验的视频证据。 */
public record VideoEvidenceHit(
        Long startMs,
        Long endMs,
        String source,
        String snippet,
        String transcript,
        List<String> ocrTexts,
        String evidenceId,
        Long mediaId,
        String sourceId,
        Long publishedAtMs,
        String platform,
        String platformVideoId
) {
    public VideoEvidenceHit {
        source = source == null ? "" : source;
        snippet = snippet == null ? "" : snippet;
        transcript = transcript == null ? "" : transcript;
        ocrTexts = ocrTexts == null ? List.of() : List.copyOf(ocrTexts);
        platform = platform == null ? "" : platform;
        platformVideoId = platformVideoId == null ? "" : platformVideoId;
    }
}
