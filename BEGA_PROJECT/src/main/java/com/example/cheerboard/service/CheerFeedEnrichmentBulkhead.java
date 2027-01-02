package com.example.cheerboard.service;

import lombok.extern.slf4j.Slf4j;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * 피드 보강 작업의 동시성 제한, 타임아웃, 결과 메트릭을 담당한다.
 * 설정값은 호출할 때마다 다시 읽는다.
 */
@Slf4j
final class CheerFeedEnrichmentBulkhead {

    private final CheerMonitoringMetricsService metricsService;
    private final IntSupplier maxConcurrency;
    private final LongSupplier permitWaitTimeoutMs;
    private final LongSupplier taskTimeoutMs;

    private ExecutorService feedEnrichmentExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private volatile Semaphore feedEnrichmentBulkhead;
    private volatile int feedEnrichmentBulkheadPermits;

    CheerFeedEnrichmentBulkhead(
            CheerMonitoringMetricsService metricsService,
            int initialPermits,
            IntSupplier maxConcurrency,
            LongSupplier permitWaitTimeoutMs,
            LongSupplier taskTimeoutMs) {
        this.metricsService = metricsService;
        this.feedEnrichmentBulkhead = new Semaphore(initialPermits);
        this.feedEnrichmentBulkheadPermits = initialPermits;
        this.maxConcurrency = maxConcurrency;
        this.permitWaitTimeoutMs = permitWaitTimeoutMs;
        this.taskTimeoutMs = taskTimeoutMs;
    }

    void setExecutor(ExecutorService executor) {
        this.feedEnrichmentExecutor = executor;
    }

    void shutdown() {
        feedEnrichmentExecutor.shutdownNow();
    }

    <T> CompletableFuture<T> supplyAsync(Supplier<T> supplier, T fallback) {
        CompletableFuture<T> taskResult = new CompletableFuture<>();
        Future<?> submittedTask = submitEnrichmentTask(taskResult, supplier);
        CompletableFuture<T> timedResult = taskResult.orTimeout(
                normalizedFeedEnrichmentTaskTimeoutMs(),
                TimeUnit.MILLISECONDS);

        timedResult.whenComplete((value, exception) -> {
            if (submittedTask != null
                    && exception != null
                    && unwrapAsyncException(exception) instanceof TimeoutException) {
                submittedTask.cancel(true);
            }
        });

        return timedResult.handle((value, exception) -> {
            if (exception == null) {
                metricsService.recordFeedEnrichment("success");
                return value;
            }

            Throwable cause = unwrapAsyncException(exception);
            String result = cause instanceof TimeoutException
                    ? "timeout"
                    : cause instanceof FeedEnrichmentBusyException ? "busy" : "failure";
            metricsService.recordFeedEnrichment(result);
            log.debug("Cheer feed enrichment returned fallback: {}", cause.toString());
            if (cause instanceof FeedEnrichmentDegradedException degradedException) {
                return degradedException.fallbackValue();
            }
            return fallback;
        });
    }

    private <T> Future<?> submitEnrichmentTask(CompletableFuture<T> taskResult, Supplier<T> supplier) {
        try {
            return feedEnrichmentExecutor.submit(() -> {
                try {
                    taskResult.complete(runWithEnrichmentPermit(supplier));
                } catch (Throwable exception) {
                    taskResult.completeExceptionally(exception);
                }
            });
        } catch (RejectedExecutionException exception) {
            taskResult.completeExceptionally(new FeedEnrichmentBusyException("Cheer feed enrichment executor is busy"));
            return null;
        }
    }

    private <T> T runWithEnrichmentPermit(Supplier<T> supplier) {
        Semaphore bulkhead = currentFeedEnrichmentBulkhead();
        boolean acquired = false;
        try {
            acquired = bulkhead.tryAcquire(
                    normalizedFeedEnrichmentPermitWaitTimeoutMs(),
                    TimeUnit.MILLISECONDS);
            if (!acquired) {
                throw new FeedEnrichmentBusyException("Cheer feed enrichment bulkhead is busy");
            }
            return supplier.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for cheer feed enrichment permit", e);
        } finally {
            if (acquired) {
                bulkhead.release();
            }
        }
    }

    private Throwable unwrapAsyncException(Throwable exception) {
        Throwable current = exception;
        while (current instanceof CompletionException && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private static final class FeedEnrichmentBusyException extends RuntimeException {
        private FeedEnrichmentBusyException(String message) {
            super(message);
        }
    }

    static final class FeedEnrichmentDegradedException extends RuntimeException {
        private final Object fallbackValue;

        FeedEnrichmentDegradedException(Object fallbackValue, Throwable cause) {
            super("Cheer feed enrichment completed with a degraded fallback", cause);
            this.fallbackValue = fallbackValue;
        }

        @SuppressWarnings("unchecked")
        private <T> T fallbackValue() {
            return (T) fallbackValue;
        }
    }

    private Semaphore currentFeedEnrichmentBulkhead() {
        int permits = normalizedFeedEnrichmentMaxConcurrency();
        Semaphore localBulkhead = feedEnrichmentBulkhead;
        if (feedEnrichmentBulkheadPermits == permits) {
            return localBulkhead;
        }

        synchronized (this) {
            if (feedEnrichmentBulkheadPermits != permits) {
                feedEnrichmentBulkhead = new Semaphore(permits);
                feedEnrichmentBulkheadPermits = permits;
            }
            return feedEnrichmentBulkhead;
        }
    }

    private int normalizedFeedEnrichmentMaxConcurrency() {
        return Math.max(1, maxConcurrency.getAsInt());
    }

    private long normalizedFeedEnrichmentPermitWaitTimeoutMs() {
        return Math.max(1L, permitWaitTimeoutMs.getAsLong());
    }

    private long normalizedFeedEnrichmentTaskTimeoutMs() {
        return Math.max(1L, taskTimeoutMs.getAsLong());
    }

    double activePermits() {
        Semaphore bulkhead = currentFeedEnrichmentBulkhead();
        return Math.max(0, normalizedFeedEnrichmentMaxConcurrency() - bulkhead.availablePermits());
    }

    double limit() {
        return normalizedFeedEnrichmentMaxConcurrency();
    }
}
