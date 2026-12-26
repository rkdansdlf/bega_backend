package com.example.prediction;

import com.example.common.exception.NotFoundBusinessException;
import com.example.homepage.HomePageTeamRankingDto;
import com.example.homepage.HomePageTeamRankingService;
import com.example.kbo.util.TeamCodeNormalizer;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class RankingPredictionAccuracyService {

    private static final int PLAYOFF_CUTOFF_RANK = 5;

    private final RankingPredictionRepository rankingPredictionRepository;
    private final HomePageTeamRankingService homePageTeamRankingService;

    @Transactional(readOnly = true)
    public RankingPredictionAccuracyDto getMyAccuracyComparison(String userId, int seasonYear) {
        return getMyAccuracyComparison(userId, seasonYear, Clock.systemDefaultZone());
    }

    RankingPredictionAccuracyDto getMyAccuracyComparison(String userId, int seasonYear, Clock clock) {
        RankingPrediction prediction = rankingPredictionRepository
                .findByUserIdAndSeasonYear(userId, seasonYear)
                .orElseThrow(() -> new NotFoundBusinessException(
                        "RANKING_PREDICTION_NOT_FOUND",
                        seasonYear + " 시즌 저장된 순위 예측이 없습니다."));

        List<HomePageTeamRankingDto> actualRankings =
                homePageTeamRankingService.getTeamRankings(seasonYear, clock);
        Map<String, HomePageTeamRankingDto> actualByTeamCode = new HashMap<>();
        if (actualRankings != null) {
            for (HomePageTeamRankingDto row : actualRankings) {
                if (row != null && row.getTeamId() != null) {
                    String normalized = TeamCodeNormalizer.normalize(row.getTeamId());
                    actualByTeamCode.put(normalized, row);
                }
            }
        }

        List<String> predictedOrder = prediction.getPredictionData() != null
                ? prediction.getPredictionData()
                : List.of();

        List<RankingPredictionAccuracyDto.TeamComparison> comparisons = new ArrayList<>();
        int rankedTeams = 0;
        int exactMatchCount = 0;
        int withinOneRankCount = 0;
        int playoffMatchCount = 0;
        int totalAbsoluteError = 0;

        for (int i = 0; i < predictedOrder.size(); i++) {
            String rawTeamId = predictedOrder.get(i);
            String normalizedTeamId = TeamCodeNormalizer.normalize(rawTeamId);
            int predictedRank = i + 1;
            HomePageTeamRankingDto actual = actualByTeamCode.get(normalizedTeamId);
            Integer actualRank = actual != null ? actual.getRank() : null;
            String teamName = actual != null && actual.getTeamName() != null
                    ? actual.getTeamName()
                    : normalizedTeamId;

            Integer rankDiff = null;
            boolean exactMatch = false;
            boolean withinOneRank = false;

            if (actualRank != null) {
                rankedTeams++;
                rankDiff = predictedRank - actualRank;
                int absDiff = Math.abs(rankDiff);
                totalAbsoluteError += absDiff;
                exactMatch = absDiff == 0;
                withinOneRank = absDiff <= 1;
                if (exactMatch) {
                    exactMatchCount++;
                }
                if (withinOneRank) {
                    withinOneRankCount++;
                }
                if (predictedRank <= PLAYOFF_CUTOFF_RANK && actualRank <= PLAYOFF_CUTOFF_RANK) {
                    playoffMatchCount++;
                }
            }

            comparisons.add(RankingPredictionAccuracyDto.TeamComparison.builder()
                    .teamId(normalizedTeamId)
                    .teamName(teamName)
                    .predictedRank(predictedRank)
                    .actualRank(actualRank)
                    .rankDiff(rankDiff)
                    .exactMatch(exactMatch)
                    .withinOneRank(withinOneRank)
                    .build());
        }

        double averageRankError = rankedTeams > 0
                ? Math.round(((double) totalAbsoluteError / rankedTeams) * 10.0) / 10.0
                : 0.0;
        int accuracyScore = computeAccuracyScore(rankedTeams, averageRankError);
        String gradeLabel = resolveGradeLabel(rankedTeams, accuracyScore);
        String shareSummary = buildShareSummary(
                seasonYear,
                rankedTeams,
                accuracyScore,
                gradeLabel,
                exactMatchCount,
                withinOneRankCount,
                playoffMatchCount);

        return RankingPredictionAccuracyDto.builder()
                .seasonYear(seasonYear)
                .settled(prediction.getSettledAt() != null)
                .totalTeams(predictedOrder.size())
                .rankedTeams(rankedTeams)
                .exactMatchCount(exactMatchCount)
                .withinOneRankCount(withinOneRankCount)
                .playoffMatchCount(playoffMatchCount)
                .totalAbsoluteError(totalAbsoluteError)
                .averageRankError(averageRankError)
                .accuracyScore(accuracyScore)
                .gradeLabel(gradeLabel)
                .shareSummary(shareSummary)
                .comparisons(comparisons)
                .build();
    }

    private int computeAccuracyScore(int rankedTeams, double averageRankError) {
        if (rankedTeams <= 0) {
            return 0;
        }
        int raw = (int) Math.round(100.0 - (averageRankError * 18.0));
        return Math.max(0, Math.min(100, raw));
    }

    private String resolveGradeLabel(int rankedTeams, int accuracyScore) {
        if (rankedTeams <= 0) {
            return "순위 집계 대기";
        }
        if (accuracyScore >= 85) {
            return "야구 예언가";
        }
        if (accuracyScore >= 65) {
            return "전력 분석가";
        }
        if (accuracyScore >= 45) {
            return "열정 야구팬";
        }
        return "이변의 목격자";
    }

    private String buildShareSummary(
            int seasonYear,
            int rankedTeams,
            int accuracyScore,
            String gradeLabel,
            int exactMatchCount,
            int withinOneRankCount,
            int playoffMatchCount) {
        if (rankedTeams <= 0) {
            return seasonYear + " KBO 순위 예측 완료 · 실제 순위 집계 후 적중률이 자동 계산됩니다.";
        }
        return String.format(
                "%d KBO 순위 예측 정확도 %d점 (%s) · 정적중 %d팀 · ±1위 이내 %d팀 · 가을야구 %d팀 적중",
                seasonYear,
                accuracyScore,
                gradeLabel,
                exactMatchCount,
                withinOneRankCount,
                playoffMatchCount);
    }
}
