package com.example.kbo.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

import com.example.kbo.dto.OffseasonTeamSummaryDto;
import com.example.kbo.entity.PlayerMovement;
import com.example.kbo.repository.PlayerMovementRepository;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

@ExtendWith(MockitoExtension.class)
class OffseasonTeamSummaryServiceTest {

    @Mock
    private PlayerMovementRepository playerMovementRepository;

    @InjectMocks
    private OffseasonTeamSummaryService service;

    @Test
    @DisplayName("구단 코드와 트레이드 상대팀을 포함해 FA·트레이드·외국인 건수와 최근 하이라이트를 집계한다")
    void aggregatesCountsAndRecentHighlightsByTeam() {
        PlayerMovement fa = PlayerMovement.builder()
                .id(1L)
                .movementDate(LocalDate.of(2026, 11, 20))
                .section("FA")
                .teamCode("LG")
                .playerName("홍길동")
                .summary("4년 총액 60억 FA 계약")
                .contractValue("60억원")
                .build();

        PlayerMovement tradeAsCounterparty = PlayerMovement.builder()
                .id(2L)
                .movementDate(LocalDate.of(2026, 11, 18))
                .section("트레이드")
                .teamCode("KT")
                .counterpartyTeam("LG")
                .playerName("김야구")
                .summary("1:1 맞트레이드")
                .build();

        PlayerMovement foreign = PlayerMovement.builder()
                .id(3L)
                .movementDate(LocalDate.of(2026, 11, 15))
                .section("외국인")
                .teamCode("LG")
                .playerName("에이스")
                .summary("재계약 완료")
                .build();

        PlayerMovement otherTeam = PlayerMovement.builder()
                .id(4L)
                .movementDate(LocalDate.of(2026, 11, 10))
                .section("FA")
                .teamCode("SS")
                .playerName("타팀선수")
                .build();

        when(playerMovementRepository.findAllByOrderByMovementDateDesc())
                .thenReturn(List.of(fa, tradeAsCounterparty, foreign, otherTeam));

        OffseasonTeamSummaryDto summary = service.getTeamSummary("LG");

        assertThat(summary.teamCode()).isEqualTo("LG");
        assertThat(summary.totalMovements()).isEqualTo(3);
        assertThat(summary.faCount()).isEqualTo(1);
        assertThat(summary.tradeCount()).isEqualTo(1);
        assertThat(summary.foreignCount()).isEqualTo(1);
        assertThat(summary.otherCount()).isZero();
        assertThat(summary.latestMovementDate()).isEqualTo(LocalDate.of(2026, 11, 20));
        assertThat(summary.recentHighlights()).hasSize(3);
    }

    @Test
    @DisplayName("빈 team 파라미터는 400 BAD_REQUEST를 반환한다")
    void rejectsBlankTeamParameter() {
        assertThatThrownBy(() -> service.getTeamSummary("  "))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(ex -> ((ResponseStatusException) ex).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    @DisplayName("해당 구단 이동 내역이 없으면 0건과 빈 하이라이트를 반환한다")
    void returnsEmptySummaryWhenNoMovementsMatch() {
        when(playerMovementRepository.findAllByOrderByMovementDateDesc()).thenReturn(List.of());

        OffseasonTeamSummaryDto summary = service.getTeamSummary("HH");

        assertThat(summary.totalMovements()).isZero();
        assertThat(summary.latestMovementDate()).isNull();
        assertThat(summary.recentHighlights()).isEmpty();
    }
}
