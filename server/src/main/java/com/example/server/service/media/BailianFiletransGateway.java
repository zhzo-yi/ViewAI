package com.example.server.service.media;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.example.server.service.media.FiletransTranscriber.*;

public final class BailianFiletransGateway implements Gateway {
    private static final String MODEL = "qwen3-asr-flash-filetrans";
    private static final MediaType JSON = MediaType.get("application/json");
    private static final MediaType WAV = MediaType.get("audio/wav");
    private static final Set<String> REJECTED_TEMPORARILY = Set.of("Throttling.RateQuota", "ServiceUnavailable");
    private static final Set<String> TASK_TEMPORARY_ERRORS = Set.of("Throttling.RateQuota", "ServiceUnavailable",
            "InternalError", "InternalError.Algo", "INTERNAL_ERROR", "SYSTEM_ERROR");
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

    private final OkHttpClient http;
    private final HttpUrl apiBase;
    private final String apiKey;
    private final ObjectMapper json;
    private final Clock clock;

    public BailianFiletransGateway(String apiBase, String apiKey, ObjectMapper json) {
        this(new OkHttpClient(), apiBase, apiKey, json, Clock.systemUTC());
    }

    BailianFiletransGateway(OkHttpClient http, String apiBase, String apiKey, ObjectMapper json, Clock clock) {
        this.http = http.newBuilder().followRedirects(false).followSslRedirects(false)
                .retryOnConnectionFailure(false).build();
        this.apiBase = httpsAliyun(apiBase);
        this.apiKey = apiKey;
        this.json = json;
        this.clock = clock;
    }

    @Override
    public TemporaryAudio upload(Path audio, Duration timeout) throws Failure {
        var deadline = clock.instant().plus(timeout);
        var url = apiUrl("uploads").newBuilder().addQueryParameter("action", "getPolicy")
                .addQueryParameter("model", MODEL).build();
        var policy = readJson(authorize(url).build(), timeout, false).path("data");
        var uploadUrl = providerUrl(requiredText(policy, "upload_host"));
        String fileName = "viewai-" + UUID.randomUUID() + ".wav";
        String objectKey = requiredText(policy, "upload_dir") + "/" + fileName;
        var form = new MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("OSSAccessKeyId", requiredText(policy, "oss_access_key_id"))
                .addFormDataPart("Signature", requiredText(policy, "signature"))
                .addFormDataPart("policy", requiredText(policy, "policy"))
                .addFormDataPart("x-oss-object-acl", requiredText(policy, "x_oss_object_acl"))
                .addFormDataPart("x-oss-forbid-overwrite", requiredText(policy, "x_oss_forbid_overwrite"))
                .addFormDataPart("key", objectKey)
                .addFormDataPart("success_action_status", "200")
                .addFormDataPart("file", fileName, RequestBody.create(audio.toFile(), WAV)).build();
        var request = new Request.Builder().url(uploadUrl).post(form).build();
        Duration uploadTime = Duration.between(clock.instant(), deadline);
        if (!uploadTime.isPositive()) {
            throw new Failure(FailureKind.RETRYABLE);
        }
        try (var response = execute(request, uploadTime)) {
            if (!response.isSuccessful()) {
                if (response.code() >= 500 || response.code() == 408 || response.code() == 429) {
                    throw new Failure(FailureKind.RETRYABLE, retryAfter(response.header("Retry-After")));
                }
                throw new Failure(FailureKind.PERMANENT);
            }
        } catch (Failure failure) {
            throw failure;
        } catch (IOException e) {
            throw new Failure(FailureKind.RETRYABLE);
        }
        return new TemporaryAudio("oss://" + objectKey, clock.instant().plus(Duration.ofHours(48)));
    }

    @Override
    public String submit(TemporaryAudio audio, Duration timeout) throws Failure {
        String body;
        try {
            body = json.writeValueAsString(Map.of("model", MODEL, "input", Map.of("file_url", audio.url()),
                    "parameters", Map.of("channel_id", List.of(0), "enable_words", false)));
        } catch (IOException e) {
            throw new Failure(FailureKind.PERMANENT);
        }
        var request = authorize(apiUrl("services", "audio", "asr", "transcription"))
                .header("X-DashScope-Async", "enable").header("X-DashScope-OssResourceResolve", "enable")
                .post(RequestBody.create(body, JSON)).build();
        var payload = readJson(request, timeout, true);
        String taskId = payload.path("output").path("task_id").asText("");
        if (taskId.isBlank()) {
            throw new Failure(FailureKind.SUBMISSION_UNKNOWN);
        }
        return taskId;
    }

    @Override
    public Task query(String taskId, Duration timeout) throws Failure {
        var payload = readJson(authorize(apiUrl("tasks", taskId)).build(), timeout, false);
        var task = payload.path("output");
        TaskStatus status;
        try {
            status = TaskStatus.valueOf(task.path("task_status").asText());
        } catch (IllegalArgumentException e) {
            throw new Failure(FailureKind.PERMANENT);
        }
        if (status == TaskStatus.SUCCEEDED) {
            return new Task(status, requiredText(task.path("result"), "transcription_url"), null);
        }
        String code = task.path("code").asText("");
        FailureKind failure = FailureKind.PERMANENT;
        if (TASK_TEMPORARY_ERRORS.contains(code)) {
            failure = FailureKind.RETRYABLE;
        } else if ("FILE_DOWNLOAD_FAILED".equals(code)) {
            failure = FailureKind.INPUT_DOWNLOAD_FAILED;
        }
        return new Task(status, null, failure);
    }

