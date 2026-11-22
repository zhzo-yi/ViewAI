package com.example.server.service.media;

import com.example.server.dto.AgentState;
import com.example.server.dto.AnalysisResult;
import com.example.server.dto.VideoChunk;
import com.example.server.dto.VideoContext;
import com.example.server.dto.VideoContext.VideoSegment;
import com.example.server.dto.VideoRetrievalIntent;
import com.example.server.service.AgentTelemetry;
import com.example.server.service.EvidenceVerificationService;
import com.example.server.service.QdrantVectorStore;
import com.example.server.service.SegmentedTranscriptionService;
import com.example.server.service.VideoChunkingService;
import com.example.server.service.VideoContextService;
import com.example.server.service.VideoEvidenceRetrievalService;
import com.example.server.utils.BailianEmbeddingUtils;
import com.example.server.utils.DeepSeekUtils;
import com.example.server.utils.EmbeddingClient;
import com.example.server.utils.MinioUtils;
import com.example.server.utils.OcrUtils;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@EnabledIfSystemProperty(named = "viewai.eval.timed.dir", matches = ".+")
class TimedChunkBenchmarkTest {
    private static final long LEGACY_BUCKET = 60_000;
    private static final int CONTEXT_CHAR_LIMIT = 24_000;
    private static final List<Integer> ARMS = List.of(30, 60, 120, 300);
    private final ObjectMapper mapper = new ObjectMapper();
    private final Path output = Path.of(System.getProperty("viewai.eval.timed.dir", "target/timed-chunk-benchmark"));

    @Test
    void freezeEvidence() throws Exception {
        var extractor = new FiletransAudioExtractor(System.getProperty("viewai.eval.timed.ffmpeg"), Duration.ofMinutes(2));
        var gateway = new BailianFiletransGateway(env("ALIYUN_FILETRANS_BASE_URL", "https://dashscope.aliyuncs.com/api/v1"),
                System.getenv("ALIYUN_API_KEY"), mapper);
        var transcriber = new FiletransTranscriber(gateway, Duration.ofMinutes(5));
        try (var workers = Executors.newFixedThreadPool(3)) {
            await(workers, cases().stream().<Callable<Void>>map(video -> () -> {
                Path media = output.resolve(video.id() + ".mp4");
                var audio = extractor.extract(media, output.resolve(video.id() + "-extracted.wav")).orElseThrow();
                var result = transcriber.transcribe(audio, new MemoryProgress());
                assertEquals(FiletransTranscriber.Status.SUCCEEDED, result.status(), video.id());
                var segments = new ArrayList<VideoSegment>();
                result.sentences().forEach(sentence -> segments.add(new VideoSegment(sentence.startMs(), sentence.endMs(),
                        sentence.text(), List.of(), List.of(), sentence.id())));
                var ocr = new OcrUtils(env("OCR_COMMAND", "tesseract"));
                for (int i = 0; i < video.frames().size(); i++) {
                    JsonNode cue = video.frames().get(i);
                    long timestamp = cue.get(0).asLong();
                    long end = i + 1 < video.frames().size() ? video.frames().get(i + 1).get(0).asLong() : video.duration();
                    Path image = output.resolve(video.id() + "-frame-" + timestamp + ".png");
                    var process = new ProcessBuilder(System.getProperty("viewai.eval.timed.ffmpeg"), "-v", "error", "-y",
                            "-ss", String.valueOf(timestamp), "-i", media.toString(), "-frames:v", "1", image.toString());
                    assertEquals(0, process.inheritIO().start().waitFor());
                    String text = ocr.recognize(image.toFile()).lines()
                            .filter(line -> !line.strip().matches("Estimating resolution as \\d+"))
                            .map(String::strip).filter(line -> !line.isBlank())
                            .collect(java.util.stream.Collectors.joining(" "));
                    assertEquals(cue.get(1).asText(), text, video.id() + " @ " + timestamp);
                    segments.add(new VideoSegment(timestamp * 1000, end * 1000, "", List.of(text),
                            List.of(), "ocr-" + timestamp));
                }
                segments.sort(Comparator.comparingLong(VideoSegment::startMs));
                for (var question : video.questions()) {
                    for (String mark : question.requires()) goldSegment(segments, mark);
                }
                mapper.writerWithDefaultPrettyPrinter().writeValue(evidencePath(video).toFile(), segments);
                System.out.printf("Frozen %s: ASR=%d OCR=%d%n", video.id(), result.sentences().size(), video.frames().size());
                return null;
            }).toList());
        }
    }

