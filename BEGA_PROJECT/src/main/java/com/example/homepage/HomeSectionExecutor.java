package com.example.homepage;

import com.example.kbo.validation.ManualBaseballDataRequiredException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.transaction.CannotCreateTransactionException;

import java.sql.SQLException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

@Slf4j
class HomeSectionExecutor {

    private static final Duration DEFAULT_SECTION_TIMEOUT = Duration.ofMillis(2500);
    private static final String SECTION_LEAGUE_START_DATES = "leagueStartDates";

    @FunctionalInterface
    interface ManualDataRequiredHandler {
        <T> HomePageFacadeService.SectionResult<T> handle(
                LocalDate date,
                HomePageFacadeService.SectionTask<T> task,
                T fallbackValue,
                long elapsedMs,
                ManualBaseballDataRequiredException exception);
    }

    private final Duration widgetsSectionTimeout;
    private final MeterRegistry meterRegistry;
    private final IntSupplier sectionMaxConcurrencySupplier;
    private final ManualDataRequiredHandler manualDataRequiredHandler;
    private volatile Semaphore sectionBulkhead =
            new Semaphore(HomePageFacadeService.DEFAULT_SECTION_MAX_CONCURRENCY);
    private volatile int sectionBulkheadPermits =
            HomePageFacadeService.DEFAULT_SECTION_MAX_CONCURRENCY;

    HomeSectionExecutor(
            Duration widgetsSectionTimeout,
            MeterRegistry meterRegistry,
            IntSupplier sectionMaxConcurrencySupplier,
            ManualDataRequiredHandler manualDataRequiredHandler) {
        this.widgetsSectionTimeout = widgetsSectionTimeout;
        this.meterRegistry = meterRegistry;
        this.sectionMaxConcurrencySupplier = sectionMaxConcurrencySupplier;
        this.manualDataRequiredHandler = manualDataRequiredHandler;
        registerSectionBulkheadMetrics();
    }

    <T> HomePageFacadeService.SectionTask<T> submitSection(ExecutorService executor, String name, Supplier<T> supplier) {
        long startedAtNanos = System.nanoTime();
        AtomicBoolean executionStarted = new AtomicBoolean();
        AtomicLong executionStartedAtNanos = new AtomicLong();
        AtomicLong completedAtNanos = new AtomicLong();
        AtomicReference<HomePageFacadeService.SectionCompletion<T>> completion = new AtomicReference<>();
        CountDownLatch executionStartedSignal = new CountDownLatch(1);
        Future<T> future = executor.submit(() -> {
            try {
                return runWithSectionPermit(() -> {
                    executionStartedAtNanos.set(System.nanoTime());
                    executionStarted.set(true);
                    executionStartedSignal.countDown();
                    T value = supplier.get();
                    long completedAt = System.nanoTime();
                    completion.set(new HomePageFacadeService.SectionCompletion<>(value, completedAt));
                    completedAtNanos.set(completedAt);
                    return value;
                });
            } finally {
                if (completion.get() == null) {
                    completedAtNanos.set(System.nanoTime());
                }
                executionStartedSignal.countDown();
            }
        });
        return new HomePageFacadeService.SectionTask<>(
                name,
                future,
                startedAtNanos,
                executionStarted,
                executionStartedAtNanos,
                completedAtNanos,
                executionStartedSignal,
                completion);
    }

    void cancelSections(HomePageFacadeService.SectionTask<?>... tasks) {
        for (HomePageFacadeService.SectionTask<?> task : tasks) {
            if (!task.future().isDone()) {
                task.future().cancel(true);
            }
        }
    }

    void rethrowRequiredDataOrDatabaseFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ManualBaseballDataRequiredException manualDataRequired) {
                throw manualDataRequired;
            }
            if (cause instanceof DataAccessException dataAccessException) {
                throw dataAccessException;
            }
            if (cause instanceof CannotCreateTransactionException transactionException) {
                throw transactionException;
            }
            if (cause instanceof SQLTransientException || cause instanceof SQLRecoverableException) {
                throw new TransientDataAccessResourceException("Home database read temporarily unavailable", cause);
            }
            if (cause instanceof SQLException) {
                throw new IllegalStateException("Home database read failed", cause);
            }
        }
    }

    HomePageFacadeService.SectionResult<LeagueStartDatesDto> awaitLeagueStartDates(
            LocalDate date,
            HomePageFacadeService.SectionTask<LeagueStartDatesDto> task,
            Duration timeout,
            long requestStartedAtNanos,
            long requestTimeoutNanos) {
        HomePageFacadeService.SectionResult<LeagueStartDatesDto> result = awaitSection(
                date, task, null, timeout, requestStartedAtNanos, requestTimeoutNanos);
        if (result.value() == null) {
            throw new TransientDataAccessResourceException("Required home league start dates unavailable");
        }
        return result;
    }

    <T> T runWithSectionPermit(Supplier<T> supplier) {
        Semaphore bulkhead = currentSectionBulkhead();
        boolean acquired = false;
        try {
            bulkhead.acquire();
            acquired = true;
            return supplier.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for home section permit", e);
        } finally {
            if (acquired) {
                bulkhead.release();
            }
        }
    }

    private Semaphore currentSectionBulkhead() {
        int permits = normalizedSectionMaxConcurrency();
        Semaphore localBulkhead = sectionBulkhead;
        if (sectionBulkheadPermits == permits) {
            return localBulkhead;
        }

        synchronized (this) {
            if (sectionBulkheadPermits != permits) {
                sectionBulkhead = new Semaphore(permits);
                sectionBulkheadPermits = permits;
            }
            return sectionBulkhead;
        }
    }

    private int normalizedSectionMaxConcurrency() {
        return Math.max(1, sectionMaxConcurrencySupplier.getAsInt());
    }

    void registerSectionBulkheadMetrics() {
        Gauge.builder(
                        "home_section_bulkhead_active",
                        this,
                        HomeSectionExecutor::activeSectionBulkheadPermits)
                .description("Active home bootstrap/widgets section bulkhead permits")
                .tag("bulkhead", "home_sections")
                .register(meterRegistry);
        Gauge.builder(
                        "home_section_bulkhead_limit",
                        this,
                        HomeSectionExecutor::sectionBulkheadLimit)
                .description("Configured home bootstrap/widgets section bulkhead permits")
                .tag("bulkhead", "home_sections")
                .register(meterRegistry);
    }

    private double activeSectionBulkheadPermits() {
        Semaphore bulkhead = currentSectionBulkhead();
        return Math.max(0, normalizedSectionMaxConcurrency() - bulkhead.availablePermits());
    }

    private double sectionBulkheadLimit() {
        return normalizedSectionMaxConcurrency();
    }

    <T> HomePageFacadeService.SectionResult<T> awaitSection(
            LocalDate date,
            HomePageFacadeService.SectionTask<T> task,
            T fallbackValue,
            Duration sectionTimeout,
            long requestStartedAtNanos,
            long requestTimeoutNanos) {
        if (task.future().isCancelled()) {
            return timeoutBootstrapSection(date, task, fallbackValue, sectionTimeout);
        }
        if (task.future().isDone() || task.completion().get() != null) {
            return getCompletedBootstrapSection(
                    date, task, fallbackValue, sectionTimeout, requestStartedAtNanos, requestTimeoutNanos);
        }

        long requestRemainingNanos = remainingRequestNanos(requestStartedAtNanos, requestTimeoutNanos);
        if (requestRemainingNanos <= 0) {
            return task.completion().get() != null
                    ? getCompletedBootstrapSection(
                            date, task, fallbackValue, sectionTimeout, requestStartedAtNanos, requestTimeoutNanos)
                    : timeoutBootstrapSection(date, task, fallbackValue, sectionTimeout);
        }

        if (!task.executionStarted().get()) {
            try {
                if (!task.executionStartedSignal().await(requestRemainingNanos, TimeUnit.NANOSECONDS)) {
                    return timeoutBootstrapSection(date, task, fallbackValue, sectionTimeout);
                }
            } catch (InterruptedException ex) {
                return interruptedBootstrapSection(date, task, fallbackValue);
            }
        }

        if (task.future().isCancelled()) {
            return timeoutBootstrapSection(date, task, fallbackValue, sectionTimeout);
        }
        if (!task.executionStarted().get()) {
            return task.future().isDone() || task.completion().get() != null
                    ? getCompletedBootstrapSection(
                            date, task, fallbackValue, sectionTimeout, requestStartedAtNanos, requestTimeoutNanos)
                    : timeoutBootstrapSection(date, task, fallbackValue, sectionTimeout);
        }

        long sectionRemainingNanos = durationNanos(sectionTimeout)
                - elapsedNanos(task.executionStartedAtNanos().get());
        requestRemainingNanos = remainingRequestNanos(requestStartedAtNanos, requestTimeoutNanos);
        long remainingTimeoutNanos = Math.min(sectionRemainingNanos, requestRemainingNanos);
        if (remainingTimeoutNanos <= 0) {
            return task.future().isDone() || task.completion().get() != null
                    ? getCompletedBootstrapSection(
                            date, task, fallbackValue, sectionTimeout, requestStartedAtNanos, requestTimeoutNanos)
                    : timeoutBootstrapSection(date, task, fallbackValue, sectionTimeout);
        }

        try {
            T value = task.future().get(remainingTimeoutNanos, TimeUnit.NANOSECONDS);
            if (!completedWithinDeadline(task, sectionTimeout, requestStartedAtNanos, requestTimeoutNanos)) {
                return timeoutBootstrapSection(date, task, fallbackValue, sectionTimeout);
            }
            return successfulBootstrapSection(date, task, value, sectionTimeout);
        } catch (TimeoutException ex) {
            return task.future().isDone() || task.completion().get() != null
                    ? getCompletedBootstrapSection(
                            date, task, fallbackValue, sectionTimeout, requestStartedAtNanos, requestTimeoutNanos)
                    : timeoutBootstrapSection(date, task, fallbackValue, sectionTimeout);
        } catch (InterruptedException ex) {
            return interruptedBootstrapSection(date, task, fallbackValue);
        } catch (ExecutionException ex) {
            return failedBootstrapSection(date, task, fallbackValue, ex);
        } catch (CancellationException ex) {
            return timeoutBootstrapSection(date, task, fallbackValue, sectionTimeout);
        }
    }

    private boolean completedWithinDeadline(
            HomePageFacadeService.SectionTask<?> task,
            Duration sectionTimeout,
            long requestStartedAtNanos,
            long requestTimeoutNanos) {
        if (task.future().isCancelled() || !task.executionStarted().get()) {
            return false;
        }
        HomePageFacadeService.SectionCompletion<?> completion = task.completion().get();
        if (completion == null && !task.future().isDone()) {
            return false;
        }
        long completedAtNanos = completion == null
                ? task.completedAtNanos().get()
                : completion.completedAtNanos();
        long elapsedExecutionNanos = completedAtNanos - task.executionStartedAtNanos().get();
        long elapsedRequestNanos = completedAtNanos - requestStartedAtNanos;
        return elapsedExecutionNanos >= 0
                && elapsedExecutionNanos <= durationNanos(sectionTimeout)
                && elapsedRequestNanos >= 0
                && elapsedRequestNanos <= requestTimeoutNanos;
    }

    private <T> HomePageFacadeService.SectionResult<T> timeoutBootstrapSection(
            LocalDate date,
            HomePageFacadeService.SectionTask<T> task,
            T fallbackValue,
            Duration sectionTimeout) {
        long elapsedNanos = sectionElapsedNanos(task);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(elapsedNanos);
        recordSectionDuration(task.name(), "timeout", elapsedNanos);
        log.warn(
                "event=home_bootstrap_section_timed_out date={} section={} elapsedMs={} timeoutMs={}",
                date,
                task.name(),
                elapsedMs,
                sectionTimeout.toMillis());
        if (!task.future().isDone()) {
            task.future().cancel(true);
        }
        return new HomePageFacadeService.SectionResult<>(task.name(), fallbackValue, true, true, elapsedMs, null);
    }

    private <T> HomePageFacadeService.SectionResult<T> getCompletedBootstrapSection(
            LocalDate date,
            HomePageFacadeService.SectionTask<T> task,
            T fallbackValue,
            Duration sectionTimeout,
            long requestStartedAtNanos,
            long requestTimeoutNanos) {
        HomePageFacadeService.SectionCompletion<T> completion = task.completion().get();
        if (completion != null) {
            if (!completedWithinDeadline(task, sectionTimeout, requestStartedAtNanos, requestTimeoutNanos)) {
                return timeoutBootstrapSection(date, task, fallbackValue, sectionTimeout);
            }
            return successfulBootstrapSection(date, task, completion.value(), sectionTimeout);
        }
        if (!task.future().isDone()) {
            return timeoutBootstrapSection(date, task, fallbackValue, sectionTimeout);
        }
        try {
            T value = task.future().get();
            if (!completedWithinDeadline(task, sectionTimeout, requestStartedAtNanos, requestTimeoutNanos)) {
                return timeoutBootstrapSection(date, task, fallbackValue, sectionTimeout);
            }
            return successfulBootstrapSection(date, task, value, sectionTimeout);
        } catch (InterruptedException ex) {
            return interruptedBootstrapSection(date, task, fallbackValue);
        } catch (ExecutionException ex) {
            return failedBootstrapSection(date, task, fallbackValue, ex);
        } catch (CancellationException ex) {
            return timeoutBootstrapSection(date, task, fallbackValue, sectionTimeout);
        }
    }

    private <T> HomePageFacadeService.SectionResult<T> successfulBootstrapSection(
            LocalDate date,
            HomePageFacadeService.SectionTask<T> task,
            T value,
            Duration sectionTimeout) {
        long elapsedNanos = sectionElapsedNanos(task);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(elapsedNanos);
        recordSectionDuration(task.name(), "success", elapsedNanos);
        log.info(
                "event=home_bootstrap_section_completed date={} section={} elapsedMs={} timeoutMs={}",
                date,
                task.name(),
                elapsedMs,
                sectionTimeout.toMillis());
        return new HomePageFacadeService.SectionResult<>(task.name(), value, false, false, elapsedMs, null);
    }

    private <T> HomePageFacadeService.SectionResult<T> interruptedBootstrapSection(
            LocalDate date,
            HomePageFacadeService.SectionTask<T> task,
            T fallbackValue) {
        Thread.currentThread().interrupt();
        long elapsedNanos = sectionElapsedNanos(task);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(elapsedNanos);
        recordSectionDuration(task.name(), "interrupted", elapsedNanos);
        log.warn(
                "event=home_bootstrap_section_interrupted date={} section={} elapsedMs={}",
                date,
                task.name(),
                elapsedMs);
        return new HomePageFacadeService.SectionResult<>(task.name(), fallbackValue, false, true, elapsedMs, null);
    }

    private <T> HomePageFacadeService.SectionResult<T> failedBootstrapSection(
            LocalDate date,
            HomePageFacadeService.SectionTask<T> task,
            T fallbackValue,
            ExecutionException exception) {
        long elapsedNanos = sectionElapsedNanos(task);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(elapsedNanos);
        Throwable cause = exception.getCause();
        if (cause instanceof ManualBaseballDataRequiredException manualDataRequiredException) {
            return manualDataRequiredHandler.handle(
                    date,
                    task,
                    fallbackValue,
                    elapsedMs,
                    manualDataRequiredException);
        }
        recordSectionDuration(task.name(), "failed", elapsedNanos);
        log.warn(
                "event=home_bootstrap_section_failed date={} section={} elapsedMs={} cause={}",
                date,
                task.name(),
                elapsedMs,
                cause == null ? exception.getMessage() : cause.getMessage());
        rethrowRequiredDataOrDatabaseFailure(cause);
        if (SECTION_LEAGUE_START_DATES.equals(task.name())) {
            throw new IllegalStateException("Required home league start dates failed", cause);
        }
        return new HomePageFacadeService.SectionResult<>(task.name(), fallbackValue, false, true, elapsedMs, null);
    }

    long sectionElapsedNanos(HomePageFacadeService.SectionTask<?> task) {
        long startedAtNanos = task.executionStarted().get()
                ? task.executionStartedAtNanos().get()
                : task.submittedAtNanos();
        return elapsedNanos(startedAtNanos);
    }

    private long remainingRequestNanos(long requestStartedAtNanos, long requestTimeoutNanos) {
        long elapsedRequestNanos = elapsedNanos(requestStartedAtNanos);
        return Math.max(0, requestTimeoutNanos - elapsedRequestNanos);
    }

    private long durationNanos(Duration duration) {
        try {
            return duration.toNanos();
        } catch (ArithmeticException exception) {
            return Long.MAX_VALUE;
        }
    }

    long scaledTimeoutNanos(Duration timeout, int sectionCount) {
        long timeoutNanos = durationNanos(timeout);
        return timeoutNanos > Long.MAX_VALUE / sectionCount
                ? Long.MAX_VALUE
                : timeoutNanos * sectionCount;
    }

    long elapsedMillis(long startedAtNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos);
    }

    Duration normalizeSectionTimeout(Duration timeout) {
        return timeout == null || timeout.isZero() || timeout.isNegative()
                ? DEFAULT_SECTION_TIMEOUT
                : timeout;
    }

    private long elapsedNanos(long startedAtNanos) {
        return System.nanoTime() - startedAtNanos;
    }

    void recordSectionDuration(String section, String result, long durationNanos) {
        if (durationNanos < 0) {
            return;
        }

        recordSectionEvent("home_bootstrap_section_events_total", "Home bootstrap section events", section, result);
        Timer.builder("home_bootstrap_section_duration_seconds")
                .description("Home bootstrap section duration")
                .publishPercentileHistogram()
                .tags(
                        "section", normalizeMetricTag(section),
                        "result", normalizeMetricTag(result))
                .register(meterRegistry)
                .record(durationNanos, TimeUnit.NANOSECONDS);
    }

    private void recordWidgetsSectionDuration(String section, String result, long durationNanos) {
        if (durationNanos < 0) {
            return;
        }

        recordSectionEvent("home_widgets_section_events_total", "Home widgets section events", section, result);
        Timer.builder("home_widgets_section_duration_seconds")
                .description("Home widgets section duration")
                .publishPercentileHistogram()
                .tags(
                        "section", normalizeMetricTag(section),
                        "result", normalizeMetricTag(result))
                .register(meterRegistry)
                .record(durationNanos, TimeUnit.NANOSECONDS);
    }

    private void recordSectionEvent(String metricName, String description, String section, String result) {
        Counter.builder(metricName)
                .description(description)
                .tags(
                        "section", normalizeMetricTag(section),
                        "result", normalizeMetricTag(result))
                .register(meterRegistry)
                .increment();
    }

    private String normalizeMetricTag(String value) {
        if (value == null || value.isBlank()) {
            return "unknown";
        }
        return value.trim().toLowerCase();
    }

    <T> T awaitWidgetSection(
            LocalDate date,
            Integer seasonYear,
            HomePageFacadeService.SectionTask<T> task,
            Supplier<T> fallbackSupplier,
            Function<T, String> resultClassifier) {
        long elapsedBeforeWaitNanos = elapsedNanos(task.startedAtNanos());
        long remainingTimeoutNanos = widgetsSectionTimeout.toNanos() - elapsedBeforeWaitNanos;
        if (remainingTimeoutNanos <= 0) {
            if (task.future().isDone() || task.completion().get() != null) {
                return getCompletedWidgetSection(date, seasonYear, task, fallbackSupplier, resultClassifier);
            }
            return timeoutWidgetSection(date, seasonYear, task, fallbackSupplier);
        }

        try {
            T value = task.future().get(remainingTimeoutNanos, TimeUnit.NANOSECONDS);
            if (!completedWithinWidgetsDeadline(task)) {
                return timeoutWidgetSection(date, seasonYear, task, fallbackSupplier);
            }
            recordWidgetsSectionDuration(
                    task.name(),
                    resultClassifier.apply(value),
                    elapsedNanos(task.startedAtNanos()));
            return value;
        } catch (TimeoutException ex) {
            if ((task.future().isDone() || task.completion().get() != null) && !task.future().isCancelled()) {
                return getCompletedWidgetSection(date, seasonYear, task, fallbackSupplier, resultClassifier);
            }
            return timeoutWidgetSection(date, seasonYear, task, fallbackSupplier);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            recordWidgetsSectionDuration(task.name(), "interrupted", elapsedNanos(task.startedAtNanos()));
            log.warn(
                    "event=home_widgets_section_interrupted date={} seasonYear={} section={} elapsedMs={}",
                    date,
                    seasonYear,
                    task.name(),
                    elapsedMillis(task.startedAtNanos()));
            return fallbackSupplier.get();
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            recordWidgetsSectionDuration(task.name(), "failed", elapsedNanos(task.startedAtNanos()));
            log.warn(
                    "event=home_widgets_section_failed date={} seasonYear={} section={} elapsedMs={} reason={}",
                    date,
                    seasonYear,
                    task.name(),
                    elapsedMillis(task.startedAtNanos()),
                    cause == null ? ex.getMessage() : cause.getMessage());
            rethrowRequiredDataOrDatabaseFailure(cause);
            return fallbackSupplier.get();
        }
    }

    private <T> T getCompletedWidgetSection(
            LocalDate date,
            Integer seasonYear,
            HomePageFacadeService.SectionTask<T> task,
            Supplier<T> fallbackSupplier,
            Function<T, String> resultClassifier) {
        HomePageFacadeService.SectionCompletion<T> completion = task.completion().get();
        if (completion != null) {
            if (!completedWithinWidgetsDeadline(task)) {
                return timeoutWidgetSection(date, seasonYear, task, fallbackSupplier);
            }
            recordWidgetsSectionDuration(
                    task.name(),
                    resultClassifier.apply(completion.value()),
                    elapsedNanos(task.startedAtNanos()));
            return completion.value();
        }
        try {
            T value = task.future().get();
            if (!completedWithinWidgetsDeadline(task)) {
                return timeoutWidgetSection(date, seasonYear, task, fallbackSupplier);
            }
            recordWidgetsSectionDuration(
                    task.name(),
                    resultClassifier.apply(value),
                    elapsedNanos(task.startedAtNanos()));
            return value;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            recordWidgetsSectionDuration(task.name(), "interrupted", elapsedNanos(task.startedAtNanos()));
            log.warn(
                    "event=home_widgets_section_interrupted date={} seasonYear={} section={} elapsedMs={}",
                    date,
                    seasonYear,
                    task.name(),
                    elapsedMillis(task.startedAtNanos()));
            return fallbackSupplier.get();
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            recordWidgetsSectionDuration(task.name(), "failed", elapsedNanos(task.startedAtNanos()));
            log.warn(
                    "event=home_widgets_section_failed date={} seasonYear={} section={} elapsedMs={} reason={}",
                    date,
                    seasonYear,
                    task.name(),
                    elapsedMillis(task.startedAtNanos()),
                    cause == null ? ex.getMessage() : cause.getMessage());
            rethrowRequiredDataOrDatabaseFailure(cause);
            return fallbackSupplier.get();
        } catch (CancellationException ex) {
            return timeoutWidgetSection(date, seasonYear, task, fallbackSupplier);
        }
    }

    private boolean completedWithinWidgetsDeadline(HomePageFacadeService.SectionTask<?> task) {
        if (task.future().isCancelled()) {
            return false;
        }
        HomePageFacadeService.SectionCompletion<?> completion = task.completion().get();
        if (completion == null && !task.future().isDone()) {
            return false;
        }
        long completedAtNanos = completion == null
                ? task.completedAtNanos().get()
                : completion.completedAtNanos();
        long elapsedSinceSubmissionNanos = completedAtNanos - task.submittedAtNanos();
        return elapsedSinceSubmissionNanos >= 0
                && elapsedSinceSubmissionNanos <= durationNanos(widgetsSectionTimeout);
    }

    private <T> T timeoutWidgetSection(
            LocalDate date,
            Integer seasonYear,
            HomePageFacadeService.SectionTask<T> task,
            Supplier<T> fallbackSupplier) {
        long elapsedNanos = elapsedNanos(task.startedAtNanos());
        recordWidgetsSectionDuration(task.name(), "timeout", elapsedNanos);
        log.warn(
                "event=home_widgets_section_timed_out date={} seasonYear={} section={} elapsedMs={} timeoutMs={}",
                date,
                seasonYear,
                task.name(),
                TimeUnit.NANOSECONDS.toMillis(elapsedNanos),
                widgetsSectionTimeout.toMillis());
        if (!task.future().isDone()) {
            task.future().cancel(true);
        }
        return fallbackSupplier.get();
    }
}
