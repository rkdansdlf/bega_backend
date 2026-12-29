package com.example.leaderboard.service;

import com.example.leaderboard.dto.WeeklyPredictionRecapDto;
import com.example.leaderboard.entity.ScoreEvent;
import com.example.leaderboard.entity.UserScore;
import com.example.leaderboard.repository.ScoreEventRepository;
import com.example.leaderboard.repository.UserScoreRepository;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;

@ExtendWith(MockitoExtension.class)
class WeeklyPredictionRecapServiceTest {

    @Mock
    private UserScoreRepository userScoreRepository;
    @Mock
    private ScoreEventRepository scoreEventRepository;

    private WeeklyPredictionRecapService service;

    @BeforeEach
    void setUp() {
        service = new WeeklyPredictionRecapService(userScoreRepository, scoreEventRepository);
    }

    @Test
    void getMyWeeklyRecap_aggregatesEventsAndComputesRankGain() {
        Long userId = 10L;
        UserScore userScore = UserScore.builder()
                .userId(userId)
                .totalScore(1200L)
                .weeklyScore(350L)
                .currentStreak(3)
                .maxStreak(5)
                .correctPredictions(18)
                .totalPredictions(25)
                .build();
        List<ScoreEvent> events = List.of(
                ScoreEvent.builder().userId(userId).eventType(ScoreEvent.EventType.CORRECT_PREDICTION).finalScore(100).build(),
                ScoreEvent.builder().userId(userId).eventType(ScoreEvent.EventType.UPSET_BONUS).finalScore(50).build(),
                ScoreEvent.builder().userId(userId).eventType(ScoreEvent.EventType.PERFECT_DAY).finalScore(200).build());

        given(userScoreRepository.findByUserId(userId)).willReturn(Optional.of(userScore));
        given(scoreEventRepository.findRecentByUserId(eq(userId), any(LocalDateTime.class))).willReturn(events);
        given(userScoreRepository.findTotalRankByScore(1200L)).willReturn(40L);
        given(userScoreRepository.findTotalRankByScore(850L)).willReturn(55L);

        WeeklyPredictionRecapDto recap = service.getMyWeeklyRecap(userId, 7);

        assertThat(recap.periodDays()).isEqualTo(7);
        assertThat(recap.periodScore()).isEqualTo(350L);
        assertThat(recap.estimatedRankGain()).isEqualTo(14);
        assertThat(recap.correctPredictionCount()).isEqualTo(1);
        assertThat(recap.upsetBonusCount()).isEqualTo(1);
        assertThat(recap.perfectDayCount()).isEqualTo(1);
        assertThat(recap.overallAccuracyPercent()).isEqualTo(72.0);
        assertThat(recap.topEventLabel()).isEqualTo("퍼펙트 데이");
        assertThat(recap.headline()).contains("퍼펙트 데이");
    }

    @Test
    void getMyWeeklyRecap_doesNotCountSelfAsOvertakenUser() {
        Long userId = 1L;
        UserScore onlyUser = UserScore.builder().userId(userId).totalScore(100L).build();
        List<ScoreEvent> events = List.of(ScoreEvent.builder()
                .userId(userId).eventType(ScoreEvent.EventType.CORRECT_PREDICTION).finalScore(100).build());

        given(userScoreRepository.findByUserId(userId)).willReturn(Optional.of(onlyUser));
        given(scoreEventRepository.findRecentByUserId(eq(userId), any(LocalDateTime.class))).willReturn(events);
        given(userScoreRepository.findTotalRankByScore(100L)).willReturn(1L);
        given(userScoreRepository.findTotalRankByScore(0L)).willReturn(2L);

        assertThat(service.getMyWeeklyRecap(userId, 7).estimatedRankGain()).isZero();
    }

    @Test
    void getMyWeeklyRecap_returnsStarterPayloadWhenUserHasNoScore() {
        Long userId = 20L;
        given(userScoreRepository.findByUserId(userId)).willReturn(Optional.empty());
        given(scoreEventRepository.findRecentByUserId(eq(userId), any(LocalDateTime.class))).willReturn(List.of());

        WeeklyPredictionRecapDto recap = service.getMyWeeklyRecap(userId, 7);

        assertThat(recap.currentTotalScore()).isZero();
        assertThat(recap.estimatedRankGain()).isZero();
        assertThat(recap.overallAccuracyPercent()).isZero();
        assertThat(recap.topEventLabel()).isEqualTo("예측 대기");
    }

    @Test
    void getMyWeeklyRecap_clampsRequestedDaysIntoValidRange() {
        Long userId = 30L;
        given(userScoreRepository.findByUserId(userId)).willReturn(Optional.empty());
        given(scoreEventRepository.findRecentByUserId(eq(userId), any(LocalDateTime.class))).willReturn(List.of());

        assertThat(service.getMyWeeklyRecap(userId, 0).periodDays()).isEqualTo(1);
        assertThat(service.getMyWeeklyRecap(userId, 90).periodDays()).isEqualTo(30);
    }
}
