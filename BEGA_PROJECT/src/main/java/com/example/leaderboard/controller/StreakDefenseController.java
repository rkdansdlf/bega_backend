package com.example.leaderboard.controller;

import com.example.common.exception.AuthenticationRequiredException;
import com.example.leaderboard.dto.StreakDefenseSummaryDto;
import com.example.leaderboard.service.StreakDefenseService;
import java.security.Principal;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 승부예측 연승 방어 및 파워업 추천 요약 컨트롤러.
 * 기존 LeaderboardController와 분리해 병렬 머지 충돌을 방지한다.
 */
@RestController
@RequestMapping("/api/leaderboard")
@RequiredArgsConstructor
public class StreakDefenseController {

    private final StreakDefenseService streakDefenseService;

    @GetMapping("/me/streak-defense")
    public ResponseEntity<StreakDefenseSummaryDto> getMyStreakDefense(
            Principal principal,
            @RequestParam(required = false) String gameId) {
        Long userId = requireUserId(principal);
        return ResponseEntity.ok(streakDefenseService.getStreakDefenseSummary(userId, gameId));
    }

    private Long requireUserId(Principal principal) {
        if (principal == null || principal.getName() == null || principal.getName().isBlank()) {
            throw new AuthenticationRequiredException("인증이 필요합니다.");
        }
        try {
            return Long.parseLong(principal.getName());
        } catch (NumberFormatException ex) {
            throw new AuthenticationRequiredException("유효한 사용자 인증 정보가 필요합니다.");
        }
    }
}
