package com.example.server.dto;

import java.util.List;

/**
 * 固定 Agent 产物结构，避免模型只返回一段无法继续处理的自由文本。
 */
public record AnalysisResult(
        String title,
        List<String> conclusions,
        List<Evidence> evidence,
        List<String> suggestions,
        List<Section> sections,
        List<String> sourceNotes,
        boolean partial
) {
    public AnalysisResult {
        title = title == null ? "未命名分析" : title.trim();
        conclusions = conclusions == null ? List.of() : List.copyOf(conclusions);
        evidence = evidence == null ? List.of() : List.copyOf(evidence);
        suggestions = suggestions == null ? List.of() : List.copyOf(suggestions);
        sections = sections == null ? List.of() : List.copyOf(sections);
        sourceNotes = sourceNotes == null ? List.of() : List.copyOf(sourceNotes);
    }

    public AnalysisResult(String title, List<String> conclusions, List<Evidence> evidence,
                          List<String> suggestions, List<Section> sections, List<String> sourceNotes) {
        this(title, conclusions, evidence, suggestions, sections, sourceNotes, false);
    }

    /** 兼容历史构造调用；数据来源说明由 AgentLoop 在发布前补充。 */
    public AnalysisResult(String title,
                          List<String> conclusions,
                          List<Evidence> evidence,
                          List<String> suggestions,
                          List<Section> sections) {
        this(title, conclusions, evidence, suggestions, sections, List.of());
    }

    public record Evidence(
            Long timestampMs,
            String source,
            String content,
            String claim,
            String evidenceId
    ) {
        public Evidence(long timestampMs, String source, String content, String claim) {
            this(timestampMs, source, content, claim, null);
        }
        public Evidence {
            if (timestampMs != null && timestampMs < 0) throw new IllegalArgumentException("evidence timestamp cannot be negative");
            source = source == null ? "UNKNOWN" : source.trim();
            content = content == null ? "" : content.trim();
            claim = claim == null ? "" : claim.trim();
        }
    }

    /**
     * 模式化产物的一个段落:{@code key} 供程序识别(如 outline/quiz/highlights),
     * {@code title} 面向用户展示,{@code items} 为该段落的要点列表。
     */
    public record Section(String key, String title, List<String> items) {
        public Section {
            key = key == null ? "" : key.trim();
            title = title == null ? "" : title.trim();
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    public String toMarkdown() {
        StringBuilder result = new StringBuilder("## ").append(title).append("\n\n## 核心结论\n");
        conclusions.forEach(item -> result.append("- ").append(item).append('\n'));
        result.append("\n## 证据来源\n");
        evidence.forEach(item -> {
            result.append("- ");
            if (item.timestampMs() != null) result.append("[").append(formatTime(item.timestampMs())).append("] ");
            String label = switch (item.source()) {
                case "COMMENT" -> "观众观点（未经事实核验）";
                case "TITLE" -> "作者标题";
                case "DESCRIPTION" -> "作者简介";
                default -> item.source();
            };
            String quote = item.content().replaceAll("[\\r\\n]+", " ");
            if (item.timestampMs() == null) {
                // Literal Markdown prevents quotes such as [03:42] from becoming playback links.
                String fence = "`";
                while (quote.contains(fence)) fence += "`";
                quote = fence + " " + quote + " " + fence;
            }
            result.append(label).append("：").append(quote);
            if (item.evidenceId() != null) result.append(" `").append(item.evidenceId()).append("`");
            result.append('\n');
        });
        if (!suggestions.isEmpty()) result.append("\n## 建议\n");
        suggestions.forEach(item -> result.append("- ").append(item).append('\n'));
        for (Section section : sections) {
            result.append("\n## ").append(section.title()).append('\n');
            section.items().forEach(item -> result.append("- ").append(item).append('\n'));
        }
        if (!sourceNotes.isEmpty()) {
            result.append("\n## 数据来源说明\n");
            sourceNotes.forEach(note -> result.append("- ").append(note).append('\n'));
        }
        return result.toString();
    }

    private static String formatTime(long timestampMs) {
        long seconds = timestampMs / 1000;
        return String.format("%02d:%02d", seconds / 60, seconds % 60);
    }
}
