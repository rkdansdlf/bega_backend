package com.example.leaderboard.dto;

import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LeaderboardRivalPromotionDto {

    private String scope;
    private long myRank;
    private long totalRankedUsers;
    private long myScore;
    private int myLevel;
    private int currentStreak;
    private int nextWinComboPoints;
    private String currentTierName;
    private String currentTierLabel;
    private String nextTierName;
    private String nextTierLabel;
    private long pointsToNextTier;
    private int estimatedWinsToNextTier;
    private long pointsToOvertakeNextRival;
    private int estimatedWinsToOvertakeNextRival;
    private List<RivalEntry> rivalsAhead;
    private List<RivalEntry> rivalsBehind;

    @Getter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RivalEntry {
        private long rank;
        private String handle;
        private String userName;
        private long score;
        private long scoreGap;
        private int userLevel;
        private String tierLabel;
    }
}
