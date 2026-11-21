package com.example.server.service.media;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;

public final class TimedEvidenceChunker {
    public record Sentence(String id, long startMs, long endMs, String text) {}

    public record Frame(String id, long timestampMs, long visibleUntilMs, String text, String imageReference) {}

    public record Chunk(long startMs, long endMs, List<Sentence> sentences, List<Frame> frames) {}

    public List<Chunk> build(List<Sentence> sentences, List<Frame> frames, long spanBudgetMs) {
        if (spanBudgetMs <= 0) {
            throw new IllegalArgumentException("Chunk span budget must be positive");
        }
        var orderedSentences = sentences.stream().sorted(Comparator.comparingLong(Sentence::startMs)).toList();
        var orderedFrames = frames.stream()
                .filter(frame -> frame.text() != null && !frame.text().isBlank())
                .filter(frame -> frame.timestampMs() < frame.visibleUntilMs())
                .sorted(Comparator.comparingLong(Frame::timestampMs))
                .toList();

        var chunks = new ArrayList<Chunk>();
        var assignedFrames = new HashSet<String>();
        var visibleFrames = new ArrayList<Frame>();
        var sentencesInChunk = new ArrayList<Sentence>();
        var framesInChunk = new LinkedHashMap<String, Frame>();
        int nextFrame = 0;
        long chunkEnd = 0;
        for (Sentence sentence : orderedSentences) {
            if (sentence.endMs() <= sentence.startMs()) {
                throw new IllegalArgumentException("Invalid time range for ASR sentence " + sentence.id());
            }
            if (!sentencesInChunk.isEmpty() && Math.max(chunkEnd, sentence.endMs())
                    - sentencesInChunk.getFirst().startMs() > spanBudgetMs) {
                chunks.add(speechChunk(sentencesInChunk, framesInChunk, chunkEnd));
                sentencesInChunk.clear();
                framesInChunk.clear();
                chunkEnd = 0;
            }
            sentencesInChunk.add(sentence);
            chunkEnd = Math.max(chunkEnd, sentence.endMs());

            while (nextFrame < orderedFrames.size() && orderedFrames.get(nextFrame).timestampMs() < sentence.endMs()) {
                visibleFrames.add(orderedFrames.get(nextFrame++));
            }
            visibleFrames.removeIf(frame -> frame.visibleUntilMs() <= sentence.startMs());
            for (Frame frame : visibleFrames) {
                if (frame.timestampMs() < sentence.endMs()) {
                    framesInChunk.putIfAbsent(frame.id(), frame);
                    assignedFrames.add(frame.id());
                }
            }
        }
        if (!sentencesInChunk.isEmpty()) {
            chunks.add(speechChunk(sentencesInChunk, framesInChunk, chunkEnd));
        }
        for (Frame frame : orderedFrames) {
            if (assignedFrames.add(frame.id())) {
                chunks.add(new Chunk(frame.timestampMs(), frame.visibleUntilMs(), List.of(), List.of(frame)));
            }
        }
        chunks.sort(Comparator.comparingLong(Chunk::startMs));
        return List.copyOf(chunks);
    }

    private Chunk speechChunk(List<Sentence> sentences, LinkedHashMap<String, Frame> frames, long endMs) {
        return new Chunk(sentences.getFirst().startMs(), endMs, List.copyOf(sentences), List.copyOf(frames.values()));
    }
}
