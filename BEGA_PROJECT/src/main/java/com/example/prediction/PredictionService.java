package com.example.prediction;

import com.example.common.config.CacheConfig;
import com.example.kbo.repository.CanonicalAdjacentGameDatesProjection;
import com.example.kbo.repository.CanonicalGameDateBoundsProjection;
import com.example.kbo.entity.GameEntity;
import com.example.kbo.repository.GameRepository;
import com.example.kbo.repository.GameInningScoreRepository;
import com.example.kbo.repository.GameMetadataRepository;
import com.example.kbo.repository.MatchRangeProjection;
import com.example.kbo.repository.PredictionStatsGameProjection;
import com.example.kbo.repository.GameSummaryRepository;
import com.example.kbo.service.LeagueStageResolver;
import com.example.kbo.validation.BaseballDataIntegrityGuard;
import com.example.kbo.validation.ManualBaseballDataMissingItem;
import com.example.kbo.validation.ManualBaseballDataOverrideService;
import com.example.kbo.validation.ManualBaseballDataRequest;
import com.example.kbo.validation.ManualBaseballDataRequiredException;
import com.example.kbo.util.KboTeamCodePolicy;
import com.example.kbo.util.KstDates;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

@Service
@Slf4j
public class PredictionService {

    private final PredictionRepository predictionRepository;
    private final GameRepository gameRepository;
    private final GameMetadataRepository gameMetadataRepository;
    private final GameSnapshotMaintenanceService gameSnapshotMaintenanceService;
    private final VoteFinalResultRepository voteFinalResultRepository;
    private final com.example.auth.repository.UserRepository userRepository;
    private final LeagueStageResolver leagueStageResolver;
    private final BaseballDataIntegrityGuard baseballDataIntegrityGuard;
    private final ManualBaseballDataOverrideService manualBaseballDataOverrideService;
    private final PredictionVoteService predictionVoteService;
    private final CacheManager cacheManager;
    private final PlatformTransactionManager transactionManager;
    /** KST 기준 "오늘"을 쿼리 파라미터로 바인딩할 때 쓰는 Clock. 운영은 시스템 시계, 테스트는 고정 Clock. */
    private final Clock clock;
    private final PredictionMatchMapper predictionMatchMapper;
    private static final List<String> QUERYABLE_TEAM_CODES = KboTeamCodePolicy.QUERYABLE_TEAM_CODES;
    private static final int PREDICTION_STATS_BATCH_SIZE = 500;
    private static final int PREDICTION_STATS_STREAK_LIMIT = 50;
    private static final int MAX_MATCH_RANGE_DAYS = 31;
    private static final int MAX_MATCH_RANGE_PAGE = 100;

    private static final Comparator<CompletedPredictionStatsRow> RECENT_COMPLETED_PREDICTION_ORDER =
            Comparator.comparing(
                            (CompletedPredictionStatsRow row) -> row.prediction().getCreatedAt(),
                            Comparator.nullsFirst(Comparator.reverseOrder()))
                    .thenComparing(row -> row.prediction().getId(), Comparator.reverseOrder());
    private static final long MATCH_DAY_SLOW_LOG_THRESHOLD_MS = 1000L;
    private static final Duration MANUAL_DATA_NEGATIVE_CACHE_TTL = Duration.ofSeconds(60);
    private static final String MATCH_NOT_FOUND_CODE = "MATCH_NOT_FOUND";
    private final ConcurrentMap<String, CachedManualDataFailure> manualDataFailureCache = new ConcurrentHashMap<>();

    @Autowired
    public PredictionService(
            PredictionRepository predictionRepository,
            GameRepository gameRepository,
            GameMetadataRepository gameMetadataRepository,
            GameInningScoreRepository gameInningScoreRepository,
            GameSummaryRepository gameSummaryRepository,
            VoteFinalResultRepository voteFinalResultRepository,
            com.example.auth.repository.UserRepository userRepository,
            LeagueStageResolver leagueStageResolver,
            BaseballDataIntegrityGuard baseballDataIntegrityGuard,
            CacheManager cacheManager,
            @Qualifier("transactionManager") PlatformTransactionManager transactionManager,
            ManualBaseballDataOverrideService manualBaseballDataOverrideService) {
        this(
                predictionRepository,
                gameRepository,
                gameMetadataRepository,
                gameInningScoreRepository,
                gameSummaryRepository,
                voteFinalResultRepository,
                userRepository,
                leagueStageResolver,
                baseballDataIntegrityGuard,
                cacheManager,
                transactionManager,
                manualBaseballDataOverrideService,
                Clock.systemUTC());
    }

