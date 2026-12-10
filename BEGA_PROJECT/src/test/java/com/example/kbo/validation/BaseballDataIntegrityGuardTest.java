package com.example.kbo.validation;

import com.example.kbo.entity.GameEntity;
import com.example.kbo.entity.GameSummaryEntity;
import com.example.kbo.repository.GameRepository;
import com.example.kbo.repository.MatchRangeProjection;
import com.example.kbo.repository.SeasonInfoProjection;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BaseballDataIntegrityGuardTest {

    @Mock
    private GameRepository gameRepository;

    /**
     * 2026-05-20T00:30+09:00 == 2026-05-19T15:30Z.
     * UTC 기준으로는 아직 2026-05-19이지만 KST 기준 오늘은 2026-05-20이므로 타임존 고정까지 함께 검증한다.
     */
    private static final Clock KST_EARLY_MORNING_CLOCK =
            Clock.fixed(Instant.parse("2026-05-19T15:30:00Z"), ZoneOffset.UTC);
    private static final LocalDate TODAY_KST = LocalDate.of(2026, 5, 20);

    private BaseballDataIntegrityGuard baseballDataIntegrityGuard;

    @BeforeEach
    void setUp() {
        baseballDataIntegrityGuard = new BaseballDataIntegrityGuard(gameRepository);
        baseballDataIntegrityGuard.setClock(KST_EARLY_MORNING_CLOCK);
    }

    @Test
    @DisplayName("홈 일정 row가 있지만 시즌 문맥이 비어 있으면 수동 데이터 요청 계약을 유지한다")
    void ensureHomeGamesByDateThrowsWhenReturnedRowMissesSeasonContext() {
        LocalDate gameDate = LocalDate.of(2026, 4, 14);
        GameEntity invalidGame = GameEntity.builder()
                .gameId("20260414LGKT0")
                .gameDate(gameDate)
                .homeTeam("LG")
                .awayTeam("KT")
                .seasonId(null)
                .gameStatus("SCHEDULED")
                .build();

        assertThatThrownBy(() -> baseballDataIntegrityGuard.ensureHomeGamesByDate(
                "home.schedule",
                gameDate,
                java.util.List.of(invalidGame)))
                .isInstanceOf(ManualBaseballDataRequiredException.class)
                .satisfies((throwable) -> {
                    ManualBaseballDataRequiredException exception = (ManualBaseballDataRequiredException) throwable;
                    assertThat(exception.getCode()).isEqualTo(ManualBaseballDataRequiredException.CODE);
                    assertThat(exception.getData()).isInstanceOf(ManualBaseballDataRequest.class);
                    ManualBaseballDataRequest request = (ManualBaseballDataRequest) exception.getData();
                    assertThat(request.scope()).isEqualTo("home.schedule");
                    assertThat(request.missingItems()).extracting(ManualBaseballDataMissingItem::key)
                            .contains("season_league_context");
                    assertThat(request.blocking()).isTrue();
                });
    }

    @Test
    @DisplayName("과거 경기 row의 상태와 최종 점수가 비어 있으면 수동 데이터 요청 계약을 유지한다")
    void ensurePredictionDateMatchesThrowsWhenPastGameStatusAndScoreMissing() {
        LocalDate gameDate = TODAY_KST.minusDays(1);
        MatchRangeProjection invalidMatch = mock(MatchRangeProjection.class);
        when(invalidMatch.getGameId()).thenReturn("20260426KTSK0");
        when(invalidMatch.getGameDate()).thenReturn(gameDate);
        when(invalidMatch.getHomeTeam()).thenReturn("KT");
        when(invalidMatch.getAwayTeam()).thenReturn("SSG");
        when(invalidMatch.getSeasonId()).thenReturn(gameDate.getYear());
        when(invalidMatch.getRawLeagueTypeCode()).thenReturn(0);
        when(invalidMatch.getGameStatus()).thenReturn("SCHEDULED");
        when(invalidMatch.getHomeScore()).thenReturn(null);
        when(invalidMatch.getAwayScore()).thenReturn(null);

        assertThatThrownBy(() -> baseballDataIntegrityGuard.ensurePredictionDateMatches(
                "prediction.matches_by_date",
                gameDate,
                List.of(invalidMatch)))
                .isInstanceOf(ManualBaseballDataRequiredException.class)
                .satisfies((throwable) -> {
                    ManualBaseballDataRequiredException exception = (ManualBaseballDataRequiredException) throwable;
                    ManualBaseballDataRequest request = (ManualBaseballDataRequest) exception.getData();
                    assertThat(request.scope()).isEqualTo("prediction.matches_by_date");
                    assertThat(request.missingItems()).extracting(ManualBaseballDataMissingItem::key)
                            .contains("game_status", "final_score");
                    assertThat(request.blocking()).isTrue();
                });
    }

    @Test
    @DisplayName("완료 경기 주요 기록이 비어 있으면 수동 데이터 요청 계약을 반환한다")
    void ensurePredictionGameSummaryRecordsThrowsWhenCompletedGameSummaryMissing() {
        LocalDate gameDate = TODAY_KST.minusDays(1);

        assertThatThrownBy(() -> baseballDataIntegrityGuard.ensurePredictionGameSummaryRecords(
                "prediction.game_detail.summary",
                "20260419HHLT0",
                gameDate,
                "COMPLETED",
                8,
                3,
                List.of()))
                .isInstanceOf(ManualBaseballDataRequiredException.class)
                .satisfies((throwable) -> {
                    ManualBaseballDataRequiredException exception = (ManualBaseballDataRequiredException) throwable;
                    assertThat(exception.getCode()).isEqualTo(ManualBaseballDataRequiredException.CODE);
                    ManualBaseballDataRequest request = (ManualBaseballDataRequest) exception.getData();
                    assertThat(request.scope()).isEqualTo("prediction.game_detail.summary");
                    assertThat(request.missingItems()).extracting(ManualBaseballDataMissingItem::key)
                            .containsExactly("game_summary");
                    assertThat(request.blocking()).isTrue();
                });
    }

    @Test
    @DisplayName("완료 경기 주요 기록이 내부 구조화 데이터뿐이면 수동 데이터 요청 계약을 반환한다")
    void ensurePredictionGameSummaryRecordsThrowsWhenCompletedGameSummaryIsNotDisplayable() {
        LocalDate gameDate = TODAY_KST.minusDays(1);
        List<GameSummaryEntity> summaries = List.of(
                GameSummaryEntity.builder()
                        .gameId("20260419HHLT0")
                        .summaryType("리뷰_WPA")
                        .playerName("기록")
                        .detailText("{\"game_id\":\"20260419HHLT0\"}")
                        .build(),
                GameSummaryEntity.builder()
                        .gameId("20260419HHLT0")
                        .summaryType("기타")
                        .detailText("[{\"inning\":\"5회말\"}]")
                        .build());

        assertThatThrownBy(() -> baseballDataIntegrityGuard.ensurePredictionGameSummaryRecords(
                "prediction.game_detail.summary",
                "20260419HHLT0",
                gameDate,
                "COMPLETED",
                8,
                3,
                summaries))
                .isInstanceOf(ManualBaseballDataRequiredException.class)
                .satisfies((throwable) -> {
                    ManualBaseballDataRequiredException exception = (ManualBaseballDataRequiredException) throwable;
                    ManualBaseballDataRequest request = (ManualBaseballDataRequest) exception.getData();
                    assertThat(request.missingItems()).extracting(ManualBaseballDataMissingItem::reason)
                            .containsExactly("주요 기록 row가 표시 가능한 형식이 아니거나 내부 구조화 데이터만 포함합니다.");
                });
    }

    @Test
    @DisplayName("예정 경기는 주요 기록이 없어도 수동 데이터 요청으로 막지 않는다")
    void ensurePredictionGameSummaryRecordsAllowsFutureScheduledGameWithoutSummary() {
        assertThatCode(() -> baseballDataIntegrityGuard.ensurePredictionGameSummaryRecords(
                "prediction.game_detail.summary",
                "20260419HHLT0",
                TODAY_KST.plusDays(1),
                "SCHEDULED",
                null,
                null,
                List.of()))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("경기 ID 목록 검증은 일괄 조회를 사용하고 요청 순서를 유지한다")
    void requireValidGamesUsesBatchLookupAndPreservesRequestOrder() {
        LocalDate gameDate = TODAY_KST.plusDays(1);
        GameEntity first = validGame("GAME-1", gameDate);
        GameEntity second = validGame("GAME-2", gameDate);
        SeasonInfoProjection seasonInfo = seasonInfo(gameDate.getYear());
        when(gameRepository.findByGameIdIn(List.of("GAME-1", "GAME-2"))).thenReturn(List.of(second, first));
        when(gameRepository.findSeasonInfoBySeasonId(gameDate.getYear())).thenReturn(Optional.of(seasonInfo));

        List<GameEntity> games = baseballDataIntegrityGuard.requireValidGames(
                "prediction.live_summary",
                List.of("GAME-1", "GAME-2"));

        assertThat(games).containsExactly(first, second);
        verify(gameRepository).findByGameIdIn(List.of("GAME-1", "GAME-2"));
    }

    @Test
    @DisplayName("경기 ID 목록 검증은 누락 row를 기존 수동 데이터 요청 계약으로 반환한다")
    void requireValidGamesThrowsManualDataRequestWhenAnyGameIsMissing() {
        LocalDate gameDate = TODAY_KST.plusDays(1);
        GameEntity first = validGame("GAME-1", gameDate);
        SeasonInfoProjection seasonInfo = seasonInfo(gameDate.getYear());
        when(gameRepository.findByGameIdIn(List.of("GAME-1", "GAME-MISSING"))).thenReturn(List.of(first));
        when(gameRepository.findSeasonInfoBySeasonId(gameDate.getYear())).thenReturn(Optional.of(seasonInfo));

        assertThatThrownBy(() -> baseballDataIntegrityGuard.requireValidGames(
                "prediction.live_summary",
                List.of("GAME-1", "GAME-MISSING")))
                .isInstanceOf(ManualBaseballDataRequiredException.class)
                .satisfies((throwable) -> {
                    ManualBaseballDataRequiredException exception = (ManualBaseballDataRequiredException) throwable;
                    ManualBaseballDataRequest request = (ManualBaseballDataRequest) exception.getData();
                    assertThat(request.scope()).isEqualTo("prediction.live_summary");
                    assertThat(request.operatorMessage()).contains("GAME-MISSING");
                    assertThat(request.missingItems()).extracting(ManualBaseballDataMissingItem::key)
                            .containsExactly("game_id", "season_league_context");
                });
    }

    @Test
    @DisplayName("과거 UNRESOLVED_MISSING 경기는 정상 API 반환을 위해 수동 데이터 예외로 차단하지 않는다")
    void ensurePredictionDateMatchesAllowsPastUnresolvedMissingWithoutScores() {
        LocalDate gameDate = TODAY_KST.minusDays(1);
        MatchRangeProjection unresolvedMatch = mock(MatchRangeProjection.class);
        when(unresolvedMatch.getGameId()).thenReturn("20260426LGKT0");
        when(unresolvedMatch.getGameDate()).thenReturn(gameDate);
        when(unresolvedMatch.getHomeTeam()).thenReturn("LG");
        when(unresolvedMatch.getAwayTeam()).thenReturn("KT");
        when(unresolvedMatch.getSeasonId()).thenReturn(gameDate.getYear());
        when(unresolvedMatch.getRawLeagueTypeCode()).thenReturn(0);
        when(unresolvedMatch.getGameStatus()).thenReturn("UNRESOLVED_MISSING");
        when(unresolvedMatch.getHomeScore()).thenReturn(null);
        when(unresolvedMatch.getAwayScore()).thenReturn(null);
        SeasonInfoProjection seasonInfo = seasonInfo(gameDate.getYear());
        when(gameRepository.findSeasonInfoBySeasonId(gameDate.getYear()))
                .thenReturn(Optional.of(seasonInfo));

        assertThatCode(() -> baseballDataIntegrityGuard.ensurePredictionDateMatches(
                "home.schedule",
                gameDate,
                List.of(unresolvedMatch)))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("UNRESOLVED_MISSING 경기는 점수가 우연히 존재하더라도 경기 주요 기록을 요구하지 않는다")
    void ensurePredictionGameSummaryRecordsAllowsUnresolvedMissingEvenWithScores() {
        LocalDate gameDate = TODAY_KST.minusDays(1);

        assertThatCode(() -> baseballDataIntegrityGuard.ensurePredictionGameSummaryRecords(
                "prediction.game_detail.summary",
                "20260426LGKT0",
                gameDate,
                "UNRESOLVED_MISSING",
                0,
                0,
                List.of()))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("존재하지 않는 경기와 UNRESOLVED_MISSING 경기를 구분한다")
    void requireValidGameDistinguishesMissingGameFromUnresolvedMissing() {
        LocalDate gameDate = TODAY_KST.minusDays(1);
        GameEntity unresolved = GameEntity.builder()
                .gameId("20260426LGKT0")
                .gameDate(gameDate)
                .homeTeam("LG")
                .awayTeam("KT")
                .seasonId(gameDate.getYear())
                .gameStatus("UNRESOLVED_MISSING")
                .build();
        SeasonInfoProjection seasonInfo = seasonInfo(gameDate.getYear());

        when(gameRepository.findByGameId("20260426NONE0")).thenReturn(Optional.empty());
        when(gameRepository.findByGameId("20260426LGKT0")).thenReturn(Optional.of(unresolved));
        when(gameRepository.findSeasonInfoBySeasonId(gameDate.getYear())).thenReturn(Optional.of(seasonInfo));

        assertThatThrownBy(() -> baseballDataIntegrityGuard.requireValidGame("prediction.game_detail", "20260426NONE0"))
                .isInstanceOf(ManualBaseballDataRequiredException.class);
        assertThat(baseballDataIntegrityGuard.requireValidGame("prediction.game_detail", "20260426LGKT0"))
                .isSameAs(unresolved);
    }

    private GameEntity validGame(String gameId, LocalDate gameDate) {
        return GameEntity.builder()
                .gameId(gameId)
                .gameDate(gameDate)
                .homeTeam("LG")
                .awayTeam("KT")
                .seasonId(gameDate.getYear())
                .gameStatus("SCHEDULED")
                .build();
    }

    private SeasonInfoProjection seasonInfo(int seasonYear) {
        SeasonInfoProjection seasonInfo = mock(SeasonInfoProjection.class);
        when(seasonInfo.getSeasonYear()).thenReturn(seasonYear);
        when(seasonInfo.getLeagueTypeCode()).thenReturn(0);
        return seasonInfo;
    }
}
