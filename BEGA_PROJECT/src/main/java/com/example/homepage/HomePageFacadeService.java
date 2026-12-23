package com.example.homepage;

import com.example.cheerboard.dto.PostSummaryRes;
import com.example.cheerboard.service.CheerService;
import com.example.kbo.validation.ManualBaseballDataOverrideService;
import com.example.kbo.validation.ManualBaseballDataRequest;
import com.example.kbo.validation.ManualBaseballDataRequiredException;
import com.example.homepage.port.FeaturedMateQuery;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
public class HomePageFacadeService {

    private static final Duration DEFAULT_SECTION_TIMEOUT = Duration.ofMillis(2500);
    private static final Duration DEFAULT_WIDGETS_SECTION_TIMEOUT = Duration.ofMillis(1200);
    /**
     * 홈 섹션이 동시에 실행할 수 있는 최대 개수. 섹션 하나가 DB 커넥션 하나를 잡으므로
     * 이 값이 곧 홈이 야구 풀(baseball.datasource.hikari.maximum-pool-size)에서 가져갈 수 있는
     * 커넥션의 상한이다. 야구 풀은 예측·다이어리·정산도 함께 쓰므로 반드시 풀 크기보다 작게
     * 유지해 다른 기능 몫을 남겨야 한다. (HomeSectionConcurrencyConfigTest 가 이 관계를 검증한다.)
     */
    static final int DEFAULT_SECTION_MAX_CONCURRENCY = 16;
    private static final int BOOTSTRAP_SECTION_COUNT = 4;
    private static final String SECTION_MAX_CONCURRENCY_PROPERTY =
            "${app.home.sections.max-concurrency:" + DEFAULT_SECTION_MAX_CONCURRENCY + "}";
    private static final String SECTION_TIMEOUT_PROPERTY = "${app.home.bootstrap.section-timeout-ms:2500}";
    private static final String WIDGETS_SECTION_TIMEOUT_PROPERTY = "${app.home.widgets.section-timeout-ms:1200}";
    private static final String SECTION_LEAGUE_START_DATES = "leagueStartDates";
    private static final String SECTION_NAVIGATION = "navigation";
    private static final String SECTION_GAMES = "games";
    private static final String SECTION_SCHEDULED_GAMES_WINDOW = "scheduledGamesWindow";
    private static final String SECTION_HOT_CHEER_POSTS = "hotCheerPosts";
    private static final String SECTION_FEATURED_MATES = "featuredMates";
    private static final String SECTION_RANKING_SNAPSHOT = "rankingSnapshot";
    private static final String FAILURE_REASON_MANUAL_DATA_REQUIRED = "manual-data-required";
    private static final String FAILURE_REASON_REQUEST_FAILED = "request-failed";

    private final HomePageGameService homePageGameService;
    private final CheerService cheerService;
    private final FeaturedMateQuery partyService;
    private final HomeBootstrapCacheService homeBootstrapCacheService;
    private final HomeRankingSnapshotCacheService homeRankingSnapshotCacheService;
    private final HomeRankingSnapshotResolver rankingSnapshotResolver;
    private final HomeWidgetsCacheService homeWidgetsCacheService;
    private final Duration sectionTimeout;
    private final Duration widgetsSectionTimeout;
    private final Clock clock;
    private final ExecutorService sectionExecutor;
    private final MeterRegistry meterRegistry;
    private final ManualBaseballDataOverrideService manualBaseballDataOverrideService;
    private final HomeManualDataGuard manualDataGuard;
    private final HomeSectionExecutor homeSectionExecutor;

    @Value(SECTION_MAX_CONCURRENCY_PROPERTY)
    private int sectionMaxConcurrency = DEFAULT_SECTION_MAX_CONCURRENCY;

