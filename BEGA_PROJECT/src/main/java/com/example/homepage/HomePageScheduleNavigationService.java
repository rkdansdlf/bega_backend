package com.example.homepage;

import com.example.kbo.repository.CanonicalAdjacentGameDatesProjection;
import com.example.kbo.repository.GameRepository;
import com.example.kbo.util.KboTeamCodePolicy;
import com.example.kbo.validation.ManualBaseballDataMissingItem;
import com.example.kbo.validation.ManualBaseballDataRequest;
import com.example.kbo.validation.ManualBaseballDataRequiredException;
import java.time.LocalDate;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 홈 화면 일정 네비게이션 및 리그 시작일 조회 서비스
 */
@Service
@RequiredArgsConstructor
public class HomePageScheduleNavigationService {

    static final String SCOPE_ALL = "all";
    private static final String SCOPE_POSTSEASON = "postseason";
    private static final String SCOPE_KOREAN_SERIES = "koreanseries";
    private static final String SCOPE_SCHEDULED = "scheduled";
    private static final List<String> QUERYABLE_TEAM_CODES = KboTeamCodePolicy.QUERYABLE_TEAM_CODES;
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
    private static final List<String> STANDARD_NAVIGATION_EXCLUDED_STATUSES = List.of(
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
}
