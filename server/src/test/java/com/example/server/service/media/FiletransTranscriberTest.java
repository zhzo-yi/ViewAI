package com.example.server.service.media;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import static com.example.server.service.media.FiletransTranscriber.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class FiletransTranscriberTest {
    private final Gateway gateway = mock(Gateway.class);
    private final TestClock clock = new TestClock();
    private final Store store = new Store();
    private final Duration window = Duration.ofMinutes(5);
    private final FiletransAudioExtractor.Audio audio = new FiletransAudioExtractor.Audio(Path.of("audio.wav"), 1_936, 3_000);

    @Test
    void retriesAtMostTwiceAndMapsWholeSentencesToPlaybackTime() throws Exception {
        uploadSucceeds();
        when(gateway.submit(any(), any())).thenThrow(new Failure(FailureKind.RETRYABLE))
                .thenThrow(new Failure(FailureKind.RETRYABLE)).thenReturn("third");
        when(gateway.query(anyString(), any())).thenReturn(new Task(TaskStatus.SUCCEEDED, "result", null));
        when(gateway.download(anyString(), any())).thenReturn(List.of(new RawSentence(300, 600, "一句。也是同一段。")));

        var result = service().transcribe(audio, store);

        assertEquals(Status.SUCCEEDED, result.status());
        assertEquals(List.of(new TimedEvidenceChunker.Sentence("asr-0", 2_236, 2_536, "一句。也是同一段。")), result.sentences());
        assertEquals(3, store.progress.submissions());
        assertEquals(clock.initial.plusSeconds(3), clock.instant());
    }

    @Test
    void stopsAtThreeSubmissionsAndASeparateAnalysisReceivesItsOwnBudget() throws Exception {
        uploadSucceeds();
        when(gateway.submit(any(), any())).thenThrow(new Failure(FailureKind.RETRYABLE));

        assertEquals(Status.FAILED, service().transcribe(audio, store).status());
        assertEquals(Status.FAILED, service().transcribe(audio, store).status());
        verify(gateway, times(3)).submit(any(), any());
        assertEquals(Status.FAILED, service().transcribe(audio, new Store()).status());
        verify(gateway, times(6)).submit(any(), any());
    }

    @Test
    void resumesExistingTaskAfterQueryFailureAndKeepsTheOriginalDeadline() throws Exception {
        Instant deadline = clock.instant().plusSeconds(8);
        store.progress = new Progress(2, deadline, "existing", null, false, null, null);
        when(gateway.query(eq("existing"), any())).thenThrow(new Failure(FailureKind.RETRYABLE))
                .thenReturn(new Task(TaskStatus.RUNNING, null, null));

        assertEquals(Status.TIMED_OUT, service().transcribe(audio, store).status());
        verify(gateway, times(2)).query(eq("existing"), any());
        verify(gateway, never()).submit(any(), any());
        assertEquals(2, store.progress.submissions());
        assertEquals(deadline, clock.instant());
    }

    @Test
    void doesNotResubmitWhenTheSubmissionResultIsUnknown() throws Exception {
        uploadSucceeds();
        when(gateway.submit(any(), any())).thenThrow(new Failure(FailureKind.SUBMISSION_UNKNOWN));

        assertEquals(Status.SUBMISSION_UNKNOWN, service().transcribe(audio, store).status());
        assertEquals(Status.SUBMISSION_UNKNOWN, service().transcribe(audio, store).status());
        verify(gateway).submit(any(), any());
        assertFalse(store.progress.submissionInFlight());
    }

    @Test
    void acceptsAnEmptySuccessfulTranscriptAndDoesNotRetryPermanentErrors() throws Exception {
        uploadSucceeds();
        when(gateway.submit(any(), any())).thenReturn("empty").thenThrow(new Failure(FailureKind.PERMANENT));
        when(gateway.query(anyString(), any())).thenReturn(new Task(TaskStatus.SUCCEEDED, "result", null));
        when(gateway.download(anyString(), any())).thenReturn(List.of());

        assertEquals(new Result(Status.SUCCEEDED, List.of()), service().transcribe(audio, store));
        assertEquals(Status.FAILED, service().transcribe(audio, new Store()).status());
        verify(gateway, times(2)).submit(any(), any());
    }

    @Test
    void respectsRetryAfterWithinTheTotalDeadline() throws Exception {
        uploadSucceeds();
        when(gateway.submit(any(), any())).thenThrow(new Failure(FailureKind.RETRYABLE, Duration.ofMinutes(10)));

        assertEquals(Status.TIMED_OUT, service().transcribe(audio, store).status());
        assertEquals(clock.initial.plus(window), clock.instant());
        verify(gateway).submit(any(), any());
    }

    @Test
    void retriesTemporaryUploadBeforeCountingTheFirstTranscriptionSubmission() throws Exception {
        when(gateway.upload(any(), any())).thenThrow(new Failure(FailureKind.RETRYABLE))
                .thenReturn(new TemporaryAudio("oss://sample", clock.instant().plusSeconds(60)));
        when(gateway.submit(any(), any())).thenReturn("one");
        when(gateway.query(anyString(), any())).thenReturn(new Task(TaskStatus.SUCCEEDED, "result", null));
        when(gateway.download(anyString(), any())).thenReturn(List.of());

        assertEquals(Status.SUCCEEDED, service().transcribe(audio, store).status());
        assertEquals(1, store.progress.submissions());
        assertEquals(clock.initial.plusSeconds(1).plus(window), store.progress.deadline());
        var calls = inOrder(gateway);
        calls.verify(gateway).upload(audio.path(), Duration.ofSeconds(120));
        calls.verify(gateway).upload(audio.path(), Duration.ofSeconds(119));
        calls.verify(gateway).submit(any(), eq(window));
    }

    @Test
    void uploadAttemptsAndBackoffUseOneBudgetAndNeverSubmitAfterItExpires() throws Exception {
        when(gateway.upload(any(), any())).thenAnswer(invocation -> {
            assertEquals(Duration.ofSeconds(120), invocation.getArgument(1));
            clock.now = clock.now.plusSeconds(70);
            throw new Failure(FailureKind.RETRYABLE, Duration.ofSeconds(10));
        }).thenAnswer(invocation -> {
            assertEquals(Duration.ofSeconds(40), invocation.getArgument(1));
            clock.now = clock.now.plusSeconds(40);
            throw new Failure(FailureKind.RETRYABLE);
        });

        assertEquals(Status.FAILED, service().transcribe(audio, store).status());
        assertEquals(clock.initial.plusSeconds(120), clock.instant());
        assertEquals(0, store.progress.submissions());
        verify(gateway, times(2)).upload(any(), any());
        verify(gateway, never()).submit(any(), any());
    }

    @Test
    void resumesTheUploadBudgetAfterInterruptionDuringBackoff() throws Exception {
        when(gateway.upload(audio.path(), Duration.ofSeconds(120))).thenAnswer(invocation -> {
            clock.now = clock.now.plusSeconds(90);
            throw new Failure(FailureKind.RETRYABLE, Duration.ofSeconds(20));
        });
        var interrupted = new FiletransTranscriber(gateway, window, clock, delay -> {
            throw new InterruptedException();
        });
        assertThrows(InterruptedException.class, () -> interrupted.transcribe(audio, store));
        var mapper = new ObjectMapper().findAndRegisterModules();
        store.progress = mapper.readValue(mapper.writeValueAsString(store.progress), Progress.class);
        when(gateway.upload(audio.path(), Duration.ofSeconds(10)))
                .thenThrow(new Failure(FailureKind.RETRYABLE, Duration.ofSeconds(30)));

        assertEquals(Status.FAILED, service().transcribe(audio, store).status());
        assertEquals(clock.initial.plusSeconds(120), clock.instant());
        verify(gateway, times(2)).upload(any(), any());
        verify(gateway, never()).submit(any(), any());
    }

    @Test
    void resumesLegacyCheckpointsAndUsesTheConfiguredUploadBudget() throws Exception {
        var mapper = new ObjectMapper().findAndRegisterModules();
        store.progress = mapper.readValue("""
                {"submissions":0,"deadline":null,"taskId":null,"referenceExpiry":null,
                 "submissionInFlight":false,"retryAt":null,"terminal":null}
                """, Progress.class);
        when(gateway.upload(any(), any())).thenThrow(new Failure(FailureKind.RETRYABLE));
        var configured = new FiletransTranscriber(gateway, window, Duration.ofSeconds(45),
                clock, delay -> clock.now = clock.now.plus(delay));

        assertEquals(Status.FAILED, configured.transcribe(audio, store).status());
        var calls = inOrder(gateway);
        calls.verify(gateway).upload(audio.path(), Duration.ofSeconds(45));
        calls.verify(gateway).upload(audio.path(), Duration.ofSeconds(44));
        calls.verify(gateway).upload(audio.path(), Duration.ofSeconds(42));
        calls.verifyNoMoreInteractions();
    }

    @Test
    void reuploadIsBoundedByTheRemainingTranscriptionTime() throws Exception {
        Instant deadline = clock.instant().plusSeconds(15);
        store.progress = new Progress(1, deadline, null, null, false, null, null);
        when(gateway.upload(audio.path(), Duration.ofSeconds(15)))
                .thenThrow(new Failure(FailureKind.RETRYABLE, Duration.ofSeconds(20)));

        assertEquals(Status.TIMED_OUT, service().transcribe(audio, store).status());
        assertEquals(deadline, clock.instant());
        verify(gateway).upload(audio.path(), Duration.ofSeconds(15));
        verify(gateway, never()).submit(any(), any());
    }

    @Test
    void refreshesAnExpiredInputAndStopsForAnInputThatIsStillValid() throws Exception {
        uploadSucceeds();
        when(gateway.submit(any(), any())).thenReturn("fresh");
        when(gateway.query(eq("old"), any()))
                .thenReturn(new Task(TaskStatus.FAILED, null, FailureKind.INPUT_DOWNLOAD_FAILED));
        when(gateway.query(eq("fresh"), any())).thenReturn(new Task(TaskStatus.SUCCEEDED, "result", null));
        when(gateway.download(anyString(), any())).thenReturn(List.of());
        store.progress = new Progress(1, clock.instant().plus(window), "old", clock.instant(), false, null, null);

        assertEquals(Status.SUCCEEDED, service().transcribe(audio, store).status());
        assertEquals(2, store.progress.submissions());
        var current = new Store();
        current.progress = new Progress(1, clock.instant().plus(window), "old", clock.instant().plusSeconds(60),
                false, null, null);
        assertEquals(Status.FAILED, service().transcribe(audio, current).status());
        verify(gateway).submit(any(), any());
    }

    private void uploadSucceeds() throws Failure {
        when(gateway.upload(any(), any())).thenReturn(new TemporaryAudio("oss://sample", clock.instant().plusSeconds(60)));
    }

    private FiletransTranscriber service() {
        return new FiletransTranscriber(gateway, window, clock, delay -> clock.now = clock.now.plus(delay));
    }

    private static final class Store implements ProgressStore {
        private Progress progress;
        public Progress load() { return progress; }
        public void save(Progress progress) { this.progress = progress; }
    }

    private static final class TestClock extends Clock {
        private final Instant initial = Instant.parse("2026-11-21T00:00:00Z");
        private Instant now = initial;
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        public Instant instant() { return now; }
    }
}
