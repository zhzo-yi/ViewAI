package com.example.server.service.media;

import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static com.example.server.service.media.FiletransTranscriber.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class BailianFiletransGatewayTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(2);

    @Test
    void onlyOssUploadUsesTheRemainingUploadBudgetBeyondThirtySeconds() throws Exception {
        var limits = new ArrayList<Long>();
        var clock = mock(Clock.class);
        var started = Instant.parse("2026-11-22T00:00:00Z");
        when(clock.instant()).thenReturn(started, started.plusSeconds(10));
        var http = new OkHttpClient.Builder().addInterceptor(chain -> {
            limits.add(TimeUnit.NANOSECONDS.toSeconds(chain.call().timeout().timeoutNanos()));
            String body = switch (limits.size()) {
                case 1 -> """
                        {"data":{"upload_host":"https://input.oss-cn-beijing.aliyuncs.com","upload_dir":"demo",
                         "oss_access_key_id":"id","signature":"sig","policy":"policy",
                         "x_oss_object_acl":"private","x_oss_forbid_overwrite":"true"}}
                        """;
                case 3 -> "{\"output\":{\"task_id\":\"abc\"}}";
                default -> "";
            };
            return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(ResponseBody.create(body, MediaType.get("application/json"))).build();
        }).build();
        var gateway = new BailianFiletransGateway(http, "https://dashscope.aliyuncs.com/api/v1", "example-key",
                new ObjectMapper(), clock);

        var audio = gateway.upload(Path.of("audio.wav"), Duration.ofSeconds(120));
        assertEquals("abc", gateway.submit(audio, Duration.ofMinutes(5)));
        assertEquals(List.of(30L, 110L, 30L), limits);
    }

    @Test
    void submitsAsynchronouslyAndDownloadsWholeSentencesWithoutSendingTheApiKeyToOss() throws Exception {
        List<Request> requests = new ArrayList<>();
        var gateway = gateway(requests,
                """
                {"output":{"task_id":"abc","task_status":"PENDING"}}
                """,
                """
                {"output":{"task_status":"SUCCEEDED","result":{"transcription_url":"http://result.oss-cn-beijing.aliyuncs.com/result.json?Signature=abc%2Fdef"}}}
                """,
                """
                {"transcripts":[{"sentences":[{"begin_time":10,"end_time":900,"text":"一。二。"}]}]}
                """);

        String id = gateway.submit(new TemporaryAudio("oss://object", null), TIMEOUT);
        Task task = gateway.query(id, TIMEOUT);
        assertEquals(List.of(new RawSentence(10, 900, "一。二。")), gateway.download(task.resultUrl(), TIMEOUT));
        assertEquals("/api/v1/services/audio/asr/transcription", requests.get(0).url().encodedPath());
        assertEquals("enable", requests.get(0).header("X-DashScope-Async"));
        assertEquals("enable", requests.get(0).header("X-DashScope-OssResourceResolve"));
        var body = new Buffer();
        requests.get(0).body().writeTo(body);
        assertEquals("oss://object", new ObjectMapper().readTree(body.readUtf8()).path("input").path("file_url").asText());
        assertEquals("/api/v1/tasks/abc", requests.get(1).url().encodedPath());
        assertEquals("https://result.oss-cn-beijing.aliyuncs.com/result.json?Signature=abc%2Fdef", requests.get(2).url().toString());
        assertNull(requests.get(2).header("Authorization"));
    }

    @Test
    void rejectsMalformedTimestampAndNonProviderResultUrls() {
        List<Request> requests = new ArrayList<>();
        var gateway = gateway(requests, """
                {"transcripts":[{"sentences":[{"begin_time":0.5,"end_time":90,"text":"无效"}]}]}
                """);
        assertThrows(Failure.class, () -> gateway.download("https://example.org/result.json", TIMEOUT));
        assertTrue(requests.isEmpty());
        assertThrows(Failure.class, () -> gateway.download("https://result.oss-cn-beijing.aliyuncs.com/result.json", TIMEOUT));
        assertEquals(1, requests.size());
    }

    private BailianFiletransGateway gateway(List<Request> requests, String... responses) {
        var client = new OkHttpClient.Builder().addInterceptor(chain -> {
            var request = chain.request();
            int index = requests.size();
            requests.add(request);
            return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(ResponseBody.create(responses[index], MediaType.get("application/json"))).build();
        }).build();
        return new BailianFiletransGateway(client, "https://dashscope.aliyuncs.com/api/v1", "example-key",
                new ObjectMapper(), Clock.systemUTC());
    }
}
