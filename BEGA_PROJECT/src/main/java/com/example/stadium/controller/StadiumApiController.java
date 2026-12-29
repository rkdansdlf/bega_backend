package com.example.stadium.controller;

import com.example.stadium.dto.PlaceDto;
import com.example.stadium.dto.StadiumDetailDto;
import com.example.stadium.dto.StadiumDto;
import com.example.stadium.dto.StadiumTodaySummaryDto;
import com.example.stadium.service.StadiumService;
import com.example.stadium.service.StadiumTodaySummaryService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.util.List;
import java.util.Map;

@Slf4j
@RestController
@RequestMapping(value = "/api/stadiums", produces = "application/json; charset=UTF-8")
@RequiredArgsConstructor
public class StadiumApiController {

    private final StadiumService stadiumService;
    private final StadiumTodaySummaryService stadiumTodaySummaryService;

    @GetMapping
    public ResponseEntity<List<StadiumDto>> getStadiums() {
        log.debug("구장 목록 조회 요청");
        List<StadiumDto> stadiums = stadiumService.getAllStadiums();
        log.debug("구장 목록 조회 성공: {}개", stadiums.size());
        return ResponseEntity.ok(stadiums);
    }

    @GetMapping("/{stadiumId}")
    public ResponseEntity<StadiumDetailDto> getStadiumDetail(
            @PathVariable("stadiumId") String stadiumId) {  
        log.debug("구장 상세 조회 요청: ID={}", stadiumId);
        return ResponseEntity.ok(stadiumService.getStadiumDetail(stadiumId));
    }

    @GetMapping("/{stadiumId}/today")
    public ResponseEntity<StadiumTodaySummaryDto> getTodaySummary(
            @PathVariable("stadiumId") String stadiumId,
            @AuthenticationPrincipal Long userId) {
        return ResponseEntity.ok(stadiumTodaySummaryService.getTodaySummary(stadiumId, userId));
    }

    @GetMapping("/name/{stadiumName}")
    public ResponseEntity<StadiumDetailDto> getStadiumDetailByName(
            @PathVariable("stadiumName") String stadiumName) {
        log.debug("구장 상세 조회 요청: 이름={}", stadiumName);
        return ResponseEntity.ok(stadiumService.getStadiumDetailByName(stadiumName));
    }

    @GetMapping("/{stadiumId}/places")
    public ResponseEntity<List<PlaceDto>> getPlacesByStadium(
            @PathVariable("stadiumId") String stadiumId,  // Long → String
            @RequestParam(name = "category", required = false) String category) {

        log.debug("구장 장소 조회 요청: stadiumId={}, category={}", stadiumId, category);

        if (category != null && !category.isEmpty()) {
            return ResponseEntity.ok(stadiumService.getPlacesByStadiumAndCategory(stadiumId, category));
        } else {
            return ResponseEntity.ok(stadiumService.getPlacesByStadium(stadiumId));
        }
    }

    @GetMapping("/name/{stadiumName}/places")
    public ResponseEntity<List<PlaceDto>> getPlacesByStadiumName(
            @PathVariable("stadiumName") String stadiumName,
            @RequestParam(name = "category", required = false) String category) {

        log.debug("구장 장소 조회 요청: stadiumName={}, category={}", stadiumName, category);

        if (category != null && !category.isEmpty()) {
            return ResponseEntity.ok(stadiumService.getPlacesByStadiumNameAndCategory(stadiumName, category));
        } else {
            return ResponseEntity.ok(stadiumService.getStadiumDetailByName(stadiumName).getPlaces());
        }
    }

    @GetMapping("/places/all")
    public ResponseEntity<List<PlaceDto>> getAllPlaces() {
        log.debug("전체 장소 조회 요청");
        return ResponseEntity.ok(stadiumService.getAllPlaces());
    }

    // ─── 즐겨찾기 엔드포인트 (인증 필수) ────────────────────────────────────────

    @PostMapping("/{stadiumId}/favorite")
    public ResponseEntity<Map<String, Boolean>> addFavorite(
            @PathVariable("stadiumId") String stadiumId,
            Principal principal) {
        Long userId = Long.parseLong(principal.getName());
        log.debug("즐겨찾기 추가 요청: userId={}, stadiumId={}", userId, stadiumId);
        stadiumService.addFavorite(userId, stadiumId);
        return ResponseEntity.ok(Map.of("favourited", true));
    }

    @DeleteMapping("/{stadiumId}/favorite")
    public ResponseEntity<Map<String, Boolean>> removeFavorite(
            @PathVariable("stadiumId") String stadiumId,
            Principal principal) {
        Long userId = Long.parseLong(principal.getName());
        log.debug("즐겨찾기 삭제 요청: userId={}, stadiumId={}", userId, stadiumId);
        stadiumService.removeFavorite(userId, stadiumId);
        return ResponseEntity.ok(Map.of("favourited", false));
    }

    @GetMapping("/favorites")
    public ResponseEntity<Map<String, List<String>>> getFavorites(Principal principal) {
        Long userId = Long.parseLong(principal.getName());
        log.debug("즐겨찾기 목록 조회 요청: userId={}", userId);
        List<String> stadiumIds = stadiumService.getFavoriteStadiumIds(userId);
        return ResponseEntity.ok(Map.of("stadiumIds", stadiumIds));
    }
}