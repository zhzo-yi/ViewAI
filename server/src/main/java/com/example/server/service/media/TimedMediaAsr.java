package com.example.server.service.media;

import com.example.server.dto.TaskStage;
import com.example.server.repository.AgentCheckpointRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

@Service
public class TimedMediaAsr {
    public record Output(List<TimedEvidenceChunker.Sentence> sentences, String warning) {}

    private final FiletransAudioExtractor extractor;
    private final FiletransTranscriber transcriber;
    private final AgentCheckpointRepository checkpoints;

    public TimedMediaAsr(AgentCheckpointRepository checkpoints, ObjectMapper mapper,
                         @Value("${ai.bailian.api-key:}") String apiKey,
                         @Value("${ai.bailian.filetrans.base-url:https://dashscope.aliyuncs.com/api/v1}") String baseUrl,
                         @Value("${ai.bailian.filetrans.timeout:PT5M}") Duration timeout,
                         @Value("${ai.bailian.filetrans.upload-timeout:PT2M}") Duration uploadTimeout,
                         @Value("${tool.ffmpeg.dir:}") String ffmpegDir) {
        this.checkpoints = checkpoints;
        String ffmpeg = ffmpegDir.isBlank() ? "ffmpeg" : Path.of(ffmpegDir, "ffmpeg").toString();
        this.extractor = new FiletransAudioExtractor(ffmpeg, Duration.ofMinutes(15));
        this.transcriber = new FiletransTranscriber(new BailianFiletransGateway(baseUrl, apiKey, mapper), timeout, uploadTimeout);
    }

    public Output transcribe(String media, Path wav, Long mediaId, String analysisId) throws InterruptedException {
        try {
            var audio = extractor.extract(media, wav);
            if (audio.isEmpty()) return new Output(List.of(), null);
            var result = transcriber.transcribe(audio.get(), store(mediaId, analysisId));
            return switch (result.status()) {
                case SUCCEEDED -> new Output(result.sentences(), null);
                case TIMED_OUT -> new Output(List.of(), "语音转写超时");
                case SUBMISSION_UNKNOWN -> new Output(List.of(), "语音转写失败：提交结果未知");
                case FAILED -> new Output(List.of(), "语音转写失败");
            };
        } catch (IOException e) {
            return new Output(List.of(), "语音转写失败：音轨提取失败");
        }
    }

    private FiletransTranscriber.ProgressStore store(Long mediaId, String analysisId) {
        String checkpoint = "filetrans:" + analysisId;
        String cacheKey = "agent:checkpoint:" + mediaId;
        return new FiletransTranscriber.ProgressStore() {
            @Override
            public FiletransTranscriber.Progress load() {
                return checkpoints.read(mediaId, checkpoint, cacheKey, checkpoint, FiletransTranscriber.Progress.class);
            }

            @Override
            public void save(FiletransTranscriber.Progress progress) {
                checkpoints.writeStandalone(mediaId, checkpoint, cacheKey, checkpoint, TaskStage.VIDEO_CONTEXT, progress);
            }
        };
    }
}
