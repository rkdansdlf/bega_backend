package com.example.leaderboard.service;

import com.example.leaderboard.dto.WeeklyPredictionRecapDto;
import com.example.leaderboard.entity.ScoreEvent;
import com.example.leaderboard.entity.UserScore;
import com.example.leaderboard.repository.ScoreEventRepository;
import com.example.leaderboard.repository.UserScoreRepository;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class WeeklyPredictionRecapService {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final int DEFAULT_DAYS = 7;
    private static final int MIN_DAYS = 1;
    private static final int MAX_DAYS = 30;

    private final UserScoreRepository userScoreRepository;
    private final ScoreEventRepository scoreEventRepository;

    @Transactional(readOnly = true)
    public WeeklyPredictionRecapDto getMyWeeklyRecap(Long userId, Integer requestedDays) {
        int days = clampDays(requestedDays);
        LocalDate today = LocalDate.now(KST);
        LocalDate startDate = today.minusDays(days - 1L);
        LocalDateTime since = startDate.atStartOfDay();

        Optional<UserScore> maybeScore = userScoreRepository.findByUserId(userId);
        List<ScoreEvent> events = scoreEventRepository.findRecentByUserId(userId, since);

        long periodScore = 0L;
        int correctPredictionCount = 0;
        int upsetBonusCount = 0;
        int perfectDayCount = 0;
        int streakBonusCount = 0;

        for (ScoreEvent event : events) {
            if (event.getFinalScore() != null) {
                periodScore += event.getFinalScore();
            }
            if (event.getEventType() == null) {
                continue;
            }
            switch (event.getEventType()) {
                case CORRECT_PREDICTION -> correctPredictionCount++;
                case UPSET_BONUS -> upsetBonusCount++;
                case PERFECT_DAY -> perfectDayCount++;
                case STREAK_BONUS -> streakBonusCount++;
                default -> {
                    // Other score events contribute to periodScore only.
                }
            }
        }

        if (maybeScore.isEmpty()) {
            String topEvent = resolveTopEventLabel(
                    correctPredictionCount, upsetBonusCount, perfectDayCount, streakBonusCount);
            return new WeeklyPredictionRecapDto(
                    days,
                    startDate,
                    today,
                    periodScore,
                    0L,
                    0L,
                    0,
                    correctPredictionCount,
                    upsetBonusCount,
                    perfectDayCount,
                    streakBonusCount,
                    0,
                    0,
                    0.0,
                    topEvent,
                    "첫 경기 예측에 참여하면 주간 리캡이 시작됩니다.");
        }

        UserScore score = maybeScore.get();
        long currentTotalScore = safeLong(score.getTotalScore());
        long baselineTotalScore = Math.max(0L, currentTotalScore - periodScore);

        long estimatedTotalRank = safeRank(userScoreRepository.findTotalRankByScore(currentTotalScore));
        long baselineTotalRank = safeRank(userScoreRepository.findTotalRankByScore(baselineTotalScore));
        // 다른 사용자의 점수가 그대로라고 가정한 추정치다. 기간 시작 점수로 순위를 조회하면
        // 현재의 내 행이 "나보다 높은 점수"로 함께 세어지므로 한 명을 뺀다.
        long selfCount = currentTotalScore > baselineTotalScore ? 1L : 0L;
        int estimatedRankGain = (int) Math.max(0L, baselineTotalRank - selfCount - estimatedTotalRank);

        int currentStreak = safeInt(score.getCurrentStreak());
        int maxStreak = safeInt(score.getMaxStreak());
        double overallAccuracyPercent = computeAccuracyPercent(
                safeInt(score.getCorrectPredictions()),
                safeInt(score.getTotalPredictions()));
        String topEventLabel = resolveTopEventLabel(
                correctPredictionCount, upsetBonusCount, perfectDayCount, streakBonusCount);
        String headline = buildHeadline(
                days, periodScore, correctPredictionCount, estimatedRankGain, perfectDayCount);

        return new WeeklyPredictionRecapDto(
                days,
                startDate,
                today,
                periodScore,
                currentTotalScore,
                estimatedTotalRank,
                estimatedRankGain,
                correctPredictionCount,
                upsetBonusCount,
                perfectDayCount,
                streakBonusCount,
                currentStreak,
                maxStreak,
                overallAccuracyPercent,
                topEventLabel,
                headline);
    }

    private int clampDays(Integer requestedDays) {
        if (requestedDays == null) {
            return DEFAULT_DAYS;
        }
        return Math.max(MIN_DAYS, Math.min(requestedDays, MAX_DAYS));
    }

    private long safeLong(Long value) {
        return value != null ? value : 0L;
    }

    private int safeInt(Integer value) {
        return value != null ? value : 0;
    }

    private long safeRank(Long value) {
        return value != null && value > 0L ? value : 1L;
    }

    private double computeAccuracyPercent(int correct, int total) {
        if (total <= 0) {
            return 0.0;
        }
        double raw = (correct * 100.0) / total;
        return Math.round(raw * 10.0) / 10.0;
    }

    private String resolveTopEventLabel(
            int correctPredictionCount,
            int upsetBonusCount,
            int perfectDayCount,
            int streakBonusCount) {
        if (perfectDayCount > 0) {
            return "퍼펙트 데이";
        }
        if (upsetBonusCount > 0) {
            return "이변 예측 성공";
        }
        if (streakBonusCount > 0) {
            return "연승 보너스";
        }
        if (correctPredictionCount > 0) {
            return "정확한 예측";
        }
        return "예측 대기";
    }

    private String buildHeadline(
            int days,
            long periodScore,
            int correctPredictionCount,
            int estimatedRankGain,
            int perfectDayCount) {
        if (perfectDayCount > 0) {
            return String.format("최근 %d일간 퍼펙트 데이 달성! +%d점으로 상승세입니다.", days, periodScore);
        }
        if (estimatedRankGain > 0) {
            return String.format(
                    "최근 %d일간 %d건 적중으로 추정 %d계단 상승했어요!",
                    days, correctPredictionCount, estimatedRankGain);
        }
        if (correctPredictionCount > 0) {
            return String.format(
                    "최근 %d일간 %d건 적중, +%d점을 기록했습니다.",
                    days, correctPredictionCount, periodScore);
        }
        return String.format("최근 %d일 기록이 아직 없습니다. 다음 경기에 도전해 보세요!", days);
    }
}