    PredictionService(
            PredictionRepository predictionRepository,
            GameRepository gameRepository,
            GameMetadataRepository gameMetadataRepository,
            GameInningScoreRepository gameInningScoreRepository,
            GameSummaryRepository gameSummaryRepository,
            VoteFinalResultRepository voteFinalResultRepository,
            com.example.auth.repository.UserRepository userRepository,
            LeagueStageResolver leagueStageResolver,
            BaseballDataIntegrityGuard baseballDataIntegrityGuard,
            CacheManager cacheManager,
            PlatformTransactionManager transactionManager,
            ManualBaseballDataOverrideService manualBaseballDataOverrideService,
            Clock clock) {
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.predictionRepository = predictionRepository;
        this.gameRepository = gameRepository;
        this.gameMetadataRepository = gameMetadataRepository;
        this.gameSnapshotMaintenanceService = new GameSnapshotMaintenanceService(
                gameRepository,
                gameMetadataRepository,
                gameInningScoreRepository,
                gameSummaryRepository,
                baseballDataIntegrityGuard,
                cacheManager);
        this.voteFinalResultRepository = voteFinalResultRepository;
        this.userRepository = userRepository;
        this.leagueStageResolver = leagueStageResolver;
        this.baseballDataIntegrityGuard = baseballDataIntegrityGuard;
        this.predictionVoteService = new PredictionVoteService(
                predictionRepository,
                gameRepository,
                gameMetadataRepository,
                voteFinalResultRepository,
                userRepository,
                cacheManager,
                transactionManager);
        this.manualBaseballDataOverrideService = manualBaseballDataOverrideService == null
                ? ManualBaseballDataOverrideService.disabled()
                : manualBaseballDataOverrideService;
        this.cacheManager = cacheManager;
        this.transactionManager = transactionManager;
        this.predictionMatchMapper = new PredictionMatchMapper(gameRepository, leagueStageResolver);
    }

    public PredictionService(
            PredictionRepository predictionRepository,
            GameRepository gameRepository,
            GameMetadataRepository gameMetadataRepository,
            GameInningScoreRepository gameInningScoreRepository,
            GameSummaryRepository gameSummaryRepository,
            VoteFinalResultRepository voteFinalResultRepository,
            com.example.auth.repository.UserRepository userRepository,
            LeagueStageResolver leagueStageResolver,
            BaseballDataIntegrityGuard baseballDataIntegrityGuard,
            CacheManager cacheManager,
            @Qualifier("transactionManager") PlatformTransactionManager transactionManager) {
        this(
                predictionRepository,
                gameRepository,
                gameMetadataRepository,
                gameInningScoreRepository,
                gameSummaryRepository,
                voteFinalResultRepository,
                userRepository,
                leagueStageResolver,
                baseballDataIntegrityGuard,
                cacheManager,
                transactionManager,
                ManualBaseballDataOverrideService.disabled());
    }

    @Cacheable(value = CacheConfig.RECENT_COMPLETED_GAMES, key = "'all'")
    @Transactional(readOnly = true, transactionManager = "kboGameTransactionManager")
    public List<MatchDto> getRecentCompletedGames() {
        LocalDate today = LocalDate.now();

        List<LocalDate> allDates = gameRepository.findRecentDistinctGameDates(today);
        List<LocalDate> recentDates = Objects.requireNonNull(allDates.stream()
                .limit(7)
                .collect(Collectors.toList()));

        if (recentDates.isEmpty()) {
            return List.of();
        }

        for (LocalDate recentDate : recentDates) {
            baseballDataIntegrityGuard.ensurePredictionDateMatches(
                    "prediction.past_games",
                    recentDate,
                    gameRepository.findCanonicalRangeProjectionByGameDate(
                            recentDate,
                            QUERYABLE_TEAM_CODES));
        }

        List<MatchRangeProjection> matches = gameRepository.findCanonicalCompletedRangeProjectionByGameDates(
                recentDates,
                QUERYABLE_TEAM_CODES);
        baseballDataIntegrityGuard.ensurePredictionRangeMatches("prediction.past_games", matches);

        Map<String, Integer> seriesGameNos = computeSeriesGameNos(matches);
        return Objects.requireNonNull(matches.stream()
                .map(m -> toMatchDto(m, seriesGameNos))
                .collect(Collectors.toList()));
    }

    // 특정 날짜의 경기 조회 (실제 DB 데이터만 조회, 더미 및 Mock 제외)
    @Transactional(readOnly = true, transactionManager = "kboGameTransactionManager")
    public List<MatchDto> getMatchesByDate(LocalDate date) {
        LocalDate targetDate = Objects.requireNonNull(date, "조회 날짜가 올바르지 않습니다.");
        manualBaseballDataOverrideService.throwIfDateRequiresManualData("prediction.matches_by_date", targetDate);
        String manualCacheKey = manualDateCacheKey("date", targetDate);
        throwCachedManualDataException(manualCacheKey);
        String successCacheKey = successfulDateCacheKey("date", targetDate);
        Optional<List<MatchDto>> cachedMatches = getCachedSuccessfulRangeList(successCacheKey);
        if (cachedMatches.isPresent()) {
            return cachedMatches.get();
        }

        List<MatchRangeProjection> matches = gameRepository.findCanonicalRangeProjectionByGameDate(
                targetDate,
                QUERYABLE_TEAM_CODES);
        if (matches.isEmpty()) {
            CanonicalAdjacentGameDatesProjection adjacentDates =
                    gameRepository.findCanonicalAdjacentGameDates(targetDate, QUERYABLE_TEAM_CODES);
            if (hasCanonicalAdjacentDate(adjacentDates)) {
                List<MatchDto> emptyResult = List.of();
                cacheSuccessfulRange(successCacheKey, emptyResult);
                return emptyResult;
            }
        }
        List<MatchRangeProjection> displayableMatches;
        try {
            displayableMatches = selectDisplayableDateMatches(
                    "prediction.matches_by_date",
                    targetDate,
                    matches);
        } catch (ManualBaseballDataRequiredException e) {
            cacheManualDataException(manualCacheKey, e);
            throw e;
        }

        Map<String, Integer> seriesGameNos = computeSeriesGameNosForDate(displayableMatches, targetDate);
        List<MatchDto> result = Objects.requireNonNull(displayableMatches.stream()
                .map(m -> toMatchDto(m, seriesGameNos))
                .collect(Collectors.toList()));
        if (displayableMatches.size() == matches.size()) {
            cacheSuccessfulRange(successCacheKey, List.copyOf(result));
        }
        return result;
    }

