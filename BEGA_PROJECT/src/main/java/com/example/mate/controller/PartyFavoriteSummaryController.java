package com.example.mate.controller;

import com.example.common.dto.ApiResponse;
import com.example.mate.dto.PartyFavoriteSummaryDto;
import com.example.common.exception.AuthenticationRequiredException;
import com.example.mate.service.PartyFavoriteSummaryService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/parties/favorites")
@RequiredArgsConstructor
public class PartyFavoriteSummaryController {

    private final PartyFavoriteSummaryService partyFavoriteSummaryService;

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/summary")
    public ResponseEntity<ApiResponse<PartyFavoriteSummaryDto>> getFavoriteSummary(
            @AuthenticationPrincipal Long userId,
            @RequestParam(defaultValue = "false") boolean closingSoonOnly,
            @RequestParam(defaultValue = "3") int closingSoonDays,
            @RequestParam(defaultValue = "20") int limit
    ) {
        if (userId == null) {
            throw new AuthenticationRequiredException("인증이 필요합니다.");
        }
        PartyFavoriteSummaryDto summary = partyFavoriteSummaryService.getFavoriteSummary(
                userId,
                closingSoonOnly,
                closingSoonDays,
                limit
        );
        return ResponseEntity.ok(ApiResponse.success("찜한 파티 요약을 조회했습니다.", summary));
    }
}
