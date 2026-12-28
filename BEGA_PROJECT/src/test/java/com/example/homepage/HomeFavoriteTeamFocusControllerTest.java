package com.example.homepage;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.common.exception.GlobalExceptionHandler;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class HomeFavoriteTeamFocusControllerTest {

    private HomeFavoriteTeamFocusService service;
    private HomeFavoriteTeamFocusController controller;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        service = mock(HomeFavoriteTeamFocusService.class);
        controller = new HomeFavoriteTeamFocusController(service);
        controller.setClock(Clock.fixed(Instant.parse("2026-05-10T16:00:00Z"), ZoneOffset.UTC));
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .build();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void unauthenticatedRequestReturnsUnauthorized() throws Exception {
        mockMvc.perform(get("/api/home/favorite-team-focus"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_REQUIRED"));

        verifyNoInteractions(service);
    }

    @Test
    void omittedDateUsesKstTodayFromClock() throws Exception {
        authenticate(7L);
        LocalDate kstToday = LocalDate.of(2026, 5, 11);
        when(service.getFavoriteTeamFocus(7L, kstToday))
                .thenReturn(HomeFavoriteTeamFocusDto.builder()
                        .teamId("LG")
                        .teamName("LG 트윈스")
                        .hasGameToday(false)
                        .focusType("NO_UPCOMING_GAME")
                        .focusDate("2026-05-11")
                        .headline("LG 트윈스의 향후 7일 내 예정된 경기가 없습니다.")
                        .build());

        mockMvc.perform(get("/api/home/favorite-team-focus"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.teamId").value("LG"))
                .andExpect(jsonPath("$.data.focusDate").value("2026-05-11"));

        verify(service).getFavoriteTeamFocus(7L, kstToday);
    }

    @Test
    void explicitDateReturnsSuccessEnvelope() throws Exception {
        authenticate(7L);
        LocalDate targetDate = LocalDate.of(2026, 5, 10);
        when(service.getFavoriteTeamFocus(7L, targetDate))
                .thenReturn(HomeFavoriteTeamFocusDto.builder()
                        .teamId("LG")
                        .teamName("LG 트윈스")
                        .hasGameToday(true)
                        .focusType("TODAY_GAME")
                        .focusDate("2026-05-10")
                        .homeGame(true)
                        .opponentTeamId("DB")
                        .opponentTeamName("두산 베어스")
                        .headline("LG 트윈스 오늘 홈경기 vs 두산 베어스 18:30")
                        .build());

        mockMvc.perform(get("/api/home/favorite-team-focus").param("date", "2026-05-10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.focusType").value("TODAY_GAME"))
                .andExpect(jsonPath("$.data.hasGameToday").value(true))
                .andExpect(jsonPath("$.data.opponentTeamId").value("DB"));
    }

    @Test
    void outOfRangeDateReturnsBadRequest() throws Exception {
        authenticate(7L);

        mockMvc.perform(get("/api/home/favorite-team-focus").param("date", "1981-12-31"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("HOME_DATE_OUT_OF_RANGE"));

        verifyNoInteractions(service);
    }

    private void authenticate(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId, null, List.of()));
    }
}
