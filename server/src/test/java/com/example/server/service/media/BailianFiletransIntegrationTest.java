package com.example.server.service.media;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "VIEWAI_FILETRANS_TEST_KEY", matches = ".+")
@EnabledIfSystemProperty(named = "viewai.test.ffmpeg", matches = ".+")
@EnabledIfSystemProperty(named = "viewai.test.mediaFixtures", matches = ".+")
class BailianFiletransIntegrationTest {
    @TempDir Path folder;

    @Test
    void mapsRealSentenceTimestampsForAlignedAndDelayedVideo() throws Exception {
        String executable = System.getProperty("viewai.test.ffmpeg");
        Path fixtures = Path.of(System.getProperty("viewai.test.mediaFixtures"));
        var extractor = new FiletransAudioExtractor(executable, Duration.ofMinutes(1));
        var gateway = new BailianFiletransGateway("https://dashscope.aliyuncs.com/api/v1",
                System.getenv("VIEWAI_FILETRANS_TEST_KEY"), new ObjectMapper());
        var asr = new FiletransTranscriber(gateway, Duration.ofMinutes(5));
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

    private java.util.List<TimedEvidenceChunker.Sentence> transcribe(FiletransTranscriber asr,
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
