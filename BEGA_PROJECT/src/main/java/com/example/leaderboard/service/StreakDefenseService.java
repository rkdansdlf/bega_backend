package com.example.leaderboard.service;

import com.example.leaderboard.dto.PowerupInventoryDto;
import com.example.leaderboard.dto.StreakDefenseSummaryDto;
import com.example.leaderboard.dto.UserStatsDto;
import com.example.leaderboard.entity.UserPowerup.PowerupType;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class StreakDefenseService {

    static final int STREAK_RISK_THRESHOLD = 3;
    private static final int[] STREAK_MILESTONES = { 3, 5, 7, 10, 15, 20 };

    private final LeaderboardService leaderboardService;
    private final PowerupService powerupService;

    public StreakDefenseSummaryDto getStreakDefenseSummary(Long userId, String gameId) {
        UserStatsDto stats = leaderboardService.getUserStats(userId);
        int currentStreak = stats != null && stats.getCurrentStreak() != null
                ? Math.max(0, stats.getCurrentStreak())
                : 0;
        int maxStreak = stats != null && stats.getMaxStreak() != null
                ? Math.max(0, stats.getMaxStreak())
                : 0;

        int nextMilestone = resolveNextMilestone(currentStreak);
        int winsToNext = Math.max(1, nextMilestone - currentStreak);

        List<PowerupInventoryDto> inventory = powerupService.getUserPowerups(userId);
        int goldenGloveCount = findQuantity(inventory, PowerupType.GOLDEN_GLOVE.name());
        int magicBatCount = findQuantity(inventory, PowerupType.MAGIC_BAT.name());
        int scouterCount = findQuantity(inventory, PowerupType.SCOUTER.name());

        boolean hasGameId = gameId != null && !gameId.isBlank();
        boolean goldenGloveActive = hasGameId && powerupService.hasGoldenGloveForGame(userId, gameId);
        boolean magicBatActive = hasGameId && powerupService.hasMagicBatForGame(userId, gameId);

        boolean atRisk = currentStreak >= STREAK_RISK_THRESHOLD && !goldenGloveActive;
        String recommendedPowerup = null;
        String reason;

        if (atRisk && goldenGloveCount > 0) {
            recommendedPowerup = PowerupType.GOLDEN_GLOVE.name();
            reason = "현재 " + currentStreak + "연승 중입니다. 골든 글러브로 1회 실패 시 연승 끊김을 방어하세요.";
        } else if (atRisk) {
            reason = "현재 " + currentStreak + "연승 중이지만 보유한 골든 글러브가 없습니다. 신중하게 예측해 주세요.";
        } else if (goldenGloveActive && currentStreak >= STREAK_RISK_THRESHOLD) {
            reason = "이번 경기에 골든 글러브 연승 보호가 적용되어 있습니다.";
        } else if (!magicBatActive && magicBatCount > 0) {
            recommendedPowerup = PowerupType.MAGIC_BAT.name();
            reason = "보유 중인 매직 배트를 적용해 이번 경기 예측 점수를 2배로 노려보세요.";
        } else if (scouterCount > 0) {
            recommendedPowerup = PowerupType.SCOUTER.name();
            reason = "스카우터로 다른 팬들의 투표 비율을 먼저 확인해 보세요.";
        } else {
            reason = nextMilestone + "연승 마일스톤까지 " + winsToNext + "승 남았습니다.";
        }

        return new StreakDefenseSummaryDto(
                currentStreak,
                maxStreak,
                nextMilestone,
                winsToNext,
                atRisk,
                goldenGloveCount,
                magicBatCount,
                scouterCount,
                goldenGloveActive,
                magicBatActive,
                recommendedPowerup,
                reason);
    }

    int resolveNextMilestone(int currentStreak) {
        for (int milestone : STREAK_MILESTONES) {
            if (currentStreak < milestone) {
                return milestone;
            }
        }
        return ((currentStreak / 5) + 1) * 5;
    }

    private int findQuantity(List<PowerupInventoryDto> inventory, String typeName) {
        if (inventory == null) {
            return 0;
        }
        return inventory.stream()
                .filter(item -> item != null && typeName.equalsIgnoreCase(item.getType()))
                .mapToInt(item -> item.getQuantity() != null ? Math.max(0, item.getQuantity()) : 0)
                .sum();
    }
}
