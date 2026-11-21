package com.example.server.service;

import com.example.server.dto.AnalysisResult;
import com.example.server.dto.VideoContext;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EvidenceVerificationServiceTest {
    @Test
    void resolvesTimedCitationsToOriginalSpeechAndFrameTimes() {
        var context = new VideoContext("video", "goal", java.util.List.of(
                new VideoContext.VideoSegment(4240, 9980, "会议开始。", java.util.List.of(), java.util.List.of(), "asr-0"),
                new VideoContext.VideoSegment(4000, 12000, "", java.util.List.of("参数表"), java.util.List.of(), "ocr-0")),
                "new-version", null);
        var draft = new AnalysisResult("结果", java.util.List.of(), java.util.List.of(
                new AnalysisResult.Evidence(5000, "ASR", "会议开始", "语音", "asr-0", null),
                new AnalysisResult.Evidence(8000, "OCR", "参数表", "画面", "ocr-0", null),
                new AnalysisResult.Evidence(8000, "OCR", "不存在", "错误", "ocr-0", null)),
                java.util.List.of(), java.util.List.of());

        var resolved = new EvidenceVerificationService().resolveTimedCitations(context, draft);

        org.junit.jupiter.api.Assertions.assertEquals(2, resolved.evidence().size());
        org.junit.jupiter.api.Assertions.assertTrue(resolved.toMarkdown().contains("[00:04.240–00:09.980](#video-t=4.24)"));
        org.junit.jupiter.api.Assertions.assertTrue(resolved.toMarkdown().contains("[00:04.000](#video-t=4.0)"));
    }

    private final EvidenceVerificationService service = new EvidenceVerificationService();

    @Test
    void rejectsUnknownSourcesEvenWhenTheyContainAValidSourceName() {
        for (String source : List.of("NOT_ASR", "OCR_GUESS", "ASR+WEB", "UNKNOWN_ASR_OCR")) {
            assertFalse(service.supported(context, new AnalysisResult.Evidence(
                    125_000, source, "前序遍历", "遍历")), source);
        }
    }

    @Test
    void acceptsOnlyDeclaredSourcesAndHonorsExclusiveSegmentEnd() {
        for (String source : List.of("ASR", "OCR", "ASR+OCR", "asr")) {
            assertTrue(service.supported(context, new AnalysisResult.Evidence(
                    120_000, source, "前序遍历", "遍历")), source);
            assertFalse(service.supported(context, new AnalysisResult.Evidence(
                    180_000, source, "前序遍历", "遍历")), source);
        }
    }
    private final VideoContext context = new VideoContext(
            "lesson.mp4",
            "总结课程",
            List.of(new VideoContext.VideoSegment(
                    120_000,
                    180_000,
                    "接下来讲解二叉树的前序遍历",
                    List.of("前序遍历：根节点、左子树、右子树"),
                    List.of("frame_000125.jpg"))));

    @Test
    void acceptsVerbatimEvidenceAtTheDeclaredTimestamp() {
        AnalysisResult.Evidence evidence = new AnalysisResult.Evidence(
                125_000, "OCR", "根节点、左子树、右子树", "前序遍历顺序");

        assertTrue(service.supported(context, evidence));
        assertTrue(service.supportsClaim(context, "前序遍历顺序", evidence));
    }

    @Test
    void rejectsTextThatOnlyLooksSimilarToTheSource() {
        AnalysisResult.Evidence evidence = new AnalysisResult.Evidence(
                125_000, "OCR", "根节点左子树不存在，因此应跳过", "前序遍历顺序");

        assertFalse(service.supported(context, evidence));
    }
}
