package com.example.kbo.controller;

import com.example.kbo.dto.OffseasonTeamSummaryDto;
import com.example.kbo.service.OffseasonTeamSummaryService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 구단별 오프시즌 이적시장 하이라이트 요약 조회 컨트롤러.
 * 기존 오프시즌 컨트롤러와 분리해 병렬 머지 충돌을 방지한다.
 */
@RestController
@RequestMapping("/api/kbo/offseason")
@RequiredArgsConstructor
public class OffseasonTeamSummaryController {

    private final OffseasonTeamSummaryService offseasonTeamSummaryService;

    @GetMapping("/team-summary")
    public ResponseEntity<OffseasonTeamSummaryDto> getTeamSummary(@RequestParam String team) {
        return ResponseEntity.ok(offseasonTeamSummaryService.getTeamSummary(team));
    }
}
