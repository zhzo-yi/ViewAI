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
        List<Section> sections
) {
    public AnalysisResult {
        title = title == null ? "未命名分析" : title.trim();
        conclusions = conclusions == null ? List.of() : List.copyOf(conclusions);
        evidence = evidence == null ? List.of() : List.copyOf(evidence);
        suggestions = suggestions == null ? List.of() : List.copyOf(suggestions);
        // 模式化产物段落。GENERAL 模式不产出,反序列化缺省时为 null → 归一为空 → 渲染与原来一致。
        sections = sections == null ? List.of() : List.copyOf(sections);
    }

    public record Evidence(
            long timestampMs,
            String source,
            String content,
            String claim,
            String evidenceId,
            Long endMs
    ) {
        public Evidence(long timestampMs, String source, String content, String claim) {
            this(timestampMs, source, content, claim, null, null);
        }

        public Evidence {
            if (timestampMs < 0) throw new IllegalArgumentException("evidence timestamp cannot be negative");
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
        result.append("\n## 视频证据\n");
        evidence.forEach(item -> result.append("- ")
                .append(citation(item))
                .append(' ')
                .append(item.source())
                .append("：")
                .append(item.content())
                .append('\n'));
        result.append("\n## 建议\n");
        suggestions.forEach(item -> result.append("- ").append(item).append('\n'));
        // 模式化段落追加在通用结构之后;GENERAL 无 sections,此循环不产生任何输出。
        for (Section section : sections) {
            result.append("\n## ").append(section.title()).append('\n');
            section.items().forEach(item -> result.append("- ").append(item).append('\n'));
        }
        return result.toString();
    }

    private static String citation(Evidence item) {
        if (item.evidenceId() == null) return "[" + formatTime(item.timestampMs()) + "]";
        String label = preciseTime(item.timestampMs());
        if (item.endMs() != null) label += "–" + preciseTime(item.endMs());
        return "[" + label + "](#video-t=" + (item.timestampMs() / 1000.0) + ")";
    }

    private static String preciseTime(long timestampMs) {
        return formatTime(timestampMs) + String.format(java.util.Locale.ROOT, ".%03d", timestampMs % 1000);
    }

    private static String formatTime(long timestampMs) {
        long seconds = timestampMs / 1000;
        return String.format("%02d:%02d", seconds / 60, seconds % 60);
    }
}
