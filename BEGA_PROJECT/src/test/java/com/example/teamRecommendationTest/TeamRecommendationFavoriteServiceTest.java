package com.example.teamRecommendationTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.common.exception.BadRequestBusinessException;
import com.example.common.exception.UserNotFoundException;
import com.example.kbo.entity.TeamEntity;
import com.example.kbo.repository.TeamRepository;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class TeamRecommendationFavoriteServiceTest {

    @Mock
    private UserRepository userRepository;

    @Mock
    private TeamRepository teamRepository;

    @InjectMocks
    private TeamRecommendationFavoriteService service;

    @Test
    @DisplayName("레거시 팀 코드로 추천 팀을 응원팀으로 원클릭 설정하면 정규화 후 저장한다")
    void applyFavoriteTeam_normalizesLegacyCodeAndSaves() {
        UserEntity user = UserEntity.builder()
                .id(10L)
                .email("fan@bega.kr")
                .name("야구팬")
                .build();
        TeamEntity doosan = TeamEntity.builder()
                .teamId("DB")
                .teamName("두산 베어스")
                .teamShortName("두산")
                .color("#131230")
                .stadiumName("잠실야구장")
                .build();

        when(userRepository.findById(10L)).thenReturn(Optional.of(user));
        when(teamRepository.findByTeamIdAndIsActive("DB", true)).thenReturn(Optional.of(doosan));
        when(userRepository.save(any(UserEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        TeamRecommendationFavoriteResponseDto result = service.applyFavoriteTeam(
                10L,
                new TeamRecommendationFavoriteRequestDto("OB", 85));

        assertThat(result.getTeamId()).isEqualTo("DB");
        assertThat(result.getTeamName()).isEqualTo("두산 베어스");
        assertThat(result.getColor()).isEqualTo("#131230");
        assertThat(result.isChanged()).isTrue();
        assertThat(result.getPreviousTeamId()).isNull();
        assertThat(result.getShareHeadline()).contains("두산 베어스");
        assertThat(result.getShareSummary()).contains("85점").contains("잠실야구장");
        assertThat(user.getFavoriteTeamId()).isEqualTo("DB");
        verify(userRepository).save(user);
    }

    @Test
    @DisplayName("이미 같은 응원팀이 설정되어 있으면 불필요한 저장을 건너뛴다")
    void applyFavoriteTeam_whenAlreadySameTeam_skipsSave() {
        TeamEntity lg = TeamEntity.builder()
                .teamId("LG")
                .teamName("LG 트윈스")
                .teamShortName("LG")
                .color("#C30452")
                .stadiumName("잠실야구장")
                .build();
        UserEntity user = UserEntity.builder()
                .id(11L)
                .email("lg@bega.kr")
                .name("트윈스팬")
                .favoriteTeam(lg)
                .build();

        when(userRepository.findById(11L)).thenReturn(Optional.of(user));
        when(teamRepository.findByTeamIdAndIsActive("LG", true)).thenReturn(Optional.of(lg));

        TeamRecommendationFavoriteResponseDto result = service.applyFavoriteTeam(
                11L,
                new TeamRecommendationFavoriteRequestDto("LG", 90));

        assertThat(result.isChanged()).isFalse();
        assertThat(result.getPreviousTeamId()).isEqualTo("LG");
        verify(userRepository, never()).save(any());
    }

    @Test
    @DisplayName("팀 전체 이름으로 요청해도 정상적으로 매칭해 응원팀을 설정한다")
    void applyFavoriteTeam_matchesByFullTeamName() {
        UserEntity user = UserEntity.builder()
                .id(12L)
                .email("kia@bega.kr")
                .name("타이거즈팬")
                .build();
        TeamEntity kia = TeamEntity.builder()
                .teamId("KIA")
                .teamName("KIA 타이거즈")
                .teamShortName("KIA")
                .color("#EA0029")
                .stadiumName("광주-기아 챔피언스 필드")
                .build();

        when(userRepository.findById(12L)).thenReturn(Optional.of(user));
        when(teamRepository.findByTeamIdAndIsActive("KIA 타이거즈", true)).thenReturn(Optional.empty());
        when(teamRepository.findByTeamName("KIA 타이거즈")).thenReturn(Optional.of(kia));
        when(userRepository.save(any(UserEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        TeamRecommendationFavoriteResponseDto result = service.applyFavoriteTeam(
                12L,
                new TeamRecommendationFavoriteRequestDto("KIA 타이거즈", null));

        assertThat(result.getTeamId()).isEqualTo("KIA");
        assertThat(result.isChanged()).isTrue();
        verify(userRepository).save(user);
    }

    @Test
    @DisplayName("비활성 구단은 이름으로 매칭되어도 BadRequestBusinessException을 던지고 저장하지 않는다")
    void applyFavoriteTeam_inactiveTeamThrowsBadRequest() {
        UserEntity user = UserEntity.builder()
                .id(14L)
                .email("legacy@bega.kr")
                .name("팬")
                .build();
        TeamEntity inactive = TeamEntity.builder()
                .teamId("UNICORN")
                .teamName("현대 유니콘스")
                .teamShortName("현대")
                .isActive(false)
                .build();

        when(userRepository.findById(14L)).thenReturn(Optional.of(user));
        when(teamRepository.findByTeamIdAndIsActive("현대 유니콘스", true)).thenReturn(Optional.empty());
        when(teamRepository.findByTeamName("현대 유니콘스")).thenReturn(Optional.of(inactive));

        assertThatThrownBy(() -> service.applyFavoriteTeam(
                14L,
                new TeamRecommendationFavoriteRequestDto("현대 유니콘스", 60)))
                .isInstanceOf(BadRequestBusinessException.class);
        verify(userRepository, never()).save(any());
    }

    @Test
    @DisplayName("존재하지 않는 팀 코드면 BadRequestBusinessException을 던진다")
    void applyFavoriteTeam_unknownTeamThrowsBadRequest() {
        UserEntity user = UserEntity.builder()
                .id(13L)
                .email("unknown@bega.kr")
                .name("팬")
                .build();
        when(userRepository.findById(13L)).thenReturn(Optional.of(user));
        when(teamRepository.findByTeamIdAndIsActive("UNKNOWN", true)).thenReturn(Optional.empty());
        when(teamRepository.findByTeamName("UNKNOWN")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.applyFavoriteTeam(
                13L,
                new TeamRecommendationFavoriteRequestDto("UNKNOWN", 50)))
                .isInstanceOf(BadRequestBusinessException.class);
    }

    @Test
    @DisplayName("사용자를 찾을 수 없으면 UserNotFoundException을 던진다")
    void applyFavoriteTeam_missingUserThrowsNotFound() {
        when(userRepository.findById(999L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.applyFavoriteTeam(
                999L,
                new TeamRecommendationFavoriteRequestDto("LG", 75)))
                .isInstanceOf(UserNotFoundException.class);
    }
}
