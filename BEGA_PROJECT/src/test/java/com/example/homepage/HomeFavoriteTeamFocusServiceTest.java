package com.example.homepage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.common.exception.UserNotFoundException;
import com.example.kbo.entity.TeamEntity;
import com.example.kbo.repository.TeamRepository;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class HomeFavoriteTeamFocusServiceTest {

    @Mock
    private UserRepository userRepository;

    @Mock
    private TeamRepository teamRepository;

    @Mock
    private HomePageGameService homePageGameService;

    @InjectMocks
    private HomeFavoriteTeamFocusService service;

    @Test
    @DisplayName("응원팀의 오늘 경기가 있으면 TODAY_GAME과 정규화된 상대팀 정보를 반환한다")
    void getFavoriteTeamFocus_todayGameFound() {
        TeamEntity lg = TeamEntity.builder()
                .teamId("LG")
                .teamName("LG 트윈스")
                .color("#C30452")
                .build();
        UserEntity user = UserEntity.builder()
                .id(1L)
                .email("fan@bega.kr")
                .name("트윈스팬")
                .favoriteTeam(lg)
                .build();
        LocalDate today = LocalDate.of(2026, 5, 10);
        HomePageGameDto cancelledEarly = HomePageGameDto.builder()
                .gameId("20260510OBLG1")
                .gameDate("2026-05-10")
                .time("14:00")
                .stadium("잠실")
                .gameStatus("CANCELLED")
                .gameStatusKr("경기 취소")
                .homeTeam("LG")
                .homeTeamFull("LG 트윈스")
                .awayTeam("OB")
                .awayTeamFull("두산 베어스")
                .build();
        HomePageGameDto activeGame = HomePageGameDto.builder()
                .gameId("20260510OBLG0")
                .gameDate("2026-05-10")
                .time("18:30")
                .stadium("잠실")
                .gameStatus("SCHEDULED")
                .gameStatusKr("경기 예정")
                .homeTeam("LG")
                .homeTeamFull("LG 트윈스")
                .awayTeam("OB")
                .awayTeamFull("두산 베어스")
                .build();

        when(userRepository.findByIdWithFavoriteTeam(1L)).thenReturn(Optional.of(user));
        when(teamRepository.findByTeamId("LG")).thenReturn(Optional.of(lg));
        when(homePageGameService.getGamesByDate(today)).thenReturn(List.of(cancelledEarly, activeGame));

        HomeFavoriteTeamFocusDto result = service.getFavoriteTeamFocus(1L, today);

        assertThat(result.isHasGameToday()).isTrue();
        assertThat(result.getFocusType()).isEqualTo("TODAY_GAME");
        assertThat(result.isHomeGame()).isTrue();
        assertThat(result.getOpponentTeamId()).isEqualTo("DB");
        assertThat(result.getOpponentTeamName()).isEqualTo("두산 베어스");
        assertThat(result.getGame().getGameId()).isEqualTo("20260510OBLG0");
        assertThat(result.getHeadline()).contains("LG 트윈스").contains("두산 베어스");
    }

    @Test
    @DisplayName("오늘 응원팀 경기가 없으면 취소·연기 경기를 제외하고 7일 이내 가장 빠른 예정 경기를 반환한다")
    void getFavoriteTeamFocus_fallsBackToNextScheduledGame() {
        TeamEntity kia = TeamEntity.builder()
                .teamId("KIA")
                .teamName("KIA 타이거즈")
                .color("#EA0029")
                .build();
        UserEntity user = UserEntity.builder()
                .id(2L)
                .email("kia@bega.kr")
                .name("타이거즈팬")
                .favoriteTeam(kia)
                .build();
        LocalDate monday = LocalDate.of(2026, 5, 11);
        HomePageScheduledGameDto cancelledTuesday = HomePageScheduledGameDto.builder()
                .gameId("20260512HTSS1")
                .sourceDate("2026-05-12")
                .time("14:00")
                .stadium("대구")
                .gameStatus("CANCELLED")
                .gameStatusKr("경기 취소")
                .homeTeam("SS")
                .homeTeamFull("삼성 라이온즈")
                .awayTeam("HT")
                .awayTeamFull("KIA 타이거즈")
                .build();
        HomePageScheduledGameDto postponedWednesday = HomePageScheduledGameDto.builder()
                .gameId("20260513HTSS1")
                .sourceDate("2026-05-13")
                .time("14:00")
                .stadium("대구")
                .gameStatus("POSTPONED")
                .gameStatusKr("경기 연기")
                .homeTeam("SS")
                .homeTeamFull("삼성 라이온즈")
                .awayTeam("HT")
                .awayTeamFull("KIA 타이거즈")
                .build();
        HomePageScheduledGameDto lateTuesday = HomePageScheduledGameDto.builder()
                .gameId("20260512HTSS2")
                .sourceDate("2026-05-12")
                .time("18:30")
                .stadium("대구")
                .gameStatus("SCHEDULED")
                .gameStatusKr("경기 예정")
                .homeTeam("SS")
                .homeTeamFull("삼성 라이온즈")
                .awayTeam("HT")
                .awayTeamFull("KIA 타이거즈")
                .build();
        HomePageScheduledGameDto earlyTuesday = HomePageScheduledGameDto.builder()
                .gameId("20260512HTSS0")
                .sourceDate("2026-05-12")
                .time("17:00")
                .stadium("대구")
                .gameStatus("SCHEDULED")
                .gameStatusKr("경기 예정")
                .homeTeam("SS")
                .homeTeamFull("삼성 라이온즈")
                .awayTeam("HT")
                .awayTeamFull("KIA 타이거즈")
                .build();

        when(userRepository.findByIdWithFavoriteTeam(2L)).thenReturn(Optional.of(user));
        when(teamRepository.findByTeamId("KIA")).thenReturn(Optional.of(kia));
        when(homePageGameService.getGamesByDate(monday)).thenReturn(List.of());
        when(homePageGameService.getScheduledGamesWindow(monday.plusDays(1), monday.plusDays(7)))
                .thenReturn(List.of(cancelledTuesday, postponedWednesday, lateTuesday, earlyTuesday));

        HomeFavoriteTeamFocusDto result = service.getFavoriteTeamFocus(2L, monday);

        assertThat(result.isHasGameToday()).isFalse();
        assertThat(result.getFocusType()).isEqualTo("NEXT_SCHEDULED_GAME");
        assertThat(result.getFocusDate()).isEqualTo("2026-05-12");
        assertThat(result.isHomeGame()).isFalse();
        assertThat(result.getOpponentTeamId()).isEqualTo("SS");
        assertThat(result.getGame().getGameId()).isEqualTo("20260512HTSS0");
        assertThat(result.getHeadline()).contains("휴식일").contains("2026-05-12");
    }

    @Test
    @DisplayName("7일 이내 예정 경기가 없으면 NO_UPCOMING_GAME을 반환한다")
    void getFavoriteTeamFocus_whenNoUpcomingGames() {
        TeamEntity hh = TeamEntity.builder()
                .teamId("HH")
                .teamName("한화 이글스")
                .color("#FF6600")
                .build();
        UserEntity user = UserEntity.builder()
                .id(3L)
                .email("hh@bega.kr")
                .name("이글스팬")
                .favoriteTeam(hh)
                .build();
        LocalDate winter = LocalDate.of(2026, 12, 27);

        when(userRepository.findByIdWithFavoriteTeam(3L)).thenReturn(Optional.of(user));
        when(teamRepository.findByTeamId("HH")).thenReturn(Optional.of(hh));
        when(homePageGameService.getGamesByDate(winter)).thenReturn(List.of());
        when(homePageGameService.getScheduledGamesWindow(winter.plusDays(1), winter.plusDays(7)))
                .thenReturn(List.of());

        HomeFavoriteTeamFocusDto result = service.getFavoriteTeamFocus(3L, winter);

        assertThat(result.isHasGameToday()).isFalse();
        assertThat(result.getFocusType()).isEqualTo("NO_UPCOMING_GAME");
        assertThat(result.getGame()).isNull();
    }

    @Test
    @DisplayName("응원팀이 미설정(null 또는 없음)이면 경기 조회 없이 NO_FAVORITE_TEAM을 반환한다")
    void getFavoriteTeamFocus_whenNoFavoriteTeam() {
        UserEntity nullFavUser = UserEntity.builder()
                .id(4L)
                .email("nofav@bega.kr")
                .name("뉴비")
                .build();
        UserEntity noneFavUser = UserEntity.builder()
                .id(5L)
                .email("nonefav@bega.kr")
                .name("미정팬")
                .favoriteTeam(TeamEntity.builder().teamId("없음").teamName("없음").build())
                .build();
        when(userRepository.findByIdWithFavoriteTeam(4L)).thenReturn(Optional.of(nullFavUser));
        when(userRepository.findByIdWithFavoriteTeam(5L)).thenReturn(Optional.of(noneFavUser));

        HomeFavoriteTeamFocusDto nullResult = service.getFavoriteTeamFocus(4L, LocalDate.of(2026, 5, 10));
        HomeFavoriteTeamFocusDto noneResult = service.getFavoriteTeamFocus(5L, LocalDate.of(2026, 5, 10));

        assertThat(nullResult.getFocusType()).isEqualTo("NO_FAVORITE_TEAM");
        assertThat(noneResult.getFocusType()).isEqualTo("NO_FAVORITE_TEAM");
        verifyNoInteractions(teamRepository, homePageGameService);
    }

    @Test
    @DisplayName("사용자가 없으면 UserNotFoundException을 던진다")
    void getFavoriteTeamFocus_whenUserMissing() {
        when(userRepository.findByIdWithFavoriteTeam(99L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.getFavoriteTeamFocus(99L, LocalDate.of(2026, 5, 10)))
                .isInstanceOf(UserNotFoundException.class);
        verifyNoInteractions(teamRepository, homePageGameService);
    }
}
