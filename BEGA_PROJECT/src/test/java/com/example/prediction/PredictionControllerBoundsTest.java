package com.example.prediction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.example.common.exception.GlobalExceptionHandler;
import com.example.common.exception.NotFoundBusinessException;

class PredictionControllerBoundsTest {

    @Test
    void getMatchBoundsShouldReturnBoundsPayload() {
        PredictionService predictionService = mock(PredictionService.class);
        PredictionRepository predictionRepository = mock(PredictionRepository.class);
        PredictionController controller = new PredictionController(predictionService, predictionRepository);

        MatchBoundsResponseDto bounds = new MatchBoundsResponseDto(
                LocalDate.of(2026, 3, 20),
                LocalDate.of(2026, 10, 1),
                true
        );
        when(predictionService.getMatchBounds()).thenReturn(bounds);

        ResponseEntity<MatchBoundsResponseDto> response = controller.getMatchBounds();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().isHasData()).isTrue();
        assertThat(response.getBody().getEarliestGameDate()).isEqualTo(LocalDate.of(2026, 3, 20));
        assertThat(response.getBody().getLatestGameDate()).isEqualTo(LocalDate.of(2026, 10, 1));
        verify(predictionService).getMatchBounds();
    }

    @Test
    void getMatchDayShouldReturnDayNavigationPayload() {
        PredictionService predictionService = mock(PredictionService.class);
        PredictionRepository predictionRepository = mock(PredictionRepository.class);
        PredictionController controller = new PredictionController(predictionService, predictionRepository);
        LocalDate date = LocalDate.of(2026, 5, 5);

        MatchDayNavigationResponseDto payload = new MatchDayNavigationResponseDto(
                date,
                java.util.List.of(),
                LocalDate.of(2026, 5, 4),
                LocalDate.of(2026, 5, 6),
                true,
                true
        );
        when(predictionService.getMatchDayNavigation(date)).thenReturn(payload);

        ResponseEntity<MatchDayNavigationResponseDto> response = controller.getMatchDay(date);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().getDate()).isEqualTo(date);
        assertThat(response.getBody().getPrevDate()).isEqualTo(LocalDate.of(2026, 5, 4));
        assertThat(response.getBody().getNextDate()).isEqualTo(LocalDate.of(2026, 5, 6));
        assertThat(response.getBody().isHasPrev()).isTrue();
        assertThat(response.getBody().isHasNext()).isTrue();
        verify(predictionService).getMatchDayNavigation(date);
    }

    @Test
    void getPredictionBootstrapShouldReturnBootstrapPayload() throws Exception {
        PredictionService predictionService = mock(PredictionService.class);
        PredictionRepository predictionRepository = mock(PredictionRepository.class);
        PredictionBootstrapService predictionBootstrapService = mock(PredictionBootstrapService.class);
        PredictionController controller = new PredictionController(
                predictionService,
                predictionRepository,
                predictionBootstrapService);
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        LocalDate date = LocalDate.of(2026, 6, 7);
        String gameId = "20260607HHLT0";
        MatchDayNavigationResponseDto schedule = new MatchDayNavigationResponseDto(
                date,
                java.util.List.of(MatchDto.builder()
                        .gameId(gameId)
                        .gameDate(date)
                        .homeTeam("HH")
                        .awayTeam("LT")
                        .stadium("Jamsil")
                        .build()),
                null,
                null,
                false,
                false
        );
        PredictionBootstrapResponseDto payload = new PredictionBootstrapResponseDto(
                schedule,
                gameId,
                true,
                PredictionBootstrapResourceDto.success(GameDetailDto.builder()
                        .gameId(gameId)
                        .homeTeam("HH")
                        .awayTeam("LT")
                        .build()),
                PredictionBootstrapResourceDto.success(PredictionResponseDto.builder()
                        .gameId(gameId)
                        .homeVotes(1L)
                        .awayVotes(0L)
                        .totalVotes(1L)
                        .homePercentage(100)
                        .awayPercentage(0)
                        .build())
        );
        when(predictionBootstrapService.getBootstrap(date, gameId)).thenReturn(payload);

        mockMvc.perform(get("/api/predictions/bootstrap")
                .param("date", "2026-06-07")
                .param("gameId", gameId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.schedule.date").value("2026-06-07"))
                .andExpect(jsonPath("$.schedule.games[0].gameId").value(gameId))
                .andExpect(jsonPath("$.schedule.games[0].gameDate").value("2026-06-07"))
                .andExpect(jsonPath("$.selectedGameId").value(gameId))
                .andExpect(jsonPath("$.selectedGameFound").value(true))
                .andExpect(jsonPath("$.detail.ok").value(true))
                .andExpect(jsonPath("$.detail.data.gameId").value(gameId))
                .andExpect(jsonPath("$.voteStatus.ok").value(true))
                .andExpect(jsonPath("$.voteStatus.data.homeVotes").value(1));
    }

    @Test
    void getPredictionBootstrapShouldRejectInvalidGameId() throws Exception {
        PredictionService predictionService = mock(PredictionService.class);
        PredictionRepository predictionRepository = mock(PredictionRepository.class);
        PredictionBootstrapService predictionBootstrapService = mock(PredictionBootstrapService.class);
        PredictionController controller = new PredictionController(
                predictionService,
                predictionRepository,
                predictionBootstrapService);
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        mockMvc.perform(get("/api/predictions/bootstrap")
                        .param("date", "2026-06-07")
                        .param("gameId", "bad/game"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_GAME_ID"));
    }

    @Test
    void getMatchDetailShouldReturnNotFoundWhenMissing() throws Exception {
        PredictionService predictionService = mock(PredictionService.class);
        PredictionRepository predictionRepository = mock(PredictionRepository.class);
        PredictionController controller = new PredictionController(predictionService, predictionRepository);
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        when(predictionService.getGameDetail("MISSING"))
                .thenThrow(new NotFoundBusinessException("MATCH_NOT_FOUND", "경기 정보를 찾을 수 없습니다."));

        mockMvc.perform(get("/api/matches/{gameId}", "MISSING"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value("MATCH_NOT_FOUND"))
                .andExpect(jsonPath("$.message").value("경기 정보를 찾을 수 없습니다."));
    }

    @Test
    void getMatchesByRangeRejectsInvalidDatesAndPagesBeforeServiceForBothResponses() throws Exception {
        PredictionService predictionService = mock(PredictionService.class);
        PredictionRepository predictionRepository = mock(PredictionRepository.class);
        PredictionController controller = new PredictionController(predictionService, predictionRepository);
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        String[][] invalidRequests = {
                {"2026-01-02", "2026-01-01", "0", "INVALID_MATCH_RANGE"},
                {"2026-01-01", "2026-02-01", "0", "INVALID_MATCH_RANGE"},
                {"2026-01-01", "2026-01-31", "-1", "INVALID_MATCH_PAGE"},
                {"2026-01-01", "2026-01-31", "101", "INVALID_MATCH_PAGE"}
        };

        for (String[] invalidRequest : invalidRequests) {
            for (boolean withMeta : new boolean[] {false, true}) {
                var request = get("/api/matches/range")
                        .param("startDate", invalidRequest[0])
                        .param("endDate", invalidRequest[1])
                        .param("page", invalidRequest[2]);
                if (withMeta) {
                    request.param("withMeta", "true");
                }

                mockMvc.perform(request)
                        .andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.code").value(invalidRequest[3]));
            }
        }

        verifyNoInteractions(predictionService, predictionRepository);
    }

    @Test
    void getMatchesByRangeAcceptsThirtyOneDaysAndMaximumPage() throws Exception {
        PredictionService predictionService = mock(PredictionService.class);
        PredictionRepository predictionRepository = mock(PredictionRepository.class);
        PredictionController controller = new PredictionController(predictionService, predictionRepository);
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        LocalDate startDate = LocalDate.of(2026, 1, 1);
        LocalDate endDate = LocalDate.of(2026, 1, 31);
        when(predictionService.getMatchesByDateRange(startDate, endDate, true, 100, 100))
                .thenReturn(List.of());

        mockMvc.perform(get("/api/matches/range")
                        .param("startDate", startDate.toString())
                        .param("endDate", endDate.toString())
                        .param("page", "100"))
                .andExpect(status().isOk())
                .andExpect(content().json("[]"));

        verify(predictionService).getMatchesByDateRange(startDate, endDate, true, 100, 100);
    }

    @Test
    void getMatchesByRangeAcceptsSpringMatrixParameterPath() throws Exception {
        PredictionService predictionService = mock(PredictionService.class);
        PredictionRepository predictionRepository = mock(PredictionRepository.class);
        PredictionController controller = new PredictionController(predictionService, predictionRepository);
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        LocalDate startDate = LocalDate.of(2026, 4, 1);
        LocalDate endDate = LocalDate.of(2026, 4, 1);
        when(predictionService.getMatchesByDateRange(startDate, endDate, true, 0, 100))
                .thenReturn(List.of());

        mockMvc.perform(get("/api/matches/range;v=1")
                        .param("startDate", startDate.toString())
                        .param("endDate", endDate.toString()))
                .andExpect(status().isOk())
                .andExpect(content().json("[]"));

        verify(predictionService).getMatchesByDateRange(startDate, endDate, true, 0, 100);
    }

    @Test
    void getMatchesByRangeAcceptsPercentEncodedPathSegment() throws Exception {
        PredictionService predictionService = mock(PredictionService.class);
        PredictionRepository predictionRepository = mock(PredictionRepository.class);
        PredictionController controller = new PredictionController(predictionService, predictionRepository);
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        LocalDate date = LocalDate.of(2026, 4, 1);
        when(predictionService.getMatchesByDateRange(date, date, true, 0, 100))
                .thenReturn(List.of());

        mockMvc.perform(get(java.net.URI.create("/api/matches/%72ange"))
                        .param("startDate", date.toString())
                        .param("endDate", date.toString()))
                .andExpect(status().isOk())
                .andExpect(content().json("[]"));

        verify(predictionService).getMatchesByDateRange(date, date, true, 0, 100);
    }

    @Test
    void getMatchesByRangeAcceptsEncodedSlashInsideMatrixParameter() throws Exception {
        PredictionService predictionService = mock(PredictionService.class);
        PredictionRepository predictionRepository = mock(PredictionRepository.class);
        PredictionController controller = new PredictionController(predictionService, predictionRepository);
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        LocalDate date = LocalDate.of(2026, 4, 1);
        when(predictionService.getMatchesByDateRange(date, date, true, 0, 100))
                .thenReturn(List.of());

        mockMvc.perform(get(java.net.URI.create("/api/matches/range;v=1%2F2"))
                        .param("startDate", date.toString())
                        .param("endDate", date.toString()))
                .andExpect(status().isOk())
                .andExpect(content().json("[]"));

        verify(predictionService).getMatchesByDateRange(date, date, true, 0, 100);
    }
}
