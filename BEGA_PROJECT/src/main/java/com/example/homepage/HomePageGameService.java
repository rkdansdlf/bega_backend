package com.example.homepage;

import static com.example.common.config.CacheConfig.GAME_SCHEDULE;
import static com.example.common.config.CacheConfig.LEAGUE_DATES;
import static com.example.common.config.CacheConfig.TEAM_RANKINGS;

import com.example.kbo.repository.GameRepository;
import com.example.kbo.repository.MatchRangeProjection;
import com.example.kbo.service.LeagueStageResolver;
import com.example.kbo.util.GameStatusResolver;
import com.example.kbo.util.KboTeamCodePolicy;
import com.example.kbo.util.TeamCodeNormalizer;
import com.example.kbo.util.TeamCodeResolver;
import com.example.kbo.validation.BaseballDataIntegrityGuard;
import com.example.kbo.validation.ManualBaseballDataRequest;
import com.example.kbo.validation.ManualBaseballDataRequiredException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import lombok.AccessLevel;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Slf4j
public class HomePageGameService {

    private static final String DEFAULT_GAME_TIME = "18:30";
    private static final DateTimeFormatter GAME_TIME_FORMATTER = DateTimeFormatter.ofPattern("HH:mm");
    /**
     * 옛 팀 코드(HT/OB/SK/WO 등)로 저장된 경기도 홈 일정에서 빠지지 않도록 canonical 코드와
     * legacy 별칭을 함께 조회한다. /api/matches/day 와 같은 목록을 사용한다.
     */
    private static final List<String> QUERYABLE_TEAM_CODES = KboTeamCodePolicy.QUERYABLE_TEAM_CODES;
    private static final long TEAM_TABLE_RELOAD_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(5);
    /**
     * 리그 구분 없이 실제 경기일 기준으로 이동한다. /api/home/bootstrap 의 navigation 과 같은 기준이다.
     */
    static final String SCOPE_ALL = HomePageScheduleNavigationService.SCOPE_ALL;
    private static final List<String> SCHEDULED_WINDOW_STATUSES = List.of(
            "SCHEDULED",
            "READY",
            "UPCOMING",
            "NOT_STARTED",
            "PRE_GAME",
            "BEFORE_GAME",
            "POSTPONED",
            "CANCELLED",
            "CANCEL");

    private final GameRepository gameRepository;
    private final HomePageTeamRepository homePageTeamRepository;
    private final DataSource stadiumDataSource;
    private final LeagueStageResolver leagueStageResolver;
    private final BaseballDataIntegrityGuard baseballDataIntegrityGuard;
    private final HomePageScheduleNavigationService scheduleNavigationService;
    private final HomePageTeamRankingService teamRankingService;
    private final HomePageGameJdbcFallbackService jdbcFallbackService;

    /**
     * KST 기준 "오늘"을 쿼리 파라미터로 바인딩할 때 쓰는 Clock. 운영은 시스템 시계, 테스트는 고정 Clock.
     * 생성자 주입 대상이 아니므로 non-final 필드로 두고 테스트에서만 교체한다.
     */
    @Setter(AccessLevel.PACKAGE)
    private Clock clock = Clock.systemUTC();

    private final Map<String, HomePageTeam> teamMap = new ConcurrentHashMap<>();
    private volatile long lastTeamLoadAttemptNanos;
    private volatile boolean teamLoadAttempted;

    public HomePageGameService(
            GameRepository gameRepository,
            HomePageTeamRepository homePageTeamRepository,
            @Qualifier("stadiumDataSource") DataSource stadiumDataSource,
            LeagueStageResolver leagueStageResolver,
            BaseballDataIntegrityGuard baseballDataIntegrityGuard) {
        this(
                gameRepository,
                homePageTeamRepository,
                stadiumDataSource,
                leagueStageResolver,
                baseballDataIntegrityGuard,
                null,
                null,
                null);
    }

