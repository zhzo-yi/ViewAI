package com.example.server.service;

import com.example.server.dto.VideoContext;
import com.example.server.utils.DeepSeekUtils;
import com.example.server.utils.EmbeddingClient;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

class VideoModelFallbackTest {
    private final DeepSeekUtils model = mock(DeepSeekUtils.class);
    private final EmbeddingClient embedding = mock(EmbeddingClient.class);
    private final AgentTelemetry telemetry = mock(AgentTelemetry.class);

    @Test
    void chunkSummaryPropagatesAnIncompleteModelResponseAndKeepsGenericFallback() {
        var service = new VideoChunkingService(model, embedding, telemetry);
        var failure = new ModelCompletionPolicy.IncompleteResponseException(false);
        var segments = List.of(new VideoContext.VideoSegment(0, 1_000, "original transcript", List.of(), List.of()));
        when(model.summarizeChunk(anyList())).thenThrow(new IllegalStateException("model failed", failure));

        assertSame(failure, assertThrows(ModelCompletionPolicy.IncompleteResponseException.class,
                () -> service.build(segments)));
        verifyNoInteractions(embedding);

        doThrow(new IllegalStateException("other failure")).when(model).summarizeChunk(anyList());
        assertEquals("original transcript", service.build(segments).getFirst().segmentSummary());
    }

    @Test
    void retrievalPlannerPropagatesAnIncompleteModelResponseAndKeepsGenericFallback() {
        var vectorStore = mock(QdrantVectorStore.class);
        var service = new VideoEvidenceRetrievalService(model, embedding, vectorStore, telemetry);
        var failure = new ModelCompletionPolicy.IncompleteResponseException(true);
        when(model.planRetrieval("topic")).thenThrow(new IllegalStateException("model failed", failure));

        assertSame(failure, assertThrows(ModelCompletionPolicy.IncompleteResponseException.class,
                () -> service.retrieve(7L, "topic", List.of())));
        verifyNoInteractions(embedding, vectorStore);

        doThrow(new IllegalStateException("other failure")).when(model).planRetrieval("topic");
        assertTrue(service.search(7L, "topic", List.of()).isEmpty());
        verify(embedding).embed("topic");
    }
}
