package com.example.server.service.media;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

public final class FiletransTranscriber {
    private static final int MAX_SUBMISSIONS = 3;
    private static final int MAX_UPLOAD_ATTEMPTS = 3;
    private static final Duration POLL_INTERVAL = Duration.ofSeconds(5);
    private static final Duration DEFAULT_UPLOAD_BUDGET = Duration.ofSeconds(120);

    public enum Status { SUCCEEDED, FAILED, TIMED_OUT, SUBMISSION_UNKNOWN }
    public enum TaskStatus { PENDING, RUNNING, SUCCEEDED, FAILED, UNKNOWN }
    public enum FailureKind { RETRYABLE, INPUT_DOWNLOAD_FAILED, PERMANENT, SUBMISSION_UNKNOWN }

    public record Result(Status status, List<TimedEvidenceChunker.Sentence> sentences) {}
    public record Progress(int submissions, Instant deadline, String taskId, Instant referenceExpiry,
                           boolean submissionInFlight, Instant retryAt, Status terminal, UploadProgress upload) {
        public Progress(int submissions, Instant deadline, String taskId, Instant referenceExpiry,
                        boolean submissionInFlight, Instant retryAt, Status terminal) {
            this(submissions, deadline, taskId, referenceExpiry, submissionInFlight, retryAt, terminal, null);
        }

        static Progress initial() {
            return new Progress(0, null, null, null, false, null, null);
        }

        private Progress withUpload(UploadProgress upload) {
            return new Progress(submissions, deadline, taskId, referenceExpiry, submissionInFlight, retryAt, terminal, upload);
        }
    }
    public record UploadProgress(Instant deadline, int attempts, Instant retryAt) {}
    public record TemporaryAudio(String url, Instant expiresAt) {}
    public record Task(TaskStatus status, String resultUrl, FailureKind failure) {}
    public record RawSentence(long startMs, long endMs, String text) {}

    public interface ProgressStore {
        Progress load();
        void save(Progress progress);
    }

    public interface Gateway {
        TemporaryAudio upload(Path audio, Duration timeout) throws Failure;
        String submit(TemporaryAudio audio, Duration timeout) throws Failure;
        Task query(String taskId, Duration timeout) throws Failure;
        List<RawSentence> download(String url, Duration timeout) throws Failure;
    }

    @FunctionalInterface
    interface Sleeper {
        void sleep(Duration delay) throws InterruptedException;
    }

    public static final class Failure extends IOException {
        private final FailureKind kind;
        private final Duration retryAfter;

        public Failure(FailureKind kind, Duration retryAfter) {
            super(kind.name());
            this.kind = kind;
            this.retryAfter = retryAfter;
        }

        public Failure(FailureKind kind) {
            this(kind, null);
        }
    }

    private final Gateway gateway;
    private final Duration budget;
    private final Duration uploadBudget;
    private final Clock clock;
    private final Sleeper sleeper;

    public FiletransTranscriber(Gateway gateway, Duration budget) {
        this(gateway, budget, DEFAULT_UPLOAD_BUDGET);
    }

    public FiletransTranscriber(Gateway gateway, Duration budget, Duration uploadBudget) {
        this(gateway, budget, uploadBudget, Clock.systemUTC(), Thread::sleep);
    }

    FiletransTranscriber(Gateway gateway, Duration budget, Clock clock, Sleeper sleeper) {
        this(gateway, budget, DEFAULT_UPLOAD_BUDGET, clock, sleeper);
    }

    FiletransTranscriber(Gateway gateway, Duration budget, Duration uploadBudget, Clock clock, Sleeper sleeper) {
        if (budget.isZero() || budget.isNegative()) {
            throw new IllegalArgumentException("Filetrans time budget must be positive");
        }
        if (!uploadBudget.isPositive()) {
            throw new IllegalArgumentException("Filetrans upload budget must be positive");
        }
        this.gateway = gateway;
        this.budget = budget;
        this.uploadBudget = uploadBudget;
        this.clock = clock;
        this.sleeper = sleeper;
    }