    @Autowired
    public HomePageGameService(
            GameRepository gameRepository,
            HomePageTeamRepository homePageTeamRepository,
            @Qualifier("stadiumDataSource") DataSource stadiumDataSource,
            LeagueStageResolver leagueStageResolver,
            BaseballDataIntegrityGuard baseballDataIntegrityGuard,
            @Nullable HomePageScheduleNavigationService scheduleNavigationService,
            @Nullable HomePageTeamRankingService teamRankingService,
            @Nullable HomePageGameJdbcFallbackService jdbcFallbackService) {
        this.gameRepository = gameRepository;
        this.homePageTeamRepository = homePageTeamRepository;
        this.stadiumDataSource = stadiumDataSource;
        this.leagueStageResolver = leagueStageResolver;
        this.baseballDataIntegrityGuard = baseballDataIntegrityGuard;
        this.scheduleNavigationService = scheduleNavigationService != null
                ? scheduleNavigationService
                : new HomePageScheduleNavigationService(gameRepository);
        this.teamRankingService = teamRankingService != null
                ? teamRankingService
                : new HomePageTeamRankingService(gameRepository);
        this.jdbcFallbackService = jdbcFallbackService != null
                ? jdbcFallbackService
                : new HomePageGameJdbcFallbackService(stadiumDataSource);
    }

    @Transactional(readOnly = true, transactionManager = "transactionManager")
    public void init() {
        teamLoadAttempted = true;
        lastTeamLoadAttemptNanos = System.nanoTime();
        try {
            homePageTeamRepository.findAll().forEach(team -> {
                if (team == null || team.getTeamId() == null) {
                    return;
                }
                teamMap.put(team.getTeamId(), team);
            });
        } catch (Exception e) {
            // 에러 발생해도 애플리케이션은 계속 실행
            log.warn("event=home_team_table_load_failed message={}", e.getMessage());
        }
        if (teamMap.isEmpty()) {
            log.warn("event=home_team_table_empty fallback=team_code_resolver");
        }
    }

    /**
     * teams 테이블은 팀 표시 이름 보강에만 쓴다. 테이블이 비어 있어도 팀 코드 정규화와 경기 조회는
     * 이 테이블에 의존하지 않으며, 빈 테이블을 경기마다 다시 조회하지 않도록 재조회 간격을 둔다.
     */
    private HomePageTeam getTeam(String canonicalTeamId) {
        if (teamMap.isEmpty()
                && (!teamLoadAttempted
                        || System.nanoTime() - lastTeamLoadAttemptNanos >= TEAM_TABLE_RELOAD_INTERVAL_NANOS)) {
            init();
        }
        HomePageTeam team = canonicalTeamId == null ? null : teamMap.get(canonicalTeamId);
        return team == null ? new HomePageTeam() : team;
    }

    public String buildScheduledGamesWindowCacheKey(LocalDate startDate, LocalDate endDate) {
        return scheduleNavigationService.buildScheduledGamesWindowCacheKey(startDate, endDate);
    }

    public String buildScheduleNavigationCacheKey(LocalDate date) {
        return scheduleNavigationService.buildScheduleNavigationCacheKey(date);
    }

    public String buildScopedNavigationCacheKey(LocalDate date, String scope, Integer seasonYear) {
        return scheduleNavigationService.buildScopedNavigationCacheKey(date, scope, seasonYear);
    }

    @Cacheable(value = GAME_SCHEDULE, key = "#date.toString()")
    @Transactional(readOnly = true, transactionManager = "kboGameTransactionManager")
    public List<HomePageGameDto> getGamesByDate(LocalDate date) {
        List<MatchRangeProjection> games = findGameProjectionsByDate(date);
        if (games.isEmpty()) {
            return List.of();
        }
        try {
            baseballDataIntegrityGuard.ensurePredictionDateMatches("home.schedule", date, games);
        } catch (ManualBaseballDataRequiredException originalException) {
            // 옛 팀 코드 경기까지 조회하면서 같은 날 일부 경기만 수동 데이터가 필요한 경우가 생긴다.
            // 그 경기만 빼고 나머지는 보여 주고, 모든 경기가 문제일 때만 기존처럼 409를 유지한다.
            List<HomePageGameDto> validGames = new ArrayList<>();
            List<String> skippedGameIds = new ArrayList<>();
            for (MatchRangeProjection game : games) {
                if (baseballDataIntegrityGuard.findMatchProjectionManualDataRequest("home.schedule", game) != null) {
                    skippedGameIds.add(game.getGameId());
                    continue;
                }
                validGames.add(convertToDto(game));
            }
            if (skippedGameIds.isEmpty() || validGames.isEmpty()) {
                throw originalException;
            }
            log.warn("home.schedule.partial_manual_data_required date={} total={} returned={} skippedGameIds={}",
                    date,
                    games.size(),
                    validGames.size(),
                    skippedGameIds);
            return validGames;
        }

        return games.stream()
                .map(this::convertToDto)
                .collect(Collectors.toList());
    }

