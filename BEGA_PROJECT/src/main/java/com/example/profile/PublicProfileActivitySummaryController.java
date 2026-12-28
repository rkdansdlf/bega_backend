package com.example.profile;

import com.example.common.dto.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/users/profile")
@RequiredArgsConstructor
public class PublicProfileActivitySummaryController {

    private final PublicProfileActivitySummaryService publicProfileActivitySummaryService;

    @PreAuthorize("permitAll()")
    @GetMapping("/{handle}/activity-summary")
    public ResponseEntity<ApiResponse<PublicProfileActivitySummaryDto>> getPublicActivitySummary(
            @PathVariable("handle") String handle) {
        PublicProfileActivitySummaryDto summary =
                publicProfileActivitySummaryService.getActivitySummaryByHandle(handle);
        return ResponseEntity.ok(ApiResponse.success("공개 프로필 팬 활동 요약을 조회했습니다.", summary));
    }
}
