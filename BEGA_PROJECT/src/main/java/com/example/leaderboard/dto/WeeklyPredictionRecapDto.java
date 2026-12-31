package com.example.leaderboard.dto;

import java.time.LocalDate;

public record WeeklyPredictionRecapDto(
        int periodDays,
        LocalDate periodStart,
        LocalDate periodEnd,
        long periodScore,
        long currentTotalScore,
        long estimatedTotalRank,
        int estimatedRankGain,
        int correctPredictionCount,
        int upsetBonusCount,
        int perfectDayCount,
        int streakBonusCount,
        int currentStreak,
        int maxStreak,
        double overallAccuracyPercent,
        String topEventLabel,
        String headline
) {}