    public Result transcribe(FiletransAudioExtractor.Audio audio, ProgressStore store) throws InterruptedException {
        Progress progress = store.load();
        if (progress == null) {
            progress = Progress.initial();
        }
        while (true) {
            if (progress.terminal != null) {
                return new Result(progress.terminal, List.of());
            }
            if (expired(progress)) {
                return finish(store, progress, Status.TIMED_OUT);
            }
            if (progress.submissionInFlight) {
                return finish(store, progress, Status.SUBMISSION_UNKNOWN);
            }
            if (progress.retryAt != null) {
                pause(progress, Duration.between(clock.instant(), progress.retryAt));
                if (expired(progress)) {
                    return finish(store, progress, Status.TIMED_OUT);
                }
            }
            if (progress.taskId == null) {
                if (progress.submissions >= MAX_SUBMISSIONS) {
                    return finish(store, progress, Status.FAILED);
                }
                TemporaryAudio temporaryAudio;
                try {
                    temporaryAudio = upload(audio.path(), progress, store);
                } catch (Failure failure) {
                    return finish(store, progress, expired(progress) ? Status.TIMED_OUT : Status.FAILED);
                }
                if (expired(progress)) {
                    return finish(store, progress, Status.TIMED_OUT);
                }
                Instant deadline = progress.deadline == null ? clock.instant().plus(budget) : progress.deadline;
                progress = new Progress(progress.submissions + 1, deadline, null, temporaryAudio.expiresAt,
                        true, null, null);
                store.save(progress);
                try {
                    String taskId = gateway.submit(temporaryAudio, remaining(progress));
                    progress = new Progress(progress.submissions, deadline, taskId, temporaryAudio.expiresAt,
                            false, null, null);
                    store.save(progress);
                } catch (Failure failure) {
                    if (expired(progress)) {
                        return finish(store, progress, Status.TIMED_OUT);
                    }
                    if (failure.kind != FailureKind.RETRYABLE) {
                        return finish(store, progress, failure.kind == FailureKind.SUBMISSION_UNKNOWN
                                ? Status.SUBMISSION_UNKNOWN : Status.FAILED);
                    }
                    progress = queueRetry(store, progress, failure.retryAfter);
                }
                continue;
            }
            try {
                Task task = gateway.query(progress.taskId, remaining(progress));
                if (expired(progress)) {
                    return finish(store, progress, Status.TIMED_OUT);
                }
                switch (task.status) {
                    case PENDING, RUNNING -> pause(progress, POLL_INTERVAL);
                    case FAILED -> {
                        if (task.failure == FailureKind.RETRYABLE || task.failure == FailureKind.INPUT_DOWNLOAD_FAILED
                                && progress.referenceExpiry != null && !clock.instant().isBefore(progress.referenceExpiry)) {
                            progress = queueRetry(store, progress, null);
                        } else {
                            return finish(store, progress, Status.FAILED);
                        }
                    }
                    case UNKNOWN -> { return finish(store, progress, Status.FAILED); }
                    case SUCCEEDED -> {
                        var sentences = gateway.download(task.resultUrl, remaining(progress));
                        if (expired(progress)) {
                            return finish(store, progress, Status.TIMED_OUT);
                        }
                        return mapResult(store, progress, audio, sentences);
                    }
                }
            } catch (Failure failure) {
                if (failure.kind != FailureKind.RETRYABLE) {
                    return finish(store, progress, expired(progress) ? Status.TIMED_OUT : Status.FAILED);
                }
                pause(progress, failure.retryAfter == null ? POLL_INTERVAL : failure.retryAfter);
            }
        }
    }

