package com.example.prediction;

import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RankingPredictionAccuracyDto {

    private int seasonYear;
    private boolean settled;
    private int totalTeams;
    private int rankedTeams;
    private int exactMatchCount;
    private int withinOneRankCount;
    private int playoffMatchCount;
    private int totalAbsoluteError;
    private double averageRankError;
    private int accuracyScore;
    private String gradeLabel;
    private String shareSummary;
    private List<TeamComparison> comparisons;

    @Getter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TeamComparison {
        private String teamId;
        private String teamName;
        private int predictedRank;
        private Integer actualRank;
        private Integer rankDiff;
        private boolean exactMatch;
        private boolean withinOneRank;
    }
}