    public HomePageFacadeService(
            HomePageGameService homePageGameService,
            CheerService cheerService,
            FeaturedMateQuery partyService) {
        this(
                homePageGameService,
                cheerService,
                partyService,
                null,
                null,
                DEFAULT_SECTION_TIMEOUT,
                DEFAULT_WIDGETS_SECTION_TIMEOUT,
                Clock.systemDefaultZone(),
                Executors.newVirtualThreadPerTaskExecutor(),
                Metrics.globalRegistry);
    }

    @Autowired
    public HomePageFacadeService(
            HomePageGameService homePageGameService,
            CheerService cheerService,
            FeaturedMateQuery partyService,
            HomeBootstrapCacheService homeBootstrapCacheService,
            HomeRankingSnapshotCacheService homeRankingSnapshotCacheService,
            HomeWidgetsCacheService homeWidgetsCacheService,
            @Value(SECTION_TIMEOUT_PROPERTY) long sectionTimeoutMs,
            @Value(WIDGETS_SECTION_TIMEOUT_PROPERTY) long widgetsSectionTimeoutMs,
            MeterRegistry meterRegistry,
            ManualBaseballDataOverrideService manualBaseballDataOverrideService) {
        this(
                homePageGameService,
                cheerService,
                partyService,
                homeBootstrapCacheService,
                homeRankingSnapshotCacheService,
                homeWidgetsCacheService,
                Duration.ofMillis(sectionTimeoutMs),
                Duration.ofMillis(widgetsSectionTimeoutMs),
                Clock.systemDefaultZone(),
                Executors.newVirtualThreadPerTaskExecutor(),
                meterRegistry,
                manualBaseballDataOverrideService);
    }

    HomePageFacadeService(
            HomePageGameService homePageGameService,
            CheerService cheerService,
            FeaturedMateQuery partyService,
            Duration sectionTimeout) {
        this(
                homePageGameService,
                cheerService,
                partyService,
                null,
                null,
                sectionTimeout,
                sectionTimeout,
                Clock.systemDefaultZone(),
                Executors.newVirtualThreadPerTaskExecutor(),
                Metrics.globalRegistry);
    }

    HomePageFacadeService(
            HomePageGameService homePageGameService,
            CheerService cheerService,
            FeaturedMateQuery partyService,
            Duration sectionTimeout,
            Clock clock) {
        this(
                homePageGameService,
                cheerService,
                partyService,
                null,
                null,
                sectionTimeout,
                sectionTimeout,
                clock,
                Executors.newVirtualThreadPerTaskExecutor(),
                Metrics.globalRegistry);
    }

    HomePageFacadeService(
            HomePageGameService homePageGameService,
            CheerService cheerService,
            FeaturedMateQuery partyService,
            Duration sectionTimeout,
            Clock clock,
            ExecutorService sectionExecutor) {
        this(
                homePageGameService,
                cheerService,
                partyService,
                null,
                null,
                sectionTimeout,
                sectionTimeout,
                clock,
                sectionExecutor,
                Metrics.globalRegistry);
    }

    HomePageFacadeService(
            HomePageGameService homePageGameService,
            CheerService cheerService,
            FeaturedMateQuery partyService,
            HomeBootstrapCacheService homeBootstrapCacheService,
            HomeRankingSnapshotCacheService homeRankingSnapshotCacheService,
            Duration sectionTimeout,
            Duration widgetsSectionTimeout,
            Clock clock,
            ExecutorService sectionExecutor,
            MeterRegistry meterRegistry) {
        this(
                homePageGameService,
                cheerService,
                partyService,
                homeBootstrapCacheService,
                homeRankingSnapshotCacheService,
                sectionTimeout,
                widgetsSectionTimeout,
                clock,
                sectionExecutor,
                meterRegistry,
                ManualBaseballDataOverrideService.disabled());
    }

