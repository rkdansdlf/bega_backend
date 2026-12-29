package com.example.mate.controller;

import com.example.common.dto.ApiResponse;
import com.example.common.web.AuthenticatedUserIds;
import com.example.mate.dto.PendingReviewReminderDto;
import com.example.mate.service.PendingReviewReminderService;
import io.swagger.v3.oas.annotations.Operation;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/reviews")
@RequiredArgsConstructor
public class PendingReviewReminderController {

    private final PendingReviewReminderService pendingReviewReminderService;

    @Operation(summary = "List pending mate reviews for current user")
    @GetMapping("/pending")
    public ResponseEntity<ApiResponse<PendingReviewReminderDto>> getPendingReviews(
            @RequestParam(defaultValue = "5") Integer limit,
            @AuthenticationPrincipal Long userId) {
        Long authenticatedUserId = AuthenticatedUserIds.require(userId);
        PendingReviewReminderDto summary =
                pendingReviewReminderService.getPendingReviews(authenticatedUserId, limit);
        return ResponseEntity.ok(ApiResponse.success("미작성 후기 목록 조회 성공", summary));
    }
}
