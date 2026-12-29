package com.example.mate.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.common.exception.UserNotFoundException;
import com.example.mate.dto.HostTrustSummaryDto;
import com.example.mate.entity.PartyReview;
import com.example.mate.repository.PartyRepository;
import com.example.mate.repository.PartyReviewRepository;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class HostTrustSummaryServiceTest {

    @Mock
    private UserRepository userRepository;

    @Mock
    private PartyReviewRepository partyReviewRepository;

    @Mock
    private PartyRepository partyRepository;

    @InjectMocks
    private HostTrustSummaryService service;

    @Test
    @DisplayName("후기 5건 이상·평균 4.5 이상·완료 직관 3회 이상이면 베테랑 호스트와 최신 후기 2건을 반환한다")
    void getHostTrustSummary_veteranHost() {
        UserEntity host = UserEntity.builder()
                .id(10L)
                .handle("@jamsilhost")
                .name("잠실호스트")
                .email("host@bega.kr")
                .enabled(true)
                .build();

        List<PartyReview> reviews = List.of(
                PartyReview.builder().id(1L).rating(5).comment("시간 약속 정확해요!").createdAt(Instant.parse("2026-05-01T10:00:00Z")).build(),
                PartyReview.builder().id(2L).rating(5).comment("응원 분위기 최고였습니다").createdAt(Instant.parse("2026-05-05T10:00:00Z")).build(),
                PartyReview.builder().id(3L).rating(4).comment("자리 안내가 친절해요").createdAt(Instant.parse("2026-05-09T10:00:00Z")).build(),
                PartyReview.builder().id(4L).rating(5).comment("").createdAt(Instant.parse("2026-05-10T10:00:00Z")).build(),
                PartyReview.builder().id(5L).rating(5).comment("다음에도 같이 가고 싶어요").createdAt(Instant.parse("2026-05-12T10:00:00Z")).build());

        when(userRepository.findByHandle("@jamsilhost")).thenReturn(Optional.of(host));
        when(partyReviewRepository.findByRevieweeId(10L)).thenReturn(reviews);
        when(partyRepository.countByHostIdAndStatusIn(eq(10L), anyList())).thenReturn(4L);

        HostTrustSummaryDto result = service.getHostTrustSummary("jamsilhost");

        assertThat(result.getHostHandle()).isEqualTo("@jamsilhost");
        assertThat(result.getTotalReviewCount()).isEqualTo(5);
        assertThat(result.getAverageRating()).isEqualTo(4.8);
        assertThat(result.getPositiveReviewRate()).isEqualTo(100);
        assertThat(result.getCompletedHostPartyCount()).isEqualTo(4L);
        assertThat(result.getTrustBadge()).isEqualTo("베테랑 호스트");
        assertThat(result.getRecentHighlights()).hasSize(2);
        assertThat(result.getRecentHighlights().get(0).getComment()).isEqualTo("다음에도 같이 가고 싶어요");
    }

    @Test
    @DisplayName("후기가 없는 신규 호스트는 신규 호스트 배지와 0점을 반환한다")
    void getHostTrustSummary_newHost() {
        UserEntity host = UserEntity.builder()
                .id(11L)
                .handle("@newhost")
                .name("뉴호스트")
                .email("new@bega.kr")
                .enabled(true)
                .build();

        when(userRepository.findByHandle("@newhost")).thenReturn(Optional.of(host));
        when(partyReviewRepository.findByRevieweeId(11L)).thenReturn(List.of());
        when(partyRepository.countByHostIdAndStatusIn(eq(11L), anyList())).thenReturn(0L);

        HostTrustSummaryDto result = service.getHostTrustSummary("@newhost");

        assertThat(result.getTotalReviewCount()).isZero();
        assertThat(result.getAverageRating()).isZero();
        assertThat(result.getTrustBadge()).isEqualTo("신규 호스트");
        assertThat(result.getRecentHighlights()).isEmpty();
    }

    @Test
    @DisplayName("존재하지 않는 핸들이면 UserNotFoundException을 던진다")
    void getHostTrustSummary_missingHostThrowsNotFound() {
        when(userRepository.findByHandle("@unknown")).thenReturn(Optional.empty());
        when(userRepository.findByHandle("unknown")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.getHostTrustSummary("@unknown"))
                .isInstanceOf(UserNotFoundException.class);
    }
}
