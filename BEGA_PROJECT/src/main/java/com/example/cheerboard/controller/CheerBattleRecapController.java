package com.example.cheerboard.controller;

import com.example.cheerboard.dto.CheerBattleRecapDto;
import com.example.cheerboard.service.CheerBattleRecapService;
import java.time.LocalDate;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 경기별 응원 배틀 리캡 조회 컨트롤러.
 * 기존 CheerController와 분리해 병렬 머지 충돌을 방지한다.
 */
@RestController
@RequestMapping("/api/cheer/battle")
@RequiredArgsConstructor
public class CheerBattleRecapController {

    private final CheerBattleRecapService cheerBattleRecapService;

    @GetMapping("/recap")
    public ResponseEntity<CheerBattleRecapDto> getBattleRecap(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return ResponseEntity.ok(cheerBattleRecapService.getRecap(date));
    }
}