    HomePageFacadeService(
            HomePageGameService homePageGameService,
            CheerService cheerService,
            FeaturedMateQuery partyService,
            HomeBootstrapCacheService homeBootstrapCacheService,
            HomeRankingSnapshotCacheService homeRankingSnapshotCacheService,
            Duration sectionTimeout,
            Duration widgetsSectionTimeout,
            Clock clock,
            ExecutorService sectionExecutor,
            MeterRegistry meterRegistry,
            ManualBaseballDataOverrideService manualBaseballDataOverrideService) {
        this(
                homePageGameService,
                cheerService,
                partyService,
                homeBootstrapCacheService,
                homeRankingSnapshotCacheService,
                null,
                sectionTimeout,
                widgetsSectionTimeout,
                clock,
                sectionExecutor,
                meterRegistry,
                manualBaseballDataOverrideService);
    }

    HomePageFacadeService(
            HomePageGameService homePageGameService,
            CheerService cheerService,
            FeaturedMateQuery partyService,
            HomeBootstrapCacheService homeBootstrapCacheService,
            HomeRankingSnapshotCacheService homeRankingSnapshotCacheService,
            HomeWidgetsCacheService homeWidgetsCacheService,
            Duration sectionTimeout,
            Duration widgetsSectionTimeout,
            Clock clock,
            ExecutorService sectionExecutor,
            MeterRegistry meterRegistry,
            ManualBaseballDataOverrideService manualBaseballDataOverrideService) {
        this.homePageGameService = homePageGameService;
        this.cheerService = cheerService;
        this.partyService = partyService;
        this.homeBootstrapCacheService = homeBootstrapCacheService;
        this.homeRankingSnapshotCacheService = homeRankingSnapshotCacheService;
        this.rankingSnapshotResolver = new HomeRankingSnapshotResolver(homePageGameService);
        this.homeWidgetsCacheService = homeWidgetsCacheService;
        this.sectionTimeout = (sectionTimeout == null || sectionTimeout.isZero() || sectionTimeout.isNegative())
                ? DEFAULT_SECTION_TIMEOUT
                : sectionTimeout;
        this.widgetsSectionTimeout = (widgetsSectionTimeout == null
                || widgetsSectionTimeout.isZero()
                || widgetsSectionTimeout.isNegative())
                ? DEFAULT_WIDGETS_SECTION_TIMEOUT
                : widgetsSectionTimeout;
        this.clock = clock == null ? Clock.systemDefaultZone() : clock;
        this.sectionExecutor = sectionExecutor == null
                ? Executors.newVirtualThreadPerTaskExecutor()
                : sectionExecutor;
        this.meterRegistry = meterRegistry == null ? Metrics.globalRegistry : meterRegistry;
        this.manualBaseballDataOverrideService = manualBaseballDataOverrideService == null
                ? ManualBaseballDataOverrideService.disabled()
                : manualBaseballDataOverrideService;
        this.manualDataGuard = new HomeManualDataGuard(this.clock);
        this.homeSectionExecutor = new HomeSectionExecutor(
                this.widgetsSectionTimeout,
                this.meterRegistry,
                () -> this.sectionMaxConcurrency,
                this::handleManualDataRequiredBootstrapSection);
    }

    public HomeBootstrapResponseDto getBootstrap(LocalDate date) {
        LocalDate selectedDate = date == null ? LocalDate.now(clock) : date;
        if (homeBootstrapCacheService == null) {
            return loadBootstrapUncached(selectedDate);
        }
        return homeBootstrapCacheService.getOrLoad(selectedDate, () -> loadBootstrapUncached(selectedDate));
    }

    HomeBootstrapResponseDto refreshBootstrap(LocalDate date) {
        return refreshBootstrap(date, sectionTimeout);
    }

    HomeBootstrapResponseDto refreshBootstrap(LocalDate date, Duration overrideSectionTimeout) {
        LocalDate selectedDate = date == null ? LocalDate.now(clock) : date;
        Duration effectiveSectionTimeout = normalizeSectionTimeout(overrideSectionTimeout);
        if (homeBootstrapCacheService == null) {
            return loadBootstrapUncached(selectedDate, effectiveSectionTimeout);
        }
        return homeBootstrapCacheService.refresh(selectedDate, () -> loadBootstrapUncached(selectedDate, effectiveSectionTimeout));
    }

