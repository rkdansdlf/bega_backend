package com.example.mate.controller;

import com.example.common.exception.AuthenticationRequiredException;
import com.example.mate.dto.PartyDTO;
import com.example.mate.entity.Party;
import com.example.mate.exception.InvalidPartyStatusException;
import com.example.mate.service.PartyFavoriteService;
import com.example.mate.service.MatePartyListMetricsService;
import com.example.mate.service.PartyService;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Tag(name = "파티 매칭", description = "파티 생성, 조회, 신청, 체크인, 실시간 WebSocket 채팅")
@RestController
@RequestMapping("/api/parties")
@RequiredArgsConstructor
public class PartyController {

    private static final int MAX_PAGE_SIZE = 30;
    private static final int DEFAULT_PUBLIC_LIST_PAGE_SIZE = 30;
    private static final int MAX_PUBLIC_LIST_PAGE_SIZE = 100;
    private static final int MAX_PUBLIC_LIST_PAGE_INDEX = 100;
    private static final int DEFAULT_HISTORY_PAGE_SIZE = 20;
    private static final int MAX_HISTORY_PAGE_SIZE = 50;
    private static final Set<String> ALLOWED_SORTS = Set.of("createdAt", "gameDate", "currentParticipants");

    private final PartyService partyService;
    private final PartyFavoriteService partyFavoriteService;
    private final MatePartyListMetricsService partyListMetricsService;

