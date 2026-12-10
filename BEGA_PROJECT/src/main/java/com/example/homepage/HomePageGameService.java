package com.example.homepage;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import javax.sql.DataSource;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;

import com.example.kbo.repository.CanonicalAdjacentGameDatesProjection;
import com.example.kbo.repository.GameRepository;
import com.example.kbo.repository.MatchRangeProjection;
import com.example.kbo.service.LeagueStageResolver;
import com.example.kbo.validation.BaseballDataIntegrityGuard;
import com.example.kbo.validation.ManualBaseballDataMissingItem;
import com.example.kbo.validation.ManualBaseballDataRequest;
import com.example.kbo.validation.ManualBaseballDataRequiredException;
import com.example.kbo.util.GameStatusResolver;
import com.example.kbo.util.KboTeamCodePolicy;
import com.example.kbo.util.KstDates;
import com.example.kbo.util.TeamCodeNormalizer;
import com.example.kbo.util.TeamCodeResolver;

import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.Cacheable;

import static com.example.common.config.CacheConfig.*;

@Service
@Slf4j
@RequiredArgsConstructor
public class HomePageGameService {

    private static final String DEFAULT_GAME_TIME = "18:30";
    private static final DateTimeFormatter GAME_TIME_FORMATTER = DateTimeFormatter.ofPattern("HH:mm");
    /**
     * 옛 팀 코드(HT/OB/SK/WO 등)로 저장된 경기도 홈 일정에서 빠지지 않도록 canonical 코드와
     * legacy 별칭을 함께 조회한다. /api/matches/day 와 같은 목록을 사용한다.
     */
    private static final List<String> QUERYABLE_TEAM_CODES = KboTeamCodePolicy.QUERYABLE_TEAM_CODES;
    private static final long TEAM_TABLE_RELOAD_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(5);
    private static final String SCOPE_POSTSEASON = "postseason";
    private static final String SCOPE_KOREAN_SERIES = "koreanseries";
    private static final String SCOPE_SCHEDULED = "scheduled";
    /**
     * 리그 구분 없이 실제 경기일 기준으로 이동한다. /api/home/bootstrap 의 navigation 과 같은 기준이다.
     */
    static final String SCOPE_ALL = "all";
    private static final List<Integer> REGULAR_LEAGUE_CODES = List.of(0);
    private static final List<Integer> POSTSEASON_LEAGUE_CODES = List.of(2, 3, 4);
    private static final List<Integer> KOREAN_SERIES_LEAGUE_CODES = List.of(5);
    private static final List<String> SCHEDULED_NAVIGATION_STATUSES = List.of(
            "SCHEDULED",
            "READY",
            "UPCOMING",
            "NOT_STARTED",
            "PRE_GAME",
            "BEFORE_GAME");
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
    private static final List<String> STANDARD_NAVIGATION_EXCLUDED_STATUSES = SCHEDULED_WINDOW_STATUSES;

    private final GameRepository gameRepository;
	private final HomePageTeamRepository homePageTeamRepository;
    @Qualifier("stadiumDataSource")
    private final DataSource stadiumDataSource;
    private final LeagueStageResolver leagueStageResolver;
    private final BaseballDataIntegrityGuard baseballDataIntegrityGuard;
    /**
     * KST 기준 "오늘"을 쿼리 파라미터로 바인딩할 때 쓰는 Clock. 운영은 시스템 시계, 테스트는 고정 Clock.
     * Lombok 생성자 주입 대상이 아니므로 non-final 필드로 두고 테스트에서만 교체한다.
     */
    @Setter(AccessLevel.PACKAGE)
    private Clock clock = Clock.systemUTC();

