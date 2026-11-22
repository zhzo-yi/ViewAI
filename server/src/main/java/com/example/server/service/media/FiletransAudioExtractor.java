package com.example.server.service.media;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

public final class FiletransAudioExtractor {
    private static final int SAMPLE_RATE = 16_000;
    // Allow packet timestamp jitter against the continuous PCM sample timeline.
    private static final int TIMELINE_TOLERANCE_SAMPLES = SAMPLE_RATE * 20 / 1_000;
    private static final Pattern AUDIO_FRAME = Pattern.compile("^.*ashowinfo.*?\\bpts:(-?\\d+)\\b.*?\\bnb_samples:(\\d+)\\b.*$");

    public record Audio(Path path, long mediaOffsetMs, long durationMs) {}

    private final String ffmpeg;
    private final Duration timeout;

    public FiletransAudioExtractor(String ffmpeg, Duration timeout) {
        this.ffmpeg = ffmpeg;
        this.timeout = timeout;
    }

    public Optional<Audio> extract(Path media, Path output) throws IOException, InterruptedException {
        return extract(media.toString(), output);
    }

    public Optional<Audio> extract(String media, Path output) throws IOException, InterruptedException {
        Path log = Files.createTempFile(output.toAbsolutePath().getParent(), "filetrans-audio-", ".log");
        try {
            Process process = new ProcessBuilder(ffmpeg, "-hide_banner", "-nostdin", "-y", "-i", media,
                    "-map", "0:a:0", "-af", "aresample=16000,asettb=1/16000,ashowinfo",
                    "-ac", "1", "-c:a", "pcm_s16le", output.toString())
                    .redirectErrorStream(true).redirectOutput(log.toFile()).start();
            try {
                if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                    throw new IOException("Audio extraction timed out");
                }
                if (process.exitValue() != 0) {
                    try (var lines = Files.lines(log)) {
                        if (lines.anyMatch(line -> line.startsWith("Stream map ") && line.contains("matches no streams"))) {
                            return Optional.empty();
                        }
                    }
                    throw new IOException("FFmpeg failed to extract the selected audio stream");
                }
                try (var lines = Files.newBufferedReader(log)) {
                    return Optional.of(readTimeline(output, lines));
                }
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly();
                }
            }
        } finally {
            Files.deleteIfExists(log);
        }
    }

    static Audio readTimeline(Path output, BufferedReader lines) throws IOException {
        Long origin = null;
        long samples = 0;
        for (String line; (line = lines.readLine()) != null;) {
            var frame = AUDIO_FRAME.matcher(line);
            if (!frame.matches()) {
                continue;
            }
            long pts = Long.parseLong(frame.group(1));
            long size = Long.parseLong(frame.group(2));
            if (origin == null) {
                origin = pts;
            } else if (Math.abs(pts - (origin + samples)) > TIMELINE_TOLERANCE_SAMPLES) {
                throw new IOException("The audio stream has a timestamp discontinuity");
            }
            samples += size;
        }
        if (origin == null || samples == 0) {
            throw new IOException("No decoded audio samples were produced");
        }
        return new Audio(output, Math.round(origin * 1_000.0 / SAMPLE_RATE), Math.round(samples * 1_000.0 / SAMPLE_RATE));
    }
}
