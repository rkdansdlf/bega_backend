package com.example.leaderboard.service;

import com.example.leaderboard.dto.StreakMilestoneDto;
import com.example.leaderboard.dto.StreakMilestoneDto.MilestoneBadge;
import com.example.leaderboard.entity.UserScore;
import com.example.leaderboard.repository.UserScoreRepository;
import java.util.Arrays;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 현재·최고 연속 적중 기록으로 마일스톤 달성 상태와 다음 목표 진행률을 계산한다.
 * 목표 단계는 연승 방어 배너와 어긋나지 않도록 {@link StreakDefenseService}의 값을 사용한다.
 */
@Service
@RequiredArgsConstructor
public class StreakMilestoneService {

    private final UserScoreRepository userScoreRepository;

    @Transactional(readOnly = true)
    public StreakMilestoneDto getMyStreakMilestones(Long userId) {
        UserScore score = userScoreRepository.findByUserId(userId).orElse(null);
        int currentStreak = score != null && score.getCurrentStreak() != null
                ? Math.max(0, score.getCurrentStreak())
                : 0;
        int maxStreak = score != null && score.getMaxStreak() != null
                ? Math.max(currentStreak, score.getMaxStreak())
                : currentStreak;

        int nextTarget = StreakDefenseService.resolveNextMilestone(currentStreak);
        int remaining = nextTarget - currentStreak;
        int progressPercent = (int) Math.round(currentStreak * 100.0 / nextTarget);

        List<MilestoneBadge> badges = Arrays.stream(StreakDefenseService.STREAK_MILESTONES)
                .mapToObj(target -> new MilestoneBadge(target, maxStreak >= target, target == nextTarget))
                .toList();

        return new StreakMilestoneDto(
                currentStreak,
                maxStreak,
                nextTarget,
                remaining,
                progressPercent,
                buildHeadline(currentStreak, maxStreak, nextTarget, remaining),
                badges
        );
    }

    private String buildHeadline(int currentStreak, int maxStreak, int nextTarget, int remaining) {
        if (currentStreak > 0) {
            return nextTarget + "연승까지 " + remaining + "번 더 맞히면 돼요.";
        }
        if (maxStreak > 0) {
            return "다시 " + nextTarget + "연승에 도전해 보세요.";
        }
        return "첫 적중으로 " + nextTarget + "연승 도전을 시작해 보세요.";
    }
}