    @Transactional(readOnly = true, transactionManager = "kboGameTransactionManager")
    HomePageGamesResult getGamesByDateAllowingPartialManualData(LocalDate date) {
        List<MatchRangeProjection> games = findGameProjectionsByDate(date);
        if (games.isEmpty()) {
            return HomePageGamesResult.empty();
        }

        List<HomePageGameDto> validGames = new ArrayList<>();
        ManualBaseballDataRequest manualDataRequest = null;
        for (MatchRangeProjection game : games) {
            ManualBaseballDataRequest gameManualDataRequest =
                    baseballDataIntegrityGuard.findMatchProjectionManualDataRequest("home.schedule", game);
            if (gameManualDataRequest != null) {
                if (manualDataRequest == null) {
                    manualDataRequest = gameManualDataRequest;
                }
                continue;
            }
            validGames.add(convertToDto(game));
        }

        return new HomePageGamesResult(validGames, manualDataRequest);
    }

    private List<MatchRangeProjection> findGameProjectionsByDate(LocalDate date) {
        List<MatchRangeProjection> games = gameRepository.findCanonicalRangeProjectionByGameDate(date, QUERYABLE_TEAM_CODES);
        if (!games.isEmpty()) {
            return games;
        }

        List<MatchRangeProjection> jdbcFallbackGames = jdbcFallbackService.findGameProjectionsByDateWithJdbc(date);
        if (!jdbcFallbackGames.isEmpty()) {
            log.warn("GameRepository returned empty list but JDBC fallback found {} rows for date={}",
                    jdbcFallbackGames.size(),
                    date);
            return jdbcFallbackGames;
        }

        return List.of();
    }

    @Cacheable(value = GAME_SCHEDULE, key = "#root.target.buildScheduledGamesWindowCacheKey(#startDate, #endDate)")
    @Transactional(readOnly = true, transactionManager = "kboGameTransactionManager")
    public List<HomePageScheduledGameDto> getScheduledGamesWindow(LocalDate startDate, LocalDate endDate) {
        List<MatchRangeProjection> games = gameRepository.findScheduledWindowProjectionByDateRange(
                startDate,
                endDate,
                SCHEDULED_WINDOW_STATUSES,
                QUERYABLE_TEAM_CODES);
        if (games.isEmpty()) {
            return List.of();
        }
        List<MatchRangeProjection> displayableGames = selectDisplayableScheduledWindowGames(startDate, endDate, games);
        return displayableGames.stream()
                .map(game -> {
                    HomePageGameDto baseDto = convertToDto(game);
                    return HomePageScheduledGameDto.builder()
                            .gameId(baseDto.getGameId())
                            .time(baseDto.getTime())
                            .stadium(baseDto.getStadium())
                            .gameStatus(baseDto.getGameStatus())
                            .gameStatusKr(baseDto.getGameStatusKr())
                            .gameInfo(baseDto.getGameInfo())
                            .leagueType(baseDto.getLeagueType())
                            .homeTeam(baseDto.getHomeTeam())
                            .homeTeamFull(baseDto.getHomeTeamFull())
                            .awayTeam(baseDto.getAwayTeam())
                            .awayTeamFull(baseDto.getAwayTeamFull())
                            .homeScore(baseDto.getHomeScore())
                            .awayScore(baseDto.getAwayScore())
                            .sourceDate(game.getGameDate() == null ? null : game.getGameDate().toString())
                            .leagueBadge(resolveLeagueBadge(baseDto.getLeagueType()))
                            .build();
                })
                .collect(Collectors.toList());
    }