    HomeBootstrapResponseDto loadBootstrapUncached(LocalDate date) {
        return loadBootstrapUncached(date, sectionTimeout);
    }

    HomeBootstrapResponseDto loadBootstrapUncached(LocalDate date, Duration overrideSectionTimeout) {
        LocalDate selectedDate = date == null ? LocalDate.now(clock) : date;
        Duration effectiveSectionTimeout = normalizeSectionTimeout(overrideSectionTimeout);
        long bootstrapStartedAt = System.nanoTime();
        SectionTask<LeagueStartDatesDto> leagueStartDatesTask = submitSection(
                sectionExecutor,
                SECTION_LEAGUE_START_DATES,
                () -> loadManualDataGuardedSection(
                        selectedDate,
                        SECTION_LEAGUE_START_DATES,
                        homePageGameService::getLeagueStartDates));
        if (manualBaseballDataOverrideService.isDateRequiresManualData(selectedDate)) {
            try {
                return buildManualDataRequiredBootstrapFallback(
                        selectedDate,
                        bootstrapStartedAt,
                        effectiveSectionTimeout,
                        awaitLeagueStartDates(
                                selectedDate,
                                leagueStartDatesTask,
                                effectiveSectionTimeout,
                                bootstrapStartedAt,
                                scaledTimeoutNanos(effectiveSectionTimeout, 1))
                                .value(),
                        manualBaseballDataOverrideService.buildRequest("home.schedule", selectedDate));
            } finally {
                cancelSections(leagueStartDatesTask);
            }
        }
        SectionTask<HomeScheduleNavigationDto> navigationTask = submitSection(
                sectionExecutor,
                SECTION_NAVIGATION,
                () -> loadManualDataGuardedSection(
                        selectedDate,
                        SECTION_NAVIGATION,
                        () -> toHomeScheduleNavigation(homePageGameService.getScheduleNavigation(selectedDate))));
        SectionTask<HomePageGamesResult> gamesTask =
                submitSection(
                        sectionExecutor,
                        SECTION_GAMES,
                        () -> loadManualDataGuardedSection(
                                selectedDate,
                                SECTION_GAMES,
                                () -> homePageGameService.getGamesByDateAllowingPartialManualData(selectedDate)));
        SectionTask<List<HomePageScheduledGameDto>> scheduledGamesTask =
                submitSection(
                        sectionExecutor,
                        SECTION_SCHEDULED_GAMES_WINDOW,
                        () -> loadManualDataGuardedSection(
                                selectedDate,
                                SECTION_SCHEDULED_GAMES_WINDOW,
                                () -> getScheduledGamesWindowForBootstrap(selectedDate)));

        try {
            long requestTimeoutNanos = scaledTimeoutNanos(effectiveSectionTimeout, BOOTSTRAP_SECTION_COUNT);
            SectionResult<HomeScheduleNavigationDto> navigationResult =
                    awaitSection(
                            selectedDate,
                            navigationTask,
                            buildFallbackNavigation(),
                            effectiveSectionTimeout,
                            bootstrapStartedAt,
                            requestTimeoutNanos);
            SectionResult<HomePageGamesResult> gamesResult =
                    awaitSection(
                            selectedDate,
                            gamesTask,
                            HomePageGamesResult.empty(),
                            effectiveSectionTimeout,
                            bootstrapStartedAt,
                            requestTimeoutNanos);
            SectionResult<List<HomePageScheduledGameDto>> scheduledGamesResult =
                    awaitSection(
                            selectedDate,
                            scheduledGamesTask,
                            List.of(),
                            effectiveSectionTimeout,
                            bootstrapStartedAt,
                            requestTimeoutNanos);
            SectionResult<LeagueStartDatesDto> leagueStartDatesResult =
                    awaitLeagueStartDates(
                            selectedDate,
                            leagueStartDatesTask,
                            effectiveSectionTimeout,
                            bootstrapStartedAt,
                            requestTimeoutNanos);
            HomeBootstrapLoadStateDto loadState = buildBootstrapLoadState(List.of(
                    leagueStartDatesResult,
                    navigationResult,
                    gamesResult,
                    scheduledGamesResult));

            HomeBootstrapResponseDto response = HomeBootstrapResponseDto.builder()
                    .selectedDate(selectedDate.toString())
                    .leagueStartDates(leagueStartDatesResult.value())
                    .navigation(navigationResult.value())
                    .games(gamesResult.value().games())
                    .scheduledGamesWindow(scheduledGamesResult.value())
                    .loadState(loadState)
                    .build();

            log.info(
                    "event=home_bootstrap_completed date={} totalElapsedMs={} sectionTimeoutMs={} timedOutSections={}",
                    selectedDate,
                    elapsedMillis(bootstrapStartedAt),
                    effectiveSectionTimeout.toMillis(),
                    loadState.getTimedOutSections().size());

            return response;
        } finally {
            cancelSections(leagueStartDatesTask, navigationTask, gamesTask, scheduledGamesTask);
        }
    }

