package com.example.server.service;

import com.example.server.dto.VideoChunk;
import com.example.server.dto.VideoContext;
import com.example.server.utils.DeepSeekUtils;
import com.example.server.utils.EmbeddingClient;
import com.example.server.service.media.TimedEvidenceChunker;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/** 将长视频整理成可持久化、可检索的五分钟知识块。 */
@Service
public class VideoChunkingService {

    private static final long CHUNK_MS = 5 * 60 * 1000L;

    private final DeepSeekUtils deepSeekUtils;
    private final EmbeddingClient embeddingUtils;
    private final AgentTelemetry telemetry;
    private final TimedEvidenceChunker timedChunker = new TimedEvidenceChunker();

    public VideoChunkingService(DeepSeekUtils deepSeekUtils,
                                EmbeddingClient embeddingUtils,
                                AgentTelemetry telemetry) {
        this.deepSeekUtils = deepSeekUtils;
        this.embeddingUtils = embeddingUtils;
        this.telemetry = telemetry;
    }

    public List<VideoChunk> build(List<VideoContext.VideoSegment> segments) {
        if (segments.isEmpty()) return List.of();

        List<VideoContext.VideoSegment> orderedSegments = segments.stream()
                .filter(Objects::nonNull)
                .sorted(Comparator.comparingLong(VideoContext.VideoSegment::startMs))
                .toList();
        if (orderedSegments.isEmpty()) return List.of();

        List<VideoChunk> chunks = new ArrayList<>();
        for (long start = 0;
             start <= orderedSegments.get(orderedSegments.size() - 1).startMs();
             start += CHUNK_MS) {
            long end = start + CHUNK_MS;
            long chunkStart = start;
            List<VideoContext.VideoSegment> rawSegments = orderedSegments.stream()
                    .filter(segment -> segment.startMs() >= chunkStart && segment.startMs() < end)
                    .toList();
            if (rawSegments.isEmpty()) continue;

            chunks.add(createChunk(start, end, rawSegments));
        }
        return chunks;
    }

    public List<VideoChunk> buildTimed(List<VideoContext.VideoSegment> segments, long spanMs) {
        var byId = new java.util.LinkedHashMap<String, VideoContext.VideoSegment>();
        var sentences = new ArrayList<TimedEvidenceChunker.Sentence>();
        var frames = new ArrayList<TimedEvidenceChunker.Frame>();
        for (var segment : segments) {
            if (byId.putIfAbsent(segment.evidenceId(), segment) != null) continue;
            if (!segment.transcript().isBlank()) {
                sentences.add(new TimedEvidenceChunker.Sentence(segment.evidenceId(), segment.startMs(),
                        segment.endMs(), segment.transcript()));
            } else if (!segment.ocrTexts().isEmpty()) {
                frames.add(new TimedEvidenceChunker.Frame(segment.evidenceId(), segment.startMs(), segment.endMs(),
                        String.join(" ", segment.ocrTexts()), segment.evidenceFrames().isEmpty()
                        ? null : segment.evidenceFrames().getFirst()));
            }
        }
        return timedChunker.build(sentences, frames, spanMs).stream().map(chunk -> {
            var members = new ArrayList<VideoContext.VideoSegment>();
            chunk.sentences().forEach(sentence -> members.add(byId.get(sentence.id())));
            chunk.frames().forEach(frame -> members.add(byId.get(frame.id())));
            members.sort(Comparator.comparingLong(VideoContext.VideoSegment::startMs));
            return createChunk(chunk.startMs(), chunk.endMs(), members);
        }).toList();
    }

    private VideoChunk createChunk(long start, long end, List<VideoContext.VideoSegment> segments) {
        VideoChunk.ChunkSummary summary = summarize(segments);
        List<String> keywords = normalizeTexts(summary.keywords());
        String embeddingText = summary.segmentSummary() + "\n" + String.join(" ", keywords);
        return new VideoChunk(start, end, summary.segmentSummary(), keywords, segments, embed(embeddingText));
    }

    private VideoChunk.ChunkSummary summarize(List<VideoContext.VideoSegment> segments) {
        try {
            return deepSeekUtils.summarizeChunk(segments);
        } catch (RuntimeException e) {
            ModelCompletionPolicy.propagateFailure(e);
            telemetry.incrementCurrent("summaryFallbacks", 1);
            String rawText = segments.stream()
                    .map(segment -> segment.transcript() + " "
                            + String.join(" ", normalizeTexts(segment.ocrTexts())))
                    .filter(text -> !text.isBlank())
                    .collect(java.util.stream.Collectors.joining(" "));
            String summary = rawText.length() <= 500 ? rawText : rawText.substring(0, 500);
            return new VideoChunk.ChunkSummary(summary, List.of());
        }
    }

    private List<Double> embed(String text) {
        try {
            return embeddingUtils.embed(text);
        } catch (RuntimeException e) {
            telemetry.incrementCurrent("embeddingFallbacks", 1);
            return List.of();
        }
    }

    private List<String> normalizeTexts(List<String> values) {
        if (values == null) return List.of();
        return values.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(value -> !value.isBlank())
                .distinct()
                .toList();
    }
}