    @Cacheable(value = CacheConfig.PREDICTION_MATCH_DAY, key = "#date.toString()", sync = true)
    @Transactional(readOnly = true, transactionManager = "kboGameTransactionManager")
    public MatchDayNavigationResponseDto getMatchDayNavigation(LocalDate date) {
        long startedAtNanos = System.nanoTime();
        LocalDate targetDate = Objects.requireNonNull(date, "조회 날짜가 올바르지 않습니다.");
        manualBaseballDataOverrideService.throwIfDateRequiresManualData("prediction.matches_by_date", targetDate);
        String manualCacheKey = matchDayManualCacheKey(targetDate);
        throwCachedMatchDayManualDataException(manualCacheKey);
        List<MatchRangeProjection> rawMatches = gameRepository.findCanonicalRangeProjectionByGameDate(
                targetDate,
                QUERYABLE_TEAM_CODES);
        CanonicalAdjacentGameDatesProjection adjacentDates = null;

        List<MatchRangeProjection> displayableMatches = rawMatches;
        try {
            if (rawMatches.isEmpty()) {
                adjacentDates = gameRepository.findCanonicalAdjacentGameDates(targetDate, QUERYABLE_TEAM_CODES);
                if (!hasCanonicalAdjacentDate(adjacentDates)) {
                    baseballDataIntegrityGuard.ensurePredictionDateMatches(
                            "prediction.matches_by_date",
                            targetDate,
                            rawMatches);
                }
            } else {
                displayableMatches = selectDisplayableDateMatches(
                        "prediction.matches_by_date",
                        targetDate,
                        rawMatches);
            }
        } catch (ManualBaseballDataRequiredException e) {
            cacheMatchDayManualDataException(manualCacheKey, e);
            throw e;
        }

        if (adjacentDates == null) {
            adjacentDates = gameRepository.findCanonicalAdjacentGameDates(targetDate, QUERYABLE_TEAM_CODES);
        }

        Map<String, Integer> seriesGameNos = computeSeriesGameNosForDate(displayableMatches, targetDate);
        List<MatchDto> matches = displayableMatches.stream()
                .map(m -> toMatchDto(m, seriesGameNos))
                .collect(Collectors.toList());
        LocalDate prevDate = adjacentDates == null ? null : adjacentDates.getPrevDate();
        LocalDate nextDate = adjacentDates == null ? null : adjacentDates.getNextDate();

        logSlowMatchDayNavigationMiss(startedAtNanos, targetDate, matches.size(), prevDate, nextDate);
        return new MatchDayNavigationResponseDto(
                targetDate,
                matches,
                prevDate,
                nextDate,
                prevDate != null,
                nextDate != null
        );
    }

    private void logSlowMatchDayNavigationMiss(
            long startedAtNanos,
            LocalDate targetDate,
            int matchCount,
            LocalDate prevDate,
            LocalDate nextDate) {
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos);
        if (elapsedMs < MATCH_DAY_SLOW_LOG_THRESHOLD_MS) {
            return;
        }