    // 파티 생성
    @PostMapping
    public ResponseEntity<PartyDTO.Response> createParty(
            @Valid @RequestBody PartyDTO.Request request,
            @AuthenticationPrincipal Long userId) {
        if (userId == null) {
            throw new AuthenticationRequiredException("인증이 필요합니다.");
        }
        PartyDTO.Response response = partyService.createParty(request, userId);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    // 모든 파티 조회
    @GetMapping
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "OK", useReturnTypeSchema = true),
            @ApiResponse(responseCode = "400", description = "page는 0부터 100 사이여야 합니다.",
                    content = @Content(schema = @Schema(implementation = com.example.common.dto.ApiResponse.class))),
            @ApiResponse(responseCode = "429", description = "IP별 분당 60회 한도를 초과했습니다.",
                    headers = @Header(name = "Retry-After", description = "재시도 대기 시간(초)",
                            schema = @Schema(type = "string", example = "60")),
                    content = @Content(schema = @Schema(implementation = com.example.common.dto.ApiResponse.class)))
    })
    public ResponseEntity<Page<PartyDTO.PublicResponse>> getAllParties(
            @RequestParam(required = false) String teamId,
            @RequestParam(required = false) String stadium,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestParam(required = false) String searchQuery,
            @RequestParam(required = false) String status,
            @Parameter(description = "0부터 시작하는 페이지 번호 (최대 100)", schema = @Schema(
                    type = "integer", format = "int32", defaultValue = "0", minimum = "0", maximum = "100"))
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "9") int size,
            @RequestParam(defaultValue = "createdAt") String sortBy,
            @RequestParam(defaultValue = "desc") String sortDir,
            @AuthenticationPrincipal Long currentUserId) {
        long startedAtNanos = System.nanoTime();
        int resolvedSize = Math.min(size, MAX_PAGE_SIZE);
        String resolvedSortBy = sortBy != null && ALLOWED_SORTS.contains(sortBy) ? sortBy : "createdAt";

        try {
            int safePage = requirePublicPage(page);
            Party.PartyStatus parsedStatus = parsePartyStatus(status);
            Sort.Direction direction = sortDir.equalsIgnoreCase("asc") ? Sort.Direction.ASC : Sort.Direction.DESC;
            Pageable pageable = PageRequest.of(safePage, resolvedSize, Sort.by(direction, resolvedSortBy));
            Page<PartyDTO.PublicResponse> parties = partyService.getAllParties(
                    teamId,
                    stadium,
                    date,
                    searchQuery,
                    pageable,
                    parsedStatus,
                    currentUserId);
            recordPartyListMetrics(
                    teamId,
                    stadium,
                    date,
                    searchQuery,
                    status,
                    resolvedSortBy,
                    sortDir,
                    resolvedSize,
                    currentUserId,
                    "success",
                    startedAtNanos);
            return ResponseEntity.ok(parties);
        } catch (RuntimeException ex) {
            recordPartyListMetrics(
                    teamId,
                    stadium,
                    date,
                    searchQuery,
                    status,
                    resolvedSortBy,
                    sortDir,
                    resolvedSize,
                    currentUserId,
                    "failure",
                    startedAtNanos);
            throw ex;
        }
    }

    // 파티 ID로 조회
    @GetMapping("/{id}")
    public ResponseEntity<PartyDTO.PublicResponse> getPartyById(
            @PathVariable Long id,
            @AuthenticationPrincipal Long currentUserId) {
        PartyDTO.PublicResponse response = partyService.getPartyById(id, currentUserId);
        return ResponseEntity.ok(response);
    }

    // 파티 찜 추가 (인증 필수)
    @PostMapping("/{id}/favorite")
    public ResponseEntity<Map<String, Boolean>> addFavorite(
            @PathVariable Long id,
            @AuthenticationPrincipal Long userId) {
        if (userId == null) {
            throw new AuthenticationRequiredException("인증이 필요합니다.");
        }
        partyFavoriteService.addFavorite(userId, id);
        return ResponseEntity.ok(Map.of("favorited", true));
    }

    // 파티 찜 삭제 (인증 필수)
    @DeleteMapping("/{id}/favorite")
    public ResponseEntity<Map<String, Boolean>> removeFavorite(
            @PathVariable Long id,
            @AuthenticationPrincipal Long userId) {
        if (userId == null) {
            throw new AuthenticationRequiredException("인증이 필요합니다.");
        }
        partyFavoriteService.removeFavorite(userId, id);
        return ResponseEntity.ok(Map.of("favorited", false));
    }

    // 상태별 파티 조회
    @GetMapping("/status/{status}")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "OK", useReturnTypeSchema = true),
            @ApiResponse(responseCode = "400", description = "page는 0부터 100 사이여야 합니다.",
                    content = @Content(schema = @Schema(implementation = com.example.common.dto.ApiResponse.class))),
            @ApiResponse(responseCode = "429", description = "IP별 분당 60회 한도를 초과했습니다.",
                    headers = @Header(name = "Retry-After", description = "재시도 대기 시간(초)",
                            schema = @Schema(type = "string", example = "60")),
                    content = @Content(schema = @Schema(implementation = com.example.common.dto.ApiResponse.class)))
    })
    public ResponseEntity<Page<PartyDTO.PublicResponse>> getPartiesByStatus(
            @PathVariable String status,
            @Parameter(description = "0부터 시작하는 페이지 번호 (최대 100)", schema = @Schema(
                    type = "integer", format = "int32", defaultValue = "0", minimum = "0", maximum = "100"))
            @RequestParam(defaultValue = "0") int page,
            @Parameter(description = "페이지 크기 (기본 30, 최대 100)", schema = @Schema(type = "integer", format = "int32", defaultValue = "30", minimum = "0", maximum = "100"))
            @RequestParam(defaultValue = "30") int size,
            @AuthenticationPrincipal Long currentUserId) {
        Party.PartyStatus partyStatus = requirePartyStatus(status);
        Page<PartyDTO.PublicResponse> parties = partyService.getPartiesByStatus(
                partyStatus, currentUserId, publicListPage(page, size, Sort.by(Sort.Direction.DESC, "createdAt")));
        return ResponseEntity.ok(parties);
    }

    // 호스트별 파티 조회
    @GetMapping("/profile/{handle}")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "OK", useReturnTypeSchema = true),
            @ApiResponse(responseCode = "400", description = "page는 0부터 100 사이여야 합니다.",
                    content = @Content(schema = @Schema(implementation = com.example.common.dto.ApiResponse.class))),
            @ApiResponse(responseCode = "429", description = "IP별 분당 60회 한도를 초과했습니다.",
                    headers = @Header(name = "Retry-After", description = "재시도 대기 시간(초)",
                            schema = @Schema(type = "string", example = "60")),
                    content = @Content(schema = @Schema(implementation = com.example.common.dto.ApiResponse.class)))
    })
    public ResponseEntity<Page<PartyDTO.PublicResponse>> getPartiesByHostHandle(
            @PathVariable String handle,
            @Parameter(description = "0부터 시작하는 페이지 번호 (최대 100)", schema = @Schema(
                    type = "integer", format = "int32", defaultValue = "0", minimum = "0", maximum = "100"))
            @RequestParam(defaultValue = "0") int page,
            @Parameter(description = "페이지 크기 (기본 30, 최대 100)", schema = @Schema(type = "integer", format = "int32", defaultValue = "30", minimum = "0", maximum = "100"))
            @RequestParam(defaultValue = "30") int size,
            @AuthenticationPrincipal Long currentUserId) {
        Page<PartyDTO.PublicResponse> parties = partyService.getPartiesByHostHandle(
                handle, currentUserId, publicListPage(page, size, Sort.by(Sort.Direction.DESC, "createdAt")));
        return ResponseEntity.ok(parties);
    }

    // 검색
    @GetMapping("/search")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "OK", useReturnTypeSchema = true),
            @ApiResponse(responseCode = "400", description = "검색어가 비어 있거나 page가 0~100 범위를 벗어났습니다.",
                    content = @Content(schema = @Schema(implementation = com.example.common.dto.ApiResponse.class))),
            @ApiResponse(responseCode = "429", description = "IP별 분당 60회 한도를 초과했습니다.",
                    headers = @Header(name = "Retry-After", description = "재시도 대기 시간(초)",
                            schema = @Schema(type = "string", example = "60")),
                    content = @Content(schema = @Schema(implementation = com.example.common.dto.ApiResponse.class)))
    })
    public ResponseEntity<Page<PartyDTO.PublicResponse>> searchParties(
            @RequestParam String query,
            @Parameter(description = "0부터 시작하는 페이지 번호 (최대 100)", schema = @Schema(
                    type = "integer", format = "int32", defaultValue = "0", minimum = "0", maximum = "100"))
            @RequestParam(defaultValue = "0") int page,
            @Parameter(description = "페이지 크기 (기본 30, 최대 100)", schema = @Schema(type = "integer", format = "int32", defaultValue = "30", minimum = "0", maximum = "100"))
            @RequestParam(defaultValue = "30") int size,
            @AuthenticationPrincipal Long currentUserId) {
        Page<PartyDTO.PublicResponse> parties = partyService.searchParties(
                query, currentUserId, publicListPage(page, size, Sort.by(Sort.Direction.DESC, "createdAt")));
        return ResponseEntity.ok(parties);
    }

    // 경기 예정 파티 조회
    @GetMapping("/upcoming")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "OK", useReturnTypeSchema = true),
            @ApiResponse(responseCode = "400", description = "page는 0부터 100 사이여야 합니다.",
                    content = @Content(schema = @Schema(implementation = com.example.common.dto.ApiResponse.class))),
            @ApiResponse(responseCode = "429", description = "IP별 분당 60회 한도를 초과했습니다.",
                    headers = @Header(name = "Retry-After", description = "재시도 대기 시간(초)",
                            schema = @Schema(type = "string", example = "60")),
                    content = @Content(schema = @Schema(implementation = com.example.common.dto.ApiResponse.class)))
    })
    public ResponseEntity<Page<PartyDTO.PublicResponse>> getUpcomingParties(
            @Parameter(description = "0부터 시작하는 페이지 번호 (최대 100)", schema = @Schema(
                    type = "integer", format = "int32", defaultValue = "0", minimum = "0", maximum = "100"))
            @RequestParam(defaultValue = "0") int page,
            @Parameter(description = "페이지 크기 (기본 30, 최대 100)", schema = @Schema(type = "integer", format = "int32", defaultValue = "30", minimum = "0", maximum = "100"))
            @RequestParam(defaultValue = "30") int size,
            @AuthenticationPrincipal Long currentUserId) {
        Page<PartyDTO.PublicResponse> parties = partyService.getUpcomingParties(
                currentUserId, publicListPage(page, size, Sort.by(Sort.Direction.ASC, "gameDate")));
        return ResponseEntity.ok(parties);
    }

    // 마이페이지 메이트 내역 조회 (호스트 + 승인된 참여자, 페이징)
    @GetMapping("/my/history")
    public ResponseEntity<Page<PartyDTO.HistoryResponse>> getMyPartyHistory(
            @RequestParam(defaultValue = "all") String group,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @AuthenticationPrincipal Long userId) {
        if (userId == null) {
            throw new AuthenticationRequiredException("인증이 필요합니다.");
        }

        int safePage = Math.max(page, 0);
        int safeSize = size <= 0 ? DEFAULT_HISTORY_PAGE_SIZE : Math.min(size, MAX_HISTORY_PAGE_SIZE);
        Pageable pageable = PageRequest.of(
                safePage,
                safeSize,
                Sort.by(Sort.Direction.DESC, "createdAt")
                        .and(Sort.by(Sort.Direction.DESC, "id")));
        Page<PartyDTO.HistoryResponse> parties = partyService.getMyPartyHistory(userId, group, pageable);
        return ResponseEntity.ok(parties);
    }

    // 내가 참여한 모든 파티 조회 (호스트 + 참여자) - Principal 기반
    @GetMapping("/my")
    public ResponseEntity<List<PartyDTO.Response>> getMyParties(@AuthenticationPrincipal Long userId) {
        if (userId == null) {
            throw new AuthenticationRequiredException("인증이 필요합니다.");
        }

        List<PartyDTO.Response> parties = partyService.getMyParties(userId);
        return ResponseEntity.ok(parties);
    }

    // 파티 업데이트
    @PatchMapping("/{id}")
    public ResponseEntity<PartyDTO.Response> updateParty(
            @PathVariable Long id,
            @Valid @RequestBody PartyDTO.UpdateRequest request,
            @AuthenticationPrincipal Long userId) {
        if (userId == null) {
            throw new AuthenticationRequiredException("인증이 필요합니다.");
        }
        PartyDTO.Response response = partyService.updateParty(id, request, userId);
        return ResponseEntity.ok(response);
    }

    // 파티 삭제
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> deleteParty(
            @PathVariable Long id,
            @AuthenticationPrincipal Long userId) {
        if (userId == null) {
            throw new AuthenticationRequiredException("인증이 필요합니다.");
        }
        partyService.deleteParty(id, userId);
        return ResponseEntity.noContent().build();
    }

    private Party.PartyStatus parsePartyStatus(String status) {
        if (status == null || status.trim().isEmpty()) {
            return null;
        }
        return requirePartyStatus(status);
    }

    private Party.PartyStatus requirePartyStatus(String status) {
        return Arrays.stream(Party.PartyStatus.values())
                .filter(candidate -> candidate.name().equalsIgnoreCase(status.trim()))
                .findFirst()
                .orElseThrow(() -> new InvalidPartyStatusException(status));
    }

    private Pageable publicListPage(int page, int size, Sort sort) {
        int safePage = requirePublicPage(page);
        int safeSize = size <= 0 ? DEFAULT_PUBLIC_LIST_PAGE_SIZE : Math.min(size, MAX_PUBLIC_LIST_PAGE_SIZE);
        return PageRequest.of(safePage, safeSize, sort);
    }

    private int requirePublicPage(int page) {
        if (page < 0 || page > MAX_PUBLIC_LIST_PAGE_INDEX) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "페이지 번호는 0부터 100 사이여야 합니다.");
        }
        return page;
    }

    private void recordPartyListMetrics(
            String teamId,
            String stadium,
            LocalDate date,
            String searchQuery,
            String status,
            String sortBy,
            String sortDir,
            int size,
            Long currentUserId,
            String result,
            long startedAtNanos) {
        partyListMetricsService.recordRequest(
                teamId,
                stadium,
                date,
                searchQuery,
                status,
                sortBy,
                sortDir,
                size,
                currentUserId != null,
                result,
                System.nanoTime() - startedAtNanos);
    }
}
