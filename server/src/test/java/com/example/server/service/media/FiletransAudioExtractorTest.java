package com.example.server.service.media;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FiletransAudioExtractorTest {
    @TempDir Path folder;

    @Test
    void derivesMediaOriginAndActualExportDuration() throws IOException {
        var audio = FiletransAudioExtractor.readTimeline(folder.resolve("audio.wav"), log("""
                [Parsed_ashowinfo] n:0 pts:30976 pts_time:1.936 rate:16000 nb_samples:1024
                [Parsed_ashowinfo] n:1 pts:32000 pts_time:2 rate:16000 nb_samples:576
                """));
        assertEquals(1_936, audio.mediaOffsetMs());
        assertEquals(100, audio.durationMs());
    }

    @Test
    void acceptsBoundedJitterWithoutChangingOffsetOrSampleDuration() throws IOException {
        var audio = FiletransAudioExtractor.readTimeline(folder.resolve("audio.wav"), log("""
                [Parsed_ashowinfo] n:0 pts:30976 nb_samples:1024
                [Parsed_ashowinfo] n:1 pts:32163 nb_samples:1024
                [Parsed_ashowinfo] n:2 pts:32861 nb_samples:1024
                [Parsed_ashowinfo] n:3 pts:34048 nb_samples:1024
                """));
        assertEquals(1_936, audio.mediaOffsetMs());
        assertEquals(256, audio.durationMs());
    }

    @Test
    void rejectsDriftEvenWhenAdjacentFramesDifferByAtMostOneMillisecond() {
        StringBuilder frames = new StringBuilder();
        for (int i = 0; i <= 21; i++) {
            frames.append("[Parsed_ashowinfo] n:%d pts:%d nb_samples:1024%n".formatted(i, i * (1024 + 16)));
        }
        assertDiscontinuity(frames.toString());
    }

    @Test
    void detectsForwardAndBackwardTimestampJumps() {
        assertDiscontinuity("""
                [Parsed_ashowinfo] n:0 pts:0 pts_time:0 rate:16000 nb_samples:1024
                [Parsed_ashowinfo] n:1 pts:4096 pts_time:0.256 rate:16000 nb_samples:1024
                """);
        assertDiscontinuity("""
                [Parsed_ashowinfo] n:0 pts:30976 nb_samples:1024
                [Parsed_ashowinfo] n:1 pts:28928 nb_samples:1024
                """);
    }

    @Test
    @EnabledIfSystemProperty(named = "viewai.test.ffmpeg", matches = ".+")
    void extractsAacAndDetectsVideoWithoutAudio() throws Exception {
        String executable = System.getProperty("viewai.test.ffmpeg");
        var extractor = new FiletransAudioExtractor(executable, Duration.ofSeconds(20));
        Path silent = folder.resolve("silent.mp4");
        Path delayed = folder.resolve("delayed.mp4");
        assertEquals(0, new ProcessBuilder(executable, "-v", "error", "-f", "lavfi", "-i",
                "color=size=64x64:rate=10:duration=4", "-c:v", "libx264", silent.toString())
                .inheritIO().start().waitFor());
        assertTrue(extractor.extract(silent, folder.resolve("silent.wav")).isEmpty());
        assertEquals(0, new ProcessBuilder(executable, "-v", "error", "-i", silent.toString(), "-itsoffset", "2",
                "-f", "lavfi", "-i", "sine=sample_rate=16000:duration=1", "-c:v", "copy", "-c:a", "aac",
                delayed.toString()).inheritIO().start().waitFor());
        var audio = extractor.extract(delayed, folder.resolve("delayed.wav")).orElseThrow();
        assertEquals(1_936, audio.mediaOffsetMs());
        assertTrue(audio.durationMs() >= 1_000 && audio.durationMs() < 1_200);
    }

    private void assertDiscontinuity(String frames) {
        var failure = assertThrows(IOException.class,
                () -> FiletransAudioExtractor.readTimeline(folder.resolve("audio.wav"), log(frames)));
        assertEquals("The audio stream has a timestamp discontinuity", failure.getMessage());
    }

    private BufferedReader log(String text) {
        return new BufferedReader(new StringReader(text));
    }
}
