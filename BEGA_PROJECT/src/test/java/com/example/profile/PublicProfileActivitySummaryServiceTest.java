package com.example.profile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import com.example.BegaDiary.Repository.BegaDiaryRepository;
import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.cheerboard.repo.CheerPostRepo;
import com.example.common.exception.UserNotFoundException;
import com.example.kbo.entity.TeamEntity;
import com.example.mate.repository.PartyApplicationRepository;
import com.example.mate.repository.PartyRepository;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class PublicProfileActivitySummaryServiceTest {

    @Mock
    private UserRepository userRepository;

    @Mock
    private CheerPostRepo cheerPostRepo;

    @Mock
    private BegaDiaryRepository begaDiaryRepository;

    @Mock
    private PartyRepository partyRepository;

    @Mock
    private PartyApplicationRepository partyApplicationRepository;

    @InjectMocks
    private PublicProfileActivitySummaryService service;

    @Test
    @DisplayName("공개 프로필 핸들로 응원글·직관기록·메이트 활동 요약과 등급을 집계한다")
    void getActivitySummaryByHandle_aggregatesPublicCounts() {
        TeamEntity lg = TeamEntity.builder()
                .teamId("LG")
                .teamName("LG 트윈스")
                .build();
        UserEntity user = UserEntity.builder()
                .id(7L)
                .handle("@twinsfan")
                .email("twins@bega.kr")
                .name("트윈스팬")
                .enabled(true)
                .favoriteTeam(lg)
                .build();

        when(userRepository.findByHandleWithFavoriteTeam("@twinsfan")).thenReturn(Optional.of(user));
        when(cheerPostRepo.countByUserId(7L)).thenReturn(14);
        when(begaDiaryRepository.countByUserId(7L)).thenReturn(6);
        when(partyRepository.countByHostIdAndStatusIn(eq(7L), anyList())).thenReturn(2L);
        when(partyApplicationRepository.countByApplicantIdAndIsApprovedTrue(7L)).thenReturn(3L);

        PublicProfileActivitySummaryDto result = service.getActivitySummaryByHandle("twinsfan");

        assertThat(result.getHandle()).isEqualTo("@twinsfan");
        assertThat(result.getFavoriteTeamId()).isEqualTo("LG");
        assertThat(result.getFavoriteTeamName()).isEqualTo("LG 트윈스");
        assertThat(result.getCheerPostCount()).isEqualTo(14);
        assertThat(result.getDiaryCount()).isEqualTo(6);
        assertThat(result.getMateHostedCount()).isEqualTo(2L);
        assertThat(result.getMateJoinedCount()).isEqualTo(3L);
        assertThat(result.getTotalMateCount()).isEqualTo(5L);
        assertThat(result.getActivityTier()).isEqualTo("열혈 직관러");
    }

    @Test
    @DisplayName("활동이 적은 신규 팬은 응원 루키 등급을 반환한다")
    void getActivitySummaryByHandle_newFanReturnsRookieTier() {
        UserEntity user = UserEntity.builder()
                .id(8L)
                .handle("@rookie")
                .email("rookie@bega.kr")
                .name("루키")
                .enabled(true)
                .build();

        when(userRepository.findByHandleWithFavoriteTeam("@rookie")).thenReturn(Optional.of(user));
        when(cheerPostRepo.countByUserId(8L)).thenReturn(1);
        when(begaDiaryRepository.countByUserId(8L)).thenReturn(0);
        when(partyRepository.countByHostIdAndStatusIn(eq(8L), anyList())).thenReturn(0L);
        when(partyApplicationRepository.countByApplicantIdAndIsApprovedTrue(8L)).thenReturn(0L);

        PublicProfileActivitySummaryDto result = service.getActivitySummaryByHandle("@rookie");

        assertThat(result.getTotalMateCount()).isZero();
        assertThat(result.getActivityTier()).isEqualTo("응원 루키");
    }

    @Test
    @DisplayName("존재하지 않는 핸들이면 UserNotFoundException을 던진다")
    void getActivitySummaryByHandle_missingUserThrowsNotFound() {
        when(userRepository.findByHandleWithFavoriteTeam("@ghost")).thenReturn(Optional.empty());
        when(userRepository.findByHandleWithFavoriteTeam("ghost")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.getActivitySummaryByHandle("@ghost"))
                .isInstanceOf(UserNotFoundException.class);
    }
}