    private HomeBootstrapResponseDto buildManualDataRequiredBootstrapFallback(
            LocalDate selectedDate,
            long bootstrapStartedAt,
            Duration effectiveSectionTimeout,
            LeagueStartDatesDto leagueStartDates,
            ManualBaseballDataRequest manualDataRequest) {
        return manualDataGuard.buildBootstrapFallback(
                selectedDate,
                elapsedMillis(bootstrapStartedAt),
                effectiveSectionTimeout,
                leagueStartDates,
                buildFallbackNavigation(),
                manualDataRequest);
    }

    public String buildBootstrapCacheKey(LocalDate date) {
        if (homeBootstrapCacheService != null) {
            return homeBootstrapCacheService.buildCacheKey(date);
        }
        LocalDate selectedDate = date == null ? LocalDate.now(clock) : date;
        LocalDate today = LocalDate.now(clock);
        return selectedDate + ":today:" + today;
    }

    @PreDestroy
    void shutdownSectionExecutor() {
        sectionExecutor.shutdownNow();
    }

    @Transactional(readOnly = true)
    public HomeWidgetsResponseDto getWidgets(LocalDate date, Integer seasonYear) {
        LocalDate selectedDate = date == null ? LocalDate.now(clock) : date;
        if (homeWidgetsCacheService != null) {
            return homeWidgetsCacheService.getOrLoad(
                    selectedDate,
                    seasonYear,
                    () -> loadWidgetsUncached(selectedDate, seasonYear),
                    this::isUncacheableWidgetsResponse);
        }
        return loadWidgetsUncached(selectedDate, seasonYear);
    }

