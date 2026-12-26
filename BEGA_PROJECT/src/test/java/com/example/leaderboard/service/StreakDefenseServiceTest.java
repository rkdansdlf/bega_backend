package com.example.leaderboard.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import com.example.leaderboard.dto.PowerupInventoryDto;
import com.example.leaderboard.dto.StreakDefenseSummaryDto;
import com.example.leaderboard.dto.UserStatsDto;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class StreakDefenseServiceTest {

    @Mock
    private LeaderboardService leaderboardService;

    @Mock
    private PowerupService powerupService;

    @InjectMocks
    private StreakDefenseService service;

    @Test
    @DisplayName("3연승 이상이고 골든 글러브를 보유 중이면 연승 방어 추천을 반환한다")
    void recommendsGoldenGloveWhenStreakAtRiskAndAvailable() {
        when(leaderboardService.getUserStats(1L)).thenReturn(UserStatsDto.builder()
                .currentStreak(4)
                .maxStreak(6)
                .build());
        when(powerupService.getUserPowerups(1L)).thenReturn(List.of(
                PowerupInventoryDto.builder().type("GOLDEN_GLOVE").quantity(2).build(),
                PowerupInventoryDto.builder().type("MAGIC_BAT").quantity(1).build()));
        when(powerupService.hasGoldenGloveForGame(1L, "G1")).thenReturn(false);
        when(powerupService.hasMagicBatForGame(1L, "G1")).thenReturn(false);

        StreakDefenseSummaryDto summary = service.getStreakDefenseSummary(1L, "G1");

        assertThat(summary.atRisk()).isTrue();
        assertThat(summary.recommendedPowerup()).isEqualTo("GOLDEN_GLOVE");
        assertThat(summary.nextStreakMilestone()).isEqualTo(5);
        assertThat(summary.winsToNextMilestone()).isEqualTo(1);
    }

    @Test
    @DisplayName("3연승 이상이지만 골든 글러브가 없으면 주의 안내만 반환한다")
    void warnsWhenStreakAtRiskWithoutGoldenGlove() {
        when(leaderboardService.getUserStats(2L)).thenReturn(UserStatsDto.builder()
                .currentStreak(3)
                .maxStreak(3)
                .build());
        when(powerupService.getUserPowerups(2L)).thenReturn(List.of(
                PowerupInventoryDto.builder().type("GOLDEN_GLOVE").quantity(0).build()));
        when(powerupService.hasGoldenGloveForGame(2L, "G2")).thenReturn(false);
        when(powerupService.hasMagicBatForGame(2L, "G2")).thenReturn(false);

        StreakDefenseSummaryDto summary = service.getStreakDefenseSummary(2L, "G2");

        assertThat(summary.atRisk()).isTrue();
        assertThat(summary.recommendedPowerup()).isNull();
        assertThat(summary.recommendationReason()).contains("골든 글러브가 없습니다");
    }

    @Test
    @DisplayName("연승이 낮고 매직 배트를 보유 중이면 매직 배트 적용을 추천한다")
    void recommendsMagicBatWhenNotAtRisk() {
        when(leaderboardService.getUserStats(3L)).thenReturn(UserStatsDto.builder()
                .currentStreak(1)
                .maxStreak(4)
                .build());
        when(powerupService.getUserPowerups(3L)).thenReturn(List.of(
                PowerupInventoryDto.builder().type("MAGIC_BAT").quantity(1).build()));
        when(powerupService.hasGoldenGloveForGame(3L, "G3")).thenReturn(false);
        when(powerupService.hasMagicBatForGame(3L, "G3")).thenReturn(false);

        StreakDefenseSummaryDto summary = service.getStreakDefenseSummary(3L, "G3");

        assertThat(summary.atRisk()).isFalse();
        assertThat(summary.recommendedPowerup()).isEqualTo("MAGIC_BAT");
        assertThat(summary.nextStreakMilestone()).isEqualTo(3);
        assertThat(summary.winsToNextMilestone()).isEqualTo(2);
    }

    @Test
    @DisplayName("20연승 이상 구간에서는 5승 단위 다음 마일스톤을 계산한다")
    void computesNextMilestoneAboveTwenty() {
        assertThat(service.resolveNextMilestone(20)).isEqualTo(25);
        assertThat(service.resolveNextMilestone(23)).isEqualTo(25);
    }
}
