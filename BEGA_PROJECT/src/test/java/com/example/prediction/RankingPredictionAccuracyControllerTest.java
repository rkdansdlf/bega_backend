package com.example.prediction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.example.common.dto.ApiResponse;
import com.example.common.exception.AuthenticationRequiredException;
import java.security.Principal;
import java.time.Year;
import java.time.ZoneId;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

@ExtendWith(MockitoExtension.class)
class RankingPredictionAccuracyControllerTest {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    @Mock
    private RankingPredictionAccuracyService rankingPredictionAccuracyService;

    @InjectMocks
    private RankingPredictionAccuracyController controller;

    @Test
    @DisplayName("seasonYear를 지정하면 해당 시즌 적중률 비교 결과를 반환한다")
    void getMyAccuracyComparison_withExplicitSeasonYear_returnsOk() {
        Principal principal = () -> "42";
        RankingPredictionAccuracyDto dto = RankingPredictionAccuracyDto.builder()
                .seasonYear(2026)
                .accuracyScore(86)
                .gradeLabel("야구 예언가")
                .build();
        when(rankingPredictionAccuracyService.getMyAccuracyComparison("42", 2026)).thenReturn(dto);

        ResponseEntity<ApiResponse<RankingPredictionAccuracyDto>> response =
                controller.getMyAccuracyComparison(principal, 2026);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().isSuccess()).isTrue();
        assertThat(response.getBody().getData()).isEqualTo(dto);
        verify(rankingPredictionAccuracyService).getMyAccuracyComparison("42", 2026);
    }

    @Test
    @DisplayName("seasonYear가 없으면 KST 현재 연도를 기본값으로 사용한다")
    void getMyAccuracyComparison_withoutSeasonYear_defaultsToCurrentKstYear() {
        Principal principal = () -> "42";
        int expectedYear = Year.now(KST).getValue();
        RankingPredictionAccuracyDto dto = RankingPredictionAccuracyDto.builder()
                .seasonYear(expectedYear)
                .build();
        when(rankingPredictionAccuracyService.getMyAccuracyComparison("42", expectedYear)).thenReturn(dto);

        ResponseEntity<ApiResponse<RankingPredictionAccuracyDto>> response =
                controller.getMyAccuracyComparison(principal, null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().getData().getSeasonYear()).isEqualTo(expectedYear);
        verify(rankingPredictionAccuracyService).getMyAccuracyComparison("42", expectedYear);
    }

    @Test
    @DisplayName("인증 정보가 없거나 비어 있으면 AuthenticationRequiredException을 던진다")
    void getMyAccuracyComparison_whenPrincipalMissingOrBlank_throwsAuthenticationRequired() {
        assertThatThrownBy(() -> controller.getMyAccuracyComparison(null, 2026))
                .isInstanceOf(AuthenticationRequiredException.class);
        assertThatThrownBy(() -> controller.getMyAccuracyComparison(() -> "   ", 2026))
                .isInstanceOf(AuthenticationRequiredException.class);
        verifyNoInteractions(rankingPredictionAccuracyService);
    }
}
