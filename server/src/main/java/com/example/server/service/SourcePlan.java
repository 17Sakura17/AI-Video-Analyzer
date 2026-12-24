package com.example.server.service;

import com.example.server.dto.SourceType;

import java.util.*;
import java.util.regex.Pattern;

import static com.example.server.dto.SourceType.*;

/** Explicit sources and rule-based fallback, also used by interactive search. */
public record SourcePlan(Set<SourceType> sources, boolean audienceFirst) {
    public SourcePlan {
        if (sources == null || sources.isEmpty()) throw new IllegalArgumentException("请选择证据来源");
        sources = Collections.unmodifiableSet(EnumSet.copyOf(sources));
    }

    public static SourcePlan allOnline() {
        return new SourcePlan(Set.of(TITLE, DESCRIPTION, COMMENT), false);
    }

    public static SourcePlan fallback(String goal) {
        return request(currentQuestion(goal)).fallback();
    }

    /** Keep old Redis signatures and conservative history checks independent of new restrictions. */
    static SourcePlan legacy(String goal) {
        return hints(currentQuestion(goal)).defaults();
    }

    private static String currentQuestion(String goal) {
        int marker = goal.lastIndexOf("当前追问：");
        return marker < 0 ? goal : goal.substring(marker + "当前追问：".length());
    }

    // Only bind a restriction to the adjacent list of sources. In “只根据语音生成标题”
    // the title is an output, not another input.
    private static final String AUDIENCE = "评论区?|观众(?:反馈|观点|评论)?|网友(?:评论)?|留言|大家怎么看|用户评价|用户反馈|comments?|audience|viewers?";
    private static final String DESCRIPTION_WORDS = "简介|描述栏|说明栏|description";
    private static final String SPEECH = "语音|旁白|口播|转写|asr|transcript";
    private static final String SCREEN = "画面|屏幕|字幕|幻灯片|ppt|ocr|screen";
    private static final String ITEM = "(?:(?:视频|作者)的?)?(?:" + AUDIENCE + "|" + DESCRIPTION_WORDS
            + "|" + SPEECH + "|" + SCREEN + "|标题|title|视频内容|视频原文|视频|原片)(?:文字|文本|内容)?";
    private static final Pattern LIMIT = Pattern.compile(
            "(?:(?<only>(?<!不)(?<!不要)(?:仅限于?|仅|只允许|只|only\\s+))|不要|不用|无需|禁止|忽略|排除|不|别|exclude|without|do not)"
            + "\\s*(?:使用|参考|引用|依据|根据|基于|看|听|用|读取|考虑|包含|分析|关注|use)?[：:]?\\s*"
            + "(?<items>" + ITEM + "(?:\\s*(?:和|与|及|或|、|以及|/|\\+|and)\\s*" + ITEM + ")*+)", Pattern.CASE_INSENSITIVE);

    record Request(Set<SourceType> required, Set<SourceType> allowed, SourcePlan fallback) {
        boolean restricted() { return allowed.size() < SourceType.values().length; }

        Set<SourceType> merge(Set<SourceType> proposed) {
            var sources = EnumSet.copyOf(proposed);
            sources.addAll(required);
            sources.retainAll(allowed);
            return sources.isEmpty() ? fallback.sources() : sources;
        }
    }

    static Request request(String question) {
        var allowed = EnumSet.allOf(SourceType.class);
        var required = EnumSet.noneOf(SourceType.class);
        var matcher = LIMIT.matcher(question);
        while (matcher.find()) {
            var items = hints(matcher.group("items")).defaults().sources();
            if (matcher.group("only") != null) {
                allowed.retainAll(items);
                required.addAll(items);
            } else allowed.removeAll(items);
        }
        var hints = hints(question);
        required.addAll(hints.sources());
        required.retainAll(allowed);
        var fallback = required.clone();
        if (fallback.isEmpty() || hints.addVideo()) fallback.addAll(Set.of(ASR, OCR));
        fallback.retainAll(allowed);
        if (fallback.isEmpty()) throw new IllegalArgumentException("没有符合来源限制的证据，请明确可用来源");
        return new Request(required, allowed, new SourcePlan(fallback, hints.audienceFirst() && fallback.contains(COMMENT)));
    }

    private record Hints(Set<SourceType> sources, boolean audienceFirst, boolean addVideo) {
        SourcePlan defaults() {
            var types = EnumSet.noneOf(SourceType.class);
            types.addAll(sources);
            if (addVideo) types.addAll(Set.of(ASR, OCR));
            return new SourcePlan(types, audienceFirst);
        }
    }

    private static Hints hints(String question) {
        String q = question.toLowerCase(Locale.ROOT);
        boolean audience = q.matches("(?s).*(" + AUDIENCE + ").*");
        boolean compare = q.matches("(?s).*(对比|比较|区别|差异|一致|异同|分歧|相反|相比|compare|differ|versus| vs ).*");
        // Generating new copy is a video task. Requests to consult existing metadata still use it.
        boolean create = q.matches("(?s).*(生成|起草|撰写|设计|写一|拟定|备选|创作|generate|suggest).{0,18}(标题|简介|口播脚本|title|description).*")
                && !q.matches("(?s).*(根据|结合|参考|原有|原始|现有|已有|原视频的)(标题|简介|视频标题|视频简介).*");
        boolean description = !create && q.matches("(?s).*(" + DESCRIPTION_WORDS + ").*");
        boolean title = !create && q.matches("(?s).*(标题|title).*");
        boolean speech = !create && q.matches("(?s).*(" + SPEECH + ").*");
        boolean screen = q.matches("(?s).*(" + SCREEN + ").*");
        boolean video = q.matches("(?s).*(视频内容|主要内容|视频观点|视频原文|讲了什么|核心内容|视频里的观点|video content).*");
        EnumSet<SourceType> types = EnumSet.noneOf(SourceType.class);
        if (audience) types.add(COMMENT);
        if (title) types.add(TITLE);
        if (description) types.add(DESCRIPTION);
        if (speech) types.add(ASR);
        if (screen) types.add(OCR);
        boolean addVideo = types.isEmpty() || (!speech && !screen && (video || compare && types.size() == 1));
        return new Hints(types, audience && !compare && !video, addVideo);
    }

    public boolean video() { return sources.stream().anyMatch(SourceType::timed); }
    public boolean online() { return sources.stream().anyMatch(type -> !type.timed()); }
    public int quota(SourceType type) {
        if (sources.size() == 1) return 8;
        if (type == COMMENT) return audienceFirst ? 4 : 3;
        if (!type.timed()) return 1;
        int videoSlots = 8 - (sources.contains(COMMENT) ? quota(COMMENT) : 0)
                - (sources.contains(TITLE) ? 1 : 0) - (sources.contains(DESCRIPTION) ? 1 : 0);
        if (!sources.containsAll(Set.of(ASR, OCR))) return videoSlots;
        return type == ASR ? (videoSlots + 1) / 2 : videoSlots / 2;
    }
    public double weight(SourceType type) {
        return switch (type) {
            case ASR -> 1.0;
            case OCR -> 0.95;
            case TITLE, DESCRIPTION -> 0.85;
            case COMMENT -> audienceFirst ? 1.15 : 0.8;
        };
    }
}
