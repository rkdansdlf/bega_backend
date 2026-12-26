package com.example.prediction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import com.example.common.exception.NotFoundBusinessException;
import com.example.homepage.HomePageTeamRankingDto;
import com.example.homepage.HomePageTeamRankingService;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class RankingPredictionAccuracyServiceTest {

    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.parse("2026-07-15T09:00:00Z"), ZoneId.of("Asia/Seoul"));

    @Mock
    private RankingPredictionRepository rankingPredictionRepository;

    @Mock
    private HomePageTeamRankingService homePageTeamRankingService;

    @InjectMocks
    private RankingPredictionAccuracyService service;

    @Test
    @DisplayName("예측 순위와 실제 KBO 순위를 비교해 정적중·근접적중·가을야구 적중과 점수를 계산한다")
    void getMyAccuracyComparison_computesMetrics() {
        RankingPrediction prediction = new RankingPrediction(
                "42",
                2026,
                List.of("LG", "OB", "SS", "HT", "KT"));
        List<HomePageTeamRankingDto> actual = List.of(
                HomePageTeamRankingDto.builder().rank(1).teamId("LG").teamName("LG 트윈스").build(),
                HomePageTeamRankingDto.builder().rank(3).teamId("DB").teamName("두산 베어스").build(),
                HomePageTeamRankingDto.builder().rank(2).teamId("SS").teamName("삼성 라이온즈").build(),
                HomePageTeamRankingDto.builder().rank(4).teamId("KIA").teamName("KIA 타이거즈").build(),
                HomePageTeamRankingDto.builder().rank(7).teamId("KT").teamName("KT 위즈").build());

        when(rankingPredictionRepository.findByUserIdAndSeasonYear("42", 2026))
                .thenReturn(Optional.of(prediction));
        when(homePageTeamRankingService.getTeamRankings(eq(2026), any(Clock.class)))
                .thenReturn(actual);

        RankingPredictionAccuracyDto result =
                service.getMyAccuracyComparison("42", 2026, FIXED_CLOCK);

        assertThat(result.getTotalTeams()).isEqualTo(5);
        assertThat(result.getRankedTeams()).isEqualTo(5);
        assertThat(result.getExactMatchCount()).isEqualTo(2);
        assertThat(result.getWithinOneRankCount()).isEqualTo(4);
        assertThat(result.getPlayoffMatchCount()).isEqualTo(4);
        assertThat(result.getTotalAbsoluteError()).isEqualTo(4);
        assertThat(result.getAverageRankError()).isEqualTo(0.8);
        assertThat(result.getAccuracyScore()).isEqualTo(86);
        assertThat(result.getGradeLabel()).isEqualTo("야구 예언가");
        assertThat(result.getShareSummary()).contains("86점 (야구 예언가)").contains("정적중 2팀");
        assertThat(result.getComparisons().get(1).getTeamId()).isEqualTo("DB");
        assertThat(result.getComparisons().get(1).getRankDiff()).isEqualTo(-1);
        assertThat(result.getComparisons().get(2).getRankDiff()).isEqualTo(1);
    }

    @Test
    @DisplayName("실제 시즌 순위가 아직 없으면 집계 대기 상태를 반환한다")
    void getMyAccuracyComparison_whenNoLiveStandings_returnsPendingState() {
        RankingPrediction prediction = new RankingPrediction("42", 2026, List.of("LG", "SS"));
        when(rankingPredictionRepository.findByUserIdAndSeasonYear("42", 2026))
                .thenReturn(Optional.of(prediction));
        when(homePageTeamRankingService.getTeamRankings(eq(2026), any(Clock.class)))
                .thenReturn(List.of());

        RankingPredictionAccuracyDto result =
                service.getMyAccuracyComparison("42", 2026, FIXED_CLOCK);

        assertThat(result.getRankedTeams()).isZero();
        assertThat(result.getAccuracyScore()).isZero();
        assertThat(result.getGradeLabel()).isEqualTo("순위 집계 대기");
    }

    @Test
    @DisplayName("저장된 예측이 없으면 NotFoundBusinessException을 던진다")
    void getMyAccuracyComparison_whenMissingPrediction_throwsNotFound() {
        when(rankingPredictionRepository.findByUserIdAndSeasonYear("99", 2026))
                .thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.getMyAccuracyComparison("99", 2026, FIXED_CLOCK))
                .isInstanceOf(NotFoundBusinessException.class);
    }
}
