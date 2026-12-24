package com.example.server.dto;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** A publication date is never a player position. IDs bind citations to one media and snapshot. */
public record SourceEvidence(String evidenceId, Long mediaId, SourceType sourceType, String sourceId,
                             String content, Long startMs, Long endMs, Long publishedAtMs,
                             String platform, String platformVideoId) {
    public SourceEvidence {
        if (sourceType.timed() ? startMs == null || endMs == null || startMs < 0 || endMs <= startMs
                : startMs != null || endMs != null) throw new IllegalArgumentException("证据时间与来源不匹配");
        platform = platform == null ? "" : platform;
        platformVideoId = platformVideoId == null ? "" : platformVideoId;
    }

    /** 兼容旧调用方，不携带平台元数据。 */
    public SourceEvidence(String evidenceId, Long mediaId, SourceType sourceType, String sourceId,
                          String content, Long startMs, Long endMs, Long publishedAtMs) {
        this(evidenceId, mediaId, sourceType, sourceId, content, startMs, endMs, publishedAtMs, "", "");
    }

    public static SourceEvidence video(Long id, SourceType type, VideoContext.VideoSegment segment) {
        String range = segment.startMs() + "-" + segment.endMs();
        String text = type == SourceType.ASR ? segment.transcript() : String.join("\n", segment.ocrTexts());
        return new SourceEvidence(id + "-" + type + "-" + range, id, type, range, text,
                segment.startMs(), segment.endMs(), null, "", "");
    }

    public static SourceEvidence online(long id, SourceType type, String snapshot, String sourceId,
                                        String text, Long published) {
        return online(id, type, snapshot, sourceId, text, published, "", "");
    }

    public static SourceEvidence online(long id, SourceType type, String snapshot, String sourceId,
                                        String text, Long published, String platform, String platformVideoId) {
        String key = id + ":" + type + ":" + snapshot + ":" + sourceId + ":" + text;
        return new SourceEvidence(UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString(),
                id, type, sourceId, text, null, null, published, platform, platformVideoId);
    }
}
