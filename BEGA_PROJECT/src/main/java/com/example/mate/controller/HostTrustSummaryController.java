package com.example.mate.controller;

import com.example.common.dto.ApiResponse;
import com.example.mate.dto.HostTrustSummaryDto;
import com.example.mate.service.HostTrustSummaryService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/reviews")
@RequiredArgsConstructor
public class HostTrustSummaryController {

    private final HostTrustSummaryService hostTrustSummaryService;

    @PreAuthorize("permitAll()")
    @GetMapping("/host/{handle}/trust-summary")
    public ResponseEntity<ApiResponse<HostTrustSummaryDto>> getHostTrustSummary(
            @PathVariable("handle") String handle) {
        HostTrustSummaryDto summary = hostTrustSummaryService.getHostTrustSummary(handle);
        return ResponseEntity.ok(ApiResponse.success("호스트 신뢰·후기 요약을 조회했습니다.", summary));
    }
}
