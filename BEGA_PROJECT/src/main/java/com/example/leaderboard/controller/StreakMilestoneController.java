package com.example.leaderboard.controller;

import com.example.common.dto.ApiResponse;
import com.example.leaderboard.dto.StreakMilestoneDto;
import com.example.leaderboard.service.StreakMilestoneService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/leaderboard/me")
@RequiredArgsConstructor
public class StreakMilestoneController {

    private final StreakMilestoneService streakMilestoneService;

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/streak-milestones")
    public ResponseEntity<ApiResponse<StreakMilestoneDto>> getMyStreakMilestones(
            @AuthenticationPrincipal Long userId
    ) {
        StreakMilestoneDto dto = streakMilestoneService.getMyStreakMilestones(userId);
        return ResponseEntity.ok(ApiResponse.success("연승 마일스톤을 조회했습니다.", dto));
    }
}
