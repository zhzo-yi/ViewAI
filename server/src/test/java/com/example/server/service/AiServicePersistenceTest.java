package com.example.server.service;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.example.server.dto.*;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.service.mode.ModeRegistry;
import com.example.server.utils.DeepSeekUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ListOperations;

import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiServicePersistenceTest {
    @Test
    void partialReanalysisReturnsItsOcrButKeepsExistingSpeechVersion() throws Exception {
        MediaFileMapper mapper = mock(MediaFileMapper.class);
        MediaFile media = new MediaFile(); media.setId(7L); media.setFilePath("source");
        when(mapper.selectById(7L)).thenReturn(media);
        AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
        when(checkpoints.loadContext(7L)).thenReturn(new VideoContext("source", "goal", List.of(
                new VideoContext.VideoSegment(0, 10_000, "旧语音", List.of(), List.of()))));
        VideoContext candidate = new VideoContext("source", "", List.of(
                new VideoContext.VideoSegment(2_346, 4_000, "", List.of("参数表"), List.of(), "ocr-0")),
                "new-job", "语音转写失败");
        when(checkpoints.loadTimedVersion(7L, "new-job"))
                .thenReturn(new AgentCheckpointService.TimedVersion(candidate, List.of()));
        RedissonClient redisson = mock(RedissonClient.class);
        RLock lock = mock(RLock.class);
        when(redisson.getLock("analysis:timed-media:7")).thenReturn(lock);
        AgentLoopService loop = mock(AgentLoopService.class);
        AiService service = new AiService(mapper, mock(VideoContextService.class), mock(LongVideoContextService.class),
                loop, checkpoints, mock(AgentTelemetry.class), mock(MediaService.class), mock(TaskEventService.class),
                redisson, mock(StringRedisTemplate.class), mock(ModeRegistry.class), mock(DeepSeekUtils.class), new ObjectMapper());

        TaskStatus status = service.runTimedAnalysis(7L, "goal", AnalysisMode.GENERAL, "new-job", true);

        assertEquals(TaskStatus.State.COMPLETED, status.state());
        assertTrue(status.result().contains("语音转写失败"));
        assertTrue(status.result().contains("参数表"));
        assertTrue(status.result().contains("#video-t=2.346"));
        verify(checkpoints).finishTimedJob(7L, "new-job", "goal", AnalysisMode.GENERAL, status);
        verify(checkpoints, never()).activateTimedVersion(anyLong(), any(), any(), any(), any());
        verifyNoInteractions(loop);
        verify(mapper, never()).updateById(any(MediaFile.class));
        verify(lock).unlock();
    }
    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void incompleteFollowUpFailsWithoutWritingSuccessfulHistory(boolean retryable, boolean duringRetrieval) {
        AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
        when(checkpoints.loadContext(7L)).thenReturn(new VideoContext("source", "goal", List.of()));
        AgentLoopService loop = mock(AgentLoopService.class);
        when(loop.executeWithinBudget(any())).thenAnswer(call -> call.<Supplier<?>>getArgument(0).get());
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ListOperations<String, String> history = mock(ListOperations.class);
        when(redis.opsForList()).thenReturn(history);
        DeepSeekUtils model = mock(DeepSeekUtils.class);
        var failure = new ModelCompletionPolicy.IncompleteResponseException(retryable);
        when(model.chatWithTools(anyString(), anyString(), anyString(), anyList(), any(), anyInt()))
                .thenAnswer(call -> {
                    assertTrue(ModelCompletionPolicy.isRequired());
                    if (duringRetrieval) throw new IllegalStateException("tool search failed", failure);
                    return "evidence";
                });
        if (!duringRetrieval) when(loop.run(eq(7L), any(VideoContext.class), any())).thenThrow(failure);
        AiService service = new AiService(mock(MediaFileMapper.class), mock(VideoContextService.class),
                mock(LongVideoContextService.class), loop, checkpoints, mock(AgentTelemetry.class),
                mock(MediaService.class), mock(TaskEventService.class), mock(RedissonClient.class), redis,
                mock(ModeRegistry.class), model, new ObjectMapper());

        assertSame(failure, assertThrows(ModelCompletionPolicy.IncompleteResponseException.class,
                () -> service.followUp(7L, "goal", "question")));

        verify(loop, times(duringRetrieval ? 0 : 1)).run(eq(7L), any(VideoContext.class), any());
        verify(history, never()).rightPush(anyString(), anyString());
        assertFalse(ModelCompletionPolicy.isRequired());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void incompleteAnalysisWritesFailureWithoutPersistingASummary(boolean retryable) {
        MediaFileMapper mapper = mock(MediaFileMapper.class);
        MediaFile media = new MediaFile();
        media.setId(7L);
        when(mapper.selectById(7L)).thenReturn(media);
        AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
        when(checkpoints.loadContext(7L)).thenReturn(new VideoContext("source", "goal", List.of()));
        AgentLoopService loop = mock(AgentLoopService.class);
        var failure = new ModelCompletionPolicy.IncompleteResponseException(retryable);
        when(loop.run(eq(7L), any(VideoContext.class), any())).thenThrow(failure);
        AiService service = new AiService(mapper, mock(VideoContextService.class),
                mock(LongVideoContextService.class), loop, checkpoints, mock(AgentTelemetry.class),
                mock(MediaService.class), mock(TaskEventService.class), mock(RedissonClient.class),
                mock(StringRedisTemplate.class), mock(ModeRegistry.class), mock(DeepSeekUtils.class), new ObjectMapper());

        var error = assertThrows(IllegalStateException.class,
                () -> service.asyncAnalyze(7L, "goal", AnalysisMode.GENERAL));

        assertSame(failure, ModelCompletionPolicy.findFailure(error));
        verify(checkpoints).saveFailure(7L, "goal", AnalysisMode.GENERAL, TaskStage.AGENT_LOOP, failure);
        verify(mapper, never()).updateById(any(MediaFile.class));
        verify(mapper, never()).update(any(), any());
    }

    @Test
    void replayingOwnResultPreservesTheOriginalEvidenceFrameReferences() {
        MediaFileMapper mapper = mock(MediaFileMapper.class);
        MediaFile media = new MediaFile(); media.setId(7L); media.setFilePath("source");
        when(mapper.selectById(7L)).thenReturn(media);
        AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
        VideoContext context = new VideoContext("source", "", List.of(
                new VideoContext.VideoSegment(0, 1000, "transcript", List.of(), List.of("frames/original.jpg"))));
        when(checkpoints.loadContext(7L)).thenReturn(context);
        AiService service = new AiService(mapper, mock(VideoContextService.class),
                mock(LongVideoContextService.class), mock(AgentLoopService.class), checkpoints, mock(AgentTelemetry.class),
                mock(MediaService.class), mock(TaskEventService.class), mock(RedissonClient.class),
                mock(StringRedisTemplate.class), mock(ModeRegistry.class), mock(DeepSeekUtils.class), new ObjectMapper());
        AgentState result = new AgentState("goal", null,
                new AnalysisResult("summary", List.of("done"), List.of(), List.of(), List.of()), null, 1);

        assertTrue(service.reuseResult(7L, 7L, result, AnalysisMode.GENERAL));
        verify(checkpoints, never()).saveContext(anyLong(), any(VideoContext.class));
        assertFalse(service.reuseResult(7L, 8L, result, AnalysisMode.GENERAL));
        when(checkpoints.loadContext(8L)).thenReturn(context);
        assertTrue(service.reuseResult(7L, 8L, result, AnalysisMode.GENERAL));
        verify(checkpoints).saveContext(eq(7L), argThat(reused ->
                reused.segments().getFirst().evidenceFrames().equals(List.of("source#timestampMs=0"))));
    }

    @Test
    void savesSummarySeparatelyAndOnlyFillsMissingTranscript() {
        MediaFileMapper mapper = mock(MediaFileMapper.class);
        AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
        AgentLoopService loop = mock(AgentLoopService.class);
        MediaFile oldSnapshot = new MediaFile();
        oldSnapshot.setId(7L);
        oldSnapshot.setUserId(3L);
        oldSnapshot.setFilename("original.mp4");
        oldSnapshot.setTranscriptText("stale transcript");
        when(mapper.selectById(7L)).thenReturn(oldSnapshot);
        VideoContext context = new VideoContext("source", "goal", List.of(
                new VideoContext.VideoSegment(0, 1000, "context transcript", List.of(), List.of())));
        when(checkpoints.loadContext(7L)).thenReturn(context);
        AgentState result = new AgentState("goal", null,
                new AnalysisResult("summary", List.of("done"), List.of(), List.of(), List.of()), null, 1);
        when(loop.run(eq(7L), any(VideoContext.class), any())).thenReturn(result);
        AiService service = new AiService(mapper, mock(VideoContextService.class),
                mock(LongVideoContextService.class), loop, checkpoints, mock(AgentTelemetry.class),
                mock(MediaService.class), mock(TaskEventService.class), mock(RedissonClient.class),
                mock(StringRedisTemplate.class), mock(ModeRegistry.class), mock(DeepSeekUtils.class), new ObjectMapper());

        service.asyncAnalyze(7L, "goal", AnalysisMode.GENERAL);

        ArgumentCaptor<MediaFile> summary = ArgumentCaptor.forClass(MediaFile.class);
        verify(mapper).updateById(summary.capture());
        assertEquals(result.result().toMarkdown(), summary.getValue().getAiSummary());
        assertNull(summary.getValue().getTranscriptText());
        assertNull(summary.getValue().getFilename());
        ArgumentCaptor<MediaFile> transcript = ArgumentCaptor.forClass(MediaFile.class);
        ArgumentCaptor<Wrapper<MediaFile>> condition = ArgumentCaptor.forClass(Wrapper.class);
        verify(mapper).update(transcript.capture(), condition.capture());
        assertTrue(transcript.getValue().getTranscriptText().contains("context transcript"));
        assertTrue(condition.getValue().getSqlSegment().contains("transcript_text IS NULL"));
        assertTrue(condition.getValue().getSqlSegment().contains("id ="));
    }
}
