package com.example.leaderboard.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyIterable;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.leaderboard.dto.LeaderboardRivalPromotionDto;
import com.example.leaderboard.entity.UserScore;
import com.example.leaderboard.repository.UserScoreRepository;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

@ExtendWith(MockitoExtension.class)
class LeaderboardRivalPromotionServiceTest {

    @Mock
    private UserScoreRepository userScoreRepository;

    @Mock
    private UserRepository userRepository;

    @InjectMocks
    private LeaderboardRivalPromotionService service;

    @Test
    @DisplayName("중위권 사용자의 위·아래 라이벌 격차와 다음 티어 승급 필요 포인트를 계산한다")
    void getMyRivalAndPromotionSummary_midRankUser() {
        UserScore s1 = UserScore.builder().userId(1L).seasonScore(2000L).totalScore(2000L).userLevel(12).experiencePoints(13000L).currentStreak(3).build();
        UserScore s2 = UserScore.builder().userId(2L).seasonScore(1550L).totalScore(1550L).userLevel(10).experiencePoints(8500L).currentStreak(1).build();
        UserScore me = UserScore.builder().userId(3L).seasonScore(1300L).totalScore(1300L).userLevel(9).experiencePoints(7000L).currentStreak(2).build();
        UserScore s4 = UserScore.builder().userId(4L).seasonScore(1100L).totalScore(1100L).userLevel(8).experiencePoints(5000L).currentStreak(0).build();

        when(userScoreRepository.findByUserId(3L)).thenReturn(Optional.of(me));
        when(userScoreRepository.findVisibleLeaderboard(eq(3L), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(s1, s2, me, s4)));
        when(userRepository.findAllById(anyIterable())).thenReturn(List.of(
                UserEntity.builder().id(1L).handle("@ace").name("에이스").build(),
                UserEntity.builder().id(2L).handle("@closer").name("마무리").build(),
                UserEntity.builder().id(4L).handle("@rookie4").name("추격자").build()));

        LeaderboardRivalPromotionDto result = service.getMyRivalAndPromotionSummary(3L);

        assertThat(result.getMyRank()).isEqualTo(3L);
        assertThat(result.getNextWinComboPoints()).isEqualTo(300);
        assertThat(result.getPointsToOvertakeNextRival()).isEqualTo(251L);
        assertThat(result.getEstimatedWinsToOvertakeNextRival()).isEqualTo(1);
        assertThat(result.getCurrentTierName()).isEqualTo("ROOKIE");
        assertThat(result.getNextTierName()).isEqualTo("MINOR_LEAGUER");
        assertThat(result.getPointsToNextTier()).isEqualTo(3000L);
        assertThat(result.getEstimatedWinsToNextTier()).isEqualTo(30);
        assertThat(result.getRivalsAhead()).hasSize(2);
        assertThat(result.getRivalsBehind()).hasSize(1);
        assertThat(result.getRivalsAhead().get(1).getHandle()).isEqualTo("@closer");
    }

    @Test
    @DisplayName("1위 명예의 전당 사용자는 추월 대상과 다음 티어가 없다")
    void getMyRivalAndPromotionSummary_topChampionUser() {
        UserScore me = UserScore.builder().userId(10L).seasonScore(9900L).totalScore(9900L).userLevel(65).experiencePoints(420000L).currentStreak(4).build();
        when(userScoreRepository.findByUserId(10L)).thenReturn(Optional.of(me));
        when(userScoreRepository.findVisibleLeaderboard(eq(10L), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(me)));

        LeaderboardRivalPromotionDto result = service.getMyRivalAndPromotionSummary(10L);

        assertThat(result.getMyRank()).isEqualTo(1L);
        assertThat(result.getPointsToOvertakeNextRival()).isZero();
        assertThat(result.getNextTierName()).isNull();
        assertThat(result.getRivalsAhead()).isEmpty();
    }

    @Test
    @DisplayName("점수 레코드가 없는 신규 사용자도 루키 기본값으로 안전하게 반환한다")
    void getMyRivalAndPromotionSummary_newUserFallback() {
        when(userScoreRepository.findByUserId(99L)).thenReturn(Optional.empty());
        when(userScoreRepository.findVisibleLeaderboard(eq(99L), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of()));
        when(userScoreRepository.findSeasonRankByScore(0L)).thenReturn(1L);

        LeaderboardRivalPromotionDto result = service.getMyRivalAndPromotionSummary(99L);

        assertThat(result.getCurrentTierName()).isEqualTo("ROOKIE");
        assertThat(result.getNextTierName()).isEqualTo("MINOR_LEAGUER");
        assertThat(result.getPointsToNextTier()).isEqualTo(10000L);
    }
}
