package com.example.BegaDiary.Controller;

import com.example.BegaDiary.Entity.DiarySeasonReportDto;
import com.example.BegaDiary.Service.DiarySeasonReportService;
import com.example.common.exception.AuthenticationRequiredException;
import java.security.Principal;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/diary")
@RequiredArgsConstructor
public class DiarySeasonReportController {

    private final DiarySeasonReportService diarySeasonReportService;

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/season-report")
    public ResponseEntity<DiarySeasonReportDto> getSeasonReport(Principal principal) {
        if (principal == null) {
            throw new AuthenticationRequiredException("인증이 필요합니다.");
        }
        Long userId = Long.valueOf(principal.getName());
        return ResponseEntity.ok(diarySeasonReportService.buildSeasonReport(userId));
    }
}