    HomeWidgetsResponseDto loadWidgetsUncached(LocalDate date, Integer seasonYear) {
        LocalDate selectedDate = date == null ? LocalDate.now(clock) : date;
        SectionTask<List<PostSummaryRes>> hotPostsTask =
                submitSection(sectionExecutor, SECTION_HOT_CHEER_POSTS, this::loadHotPosts);
        SectionTask<List<FeaturedMateCardDto>> featuredMatesTask =
                submitSection(sectionExecutor, SECTION_FEATURED_MATES, () -> loadFeaturedMates(selectedDate));
        SectionTask<HomeRankingSnapshotDto> rankingSnapshotTask =
                submitSection(sectionExecutor, SECTION_RANKING_SNAPSHOT, () -> getRankingSnapshot(selectedDate, seasonYear));

        try {
            List<PostSummaryRes> hotPosts = awaitWidgetSection(
                    selectedDate,
                    seasonYear,
                    hotPostsTask,
                    List::of,
                    ignored -> "success");
            List<FeaturedMateCardDto> featuredMates = awaitWidgetSection(
                    selectedDate,
                    seasonYear,
                    featuredMatesTask,
                    List::of,
                    ignored -> "success");
            HomeRankingSnapshotDto rankingSnapshot = awaitWidgetSection(
                    selectedDate,
                    seasonYear,
                    rankingSnapshotTask,
                    () -> rankingSnapshotResolver.buildFastFallbackRankingSnapshot(selectedDate, seasonYear),
                    ranking -> rankingSnapshotResolver.isFallbackRankingSnapshot(ranking) ? "fallback" : "success");

            return HomeWidgetsResponseDto.builder()
                    .hotCheerPosts(hotPosts)
                    .featuredMates(featuredMates)
                    .rankingSnapshot(rankingSnapshot)
                    .build();
        } finally {
            cancelSections(hotPostsTask, featuredMatesTask, rankingSnapshotTask);
        }
    }

    String buildWidgetsCacheKey(LocalDate date, Integer seasonYear) {
        if (homeWidgetsCacheService != null) {
            return homeWidgetsCacheService.buildCacheKey(date, seasonYear);
        }
        LocalDate selectedDate = date == null ? LocalDate.now(clock) : date;
        return selectedDate + ":" + (seasonYear == null ? "auto" : seasonYear.toString());
    }

    private List<PostSummaryRes> loadHotPosts() {
        try {
            return cheerService
                    .getHotPostsPublic(PageRequest.of(0, 3), "HYBRID")
                    .getContent();
        } catch (Exception e) {
            rethrowRequiredDataOrDatabaseFailure(e);
            log.warn("Failed to load hot cheer posts: {}", e.getMessage());
            return List.of();
        }
    }

    private List<FeaturedMateCardDto> loadFeaturedMates(LocalDate date) {
        try {
            return partyService.getFeaturedMateCards(date, 4);
        } catch (Exception e) {
            rethrowRequiredDataOrDatabaseFailure(e);
            log.warn("Failed to load featured mates: {}", e.getMessage());
            return List.of();
        }
    }

    public boolean isUncacheableWidgetsResponse(HomeWidgetsResponseDto response) {
        if (response == null || response.getRankingSnapshot() == null) {
            return true;
        }
        return rankingSnapshotResolver.isFallbackRankingSnapshot(response.getRankingSnapshot());
    }

    @Transactional(readOnly = true)
    public HomeRankingSnapshotDto getRankingSnapshot(LocalDate date, Integer seasonYear) {
        LocalDate selectedDate = date == null ? LocalDate.now(clock) : date;
        if (homeRankingSnapshotCacheService != null) {
            return homeRankingSnapshotCacheService.getOrLoad(
                    selectedDate,
                    seasonYear,
                    () -> loadRankingSnapshotUncached(selectedDate, seasonYear));
        }
        return loadRankingSnapshotUncached(selectedDate, seasonYear);
    }

    HomeRankingSnapshotDto loadRankingSnapshotUncached(LocalDate date, Integer seasonYear) {
        return rankingSnapshotResolver.loadUncached(date, seasonYear);
    }

    private <T> SectionTask<T> submitSection(ExecutorService executor, String name, Supplier<T> supplier) {
        return homeSectionExecutor.submitSection(executor, name, supplier);
    }

    private void cancelSections(SectionTask<?>... tasks) {
        homeSectionExecutor.cancelSections(tasks);
    }

    private void rethrowRequiredDataOrDatabaseFailure(Throwable failure) {
        homeSectionExecutor.rethrowRequiredDataOrDatabaseFailure(failure);
    }

