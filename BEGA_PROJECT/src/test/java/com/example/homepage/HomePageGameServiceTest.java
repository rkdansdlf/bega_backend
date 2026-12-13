package com.example.homepage;

import com.example.kbo.entity.GameEntity;
import com.example.kbo.repository.CanonicalAdjacentGameDatesProjection;
import com.example.kbo.repository.GameRepository;
import com.example.kbo.repository.MatchRangeProjection;
import com.example.kbo.service.LeagueStageResolver;
import com.example.kbo.validation.BaseballDataIntegrityGuard;
import com.example.kbo.validation.ManualBaseballDataMissingItem;
import com.example.kbo.validation.ManualBaseballDataRequest;
import com.example.kbo.validation.ManualBaseballDataRequiredException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class HomePageGameServiceTest {

    @Mock
    private GameRepository gameRepository;

    @Mock
    private HomePageTeamRepository homePageTeamRepository;

    @Mock
    private DataSource stadiumDataSource;

    @Mock
    private BaseballDataIntegrityGuard baseballDataIntegrityGuard;

    /**
     * 2026-05-20T00:30+09:00 == 2026-05-19T15:30Z. UTC 기준으로는 아직 전날이므로
     * 쿼리에 KST 날짜(2026-05-20)가 바인딩되는지 확인할 수 있다. Clock 존을 UTC로 둬서 존 변환까지 검증한다.
     */
    private static final Clock KST_EARLY_MORNING_CLOCK =
            Clock.fixed(Instant.parse("2026-05-19T15:30:00Z"), ZoneOffset.UTC);
    private static final LocalDate TODAY_KST = LocalDate.of(2026, 5, 20);

    private HomePageGameService homePageGameService;

    @BeforeEach
    void setUp() {
        LeagueStageResolver leagueStageResolver = new LeagueStageResolver(gameRepository);
        homePageGameService = new HomePageGameService(
                gameRepository,
                homePageTeamRepository,
                stadiumDataSource,
                leagueStageResolver,
                baseballDataIntegrityGuard
        );
        homePageGameService.setClock(KST_EARLY_MORNING_CLOCK);
    }

    @Test
    @DisplayName("홈 일정 캐시 키는 기존 날짜별 경기 캐시와 충돌하지 않도록 prefix를 포함한다")
    void homeScheduleCacheKeysUseScopedPrefixes() {
        LocalDate selectedDate = LocalDate.of(2026, 4, 13);
        LocalDate endDate = LocalDate.of(2026, 4, 20);

        assertThat(homePageGameService.buildScheduledGamesWindowCacheKey(selectedDate, endDate))
                .isEqualTo("scheduledWindow:2026-04-13:2026-04-20");
        assertThat(homePageGameService.buildScheduleNavigationCacheKey(selectedDate))
                .isEqualTo("navigation:2026-04-13");
        assertThat(homePageGameService.buildScopedNavigationCacheKey(selectedDate, "SCHEDULED", 2026))
                .isEqualTo("scopedNavigation:2026-04-13:scheduled:2026");
    }

    @Test
    @DisplayName("리그 시작일은 운영자 제공 kbo_seasons 시작일을 우선 사용한다")
    void getLeagueStartDates_prefersConfiguredSeasonStartDates() {
        int seasonYear = LocalDate.now().getYear();

        when(gameRepository.findConfiguredStartDateByTypeFromSeasonYear(0, seasonYear))
                .thenReturn(Optional.of(LocalDate.of(seasonYear, 3, 28)));
        when(gameRepository.findConfiguredStartDateByTypeFromSeasonYear(2, seasonYear))
                .thenReturn(Optional.of(LocalDate.of(seasonYear, 10, 6)));
        when(gameRepository.findConfiguredStartDateByTypeFromSeasonYear(5, seasonYear))
                .thenReturn(Optional.of(LocalDate.of(seasonYear, 10, 26)));

        LeagueStartDatesDto startDates = homePageGameService.getLeagueStartDates();

        assertThat(startDates.getRegularSeasonStart()).isEqualTo(seasonYear + "-03-28");
        assertThat(startDates.getPostseasonStart()).isEqualTo(seasonYear + "-10-06");
        assertThat(startDates.getKoreanSeriesStart()).isEqualTo(seasonYear + "-10-26");
        verify(gameRepository, never()).findFirstRegularSeasonDate(seasonYear);
        verify(gameRepository, never()).findFirstPostseasonDate(seasonYear);
        verify(gameRepository, never()).findFirstKoreanSeriesDate(seasonYear);
    }

    @Test
    @DisplayName("리그 시작일 fallback은 요청 시즌 연도로 제한되어 이전 연도 KS 시작일을 사용하지 않는다")
    void getLeagueStartDates_doesNotFallBackToPreviousSeasonStartDates() {
        LocalDate now = LocalDate.now();
        int seasonYear = now.getYear();

        when(gameRepository.findConfiguredStartDateByTypeFromSeasonYear(0, seasonYear))
                .thenReturn(Optional.of(LocalDate.of(seasonYear, 3, 28)));
        when(gameRepository.findConfiguredStartDateByTypeFromSeasonYear(2, seasonYear))
                .thenReturn(Optional.of(LocalDate.of(seasonYear, 10, 6)));
        when(gameRepository.findConfiguredStartDateByTypeFromSeasonYear(5, seasonYear))
                .thenReturn(Optional.empty());
        when(gameRepository.findFirstKoreanSeriesDate(seasonYear))
                .thenReturn(Optional.empty());
        when(gameRepository.findLatestStartDateByTypeAsOf(eq(5), eq(seasonYear), eq(now)))
                .thenReturn(Optional.empty());

        LeagueStartDatesDto startDates = homePageGameService.getLeagueStartDates();

        assertThat(startDates.getPostseasonStart()).isEqualTo(seasonYear + "-10-06");
        assertThat(startDates.getKoreanSeriesStart()).isNull();
        verify(gameRepository).findLatestStartDateByTypeAsOf(5, seasonYear, now);
    }

    @Test
    void getLeagueStartDatesRequiresManualDataWhenRegularSeasonEvidenceIsMissing() {
        assertThatThrownBy(homePageGameService::getLeagueStartDates)
                .isInstanceOfSatisfying(ManualBaseballDataRequiredException.class, exception -> {
                    assertThat(exception.getCode()).isEqualTo("MANUAL_BASEBALL_DATA_REQUIRED");
                    assertThat(exception.getData()).isInstanceOfSatisfying(ManualBaseballDataRequest.class, request -> {
                        assertThat(request.blocking()).isTrue();
                        assertThat(request.missingItems()).isNotEmpty();
                        assertThat(request.operatorMessage()).contains(String.valueOf(LocalDate.now().getYear()));
                    });
                });
        verifyNoInteractions(stadiumDataSource);
    }

    @Test
    void getLeagueStartDatesKeepsOptionalLeagueStartsNullable() {
        int seasonYear = LocalDate.now().getYear();
        when(gameRepository.findConfiguredStartDateByTypeFromSeasonYear(0, seasonYear))
                .thenReturn(Optional.of(LocalDate.of(seasonYear, 3, 28)));

        LeagueStartDatesDto startDates = homePageGameService.getLeagueStartDates();

        assertThat(startDates.getRegularSeasonStart()).isEqualTo(seasonYear + "-03-28");
        assertThat(startDates.getPostseasonStart()).isNull();
        assertThat(startDates.getKoreanSeriesStart()).isNull();
    }

    @Test
    void getTeamRankingsDoesNotHideRecentFormDatabaseFailure() {
        DataAccessResourceFailureException failure = new DataAccessResourceFailureException("database unavailable");
        when(gameRepository.findRecentFormBySeasonAndTeams(
                2026, LocalDate.of(2026, 1, 1), LocalDate.of(2027, 1, 1), TODAY_KST)).thenThrow(failure);

        assertThatThrownBy(() -> homePageGameService.getTeamRankings(2026)).isSameAs(failure);
    }

    @Test
    @DisplayName("팀 순위 조회는 fast season range 쿼리를 우선 사용한다")
    void getTeamRankingsUsesFastSeasonRangeQuery() {
        when(gameRepository.findTeamRankingsBySeasonFast(
                2026,
                LocalDate.of(2026, 1, 1),
                LocalDate.of(2027, 1, 1),
                TODAY_KST))
                .thenReturn(List.<Object[]>of(new Object[] {
                        1,
                        "LG",
                        "LG",
                        80,
                        50,
                        2,
                        "0.615",
                        132,
                        0.0
                }));

        List<HomePageTeamRankingDto> rankings = homePageGameService.getTeamRankings(2026);

        assertThat(rankings).hasSize(1);
        assertThat(rankings.get(0).getRank()).isEqualTo(1);
        assertThat(rankings.get(0).getTeamId()).isEqualTo("LG");
        assertThat(rankings.get(0).getTeamName()).isEqualTo("LG");
        assertThat(rankings.get(0).getWins()).isEqualTo(80);
        assertThat(rankings.get(0).getLosses()).isEqualTo(50);
        assertThat(rankings.get(0).getDraws()).isEqualTo(2);
        assertThat(rankings.get(0).getWinRate()).isEqualTo("0.615");
        assertThat(rankings.get(0).getGames()).isEqualTo(132);
        assertThat(rankings.get(0).getGamesBehind()).isEqualTo(0.0);
        verify(gameRepository, never()).findTeamRankingsBySeasonFallback(2026, TODAY_KST);
    }

    @Test
    @DisplayName("fast 팀 순위 결과가 비어 있으면 legacy fallback 쿼리를 사용한다")
    void getTeamRankingsFallsBackToLegacyWhenFastQueryIsEmpty() {
        when(gameRepository.findTeamRankingsBySeasonFast(
                2025,
                LocalDate.of(2025, 1, 1),
                LocalDate.of(2026, 1, 1),
                TODAY_KST))
                .thenReturn(List.of());
        when(gameRepository.findTeamRankingsBySeasonFallback(2025, TODAY_KST))
                .thenReturn(List.<Object[]>of(new Object[] {
                        2,
                        "KT",
                        "KT",
                        75,
                        57,
                        1,
                        "0.568",
                        133,
                        4.5
                }));

        List<HomePageTeamRankingDto> rankings = homePageGameService.getTeamRankings(2025);

        assertThat(rankings).hasSize(1);
        assertThat(rankings.get(0).getRank()).isEqualTo(2);
        assertThat(rankings.get(0).getTeamId()).isEqualTo("KT");
        assertThat(rankings.get(0).getGamesBehind()).isEqualTo(4.5);
        verify(gameRepository).findTeamRankingsBySeasonFallback(2025, TODAY_KST);
    }

    @Test
    @DisplayName("league_type_code=5 인 경우 KOREAN_SERIES로 매핑된다")
    void getGamesByDate_koreanSeriesFromSeasonType() {
        LocalDate date = LocalDate.of(2025, 10, 28);
        MatchRangeProjection game = projection(
                "20251028SSGLG0",
                date,
                "문학",
                "SSG",
                "LG",
                null,
                null,
                9005,
                null,
                "SCHEDULED",
                null);

        when(homePageTeamRepository.findAll()).thenReturn(List.of());
        when(gameRepository.findCanonicalRangeProjectionByGameDate(eq(date), anyList())).thenReturn(List.of(game));
        when(gameRepository.findLeagueTypeCodeBySeasonId(9005)).thenReturn(Optional.of(5));

        List<HomePageGameDto> games = homePageGameService.getGamesByDate(date);

        assertThat(games).hasSize(1);
        assertThat(games.get(0).getLeagueType()).isEqualTo("KOREAN_SERIES");
        assertThat(games.get(0).getGameInfo()).isEqualTo("한국시리즈");
        assertThat(games.get(0).getGameDate()).isEqualTo("2025-10-28");
        assertThat(games.get(0).getSourceDate()).isEqualTo("2025-10-28");
    }

    @Test
    @DisplayName("홈 날짜 조회는 projection query와 start_time을 사용하고 full GameEntity 조회를 피한다")
    void getGamesByDateUsesProjectionQueryWithoutFullEntityLoad() {
        LocalDate date = LocalDate.of(2026, 4, 5);
        MatchRangeProjection projection = projection(
                "20260405LGKT0",
                date,
                "잠실",
                "LG",
                "KT",
                5,
                1,
                2026,
                0,
                "COMPLETED",
                LocalTime.of(14, 0));
        GameEntity legacyEntity = GameEntity.builder()
                .id(1L)
                .gameId("20260405LGKT0")
                .gameDate(date)
                .homeTeam("LG")
                .awayTeam("KT")
                .gameStatus("COMPLETED")
                .homeScore(5)
                .awayScore(1)
                .stadium("잠실")
                .build();

        when(homePageTeamRepository.findAll()).thenReturn(List.of());
        lenient().when(gameRepository.findCanonicalRangeProjectionByGameDate(eq(date), anyList()))
                .thenReturn(List.of(projection));
        lenient().when(gameRepository.findByGameDate(date)).thenReturn(List.of(legacyEntity));

        List<HomePageGameDto> games = homePageGameService.getGamesByDate(date);

        assertThat(games).hasSize(1);
        assertThat(games.get(0).getGameId()).isEqualTo("20260405LGKT0");
        assertThat(games.get(0).getLeagueType()).isEqualTo("REGULAR");
        assertThat(games.get(0).getTime()).isEqualTo("14:00");
        verify(gameRepository).findCanonicalRangeProjectionByGameDate(eq(date), anyList());
        verify(gameRepository, never()).findByGameDate(date);
    }

    @Test
    @DisplayName("kbo_seasons 매핑이 없어도 season_id가 경기 연도와 같으면 REGULAR로 본다")
    void getGamesByDate_infersRegularSeasonWhenSeasonIdMatchesGameYear() {
        LocalDate date = LocalDate.of(2026, 3, 31);
        MatchRangeProjection game = projection(
                "20260331HTLG0",
                date,
                "잠실",
                "LG",
                "KIA",
                2,
                7,
                2026,
                null,
                "COMPLETED",
                null);

        when(homePageTeamRepository.findAll()).thenReturn(List.of());
        when(gameRepository.findCanonicalRangeProjectionByGameDate(eq(date), anyList())).thenReturn(List.of(game));
        when(gameRepository.findLeagueTypeCodeBySeasonId(2026)).thenReturn(Optional.empty());

        List<HomePageGameDto> games = homePageGameService.getGamesByDate(date);

        assertThat(games).hasSize(1);
        assertThat(games.get(0).getLeagueType()).isEqualTo("REGULAR");
        assertThat(games.get(0).getGameInfo()).isEmpty();
    }

    @Test
    @DisplayName("season_id가 한국시리즈로 잘못 연결돼도 경기 날짜로 포스트시즌 라운드를 교정한다")
    void getGamesByDate_infersPostseasonFromConfiguredStartDates() {
        LocalDate date = LocalDate.of(2025, 10, 18);
        MatchRangeProjection game = projection(
                "20251018SSHH0",
                date,
                "대구",
                "SS",
                "HH",
                null,
                null,
                264,
                null,
                "SCHEDULED",
                null);

        when(homePageTeamRepository.findAll()).thenReturn(List.of());
        when(gameRepository.findCanonicalRangeProjectionByGameDate(eq(date), anyList())).thenReturn(List.of(game));
        when(gameRepository.findLeagueTypeCodeBySeasonId(264)).thenReturn(Optional.of(5));
        when(gameRepository.findConfiguredStartDateByTypeFromSeasonYear(2, 2025))
                .thenReturn(Optional.of(LocalDate.of(2025, 10, 6)));
        when(gameRepository.findConfiguredStartDateByTypeFromSeasonYear(3, 2025))
                .thenReturn(Optional.of(LocalDate.of(2025, 10, 9)));
        when(gameRepository.findConfiguredStartDateByTypeFromSeasonYear(4, 2025))
                .thenReturn(Optional.of(LocalDate.of(2025, 10, 18)));
        when(gameRepository.findConfiguredStartDateByTypeFromSeasonYear(5, 2025))
                .thenReturn(Optional.of(LocalDate.of(2025, 10, 26)));

        List<HomePageGameDto> games = homePageGameService.getGamesByDate(date);

        assertThat(games).hasSize(1);
        assertThat(games.get(0).getLeagueType()).isEqualTo("POSTSEASON");
        assertThat(games.get(0).getGameInfo()).isEqualTo("포스트시즌");
    }

    @Test
    @DisplayName("raw status가 SCHEDULED여도 과거 경기 점수가 있으면 종료 상태로 보정한다")
    void getGamesByDate_normalizesPastScheduledGameWithScore() {
        LocalDate date = LocalDate.now().minusDays(1);
        MatchRangeProjection game = projection(
                "20260403SSGKIA0",
                date,
                "문학",
                "SSG",
                "KIA",
                11,
                6,
                null,
                null,
                "SCHEDULED",
                null);

        when(homePageTeamRepository.findAll()).thenReturn(List.of());
        when(gameRepository.findCanonicalRangeProjectionByGameDate(eq(date), anyList())).thenReturn(List.of(game));

        List<HomePageGameDto> games = homePageGameService.getGamesByDate(date);

        assertThat(games).hasSize(1);
        assertThat(games.get(0).getGameStatus()).isEqualTo("COMPLETED");
        assertThat(games.get(0).getGameStatusKr()).isEqualTo("경기 종료");
        assertThat(games.get(0).getHomeScore()).isEqualTo(11);
        assertThat(games.get(0).getAwayScore()).isEqualTo(6);
    }

    @Test
    @DisplayName("raw status가 SCHEDULED여도 오늘 점수가 있으면 진행중 상태로 보정한다")
    void getGamesByDate_normalizesTodayScheduledGameWithScore() {
        LocalDate date = LocalDate.now();
        MatchRangeProjection game = projection(
                "20260404SSGKIA0",
                date,
                "문학",
                "SSG",
                "KIA",
                3,
                1,
                null,
                null,
                "SCHEDULED",
                null);

        when(homePageTeamRepository.findAll()).thenReturn(List.of());
        when(gameRepository.findCanonicalRangeProjectionByGameDate(eq(date), anyList())).thenReturn(List.of(game));

        List<HomePageGameDto> games = homePageGameService.getGamesByDate(date);

        assertThat(games).hasSize(1);
        assertThat(games.get(0).getGameStatus()).isEqualTo("LIVE");
        assertThat(games.get(0).getGameStatusKr()).isEqualTo("경기 진행중");
    }

    @Test
    @DisplayName("game_metadata.start_time 이 있으면 홈 일정 시간에 반영한다")
    void getGamesByDate_usesMetadataStartTime() {
        LocalDate date = LocalDate.of(2026, 4, 5);
        String gameId = "20260405LGKT0";
        MatchRangeProjection game = projection(
                gameId,
                date,
                "잠실",
                "LG",
                "KT",
                5,
                1,
                2026,
                0,
                "COMPLETED",
                LocalTime.of(14, 0));

        when(homePageTeamRepository.findAll()).thenReturn(List.of());
        when(gameRepository.findCanonicalRangeProjectionByGameDate(eq(date), anyList())).thenReturn(List.of(game));

        List<HomePageGameDto> games = homePageGameService.getGamesByDate(date);

        assertThat(games).hasSize(1);
        assertThat(games.get(0).getTime()).isEqualTo("14:00");
    }

    @Test
    @DisplayName("UNRESOLVED_MISSING 경기는 정상 반환되며 한국어 상태 라벨 '결과 확인 중'을 제공한다")
    void getGamesByDate_mapsUnresolvedMissingToResultCheckingLabel() {
        LocalDate date = TODAY_KST.minusDays(2);
        MatchRangeProjection game = projection(
                "20260403LGKT0",
                date,
                "잠실",
                "LG",
                "KT",
                null,
                null,
                date.getYear(),
                0,
                "UNRESOLVED_MISSING",
                LocalTime.of(18, 30));

        when(homePageTeamRepository.findAll()).thenReturn(List.of());
        when(gameRepository.findCanonicalRangeProjectionByGameDate(eq(date), anyList()))
                .thenReturn(List.of(game));

        List<HomePageGameDto> games = homePageGameService.getGamesByDate(date);

        assertThat(games).hasSize(1);
        assertThat(games.get(0).getGameStatus()).isEqualTo("UNRESOLVED_MISSING");
        assertThat(games.get(0).getGameStatusKr()).isEqualTo("결과 확인 중");
        assertThat(games.get(0).getHomeScore()).isNull();
        assertThat(games.get(0).getAwayScore()).isNull();
    }

    @Test
    @DisplayName("bootstrap partial 조회는 수동 데이터가 필요한 경기만 제외하고 유효한 완료 경기를 반환한다")
    void getGamesByDateAllowingPartialManualDataKeepsValidCompletedGames() {
        LocalDate date = LocalDate.of(2026, 6, 26);
        MatchRangeProjection missingScoreGame = projection(
                "20260626HHSK0",
                date,
                "문학",
                "SSG",
                "HH",
                null,
                null,
                2026,
                0,
                "SCHEDULED",
                LocalTime.of(18, 30));
        MatchRangeProjection completedGame = projection(
                "20260626LGKT0",
                date,
                "수원",
                "KT",
                "LG",
                2,
                5,
                2026,
                0,
                "COMPLETED",
                LocalTime.of(18, 30));
        ManualBaseballDataRequest manualDataRequest = new ManualBaseballDataRequest(
                "home.schedule",
                List.of(new ManualBaseballDataMissingItem(
                        "final_score",
                        "최종 점수",
                        "과거 경기의 최종 점수가 비어 있습니다.",
                        "home_score, away_score")),
                "다음 야구 데이터가 필요합니다: 경기 ID=20260626HHSK0",
                true);

        when(homePageTeamRepository.findAll()).thenReturn(List.of());
        when(gameRepository.findCanonicalRangeProjectionByGameDate(eq(date), anyList()))
                .thenReturn(List.of(missingScoreGame, completedGame));
        when(baseballDataIntegrityGuard.findMatchProjectionManualDataRequest("home.schedule", missingScoreGame))
                .thenReturn(manualDataRequest);
        when(baseballDataIntegrityGuard.findMatchProjectionManualDataRequest("home.schedule", completedGame))
                .thenReturn(null);

        HomePageGamesResult result = homePageGameService.getGamesByDateAllowingPartialManualData(date);

        assertThat(result.manualDataRequest()).isSameAs(manualDataRequest);
        assertThat(result.games()).hasSize(1);
        assertThat(result.games().get(0).getGameId()).isEqualTo("20260626LGKT0");
        assertThat(result.games().get(0).getGameStatus()).isEqualTo("COMPLETED");
        assertThat(result.games().get(0).getHomeScore()).isEqualTo(2);
        assertThat(result.games().get(0).getAwayScore()).isEqualTo(5);
        verify(baseballDataIntegrityGuard, never()).ensurePredictionDateMatches(eq("home.schedule"), eq(date), anyList());
    }

    @Test
    @DisplayName("예정 경기 윈도우에 행이 없으면 빈 배열을 정상 응답으로 반환한다")
    void getScheduledGamesWindow_returnsEmptyListWhenNoUpcomingGamesExist() {
        LocalDate startDate = LocalDate.of(2026, 4, 13);
        LocalDate endDate = startDate.plusDays(7);

        when(gameRepository.findScheduledWindowProjectionByDateRange(
                eq(startDate),
                eq(endDate),
                anyCollection(),
                anyList())).thenReturn(List.of());

        List<HomePageScheduledGameDto> scheduledGames = homePageGameService.getScheduledGamesWindow(startDate, endDate);

        assertThat(scheduledGames).isEmpty();
        verifyNoInteractions(baseballDataIntegrityGuard);
    }

    @Test
    @DisplayName("예정 경기 윈도우는 projection query를 사용하고 full GameEntity 조회를 피한다")
    void getScheduledGamesWindowUsesProjectionQueryWithoutFullEntityLoad() {
        LocalDate startDate = LocalDate.of(2026, 4, 13);
        LocalDate endDate = startDate.plusDays(7);
        MatchRangeProjection projection = projection(
                "20260414NCKT0",
                LocalDate.of(2026, 4, 14),
                "창원",
                "NC",
                "KT",
                null,
                null,
                2026,
                0,
                "SCHEDULED",
                LocalTime.of(18, 30));
        GameEntity legacyEntity = GameEntity.builder()
                .id(1L)
                .gameId("20260414NCKT0")
                .gameDate(LocalDate.of(2026, 4, 14))
                .homeTeam("NC")
                .awayTeam("KT")
                .gameStatus("SCHEDULED")
                .stadium("창원")
                .build();

        when(homePageTeamRepository.findAll()).thenReturn(List.of());
        lenient().when(gameRepository.findScheduledWindowProjectionByDateRange(
                        eq(startDate),
                        eq(endDate),
                        anyCollection(),
                        anyList()))
                .thenReturn(List.of(projection));
        lenient().when(gameRepository.findScheduledGamesByDateRange(
                        eq(startDate),
                        eq(endDate),
                        anyCollection()))
                .thenReturn(List.of(legacyEntity));

        List<HomePageScheduledGameDto> scheduledGames = homePageGameService.getScheduledGamesWindow(startDate, endDate);

        assertThat(scheduledGames).hasSize(1);
        assertThat(scheduledGames.get(0).getGameId()).isEqualTo("20260414NCKT0");
        assertThat(scheduledGames.get(0).getSourceDate()).isEqualTo("2026-04-14");
        assertThat(scheduledGames.get(0).getTime()).isEqualTo("18:30");
        verify(gameRepository).findScheduledWindowProjectionByDateRange(
                eq(startDate),
                eq(endDate),
                anyCollection(),
                anyList());
        verify(gameRepository, never()).findScheduledGamesByDateRange(
                eq(startDate),
                eq(endDate),
                anyCollection());
    }

    @Test
    @DisplayName("선택한 날짜에 경기가 없어도 이전/다음 경기일 네비게이션을 계산한다")
    void getScheduleNavigation_returnsAdjacentDatesWithoutSameDayGames() {
        LocalDate selectedDate = LocalDate.of(2026, 4, 13);
        LocalDate prevDate = LocalDate.of(2026, 4, 12);
        LocalDate nextDate = LocalDate.of(2026, 4, 14);

        stubAdjacentDates(selectedDate, prevDate, nextDate);

        ScheduleNavigationDto navigation = homePageGameService.getScheduleNavigation(selectedDate);

        assertThat(navigation.getPrevGameDate()).isEqualTo(prevDate);
        assertThat(navigation.getNextGameDate()).isEqualTo(nextDate);
        assertThat(navigation.isHasPrev()).isTrue();
        assertThat(navigation.isHasNext()).isTrue();
        verifyNoInteractions(baseballDataIntegrityGuard);
        verify(gameRepository, never()).findPrevGameDate(selectedDate);
        verify(gameRepository, never()).findNextGameDate(selectedDate);
    }

    @Test
    @DisplayName("홈 일정은 옛 팀 코드(HT/OB/SK/WO) 경기도 조회하고 canonical 코드와 팀 이름으로 응답한다")
    void getGamesByDate_includesLegacyTeamCodeGamesAndNormalizesCodes() {
        LocalDate date = LocalDate.of(2026, 10, 12);
        MatchRangeProjection canonicalGame = projection(
                "20261012KTSS0", date, "대구", "SS", "KT", 2, 4, 202603, null, "COMPLETED", null);
        MatchRangeProjection kiaGame = projection(
                "20261012LGHT0", date, "광주", "HT", "LG", 4, 2, 202603, null, "COMPLETED", null);
        MatchRangeProjection doosanGame = projection(
                "20261012LTOB0", date, "잠실", "OB", "LT", 4, 7, 202603, null, "COMPLETED", null);
        MatchRangeProjection ssgKiwoomGame = projection(
                "20261012WOSK0", date, "문학", "SK", "WO", 1, 0, 202603, null, "COMPLETED", null);

        when(homePageTeamRepository.findAll()).thenReturn(List.of());
        when(gameRepository.findCanonicalRangeProjectionByGameDate(eq(date), anyList()))
                .thenReturn(List.of(canonicalGame, kiaGame, doosanGame, ssgKiwoomGame));

        List<HomePageGameDto> games = homePageGameService.getGamesByDate(date);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> teamCodes = ArgumentCaptor.forClass(List.class);
        verify(gameRepository).findCanonicalRangeProjectionByGameDate(eq(date), teamCodes.capture());
        assertThat(teamCodes.getValue())
                .contains("SS", "LT", "LG", "DB", "KIA", "KH", "HH", "SSG", "NC", "KT")
                .contains("HT", "OB", "SK", "WO");

        assertThat(games).extracting(HomePageGameDto::getGameId)
                .containsExactly("20261012KTSS0", "20261012LGHT0", "20261012LTOB0", "20261012WOSK0");
        assertThat(games).extracting(HomePageGameDto::getHomeTeam)
                .containsExactly("SS", "KIA", "DB", "SSG");
        assertThat(games).extracting(HomePageGameDto::getAwayTeam)
                .containsExactly("KT", "LG", "LT", "KH");
        assertThat(games.get(1).getHomeTeamFull()).isEqualTo("KIA 타이거즈");
        assertThat(games.get(2).getHomeTeamFull()).isEqualTo("두산 베어스");
        assertThat(games.get(3).getHomeTeamFull()).isEqualTo("SSG 랜더스");
        assertThat(games.get(3).getAwayTeamFull()).isEqualTo("키움 히어로즈");
        // teams 테이블이 비어 있어도 경기마다 다시 조회하지 않는다.
        verify(homePageTeamRepository, times(1)).findAll();
    }

    @Test
    @DisplayName("홈 일정은 같은 날 일부 경기만 수동 데이터가 필요하면 그 경기만 빼고 반환한다")
    void getGamesByDate_skipsOnlyGamesThatNeedManualData() {
        LocalDate date = LocalDate.of(2026, 10, 18);
        MatchRangeProjection blocked = projection(
                "20261018LGHT0", date, "광주", "HT", "LG", null, null, 202604, null, "SCHEDULED", null);
        MatchRangeProjection valid = projection(
                "20261018KTSS0", date, "대구", "SS", "KT", 3, 2, 202604, null, "COMPLETED", null);
        ManualBaseballDataRequest manualDataRequest = new ManualBaseballDataRequest(
                "home.schedule",
                List.of(new ManualBaseballDataMissingItem(
                        "final_score", "최종 점수", "과거 경기의 최종 점수가 비어 있습니다.", "home_score, away_score")),
                "다음 야구 데이터가 필요합니다: 경기 ID=20261018LGHT0",
                true);

        when(homePageTeamRepository.findAll()).thenReturn(List.of());
        when(gameRepository.findCanonicalRangeProjectionByGameDate(eq(date), anyList()))
                .thenReturn(List.of(blocked, valid));
        org.mockito.Mockito.doThrow(new com.example.kbo.validation.ManualBaseballDataRequiredException(manualDataRequest))
                .when(baseballDataIntegrityGuard)
                .ensurePredictionDateMatches(eq("home.schedule"), eq(date), anyList());
        when(baseballDataIntegrityGuard.findMatchProjectionManualDataRequest("home.schedule", blocked))
                .thenReturn(manualDataRequest);
        when(baseballDataIntegrityGuard.findMatchProjectionManualDataRequest("home.schedule", valid))
                .thenReturn(null);

        List<HomePageGameDto> games = homePageGameService.getGamesByDate(date);

        assertThat(games).extracting(HomePageGameDto::getGameId).containsExactly("20261018KTSS0");
    }

    @Test
    @DisplayName("bootstrap partial 조회도 옛 팀 코드 경기를 포함한다")
    void getGamesByDateAllowingPartialManualData_includesLegacyTeamCodeGames() {
        LocalDate date = LocalDate.of(2026, 10, 18);
        MatchRangeProjection kiaGame = projection(
                "20261018LGHT0", date, "광주", "HT", "LG", null, null, 202604, null, "SCHEDULED", null);

        when(homePageTeamRepository.findAll()).thenReturn(List.of());
        when(gameRepository.findCanonicalRangeProjectionByGameDate(
                eq(date),
                org.mockito.ArgumentMatchers.argThat(codes -> codes != null && codes.contains("HT"))))
                .thenReturn(List.of(kiaGame));

        HomePageGamesResult result = homePageGameService.getGamesByDateAllowingPartialManualData(date);

        assertThat(result.games()).extracting(HomePageGameDto::getGameId).containsExactly("20261018LGHT0");
        assertThat(result.games().get(0).getHomeTeam()).isEqualTo("KIA");
    }

    @Test
    @DisplayName("예정 경기 윈도우도 옛 팀 코드 경기를 조회한다")
    void getScheduledGamesWindow_includesLegacyTeamCodes() {
        LocalDate startDate = LocalDate.of(2026, 10, 19);
        LocalDate endDate = startDate.plusDays(7);
        MatchRangeProjection game = projection(
                "20261020HTLG0", LocalDate.of(2026, 10, 20), "잠실", "LG", "HT",
                null, null, 202604, null, "SCHEDULED", LocalTime.of(18, 30));

        when(homePageTeamRepository.findAll()).thenReturn(List.of());
        when(gameRepository.findScheduledWindowProjectionByDateRange(
                eq(startDate),
                eq(endDate),
                anyCollection(),
                org.mockito.ArgumentMatchers.argThat(codes -> codes != null && codes.contains("HT"))))
                .thenReturn(List.of(game));

        List<HomePageScheduledGameDto> scheduledGames = homePageGameService.getScheduledGamesWindow(startDate, endDate);

        assertThat(scheduledGames).hasSize(1);
        assertThat(scheduledGames.get(0).getAwayTeam()).isEqualTo("KIA");
        assertThat(scheduledGames.get(0).getAwayTeamFull()).isEqualTo("KIA 타이거즈");
    }

    @Test
    @DisplayName("예정 경기 윈도우는 일부 경기만 수동 데이터가 필요하면 그 경기만 빼고 반환한다")
    void getScheduledGamesWindow_skipsOnlyGamesThatNeedManualData() {
        LocalDate startDate = LocalDate.of(2026, 10, 18);
        LocalDate endDate = startDate.plusDays(7);
        MatchRangeProjection blocked = projection(
                "20261018LGHT0", startDate, "광주", "HT", "LG", null, null, 202604, null, "SCHEDULED", null);
        MatchRangeProjection valid = projection(
                "20261020HTLG0", LocalDate.of(2026, 10, 20), "잠실", "LG", "HT",
                null, null, 202604, null, "SCHEDULED", LocalTime.of(18, 30));
        ManualBaseballDataRequest manualDataRequest = new ManualBaseballDataRequest(
                "home.scheduled_window",
                List.of(new ManualBaseballDataMissingItem(
                        "final_score", "최종 점수", "과거 경기의 최종 점수가 비어 있습니다.", "home_score, away_score")),
                "다음 야구 데이터가 필요합니다: 경기 ID=20261018LGHT0",
                true);

        when(homePageTeamRepository.findAll()).thenReturn(List.of());
        when(gameRepository.findScheduledWindowProjectionByDateRange(
                eq(startDate), eq(endDate), anyCollection(), anyList()))
                .thenReturn(List.of(blocked, valid));
        org.mockito.Mockito.doThrow(new com.example.kbo.validation.ManualBaseballDataRequiredException(manualDataRequest))
                .when(baseballDataIntegrityGuard)
                .ensurePredictionRangeMatches(eq("home.scheduled_window"), anyList());
        when(baseballDataIntegrityGuard.findMatchProjectionManualDataRequest("home.scheduled_window", blocked))
                .thenReturn(manualDataRequest);
        when(baseballDataIntegrityGuard.findMatchProjectionManualDataRequest("home.scheduled_window", valid))
                .thenReturn(null);

        List<HomePageScheduledGameDto> scheduledGames = homePageGameService.getScheduledGamesWindow(startDate, endDate);

        assertThat(scheduledGames).extracting(HomePageScheduledGameDto::getGameId).containsExactly("20261020HTLG0");
        assertThat(scheduledGames.get(0).getAwayTeam()).isEqualTo("KIA");
    }

    @Test
    @DisplayName("예정 경기 윈도우의 모든 경기가 수동 데이터가 필요하면 기존 예외를 유지한다")
    void getScheduledGamesWindow_keepsManualDataExceptionWhenEveryGameIsBlocked() {
        LocalDate startDate = LocalDate.of(2026, 10, 18);
        LocalDate endDate = startDate.plusDays(7);
        MatchRangeProjection blocked = projection(
                "20261018LGHT0", startDate, "광주", "HT", "LG", null, null, 202604, null, "SCHEDULED", null);
        ManualBaseballDataRequest manualDataRequest = new ManualBaseballDataRequest(
                "home.scheduled_window",
                List.of(new ManualBaseballDataMissingItem(
                        "final_score", "최종 점수", "과거 경기의 최종 점수가 비어 있습니다.", "home_score, away_score")),
                "다음 야구 데이터가 필요합니다: 경기 ID=20261018LGHT0",
                true);

        when(gameRepository.findScheduledWindowProjectionByDateRange(
                eq(startDate), eq(endDate), anyCollection(), anyList()))
                .thenReturn(List.of(blocked));
        org.mockito.Mockito.doThrow(new com.example.kbo.validation.ManualBaseballDataRequiredException(manualDataRequest))
                .when(baseballDataIntegrityGuard)
                .ensurePredictionRangeMatches(eq("home.scheduled_window"), anyList());
        when(baseballDataIntegrityGuard.findMatchProjectionManualDataRequest("home.scheduled_window", blocked))
                .thenReturn(manualDataRequest);

        com.example.kbo.validation.ManualBaseballDataRequiredException exception = org.junit.jupiter.api.Assertions.assertThrows(
                com.example.kbo.validation.ManualBaseballDataRequiredException.class,
                () -> homePageGameService.getScheduledGamesWindow(startDate, endDate));

        assertThat(exception.getData()).isEqualTo(manualDataRequest);
    }

    @Test
    @DisplayName("scope 미지정/all navigation은 bootstrap navigation과 같은 이전/다음 경기일을 돌려준다")
    void getScopedNavigation_allScopeMatchesBootstrapNavigation() {
        LocalDate selectedDate = LocalDate.of(2026, 10, 19);
        LocalDate prevDate = LocalDate.of(2026, 10, 18);
        LocalDate nextDate = LocalDate.of(2026, 10, 20);
        stubAdjacentDates(selectedDate, prevDate, nextDate);
        stubAdjacentDates(selectedDate.plusDays(1), prevDate, nextDate);

        ScheduleNavigationDto bootstrapNavigation = homePageGameService.getScheduleNavigation(selectedDate);
        HomeScopedNavigationDto defaultNavigation = homePageGameService.getScopedNavigation(selectedDate, null, null);
        HomeScopedNavigationDto allNavigation = homePageGameService.getScopedNavigation(selectedDate, "ALL", 2026);

        for (HomeScopedNavigationDto navigation : List.of(defaultNavigation, allNavigation)) {
            assertThat(navigation.getPrevGameDate()).isEqualTo(bootstrapNavigation.getPrevGameDate().toString());
            assertThat(navigation.getNextGameDate()).isEqualTo(bootstrapNavigation.getNextGameDate().toString());
            assertThat(navigation.isHasNext()).isTrue();
            // 선택한 날짜에 경기가 없으면 다음 경기일로 이동한다.
            assertThat(navigation.getResolvedDate()).isEqualTo("2026-10-20");
        }
        verify(gameRepository, never()).findNextScopedGameDate(any(), org.mockito.ArgumentMatchers.anyInt(), anyCollection(), anyCollection());
    }

    @Test
    @DisplayName("all navigation은 선택한 날짜에 경기가 있으면 그 날짜를 resolvedDate로 쓴다")
    void getScopedNavigation_allScopeResolvesToSelectedDateWhenGamesExist() {
        LocalDate selectedDate = LocalDate.of(2026, 10, 18);
        stubAdjacentDates(selectedDate, LocalDate.of(2026, 10, 15), LocalDate.of(2026, 10, 20));
        stubAdjacentDates(selectedDate.plusDays(1), selectedDate, LocalDate.of(2026, 10, 20));

        HomeScopedNavigationDto navigation = homePageGameService.getScopedNavigation(selectedDate, "all", null);

        assertThat(navigation.getResolvedDate()).isEqualTo("2026-10-18");
        assertThat(navigation.getPrevGameDate()).isEqualTo("2026-10-15");
        assertThat(navigation.getNextGameDate()).isEqualTo("2026-10-20");
    }

    @Test
    @DisplayName("regular scope navigation은 기존처럼 정규시즌 기준을 유지한다")
    void getScopedNavigation_regularScopeKeepsLeagueFilter() {
        LocalDate selectedDate = LocalDate.of(2026, 10, 19);
        when(gameRepository.findScopedGameDateOnOrAfter(eq(selectedDate), eq(2026), anyCollection(), anyCollection()))
                .thenReturn(Optional.empty());
        when(gameRepository.findNextScopedGameDate(any(), eq(2026), anyCollection(), anyCollection()))
                .thenReturn(Optional.empty());
        when(gameRepository.findPrevScopedGameDate(any(), eq(2026), anyCollection(), anyCollection()))
                .thenReturn(Optional.of(LocalDate.of(2026, 10, 5)));

        HomeScopedNavigationDto navigation = homePageGameService.getScopedNavigation(selectedDate, "regular", null);

        assertThat(navigation.getResolvedDate()).isEqualTo("2026-10-05");
        verify(gameRepository, never()).findCanonicalAdjacentGameDates(any(), anyList());
    }

    private void stubAdjacentDates(LocalDate date, LocalDate prevDate, LocalDate nextDate) {
        CanonicalAdjacentGameDatesProjection adjacentDates = mock(CanonicalAdjacentGameDatesProjection.class);
        lenient().when(adjacentDates.getPrevDate()).thenReturn(prevDate);
        lenient().when(adjacentDates.getNextDate()).thenReturn(nextDate);
        when(gameRepository.findCanonicalAdjacentGameDates(
                eq(date),
                org.mockito.ArgumentMatchers.argThat(codes -> codes != null && codes.contains("HT"))))
                .thenReturn(adjacentDates);
    }

    private MatchRangeProjection projection(
            String gameId,
            LocalDate gameDate,
            String stadium,
            String homeTeam,
            String awayTeam,
            Integer homeScore,
            Integer awayScore,
            Integer seasonId,
            Integer rawLeagueTypeCode,
            String gameStatus,
            LocalTime startTime) {
        return new TestMatchRangeProjection(
                gameId,
                gameDate,
                stadium,
                homeTeam,
                awayTeam,
                homeScore,
                awayScore,
                false,
                null,
                null,
                seasonId,
                rawLeagueTypeCode,
                null,
                gameStatus,
                startTime);
    }

    private record TestMatchRangeProjection(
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