    @Test
    void compareFrozenEvidence() throws Exception {
        compareChunks(false, false);
    }

    @Test
    void compareChunkRanking() throws Exception {
        compareChunks(true, false);
    }

    @Test
    void compareNaturalQdrant() throws Exception {
        compareChunks(true, true);
    }

    @Test
    void freezeNaturalOcrEvidence() throws Exception {
        var extractor = new FiletransAudioExtractor(System.getProperty("viewai.eval.timed.ffmpeg"), Duration.ofMinutes(3));
        freezeNaturalOcr(extractor);
    }

    private void freezeNaturalOcr(FiletransAudioExtractor extractor) throws Exception {
        Path silent = output.resolve("inkscape-silent.webm");
        var mute = new ProcessBuilder(System.getProperty("viewai.eval.timed.ffmpeg"), "-v", "error", "-y", "-i",
                output.resolve("inkscape.webm").toString(), "-an", "-c:v", "copy", silent.toString());
        assertEquals(0, mute.inheritIO().start().waitFor());
        assertTrue(extractor.extract(silent, output.resolve("inkscape-audio-probe.wav")).isEmpty());
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(2);
        executor.initialize();
        try {
            var objects = mock(MinioUtils.class);
            when(objects.readableSource(anyString())).thenAnswer(invocation -> invocation.getArgument(0));
            when(objects.uploadLocalFile(any(File.class), anyString(), anyString())).thenAnswer(invocation -> {
                File file = invocation.getArgument(0);
                Path copy = output.resolve("inkscape-" + file.getName());
                Files.copy(file.toPath(), copy, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                return copy.getFileName().toString();
            });
            var asr = mock(TimedMediaAsr.class);
            when(asr.transcribe(anyString(), any(Path.class), eq(2L), eq("natural-ocr")))
                    .thenReturn(new TimedMediaAsr.Output(List.of(), null));
            Path toolDirectory = Path.of(System.getProperty("viewai.eval.timed.ffmpeg")).getParent();
            var contextService = new VideoContextService(mock(SegmentedTranscriptionService.class),
                    new OcrUtils(env("OCR_COMMAND", "tesseract")), objects, executor, executor, mock(AgentTelemetry.class), asr,
                    toolDirectory == null ? "" : toolDirectory.toString());
            var context = contextService.build(silent.toString(), "", null, 2L, "natural-ocr");
            assertNull(context.asrWarning());
            assertFalse(context.segments().isEmpty());
            mapper.writerWithDefaultPrettyPrinter().writeValue(output.resolve("inkscape-evidence.json").toFile(), context.segments());
            System.out.printf("Frozen Inkscape: %d OCR frames%n", context.segments().size());
        } finally {
            executor.shutdown();
        }
    }

    private void compareChunks(boolean rankingOnly, boolean natural) throws Exception {
        boolean stress = rankingOnly && Boolean.getBoolean("viewai.eval.timed.stress");
        Map<String, List<String>> distractors = stress ? mapper.readValue(
                Path.of("../docs/benchmark/timed-chunk-distractors.json").toFile(), new TypeReference<>() {}) : Map.of();
        var calls = new ThreadPoolTaskExecutor();
        calls.setCorePoolSize(8);
        calls.setMaxPoolSize(8);
        calls.initialize();
        try (var workers = Executors.newFixedThreadPool(6)) {
            var telemetry = mock(AgentTelemetry.class);
            var model = spy(new DeepSeekUtils(System.getenv("SILICONFLOW_API_KEY"),
                    env("SILICONFLOW_BASE_URL", "https://api.siliconflow.cn/v1"),
                    env("LLM_MODEL", "deepseek-ai/DeepSeek-V3.2"), 150, 0, 0, 0, telemetry, mapper, calls));
            var planCache = new ConcurrentHashMap<String, VideoRetrievalIntent>();
            var embeddingApi = new BailianEmbeddingUtils(System.getenv("ALIYUN_API_KEY"),
                    env("ALIYUN_BASE_URL", "https://dashscope.aliyuncs.com/compatible-mode/v1"),
                    env("ALIYUN_EMBEDDING_MODEL", "text-embedding-v4"));
            var embeddingCache = new ConcurrentHashMap<String, List<Double>>();
            EmbeddingClient embedding = text -> embeddingCache.computeIfAbsent(text, embeddingApi::embed);
            var chunker = new VideoChunkingService(model, natural ? embeddingApi : embedding, telemetry);
            var qdrant = natural ? new QdrantVectorStore(true, env("QDRANT_URL", "http://127.0.0.1:6333"),
                    System.getenv().getOrDefault("QDRANT_API_KEY", ""), "viewai_natural_" + System.currentTimeMillis()) : null;
            var retrieval = new VideoEvidenceRetrievalService(model, embedding,
                    qdrant == null ? mock(QdrantVectorStore.class) : qdrant, telemetry);
            var videos = cases(natural);
            await(workers, videos.stream().flatMap(video -> video.questions().stream()).<Callable<Void>>map(question -> () -> {
                planCache.put(question.question(), model.planRetrieval(question.question()));
                return null;
            }).toList());
            doAnswer(invocation -> planCache.get(invocation.<String>getArgument(0))).when(model).planRetrieval(anyString());

            var prepared = await(workers, videos.stream().flatMap(video -> ARMS.stream().map(span -> Map.entry(video, span)))
                    .<Callable<Arm>>map(pair -> () -> prepare(chunker, pair.getKey(), pair.getValue(),
                            distractors.getOrDefault(pair.getKey().id(), List.of()))).toList());
            if (qdrant != null) indexQdrant(qdrant, prepared);
            if (rankingOnly) {
                var rankings = await(workers, prepared.stream()
                        .flatMap(arm -> arm.video.questions().stream().map(question -> Map.entry(arm, question)))
                        .<Callable<RankingRow>>map(trial -> () -> rank(retrieval, planCache, embedding,
                                trial.getKey(), trial.getValue(), qdrant)).toList());
                String filename = natural ? "natural-qdrant-ranking.json"
                        : stress ? "timed-chunk-ranking-stress.json" : "timed-chunk-ranking.json";
                mapper.writerWithDefaultPrettyPrinter().writeValue(output.resolve(filename).toFile(), rankings);
                return;
            }
            var rows = await(workers, prepared.stream().flatMap(arm -> arm.video.questions().stream().map(question -> Map.entry(arm, question)))
                    .<Callable<Row>>map(trial -> () -> evaluate(model, retrieval, trial.getKey(), trial.getValue())).toList());
            mapper.writerWithDefaultPrettyPrinter().writeValue(output.resolve("timed-chunk-results.json").toFile(), rows);
            for (int span : ARMS) {
                var group = rows.stream().filter(row -> row.span == span).toList();
                System.out.printf("%d s: %d/%d passed, %d recalled, %d context characters, %d errors%n", span,
                        group.stream().filter(Row::passed).count(), group.size(), group.stream().filter(Row::recalled).count(),
                        group.stream().mapToLong(Row::contextChars).sum(), group.stream().filter(row -> row.error != null).count());
            }
            assertTrue(rows.stream().noneMatch(row -> row.error != null), "Incomplete benchmark; inspect saved per-question results");
        } finally {
            calls.shutdown();
        }
    }

    private void indexQdrant(QdrantVectorStore qdrant, List<Arm> arms) throws IOException {
        qdrant.upsert(0L, "benchmark-warmup", List.of(arms.getFirst().chunks().getFirst()));
        var timings = new ArrayList<IndexTiming>();
        for (var arm : arms) {
            long start = System.nanoTime();
            qdrant.upsert(naturalMediaId(arm), naturalVersion(arm), arm.chunks());
            long indexMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            timings.add(new IndexTiming(arm.video().id(), arm.span(), arm.chunks().size(), arm.buildMs(), indexMs));
        }
        mapper.writerWithDefaultPrettyPrinter().writeValue(output.resolve("natural-qdrant-index.json").toFile(), timings);
    }

    private Long naturalMediaId(Arm arm) { return arm.video().id().equals("europe") ? 1L : 2L; }
    private String naturalVersion(Arm arm) { return arm.span() == 300 ? null : "span-" + arm.span(); }

    private RankingRow rank(VideoEvidenceRetrievalService retrieval, Map<String, VideoRetrievalIntent> intents,
                            EmbeddingClient embedding, Arm arm, Question question, QdrantVectorStore qdrant) {
        var intent = intents.get(question.question());
        var vector = embedding.embed(intent.semanticQuery());
        assertFalse(vector.isEmpty(), "Empty query vector for " + question.id());
        var gold = question.requires().stream().map(mark -> goldSegment(arm.originals, mark)).toList();
        // Read the in-memory scoring function before the production Top 3 limit. Stream sorting is
        // stable, as in retrieve(), so tied scores preserve the original chronological chunk order.
        Map<String, Double> vectorScores = new HashMap<>();
        if (qdrant != null) {
            var nearest = qdrant.search(naturalMediaId(arm), naturalVersion(arm), vector, 6);
            assertEquals(Math.min(6, arm.chunks().size()), nearest.size(), "Unexpected Qdrant matches");
            nearest.forEach(hit -> vectorScores.put(hit.startMs() + ":" + hit.endMs(), hit.score()));
        }
        var hits = arm.chunks.stream().map(chunk -> {
                    Double score = ReflectionTestUtils.invokeMethod(retrieval, "score", intent, vector, vectorScores, chunk);
                    var evidenceIds = gold.stream().filter(evidence -> chunk.rawSegments().stream()
                                    .anyMatch(segment -> covers(segment, evidence)))
                            .map(VideoSegment::evidenceId).toList();
                    return new RankedChunk(chunk.startMs(), chunk.endMs(), Objects.requireNonNull(score), evidenceIds);
                }).sorted(Comparator.comparingDouble(RankedChunk::score).reversed()).toList();
        var grades = hits.stream().map(hit -> hit.evidenceIds().size()).toList();
        var ideal = grades.stream().sorted(Comparator.reverseOrder()).toList();
        int relevantCount = (int) grades.stream().filter(grade -> grade > 0).count();
        assertTrue(relevantCount > 0, "No relevant chunk for " + question.id());
        Map<Integer, RankingAtK> atK = new LinkedHashMap<>();
        for (int k : List.of(1, 3, 5)) {
            var top = hits.subList(0, Math.min(k, hits.size()));
            long relevant = top.stream().filter(hit -> !hit.evidenceIds().isEmpty()).count();
            long covered = top.stream().flatMap(hit -> hit.evidenceIds().stream()).distinct().count();
            atK.put(k, new RankingAtK((double) relevant / relevantCount, dcg(grades, k) / dcg(ideal, k),
                    (double) covered / gold.size()));
        }
        int firstRelevant = 1;
        while (grades.get(firstRelevant - 1) == 0) firstRelevant++;
        int best = grades.indexOf(ideal.getFirst()) + 1;
        Integer topContextChars = null;
        if (qdrant != null) {
            int used = 0;
            boolean selected = false;
            for (var segment : retrieval.retrieve(naturalMediaId(arm), naturalVersion(arm), question.question(), arm.chunks)) {
                int size = segment.transcript().length() + segment.ocrTexts().stream().mapToInt(String::length).sum();
                if (selected && used + size > CONTEXT_CHAR_LIMIT) continue;
                used += size;
                selected = true;
            }
            topContextChars = used;
        }
        return new RankingRow(arm.video.id(), arm.span, question.id(), question.kind(), gold.size(), relevantCount,
                firstRelevant, best, atK, hits, topContextChars);
    }

    private double dcg(List<Integer> grades, int k) {
        double total = 0;
        for (int i = 0; i < Math.min(k, grades.size()); i++) {
            total += (Math.pow(2, grades.get(i)) - 1) / (Math.log(i + 2) / Math.log(2));
        }
        return total;
    }

    private Arm prepare(VideoChunkingService chunker, MediaCase video, int span, List<String> distractors) throws IOException {
        var originals = new ArrayList<>(mapper.readValue(evidencePath(video).toFile(), new TypeReference<List<VideoSegment>>() {}));
        for (int i = 0; i < distractors.size(); i++) {
            long start = video.duration() * 1000L + 12_000 + i * 24_000L;
            originals.add(new VideoSegment(start, start + 8_000, distractors.get(i), List.of(), List.of(), "distractor-" + i));
        }
        long start = System.nanoTime();
        var chunks = span == 300 ? chunker.build(legacyBuckets(originals)) : chunker.buildTimed(originals, span * 1000L);
        long buildMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(chunks.stream().noneMatch(chunk -> chunk.embedding().isEmpty()), video.id() + " missing vectors");
        if (span != 300) {
            for (var evidence : originals) {
                long count = chunks.stream().filter(chunk -> chunk.rawSegments().contains(evidence)).count();
                assertTrue(evidence.transcript().isBlank() ? count >= 1 : count == 1, evidence.evidenceId());
            }
        }
        System.out.printf("Prepared %s %ds: %d chunks%n", video.id(), span, chunks.size());
        return new Arm(video, span, originals, chunks, buildMs);
    }

    private Row evaluate(DeepSeekUtils model, VideoEvidenceRetrievalService retrieval, Arm arm, Question q) {
        try {
            var candidates = retrieval.retrieve(null, q.question(), arm.chunks);
            var selected = new ArrayList<VideoSegment>();
            int used = 0;
            for (var candidate : candidates) {
                int size = candidate.transcript().length() + candidate.ocrTexts().stream().mapToInt(String::length).sum();
                if (!selected.isEmpty() && used + size > CONTEXT_CHAR_LIMIT) continue;
                selected.add(candidate);
                used += size;
            }
            selected.sort(Comparator.comparingLong(VideoSegment::startMs));
            var context = new VideoContext(arm.video.id(), q.question(), selected, arm.span == 300 ? null : "benchmark", null);
            var gold = q.requires.stream().map(mark -> goldSegment(arm.originals, mark)).toList();
            boolean recalled = gold.stream().allMatch(evidence -> selected.stream().anyMatch(s -> covers(s, evidence)));
            var verification = new EvidenceVerificationService();
            var draft = model.execute(context, new AgentState.AgentPlan(q.question(), List.of(q.question())), null,
                    "直接回答问题，给出具体值和证据。不同的必需事实分别引用。\n");
            var answer = verification.resolveTimedCitations(context, draft);
            String conclusions = normalized(String.join("", answer.conclusions()));
            boolean correct = q.answers.stream().allMatch(options -> options.stream().anyMatch(option -> conclusions.contains(normalized(option))));
            boolean cited = gold.stream().allMatch(evidence -> answer.evidence().stream().anyMatch(item ->
                    verification.supported(context, item) && citationMatches(arm.span, item, evidence)));
            System.out.printf("Scored %s %ds: answer=%s citation=%s%n", q.id(), arm.span, correct, cited);
            return new Row(arm.video.id(), arm.span, q.id(), q.kind(), recalled, correct, cited, correct && cited,
                    mapper.writeValueAsString(context).length(), answer, null);
        } catch (Exception e) {
            return new Row(arm.video.id(), arm.span, q.id(), q.kind(), false, false, false, false, 0, null,
                    e.getClass().getSimpleName());
        }
    }

    private boolean citationMatches(int span, AnalysisResult.Evidence citation, VideoSegment evidence) {
        if (span != 300) return Objects.equals(citation.evidenceId(), evidence.evidenceId());
        if (citation.timestampMs() / LEGACY_BUCKET != evidence.startMs() / LEGACY_BUCKET) return false;
        if (!(evidence.transcript().isBlank() ? citation.source().contains("OCR") : citation.source().contains("ASR"))) return false;
        String quote = normalized(citation.content());
        return quote.length() >= 2 && normalized(evidence.transcript() + String.join("", evidence.ocrTexts())).contains(quote);
    }

    private boolean covers(VideoSegment candidate, VideoSegment gold) {
        if (candidate.evidenceId() != null) return candidate.evidenceId().equals(gold.evidenceId());
        return candidate.startMs() <= gold.startMs() && gold.startMs() < candidate.endMs()
                && (gold.transcript().isBlank() ? candidate.ocrTexts().containsAll(gold.ocrTexts())
                : candidate.transcript().contains(gold.transcript()));
    }

    private List<VideoSegment> legacyBuckets(List<VideoSegment> source) {
        Map<Long, List<VideoSegment>> buckets = new TreeMap<>();
        for (var segment : source) buckets.computeIfAbsent(segment.startMs() / LEGACY_BUCKET * LEGACY_BUCKET,
                ignored -> new ArrayList<>()).add(segment);
        return buckets.entrySet().stream().map(entry -> new VideoSegment(entry.getKey(), entry.getKey() + LEGACY_BUCKET,
                String.join("\n", entry.getValue().stream().map(VideoSegment::transcript).filter(s -> !s.isBlank()).toList()),
                entry.getValue().stream().flatMap(s -> s.ocrTexts().stream()).toList(), List.of())).toList();
    }

    private VideoSegment goldSegment(List<VideoSegment> source, String anchor) {
        String[] parts = anchor.split(":");
        if (parts[0].equals("id")) {
            return source.stream().filter(segment -> parts[1].equals(segment.evidenceId())).findFirst()
                    .orElseThrow(() -> new IllegalStateException("Required evidence missing: " + anchor));
        }
        long second = Long.parseLong(parts[1]);
        return source.stream().filter(segment -> parts[0].equals("frame") ? ("ocr-" + second).equals(segment.evidenceId())
                        : !segment.transcript().isBlank() && Math.abs(segment.startMs() - second * 1000) <= 1600)
                .min(Comparator.comparingLong(segment -> Math.abs(segment.startMs() - second * 1000)))
                .orElseThrow(() -> new IllegalStateException("Required evidence missing: " + anchor));
    }

    private List<MediaCase> cases() throws IOException {
        return cases(false);
    }

    private List<MediaCase> cases(boolean natural) throws IOException {
        String manifest = natural ? "natural-chunk-cases.json" : "timed-chunk-cases.json";
        return mapper.readValue(Path.of("../docs/benchmark", manifest).toFile(), new TypeReference<>() {});
    }

    private Path evidencePath(MediaCase video) { return output.resolve(video.id() + "-evidence.json"); }
    private static String normalized(String text) { return text.toLowerCase(Locale.ROOT).replaceAll("[\\p{P}\\p{S}\\s]+", ""); }
    private static String env(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value;
    }
    private static <T> List<T> await(ExecutorService workers, List<Callable<T>> work) throws Exception {
        List<T> result = new ArrayList<>();
        for (var pending : workers.invokeAll(work)) result.add(pending.get());
        return result;
    }

    record MediaCase(String id, String description, int duration, List<JsonNode> speech, List<JsonNode> frames, List<Question> questions) {}
    record Question(String id, String kind, String question, List<String> requires, List<List<String>> answers) {}
    record Arm(MediaCase video, int span, List<VideoSegment> originals, List<VideoChunk> chunks, long buildMs) {}
    record IndexTiming(String media, int span, int chunks, long chunkAndEmbeddingMs, long qdrantWriteMs) {}
    record Row(String media, int span, String question, String kind, boolean recalled, boolean correct, boolean cited,
               boolean passed, int contextChars, AnalysisResult answer, String error) {}
    record RankedChunk(long startMs, long endMs, double score, List<String> evidenceIds) {}
    record RankingAtK(double recall, double ndcg, double evidenceRecall) {}
    record RankingRow(String media, int span, String question, String kind, int requiredEvidenceCount,
                      int relevantChunkCount, int firstRelevantRank, int bestRelevantRank,
                      Map<Integer, RankingAtK> atK, List<RankedChunk> rankedChunks, Integer topContextChars) {}

    private static class MemoryProgress implements FiletransTranscriber.ProgressStore {
        FiletransTranscriber.Progress saved;
        public FiletransTranscriber.Progress load() { return saved; }
        public void save(FiletransTranscriber.Progress progress) { saved = progress; }
    }
}
