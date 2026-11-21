package com.example.server.utils;

import com.example.server.dto.VideoContext;
import com.example.server.service.AgentExecutionBudget;
import com.example.server.service.AgentTelemetry;
import com.example.server.service.ModelCompletionPolicy;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.agent.tool.ToolSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class DeepSeekUtilsFinishReasonTest {
    private static final String TOOL_CALL = """
            [{"id":"call_1","type":"function","function":{"name":"searchEvidence","arguments":"{}"}}]
            """;
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicInteger requests = new AtomicInteger();
    private final ConcurrentLinkedQueue<String> responses = new ConcurrentLinkedQueue<>();
    private HttpServer server;
    private ThreadPoolTaskExecutor executor;
    private DeepSeekUtils model;
    private ModelCompletionPolicy.Scope policy;

    @BeforeEach
    void startProvider() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                String response = responses.poll();
                requests.incrementAndGet();
                if (response == null) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                byte[] body = response.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        executor = new ThreadPoolTaskExecutor();
        executor.initialize();
        model = new DeepSeekUtils("fixture", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                "fixture", 10, 0, 0, 0, mock(AgentTelemetry.class), json, executor);
        policy = ModelCompletionPolicy.open(true);
    }

    @AfterEach
    void stopProvider() {
        if (policy != null) policy.close();
        if (executor != null) executor.shutdown();
        if (server != null) server.stop(0);
    }

    @Test
    void rejectsAnAbortedButValidStructuredResultWithoutRetry() throws IOException {
        reply("aborted", "{\"understoodGoal\":\"partial\",\"tasks\":[\"task\"]}", false);

        assertThrows(RuntimeException.class, () -> model.plan(new VideoContext("source", "goal", List.of())));
        assertEquals(1, requests.get());
    }

    @Test
    void retriesResourceShortageAndUsesOnlyTheLaterSuccessfulResult() throws IOException {
        reply("insufficient_system_resource", "{\"understoodGoal\":\"partial\",\"tasks\":[\"task\"]}", false);
        reply("stop", "{\"understoodGoal\":\"complete\",\"tasks\":[\"task\"]}", false);

        assertEquals("complete", model.plan(new VideoContext("source", "goal", List.of())).understoodGoal());
        assertEquals(2, requests.get());
    }

    @Test
    void doesNotExecuteAToolIncludedInAnAbortedResponse() throws IOException {
        reply("aborted", "partial", true);
        AtomicInteger toolCalls = new AtomicInteger();

        assertThrows(RuntimeException.class, () -> invokeTools(toolCalls));
        assertEquals(0, toolCalls.get());
        assertEquals(1, requests.get());
    }

    @Test
    void exhaustsOnlyThreeModelAttemptsWhenToolResponseReportsResourceShortage() throws IOException {
        for (int attempt = 0; attempt < 3; attempt++) reply("insufficient_system_resource", "partial", true);
        AtomicInteger toolCalls = new AtomicInteger();

        assertThrows(RuntimeException.class, () -> invokeTools(toolCalls));
        assertEquals(0, toolCalls.get());
        assertEquals(3, requests.get());
    }

    @Test
    void acceptsResponsesWithStopOrNoReasonAndExecutesNormalToolCalls() throws IOException {
        reply("tool_calls", null, true);
        reply("stop", "complete", false);
        reply(null, "legacy", false);
        AtomicInteger toolCalls = new AtomicInteger();

        assertEquals("complete", invokeTools(toolCalls));
        assertEquals("legacy", invokeTools(toolCalls));
        assertEquals(1, toolCalls.get());
        assertEquals(3, requests.get());
    }

    @Test
    void preservesExistingBehaviorOutsideTheSelectedEntryPoints() throws IOException {
        reply("aborted", "{\"understoodGoal\":\"legacy\",\"tasks\":[\"task\"]}", false);

        try (var ignored = ModelCompletionPolicy.open(false)) {
            assertEquals("legacy", model.plan(new VideoContext("source", "goal", List.of())).understoodGoal());
        }
        assertEquals(1, requests.get());
    }

    @Test
    void expiredExecutionBudgetPreventsSendingAModelRequest() throws InterruptedException {
        try (var ignored = AgentExecutionBudget.open(1)) {
            Thread.sleep(10);
            assertThrows(AgentExecutionBudget.DeadlineExceededException.class,
                    () -> invokeTools(new AtomicInteger()));
        }
        assertEquals(0, requests.get());
    }

    private String invokeTools(AtomicInteger toolCalls) {
        ToolSpecification tool = ToolSpecification.builder().name("searchEvidence").build();
        return model.chatWithTools("TEST", "test", "query", List.of(tool), arguments -> {
            toolCalls.incrementAndGet();
            return "evidence";
        }, 3);
    }

    private void reply(String reason, String text, boolean toolCall) throws IOException {
        var message = json.createObjectNode().put("role", "assistant").put("content", text);
        if (toolCall) message.set("tool_calls", json.readTree(TOOL_CALL));
        var completion = json.createObjectNode().put("id", "fixture").put("object", "chat.completion")
                .put("created", 1).put("model", "fixture");
        var choice = completion.putArray("choices").addObject().put("index", 0);
        choice.set("message", message);
        if (reason != null) choice.put("finish_reason", reason);
        responses.add(json.writeValueAsString(completion));
    }
}