    /**
     * 7일 예정 경기 윈도우에서 일부 경기만 수동 데이터가 필요하면 그 경기만 제외한다.
     * 윈도우 안의 모든 경기가 문제일 때만 기존처럼 수동 데이터 요청 예외를 던진다.
     */
    private List<MatchRangeProjection> selectDisplayableScheduledWindowGames(
            LocalDate startDate,
            LocalDate endDate,
            List<MatchRangeProjection> games) {
        try {
            baseballDataIntegrityGuard.ensurePredictionRangeMatches("home.scheduled_window", games);
            return games;
        } catch (ManualBaseballDataRequiredException originalException) {
            List<MatchRangeProjection> displayableGames = new ArrayList<>();
            List<String> skippedGameIds = new ArrayList<>();
            for (MatchRangeProjection game : games) {
                if (baseballDataIntegrityGuard.findMatchProjectionManualDataRequest("home.scheduled_window", game) != null) {
                    skippedGameIds.add(game.getGameId());
                    continue;
                }
                displayableGames.add(game);
            }
            if (skippedGameIds.isEmpty() || displayableGames.isEmpty()) {
                throw originalException;
            }
            log.warn("home.scheduled_window.partial_manual_data_required window={}~{} total={} returned={} skippedGameIds={}",
                    startDate,
                    endDate,
                    games.size(),
                    displayableGames.size(),
                    skippedGameIds);
            return displayableGames;
        }
    }

    private HomePageGameDto convertToDto(MatchRangeProjection game) {
        String resolvedHomeTeamId = resolveTeamId(game.getHomeTeam());
        String resolvedAwayTeamId = resolveTeamId(game.getAwayTeam());
        HomePageTeam homeTeam = getTeam(resolvedHomeTeamId);
        HomePageTeam awayTeam = getTeam(resolvedAwayTeamId);
        String resolvedHomeTeamName = resolveTeamName(resolvedHomeTeamId, homeTeam.getTeamName());
        String resolvedAwayTeamName = resolveTeamName(resolvedAwayTeamId, awayTeam.getTeamName());

        String leagueType = determineLeagueType(game);
        String gameInfo = "";

        if ("KOREAN_SERIES".equals(leagueType)) {
            gameInfo = "한국시리즈";
        } else if ("POSTSEASON".equals(leagueType)) {
            gameInfo = "포스트시즌";
        }

        Integer homeScore = game.getHomeScore();
        Integer awayScore = game.getAwayScore();
        boolean hasKnownScore = homeScore != null && awayScore != null;
        String effectiveGameStatus = GameStatusResolver.resolveEffectiveStatus(
                game.getGameStatus(),
                game.getGameDate(),
                game.getStartTime(),
                homeScore,
                awayScore,
                hasKnownScore
        );
        String gameStatusKr = convertGameStatus(effectiveGameStatus);

        return HomePageGameDto.builder()
                .gameId(game.getGameId())
                .gameDate(game.getGameDate() == null ? null : game.getGameDate().toString())
                .sourceDate(game.getGameDate() == null ? null : game.getGameDate().toString())
                .stadium(game.getStadium())
                .gameStatus(effectiveGameStatus)
                .gameStatusKr(gameStatusKr)
                .homeTeam(resolvedHomeTeamId)
                .homeTeamFull(resolvedHomeTeamName)
                .awayTeam(resolvedAwayTeamId)
                .awayTeamFull(resolvedAwayTeamName)
                .homeScore(homeScore)
                .awayScore(awayScore)
                .time(formatGameTime(game.getStartTime()))
                .leagueType(leagueType)
                .gameInfo(gameInfo)
                .build();
    }

    private String formatGameTime(LocalTime startTime) {
        if (startTime == null) {
            return DEFAULT_GAME_TIME;
        }
        return startTime.format(GAME_TIME_FORMATTER);
    }

