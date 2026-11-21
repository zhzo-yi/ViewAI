package com.example.server.service.media;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TimedEvidenceChunkerTest {
    private final TimedEvidenceChunker chunker = new TimedEvidenceChunker();

    @Test
    void keepsCompleteSentencesAndAttachesFramesThatStartedBeforeSpeech() {
        var before = new TimedEvidenceChunker.Sentence("asr-1", 58_000, 62_000, "跨过旧的一分钟边界。");
        var after = new TimedEvidenceChunker.Sentence("asr-2", 68_000, 72_000, "继续讲解。");
        var frame = new TimedEvidenceChunker.Frame("frame-1", 57_000, 70_000, "同一张表", "evidence-1");

        var chunks = chunker.build(List.of(after, before), List.of(frame), 10_000);

        assertEquals(2, chunks.size());
        assertEquals(List.of(before), chunks.get(0).sentences());
        assertEquals(List.of(after), chunks.get(1).sentences());
        assertEquals(List.of(frame), chunks.get(0).frames());
        assertEquals(List.of(frame), chunks.get(1).frames());
        assertEquals(57_000, chunks.get(1).frames().getFirst().timestampMs());
    }

    @Test
    void leavesFramesAtTouchingBoundariesForIndependentOcrChunks() {
        var sentence = new TimedEvidenceChunker.Sentence("asr-1", 2_000, 3_000, "语音。");
        var before = new TimedEvidenceChunker.Frame("frame-1", 1_000, 2_000, "静音表格", "one");
        var after = new TimedEvidenceChunker.Frame("frame-2", 3_000, 4_000, "片尾表格", "two");

        var chunks = chunker.build(List.of(sentence), List.of(after, before), 10_000);

        assertEquals(3, chunks.size());
        assertEquals(List.of(before), chunks.get(0).frames());
        assertEquals(List.of(), chunks.get(1).frames());
        assertEquals(List.of(after), chunks.get(2).frames());
        assertEquals(List.of(), chunks.get(0).sentences());
    }

    @Test
    void keepsOverBudgetSentenceIntactAndDeduplicatesAFrameAcrossSentences() {
        var first = new TimedEvidenceChunker.Sentence("asr-1", 0, 2_000, "第一句。");
        var second = new TimedEvidenceChunker.Sentence("asr-2", 2_000, 3_000, "第二句。");
        var longSentence = new TimedEvidenceChunker.Sentence("asr-3", 4_000, 20_000, "很长的句段。仍然是一条。");
        var frame = new TimedEvidenceChunker.Frame("frame-1", 0, 3_000, "同一张表", "one");

        var chunks = chunker.build(List.of(first, second, longSentence), List.of(frame), 5_000);

        assertEquals(2, chunks.size());
        assertEquals(List.of(frame), chunks.get(0).frames());
        assertEquals(List.of(longSentence), chunks.get(1).sentences());
    }
}