        log.warn(
                "prediction.match_day.slow_cache_miss date={} elapsedMs={} matchCount={} hasPrev={} hasNext={}",
                targetDate,
                elapsedMs,
                matchCount,
                prevDate != null,
                nextDate != null);
    }

    private boolean hasCanonicalAdjacentDate(CanonicalAdjacentGameDatesProjection adjacentDates) {
        return adjacentDates != null
                && (adjacentDates.getPrevDate() != null || adjacentDates.getNextDate() != null);
    }

    private List<MatchRangeProjection> selectDisplayableDateMatches(
            String scope,
            LocalDate targetDate,
            List<MatchRangeProjection> matches) {
        try {
            baseballDataIntegrityGuard.ensurePredictionDateMatches(scope, targetDate, matches);
            return matches;
        } catch (ManualBaseballDataRequiredException originalException) {
            if (matches == null || matches.isEmpty()) {
                throw originalException;
            }

            List<MatchRangeProjection> displayableMatches = new ArrayList<>();
            List<String> skippedGameIds = new ArrayList<>();
            List<List<String>> skippedMissingKeys = new ArrayList<>();
            for (MatchRangeProjection match : matches) {
                ManualBaseballDataRequest request =
                        baseballDataIntegrityGuard.findMatchProjectionManualDataRequest(scope, match);
                if (request == null) {
                    displayableMatches.add(match);
                    continue;
                }
                skippedGameIds.add(match.getGameId());
                skippedMissingKeys.add(request.missingItems().stream()
                        .map(ManualBaseballDataMissingItem::key)
                        .collect(Collectors.toList()));
            }

            if (skippedGameIds.isEmpty() || displayableMatches.isEmpty()) {
                throw originalException;
            }

            log.warn(
                    "prediction.matches_by_date.partial_manual_data_required date={} total={} returned={} skippedGameIds={} missingKeys={}",
                    targetDate,
                    matches.size(),
                    displayableMatches.size(),
                    skippedGameIds,
                    skippedMissingKeys);
            return displayableMatches;
        }
    }

    @Transactional(readOnly = true, transactionManager = "kboGameTransactionManager")
    public List<MatchDto> getMatchesByDateRange(LocalDate startDate, LocalDate endDate) {
        return getMatchesByDateRange(startDate, endDate, true, 0, 1000);
    }

    @Transactional(readOnly = true, transactionManager = "kboGameTransactionManager")
    public List<MatchDto> getMatchesByDateRange(
            LocalDate startDate,
            LocalDate endDate,
            boolean includePast,
            int page,
            int pageSize
    ) {
        CanonicalRangeRequest request = normalizeCanonicalRangeRequest(startDate, endDate, includePast, page, pageSize);
        manualBaseballDataOverrideService.throwIfRangeRequiresManualData(
                "prediction.matches_by_range",
                request.effectiveStartDate(),
                request.effectiveEndDate());
        String manualCacheKey = manualRangeCacheKey("list", includePast, request);
        throwCachedManualDataException(manualCacheKey);
        String successCacheKey = successfulRangeCacheKey("list", includePast, request);
        Optional<List<MatchDto>> cachedMatches = getCachedSuccessfulRangeList(successCacheKey);
        if (cachedMatches.isPresent()) {
            return cachedMatches.get();
        }

        List<MatchRangeProjection> matches = getCanonicalMatchRangeProjectionList(
                startDate,
                endDate,
                includePast,
                page,
                pageSize);
        try {
            baseballDataIntegrityGuard.ensurePredictionRangeMatches("prediction.matches_by_range", matches);
        } catch (ManualBaseballDataRequiredException e) {
            cacheManualDataException(manualCacheKey, e);
            throw e;
        }

        Map<String, Integer> seriesGameNos = computeSeriesGameNos(matches);
        List<MatchDto> result = Objects.requireNonNull(matches.stream()
                .map(m -> toMatchDto(m, seriesGameNos))
                .collect(Collectors.toList()));
        cacheSuccessfulRange(successCacheKey, List.copyOf(result));
        return result;
    }

    @Transactional(readOnly = true, transactionManager = "kboGameTransactionManager")
    public MatchRangePageResponseDto getMatchesByDateRangeWithMetadata(
            LocalDate startDate,
            LocalDate endDate,
            boolean includePast,
            int page,
            int pageSize
    ) {
        CanonicalRangeRequest request = normalizeCanonicalRangeRequest(startDate, endDate, includePast, page, pageSize);
        manualBaseballDataOverrideService.throwIfRangeRequiresManualData(
                "prediction.matches_by_range",
                request.effectiveStartDate(),
                request.effectiveEndDate());
        String manualCacheKey = manualRangeCacheKey("page", includePast, request);
        throwCachedManualDataException(manualCacheKey);

        Page<MatchRangeProjection> matches = getCanonicalMatchRangeProjectionPage(
                startDate,
                endDate,
                includePast,
                page,
                pageSize);
        try {
            baseballDataIntegrityGuard.ensurePredictionRangeMatches(
                    "prediction.matches_by_range",
                    matches.getContent());
        } catch (ManualBaseballDataRequiredException e) {
            cacheManualDataException(manualCacheKey, e);
            throw e;
        }

        Map<String, Integer> seriesGameNos = computeSeriesGameNos(matches.getContent());
        return new MatchRangePageResponseDto(
                matches.getContent().stream()
                        .map(m -> toMatchDto(m, seriesGameNos))
                        .collect(Collectors.toList()),
                matches.getNumber(),
                matches.getSize(),
                matches.getTotalElements(),
                matches.getTotalPages(),
                matches.hasNext(),
                matches.hasPrevious()
        );
    }

    @Transactional(readOnly = true, transactionManager = "kboGameTransactionManager")
    public MatchBoundsResponseDto getMatchBounds() {
        CanonicalGameDateBoundsProjection bounds = gameRepository.findCanonicalGameDateBounds(QUERYABLE_TEAM_CODES);
        LocalDate earliestGameDate = bounds == null ? null : bounds.getEarliestGameDate();
        LocalDate latestGameDate = bounds == null ? null : bounds.getLatestGameDate();
        boolean hasData = earliestGameDate != null && latestGameDate != null;

        return new MatchBoundsResponseDto(
                hasData ? earliestGameDate : null,
                hasData ? latestGameDate : null,
                hasData
        );
    }

    private MatchDto toMatchDto(MatchRangeProjection match, Map<String, Integer> seriesGameNos) {
        return predictionMatchMapper.toMatchDto(match, seriesGameNos);
    }

    private Map<String, Integer> computeSeriesGameNos(List<MatchRangeProjection> matches) {
        return predictionMatchMapper.computeSeriesGameNos(matches);
    }

    private Map<String, Integer> computeSeriesGameNosForDate(List<MatchRangeProjection> matches, LocalDate gameDate) {
        return predictionMatchMapper.computeSeriesGameNosForDate(matches, gameDate);
    }

    private List<MatchRangeProjection> getCanonicalMatchRangeProjectionList(
            LocalDate startDate,
            LocalDate endDate,
            boolean includePast,
            int page,
            int pageSize
    ) {
        CanonicalRangeRequest request = normalizeCanonicalRangeRequest(startDate, endDate, includePast, page, pageSize);

        if (request.effectiveStartDate().isAfter(request.effectiveEndDate())) {
            log.info(
                    "prediction.range.end_reached includePast={} requestedWindow={}~{} effectiveWindow={}~{} page={} size={} reason=effective-window-empty",
                    includePast,
                    startDate,
                    endDate,
                    request.effectiveStartDate(),
                    request.effectiveEndDate(),
                    request.pageable().getPageNumber(),
                    request.pageable().getPageSize()
            );
            return List.of();
        }

        List<MatchRangeProjection> matches = gameRepository.findCanonicalRangeProjectionByDateRangeNoCount(
                request.effectiveStartDate(),
                request.effectiveEndDate(),
                QUERYABLE_TEAM_CODES,
                request.pageable());

        if (matches.isEmpty()) {
            log.info(
                    "prediction.range.end_reached includePast={} requestedWindow={}~{} effectiveWindow={}~{} page={} size={} reason=no-content",
                    includePast,
                    startDate,
                    endDate,
                    request.effectiveStartDate(),
                    request.effectiveEndDate(),
                    request.pageable().getPageNumber(),
                    request.pageable().getPageSize()
            );
        } else {
            log.info(
                    "prediction.range.load includePast={} result=success window={}~{} page={} size={} content={}",
                    includePast,
                    request.effectiveStartDate(),
                    request.effectiveEndDate(),
                    request.pageable().getPageNumber(),
                    request.pageable().getPageSize(),
                    matches.size()
            );
        }

        return matches;
    }

    private Page<MatchRangeProjection> getCanonicalMatchRangeProjectionPage(
            LocalDate startDate,
            LocalDate endDate,
            boolean includePast,
            int page,
            int pageSize
    ) {
        CanonicalRangeRequest request = normalizeCanonicalRangeRequest(startDate, endDate, includePast, page, pageSize);

        if (request.effectiveStartDate().isAfter(request.effectiveEndDate())) {
            log.info(
                    "prediction.range.end_reached includePast={} requestedWindow={}~{} effectiveWindow={}~{} page={} size={} reason=effective-window-empty",
                    includePast,
                    startDate,
                    endDate,
                    request.effectiveStartDate(),
                    request.effectiveEndDate(),
                    request.pageable().getPageNumber(),
                    request.pageable().getPageSize()
            );
            return Page.empty(request.pageable());
        }

        Page<MatchRangeProjection> rangePage = gameRepository.findCanonicalRangeProjectionByDateRange(
                request.effectiveStartDate(),
                request.effectiveEndDate(),
                QUERYABLE_TEAM_CODES,
                request.pageable());

        if (rangePage.isEmpty()) {
            log.info(
                    "prediction.range.end_reached includePast={} requestedWindow={}~{} effectiveWindow={}~{} page={} size={} reason=no-content",
                    includePast,
                    startDate,
                    endDate,
                    request.effectiveStartDate(),
                    request.effectiveEndDate(),
                    rangePage.getNumber(),
                    rangePage.getSize()
            );
        } else {
            log.info(
                    "prediction.range.load includePast={} result=success window={}~{} page={} size={} content={} hasNext={} hasPrevious={}",
                    includePast,
                    request.effectiveStartDate(),
                    request.effectiveEndDate(),
                    rangePage.getNumber(),
                    rangePage.getSize(),
                    rangePage.getNumberOfElements(),
                    rangePage.hasNext(),
                    rangePage.hasPrevious()
            );
        }

        return rangePage;
    }

    private String manualRangeCacheKey(String resultShape, boolean includePast, CanonicalRangeRequest request) {
        return String.join(":",
                resultShape,
                request.effectiveStartDate().toString(),
                request.effectiveEndDate().toString(),
                Boolean.toString(includePast),
                Integer.toString(request.pageable().getPageNumber()),
                Integer.toString(request.pageable().getPageSize()));
    }

    private String manualDateCacheKey(String resultShape, LocalDate date) {
        return String.join(":", resultShape, date.toString());
    }

    private String successfulRangeCacheKey(String resultShape, boolean includePast, CanonicalRangeRequest request) {
        return "success:" + manualRangeCacheKey(resultShape, includePast, request);
    }

    private String successfulDateCacheKey(String resultShape, LocalDate date) {
        return "success:" + manualDateCacheKey(resultShape, date);
    }

    private String matchDayManualCacheKey(LocalDate date) {
        return "matchDay:date:" + date;
    }

    private Optional<List<MatchDto>> getCachedSuccessfulRangeList(String cacheKey) {
        Cache cache = cacheManager.getCache(CacheConfig.PREDICTION_MATCH_RANGE);
        if (cache == null) {
            return Optional.empty();
        }

        try {
            Cache.ValueWrapper wrapper = cache.get(cacheKey);
            Object value = wrapper == null ? null : wrapper.get();
            if (value instanceof List<?> cachedList
                    && cachedList.stream().allMatch(MatchDto.class::isInstance)) {
                return Optional.of(cachedList.stream()
                        .map(MatchDto.class::cast)
                        .collect(Collectors.toUnmodifiableList()));
            }
            if (value != null) {
                log.warn(
                        "prediction.range.success_cache.invalid_payload key={} actualType={}",
                        cacheKey,
                        value.getClass().getName());
                safeEvictCacheEntry(cache, cacheKey, CacheConfig.PREDICTION_MATCH_RANGE);
            }
        } catch (RuntimeException e) {
            log.warn(
                    "prediction.range.success_cache.get_failed key={} reason={}",
                    cacheKey,
                    summarizeCacheFailure(e));
            safeEvictCacheEntry(cache, cacheKey, CacheConfig.PREDICTION_MATCH_RANGE);
        }

        return Optional.empty();
    }

    private void cacheSuccessfulRange(String cacheKey, Object value) {
        Cache cache = cacheManager.getCache(CacheConfig.PREDICTION_MATCH_RANGE);
        if (cache == null || value == null) {
            return;
        }

        try {
            cache.put(cacheKey, value);
        } catch (RuntimeException e) {
            log.warn(
                    "prediction.range.success_cache.put_failed key={} reason={}",
                    cacheKey,
                    summarizeCacheFailure(e));
            safeEvictCacheEntry(cache, cacheKey, CacheConfig.PREDICTION_MATCH_RANGE);
        }
    }

    private void throwCachedManualDataException(String cacheKey) {
        Cache cache = cacheManager.getCache(CacheConfig.PREDICTION_MATCH_RANGE);
        if (cache == null) {
            return;
        }

        try {
            Cache.ValueWrapper wrapper = cache.get(cacheKey);
            Object value = wrapper == null ? null : wrapper.get();
            if (value instanceof ManualBaseballDataRequest request) {
                throw new ManualBaseballDataRequiredException(request);
            }
            if (value != null) {
                log.warn(
                        "prediction.range.manual_cache.invalid_payload key={} actualType={}",
                        cacheKey,
                        value.getClass().getName());
                safeEvictCacheEntry(cache, cacheKey, CacheConfig.PREDICTION_MATCH_RANGE);
            }
        } catch (ManualBaseballDataRequiredException e) {
            throw e;
        } catch (RuntimeException e) {
            log.warn(
                    "prediction.range.manual_cache.get_failed key={} reason={}",
                    cacheKey,
                    summarizeCacheFailure(e));
            safeEvictCacheEntry(cache, cacheKey, CacheConfig.PREDICTION_MATCH_RANGE);
        }
    }

    private void cacheManualDataException(String cacheKey, ManualBaseballDataRequiredException exception) {
        Object data = exception.getData();
        if (!(data instanceof ManualBaseballDataRequest request)) {
            return;
        }

        Cache cache = cacheManager.getCache(CacheConfig.PREDICTION_MATCH_RANGE);
        if (cache == null) {
            return;
        }

        try {
            cache.put(cacheKey, request);
        } catch (RuntimeException e) {
            log.warn(
                    "prediction.range.manual_cache.put_failed key={} reason={}",
                    cacheKey,
                    summarizeCacheFailure(e));
            safeEvictCacheEntry(cache, cacheKey, CacheConfig.PREDICTION_MATCH_RANGE);
        }
    }

    private void throwCachedMatchDayManualDataException(String cacheKey) {
        CachedManualDataFailure cached = manualDataFailureCache.get(cacheKey);
        if (cached == null) {
            return;
        }
        long nowNanos = System.nanoTime();
        if (nowNanos - cached.expiresAtNanos() >= 0) {
            manualDataFailureCache.remove(cacheKey, cached);
            return;
        }
        throw new ManualBaseballDataRequiredException(cached.request());
    }

    private void cacheMatchDayManualDataException(
            String cacheKey,
            ManualBaseballDataRequiredException exception) {
        Object data = exception.getData();
        if (!(data instanceof ManualBaseballDataRequest request)) {
            return;
        }
        manualDataFailureCache.put(
                cacheKey,
                new CachedManualDataFailure(
                        request,
                        System.nanoTime() + MANUAL_DATA_NEGATIVE_CACHE_TTL.toNanos()));
    }

    private CanonicalRangeRequest normalizeCanonicalRangeRequest(
            LocalDate startDate,
            LocalDate endDate,
            boolean includePast,
            int page,
            int pageSize
    ) {
        if (startDate == null || endDate == null) {
            log.warn(
                    "prediction.range.error reason=invalid-window-null startDate={} endDate={} includePast={} page={} size={}",
                    startDate,
                    endDate,
                    includePast,
                    page,
                    pageSize
            );
            throw new IllegalArgumentException("조회 기간이 올바르지 않습니다.");
        }

        if (startDate.isAfter(endDate)) {
            log.warn(
                    "prediction.range.error reason=invalid-window-order startDate={} endDate={} includePast={} page={} size={}",
                    startDate,
                    endDate,
                    includePast,
                    page,
                    pageSize
            );
            throw new IllegalArgumentException("시작일은 종료일보다 이전이어야 합니다.");
        }

        if (ChronoUnit.DAYS.between(startDate, endDate) >= MAX_MATCH_RANGE_DAYS) {
            throw new IllegalArgumentException("한 번에 최대 31일까지만 조회할 수 있습니다.");
        }

        if (page < 0 || page > MAX_MATCH_RANGE_PAGE) {
            throw new IllegalArgumentException("페이지는 0부터 100까지만 요청할 수 있습니다.");
        }

        LocalDate today = LocalDate.now();
        Pageable pageable = PageRequest.of(
                page,
                Math.max(1, Math.min(500, pageSize))
        );
        LocalDate effectiveStartDate = includePast ? startDate : (startDate.isBefore(today) ? today : startDate);
        return new CanonicalRangeRequest(effectiveStartDate, endDate, pageable);
    }

    @Cacheable(value = CacheConfig.GAME_DETAIL, key = "#gameId")
    @Transactional(readOnly = true, transactionManager = "kboGameTransactionManager")
    public GameDetailDto getGameDetail(String gameId) {
        return gameSnapshotMaintenanceService.getGameDetail(gameId);
    }

    @Transactional(transactionManager = "kboGameTransactionManager")
    public int upsertInningScores(String gameId, List<GameInningScoreRequestDto> scores) {
        return gameSnapshotMaintenanceService.upsertInningScores(gameId, scores);
    }

    @Transactional(transactionManager = "kboGameTransactionManager")
    public GameScoreSyncResultDto syncGameSnapshot(String gameId) {
        return gameSnapshotMaintenanceService.syncGameSnapshot(gameId);
    }

    @Transactional(transactionManager = "kboGameTransactionManager")
    public GameScoreSyncBatchResultDto syncGameSnapshotsByDateRange(LocalDate startDate, LocalDate endDate) {
        return gameSnapshotMaintenanceService.syncGameSnapshotsByDateRange(startDate, endDate);
    }

    @Transactional(readOnly = true, transactionManager = "kboGameTransactionManager")
    public GameStatusMismatchBatchResultDto findGameStatusMismatchesByDateRange(LocalDate startDate, LocalDate endDate) {
        return gameSnapshotMaintenanceService.findGameStatusMismatchesByDateRange(startDate, endDate);
    }

    @Transactional(transactionManager = "kboGameTransactionManager")
    public GameStatusRepairBatchResultDto repairGameStatusMismatchesByDateRange(
            LocalDate startDate,
            LocalDate endDate,
            boolean dryRun
    ) {
        return gameSnapshotMaintenanceService.repairGameStatusMismatchesByDateRange(startDate, endDate, dryRun);
    }

    @CacheEvict(value = CacheConfig.PREDICTION_USER_STATS, key = "#userId")
    public void vote(Long userId, PredictionRequestDto request) {
        predictionVoteService.vote(userId, request);
    }

    @Transactional(readOnly = true, transactionManager = "transactionManager")
    public PredictionResponseDto getVoteStatus(String gameId) {
        return predictionVoteService.getVoteStatus(gameId);
    }

    private boolean isCanonicalGame(GameEntity game) {
        return predictionVoteService.isCanonicalGame(game);
    }

    @Transactional(transactionManager = "transactionManager")
    public void cancelVote(Long userId, String gameId) {
        predictionVoteService.cancelVote(userId, gameId);
    }

    @Transactional(transactionManager = "transactionManager")
    public void saveFinalVoteResult(String gameId) {
        predictionVoteService.saveFinalVoteResult(gameId);
    }

    private String summarizeCacheFailure(RuntimeException exception) {
        Throwable rootCause = exception;
        while (rootCause.getCause() != null) {
            rootCause = rootCause.getCause();
        }

        String message = rootCause.getMessage();
        if (message == null || message.isBlank()) {
            message = rootCause.getClass().getSimpleName();
        }

        String normalized = message.replaceAll("\\s+", " ").trim();
        if (normalized.length() > 220) {
            return normalized.substring(0, 220) + "...";
        }
        return normalized;
    }

    private void safeEvictCacheEntry(Cache cache, Object key, String cacheName) {
        if (cache == null || key == null) {
            return;
        }
        try {
            cache.evict(key);
        } catch (RuntimeException e) {
            log.warn("캐시 엔트리 무효화 실패: cache={}, key={}, reason={}",
                    cacheName, key, summarizeCacheFailure(e));
        }
    }

    /**
     * 사용자의 예측 적중률/스트릭 집계.
     * 사용자별 누적 예측이 수천 건에 이를 수 있어 결과를 5분간 Redis(PREDICTION_USER_STATS)에 캐시한다.
     * 새 투표 발생 시 vote() 종료 시점에 동일 키를 evict 한다.
     */
    @Cacheable(value = CacheConfig.PREDICTION_USER_STATS, key = "#userId", unless = "#result == null")
    @Transactional(readOnly = true, transactionManager = "transactionManager")
    public UserPredictionStatsDto getUserStats(Long userId) {
        Long normalizedUserId = Objects.requireNonNull(userId);
        Optional<Long> cutoffId = predictionRepository.findStatsCutoffIdByUserId(normalizedUserId);
        if (cutoffId.isEmpty()) {
            return Objects.requireNonNull(
                    UserPredictionStatsDto.builder()
                            .totalPredictions(0)
                            .correctPredictions(0)
                            .accuracy(0.0)
                            .streak(0)
                            .build());
        }

        long maximumPredictionId = cutoffId.get();
        long lastProcessedId = 0L;
        int totalFinished = 0;
        int correctCount = 0;
        PriorityQueue<CompletedPredictionStatsRow> recentCompletedPredictions = new PriorityQueue<>(
                RECENT_COMPLETED_PREDICTION_ORDER.reversed());

        while (true) {
            List<PredictionStatsRowProjection> predictions = predictionRepository
                    .findStatsRowsByUserIdAfterIdAndIdAtMostOrderByIdAsc(
                            normalizedUserId,
                            lastProcessedId,
                            maximumPredictionId,
                            PageRequest.of(0, PREDICTION_STATS_BATCH_SIZE));
            if (predictions.isEmpty()) {
                break;
            }

            lastProcessedId = predictions.get(predictions.size() - 1).getId();
            Map<String, String> winnerByGameId = loadPredictionStatsWinners(predictions);
            for (PredictionStatsRowProjection prediction : predictions) {
                String actualWinner = winnerByGameId.get(prediction.getGameId());
                if (actualWinner == null) {
                    continue;
                }

                totalFinished++;
                if (prediction.getVotedTeam().equalsIgnoreCase(actualWinner)) {
                    correctCount++;
                }

                CompletedPredictionStatsRow completedPrediction =
                        new CompletedPredictionStatsRow(prediction, actualWinner);
                if (recentCompletedPredictions.size() < PREDICTION_STATS_STREAK_LIMIT) {
                    recentCompletedPredictions.offer(completedPrediction);
                } else if (RECENT_COMPLETED_PREDICTION_ORDER.compare(
                        completedPrediction,
                        recentCompletedPredictions.peek()) < 0) {
                    recentCompletedPredictions.poll();
                    recentCompletedPredictions.offer(completedPrediction);
                }
            }

            if (predictions.size() < PREDICTION_STATS_BATCH_SIZE) {
                break;
            }
        }

        int currentStreak = 0;
        for (CompletedPredictionStatsRow prediction : recentCompletedPredictions.stream()
                .sorted(RECENT_COMPLETED_PREDICTION_ORDER)
                .toList()) {
            if (prediction.prediction().getVotedTeam().equalsIgnoreCase(prediction.winner())) {
                currentStreak++;
            } else {
                break;
            }
        }

        double accuracy = totalFinished > 0 ? Math.round((correctCount * 100.0 / totalFinished) * 10.0) / 10.0 : 0.0;

        return Objects.requireNonNull(
                UserPredictionStatsDto.builder().totalPredictions(totalFinished).correctPredictions(correctCount)
                        .accuracy(accuracy).streak(currentStreak).build());
    }

    private Map<String, String> loadPredictionStatsWinners(List<PredictionStatsRowProjection> predictions) {
        List<String> gameIds = predictions.stream()
                .map(PredictionStatsRowProjection::getGameId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (gameIds.isEmpty()) {
            return Map.of();
        }

        List<PredictionStatsGameProjection> loadedGames = gameRepository
                .findPredictionStatsGameSummaries(gameIds, QUERYABLE_TEAM_CODES, KstDates.today(clock));
        return loadedGames.stream()
                .collect(Collectors.toMap(
                        PredictionStatsGameProjection::getGameId,
                        PredictionStatsGameProjection::getWinner));
    }

    private record CompletedPredictionStatsRow(PredictionStatsRowProjection prediction, String winner) {
    }

    private record CanonicalRangeRequest(
            LocalDate effectiveStartDate,
            LocalDate effectiveEndDate,
            Pageable pageable) {
    }

    private record CachedManualDataFailure(ManualBaseballDataRequest request, long expiresAtNanos) {
    }
}