    private String convertGameStatus(String status) {
        if (status == null) {
            return "정보 없음";
        }

        switch (status) {
            case "SCHEDULED":
                return "경기 예정";
            case "LIVE":
                return "경기 진행중";
            case "COMPLETED":
                return "경기 종료";
            case "CANCELLED":
                return "경기 취소";
            case "POSTPONED":
                return "경기 연기";
            case "DRAW":
                return "무승부";
            case "UNRESOLVED_MISSING":
                return "결과 확인 중";
            case "DELAYED":
                return "경기 지연";
            case "SUSPENDED":
                return "경기 중단";
            default:
                return status;
        }
    }

    private String resolveLeagueBadge(String leagueType) {
        if (leagueType == null) {
            return "예정 일정";
        }

        return switch (leagueType) {
            case "REGULAR" -> "정규시즌";
            case "POSTSEASON" -> "포스트시즌";
            case "KOREAN_SERIES" -> "한국시리즈";
            case "PRE", "PRESEASON" -> "프리시즌";
            case "OFFSEASON" -> "기타 일정";
            default -> "예정 일정";
        };
    }

    private String determineLeagueType(MatchRangeProjection game) {
        Integer leagueTypeCode = leagueStageResolver.resolveEffectiveLeagueTypeCode(
                game.getRawLeagueTypeCode(),
                game.getGameDate(),
                game.getSeasonId(),
                game.getGameId());
        if (leagueTypeCode == null
                && game != null
                && game.getSeasonId() != null
                && game.getGameDate() != null
                && game.getSeasonId().equals(game.getGameDate().getYear())) {
            leagueTypeCode = 0;
        }
        if (leagueTypeCode == null) {
            return "OFFSEASON";
        }

        return switch (leagueTypeCode) {
            case 0 -> "REGULAR";
            case 2, 3, 4 -> "POSTSEASON";
            case 5 -> "KOREAN_SERIES";
            default -> "OFFSEASON";
        };
    }

    @Cacheable(value = TEAM_RANKINGS, key = "#seasonYear", unless = "#result == null || #result.isEmpty()")
    @Transactional(readOnly = true, transactionManager = "kboGameTransactionManager")
    public List<HomePageTeamRankingDto> getTeamRankings(int seasonYear) {
        return teamRankingService.getTeamRankings(seasonYear, clock);
    }

    // 리그 시작 날짜 조회
    @Cacheable(value = LEAGUE_DATES, key = "T(java.time.LocalDate).now().getYear()", sync = true)
    @Transactional(readOnly = true, transactionManager = "kboGameTransactionManager")
    public LeagueStartDatesDto getLeagueStartDates() {
        return scheduleNavigationService.getLeagueStartDates();
    }

    // 날짜 네비게이션 정보 조회
    @Cacheable(value = GAME_SCHEDULE, key = "#root.target.buildScheduleNavigationCacheKey(#date)")
    @Transactional(readOnly = true, transactionManager = "kboGameTransactionManager")
    public ScheduleNavigationDto getScheduleNavigation(LocalDate date) {
        return scheduleNavigationService.getScheduleNavigation(date);
    }

    @Cacheable(value = GAME_SCHEDULE, key = "#root.target.buildScopedNavigationCacheKey(#date, #scope, #seasonYear)")
    @Transactional(readOnly = true, transactionManager = "kboGameTransactionManager")
    public HomeScopedNavigationDto getScopedNavigation(LocalDate date, String scope, Integer seasonYear) {
        return scheduleNavigationService.getScopedNavigation(date, scope, seasonYear);
    }

    /**
     * 응답 팀 코드는 항상 canonical 코드(HT→KIA, OB→DB, SK→SSG, WO→KH 등)로 정규화한다.
     */
    private String resolveTeamId(String rawTeamCode) {
        String normalized = TeamCodeNormalizer.normalize(rawTeamCode);
        if (normalized == null || normalized.isBlank()) {
            return rawTeamCode;
        }
        return normalized;
    }

    private String resolveTeamName(String resolvedTeamId, String mappedTeamName) {
        if (mappedTeamName != null && !mappedTeamName.isBlank()) {
            return mappedTeamName;
        }
        String displayName = TeamCodeResolver.getDisplayName(resolvedTeamId);
        if (displayName != null && !displayName.isBlank()) {
            return displayName;
        }
        return resolvedTeamId;
    }
}
