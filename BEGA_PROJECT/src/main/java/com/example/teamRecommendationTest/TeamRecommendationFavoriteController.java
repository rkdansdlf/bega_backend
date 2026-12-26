package com.example.teamRecommendationTest;

import com.example.common.dto.ApiResponse;
import com.example.common.web.AuthenticatedUserIds;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/quiz")
@RequiredArgsConstructor
public class TeamRecommendationFavoriteController {

    private final TeamRecommendationFavoriteService teamRecommendationFavoriteService;

    @PostMapping("/apply-favorite-team")
    public ResponseEntity<ApiResponse<TeamRecommendationFavoriteResponseDto>> applyFavoriteTeam(
            @AuthenticationPrincipal Long userId,
            @Valid @RequestBody TeamRecommendationFavoriteRequestDto request) {
        Long authenticatedUserId = AuthenticatedUserIds.require(userId, "로그인이 필요한 요청입니다.");
        TeamRecommendationFavoriteResponseDto response =
                teamRecommendationFavoriteService.applyFavoriteTeam(authenticatedUserId, request);
        String message = response.isChanged()
                ? "추천 팀을 응원팀으로 설정했습니다."
                : "이미 응원팀으로 설정된 구단입니다.";
        return ResponseEntity.ok(ApiResponse.success(message, response));
    }
}