    SectionResult<LeagueStartDatesDto> awaitLeagueStartDates(
            LocalDate date,
            SectionTask<LeagueStartDatesDto> task,
            Duration timeout,
            long requestStartedAtNanos,
            long requestTimeoutNanos) {
        return homeSectionExecutor.awaitLeagueStartDates(
                date, task, timeout, requestStartedAtNanos, requestTimeoutNanos);
    }

    private <T> T runWithSectionPermit(Supplier<T> supplier) {
        return homeSectionExecutor.runWithSectionPermit(supplier);
    }

    private <T> T loadManualDataGuardedSection(LocalDate date, String section, Supplier<T> supplier) {
        return manualDataGuard.executeGuarded(date, section, supplier);
    }

    private <T> SectionResult<T> awaitSection(
            LocalDate date,
            SectionTask<T> task,
            T fallbackValue,
            Duration timeout,
            long requestStartedAtNanos,
            long requestTimeoutNanos) {
        return homeSectionExecutor.awaitSection(
                date, task, fallbackValue, timeout, requestStartedAtNanos, requestTimeoutNanos);
    }

    private long sectionElapsedNanos(SectionTask<?> task) {
        return homeSectionExecutor.sectionElapsedNanos(task);
    }

    private long scaledTimeoutNanos(Duration timeout, int sectionCount) {
        return homeSectionExecutor.scaledTimeoutNanos(timeout, sectionCount);
    }

    private <T> SectionResult<T> handleManualDataRequiredBootstrapSection(
            LocalDate date,
            SectionTask<T> task,
            T fallbackValue,
            long elapsedMs,
            ManualBaseballDataRequiredException exception) {
        manualDataGuard.recordFailure(date, task.name(), exception);
        recordSectionDuration(task.name(), "manual_data_required", sectionElapsedNanos(task));
        log.warn(
                "event=home_bootstrap_section_manual_data_required date={} section={} elapsedMs={} code={} message={}",
                date,
                task.name(),
                elapsedMs,
                exception.getCode(),
                exception.getMessage());
        if (SECTION_LEAGUE_START_DATES.equals(task.name())) {
            throw exception;
        }
        return new SectionResult<>(
                task.name(),
                fallbackValue,
                false,
                true,
                elapsedMs,
                manualDataGuard.extractRequest(exception));
    }

    private ManualBaseballDataRequest extractManualDataRequest(SectionResult<?> sectionResult) {
        if (sectionResult.manualDataRequest() != null) {
            return sectionResult.manualDataRequest();
        }
        Object value = sectionResult.value();
        if (value instanceof HomePageGamesResult gamesResult) {
            return gamesResult.manualDataRequest();
        }
        return null;
    }

    private HomeBootstrapLoadStateDto buildBootstrapLoadState(List<SectionResult<?>> sectionResults) {
        List<String> timedOutSections = sectionResults.stream()
                .filter(SectionResult::timedOut)
                .map(SectionResult::section)
                .toList();
        List<String> failedSections = sectionResults.stream()
                .filter(SectionResult::failed)
                .map(SectionResult::section)
                .toList();
        ManualBaseballDataRequest manualDataRequest = sectionResults.stream()
                .map(this::extractManualDataRequest)
                .filter(request -> request != null)
                .findFirst()
                .orElse(null);
        String failureReason = manualDataRequest != null
                ? FAILURE_REASON_MANUAL_DATA_REQUIRED
                : failedSections.isEmpty() ? null : FAILURE_REASON_REQUEST_FAILED;

        return HomeBootstrapLoadStateDto.builder()
                .isFallback(!failedSections.isEmpty())
                .timedOut(!timedOutSections.isEmpty())
                .timedOutSections(timedOutSections)
                .failedSections(failedSections)
                .failureReason(failureReason)
                .manualDataRequest(manualDataRequest)
                .build();
    }

    private HomeScheduleNavigationDto buildFallbackNavigation() {
        return HomeScheduleNavigationDto.builder()
                .prevGameDate(null)
                .nextGameDate(null)
                .hasPrev(false)
                .hasNext(false)
                .build();
    }

