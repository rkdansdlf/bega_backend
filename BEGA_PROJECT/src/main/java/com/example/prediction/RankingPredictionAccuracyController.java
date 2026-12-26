package com.example.prediction;

import com.example.common.dto.ApiResponse;
import com.example.common.exception.AuthenticationRequiredException;
import java.security.Principal;
import java.time.Year;
import java.time.ZoneId;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/predictions/ranking")
@RequiredArgsConstructor
public class RankingPredictionAccuracyController {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    private final RankingPredictionAccuracyService rankingPredictionAccuracyService;

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/accuracy")
    public ResponseEntity<ApiResponse<RankingPredictionAccuracyDto>> getMyAccuracyComparison(
            Principal principal,
            @RequestParam(name = "seasonYear", required = false) Integer seasonYear) {
        if (principal == null || principal.getName() == null || principal.getName().isBlank()) {
            throw new AuthenticationRequiredException("로그인이 필요한 요청입니다.");
        }
        int targetSeason = seasonYear != null ? seasonYear : Year.now(KST).getValue();
        RankingPredictionAccuracyDto result =
                rankingPredictionAccuracyService.getMyAccuracyComparison(principal.getName(), targetSeason);
        return ResponseEntity.ok(ApiResponse.success("순위 예측 적중률 비교 결과를 조회했습니다.", result));
    }
}
