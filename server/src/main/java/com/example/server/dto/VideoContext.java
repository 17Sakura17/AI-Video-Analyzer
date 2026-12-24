package com.example.server.dto;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 将视频中的语音和画面信息按时间轴整理成 Agent 可消费的统一上下文。
 */
public record VideoContext(
        String source,
        String userGoal,
        List<VideoSegment> segments,
        List<SourceEvidence> evidence,
        String snapshot,
        List<ParseGap> gaps
) {
    public VideoContext(String source, String userGoal, List<VideoSegment> segments) {
        this(source, userGoal, segments, List.of(), "", List.of());
    }
    public VideoContext(String source, String userGoal, List<VideoSegment> segments,
                        List<SourceEvidence> evidence, String snapshot) {
        this(source, userGoal, segments, evidence, snapshot, List.of());
    }
    public VideoContext {
        gaps = gaps == null ? List.of() : List.copyOf(gaps);
        evidence = evidence == null ? List.of() : List.copyOf(evidence);
        snapshot = snapshot == null ? "" : snapshot;
        if (source == null || source.isBlank()) throw new IllegalArgumentException("video source is required");
        userGoal = userGoal == null ? "" : userGoal.trim();
        segments = segments == null ? List.of() : List.copyOf(segments);
    }

    public VideoContext withGoal(String goal) {
        return new VideoContext(source, goal, segments, evidence, snapshot, gaps);
    }

    /** ASR 记录失败分片范围，OCR 只记录失败帧的时刻，不把相邻画面标成缺失。 */
    public record ParseGap(SourceType source, long startMs, long endMs) {
        public ParseGap {
            if (source == null || !source.timed() || startMs < 0 || endMs < startMs)
                throw new IllegalArgumentException("invalid parse gap");
        }
        private String timeLabel() {
            return startMs == endMs ? time(startMs) : time(startMs) + "–" + time(endMs);
        }
        private static String time(long ms) {
            return String.format(Locale.ROOT, "%02d:%02d", ms / 60_000, ms / 1_000 % 60);
        }
    }

    public List<String> warnings(Set<SourceType> requested) {
        if (gaps.isEmpty()) return List.of();
        var notes = new ArrayList<String>();
        for (var source : List.of(SourceType.ASR, SourceType.OCR)) {
            if (!requested.contains(source)) continue;
            var missing = gaps.stream().filter(g -> g.source() == source).toList();
            if (missing.isEmpty()) continue;
            String times = missing.stream().limit(3).map(ParseGap::timeLabel).collect(Collectors.joining("、"));
            if (missing.size() > 3) times += " 等 " + missing.size() + " 处";
            String label = source == SourceType.ASR ? "语音转写失败的分片" : "文字识别失败的关键帧";
            notes.add(label + "：" + times + "。相关证据可能不完整。");
        }
        return List.copyOf(notes);
    }

    public record VideoSegment(
            long startMs,
            long endMs,
            String transcript,
            List<String> ocrTexts,
            List<String> evidenceFrames
    ) {
        public VideoSegment {
            if (startMs < 0 || endMs <= startMs) throw new IllegalArgumentException("invalid segment range");
            transcript = transcript == null ? "" : transcript.trim();
            ocrTexts = ocrTexts == null ? List.of() : List.copyOf(ocrTexts);
            evidenceFrames = evidenceFrames == null ? List.of() : List.copyOf(evidenceFrames);
        }
    }

    public String transcriptText() {
        return segments.stream()
                .map(VideoSegment::transcript)
                .filter(text -> !text.isBlank())
                .collect(java.util.stream.Collectors.joining("\n"));
    }
}
