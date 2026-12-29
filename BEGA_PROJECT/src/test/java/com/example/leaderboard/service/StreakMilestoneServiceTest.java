package com.example.leaderboard.service;

import com.example.leaderboard.dto.StreakMilestoneDto;
import com.example.leaderboard.dto.StreakMilestoneDto.MilestoneBadge;
import com.example.leaderboard.entity.UserScore;
import com.example.leaderboard.repository.UserScoreRepository;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class StreakMilestoneServiceTest {

    @Mock
    private UserScoreRepository userScoreRepository;

    @InjectMocks
    private StreakMilestoneService service;

    private StreakMilestoneDto summaryFor(int currentStreak, int maxStreak) {
        UserScore score = new UserScore();
        score.setCurrentStreak(currentStreak);
        score.setMaxStreak(maxStreak);
        when(userScoreRepository.findByUserId(1L)).thenReturn(Optional.of(score));
        return service.getMyStreakMilestones(1L);
    }

    @Test
    void startsAtFirstMilestoneWhenScoreIsMissing() {
        when(userScoreRepository.findByUserId(1L)).thenReturn(Optional.empty());

        StreakMilestoneDto dto = service.getMyStreakMilestones(1L);

        assertThat(dto.nextMilestoneTarget()).isEqualTo(3);
        assertThat(dto.remainingToNextMilestone()).isEqualTo(3);
        assertThat(dto.progressPercent()).isZero();
        assertThat(dto.headline()).startsWith("첫 적중");
        assertThat(dto.milestones()).extracting(MilestoneBadge::targetStreak)
                .containsExactly(3, 5, 7, 10, 15, 20);
    }

    @Test
    void doesNotCallItTheFirstHitAfterAStreakWasReset() {
        StreakMilestoneDto dto = summaryFor(0, 6);

        assertThat(dto.headline()).isEqualTo("다시 3연승에 도전해 보세요.");
        assertThat(dto.milestones().get(1).achieved()).isTrue();
    }

    @Test
    void marksPreviouslyAchievedMilestoneAsNextTarget() {
        StreakMilestoneDto dto = summaryFor(4, 5);

        assertThat(dto.nextMilestoneTarget()).isEqualTo(5);
        assertThat(dto.progressPercent()).isEqualTo(80);
        assertThat(dto.headline()).isEqualTo("5연승까지 1번 더 맞히면 돼요.");
        assertThat(dto.milestones().get(1).achieved()).isTrue();
        assertThat(dto.milestones().get(1).nextTarget()).isTrue();
    }

    @Test
    void keepsSameNextTargetAsStreakDefenseBeyondTheListedMilestones() {
        StreakMilestoneDto dto = summaryFor(20, 20);

        assertThat(dto.nextMilestoneTarget()).isEqualTo(25);
        assertThat(dto.milestones()).allMatch(MilestoneBadge::achieved);
        assertThat(dto.milestones()).noneMatch(MilestoneBadge::nextTarget);
    }
}
