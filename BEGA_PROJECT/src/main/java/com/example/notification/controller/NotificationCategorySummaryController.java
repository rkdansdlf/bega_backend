package com.example.notification.controller;

import com.example.notification.dto.NotificationCategorySummaryDto;
import com.example.notification.service.NotificationCategorySummaryService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 알림 센터 카테고리별 미읽음 건수 요약 조회 컨트롤러.
 * 기존 NotificationController와 분리해 병렬 머지 충돌을 방지한다.
 */
@RestController
@RequestMapping("/api/notifications")
@RequiredArgsConstructor
public class NotificationCategorySummaryController {

    private final NotificationCategorySummaryService categorySummaryService;

    @GetMapping("/my/category-summary")
    public ResponseEntity<NotificationCategorySummaryDto> getMyCategorySummary(
            @AuthenticationPrincipal Long userId) {
        return ResponseEntity.ok(categorySummaryService.getCategorySummary(userId));
    }
}
