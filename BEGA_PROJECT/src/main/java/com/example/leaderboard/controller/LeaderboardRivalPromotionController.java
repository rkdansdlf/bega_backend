package com.example.leaderboard.controller;

import com.example.common.dto.ApiResponse;
import com.example.common.web.AuthenticatedUserIds;
import com.example.leaderboard.dto.LeaderboardRivalPromotionDto;
import com.example.leaderboard.service.LeaderboardRivalPromotionService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/leaderboard")
@RequiredArgsConstructor
public class LeaderboardRivalPromotionController {

    private final LeaderboardRivalPromotionService leaderboardRivalPromotionService;

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/me/rival-promotion")
    public ResponseEntity<ApiResponse<LeaderboardRivalPromotionDto>> getMyRivalPromotionSummary(
            @AuthenticationPrincipal Long userId) {
        LeaderboardRivalPromotionDto summary =
                leaderboardRivalPromotionService.getMyRivalAndPromotionSummary(
                        AuthenticatedUserIds.require(userId));
        return ResponseEntity.ok(ApiResponse.success("근접 라이벌 및 승급 예측 정보를 조회했습니다.", summary));
    }
}