	private final Map<String, HomePageTeam> teamMap = new ConcurrentHashMap<>();
    private volatile long lastTeamLoadAttemptNanos;
    private volatile boolean teamLoadAttempted;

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
        return "scheduledWindow:" + startDate + ":" + endDate;
    }

    public String buildScheduleNavigationCacheKey(LocalDate date) {
        return "navigation:" + date;
    }

    public String buildScopedNavigationCacheKey(LocalDate date, String scope, Integer seasonYear) {
        LocalDate anchorDate = date == null ? LocalDate.now() : date;
        String normalizedScope = normalizeNavigationScope(scope);
        String normalizedSeasonYear = seasonYear == null ? "auto" : seasonYear.toString();
        return "scopedNavigation:" + anchorDate + ":" + normalizedScope + ":" + normalizedSeasonYear;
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

        List<MatchRangeProjection> jdbcFallbackGames = findGameProjectionsByDateWithJdbc(date);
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
        if (status == null)
            return "정보 없음";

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
        LocalDate seasonStart = LocalDate.of(seasonYear, 1, 1);
        LocalDate nextSeasonStart = LocalDate.of(seasonYear + 1, 1, 1);
        LocalDate todayKst = KstDates.today(clock);
        long fastStartedAt = System.nanoTime();
        List<Object[]> results = gameRepository.findTeamRankingsBySeasonFast(
                seasonYear,
                seasonStart,
                nextSeasonStart,
                todayKst);
        logTeamRankingQueryCompleted(seasonYear, "fast", results.size(), fastStartedAt);
        if (results.isEmpty()) {
            long legacyStartedAt = System.nanoTime();
            results = gameRepository.findTeamRankingsBySeasonFallback(seasonYear, todayKst);
            logTeamRankingQueryCompleted(seasonYear, "legacy", results.size(), legacyStartedAt);
        }

        Map<String, List<String>> recentFormByTeam = fetchRecentFormByTeam(seasonYear, seasonStart, nextSeasonStart, todayKst);

        return results.stream()
                .map(row -> {
                    String teamId = (String) row[1];
                    return HomePageTeamRankingDto.builder()
                        .rank(((Number) row[0]).intValue()) // season_rank (bigint)
                        .teamId(teamId) // team_id
                        .teamName((String) row[2]) // team_name
                        .wins(((Number) row[3]).intValue()) // wins (bigint)
                        .losses(((Number) row[4]).intValue()) // losses (bigint)
                        .draws(((Number) row[5]).intValue()) // draws (bigint)
                        .winRate(row[6].toString()) // win_pct (numeric)
                        .games(((Number) row[7]).intValue()) // games_played (bigint)
                        .gamesBehind(row[8] == null ? null : ((Number) row[8]).doubleValue()) // games_behind (numeric)
                        .recentForm(recentFormByTeam.getOrDefault(teamId, List.of()))
                        .build();
                })
                .collect(Collectors.toList());
    }

    private Map<String, List<String>> fetchRecentFormByTeam(
            int seasonYear, LocalDate seasonStart, LocalDate nextSeasonStart, LocalDate todayKst) {
        List<Object[]> rows = gameRepository.findRecentFormBySeasonAndTeams(
                seasonYear, seasonStart, nextSeasonStart, todayKst);
        Map<String, List<String>> recentFormByTeam = new LinkedHashMap<>();
        for (Object[] row : rows) {
            String teamId = (String) row[0];
            String result = (String) row[2];
            recentFormByTeam.computeIfAbsent(teamId, key -> new ArrayList<>()).add(result);
        }
        return recentFormByTeam;
    }

    private void logTeamRankingQueryCompleted(int seasonYear, String source, int rankingCount, long startedAtNanos) {
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos);
        if (elapsedMs >= 500L) {
            log.warn(
                    "event=home_team_rankings_query_completed seasonYear={} source={} rankingCount={} elapsedMs={}",
                    seasonYear,
                    source,
                    rankingCount,
                    elapsedMs);
            return;
        }
        log.info(
                "event=home_team_rankings_query_completed seasonYear={} source={} rankingCount={} elapsedMs={}",
                seasonYear,
                source,
                rankingCount,
                elapsedMs);
    }

    // 리그 시작 날짜 조회
    @Cacheable(value = LEAGUE_DATES, key = "T(java.time.LocalDate).now().getYear()", sync = true)
    @Transactional(readOnly = true, transactionManager = "kboGameTransactionManager")
    public LeagueStartDatesDto getLeagueStartDates() {
        LocalDate now = LocalDate.now();
        int seasonYear = now.getYear();

        // kbo_seasons의 운영자 제공 시작일을 먼저 사용하고, 없을 때만 game 집계 쿼리로 보정한다.
        LocalDate regularStart = gameRepository
                .findConfiguredStartDateByTypeFromSeasonYear(0, seasonYear)
                .or(() -> gameRepository.findFirstRegularSeasonDate(seasonYear))
                .or(() -> gameRepository.findLatestStartDateByTypeAsOf(0, seasonYear, now))
                .orElseThrow(() -> new ManualBaseballDataRequiredException(new ManualBaseballDataRequest(
                        "home.league_start_dates",
                        List.of(new ManualBaseballDataMissingItem(
                                "regularSeasonStart",
                                "Regular season start date",
                                "No regular-season start date was found in trusted internal season or game data.",
                                "YYYY-MM-DD with season context and league_type_code=0")),
                        "Operator data required for season " + seasonYear
                                + ": provide a valid regular-season start date and season context through the approved"
                                + " internal kbo_seasons/game import or sync path.",
                        true)));

        LocalDate postseasonStart = gameRepository
                .findConfiguredStartDateByTypeFromSeasonYear(2, seasonYear)
                .or(() -> gameRepository.findFirstPostseasonDate(seasonYear))
                .or(() -> gameRepository.findLatestStartDateByTypeAsOf(2, seasonYear, now))
                .orElse(null);

        LocalDate koreanSeriesStart = gameRepository
                .findConfiguredStartDateByTypeFromSeasonYear(5, seasonYear)
                .or(() -> gameRepository.findFirstKoreanSeriesDate(seasonYear))
                .or(() -> gameRepository.findLatestStartDateByTypeAsOf(5, seasonYear, now))
                .orElse(null);

        return LeagueStartDatesDto.builder()
                .regularSeasonStart(regularStart.toString())
                .postseasonStart(postseasonStart == null ? null : postseasonStart.toString())
                .koreanSeriesStart(koreanSeriesStart == null ? null : koreanSeriesStart.toString())
                .build();
    }

    // 날짜 네비게이션 정보 조회
    @Cacheable(value = GAME_SCHEDULE, key = "#root.target.buildScheduleNavigationCacheKey(#date)")
    @Transactional(readOnly = true, transactionManager = "kboGameTransactionManager")
    public ScheduleNavigationDto getScheduleNavigation(LocalDate date) {
        CanonicalAdjacentGameDatesProjection adjacentDates = findAdjacentGameDates(date);
        LocalDate prev = adjacentDates == null ? null : adjacentDates.getPrevDate();
        LocalDate next = adjacentDates == null ? null : adjacentDates.getNextDate();

        return ScheduleNavigationDto.builder()
                .prevGameDate(prev)
                .nextGameDate(next)
                .hasPrev(prev != null)
                .hasNext(next != null)
                .build();
    }

    @Cacheable(value = GAME_SCHEDULE, key = "#root.target.buildScopedNavigationCacheKey(#date, #scope, #seasonYear)")
    @Transactional(readOnly = true, transactionManager = "kboGameTransactionManager")
    public HomeScopedNavigationDto getScopedNavigation(LocalDate date, String scope, Integer seasonYear) {
        LocalDate anchorDate = date == null ? LocalDate.now() : date;
        String normalizedScope = normalizeNavigationScope(scope);
        if (SCOPE_ALL.equals(normalizedScope)) {
            return getAllScopeNavigation(anchorDate);
        }
        int resolvedSeasonYear = seasonYear == null ? anchorDate.getYear() : seasonYear;

        LocalDate resolvedDate = resolveScopedDate(anchorDate, normalizedScope, resolvedSeasonYear);
        LocalDate navigationAnchor = resolvedDate == null ? anchorDate : resolvedDate;
        LocalDate prev = findPrevScopedDate(navigationAnchor, normalizedScope, resolvedSeasonYear);
        LocalDate next = findNextScopedDate(navigationAnchor, normalizedScope, resolvedSeasonYear);

        return HomeScopedNavigationDto.builder()
                .resolvedDate(resolvedDate == null ? null : resolvedDate.toString())
                .prevGameDate(prev == null ? null : prev.toString())
                .nextGameDate(next == null ? null : next.toString())
                .hasPrev(prev != null)
                .hasNext(next != null)
                .build();
    }

    /**
     * scope=all: 정규시즌/포스트시즌 구분 없이 실제 경기일(더미·MOCK 제외, legacy 팀 코드 포함)을 기준으로
     * 이전/다음 경기일을 계산한다. prev/next 는 요청 날짜 기준이라 /api/home/bootstrap 의
     * navigation 과 항상 같은 값을 돌려준다. resolvedDate 는 요청 날짜에 경기가 있으면 그 날짜,
     * 없으면 다음 경기일(없으면 이전 경기일)이다.
     */
    private HomeScopedNavigationDto getAllScopeNavigation(LocalDate anchorDate) {
        CanonicalAdjacentGameDatesProjection adjacentDates = findAdjacentGameDates(anchorDate);
        LocalDate prev = adjacentDates == null ? null : adjacentDates.getPrevDate();
        LocalDate next = adjacentDates == null ? null : adjacentDates.getNextDate();

        CanonicalAdjacentGameDatesProjection fromNextDay = findAdjacentGameDates(anchorDate.plusDays(1));
        boolean anchorHasGames = fromNextDay != null && anchorDate.equals(fromNextDay.getPrevDate());
        LocalDate resolvedDate = anchorHasGames ? anchorDate : (next != null ? next : prev);

        return HomeScopedNavigationDto.builder()
                .resolvedDate(resolvedDate == null ? null : resolvedDate.toString())
                .prevGameDate(prev == null ? null : prev.toString())
                .nextGameDate(next == null ? null : next.toString())
                .hasPrev(prev != null)
                .hasNext(next != null)
                .build();
    }

    private CanonicalAdjacentGameDatesProjection findAdjacentGameDates(LocalDate date) {
        return gameRepository.findCanonicalAdjacentGameDates(date, QUERYABLE_TEAM_CODES);
    }

    private String normalizeNavigationScope(String scope) {
        if (scope == null || scope.isBlank()) {
            return SCOPE_ALL;
        }

        String normalized = scope.trim().toLowerCase();
        if (SCOPE_POSTSEASON.equals(normalized)
                || SCOPE_KOREAN_SERIES.equals(normalized)
                || SCOPE_SCHEDULED.equals(normalized)
                || SCOPE_ALL.equals(normalized)) {
            return normalized;
        }

        return "regular";
    }

    private LocalDate resolveScopedDate(LocalDate anchorDate, String scope, int seasonYear) {
        LocalDate current = findCurrentScopedDate(anchorDate, scope, seasonYear);
        if (current != null) {
            return current;
        }

        LocalDate next = findNextScopedDate(anchorDate.minusDays(1), scope, seasonYear);
        if (next != null) {
            return next;
        }

        return findPrevScopedDate(anchorDate.plusDays(1), scope, seasonYear);
    }

    private LocalDate findCurrentScopedDate(LocalDate anchorDate, String scope, int seasonYear) {
        if (SCOPE_SCHEDULED.equals(scope)) {
            return gameRepository.findScheduledNavigationDateOnOrAfter(anchorDate, SCHEDULED_NAVIGATION_STATUSES)
                    .filter(anchorDate::equals)
                    .orElse(null);
        }

        return gameRepository.findScopedGameDateOnOrAfter(
                        anchorDate,
                        seasonYear,
                        resolveLeagueCodes(scope),
                        STANDARD_NAVIGATION_EXCLUDED_STATUSES)
                .filter(anchorDate::equals)
                .orElse(null);
    }

    private LocalDate findPrevScopedDate(LocalDate anchorDate, String scope, int seasonYear) {
        if (SCOPE_SCHEDULED.equals(scope)) {
            return gameRepository.findPrevScheduledNavigationDate(anchorDate, SCHEDULED_NAVIGATION_STATUSES)
                    .orElse(null);
        }

        return gameRepository.findPrevScopedGameDate(
                        anchorDate,
                        seasonYear,
                        resolveLeagueCodes(scope),
                        STANDARD_NAVIGATION_EXCLUDED_STATUSES)
                .orElse(null);
    }

    private LocalDate findNextScopedDate(LocalDate anchorDate, String scope, int seasonYear) {
        if (SCOPE_SCHEDULED.equals(scope)) {
            return gameRepository.findNextScheduledNavigationDate(anchorDate, SCHEDULED_NAVIGATION_STATUSES)
                    .orElse(null);
        }

        return gameRepository.findNextScopedGameDate(
                        anchorDate,
                        seasonYear,
                        resolveLeagueCodes(scope),
                        STANDARD_NAVIGATION_EXCLUDED_STATUSES)
                .orElse(null);
    }

    private List<Integer> resolveLeagueCodes(String scope) {
        if (SCOPE_POSTSEASON.equals(scope)) {
            return POSTSEASON_LEAGUE_CODES;
        }
        if (SCOPE_KOREAN_SERIES.equals(scope)) {
            return KOREAN_SERIES_LEAGUE_CODES;
        }
        return REGULAR_LEAGUE_CODES;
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

    private List<MatchRangeProjection> findGameProjectionsByDateWithJdbc(LocalDate date) {
        JdbcTemplate jdbcTemplate = new JdbcTemplate(stadiumDataSource);
        return jdbcTemplate.query(
                """
                        SELECT
                          g.game_id,
                          g.game_date,
                          g.stadium,
                          g.home_team,
                          g.away_team,
                          g.home_score,
                          g.away_score,
                          g.is_dummy,
                          g.home_pitcher,
                          g.away_pitcher,
                          g.season_id,
                          g.game_status,
                          gm.start_time
                        FROM game g
                        LEFT JOIN game_metadata gm ON gm.game_id = g.game_id
                        WHERE g.game_date = ?
                          AND g.is_dummy IS NOT TRUE
                          AND g.game_id NOT LIKE 'MOCK%'
                        ORDER BY g.game_id
                        """,
                (rs, rowNum) -> new JdbcMatchRangeProjection(
                        rs.getString("game_id"),
                        rs.getDate("game_date") == null ? null : rs.getDate("game_date").toLocalDate(),
                        rs.getString("stadium"),
                        rs.getString("home_team"),
                        rs.getString("away_team"),
                        (Integer) rs.getObject("home_score"),
                        (Integer) rs.getObject("away_score"),
                        (Boolean) rs.getObject("is_dummy"),
                        rs.getString("home_pitcher"),
                        rs.getString("away_pitcher"),
                        (Integer) rs.getObject("season_id"),
                        null,
                        null,
                        rs.getString("game_status"),
                        rs.getObject("start_time", LocalTime.class)),
                java.sql.Date.valueOf(date));
    }

    private record JdbcMatchRangeProjection(
            String gameId,
            LocalDate gameDate,
            String stadium,
            String homeTeam,
            String awayTeam,
            Integer homeScore,
            Integer awayScore,
            Boolean isDummy,
            String homePitcher,
            String awayPitcher,
            Integer seasonId,
            Integer rawLeagueTypeCode,
            Integer seriesGameNo,
            String gameStatus,
            LocalTime startTime) implements MatchRangeProjection {

        @Override
        public String getGameId() {
            return gameId;
        }

        @Override
        public LocalDate getGameDate() {
            return gameDate;
        }

        @Override
        public String getStadium() {
            return stadium;
        }

        @Override
        public String getHomeTeam() {
            return homeTeam;
        }

        @Override
        public String getAwayTeam() {
            return awayTeam;
        }

        @Override
        public Integer getHomeScore() {
            return homeScore;
        }

        @Override
        public Integer getAwayScore() {
            return awayScore;
        }

        @Override
        public Boolean getIsDummy() {
            return isDummy;
        }

        @Override
        public String getHomePitcher() {
            return homePitcher;
        }

        @Override
        public String getAwayPitcher() {
            return awayPitcher;
        }

        @Override
        public Integer getSeasonId() {
            return seasonId;
        }

        @Override
        public Integer getRawLeagueTypeCode() {
            return rawLeagueTypeCode;
        }

        @Override
        public Integer getSeriesGameNo() {
            return seriesGameNo;
        }

        @Override
        public String getGameStatus() {
            return gameStatus;
        }

        @Override
        public LocalTime getStartTime() {
            return startTime;
        }
    }
}
