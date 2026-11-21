package com.example.server.service;

/** Applies the model-result policy to the current synchronous analysis or follow-up. */
public final class ModelCompletionPolicy {
    private static final ThreadLocal<Boolean> REQUIRED = new ThreadLocal<>();

    private ModelCompletionPolicy() {
    }

    public static Scope open(boolean required) {
        Boolean previous = REQUIRED.get();
        REQUIRED.set(required);
        return () -> {
            if (previous == null) REQUIRED.remove();
            else REQUIRED.set(previous);
        };
    }

    public static boolean isRequired() {
        return Boolean.TRUE.equals(REQUIRED.get());
    }

    public static IncompleteResponseException findFailure(Throwable error) {
        for (int depth = 0; error != null && depth < 8; depth++) {
            if (error instanceof IncompleteResponseException failure) return failure;
            if (error.getCause() == error) break;
            error = error.getCause();
        }
        return null;
    }

    public static void propagateFailure(Throwable error) {
        IncompleteResponseException failure = findFailure(error);
        if (failure != null) throw failure;
    }

    @FunctionalInterface
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }

    public static final class IncompleteResponseException extends IllegalStateException {
        private final boolean retryable;

        public IncompleteResponseException(boolean retryable) {
            super(retryable ? "模型资源不足，未完成生成" : "模型已中止生成");
            this.retryable = retryable;
        }

        public boolean retryable() {
            return retryable;
        }
    }
}
