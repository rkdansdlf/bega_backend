package com.example.BegaDiary.Entity;

import java.util.List;

public record DiarySeasonReportDto(
        int seasonYear,
        String personaTitle,
        String personaTagline,
        int totalCount,
        int totalWins,
        int totalLosses,
        int totalDraws,
        double winRate,
        int yearlyCount,
        int yearlyWins,
        double yearlyWinRate,
        int longestWinStreak,
        int currentWinStreak,
        String mostVisitedStadium,
        int mostVisitedCount,
        String bestOpponent,
        String luckyDay,
        String happiestMonth,
        List<String> highlights,
        List<String> earnedBadges,
        String shareSummaryText) {
}
