package com.example.teamRecommendationTest;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.common.exception.GlobalExceptionHandler;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;

class TeamRecommendationFavoriteControllerTest {

    private TeamRecommendationFavoriteService service;
    private LocalValidatorFactoryBean validator;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        service = mock(TeamRecommendationFavoriteService.class);
        validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        mockMvc = MockMvcBuilders.standaloneSetup(new TeamRecommendationFavoriteController(service))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .setValidator(validator)
                .build();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        validator.destroy();
    }

    @Test
    void unauthenticatedRequestReturnsUnauthorized() throws Exception {
        mockMvc.perform(post("/api/quiz/apply-favorite-team")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"teamCode\":\"LG\",\"matchScore\":85}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_REQUIRED"));

        verifyNoInteractions(service);
    }

    @Test
    void blankTeamCodeOrInvalidScoreReturnsValidationError() throws Exception {
        authenticate(42L);

        for (String body : List.of(
                "{\"teamCode\":\"   \",\"matchScore\":85}",
                "{\"teamCode\":\"LG\",\"matchScore\":-1}",
                "{\"teamCode\":\"LG\",\"matchScore\":1001}")) {
            mockMvc.perform(post("/api/quiz/apply-favorite-team")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        }

        verifyNoInteractions(service);
    }

    @Test
    void authenticatedRequestReturnsSuccessEnvelopeForChangedAndUnchangedTeam() throws Exception {
        authenticate(42L);
        when(service.applyFavoriteTeam(eq(42L), any(TeamRecommendationFavoriteRequestDto.class)))
                .thenReturn(TeamRecommendationFavoriteResponseDto.builder()
                        .teamId("LG")
                        .teamName("LG 트윈스")
                        .changed(true)
                        .shareHeadline("BEGA 구단 추천 테스트 결과: LG 트윈스")
                        .shareSummary("나와 가장 잘 맞는 KBO 구단은 LG 트윈스!")
                        .build())
                .thenReturn(TeamRecommendationFavoriteResponseDto.builder()
                        .teamId("LG")
                        .teamName("LG 트윈스")
                        .previousTeamId("LG")
                        .changed(false)
                        .shareHeadline("BEGA 구단 추천 테스트 결과: LG 트윈스")
                        .shareSummary("나와 가장 잘 맞는 KBO 구단은 LG 트윈스!")
                        .build());

        mockMvc.perform(post("/api/quiz/apply-favorite-team")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"teamCode\":\"LG\",\"matchScore\":85}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("추천 팀을 응원팀으로 설정했습니다."))
                .andExpect(jsonPath("$.data.teamId").value("LG"))
                .andExpect(jsonPath("$.data.changed").value(true));

        mockMvc.perform(post("/api/quiz/apply-favorite-team")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"teamCode\":\"LG\",\"matchScore\":85}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("이미 응원팀으로 설정된 구단입니다."))
                .andExpect(jsonPath("$.data.teamId").value("LG"))
                .andExpect(jsonPath("$.data.changed").value(false));
    }

    private void authenticate(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId, null, List.of()));
    }
}
