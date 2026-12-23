package com.example.homepage;

import com.example.kbo.validation.ManualBaseballDataRequest;
import com.example.kbo.validation.ManualBaseballDataRequiredException;
import lombok.extern.slf4j.Slf4j;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Supplier;

@Slf4j
class HomeManualDataGuard {

    private static final Duration MANUAL_DATA_NEGATIVE_CACHE_TTL = Duration.ofSeconds(60);
    private static final String SECTION_NAVIGATION = "navigation";
    private static final String SECTION_GAMES = "games";
    private static final String SECTION_SCHEDULED_GAMES_WINDOW = "scheduledGamesWindow";
    private static final String FAILURE_REASON_MANUAL_DATA_REQUIRED = "manual-data-required";

    private final Clock clock;
    private final ConcurrentMap<String, CachedManualDataFailure> manualDataFailureCache = new ConcurrentHashMap<>();

    HomeManualDataGuard(Clock clock) {
        this.clock = clock == null ? Clock.systemDefaultZone() : clock;
    }

    <T> T executeGuarded(LocalDate date, String section, Supplier<T> supplier) {
        String cacheKey = manualDataCacheKey(date, section);
        throwCachedFailure(cacheKey);
        try {
            return supplier.get();
        } catch (ManualBaseballDataRequiredException e) {
            cacheFailure(cacheKey, e);
            throw e;
        }
    }

    void recordFailure(LocalDate date, String section, ManualBaseballDataRequiredException exception) {
        cacheFailure(manualDataCacheKey(date, section), exception);
    }

    ManualBaseballDataRequest extractRequest(ManualBaseballDataRequiredException exception) {
        Object data = exception.getData();
        if (data instanceof ManualBaseballDataRequest request) {
            return request;
        }
        return null;
    }

    HomeBootstrapResponseDto buildBootstrapFallback(
            LocalDate selectedDate,
            long elapsedMs,
            Duration effectiveSectionTimeout,
            LeagueStartDatesDto leagueStartDates,
            HomeScheduleNavigationDto fallbackNavigation,
            ManualBaseballDataRequest manualDataRequest) {
        HomeBootstrapLoadStateDto loadState = HomeBootstrapLoadStateDto.builder()
                .isFallback(true)
                .timedOut(false)
                .timedOutSections(List.of())
                .failedSections(List.of(
                        SECTION_NAVIGATION,
                        SECTION_GAMES,
                        SECTION_SCHEDULED_GAMES_WINDOW))
                .failureReason(FAILURE_REASON_MANUAL_DATA_REQUIRED)
                .manualDataRequest(manualDataRequest)
                .build();
        log.warn(
                "event=home_bootstrap_manual_data_required_fast_fallback date={} totalElapsedMs={} sectionTimeoutMs={} failedSections={}",
                selectedDate,
                elapsedMs,
                effectiveSectionTimeout.toMillis(),
                loadState.getFailedSections());
        return HomeBootstrapResponseDto.builder()
                .selectedDate(selectedDate.toString())
                .leagueStartDates(leagueStartDates)
                .navigation(fallbackNavigation)
                .games(List.of())
                .scheduledGamesWindow(List.of())
                .loadState(loadState)
                .build();
    }

    private String manualDataCacheKey(LocalDate date, String section) {
        return section + ":date:" + date;
    }

    private void throwCachedFailure(String cacheKey) {
        CachedManualDataFailure cached = manualDataFailureCache.get(cacheKey);
        if (cached == null) {
            return;
        }
        long nowMillis = clock.millis();
        if (nowMillis >= cached.expiresAtMillis()) {
            manualDataFailureCache.remove(cacheKey, cached);
            return;
        }
        throw new ManualBaseballDataRequiredException(cached.request());
    }

    private void cacheFailure(String cacheKey, ManualBaseballDataRequiredException exception) {
        ManualBaseballDataRequest request = extractRequest(exception);
        if (request == null) {
            return;
        }
        manualDataFailureCache.put(
                cacheKey,
                new CachedManualDataFailure(
                        request,
                        clock.millis() + MANUAL_DATA_NEGATIVE_CACHE_TTL.toMillis()));
    }

    private record CachedManualDataFailure(ManualBaseballDataRequest request, long expiresAtMillis) {
    }
}