    private long elapsedMillis(long startedAtNanos) {
        return homeSectionExecutor.elapsedMillis(startedAtNanos);
    }

    private Duration normalizeSectionTimeout(Duration timeout) {
        return homeSectionExecutor.normalizeSectionTimeout(timeout);
    }

    private void recordSectionDuration(String section, String result, long durationNanos) {
        homeSectionExecutor.recordSectionDuration(section, result, durationNanos);
    }

    private <T> T awaitWidgetSection(
            LocalDate date,
            Integer seasonYear,
            SectionTask<T> task,
            Supplier<T> fallbackSupplier,
            Function<T, String> resultClassifier) {
        return homeSectionExecutor.awaitWidgetSection(
                date, seasonYear, task, fallbackSupplier, resultClassifier);
    }

    private LeagueStartDatesDto safeGetLeagueStartDates(LocalDate date) {
        return homePageGameService.getLeagueStartDates();
    }

    private List<HomePageGameDto> safeGetGames(LocalDate date) {
        try {
            return homePageGameService.getGamesByDate(date);
        } catch (ManualBaseballDataRequiredException e) {
            throw e;
        } catch (Exception e) {
            rethrowRequiredDataOrDatabaseFailure(e);
            log.warn("Failed to load games for date={}: {}", date, e.getMessage());
            return List.of();
        }
    }

    private List<HomePageScheduledGameDto> safeGetScheduledGamesWindow(LocalDate date) {
        try {
            return getScheduledGamesWindowForBootstrap(date);
        } catch (ManualBaseballDataRequiredException e) {
            throw e;
        } catch (Exception e) {
            rethrowRequiredDataOrDatabaseFailure(e);
            log.warn("Failed to load scheduled games window for date={}: {}", date, e.getMessage());
            return List.of();
        }
    }

    private List<HomePageScheduledGameDto> getScheduledGamesWindowForBootstrap(LocalDate date) {
        LocalDate today = LocalDate.now(clock);
        LocalDate windowStartDate = date.isBefore(today) ? today : date;
        return homePageGameService.getScheduledGamesWindow(windowStartDate, windowStartDate.plusDays(7));
    }

    private HomeScheduleNavigationDto safeGetNavigation(LocalDate date) {
        try {
            return toHomeScheduleNavigation(homePageGameService.getScheduleNavigation(date));
        } catch (ManualBaseballDataRequiredException e) {
            throw e;
        } catch (Exception e) {
            rethrowRequiredDataOrDatabaseFailure(e);
            log.warn("Failed to load schedule navigation for date={}: {}", date, e.getMessage());
            return buildFallbackNavigation();
        }
    }

    private HomeScheduleNavigationDto toHomeScheduleNavigation(ScheduleNavigationDto navigation) {
        if (navigation == null) {
            return buildFallbackNavigation();
        }

        return HomeScheduleNavigationDto.builder()
                .prevGameDate(navigation.getPrevGameDate() == null ? null : navigation.getPrevGameDate().toString())
                .nextGameDate(navigation.getNextGameDate() == null ? null : navigation.getNextGameDate().toString())
                .hasPrev(navigation.isHasPrev())
                .hasNext(navigation.isHasNext())
                .build();
    }

    record SectionTask<T>(
            String name,
            Future<T> future,
            long submittedAtNanos,
            AtomicBoolean executionStarted,
            AtomicLong executionStartedAtNanos,
            AtomicLong completedAtNanos,
            CountDownLatch executionStartedSignal,
            AtomicReference<SectionCompletion<T>> completion) {
        long startedAtNanos() {
            return submittedAtNanos;
        }
    }

    record SectionCompletion<T>(T value, long completedAtNanos) {
    }

    record SectionResult<T>(
            String section,
            T value,
            boolean timedOut,
            boolean failed,
            long elapsedMs,
            ManualBaseballDataRequest manualDataRequest) {
    }
}
