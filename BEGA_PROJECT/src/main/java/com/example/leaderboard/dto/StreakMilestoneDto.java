package com.example.leaderboard.dto;

import java.util.List;

public record StreakMilestoneDto(
        int currentStreak,
        int maxStreak,
        int nextMilestoneTarget,
        int remainingToNextMilestone,
        int progressPercent,
        String headline,
        List<MilestoneBadge> milestones
) {
    public record MilestoneBadge(
            int targetStreak,
            boolean achieved,
            boolean nextTarget
    ) {
    }
}
