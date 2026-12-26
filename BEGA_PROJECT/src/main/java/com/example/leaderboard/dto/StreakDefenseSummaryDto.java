package com.example.leaderboard.dto;

/**
 * 승부예측 연승 방어 상태 및 추천 파워업 요약 DTO.
 */
public record StreakDefenseSummaryDto(
        int currentStreak,
        int maxStreak,
        int nextStreakMilestone,
        int winsToNextMilestone,
        boolean atRisk,
        int goldenGloveCount,
        int magicBatCount,
        int scouterCount,
        boolean goldenGloveActiveForGame,
        boolean magicBatActiveForGame,
        String recommendedPowerup,
        String recommendationReason) {
}
