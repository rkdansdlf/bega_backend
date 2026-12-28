package com.example.dm.controller;

import com.example.common.dto.ApiResponse;
import com.example.dm.dto.DmUnreadSummaryDto;
import com.example.dm.service.DmUnreadSummaryService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 경량 DM 미읽음 요약 조회 컨트롤러.
 * 기존 DmController와 분리해 병렬 머지 충돌을 방지한다.
 */
@RestController
@RequestMapping("/api/dm")
@RequiredArgsConstructor
public class DmUnreadSummaryController {

    private final DmUnreadSummaryService dmUnreadSummaryService;

    @GetMapping("/unread-summary")
    public ResponseEntity<ApiResponse<DmUnreadSummaryDto>> getUnreadSummary(
            @AuthenticationPrincipal Long currentUserId) {
        DmUnreadSummaryDto summary = dmUnreadSummaryService.getUnreadSummary(currentUserId);
        return ResponseEntity.ok(ApiResponse.success("DM 미읽음 요약 조회 성공", summary));
    }
}
