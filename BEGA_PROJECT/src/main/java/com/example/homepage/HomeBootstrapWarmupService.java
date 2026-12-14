package com.example.homepage;

import com.example.kbo.validation.ManualBaseballDataRequest;
import com.example.kbo.validation.ManualBaseballDataRequiredException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Slf4j
@Service
public class HomeBootstrapWarmupService {

    private static final int DEFAULT_MAX_WARMUP_ATTEMPTS = 2;
    private static final Duration DEFAULT_PARTIAL_RETRY_DELAY = Duration.ofMillis(500);
    private static final Duration DEFAULT_WARMUP_SECTION_TIMEOUT = Duration.ofSeconds(3);

    private final HomePageFacadeService homePageFacadeService;
    private final Clock clock;
    private final boolean enabled;
    private final boolean rankingWarmupEnabled;
    private final Duration partialRetryDelay;
    private final Duration warmupSectionTimeout;
    private final int maxWarmupAttempts;
    private final ScheduledExecutorService retryExecutor;
    private final AtomicBoolean warmupInProgress = new AtomicBoolean();

    @Autowired
    public HomeBootstrapWarmupService(
            HomePageFacadeService homePageFacadeService,
            @Value("${app.home.bootstrap.warmup.enabled:true}") boolean enabled,
            @Value("${app.home.bootstrap.warmup.ranking.enabled:true}") boolean rankingWarmupEnabled,
            @Value("${app.home.bootstrap.warmup.partial-retry-delay-ms:500}") long partialRetryDelayMs,
            @Value("${app.home.bootstrap.warmup.section-timeout-ms:3000}") long warmupSectionTimeoutMs,
            @Value("${app.home.bootstrap.warmup.max-attempts:2}") int maxWarmupAttempts,
            @Qualifier("homeBootstrapWarmupRetryExecutor") ScheduledExecutorService retryExecutor) {
        this(
                homePageFacadeService,
                Clock.systemDefaultZone(),
                enabled,
                Duration.ofMillis(partialRetryDelayMs),
                Duration.ofMillis(warmupSectionTimeoutMs),
                rankingWarmupEnabled,
                maxWarmupAttempts,
                retryExecutor);
    }

    HomeBootstrapWarmupService(
            HomePageFacadeService homePageFacadeService,
            Clock clock,
            boolean enabled,
            Duration partialRetryDelay,
            Duration warmupSectionTimeout,
            boolean rankingWarmupEnabled,
            int maxWarmupAttempts,
            ScheduledExecutorService retryExecutor) {
        this.homePageFacadeService = homePageFacadeService;
        this.clock = clock == null ? Clock.systemDefaultZone() : clock;
        this.enabled = enabled;
        this.rankingWarmupEnabled = rankingWarmupEnabled;
        this.partialRetryDelay = partialRetryDelay == null || partialRetryDelay.isNegative()
                ? DEFAULT_PARTIAL_RETRY_DELAY
                : partialRetryDelay;
        this.warmupSectionTimeout = warmupSectionTimeout == null || warmupSectionTimeout.isZero() || warmupSectionTimeout.isNegative()
                ? DEFAULT_WARMUP_SECTION_TIMEOUT
                : warmupSectionTimeout;
        this.maxWarmupAttempts = Math.max(1, maxWarmupAttempts);
        this.retryExecutor = Objects.requireNonNull(retryExecutor, "retryExecutor");
    }

    @Scheduled(
            fixedDelayString = "${app.home.bootstrap.warmup.fixed-delay-ms:50000}",
            initialDelayString = "${app.home.bootstrap.warmup.initial-delay-ms:5000}")
    public void warmupTodayBootstrap() {
        if (!enabled) {
            return;
        }

        if (!warmupInProgress.compareAndSet(false, true)) {
            log.debug("event=home_bootstrap_warmup_skipped reason=retry_pending");
            return;
        }

        warmup(LocalDate.now(clock), 1);
    }