    @Override
    public List<RawSentence> download(String url, Duration timeout) throws Failure {
        var payload = readJson(new Request.Builder().url(resultUrl(url)).build(), timeout, false);
        var transcripts = payload.path("transcripts");
        if (!transcripts.isArray()) {
            throw new Failure(FailureKind.PERMANENT);
        }
        var result = new ArrayList<RawSentence>();
        for (var transcript : transcripts) {
            var sentences = transcript.path("sentences");
            if (!sentences.isArray()) {
                throw new Failure(FailureKind.PERMANENT);
            }
            for (var sentence : sentences) {
                var start = sentence.path("begin_time");
                var end = sentence.path("end_time");
                if (!start.isIntegralNumber() || !start.canConvertToLong()
                        || !end.isIntegralNumber() || !end.canConvertToLong()) {
                    throw new Failure(FailureKind.PERMANENT);
                }
                result.add(new RawSentence(start.longValue(), end.longValue(), requiredText(sentence, "text")));
            }
        }
        return List.copyOf(result);
    }

    private JsonNode readJson(Request request, Duration timeout, boolean submit) throws Failure {
        Duration requestTime = timeout.compareTo(REQUEST_TIMEOUT) < 0 ? timeout : REQUEST_TIMEOUT;
        try (var response = execute(request, requestTime)) {
            if (response.body() == null) {
                throw new IOException("Missing response body");
            }
            JsonNode payload;
            try {
                payload = json.readTree(response.body().byteStream());
            } catch (IOException e) {
                if (response.isSuccessful()) {
                    throw e;
                }
                payload = json.createObjectNode();
            }
            if (payload == null || !payload.isObject()) {
                if (response.isSuccessful()) {
                    throw new Failure(submit ? FailureKind.SUBMISSION_UNKNOWN : FailureKind.PERMANENT);
                }
                payload = json.createObjectNode();
            }
            if (!response.isSuccessful()) {
                String code = payload.path("code").asText("");
                int status = response.code();
                if (REJECTED_TEMPORARILY.contains(code) || !submit && (status >= 500 || status == 408)) {
                    throw new Failure(FailureKind.RETRYABLE, retryAfter(response.header("Retry-After")));
                }
                if (submit && (status >= 500 || status == 408)) {
                    throw new Failure(FailureKind.SUBMISSION_UNKNOWN);
                }
                throw new Failure(FailureKind.PERMANENT);
            }
            return payload;
        } catch (Failure failure) {
            throw failure;
        } catch (IOException e) {
            throw new Failure(submit ? FailureKind.SUBMISSION_UNKNOWN : FailureKind.RETRYABLE);
        }
    }

    private okhttp3.Response execute(Request request, Duration timeout) throws IOException {
        var call = http.newCall(request);
        call.timeout().timeout(Math.max(1, timeout.toMillis()), TimeUnit.MILLISECONDS);
        return call.execute();
    }

    private Duration retryAfter(String value) {
        if (value == null) {
            return null;
        }
        try {
            return Duration.ofSeconds(Math.max(0, Long.parseLong(value)));
        } catch (NumberFormatException ignored) {
            try {
                var delay = Duration.between(clock.instant(), ZonedDateTime.parse(value,
                        DateTimeFormatter.RFC_1123_DATE_TIME).toInstant());
                return delay.isNegative() ? Duration.ZERO : delay;
            } catch (DateTimeParseException e) {
                return null;
            }
        }
    }

    private Request.Builder authorize(HttpUrl url) throws Failure {
        if (apiKey == null || apiKey.isBlank()) {
            throw new Failure(FailureKind.PERMANENT);
        }
        return new Request.Builder().url(url).header("Authorization", "Bearer " + apiKey);
    }

    private HttpUrl apiUrl(String... segments) {
        var url = apiBase.newBuilder();
        for (String segment : segments) {
            url.addPathSegment(segment);
        }
        return url.build();
    }

    private HttpUrl providerUrl(String value) throws Failure {
        try {
            return httpsAliyun(value);
        } catch (IllegalArgumentException e) {
            throw new Failure(FailureKind.PERMANENT);
        }
    }

    private HttpUrl resultUrl(String value) throws Failure {
        // The task API may return an HTTP OSS link. The signed object is also served over HTTPS.
        return providerUrl(value.startsWith("http://") ? "https://" + value.substring(7) : value);
    }

    private static HttpUrl httpsAliyun(String value) {
        var url = HttpUrl.get(value);
        if (!url.isHttps() || !url.host().endsWith(".aliyuncs.com")
                || !url.username().isEmpty() || !url.password().isEmpty()) {
            throw new IllegalArgumentException("Expected an HTTPS Alibaba Cloud endpoint");
        }
        return url;
    }

    private static String requiredText(JsonNode node, String field) throws Failure {
        var value = node.path(field);
        if (!value.isTextual() || value.asText().isBlank()) {
            throw new Failure(FailureKind.PERMANENT);
        }
        return value.asText();
    }
}
