package com.example.server.service.media;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "VIEWAI_FILETRANS_TEST_KEY", matches = ".+")
@EnabledIfSystemProperty(named = "viewai.test.ffmpeg", matches = ".+")
class BailianFiletransIntegrationTest {
    @TempDir Path folder;

    @Test
    @EnabledIfSystemProperty(named = "viewai.test.mediaFixtures", matches = ".+")
    void mapsRealSentenceTimestampsForAlignedAndDelayedVideo() throws Exception {
        String executable = System.getProperty("viewai.test.ffmpeg");
        Path fixtures = Path.of(System.getProperty("viewai.test.mediaFixtures"));
        var extractor = new FiletransAudioExtractor(executable, Duration.ofMinutes(1));
        var asr = liveTranscriber();
        var alignedAudio = extractor.extract(fixtures.resolve("aligned.mp4"), folder.resolve("aligned.wav")).orElseThrow();
        var delayedAudio = extractor.extract(fixtures.resolve("delayed.mp4"), folder.resolve("delayed.wav")).orElseThrow();
        assertEquals(0, alignedAudio.mediaOffsetMs());
        assertEquals(1_936, delayedAudio.mediaOffsetMs());

        var aligned = transcribe(asr, alignedAudio);
        var delayed = transcribe(asr, delayedAudio);
        assertEquals(3, aligned.size());
        assertEquals(3, delayed.size());
        for (int i = 0; i < aligned.size(); i++) {
            long marker = 4_000 + i * 28_000;
            assertTrue(aligned.get(i).startMs() >= marker && aligned.get(i).startMs() < marker + 1_000);
            assertTrue(Math.abs(delayed.get(i).startMs() - aligned.get(i).startMs() - 2_000) <= 100);
            assertTrue(Math.abs(delayed.get(i).endMs() - aligned.get(i).endMs() - 2_000) <= 100);
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "viewai.test.europeExcerpt", matches = ".+")
    void mapsRealSentenceTimestampsAcrossOggExcerptWithJitter() throws Exception {
        var extractor = new FiletransAudioExtractor(System.getProperty("viewai.test.ffmpeg"), Duration.ofMinutes(2));
        Path excerpt = Path.of(System.getProperty("viewai.test.europeExcerpt"));
        var audio = extractor.extract(excerpt, folder.resolve("europe.wav")).orElseThrow();
        assertEquals(0, audio.mediaOffsetMs());
        assertEquals(59_003, audio.durationMs());

        var sentences = transcribe(liveTranscriber(), audio);
        assertAnchor(sentences, "自由的百科全书", 280, 15_140);
        assertAnchor(sentences, "博斯普鲁斯海峡", 32_540, 52_560);
        assertAnchor(sentences, "形成一个超大陆", 52_560, 57_320);
    }

    @Test
    @EnabledIfSystemProperty(named = "viewai.test.europeOgg", matches = ".+")
    void transcribesTheEntireOriginalOggThroughTheDefaultUploadBudget() throws Exception {
        var extractor = new FiletransAudioExtractor(System.getProperty("viewai.test.ffmpeg"), Duration.ofMinutes(2));
        Path original = Path.of(System.getProperty("viewai.test.europeOgg"));
        var audio = extractor.extract(original, folder.resolve("europe.wav")).orElseThrow();
        assertEquals(0, audio.mediaOffsetMs());
        assertEquals(1_421_527, audio.durationMs());

        var sentences = transcribe(liveTranscriber(), audio);
        assertAnchor(sentences, "自由的百科全书", 280, 15_140);
        assertAnchor(sentences, "西欧的气候四季分明", 711_860, 721_120);
        assertAnchor(sentences, "自由文档许可证", 1_397_640, 1_421_180);
        System.out.printf("Full Ogg produced %d mapped Filetrans sentences%n", sentences.size());
    }

    private void assertAnchor(List<TimedEvidenceChunker.Sentence> sentences, String phrase, long startMs, long endMs) {
        assertTrue(sentences.stream().anyMatch(sentence -> sentence.text().contains(phrase)
                        && Math.abs(sentence.startMs() - startMs) <= 500
                        && Math.abs(sentence.endMs() - endMs) <= 500),
                () -> "Expected the baseline sentence near " + startMs + "–" + endMs + " ms, actual intervals: "
                        + sentences.stream().map(sentence -> sentence.startMs() + "–" + sentence.endMs()).toList());
    }

    private FiletransTranscriber liveTranscriber() {
        var gateway = new BailianFiletransGateway("https://dashscope.aliyuncs.com/api/v1",
                System.getenv("VIEWAI_FILETRANS_TEST_KEY"), new ObjectMapper());
        return new FiletransTranscriber(gateway, Duration.ofMinutes(5));
    }

    private List<TimedEvidenceChunker.Sentence> transcribe(FiletransTranscriber asr,
                                                         FiletransAudioExtractor.Audio audio) throws InterruptedException {
        var progress = new Progress();
        var result = asr.transcribe(audio, progress);
        assertEquals(FiletransTranscriber.Status.SUCCEEDED, result.status(),
                () -> "Submission count=" + progress.current.submissions() + ", task ID obtained="
                        + (progress.current.taskId() != null));
        return result.sentences();
    }

    private static final class Progress implements FiletransTranscriber.ProgressStore {
        private FiletransTranscriber.Progress current;
        public FiletransTranscriber.Progress load() { return current; }
        public void save(FiletransTranscriber.Progress progress) { current = progress; }
    }
}