    private void warmup(LocalDate today, int attempt) {
        boolean retryScheduled = false;
        try {
            HomeBootstrapResponseDto response = homePageFacadeService.refreshBootstrap(today, warmupSectionTimeout);
            if (isComplete(response)) {
                warmupTodayRankingSnapshot(today);
                log.info("event=home_bootstrap_warmup_completed date={} attempts={}", today, attempt);
                return;
            }

            ManualBaseballDataRequest manualDataRequest = manualDataRequest(response);
            if (manualDataRequest != null) {
                logManualDataRequired(today, manualDataRequest);
                return;
            }

            if (attempt < maxWarmupAttempts) {
                try {
                    ScheduledFuture<?> retry = retryExecutor.schedule(
                            () -> warmup(today, attempt + 1),
                            partialRetryDelay.toMillis(),
                            TimeUnit.MILLISECONDS);
                    if (retry != null) {
                        retryScheduled = true;
                        log.info(
                                "event=home_bootstrap_warmup_retry_scheduled date={} nextAttempt={} maxAttempts={} delayMs={}",
                                today,
                                attempt + 1,
                                maxWarmupAttempts,
                                partialRetryDelay.toMillis());
                        return;
                    }
                    log.warn(
                            "event=home_bootstrap_warmup_retry_schedule_failed date={} attempt={} reason=no_future",
                            today,
                            attempt);
                } catch (RuntimeException ex) {
                    log.warn(
                            "event=home_bootstrap_warmup_retry_schedule_failed date={} attempt={} errorType={}",
                            today,
                            attempt,
                            ex.getClass().getSimpleName());
                }
            }

            log.warn(
                    "event=home_bootstrap_warmup_completed_partial date={} attempts={} timedOutSections={} failedSections={}",
                    today,
                    attempt,
                    timedOutSections(response),
                    failedSections(response));
        } catch (ManualBaseballDataRequiredException ex) {
            Object data = ex.getData();
            String scope = data instanceof ManualBaseballDataRequest request ? request.scope() : null;
            log.warn("event=home_bootstrap_warmup_manual_data_required date={} scope={}", today, scope);
        } catch (Exception ex) {
            log.warn("event=home_bootstrap_warmup_failed date={} attempt={} reason={}", today, attempt, ex.getMessage());
        } finally {
            if (!retryScheduled) {
                warmupInProgress.set(false);
            }
        }
    }

    private ManualBaseballDataRequest manualDataRequest(HomeBootstrapResponseDto response) {
        if (response == null || response.getLoadState() == null) {
            return null;
        }
        Object data = response.getLoadState().getManualDataRequest();
        return data instanceof ManualBaseballDataRequest request ? request : null;
    }

    private void logManualDataRequired(LocalDate today, ManualBaseballDataRequest request) {
        log.warn("event=home_bootstrap_warmup_manual_data_required date={} scope={}", today, request.scope());
    }

    private void warmupTodayRankingSnapshot(LocalDate today) {
        if (!rankingWarmupEnabled) {
            log.info("event=home_ranking_snapshot_warmup_skipped date={} reason=disabled", today);
            return;
        }

        try {
            HomeRankingSnapshotDto snapshot = homePageFacadeService.getRankingSnapshot(today, null);
            int rankingCount = snapshot == null || snapshot.getRankings() == null ? 0 : snapshot.getRankings().size();
            log.info(
                    "event=home_ranking_snapshot_warmup_completed date={} rankingCount={}",
                    today,
                    rankingCount);
        } catch (ManualBaseballDataRequiredException ex) {
            Object data = ex.getData();
            String scope = data instanceof ManualBaseballDataRequest request ? request.scope() : null;
            log.warn(
                    "event=home_ranking_snapshot_warmup_manual_data_required date={} scope={}",
                    today,
                    scope);
        } catch (Exception ex) {
            log.warn("event=home_ranking_snapshot_warmup_failed date={} reason={}", today, ex.getMessage());
        }
    }

    private boolean isComplete(HomeBootstrapResponseDto response) {
        if (response == null || response.getLoadState() == null) {
            return false;
        }
        HomeBootstrapLoadStateDto loadState = response.getLoadState();
        return !Boolean.TRUE.equals(loadState.getIsFallback())
                && !Boolean.TRUE.equals(loadState.getTimedOut())
                && !hasSections(loadState.getTimedOutSections())
                && !hasSections(loadState.getFailedSections())
                && loadState.getFailureReason() == null
                && loadState.getManualDataRequest() == null;
    }

    private boolean hasSections(List<String> sections) {
        return sections != null && !sections.isEmpty();
    }

    private Object timedOutSections(HomeBootstrapResponseDto response) {
        if (response == null || response.getLoadState() == null || response.getLoadState().getTimedOutSections() == null) {
            return "[]";
        }
        return response.getLoadState().getTimedOutSections();
    }

    private Object failedSections(HomeBootstrapResponseDto response) {
        if (response == null || response.getLoadState() == null || response.getLoadState().getFailedSections() == null) {
            return "[]";
        }
        return response.getLoadState().getFailedSections();
    }

}
