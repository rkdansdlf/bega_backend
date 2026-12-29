package com.example.leaderboard.controller;

import com.example.common.dto.ApiResponse;
import com.example.common.web.AuthenticatedUserIds;
import com.example.leaderboard.dto.WeeklyPredictionRecapDto;
import com.example.leaderboard.service.WeeklyPredictionRecapService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/leaderboard")
@RequiredArgsConstructor
public class WeeklyPredictionRecapController {

    private final WeeklyPredictionRecapService weeklyPredictionRecapService;

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/me/weekly-recap")
    public ResponseEntity<ApiResponse<WeeklyPredictionRecapDto>> getMyWeeklyRecap(
            @RequestParam(defaultValue = "7") Integer days,
            @AuthenticationPrincipal Long userId) {
        WeeklyPredictionRecapDto recap = weeklyPredictionRecapService.getMyWeeklyRecap(
                AuthenticatedUserIds.require(userId), days);
        return ResponseEntity.ok(ApiResponse.success("주간 예측 적중률 리캡을 조회했습니다.", recap));
    }
}