    private TemporaryAudio upload(Path path, Progress progress, ProgressStore store) throws Failure, InterruptedException {
        UploadProgress upload = progress.upload;
        if (upload == null) {
            Instant deadline = clock.instant().plus(uploadBudget);
            if (progress.deadline != null && progress.deadline.isBefore(deadline)) {
                deadline = progress.deadline;
            }
            upload = new UploadProgress(deadline, 0, null);
        }
        while (upload.attempts < MAX_UPLOAD_ATTEMPTS) {
            if (upload.retryAt != null) {
                Duration delay = Duration.between(clock.instant(), upload.retryAt);
                if (delay.isPositive()) {
                    sleeper.sleep(delay);
                }
            }
            if (!clock.instant().isBefore(upload.deadline)) {
                break;
            }
            upload = new UploadProgress(upload.deadline, upload.attempts + 1, null);
            store.save(progress.withUpload(upload));
            Duration remaining = Duration.between(clock.instant(), upload.deadline);
            if (!remaining.isPositive()) {
                break;
            }
            try {
                var temporaryAudio = gateway.upload(path, remaining);
                if (clock.instant().isBefore(upload.deadline)) {
                    return temporaryAudio;
                }
                break;
            } catch (Failure failure) {
                Instant now = clock.instant();
                Duration remainingAfterFailure = Duration.between(now, upload.deadline);
                if (failure.kind != FailureKind.RETRYABLE || upload.attempts >= MAX_UPLOAD_ATTEMPTS
                        || !remainingAfterFailure.isPositive()) {
                    throw failure;
                }
                Duration delay = failure.retryAfter == null ? Duration.ofSeconds(upload.attempts) : failure.retryAfter;
                Instant retryAt = delay.compareTo(remainingAfterFailure) < 0 ? now.plus(delay) : upload.deadline;
                upload = new UploadProgress(upload.deadline, upload.attempts, retryAt);
                store.save(progress.withUpload(upload));
            }
        }
        throw new Failure(FailureKind.RETRYABLE);
    }

    private Result mapResult(ProgressStore store, Progress progress, FiletransAudioExtractor.Audio audio,
                             List<RawSentence> sentences) {
        List<TimedEvidenceChunker.Sentence> mapped = new ArrayList<>();
        for (RawSentence sentence : sentences) {
            long start = sentence.startMs + audio.mediaOffsetMs();
            long end = sentence.endMs + audio.mediaOffsetMs();
            if (sentence.startMs < 0 || sentence.endMs > audio.durationMs() || start < 0 || end <= start
                    || sentence.text == null || sentence.text.isBlank()) {
                return finish(store, progress, Status.FAILED);
            }
            mapped.add(new TimedEvidenceChunker.Sentence("asr-" + mapped.size(), start, end, sentence.text));
        }
        return new Result(Status.SUCCEEDED, List.copyOf(mapped));
    }

    private Progress queueRetry(ProgressStore store, Progress progress, Duration retryAfter) {
        Status terminal = progress.submissions >= MAX_SUBMISSIONS ? Status.FAILED : null;
        Duration delay = retryAfter == null ? Duration.ofSeconds(progress.submissions) : retryAfter;
        Duration remaining = remaining(progress);
        Instant retryAt = delay.compareTo(remaining) < 0 ? clock.instant().plus(delay) : progress.deadline;
        Progress next = new Progress(progress.submissions, progress.deadline, null, null, false,
                retryAt, terminal);
        store.save(next);
        return next;
    }

    private Result finish(ProgressStore store, Progress progress, Status status) {
        store.save(new Progress(progress.submissions, progress.deadline, progress.taskId, progress.referenceExpiry,
                false, null, status));
        return new Result(status, List.of());
    }

    private boolean expired(Progress progress) {
        return progress.deadline != null && !clock.instant().isBefore(progress.deadline);
    }

    private Duration remaining(Progress progress) {
        if (progress.deadline == null) {
            return budget;
        }
        Duration remaining = Duration.between(clock.instant(), progress.deadline);
        return remaining.compareTo(Duration.ofMillis(1)) < 0 ? Duration.ofMillis(1) : remaining;
    }

    private void pause(Progress progress, Duration delay) throws InterruptedException {
        if (delay.isPositive()) {
            Duration remaining = remaining(progress);
            sleeper.sleep(delay.compareTo(remaining) < 0 ? delay : remaining);
        }
    }
}
